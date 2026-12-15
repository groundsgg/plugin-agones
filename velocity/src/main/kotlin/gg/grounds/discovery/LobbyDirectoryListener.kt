package gg.grounds.discovery

import com.velocitypowered.api.event.EventTask
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.event.player.ServerPreConnectEvent
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier
import com.velocitypowered.api.proxy.server.RegisteredServer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal data class LobbyDirectoryEntry(val uid: String, val serverName: String, val number: Int)

internal data class LobbyDirectorySnapshot(
    val currentUid: String?,
    val entries: List<LobbyDirectoryEntry>,
)

internal class LobbyDirectoryListener(
    private val isLobby: (RegisteredServer) -> Boolean,
    private val list: (RegisteredServer) -> LobbyDirectorySnapshot?,
    private val find: (String) -> RegisteredServer?,
    private val isCurrentTarget: (String, RegisteredServer) -> Boolean = { _, server ->
        isLobby(server)
    },
) {
    private data class JoinAttempt(
        val source: ServerConnection,
        val uid: String,
        val target: RegisteredServer,
    )

    private val attempts = ConcurrentHashMap<UUID, JoinAttempt>()

    @Subscribe
    fun onPluginMessage(event: PluginMessageEvent): EventTask? {
        if (event.identifier != CHANNEL) return null
        event.result = PluginMessageEvent.ForwardResult.handled()
        val source = event.source as? ServerConnection ?: return null
        val player = source.player
        if (event.target !== player || !source.isActive() || !isLobby(source.server)) return null
        val request = LobbyDirectoryWire.request(event.data) ?: return null
        if (request.player != player.uniqueId) return null
        return EventTask.async {
            if (!source.isActive() || !isLobby(source.server)) return@async
            val uid = request.targetUid
            if (uid == null) {
                val snapshot = list(source.server)
                val parts =
                    snapshot?.let { LobbyDirectoryWire.list(request.id, request.player, it) }
                        ?: listOf(LobbyDirectoryWire.listFailure(request))
                parts.forEach { if (source.isActive()) source.sendPluginMessage(CHANNEL, it) }
            } else {
                join(source, request, uid)
            }
        }
    }

    @Subscribe(priority = Short.MIN_VALUE)
    fun onServerPreConnect(event: ServerPreConnectEvent) {
        val attempt = attempts[event.player.uniqueId] ?: return
        if (event.originalServer !== attempt.target || event.player !== attempt.source.player)
            return
        if (
            event.result.server.orElse(null) !== attempt.target ||
                !attempt.source.isActive() ||
                !isCurrentTarget(attempt.uid, attempt.target)
        ) {
            event.result = ServerPreConnectEvent.ServerResult.denied()
        }
    }

    private fun join(source: ServerConnection, request: LobbyDirectoryWire.Request, uid: String) {
        val target = find(uid)
        if (!source.isActive()) return
        if (target == null || target === source.server) {
            source.sendPluginMessage(
                CHANNEL,
                LobbyDirectoryWire.joinStatus(request, LobbyDirectoryWire.UNAVAILABLE),
            )
            return
        }
        val attempt = JoinAttempt(source, uid, target)
        if (attempts.putIfAbsent(request.player, attempt) != null) {
            source.sendPluginMessage(
                CHANNEL,
                LobbyDirectoryWire.joinStatus(request, LobbyDirectoryWire.FAILED),
            )
            return
        }
        try {
            // Plain connect reports the result without the fallback used by connectWithIndication.
            source.player.createConnectionRequest(target).connect().whenComplete { result, error ->
                attempts.remove(request.player, attempt)
                if (
                    error == null &&
                        result?.isSuccessful == true &&
                        result.attemptedConnection === target
                ) {
                    // A completed switch may already have closed the requesting backend channel.
                    source.sendPluginMessage(
                        CHANNEL,
                        LobbyDirectoryWire.joinStatus(request, LobbyDirectoryWire.SUCCESS),
                    )
                } else if (source.isActive()) {
                    val status =
                        if (isCurrentTarget(uid, target)) LobbyDirectoryWire.FAILED
                        else LobbyDirectoryWire.UNAVAILABLE
                    source.sendPluginMessage(
                        CHANNEL,
                        LobbyDirectoryWire.joinStatus(request, status),
                    )
                }
            }
        } catch (_: RuntimeException) {
            attempts.remove(request.player, attempt)
            if (source.isActive()) {
                source.sendPluginMessage(
                    CHANNEL,
                    LobbyDirectoryWire.joinStatus(request, LobbyDirectoryWire.FAILED),
                )
            }
        }
    }

    private fun ServerConnection.isActive(): Boolean =
        player.isActive && player.currentServer.orElse(null) === this

    companion object {
        val CHANNEL = MinecraftChannelIdentifier.from("grounds:lobby_directory")
    }
}

