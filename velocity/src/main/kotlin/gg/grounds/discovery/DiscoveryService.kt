package gg.grounds.discovery

import com.google.gson.Gson
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.server.RegisteredServer
import com.velocitypowered.api.proxy.server.ServerInfo
import com.velocitypowered.api.scheduler.ScheduledTask
import gg.grounds.i18n.Translations
import gg.grounds.presentation.VelocitySystemMessages
import gg.grounds.proxy.api.ProxyService
import gg.grounds.proxy.api.ProxyServiceRegistry
import io.kubernetes.client.openapi.ApiException
import io.kubernetes.client.openapi.Configuration
import io.kubernetes.client.openapi.apis.CoreV1Api
import io.kubernetes.client.openapi.apis.CustomObjectsApi
import io.kubernetes.client.util.Config
import java.io.IOException
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.Logger

/**
 * The GameServerSets a Fleet rollout has retired. A rolling update scales the old set down as its
 * Ready servers go, and pins it at `spec.replicas == 0` once only Allocated ones are left — it is
 * kept around for exactly those, and Agones deletes each of them the moment it is Ready again. A
 * set without a replica count is not treated as retired: unknown must not reroute anyone.
 */
internal fun retiredGameServerSetNames(sets: List<GameServerSet>): Set<String> =
    sets.filter { it.spec?.replicas == 0 }.mapNotNullTo(mutableSetOf()) { it.metadata?.name }

internal fun staleManagedServerNames(
    runningAgonesServerNames: Set<String>,
    agonesManagedServerNames: Set<String>,
): Set<String> = agonesManagedServerNames - runningAgonesServerNames

private fun createCustomObjectsApi(config: DiscoveryConfig, logger: Logger): CustomObjectsApi? =
    try {
        val client = Config.defaultClient()
        Configuration.setDefaultApiClient(client)
        CustomObjectsApi(client)
    } catch (error: Throwable) {
        logger.warn(
            "Failed to initialize Agones discovery client (namespace={}, labelSelector={})",
            config.namespace,
            config.labelSelector,
            error,
        )
        null
    }

