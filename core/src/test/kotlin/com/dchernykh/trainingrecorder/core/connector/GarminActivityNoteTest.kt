package com.dchernykh.trainingrecorder.core.connector

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Finding the activity an upload made, so its notes can carry the credit.
 *
 * The activity is found by following Garmin's own answer about this upload,
 * never by looking for one that starts when the ride did: a rider who also
 * records on a Garmin computer has a second activity starting in the same
 * second, and writing "Recorded with" this app on that one would tell their
 * followers something false.
 */
class GarminActivityNoteTest {
    /** What Garmin answered a real upload with, recorded by the garth library. */
    private val acceptedForLater =
        """
        {"detailedImportResult": {"uploadId": 212157427938, "uploadUuid": {"uuid":
        "6e56051d-1dd4-4f2c-b8ba-00a1a7d82eb3"}, "owner": 2591602, "fileSize": 5289,
        "processingTime": 36, "creationDate": "2023-09-29 01:58:19.113 GMT", "ipAddress":
        null, "fileName": "12129115726_ACTIVITY.fit", "report": null, "successes":
        [], "failures": []}}
        """.trimIndent()

    /** The Location sent with that 202. */
    private val statusLocation =
        "https://connectapi.garmin.com/activity-service/activity/status/1695952699113/6e56051d1dd44f2cb8ba00a1a7d82eb3"

    private val finished =
        """
        {"detailedImportResult": {"uploadId": 212157427938, "successes":
        [{"internalId": 12129115726, "externalId": null, "messages": null}], "failures": []}}
        """.trimIndent()

    @Test
    fun aFinishedUploadNamesItsActivity() {
        assertEquals(12129115726L, GarminProtocol.activityIdFrom(finished))
    }

    @Test
    fun anUploadAcceptedForLaterNamesNothingYet() {
        assertNull(GarminProtocol.activityIdFrom(acceptedForLater))
        assertNull(GarminProtocol.activityIdFrom("<html>Service Unavailable</html>"))
    }

    @Test
    fun anAcceptedUploadSaysWhereToAskAboutIt() {
        assertEquals(statusLocation, GarminProtocol.uploadStatusUrl(statusLocation))
        assertEquals(
            statusLocation,
            GarminProtocol.uploadStatusUrl(statusLocation.removePrefix("https://connectapi.garmin.com")),
            "a relative Location is on the host that sent it",
        )
    }

    @Test
    fun theTokenIsOnlyEverSentWhereItAlreadyGoes() {
        // Whatever uploadStatusUrl returns is fetched with the rider's bearer
        // token, so a Location that leads anywhere else is not followed.
        val elsewhere =
            listOf(
                null,
                "https://evil.example/activity-service/activity/status/1/abc",
                "http://connectapi.garmin.com/activity-service/activity/status/1/abc",
                "https://connectapi.garmin.com:8443/activity-service/activity/status/1/abc",
                "https://someone@connectapi.garmin.com/activity-service/activity/status/1/abc",
                "https://connectapi.garmin.com.evil.example/activity-service/activity/status/1/abc",
                "https://connectapi.garmin.com/activity-service/activity/status/../../../userprofile-service/x",
                "https://connectapi.garmin.com/activity-service/activity/status/" +
                    "%2e%2e/%2e%2e/%2e%2e/userprofile-service/x",
                "https://connectapi.garmin.com/activity-service/activity/status/1/abc?next=https://evil.example",
                "https://connectapi.garmin.com/activity-service/activity/status/",
                "https://connectapi.garmin.com/activity-service/activity/12129115726",
                "not a url at all",
            )

        elsewhere.forEach { location -> assertNull(GarminProtocol.uploadStatusUrl(location), "$location") }
    }

    @Test
    fun aFinishedStatusNamesTheActivityItBecame() {
        val activity = "https://connectapi.garmin.com/activity-service/activity/12129115726"

        assertEquals(12129115726L, GarminProtocol.activityIdFromLocation(activity))
        assertEquals(12129115726L, GarminProtocol.activityIdFromLocation("/activity-service/activity/12129115726"))
        assertNull(GarminProtocol.activityIdFromLocation(statusLocation), "still the status, not an activity")
        assertNull(GarminProtocol.activityIdFromLocation(null))
    }

    @Test
    fun theNotesRequestChangesTheNotesAndNothingElse() {
        val request = GarminProtocol.descriptionRequest(12129115726L, WorkoutUpload.CREDIT)
        val fields = Json.parseToJsonElement(request).jsonObject.mapValues { it.value.jsonPrimitive.content }

        assertEquals(mapOf("activityId" to "12129115726", "description" to WorkoutUpload.CREDIT), fields)
        assertEquals(
            "https://connectapi.garmin.com/activity-service/activity/12129115726",
            GarminProtocol.activityUrl(12129115726L),
        )
    }
}