internal object LobbyDirectoryWire {
    data class Request(val id: UUID, val player: UUID, val targetUid: String?)

    private const val VERSION = 1
    private const val LIST_REQUEST = 1
    private const val LIST_PART = 2
    private const val JOIN_REQUEST = 3
    private const val JOIN_STATUS = 4
    private const val LIST_FAILURE = 5
    const val SUCCESS = 0
    const val UNAVAILABLE = 1
    const val FAILED = 2

    private const val HEADER_BYTES = 34
    private const val MAX_PART_BYTES = 24 * 1024
    private const val MAX_PART_ENTRIES = 128
    private const val MAX_UID_LENGTH = 128
    private const val MAX_REQUEST_BYTES = HEADER_BYTES + 2 + MAX_UID_LENGTH * 3

    fun request(data: ByteArray): Request? {
        if (data.size !in HEADER_BYTES..MAX_REQUEST_BYTES) return null
        return try {
            DataInputStream(ByteArrayInputStream(data)).use { input ->
                if (input.readUnsignedByte() != VERSION) return null
                val op = input.readUnsignedByte()
                if (op != LIST_REQUEST && op != JOIN_REQUEST) return null
                val id = UUID(input.readLong(), input.readLong())
                val player = UUID(input.readLong(), input.readLong())
                val uid =
                    if (op == JOIN_REQUEST) {
                        input.readUTF().takeIf { it.isNotBlank() && it.length <= MAX_UID_LENGTH }
                            ?: return null
                    } else null
                if (input.available() != 0) return null
                Request(id, player, uid)
            }
        } catch (_: IOException) {
            null
        }
    }

    fun list(id: UUID, player: UUID, snapshot: LobbyDirectorySnapshot): List<ByteArray> {
        val current = bytes { writeUTF(snapshot.currentUid.orEmpty()) }
        val metadataSize = HEADER_BYTES + 6 + current.size
        val parts = mutableListOf<MutableList<ByteArray>>(mutableListOf())
        var used = metadataSize
        snapshot.entries.forEach { entry ->
            val data = bytes {
                writeUTF(entry.uid)
                writeUTF(entry.serverName)
                writeInt(entry.number)
            }
            if (metadataSize + data.size > MAX_PART_BYTES) {
                return listOf(listFailure(Request(id, player, null)))
            }
            if (used + data.size > MAX_PART_BYTES || parts.last().size == MAX_PART_ENTRIES) {
                parts.add(mutableListOf())
                used = metadataSize
            }
            parts.last().add(data)
            used += data.size
        }
        if (parts.size > 65535) return listOf(listFailure(Request(id, player, null)))
        return parts.mapIndexed { index, part ->
            response(LIST_PART, id, player) {
                writeShort(index)
                writeShort(parts.size)
                write(current)
                writeShort(part.size)
                part.forEach { write(it) }
            }
        }
    }

    fun listFailure(request: Request): ByteArray =
        response(LIST_FAILURE, request.id, request.player) {}

    fun joinStatus(request: Request, status: Int): ByteArray =
        response(JOIN_STATUS, request.id, request.player) { writeByte(status) }

    private fun response(
        op: Int,
        id: UUID,
        player: UUID,
        body: DataOutputStream.() -> Unit,
    ): ByteArray = bytes {
        writeByte(VERSION)
        writeByte(op)
        writeLong(id.mostSignificantBits)
        writeLong(id.leastSignificantBits)
        writeLong(player.mostSignificantBits)
        writeLong(player.leastSignificantBits)
        body()
    }

    private fun bytes(write: DataOutputStream.() -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { it.write() }
        return bytes.toByteArray()
    }
}
