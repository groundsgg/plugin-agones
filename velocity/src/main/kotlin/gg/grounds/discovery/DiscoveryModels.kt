package gg.grounds.discovery

import com.google.gson.annotations.SerializedName
import java.io.IOException

data class GameServerList(val items: List<GameServer>? = null, val metadata: ListMetadata? = null)

data class ListMetadata(
    val resourceVersion: String? = null,
    @SerializedName("continue") val continuation: String? = null,
    val remainingItemCount: Long? = null,
)

data class GameServer(val metadata: Metadata? = null, val status: Status? = null)

data class Metadata(
    val name: String? = null,
    val labels: Map<String, String> = emptyMap(),
    val namespace: String? = null,
    val uid: String? = null,
    val creationTimestamp: String? = null,
    val deletionTimestamp: String? = null,
)

data class Status(val state: String? = null, val addresses: List<GameServerAddress> = emptyList())

data class GameServerAddress(val address: String? = null, val type: String? = null)

data class GameServerSetList(val items: List<GameServerSet> = emptyList())

data class GameServerSet(val metadata: Metadata? = null, val spec: GameServerSetSpec? = null)

data class GameServerSetSpec(val replicas: Int? = null)

/** Missing identity or a continued list cannot prove that any GameServer was deleted. */
internal fun GameServerList.completeInventory(
    namespace: String,
    isLobby: (Metadata) -> Boolean,
): LobbyNumbers.InventoryResult {
    if (
        metadata?.resourceVersion.isNullOrBlank() ||
            !metadata.continuation.isNullOrEmpty() ||
            (metadata.remainingItemCount ?: 0) != 0L ||
            items == null
    ) {
        throw IOException("Incomplete GameServer inventory")
    }
    val names = mutableSetOf<String>()
    val uids = mutableSetOf<String>()
    return LobbyNumbers.InventoryResult(
        items.map { entry ->
            val identity = entry.metadata
            val name = identity?.name
            val uid = identity?.uid
            if (
                name.isNullOrBlank() ||
                    uid.isNullOrBlank() ||
                    identity.namespace != namespace ||
                    !names.add(name) ||
                    !uids.add(uid)
            ) {
                throw IOException("Invalid identity in GameServer inventory")
            }
            LobbyNumbers.Instance(name, uid, identity.creationTimestamp, isLobby(identity))
        }
    )
}