class DiscoveryService(
    private val plugin: Any,
    private val proxyServer: ProxyServer,
    private val logger: Logger,
    private val config: DiscoveryConfig = DiscoveryConfig.fromEnv(),
    private val kubernetesClientFactory: () -> CustomObjectsApi? = {
        createCustomObjectsApi(config, logger)
    },
    private val drainTransferCookie: gg.grounds.drain.DrainTransferCookie =
        gg.grounds.drain.DrainTransferCookie(),
    private val sourceCookiePending: (String) -> Boolean = { false },
    private val messages: Translations =
        Translations.forBundleWithSystemRenderer(
            "gg.grounds.agones.messages",
            DiscoveryService::class.java.classLoader,
            systemRenderer = VelocitySystemMessages.renderer,
        ),
) {
    private val gson = Gson()
    private lateinit var customObjectsApi: CustomObjectsApi
    private lateinit var coreApi: CoreV1Api
    private lateinit var pollTask: ScheduledTask
    private var numberTask: ScheduledTask? = null
    private val numberStore = config.lobbyNumbers?.let(::JetStreamLobbyStore)
    private val lobbyNumbers = numberStore?.let(::LobbyNumbers)
    private val refreshingNumbers = AtomicBoolean()
    private val polling = AtomicBoolean()
    @Volatile private var numberedLobbies: Map<String, LobbyNumbers.Assignment>? = null
    @Volatile private var runningServersKnown = false
    private var numberRefreshFailed = false
    private val lobbyServers: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val serverRoles: MutableMap<String, String> = ConcurrentHashMap()

    private data class ManagedServer(val server: RegisteredServer, val uid: String?)

    private val agonesManagedServers: MutableMap<String, ManagedServer> = ConcurrentHashMap()
    /** Canonical server name -> the GameServerSet that owns it (`agones.dev/gameserverset`). */
    private val owningGameServerSets: MutableMap<String, String> = ConcurrentHashMap()
    @Volatile private var retiredGameServerSets: Set<String> = emptySet()
    /** Servers that asked to be replaced themselves; see `GameServerRetirement` on Minestom. */
    private val retiredServers: MutableSet<String> = ConcurrentHashMap.newKeySet()
    @Volatile private var gameServerSetsUnreadable = false
    private val staticServerNames =
        config.staticServers.mapTo(mutableSetOf()) { canonicalServerName(it.name) }
    @Volatile private var countsSnapshot: Pair<Long, Map<String, Int>?>? = null
    private val placement = LobbyPlacement(config.lobbyPlayerCap)

    fun start() {
        unregisterBakedInPlaceholders()
        registerStaticServers()
        registerListeners()

        customObjectsApi = kubernetesClientFactory() ?: return
        // Same client, already configured as the default above.
        coreApi = CoreV1Api()
        schedulePolling()
        if (lobbyNumbers != null) {
            numberTask =
                proxyServer.scheduler
                    .buildTask(plugin, this::refreshLobbyNumbers)
                    .repeat(config.pollInterval)
                    .schedule()
        }
    }

    fun stop() {
        if (this::pollTask.isInitialized) {
            pollTask.cancel()
        }
        numberTask?.cancel()
        numberStore?.close()
    }

    fun getServerRole(serverName: String): String? = serverRoles[canonicalServerName(serverName)]

    internal fun isDirectorySource(server: RegisteredServer): Boolean {
        val name = canonicalServerName(server.serverInfo.name)
        return agonesManagedServers[name]?.server === server &&
            serverRoles[name] == config.lobbyValue
    }

    internal fun lobbyDirectory(current: RegisteredServer): LobbyDirectorySnapshot? {
        val assignments = numberedLobbies ?: return null
        if (!runningServersKnown) return null
        val entries =
            assignments.values
                .mapNotNull { assignment ->
                    targetFor(assignment)?.let {
                        LobbyDirectoryEntry(assignment.uid, assignment.name, assignment.number)
                    }
                }
                .sortedBy(LobbyDirectoryEntry::number)
        val currentServer = agonesManagedServers[canonicalServerName(current.serverInfo.name)]
        val currentUid = currentServer?.takeIf { it.server === current }?.uid
        return LobbyDirectorySnapshot(currentUid, entries)
    }

    internal fun lobbyDirectoryTarget(uid: String): RegisteredServer? {
        val assignment = numberedLobbies?.get(uid) ?: return null
        val candidate = targetFor(assignment) ?: return null
        // The local poll may not yet have seen deletion or reuse of the server name.
        val gameServer =
            try {
                val raw =
                    customObjectsApi
                        .getNamespacedCustomObject(
                            GROUP,
                            VERSION,
                            assignment.namespace,
                            PLURAL,
                            assignment.name,
                        )
                        .execute()
                gson.fromJson(gson.toJson(raw), GameServer::class.java)
            } catch (_: Exception) {
                return null
            }
        val identity = gameServer.metadata ?: return null
        if (
            identity.uid != uid ||
                identity.name != assignment.name ||
                identity.namespace != assignment.namespace ||
                identity.deletionTimestamp != null ||
                identity.labels[RETIRED_LABEL] == "true" ||
                resolveServerType(identity.labels) != config.lobbyValue ||
                gameServer.status?.state !in config.runningStates
        )
            return null
        val address =
            gameServer.status?.addresses?.firstOrNull { it.type == config.addressType }?.address
                ?: podIp(assignment.name)
        if (candidate.serverInfo.address.hostString != address) return null
        return candidate.takeIf {
            numberedLobbies?.get(uid) == assignment && targetFor(assignment) === candidate
        }
    }

    internal fun isDirectoryTarget(uid: String, server: RegisteredServer): Boolean =
        numberedLobbies?.get(uid)?.let(::targetFor) === server

    private fun targetFor(assignment: LobbyNumbers.Assignment): RegisteredServer? {
        if (
            assignment.zone != config.lobbyNumbers?.zone || assignment.namespace != config.namespace
        )
            return null
        val name = canonicalServerName(assignment.name)
        val managed = agonesManagedServers[name] ?: return null
        return managed.server.takeIf {
            managed.uid == assignment.uid &&
                serverRoles[name] == config.lobbyValue &&
                !isOutdated(name) &&
                proxyServer.getServer(name).orElse(null) === it
        }
    }

    private fun refreshLobbyNumbers() {
        val numbering = lobbyNumbers ?: return
        val settings = config.lobbyNumbers ?: return
        if (!refreshingNumbers.compareAndSet(false, true)) return
        try {
            numberedLobbies =
                numbering.reconcile(settings.scope, settings.zone, config.namespace) {
                    fetchGameServers("").completeInventory(config.namespace) {
                        resolveServerType(it.labels) == config.lobbyValue
                    }
                }
            if (numberRefreshFailed) {
                logger.info(
                    "Refreshed lobby numbers successfully (scope={}, zone={}, namespace={})",
                    settings.scope.key,
                    settings.zone,
                    config.namespace,
                )
            }
            numberRefreshFailed = false
        } catch (error: Exception) {
            numberedLobbies = null
            if (!numberRefreshFailed) {
                logger.warn(
                    "Failed to refresh lobby numbers (scope={}, zone={}, namespace={}, reason={})",
                    settings.scope.key,
                    settings.zone,
                    config.namespace,
                    error.javaClass.simpleName,
                )
            }
            numberRefreshFailed = true
        } finally {
            refreshingNumbers.set(false)
        }
    }

    /**
     * True when this server belongs to a GameServerSet a Fleet rollout has retired: it only still
     * exists because it was Allocated when the rollout ran. False whenever that cannot be known —
     * no owning set, or GameServerSets unreadable (the proxy's Role lacks them).
     *
     * Also true when the server retired itself (its map was re-pinned, say): it labels its own
     * GameServer and shuts down once it is empty, which is the same exit a rollout gives it.
     */
    fun isOutdated(serverName: String): Boolean {
        val canonicalName = canonicalServerName(serverName)
        return canonicalName in retiredServers ||
            owningGameServerSets[canonicalName]?.let { it in retiredGameServerSets } ?: false
    }

    /**
     * Every registered lobby, with its player count and whether it is outdated. The count includes
     * the players this proxy is still sending there; see [LobbyPlacement].
     */
    fun lobbyCandidates(): List<LobbySelection.Candidate> =
        placement.withReservations(observedLobbies())

    /**
     * The lobby [playerId] should be sent to, never [exclude]; see [LobbySelection.pick]. With a
     * [playerId] the place is reserved until they arrive; without one this only asks. [preferred]
     * is taken while it has room; see [LobbyPlacement.place].
     */
    fun pickLobby(
        exclude: String? = null,
        playerId: UUID? = null,
        preferred: String? = null,
        excluded: Set<String> = emptySet(),
    ): RegisteredServer? {
        val chosen =
            placement.place(observedLobbies(), playerId, exclude, preferred, excluded)
                ?: return null
        return proxyServer.getServer(chosen).orElse(null)
    }

    /**
     * Every registered lobby with the players already on it. The network count says how many are on
     * it across every proxy, but only once their sessions are written and the cache has refreshed;
     * this proxy's own `playersConnected` is exact the moment a connection completes. The larger of
     * the two is the better answer for both — a lag in either only ever hides players.
     */
    private fun observedLobbies(): List<LobbySelection.Candidate> {
        val lobbies = proxyServer.allServers.filter { it.serverInfo.name in lobbyServers }
        if (lobbies.isEmpty()) return emptyList()
        val counts = networkCountsCached()
        return lobbies.map { server ->
            val name = server.serverInfo.name
            LobbySelection.Candidate(
                name,
                maxOf(counts?.get(name) ?: 0, server.playersConnected.size),
                isOutdated(name),
            )
        }
    }

    private fun unregisterBakedInPlaceholders() {
        for (server in proxyServer.allServers.filter(::isBakedInPlaceholder)) {
            proxyServer.unregisterServer(server.serverInfo)
            logger.info(
                "Removed baked-in placeholder server successfully (serverName={})",
                server.serverInfo.name,
            )
        }
    }

    private fun isBakedInPlaceholder(server: RegisteredServer): Boolean {
        val serverInfo = server.serverInfo
        return BAKED_IN_PLACEHOLDERS.any { placeholder ->
            canonicalServerName(placeholder.name) == canonicalServerName(serverInfo.name) &&
                placeholder.host == serverInfo.address.hostString &&
                placeholder.port == serverInfo.address.port
        }
    }

    private fun registerStaticServers() {
        for (server in config.staticServers) {
            proxyServer.registerServer(
                ServerInfo(
                    server.name,
                    InetSocketAddress.createUnresolved(server.host, server.port),
                )
            )
            serverRoles[canonicalServerName(server.name)] = STATIC_SERVER_ROLE
            logger.info(
                "Registered static proxy server successfully (serverName={}, host={}, port={})",
                server.name,
                server.host,
                server.port,
            )
        }
    }

    private fun registerListeners() {
        proxyServer.eventManager.register(plugin, placement.Listener())
        proxyServer.eventManager.register(
            plugin,
            DiscoveryPlayerListener(
                plugin,
                proxyServer,
                { playerId -> pickLobby(playerId = playerId) },
                this::getServerRole,
                drainTransferCookie,
                sourceCookiePending,
                messages,
            ),
        )
    }

    /**
     * Network-wide players per server, briefly cached: the lookup behind it is a gRPC call and the
     * caller runs on every join. Null (plugin-proxy absent, presence service unreachable) is cached
     * too — a join storm must not hammer a service that is already answering badly.
     */
    private fun networkCountsCached(): Map<String, Int>? {
        val now = System.nanoTime()
        countsSnapshot?.let { (takenAt, value) ->
            if (now - takenAt < COUNTS_TTL_NANOS) return value
        }
        val fresh =
            ProxyServiceRegistry.get(ProxyService::class.java)?.getNetworkPlayerCounts()?.byServer
        countsSnapshot = now to fresh
        return fresh
    }

    private fun schedulePolling() {
        pollTask =
            proxyServer.scheduler
                .buildTask(plugin, this::updateRegisteredGameServers)
                .repeat(config.pollInterval.toSeconds(), TimeUnit.SECONDS)
                .schedule()
    }

    private fun updateRegisteredGameServers() {
        if (!polling.compareAndSet(false, true)) return
        try {
            val runningGameServers =
                fetchRunningGameServers()
                    ?: run {
                        runningServersKnown = false
                        return
                    }
            val currentServers =
                proxyServer.allServers.associateBy { canonicalServerName(it.serverInfo.name) }
            registerRunningServers(runningGameServers, currentServers)
            unregisterServersThatAreNoLongerRunning(runningGameServers, currentServers)
            refreshRetiredGameServerSets(::fetchGameServerSets)
            runningServersKnown = true
        } finally {
            polling.set(false)
        }
    }

    private fun fetchGameServerSets(): List<GameServerSet> {
        val raw =
            customObjectsApi
                .listNamespacedCustomObject(GROUP, VERSION, config.namespace, GAME_SERVER_SETS)
                .execute()
        return gson.fromJson(gson.toJson(raw), GameServerSetList::class.java).items
    }

    /**
     * Any failure leaves nothing outdated — routing is then exactly what it was before this
     * existed. Logged once per failing streak, not every poll: a Role without `gameserversets` is a
     * steady state, not an incident.
     */
    internal fun refreshRetiredGameServerSets(fetch: () -> List<GameServerSet>) {
        retiredGameServerSets =
            try {
                retiredGameServerSetNames(fetch()).also {
                    if (gameServerSetsUnreadable) {
                        gameServerSetsUnreadable = false
                        logger.info("GameServerSets readable again; outdated-lobby detection on")
                    }
                }
            } catch (error: Throwable) {
                if (!gameServerSetsUnreadable) {
                    gameServerSetsUnreadable = true
                    logger.warn(
                        "Cannot read Agones GameServerSets (namespace={}, reason={}); " +
                            "outdated-lobby detection is off until they are readable — " +
                            "the proxy's Role needs get/list on gameserversets",
                        config.namespace,
                        (error as? ApiException)?.code ?: error.message,
                    )
                }
                emptySet()
            }
    }

    /** The GameServer's pod carries the same name, so this is a direct lookup. */
    private fun podIp(serverName: String): String? =
        try {
            coreApi.readNamespacedPod(serverName, config.namespace).execute().status?.podIP
        } catch (error: Throwable) {
            logger.warn("Could not read the pod for GameServer {}: {}", serverName, error.message)
            null
        }

    private fun fetchGameServers(labelSelector: String): GameServerList {
        val request =
            customObjectsApi.listNamespacedCustomObject(GROUP, VERSION, config.namespace, PLURAL)
        if (labelSelector.isNotEmpty()) request.labelSelector(labelSelector)
        val raw = request.execute()
        return gson.fromJson(gson.toJson(raw), GameServerList::class.java)
    }

    private fun fetchRunningGameServers(): List<GameServer>? =
        try {
            val list = fetchGameServers(config.labelSelector)
            if (!list.metadata?.continuation.isNullOrEmpty())
                throw IOException("Partial GameServer list")
            val servers = list.items ?: throw IOException("Missing GameServer list items")
            servers.filter {
                it.status?.state in config.runningStates && it.metadata?.deletionTimestamp == null
            }
        } catch (error: Exception) {
            logger.warn(
                "Failed to fetch running Agones GameServers (namespace={}, labelSelector={})",
                config.namespace,
                config.labelSelector,
                error,
            )
            null
        }

    internal fun registerRunningServers(
        runningGameServers: List<GameServer>,
        currentServers: Map<String, RegisteredServer>,
    ) {
        for (gameServer in runningGameServers) {
            val metadata = gameServer.metadata
            val serverName = metadata?.name
            if (serverName == null) {
                logger.error(
                    "Failed to register Agones GameServer (namespace={}, reason=missing_server_name, labels={}, state={})",
                    config.namespace,
                    metadata?.labels,
                    gameServer.status?.state,
                )
                continue
            }

            val canonicalName = canonicalServerName(serverName)
            if (canonicalName in staticServerNames) {
                logger.warn(
                    "Skipping Agones GameServer because its name collides with a static server (serverName={})",
                    serverName,
                )
                continue
            }

            val serverType = resolveServerType(metadata.labels) ?: continue
            var currentServer = currentServers[canonicalName]
            val managed = agonesManagedServers[canonicalName]
            if (currentServer != null && managed?.server !== currentServer) {
                agonesManagedServers.remove(canonicalName)?.let { ownedServer ->
                    lobbyServers.remove(ownedServer.server.serverInfo.name)
                    serverRoles.remove(canonicalName)
                    owningGameServerSets.remove(canonicalName)
                }
                continue
            }

            if (currentServer != null && managed?.uid != metadata.uid) {
                agonesManagedServers.remove(canonicalName)
                proxyServer.unregisterServer(currentServer.serverInfo)
                lobbyServers.remove(serverName)
                serverRoles.remove(canonicalName)
                owningGameServerSets.remove(canonicalName)
                retiredServers.remove(canonicalName)
                currentServer = null
            }

            if (currentServer == null) {
                // Agones does not always publish the pod's address in the GameServer's
                // status. The bundle's lobby fleets carry Hostname, InternalIP AND
                // PodIP; the fleets forge renders for a pushed gamemode carry only the
                // first two. A proxy that insists on PodIP therefore throws away every
                // pushed gamemode — the server runs, is Ready, and no player can ever
                // reach it, which looks exactly like a broken game.
                //
                // The pod is the source of that address anyway, and Agones names it
                // after the GameServer, so fall back to reading it directly. Never the
                // node's InternalIP: that would route players to a machine instead of
                // to their server.
                val address =
                    gameServer.status
                        ?.addresses
                        ?.firstOrNull { it.type == config.addressType }
                        ?.address ?: podIp(serverName)
                if (address == null) {
                    logger.error(
                        "Failed to register Agones GameServer (serverName={}, reason=missing_address, addressType={})",
                        serverName,
                        config.addressType,
                    )
                    continue
                }

                val serverInfo = ServerInfo(serverName, InetSocketAddress(address, config.port))
                val registeredServer = proxyServer.registerServer(serverInfo)
                agonesManagedServers[canonicalName] = ManagedServer(registeredServer, metadata.uid)
                logger.info(
                    "Registered proxy server successfully (serverName={}, serverType={})",
                    serverName,
                    serverType,
                )
            }

            serverRoles[canonicalName] = serverType
            metadata.labels[GAME_SERVER_SET_LABEL]?.let { owningGameServerSets[canonicalName] = it }
                ?: owningGameServerSets.remove(canonicalName)
            if (metadata.labels[RETIRED_LABEL] == "true") retiredServers.add(canonicalName)
            else retiredServers.remove(canonicalName)
            if (serverType == config.lobbyValue) {
                lobbyServers.add(serverName)
            } else {
                lobbyServers.remove(serverName)
            }
        }
    }

    /**
     * Returns the server's role label, or [DiscoveryConfig.lobbyValue] when role-based filtering is
     * disabled (`GROUNDS_AGONES_LOBBY_LABEL=""`). When filtering is enabled and the label is
     * missing, the GameServer is skipped (returns null).
     */
    private fun resolveServerType(labels: Map<String, String>): String? =
        when {
            config.lobbyLabel.isEmpty() -> config.lobbyValue
            else -> labels[config.lobbyLabel]
        }

    internal fun unregisterServersThatAreNoLongerRunning(
        runningGameServers: List<GameServer>,
        currentServers: Map<String, RegisteredServer>,
    ) {
        val runningServerNames =
            runningGameServers
                .mapNotNull { it.metadata?.name }
                .mapTo(mutableSetOf(), ::canonicalServerName)

        for (canonicalName in
            staleManagedServerNames(runningServerNames, agonesManagedServers.keys)) {
            val ownedServer = agonesManagedServers[canonicalName] ?: continue
            currentServers[canonicalName]
                ?.takeIf { it === ownedServer.server }
                ?.let { server ->
                    proxyServer.unregisterServer(server.serverInfo)
                    logger.info(
                        "Unregistered proxy server successfully (serverName={})",
                        ownedServer.server.serverInfo.name,
                    )
                }
            lobbyServers.remove(ownedServer.server.serverInfo.name)
            serverRoles.remove(canonicalName)
            owningGameServerSets.remove(canonicalName)
            retiredServers.remove(canonicalName)
            agonesManagedServers.remove(canonicalName, ownedServer)
        }
    }

    companion object {
        private const val GROUP = "agones.dev"
        private const val VERSION = "v1"
        private const val PLURAL = "gameservers"
        private const val GAME_SERVER_SETS = "gameserversets"
        private const val GAME_SERVER_SET_LABEL = "agones.dev/gameserverset"
        /** `AgonesHelper.RETIRED_LABEL` as the SDK writes it: every SDK label is prefixed. */
        private const val RETIRED_LABEL = "agones.dev/sdk-grounds-retired"
        private const val STATIC_SERVER_ROLE = "static"
        private val BAKED_IN_PLACEHOLDERS =
            setOf(
                StaticServer("lobby", "127.0.0.1", 30066),
                StaticServer("factions", "127.0.0.1", 30067),
                StaticServer("minigames", "127.0.0.1", 30068),
            )
        private val COUNTS_TTL_NANOS = TimeUnit.SECONDS.toNanos(2)
    }
}
