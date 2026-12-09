package com.dchernykh.trainingrecorder.core.sync

import com.dchernykh.trainingrecorder.core.workout.UploadState
import com.dchernykh.trainingrecorder.core.workout.WorkoutSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What disconnecting a service does to the rides it has not taken.
 *
 * The complaint this answers: Strava's credentials removed on the phone, and
 * every ride in the history still saying "strava - waiting to upload" for a
 * service the rider had deliberately turned off.
 */
class UploadAbandonTest {
    private val start = 1_782_000_000_000L

    private fun ride(
        id: String,
        uploads: Map<String, UploadState>,
        startedAt: Long = start,
    ) = WorkoutSummary(
        id = id,
        sportTypeId = "cycling_road",
        startedAtEpochMs = startedAt,
        durationSeconds = 5_412,
        distanceMeters = 41_380.0,
        fileSizeBytes = 213_000,
        uploads = uploads,
        uploadAttempts = uploads.keys.associateWith { 4 },
        uploadAttemptedAt = uploads.keys.associateWith { start + 7_000_000 },
        uploadReasons = uploads.keys.associateWith { "HTTP 401; Authorization Error" },
    )

    @Test
    fun aRideWaitingForTheServiceStopsWaiting() {
        val waiting = ride("ride-1", mapOf("strava" to UploadState.PENDING))

        val abandoned = UploadQueue.abandon(listOf(waiting), setOf("strava")).single()

        assertEquals(UploadState.SKIPPED, abandoned.uploads["strava"])
        assertNull(abandoned.uploadAttempts["strava"], "the attempts were against a connection that is gone")
        assertNull(abandoned.uploadReasons["strava"], "and so was the reason they failed")
    }

    @Test
    fun reconnectingDoesNotSendTheBacklog() {
        // A rider who turned Strava off because Garmin forwards their rides
        // there already would otherwise get every one of them twice.
        val abandoned =
            UploadQueue.abandon(
                listOf(ride("ride-1", mapOf("strava" to UploadState.PENDING))),
                setOf("strava"),
            )

        assertTrue(UploadQueue.from(abandoned, setOf("strava")).isEmpty())
        assertEquals(abandoned, UploadQueue.reinstate(abandoned, setOf("strava")), "nor does a fresh authorization")
    }

    @Test
    fun aRideNeverOfferedToTheServiceIsSkippedToo() {
        val unoffered = ride("ride-1", emptyMap())

        val abandoned = UploadQueue.abandon(listOf(unoffered), setOf("strava")).single()

        assertEquals(mapOf("strava" to UploadState.SKIPPED), abandoned.uploads)
    }

    @Test
    fun whatTheServiceAlreadyHasIsLeftAsItWas() {
        val delivered = ride("ride-1", mapOf("strava" to UploadState.UPLOADED))

        assertEquals(listOf(delivered), UploadQueue.abandon(listOf(delivered), setOf("strava")))
    }

    @Test
    fun anUploadUnderWayWhenTheRiderDisconnectsCannotPutTheRideBack() {
        // It still finishes. Refused or retryable, writing that down would say
        // "waiting to upload" again, and send the ride on reconnecting.
        assertFalse(UploadQueue.mayRecord(UploadState.SKIPPED, UploadState.PENDING))
        assertFalse(UploadQueue.mayRecord(UploadState.SKIPPED, UploadState.FAILED))
        assertTrue(UploadQueue.mayRecord(UploadState.SKIPPED, UploadState.UPLOADED), "taken is taken")
        assertTrue(UploadQueue.mayRecord(UploadState.PENDING, UploadState.FAILED), "anything else is as before")
        assertTrue(UploadQueue.mayRecord(null, UploadState.PENDING))
    }

    @Test
    fun aReconnectedServiceIsOwedOnlyWhatWasRecordedAfterIt() {
        // The watch was out of reach for the whole disconnection and only hears
        // that Strava is connected again, as of 18:42 on the phone.
        val reconnectedAt = start + 3 * 86_400_000L + 41_017
        val lastWeek = ride("ride-1", mapOf("strava" to UploadState.PENDING))
        val thisEvening = ride("ride-2", mapOf("strava" to UploadState.PENDING), startedAt = reconnectedAt + 1_312_480)

        val abandoned = UploadQueue.abandon(listOf(lastWeek, thisEvening), setOf("strava"), reconnectedAt)

        assertEquals(listOf(UploadState.SKIPPED, UploadState.PENDING), abandoned.map { it.uploads["strava"] })
    }

    @Test
    fun anUploadAlreadyQueuedIsNoLongerOwedOnceAbandoned() {
        // The pass built its queue while the ride was waiting; the phone's
        // delivery took it off Strava a moment later. The worker asks again
        // right before the upload, and this is the answer it gets.
        val waiting = ride("ride-1", mapOf("strava" to UploadState.PENDING))
        assertTrue(UploadQueue.isOwed(waiting, "strava"))

        val abandoned = UploadQueue.abandon(listOf(waiting), setOf("strava")).single()

        assertFalse(UploadQueue.isOwed(abandoned, "strava"))
    }

    @Test
    fun theOtherServiceCarriesOn() {
        val both = ride("ride-1", mapOf("strava" to UploadState.PENDING, "garmin" to UploadState.PENDING))

        val abandoned = UploadQueue.abandon(listOf(both), setOf("strava")).single()

        assertEquals(UploadState.PENDING, abandoned.uploads["garmin"])
        assertEquals(4, abandoned.uploadAttempts["garmin"], "its backoff is not reset by someone else's disconnection")
        assertEquals(
            listOf("garmin"),
            UploadQueue.from(listOf(abandoned), setOf("garmin", "strava")).map { it.connectorId },
        )
    }
}
