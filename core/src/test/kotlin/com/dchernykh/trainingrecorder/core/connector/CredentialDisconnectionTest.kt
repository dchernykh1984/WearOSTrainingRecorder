package com.dchernykh.trainingrecorder.core.connector

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * How a disconnection travels from the phone to the watch.
 *
 * Said outright, because the alternative - the watch inferring it from a
 * service going missing - mistook three ordinary things for it: a Garmin login
 * typed but never signed in, credentials an older version stored, and a new
 * phone that has connected one service but not yet the other. Each of those
 * has rides waiting that are owed the day the service is connected.
 */
class CredentialDisconnectionTest {
    private val pressed = 1_782_000_000_000L.toString()

    @Test
    fun aDisconnectedServiceIsSentAsThatAndNothingElse() {
        // The rider's Garmin login and password stay on the phone after
        // Disconnect, so they can connect again with one tap - and stay there.
        val stored =
            mapOf(
                GarminProtocol.ID to
                    mapOf(
                        GarminProtocol.LOGIN to "rider@example.com",
                        GarminProtocol.PASSWORD to "hunter2",
                        CredentialContract.DISCONNECTED_AT to pressed,
                    ),
            )

        val published = CredentialContract.publishable(stored)

        assertEquals(mapOf(GarminProtocol.ID to mapOf(CredentialContract.DISCONNECTED_AT to pressed)), published)
        assertFalse(CredentialContract.encode(published).contains("hunter2"))
    }

    @Test
    fun onlyTheMarkerMakesAServiceDisconnected() {
        val olderVersionStored =
            mapOf(
                // A Garmin login typed but never signed in, with the login and
                // password stripped for the watch.
                GarminProtocol.ID to emptyMap(),
                // A Strava application whose authorization never finished.
                StravaProtocol.ID to mapOf(StravaProtocol.CLIENT_ID to "12345", StravaProtocol.CLIENT_SECRET to "shh"),
            )

        assertEquals(emptySet(), CredentialContract.disconnected(olderVersionStored))
        assertEquals(
            setOf(GarminProtocol.ID),
            CredentialContract.disconnected(
                olderVersionStored + (GarminProtocol.ID to mapOf(CredentialContract.DISCONNECTED_AT to pressed)),
            ),
        )
    }

    @Test
    fun aReconnectionSaysWhenSoTheWatchCanTellWithoutTheDisconnection() {
        val reconnectedAt = 1_782_259_241_017L
        val stored =
            mapOf(
                StravaProtocol.ID to
                    mapOf(
                        StravaProtocol.ACCESS_TOKEN to "strava-token",
                        CredentialContract.OWED_FROM to reconnectedAt.toString(),
                    ),
                GarminProtocol.ID to mapOf(CredentialContract.DISCONNECTED_AT to pressed),
            )

        assertEquals(stored.getValue(StravaProtocol.ID), CredentialContract.publishable(stored)[StravaProtocol.ID])
        assertEquals(mapOf(StravaProtocol.ID to reconnectedAt), CredentialContract.owedFrom(stored))
    }

    @Test
    fun disconnectIsOfferedForAnythingStoredThatIsNotDisconnectedAlready() {
        val connected = mapOf(StravaProtocol.ACCESS_TOKEN to "strava-token", StravaProtocol.CLIENT_ID to "")
        // The rider cleared the client id and secret; the phone kept nothing
        // else, but the watch may still be uploading with a token it was given.
        val clearedByHand = mapOf(StravaProtocol.CLIENT_ID to "", StravaProtocol.CLIENT_SECRET to "")

        assertEquals(true, CredentialContract.canDisconnect(connected))
        assertEquals(true, CredentialContract.canDisconnect(clearedByHand))
        assertEquals(false, CredentialContract.canDisconnect(emptyMap()), "never set up: nothing to disconnect")
        assertEquals(
            false,
            CredentialContract.canDisconnect(clearedByHand + (CredentialContract.DISCONNECTED_AT to pressed)),
            "already disconnected",
        )
    }

    @Test
    fun aTokenOutranksAMarkerLeftBehind() {
        val reconnected =
            mapOf(
                StravaProtocol.ID to
                    mapOf(StravaProtocol.ACCESS_TOKEN to "strava-token", CredentialContract.DISCONNECTED_AT to pressed),
            )

        assertEquals(emptySet(), CredentialContract.disconnected(reconnected))
    }
}
