package com.dchernykh.trainingrecorder.core.connector

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * How the phone hands the watch the rider's own service credentials.
 *
 * Separate from [com.dchernykh.trainingrecorder.core.datalayer.SyncContract] on
 * purpose. Settings are copied around freely - dumped while debugging, logged,
 * sent in a bug report - and a token that rides along in a settings payload is a
 * token that leaks. Keeping them on their own path means the two can be handled
 * with the care each deserves.
 *
 * The app ships no keys of its own: every value here belongs to the rider, for
 * their own account, entered once on the phone.
 */
object CredentialContract {
    /** The Data Layer path the phone publishes on and the watch listens to. */
    const val PATH = "/credentials"

    const val KEY_PAYLOAD = "payload"

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * What the watch is allowed to be told.
     *
     * The Garmin login and password are stripped. The watch uploads with a
     * token and has no use for a password, and a password copied onto a second
     * device is a second device it can be taken from - which is the whole
     * reason the sign-in happens on the phone.
     *
     * A service the rider disconnected is sent as [DISCONNECTED_AT] and nothing
     * else - its tokens are gone, and what the rider typed stays here. One that
     * is neither connected nor disconnected, such as a Strava application whose
     * authorization never finished, is not sent at all: the watch can do
     * nothing with it.
     *
     * Here, in one place, because the phone now publishes from two: the rider
     * pressing Connect, and the worker that signs in again on its own when a
     * session dies. Two copies of this rule is how a third secret field gets
     * added to one of them and leaks from the other.
     */
    fun publishable(credentials: Map<String, Map<String, String>>): Map<String, Map<String, String>> =
        credentials
            .mapValues { (connectorId, fields) ->
                when {
                    isConnected(fields) && connectorId == GarminProtocol.ID ->
                        fields - GarminProtocol.LOGIN - GarminProtocol.PASSWORD
                    isConnected(fields) -> fields
                    isDisconnected(fields) -> mapOf(DISCONNECTED_AT to fields.getValue(DISCONNECTED_AT))
                    else -> emptyMap()
                }
            }.filterValues { it.isNotEmpty() }

    /**
     * Whether a service has a token to upload with. Both keep it under the same
     * key, and it is the one thing Disconnect takes away.
     */
    fun isConnected(fields: Map<String, String>): Boolean = !fields[StravaProtocol.ACCESS_TOKEN].isNullOrBlank()

    /**
     * When the rider pressed Disconnect, kept until they connect again.
     *
     * Said outright rather than left for the watch to work out from a service
     * going missing. Missing also describes a Garmin login typed but never
     * signed in, credentials an older version stored, and a new phone that has
     * not connected everything yet - and each of those has rides waiting that
     * are owed the day the service is connected, which a disconnected one's
     * are not.
     */
    const val DISCONNECTED_AT = "disconnected_at"

    fun isDisconnected(fields: Map<String, String>): Boolean = !isConnected(fields) && DISCONNECTED_AT in fields

    /**
     * What a watch app declares when it understands [DISCONNECTED_AT].
     *
     * An older one stops uploading to a disconnected service but keeps its
     * rides waiting, and sends them all the day it is connected again - the
     * opposite of what the phone tells the rider when they press Disconnect.
     * So the phone offers the button only to a watch that says it knows.
     */
    const val DISCONNECT_CAPABILITY = "trainingrecorder_disconnect"

    /** The services the rider has disconnected, whose rides are not for them. */
    fun disconnected(credentials: Map<String, Map<String, String>>): Set<String> =
        credentials.filterValues(::isDisconnected).keys

    /**
     * When a disconnected service was connected again. Rides recorded before
     * it are not owed to the service.
     *
     * The disconnection said so already, but only if the watch heard it. The
     * phone publishes the latest state and nothing in between, so a rider who
     * disconnects and reconnects while the watch is out of reach would have it
     * send the whole backlog the dialog promised it would not.
     */
    const val OWED_FROM = "owed_from"

    /** Per connected service that was once disconnected, when it was connected again. */
    fun owedFrom(credentials: Map<String, Map<String, String>>): Map<String, Long> =
        credentials
            .filterValues(::isConnected)
            .mapNotNull { (id, fields) -> fields[OWED_FROM]?.toLongOrNull()?.let { id to it } }
            .toMap()

    fun encode(credentials: Map<String, Map<String, String>>): String =
        buildJsonObject {
            credentials.forEach { (connectorId, fields) ->
                put(connectorId, buildJsonObject { fields.forEach { (key, value) -> put(key, value) } })
            }
        }.toString()

    /**
     * Null rather than an empty map when the payload cannot be read, so a
     * caller can tell "no credentials" from "something went wrong" - the first
     * is a rider who has not set up a service, the second must not overwrite
     * working credentials with nothing.
     */
    fun decode(payload: String): Map<String, Map<String, String>>? =
        runCatching {
            val root = json.parseToJsonElement(payload) as? JsonObject ?: return null
            root
                .mapNotNull { (connectorId, node) ->
                    val fields = node as? JsonObject ?: return@mapNotNull null
                    connectorId to
                        fields
                            .mapNotNull { (key, value) ->
                                (value as? JsonPrimitive)?.takeIf { it.isString }?.let { key to it.content }
                            }.toMap()
                }.toMap()
        }.getOrNull()

    /**
     * Everything a payload would reveal if it were printed, with the values
     * replaced. Used wherever credentials would otherwise reach a log.
     */
    fun redact(credentials: Map<String, Map<String, String>>): String =
        credentials.entries.joinToString(", ") { (id, fields) ->
            "$id=[${fields.keys.sorted().joinToString(",")}]"
        }
}
