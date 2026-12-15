package gg.grounds.discovery

import com.google.gson.Gson
import io.nats.client.Connection
import io.nats.client.JetStreamApiException
import io.nats.client.Nats
import io.nats.client.Options
import io.nats.client.PublishOptions
import io.nats.client.api.KeyValueEntry
import io.nats.client.api.KeyValueOperation
import io.nats.client.api.MessageInfo
import io.nats.client.support.NatsJetStreamConstants.JS_SEQUENCE_TEMPORARILY_UNKNOWN
import io.nats.client.support.NatsJetStreamConstants.JS_WRONG_LAST_SEQUENCE
import io.nats.client.support.Status.NOT_FOUND_CODE
import java.io.IOException
import java.time.Duration

internal class JetStreamLobbyStore(private val config: LobbyNumberConfig) :
    LobbyNumbers.Store, AutoCloseable {
    private val gson = Gson()
    private val stream = "KV_${config.bucket}"
    private var connection: Connection? = null
    private var closed = false

    @Synchronized
    private fun connect(): Connection {
        check(!closed) { "Lobby number store is closed" }
        return connection?.takeUnless { it.status == Connection.Status.CLOSED }
            ?: Nats.connect(
                    Options.Builder()
                        .server(config.natsUrl)
                        .ignoreDiscoveredServers()
                        .connectionTimeout(TIMEOUT)
                        .inboxPrefix(config.inboxPrefix)
                        .build()
                )
                .also { connection = it }
    }

    override fun read(scope: LobbyNumbers.Scope): LobbyNumbers.Snapshot {
        val subject = subject(scope)
        // The high-level KV client requests stream info. Direct get keeps the credential scoped
        // to the single key, including revision reads.
        val reply =
            connect().request("\$JS.API.DIRECT.GET.$stream.$subject", null, TIMEOUT)
                ?: throw IOException("No response from lobby number store")
        if (reply.isStatusMessage) {
            if (reply.status.code == NOT_FOUND_CODE) return LobbyNumbers.Snapshot(0, emptyMap())
            throw IOException(
                "Unexpected response from lobby number store (status=${reply.status.code})"
            )
        }
        val info = MessageInfo(reply, stream, true)
        if (info.stream != stream || info.subject != subject || info.seq <= 0) {
            throw IOException("Invalid lobby number store response metadata")
        }
        val entry = KeyValueEntry(info)
        if (entry.operation != KeyValueOperation.PUT) {
            throw IOException("Lobby number store key has been deleted")
        }
        val assignments =
            gson.fromJson(entry.valueAsString, Array<LobbyNumbers.Assignment>::class.java)
                ?: throw IOException("Missing lobby assignment payload")
        val byUid = assignments.associateBy(LobbyNumbers.Assignment::uid)
        if (
            byUid.size != assignments.size ||
                assignments.map { it.number }.toSet().size != assignments.size ||
                assignments.any {
                    it.number <= 0 ||
                        it.uid.isNullOrBlank() ||
                        it.name.isNullOrBlank() ||
                        it.zone.isNullOrBlank() ||
                        it.namespace.isNullOrBlank()
                }
        ) {
            throw IOException("Invalid lobby assignments in store")
        }
        return LobbyNumbers.Snapshot(entry.revision, byUid)
    }

    override fun write(scope: LobbyNumbers.Scope, snapshot: LobbyNumbers.Snapshot): Boolean =
        try {
            val options =
                PublishOptions.builder()
                    .expectedStream(stream)
                    .streamTimeout(TIMEOUT)
                    // Revision zero means create only if absent.
                    .expectedLastSubjectSequence(snapshot.revision)
                    .build()
            val value = gson.toJson(snapshot.assignments.values.sortedBy { it.number })
            connect()
                .jetStream()
                .publish(subject(scope), value.toByteArray(Charsets.UTF_8), options)
            true
        } catch (error: JetStreamApiException) {
            if (
                error.apiErrorCode != JS_WRONG_LAST_SEQUENCE &&
                    error.apiErrorCode != JS_SEQUENCE_TEMPORARILY_UNKNOWN
            )
                throw error
            false
        }

    private fun subject(scope: LobbyNumbers.Scope): String = "\$KV.${config.bucket}.${scope.key}"

    @Synchronized
    override fun close() {
        closed = true
        connection?.close()
    }

    private companion object {
        val TIMEOUT: Duration = Duration.ofSeconds(2)
    }
}
