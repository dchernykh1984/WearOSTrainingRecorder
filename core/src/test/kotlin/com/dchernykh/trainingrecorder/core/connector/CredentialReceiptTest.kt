package com.dchernykh.trainingrecorder.core.connector

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What the watch makes of each delivery of credentials from the phone.
 *
 * The phone sends only connected services, so a disconnection arrives as a
 * service going missing. The watch has to notice that once, and then remember
 * it: rides recorded afterwards are owed to a service the rider has not set up
 * yet, and not to one they turned off.
 */
class CredentialReceiptTest {
    private val strava =
        mapOf(
            StravaProtocol.CLIENT_ID to "12345",
            StravaProtocol.CLIENT_SECRET to "shh",
            StravaProtocol.ACCESS_TOKEN to "strava-token",
        )
    private val garmin = mapOf(GarminProtocol.ACCESS_TOKEN to "garmin-token")

    @Test
    fun aServiceThatGoesMissingWasDisconnected() {
        val receipt =
            CredentialContract.receive(
                previous = mapOf(StravaProtocol.ID to strava, GarminProtocol.ID to garmin),
                incoming = mapOf(GarminProtocol.ID to garmin),
            )

        assertEquals(setOf(StravaProtocol.ID), receipt.disconnected)
        assertEquals(emptyMap(), receipt.kept.getValue(StravaProtocol.ID), "remembered, with nothing to upload with")
        assertEquals(emptySet(), receipt.changed, "garmin's tokens are the ones it already had")
    }

    @Test
    fun theDisconnectionIsRememberedAcrossLaterDeliveries() {
        // Garmin's tokens are renewed every few hours, and every renewal is a
        // delivery that does not mention Strava.
        val afterDisconnecting = mapOf(StravaProtocol.ID to emptyMap(), GarminProtocol.ID to garmin)
        val renewed = mapOf(GarminProtocol.ACCESS_TOKEN to "garmin-token-2")

        val receipt = CredentialContract.receive(afterDisconnecting, mapOf(GarminProtocol.ID to renewed))

        assertEquals(emptySet(), receipt.disconnected, "disconnected once, not again on every delivery")
        assertEquals(setOf(StravaProtocol.ID), CredentialContract.disconnected(receipt.kept))
        assertEquals(setOf(GarminProtocol.ID), receipt.changed)
    }

    @Test
    fun reconnectingEndsIt() {
        val receipt =
            CredentialContract.receive(
                previous = mapOf(StravaProtocol.ID to emptyMap()),
                incoming = mapOf(StravaProtocol.ID to strava),
            )

        assertEquals(setOf(StravaProtocol.ID), receipt.changed)
        assertEquals(emptySet(), CredentialContract.disconnected(receipt.kept))
    }

    @Test
    fun aServiceNeverSetUpIsNotADisconnectedOne() {
        // The rides recorded before the rider gets round to Strava are owed to
        // it the day they do, which is only true while Strava stays unknown.
        val receipt = CredentialContract.receive(previous = emptyMap(), incoming = mapOf(GarminProtocol.ID to garmin))

        assertEquals(emptySet(), CredentialContract.disconnected(receipt.kept))
        assertEquals(setOf(GarminProtocol.ID), receipt.kept.keys)
    }

    @Test
    fun theWatchWritingItsOwnRenewedTokensChangesNothingElse() {
        // The upload worker writes back what it read plus a renewed token, so the
        // remembered disconnection is in what it sends.
        val kept = mapOf(StravaProtocol.ID to emptyMap(), GarminProtocol.ID to garmin)
        val renewed = kept + (GarminProtocol.ID to mapOf(GarminProtocol.ACCESS_TOKEN to "garmin-token-2"))

        val receipt = CredentialContract.receive(kept, renewed)

        assertEquals(emptySet(), receipt.disconnected)
        assertEquals(setOf(StravaProtocol.ID), CredentialContract.disconnected(receipt.kept))
    }
}
