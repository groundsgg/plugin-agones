package gg.grounds.discovery

import io.nats.client.Nats
import io.nats.client.Options
import io.nats.client.api.KeyValueConfiguration
import io.nats.client.api.StorageType
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

@EnabledIfEnvironmentVariable(named = "LOBBY_TEST_NATS_URL", matches = ".+")
class JetStreamLobbyStoreTest {
    private val stage = LobbyNumbers.Scope("stage", "eu")
    private val url = System.getenv("LOBBY_TEST_NATS_URL")
    private val config = LobbyNumberConfig(stage, "nbg", url, "lobby_numbers")

    @Test
    fun `both proxies converge through restricted KV and broker restarts preserve assignments`() {
        val adminUrl = System.getenv("LOBBY_TEST_NATS_ADMIN_URL")
        val verifyRestart = System.getenv("LOBBY_TEST_NATS_VERIFY_RESTART") == "1"
        Nats.connect(adminUrl).use { admin ->
            val buckets = admin.keyValueManagement()
            if (!verifyRestart) {
                // A missing bucket is unavailable, while an absent key in a valid bucket is empty.
                JetStreamLobbyStore(config).use { store ->
                    assertThrows(IOException::class.java) { store.read(stage) }
                }
                buckets.create(
                    KeyValueConfiguration.builder()
                        .name(config.bucket)
                        .storageType(StorageType.File)
                        .maxHistoryPerKey(1)
                        .build()
                )
            }
        }
        JetStreamLobbyStore(config).use { first ->
            JetStreamLobbyStore(config).use { second ->
                if (verifyRestart) {
                    assertEquals(
                        mapOf("a" to 1, "b" to 2, "c" to 3),
                        first.read(stage).assignments.mapValues { it.value.number },
                    )
                    return
                }
                assertEquals(LobbyNumbers.Snapshot(0, emptyMap()), first.read(stage))
                val bothRead = CountDownLatch(2)
                val threads = Executors.newFixedThreadPool(2)
                try {
                    val assignments =
                        listOf(first, second)
                            .mapIndexed { index, store ->
                                threads.submit<Map<String, LobbyNumbers.Assignment>> {
                                    LobbyNumbers(store).reconcile(stage, "nbg", "stage") {
                                        bothRead.countDown()
                                        assertTrue(bothRead.await(5, TimeUnit.SECONDS))
                                        val items =
                                            if (index == 0) listOf("a", "b", "c")
                                            else listOf("c", "b", "a")
                                        LobbyNumbers.InventoryResult(
                                            items.map { LobbyNumbers.Instance(it, it, null, true) }
                                        )
                                    }
                                }
                            }
                            .map {
                                it.get(10, TimeUnit.SECONDS).mapValues { assignment ->
                                    assignment.value.number
                                }
                            }
                    assertEquals(List(2) { mapOf("a" to 1, "b" to 2, "c" to 3) }, assignments)
                } finally {
                    threads.shutdownNow()
                }
            }
        }

        val options = Options.Builder().server(url).inboxPrefix(config.inboxPrefix).build()
        Nats.connect(options).use { proxy ->
            val timeout = Duration.ofMillis(250)
            assertNull(
                proxy.request(
                    "\$JS.API.DIRECT.GET.KV_lobby_numbers.\$KV.lobby_numbers.scope.stage.na",
                    null,
                    timeout,
                )
            )
            assertNull(proxy.request("\$KV.lobby_numbers.scope.stage.na", byteArrayOf(1), timeout))
            assertNull(proxy.request("\$JS.API.STREAM.MSG.GET.KV_lobby_numbers", null, timeout))
            assertNull(proxy.request("\$JS.API.STREAM.INFO.KV_lobby_numbers", null, timeout))
        }
    }
}
