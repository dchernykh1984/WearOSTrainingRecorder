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
     * parameter, so the file-only form needs no Context and the locking below
     * can be tested on a plain JVM.
     */
    constructor(context: Context) : this(File(context.filesDir, "credentials.json"))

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
            writeLocked(payload)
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
    ): Set<String> = synchronized(LOCK) { if (seen == revision) writeLocked(payload) else emptySet() }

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
            writeLocked(CredentialContract.encode(stored + (connectorId to fields)))
        }
    }

    private fun writeLocked(payload: String): Set<String> {
        // Parsed before it replaces anything: a payload we cannot read would
        // otherwise wipe working credentials and leave every upload stuck.
        val incoming = CredentialContract.decode(payload) ?: return emptySet()
        val previous = read()
        val changed = incoming.filter { (connectorId, fields) -> previous[connectorId] != fields }.keys
        revision++
        val temporary = File(file.parentFile, file.name + ".part")
        temporary.writeText(payload)
        // Narrowed before it is moved into place, so the file is never briefly
        // world-readable under its final name.
        temporary.setReadable(false, false)
        temporary.setReadable(true, true)
        temporary.renameTo(file)
        return changed
    }

    /** Per connector id, the credential map that connector expects. */
    fun read(): Map<String, Map<String, String>> =
        if (file.exists()) CredentialContract.decode(file.readText()).orEmpty() else emptyMap()

    /** The services the rider disconnected, whose rides are not for them. */
    fun disconnected(): Set<String> = CredentialContract.disconnected(read())

    fun clear() {
        file.delete()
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
