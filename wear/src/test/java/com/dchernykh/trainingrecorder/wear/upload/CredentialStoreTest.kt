package com.dchernykh.trainingrecorder.wear.upload

import com.dchernykh.trainingrecorder.core.connector.CredentialContract
import com.dchernykh.trainingrecorder.core.connector.StravaProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Two writers that start before a Disconnect and finish after it.
 *
 * Both would write what they had read, which was the service still connected:
 * the watch would go on uploading for a rider who had turned it off, while the
 * phone said it was disconnected.
 */
class CredentialStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val connected =
        mapOf(
            StravaProtocol.ACCESS_TOKEN to "strava-token",
            StravaProtocol.REFRESH_TOKEN to "strava-refresh",
            StravaProtocol.CLIENT_ID to "12345",
            StravaProtocol.CLIENT_SECRET to "shh",
        )
    private val disconnected = mapOf(CredentialContract.DISCONNECTED_AT to "1782000000000")

    private fun payload(strava: Map<String, String>) = CredentialContract.encode(mapOf(StravaProtocol.ID to strava))

    private fun store() = CredentialStore(File(folder.root, "credentials.json"))

    @Test
    fun aTokenRenewedAcrossTheDisconnectionIsNotWrittenBack() {
        val store = store()
        store.write(payload(connected))
        // The upload worker has read the token and is renewing it when the
        // rider presses Disconnect.
        store.write(payload(disconnected))

        store.renew(StravaProtocol.ID, connected + (StravaProtocol.ACCESS_TOKEN to "renewed"))

        assertEquals(setOf(StravaProtocol.ID), CredentialContract.disconnected(store.read()))
        assertFalse(CredentialContract.isConnected(store.read().getValue(StravaProtocol.ID)))
    }

    @Test
    fun aRenewalWhileStillConnectedIsKept() {
        val store = store()
        store.write(payload(connected))

        store.renew(StravaProtocol.ID, connected + (StravaProtocol.ACCESS_TOKEN to "renewed"))

        assertEquals("renewed", store.read().getValue(StravaProtocol.ID)[StravaProtocol.ACCESS_TOKEN])
    }

    @Test
    fun aPullOvertakenByADeliveryIsDropped() {
        val store = store()
        store.write(payload(connected))
        // The app starts and fetches what the phone published, a moment
        // before the listener applies the Disconnect.
        val fetchedAt = store.revision()
        val fetched = payload(connected)
        store.write(payload(disconnected))

        store.writeUnlessChangedSince(fetchedAt, fetched)

        assertEquals(setOf(StravaProtocol.ID), CredentialContract.disconnected(store.read()))
    }

    @Test
    fun aTokenTheWatchRenewedOutlivesThePhoneSendingItsOldOneAgain() {
        // The phone never hears of the renewal, and sends its stale copy on
        // every app start and every save of any credential.
        val store = store()
        store.write(payload(connected))
        val renewed =
            connected + (StravaProtocol.ACCESS_TOKEN to "renewed") + (StravaProtocol.REFRESH_TOKEN to "rotated")
        store.renew(StravaProtocol.ID, renewed)

        val changed = store.write(payload(connected))

        assertEquals(renewed, store.read()[StravaProtocol.ID])
        assertEquals("nothing new, so no ride gets ten more attempts", emptySet<String>(), changed)
    }

    @Test
    fun somethingNewFromThePhoneStillReplacesIt() {
        val store = store()
        store.write(payload(connected))
        store.renew(StravaProtocol.ID, connected + (StravaProtocol.ACCESS_TOKEN to "renewed"))
        // The rider connected Strava again on the phone.
        val reconnected = connected + (StravaProtocol.ACCESS_TOKEN to "from-a-new-sign-in")

        val changed = store.write(payload(reconnected))

        assertEquals(reconnected, store.read()[StravaProtocol.ID])
        assertEquals(setOf(StravaProtocol.ID), changed)
    }

    @Test
    fun aPullNothingOvertookIsWritten() {
        val store = store()
        val fetchedAt = store.revision()

        store.writeUnlessChangedSince(fetchedAt, payload(connected))

        assertEquals(connected, store.read()[StravaProtocol.ID])
    }
}
