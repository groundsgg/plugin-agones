package gg.grounds.discovery

import java.io.IOException

internal class LobbyNumbers(private val store: Store) {
    data class Scope(val environment: String, val region: String) {
        val key = "scope.$environment.$region"
    }

    data class Instance(
        val name: String,
        val uid: String,
        val createdAt: String?,
        val lobby: Boolean,
    )

    data class InventoryResult(val servers: List<Instance>)

    data class Assignment(
        val zone: String,
        val namespace: String,
        val name: String,
        val uid: String,
        val number: Int,
    )

    data class Snapshot(val revision: Long, val assignments: Map<String, Assignment>)

    interface Store {
        fun read(scope: Scope): Snapshot

        fun write(scope: Scope, snapshot: Snapshot): Boolean
    }

    fun reconcile(
        scope: Scope,
        zone: String,
        namespace: String,
        load: () -> InventoryResult,
    ): Map<String, Assignment> {
        repeat(MAX_ATTEMPTS) {
            val snapshot = store.read(scope)
            // Kubernetes must be read after the revision and read again on a CAS conflict.
            val inventory = load().servers.associateBy(Instance::uid)
            val assignments =
                snapshot.assignments
                    .filterValues { assignment ->
                        assignment.zone != zone ||
                            assignment.namespace != namespace ||
                            assignment.uid in inventory
                    }
                    .toMutableMap()
            val used = assignments.values.mapTo(mutableSetOf(), Assignment::number)
            var next = 1
            inventory.values
                .asSequence()
                .filter { it.lobby && it.uid !in assignments }
                .sortedWith(compareBy(Instance::createdAt, Instance::uid))
                .forEach { instance ->
                    while (next in used) next++
                    assignments[instance.uid] =
                        Assignment(zone, namespace, instance.name, instance.uid, next)
                    next++
                }
            if (
                assignments == snapshot.assignments ||
                    store.write(scope, snapshot.copy(assignments = assignments))
            ) {
                return assignments
            }
        }
        throw IOException("Lobby number revision changed on every attempt")
    }

    private companion object {
        const val MAX_ATTEMPTS = 5
    }
}
