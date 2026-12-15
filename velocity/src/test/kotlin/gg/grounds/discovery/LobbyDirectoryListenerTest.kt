package gg.grounds.discovery

import com.velocitypowered.api.event.Continuation
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.event.player.ServerPreConnectEvent
import com.velocitypowered.api.proxy.ConnectionRequestBuilder
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.server.RegisteredServer
import java.lang.reflect.Proxy
import java.util.HexFormat
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LobbyDirectoryListenerTest {
    private val request = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff")
    private val playerId = UUID.fromString("11223344-5566-7788-99aa-bbccddeeff00")
    private val requestHeader = "00112233445566778899aabbccddeeff112233445566778899aabbccddeeff00"
    private val server = proxy<RegisteredServer> { error("Unexpected server method $it") }
    private val replies = mutableListOf<ByteArray>()
    private val continuation =
        object : Continuation {
            override fun resume() = Unit

            override fun resumeWithException(exception: Throwable) = throw exception
        }
    private var activeSource: ServerConnection? = null
    private var connect: ((RegisteredServer) -> ConnectionRequestBuilder)? = null
    private val player =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Player::class.java)) { _, method, args
            ->
            when (method.name) {
                "isActive" -> true
                "getUniqueId" -> playerId
                "getCurrentServer" -> Optional.ofNullable(activeSource)
                "createConnectionRequest" -> checkNotNull(connect)(args[0] as RegisteredServer)
                else -> error("Unexpected player method ${method.name}")
            }
        } as Player

    @Test
    fun `list fixture binds request and player and retains assigned numbers for each proxy subset`() {
        val current = LobbyDirectoryEntry("uid-a", "lobby-a", 2)
        val remote = LobbyDirectoryEntry("uid-b", "lobby-b", 8)
        val active = connection()
        activeSource = active
        val request = event(active, fixture("0101$requestHeader"))
        listener(LobbyDirectorySnapshot("uid-a", listOf(current, remote)))
            .onPluginMessage(request)
            ?.execute(continuation)
        assertFalse(request.result.isAllowed)
        assertArrayEquals(
            fixture(
                "0102${requestHeader}0000000100057569642d61000200057569642d6100076c6f6262792d610000000200057569642d6200076c6f6262792d6200000008"
            ),
            replies.single(),
        )
        replies.clear()
        listener(LobbyDirectorySnapshot("uid-a", listOf(current)))
            .onPluginMessage(request)
            ?.execute(continuation)
        assertArrayEquals(
            fixture(
                "0102${requestHeader}0000000100057569642d61000100057569642d6100076c6f6262792d6100000002"
            ),
            replies.single(),
        )
    }

    @Test
    fun `old source wrong player and truncated requests are handled without a reply`() {
        val active = connection()
        activeSource = active
        val data = fixture("0101$requestHeader")
        val listener = listener(LobbyDirectorySnapshot(null, emptyList()))
        assertNull(listener.onPluginMessage(event(connection(), data)))
        assertNull(listener.onPluginMessage(event(active, data.copyOf(data.size - 1))))
        data[data.lastIndex] = 3
        assertNull(listener.onPluginMessage(event(active, data)))
        assertTrue(replies.isEmpty())
    }

    @Test
    fun `a reused server name only resolves the new UID and the stale click gets unavailable`() {
        val active = connection()
        activeSource = active
        val current = LobbyDirectoryEntry("uid-b", "lobby-a", 2)
        val listener = listener(LobbyDirectorySnapshot(null, listOf(current)))
        listener
            .onPluginMessage(event(active, fixture("0103${requestHeader}00057569642d61")))
            ?.execute(continuation)
        assertArrayEquals(fixture("0104${requestHeader}01"), replies.single())
    }

    @Test
    fun `an explicit join cancels a pre-connect rewrite to another backend`() {
        val active = connection()
        activeSource = active
        val selected = proxy<RegisteredServer> { error("Unexpected selected server method $it") }
        val fallback = proxy<RegisteredServer> { error("Unexpected fallback server method $it") }
        val listener = LobbyDirectoryListener({ true }, { null }, { selected })
        connect = { target ->
            assertTrue(target === selected)
            proxy<ConnectionRequestBuilder> {
                check(it == "connect")
                val preConnect = ServerPreConnectEvent(player, selected, server)
                preConnect.result = ServerPreConnectEvent.ServerResult.allowed(fallback)
                listener.onServerPreConnect(preConnect)
                assertFalse(preConnect.result.isAllowed)
                CompletableFuture.failedFuture<ConnectionRequestBuilder.Result>(
                    IllegalStateException("cancelled")
                )
            }
        }
        listener
            .onPluginMessage(event(active, fixture("0103${requestHeader}00057569642d62")))
            ?.execute(continuation)
        assertArrayEquals(fixture("0104${requestHeader}02"), replies.single())
    }

    @Test
    fun `large lists are split into complete bounded parts with the same request ID`() {
        val entries = (1..210).map { LobbyDirectoryEntry("uid-$it", "lobby-$it", it) }
        val parts =
            LobbyDirectoryWire.list(request, playerId, LobbyDirectorySnapshot(null, entries))
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.size <= 24 * 1024 })
        parts.forEachIndexed { index, part ->
            val header = part.copyOfRange(0, 34)
            assertArrayEquals(fixture("0102$requestHeader"), header)
            assertEquals(index, part[35].toInt())
            assertEquals(parts.size, part[37].toInt())
        }
    }

    private fun listener(snapshot: LobbyDirectorySnapshot) =
        LobbyDirectoryListener(
            isLobby = { it === server },
            list = { snapshot },
            find = { uid ->
                check(snapshot.entries.none { it.uid == uid })
                null
            },
        )

    private fun event(source: ServerConnection, data: ByteArray) =
        PluginMessageEvent(source, player, LobbyDirectoryListener.CHANNEL, data)

    private fun connection() =
        proxy<ServerConnection> {
            when (it) {
                "getServer" -> server
                "getPlayer" -> player
                "sendPluginMessage" -> true
                else -> error("Unexpected connection method $it")
            }
        }

    private inline fun <reified T> proxy(crossinline handler: (String) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, args ->
            if (method.name == "sendPluginMessage") replies += args[1] as ByteArray
            handler(method.name)
        } as T

    private fun fixture(hex: String): ByteArray = HexFormat.of().parseHex(hex)
}
