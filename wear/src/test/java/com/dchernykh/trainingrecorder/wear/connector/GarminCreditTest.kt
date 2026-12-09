package com.dchernykh.trainingrecorder.wear.connector

import com.dchernykh.trainingrecorder.core.connector.GarminProtocol
import com.dchernykh.trainingrecorder.core.connector.UploadResult
import com.dchernykh.trainingrecorder.core.connector.WorkoutUpload
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

/**
 * The credit in a Garmin activity's notes, and what it must never cost.
 *
 * The bodies and the Location are what Garmin answered a real upload with, as
 * the garth library recorded it. The ride's upload is the job; the notes are a
 * courtesy, so every test here also checks the ride counts as uploaded.
 */
class GarminCreditTest {
    private val upload = WorkoutUpload("ride", "cycling_road", "ride.fit", 5289) { ByteArrayInputStream(byteArrayOf()) }
    private val credentials = mapOf(GarminProtocol.ACCESS_TOKEN to "token")

    private val acceptedForLater =
        """{"detailedImportResult": {"uploadId": 212157427938, "uploadUuid": {"uuid":
        "6e56051d-1dd4-4f2c-b8ba-00a1a7d82eb3"}, "fileName": "ride.fit", "successes": [], "failures": []}}"""
    private val statusLocation =
        "https://connectapi.garmin.com/activity-service/activity/status/1695952699113/6e56051d1dd44f2cb8ba00a1a7d82eb3"
    private val finished =
        """{"detailedImportResult": {"uploadId": 212157427938, "successes":
        [{"internalId": 12129115726, "externalId": null, "messages": null}], "failures": []}}"""
    private val activity = "https://connectapi.garmin.com/activity-service/activity/12129115726"

    private val asked = mutableListOf<String>()
    private val noted = mutableListOf<Pair<String, String>>()
    private val waited = mutableListOf<Long>()

    private fun connector(
        uploadAnswer: HttpUpload.Response,
        statusAnswers: List<HttpUpload.Response> = emptyList(),
    ): GarminConnector {
        val answers = statusAnswers.iterator()
        return GarminConnector(
            postRequest = { _, _, _ -> uploadAnswer },
            getRequest = { url, headers ->
                assertEquals("Bearer token", headers["Authorization"])
                asked += url
                answers.next()
            },
            putRequest = { url, body, headers ->
                assertEquals("Bearer token", headers["Authorization"])
                noted += url to body
                HttpUpload.Response(200, "")
            },
            pause = { waited += it },
        )
    }

    @Test
    fun anUploadGarminFinishedAtOnceIsCreditedAtOnce() =
        runBlocking {
            val result = connector(HttpUpload.Response(201, finished)).upload(upload, credentials)

            assertTrue(result is UploadResult.Success)
            assertEquals(listOf(activity), noted.map { it.first })
            assertTrue("the notes carry the credit", noted.single().second.contains("WearOSTrainingRecorder"))
            assertEquals("nothing to wait for", emptyList<String>(), asked)
        }

    @Test
    fun anAcceptedUploadIsFollowedUntilItIsAnActivity() =
        runBlocking {
            val result =
                connector(
                    HttpUpload.Response(202, acceptedForLater, statusLocation),
                    listOf(
                        HttpUpload.Response(202, ""),
                        HttpUpload.Response(201, "", activity),
                    ),
                ).upload(upload, credentials)

            assertTrue(result is UploadResult.Success)
            assertEquals(listOf(statusLocation, statusLocation), asked)
            assertEquals(listOf(activity), noted.map { it.first })
            assertEquals("a pause before each question", 2, waited.size)
        }

    @Test
    fun theStatusMayAnswerWithTheFinishedBodyInstead() =
        runBlocking {
            connector(
                HttpUpload.Response(202, acceptedForLater, statusLocation),
                listOf(HttpUpload.Response(200, finished)),
            ).upload(upload, credentials)

            assertEquals(listOf(activity), noted.map { it.first })
        }

    @Test
    fun aDuplicateIsNeverCredited() =
        runBlocking {
            // Garmin names the activity it already holds. Nothing says this
            // upload made it, so its notes are not this app's to write - not
            // even if the refusal pointed somewhere that would name one.
            val duplicate =
                """{"detailedImportResult": {"successes": [], "failures": [{"internalId": 12129115726,
                "messages": [{"code": 202, "content": "Duplicate Activity."}]}]}}"""

            val result =
                connector(
                    HttpUpload.Response(409, duplicate, statusLocation),
                    listOf(HttpUpload.Response(201, "", activity)),
                ).upload(upload, credentials)

            assertTrue(result is UploadResult.Success)
            assertEquals(emptyList<String>(), asked)
            assertEquals(emptyList<Pair<String, String>>(), noted)
        }

    @Test
    fun anUploadStillProcessingAfterTheLastLookIsLeftAlone() =
        runBlocking {
            val result =
                connector(
                    HttpUpload.Response(202, acceptedForLater, statusLocation),
                    List(6) { HttpUpload.Response(202, "") },
                ).upload(upload, credentials)

            assertTrue(result is UploadResult.Success)
            assertEquals(6, asked.size)
            assertEquals(emptyList<Pair<String, String>>(), noted)
        }

    @Test
    fun aLocationElsewhereIsNeverSentTheToken() =
        runBlocking {
            connector(
                HttpUpload.Response(202, acceptedForLater, "https://evil.example/activity-service/activity/status/1/a"),
            ).upload(upload, credentials)

            assertEquals(emptyList<String>(), asked)
        }

    @Test
    fun aWorkerStoppedWhileWaitingOnGarminStillCountsTheRideAsUploaded() =
        runBlocking {
            // WorkManager stops the worker - the watch lost its network, say -
            // while the note waits for Garmin to finish. The ride is on Garmin
            // already: counted as a failed attempt it would be sent again,
            // refused as a duplicate, and never credited.
            var counted: UploadResult? = null
            val stopped = Job()
            val worker =
                launch(stopped) {
                    val connector =
                        GarminConnector(
                            postRequest = { _, _, _ -> HttpUpload.Response(202, acceptedForLater, statusLocation) },
                            getRequest = { _, _ -> HttpUpload.Response(202, "") },
                            pause = {
                                stopped.cancel()
                                delay(it)
                            },
                        )
                    counted = connector.upload(upload, credentials)
                }
            worker.join()

            assertEquals(UploadResult.Success(), counted)
        }

    @Test
    fun aCreditThatFailsNeverFailsTheRide() =
        runBlocking {
            // Failed, the queue would upload the ride again - for a note.
            val lostSignal =
                GarminConnector(
                    postRequest = { _, _, _ -> HttpUpload.Response(202, acceptedForLater, statusLocation) },
                    getRequest = { _, _ -> throw IOException("connection reset") },
                    pause = {},
                )
            val refused =
                GarminConnector(
                    postRequest = { _, _, _ -> HttpUpload.Response(201, finished) },
                    putRequest = { _, _, _ -> throw IOException("connection reset") },
                    pause = {},
                )

            assertEquals(UploadResult.Success(), lostSignal.upload(upload, credentials))
            assertEquals(UploadResult.Success(), refused.upload(upload, credentials))
        }
}
