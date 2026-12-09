package com.dchernykh.trainingrecorder.core.sync

import com.dchernykh.trainingrecorder.core.connector.CredentialContract
import com.dchernykh.trainingrecorder.core.connector.StravaProtocol
import com.dchernykh.trainingrecorder.core.workout.UploadState
import com.dchernykh.trainingrecorder.core.workout.WorkoutSummary
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What each ride is owed, by the rider's connections as the watch last heard
 * them - applied to every delivery from the phone and to every ride saved.
 *
 * The case that made this one rule rather than two: the watch has heard that
 * Strava was disconnected, the rider connects it again while the watch is out
 * of reach, and goes for a ride. The watch saves that ride as not for Strava.
 * When it finally hears of the reconnection, the ride has to go - the dialog
 * promised "only workouts recorded from then on", and this is one of them.
 */
class FollowConnectionsTest {
    /** When the rider pressed Connect on the phone again. */
    private val reconnectedAt = 1_782_259_241_017L

    private val day = 86_400_000L

    private fun ride(
        id: String,
        startedAt: Long,
        strava: UploadState,
    ) = WorkoutSummary(
        id = id,
        sportTypeId = "cycling_road",
        startedAtEpochMs = startedAt,
        durationSeconds = 5_412,
        distanceMeters = 41_380.0,
        fileSizeBytes = 213_000,
        uploads = mapOf(StravaProtocol.ID to strava),
    )

    private val reconnected =
        mapOf(
            StravaProtocol.ID to
                mapOf(
                    StravaProtocol.ACCESS_TOKEN to "strava-token",
                    CredentialContract.OWED_FROM to reconnectedAt.toString(),
                ),
        )

    private val disconnected =
        mapOf(StravaProtocol.ID to mapOf(CredentialContract.DISCONNECTED_AT to (reconnectedAt + 3 * day).toString()))

    private fun stravaStates(
        rides: List<WorkoutSummary>,
        credentials: Map<String, Map<String, String>>,
    ) = UploadQueue.followConnections(rides, credentials).map { it.uploads[StravaProtocol.ID] }

    @Test
    fun aReconnectionHeardLateSendsWhatWasRecordedSinceAndNothingBefore() {
        val lastWeek = ride("ride-1", reconnectedAt - 6 * day - 3_604_117, UploadState.PENDING)
        // Saved while the watch still thought Strava was disconnected.
        val thisEvening = ride("ride-2", reconnectedAt + 2_431_880, UploadState.SKIPPED)
        val alreadyThere = ride("ride-3", reconnectedAt + day + 912_004, UploadState.UPLOADED)

        assertEquals(
            listOf(UploadState.SKIPPED, UploadState.PENDING, UploadState.UPLOADED),
            stravaStates(listOf(lastWeek, thisEvening, alreadyThere), reconnected),
        )
    }

    @Test
    fun aRideThatStartedBeforeTheReconnectionIsNotOwedHoweverItIsSaved() {
        // Started five minutes before the rider pressed Connect, saved after
        // the watch had heard. Saving applies the same rule a delivery does,
        // so the answer no longer depends on which reached the watch first.
        val spanning = ride("ride-1", reconnectedAt - 301_442, UploadState.PENDING)

        assertEquals(listOf(UploadState.SKIPPED), stravaStates(listOf(spanning), reconnected))
    }

    @Test
    fun aSecondDisconnectionSkipsEverythingNotYetSentAgain() {
        val sinceTheReconnection = ride("ride-1", reconnectedAt + day + 77_310, UploadState.PENDING)

        assertEquals(listOf(UploadState.SKIPPED), stravaStates(listOf(sinceTheReconnection), disconnected))
    }

    @Test
    fun aServiceNeverSetUpKeepsItsBacklog() {
        // Nothing about Strava at all: the rider has not got round to it, and
        // these rides go the day they do.
        val waiting = ride("ride-1", reconnectedAt - 2 * day + 1_204_551, UploadState.PENDING)

        assertEquals(listOf(UploadState.PENDING), stravaStates(listOf(waiting), emptyMap()))
    }

    @Test
    fun applyingItAgainChangesNothing() {
        // It runs on every delivery, including the many that bring nothing new.
        val rides =
            listOf(
                ride("ride-1", reconnectedAt - day, UploadState.PENDING),
                ride("ride-2", reconnectedAt + day, UploadState.SKIPPED),
            )
        val once = UploadQueue.followConnections(rides, reconnected)

        assertEquals(once, UploadQueue.followConnections(once, reconnected))
    }
}
