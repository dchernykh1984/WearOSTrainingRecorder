package com.dchernykh.trainingrecorder.wear.upload

import android.content.Context
import com.dchernykh.trainingrecorder.core.connector.CredentialContract
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.tasks.await
import java.io.File

/**
 * The access tokens the watch needs to upload, keyed by connector.
 *
 * These are the rider's own credentials for their own accounts - the app ships
 * no keys of its own. They arrive from the phone, which is the only place they
 * are ever entered, and they are kept here because an upload has to work while
 * the phone is at home in a drawer.
 *
 * Stored in the app's private directory, which on Wear OS is covered by
 * file-based encryption and unreadable by other apps. The file is kept separate
 * from the settings for the reason [CredentialContract] gives: settings travel,
 * credentials must not travel with them.
 */
class CredentialStore(
    private val file: File,
) {
    /**
     * The app's own directory. A second constructor rather than a defaulted
     * parameter, so the file-only form needs no Context and the store can be
     * tested on a plain JVM.
     */
    constructor(context: Context) : this(File(context.filesDir, "credentials.json"))

    /**
     * What the phone sent last time, kept beside what the watch uses.
     *
     * The two part as soon as the watch renews a token itself. The phone never
     * hears of that, so its copy goes stale, and it sends the copy again on
     * every app start and every save of any credential at all. Written over
     * what the watch holds, it would put back the token the watch had just
     * replaced - and Garmin hands out a new refresh token with every renewal.
     */
    private val sent = File(file.parentFile, file.nameWithoutExtension + "-phone.json")

    /**
     * Stores what the phone sent, and says which services it changed anything
     * for.
     *
     * The answer matters because a service coming back is what lets the upload
     * queue offer it rides it had written off, and that must happen on a genuine
     * reconnection and not on every delivery. The phone stamps each publish with
     * the time, so the Data Layer hands the watch a fresh item whenever any
     * credential is saved - identical tokens included. Reinstating on the item
     * rather than on the contents would hand a permanently broken service ten
     * more attempts every time the rider touched an unrelated setting, which is
     * the retry loop the give-up rule exists to stop.
     */
    fun write(payload: String): Set<String> =
        synchronized(LOCK) {
            receiveLocked(payload)
        }

    /** A stamp that moves with every write, for [writeUnlessChangedSince]. */
    fun revision(): Int = synchronized(LOCK) { revision }

    /**
     * Writes a payload fetched a moment ago, unless anything has been written
     * since [seen] was read.
     *
     * The pull at start-up fetches what the phone published and then writes
     * it. A delivery the listener applied in between is newer - a Disconnect,
     * say - and writing the fetched copy over it would undo it until the phone
     * next published.
     */
    fun writeUnlessChangedSince(
        seen: Int,
        payload: String,
    ): Set<String> = synchronized(LOCK) { if (seen == revision) receiveLocked(payload) else emptySet() }

    /**
     * Writes back a token the watch renewed by itself, unless the rider has
     * disconnected the service since.
     *
     * A renewal is a network round trip, and a disconnection that arrives
     * during it would otherwise be undone by writing back what was read
     * before: the service connected again on the watch, uploading for a rider
     * who has just turned it off.
     */
    fun renew(
        connectorId: String,
        fields: Map<String, String>,
    ) = synchronized(LOCK) {
        val stored = read()
        if (CredentialContract.isConnected(stored[connectorId].orEmpty())) {
            place(file, CredentialContract.encode(stored + (connectorId to fields)))
            revision++
        }
    }

    private fun receiveLocked(payload: String): Set<String> {
        // Parsed before it replaces anything: a payload we cannot read would
        // otherwise wipe working credentials and leave every upload stuck.
        val incoming = CredentialContract.decode(payload) ?: return emptySet()
        val lastSent = if (sent.exists()) CredentialContract.decode(sent.readText()) else null
        val current = read()
        // A service whose part is what the phone sent last time has nothing new
        // to say, and what the watch holds for it is newer, renewed or not.
        val kept =
            incoming.mapValues { (connectorId, fields) ->
                if (lastSent?.get(connectorId) == fields) current[connectorId] ?: fields else fields
            }
        place(sent, payload)
        place(file, CredentialContract.encode(kept))
        revision++
        // Measured against the phone's last word rather than the watch's own
        // renewals, so sending the same thing again is not a change - each app
        // start would otherwise hand rides that ran out of attempts ten more.
        val before = lastSent ?: current
        return incoming.filter { (connectorId, fields) -> before[connectorId] != fields }.keys
    }

    private fun place(
        target: File,
        text: String,
    ) {
        val temporary = File(target.parentFile, target.name + ".part")
        temporary.writeText(text)
        // Narrowed before it is moved into place, so the file is never briefly
        // world-readable under its final name.
        temporary.setReadable(false, false)
        temporary.setReadable(true, true)
        temporary.renameTo(target)
    }

    /** Per connector id, the credential map that connector expects. */
    fun read(): Map<String, Map<String, String>> =
        if (file.exists()) CredentialContract.decode(file.readText()).orEmpty() else emptyMap()

    fun clear() =
        synchronized(LOCK) {
            file.delete()
            sent.delete()
        }

    companion object {
        /**
         * Shared by every instance, as the listener, the upload worker and the
         * recording screen each make their own over the same file.
         */
        private val LOCK = Any()

        /** Guarded by [LOCK], and shared for the same reason. */
        private var revision = 0

        /**
         * Pulls whatever the phone last published.
         *
         * Needed on a fresh install: the listener only hears *changes*, so a
         * watch set up after the rider connected their services would otherwise
         * have no token and quietly upload nothing.
         */
        suspend fun fetchExisting(context: Context): String? =
            runCatching {
                Wearable
                    .getDataClient(context)
                    .dataItems
                    .await()
                    .firstOrNull { it.uri.path == CredentialContract.PATH }
                    ?.let { DataMapItem.fromDataItem(it).dataMap.getString(CredentialContract.KEY_PAYLOAD) }
            }.getOrNull()
    }
}
