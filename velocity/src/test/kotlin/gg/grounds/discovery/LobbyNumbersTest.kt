package gg.grounds.discovery

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LobbyNumbersTest {
    private val stage = LobbyNumbers.Scope("stage", "eu")
    private val store = MemoryStore()
    private val first = LobbyNumbers(store)
    private val second = LobbyNumbers(store)

    @Test
    fun `scale down closes gaps and keeps every number still in range`() {
        first.reconcile(stage, "nbg", "stage") { inventory("a", "b", "c") }
        val remaining = second.reconcile(stage, "nbg", "stage") { inventory("b", "c") }
        assertEquals(mapOf("b" to 2, "c" to 1), remaining.mapValues { it.value.number })
        assertEquals(remaining, store.read(stage).assignments)
        val single = first.reconcile(stage, "nbg", "stage") { inventory("b") }
        assertEquals(1, single.getValue("b").number)
    }

    @Test
    fun `visible targets fill gaps without changing their identities or stored numbers`() {
        val all = first.reconcile(stage, "nbg", "stage") { inventory("a", "b", "c", "d", "e") }
        val visible = all.values.filter { it.uid in listOf("b", "d", "e") }
        val compact = visible.reversed().continuousNumbers()
        assertEquals(listOf(1, 2, 3), compact.map { it.number })
        assertEquals(listOf("d", "b", "e"), compact.map { it.uid })
        assertEquals(compact, visible.continuousNumbers())
        assertTrue(emptyList<LobbyNumbers.Assignment>().continuousNumbers().isEmpty())
        assertEquals(all, store.read(stage).assignments)
    }

    @Test
    fun `opposite observations by concurrent proxies converge and reuse only the released number`() {
        val insideFirstRead = CountDownLatch(1)
        val secondHasWritten = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            var reads = 0
            val concurrent =
                executor.submit<Map<String, LobbyNumbers.Assignment>> {
                    first.reconcile(stage, "nbg", "stage") {
                        if (reads++ == 0) {
                            insideFirstRead.countDown()
                            check(secondHasWritten.await(5, TimeUnit.SECONDS))
                        }
                        inventory("c", "b", "a")
                    }
                }
            assertTrue(insideFirstRead.await(5, TimeUnit.SECONDS))
            val winning = second.reconcile(stage, "nbg", "stage") { inventory("a", "b", "c") }
            secondHasWritten.countDown()
            assertEquals(mapOf("a" to 1, "b" to 2, "c" to 3), winning.mapValues { it.value.number })
            assertEquals(winning, concurrent.get(5, TimeUnit.SECONDS))
            assertEquals(2, reads)

            val restarted = LobbyNumbers(store)
            assertEquals(
                winning,
                restarted.reconcile(stage, "nbg", "stage") { inventory("c", "a", "b") },
            )
            assertEquals(
                mapOf("a" to 1, "d" to 2, "c" to 3),
                restarted
                    .reconcile(stage, "nbg", "stage") { inventory("c", "a", "d") }
                    .mapValues { it.value.number },
            )
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `a late observation cannot undo a replacement with the same server name`() {
        first.reconcile(stage, "nbg", "stage") { inventory("a", "b", "c") }
        var attempts = 0
        val result =
            first.reconcile(stage, "nbg", "stage") {
                if (attempts++ == 0) {
                    second.reconcile(stage, "nbg", "stage") { inventory("a", "b-new", "c") }
                    inventory("a", "c")
                } else {
                    inventory("a", "b-new", "c")
                }
            }
        assertEquals(2, result["b-new"]?.number)
        assertEquals("b", result["b-new"]?.name)
        assertTrue("b" !in result)
    }

    @Test
    fun `a complete inventory cannot remove assignments from another namespace, zone, or scope`() {
        first.reconcile(stage, "nbg", "stage") { inventory("a") }
        val zones = second.reconcile(stage, "ams", "stage") { inventory("b") }
        assertEquals(mapOf("a" to 1, "b" to 2), zones.mapValues { it.value.number })
        assertEquals(zones, second.reconcile(stage, "nbg", "other") { inventory() })
        assertEquals(
            1,
            first
                .reconcile(stage.copy(region = "na"), "nbg", "stage") { inventory("c") }
                .getValue("c")
                .number,
        )
        assertEquals(
            1,
            first
                .reconcile(stage.copy(environment = "prod"), "nbg", "stage") { inventory("d") }
                .getValue("d")
                .number,
        )
    }

    @Test
    fun `timeout leaves prior numbers reserved while a live instance without a lobby label stays reserved`() {
        first.reconcile(stage, "nbg", "stage") { inventory("a", "b") }
        assertThrows(IOException::class.java) {
            first.reconcile(stage, "nbg", "stage") { throw IOException("timeout") }
        }
        val complete = inventory("a", "b", "c")
        val result =
            second.reconcile(stage, "nbg", "stage") {
                complete.copy(servers = complete.servers.map { it.copy(lobby = it.uid != "b") })
            }
        assertEquals(mapOf("a" to 1, "b" to 2, "c" to 3), result.mapValues { it.value.number })
    }

    @Test
    fun `a partial Kubernetes list or missing UID cannot release an assignment`() {
        val valid =
            GameServerList(
                items = listOf(GameServer(Metadata(name = "a", namespace = "stage", uid = "a"))),
                metadata = ListMetadata(resourceVersion = "123"),
            )
        assertThrows(IOException::class.java) {
            valid
                .copy(metadata = ListMetadata(resourceVersion = "123", continuation = "next"))
                .completeInventory("stage") { true }
        }
        assertThrows(IOException::class.java) {
            valid
                .copy(items = listOf(GameServer(Metadata(name = "a", namespace = "stage"))))
                .completeInventory("stage") { true }
        }
        assertEquals(inventory("a"), valid.completeInventory("stage") { true })
    }

    private fun inventory(vararg uids: String) =
        LobbyNumbers.InventoryResult(
            uids.map { LobbyNumbers.Instance(it.substringBefore('-'), it, null, true) }
        )

    private class MemoryStore : LobbyNumbers.Store {
        private val states = mutableMapOf<LobbyNumbers.Scope, LobbyNumbers.Snapshot>()

        @Synchronized
        override fun read(scope: LobbyNumbers.Scope) =
            states[scope] ?: LobbyNumbers.Snapshot(0, emptyMap())

        @Synchronized
        override fun write(scope: LobbyNumbers.Scope, snapshot: LobbyNumbers.Snapshot): Boolean {
            val revision = read(scope).revision
            if (revision != snapshot.revision) return false
            states[scope] = snapshot.copy(revision = revision + 1)
            return true
        }
    }
}
