package com.dchernykh.trainingrecorder.core.connector

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI

/**
 * How the app uploads to Garmin Connect, and what its answers mean.
 *
 * Getting a token to upload with is [GarminSignIn]; this is what happens once
 * there is one.
 *
 * There is no official route to any of it. Garmin's Connect API is
 * partner-approval-only and, as of 2026, closed to new applicants, so both
 * halves reproduce what the Python `garminconnect` library does. One thing to
 * know before debugging a failure: that library depends on `curl-cffi` to
 * imitate a browser's TLS fingerprint, which implies bot protection reading the
 * handshake before it reads anything else. A plain client may therefore be
 * refused at the transport layer, with nothing in the response to explain why.
 */
object GarminProtocol {
    const val ID = "garmin"

    const val UPLOAD_URL = "https://connectapi.garmin.com/upload-service/upload/.fit"

    /** An activity, by id; a PUT with some of its fields changes just those. */
    fun activityUrl(activityId: Long): String = "https://$API_HOST$ACTIVITY_PATH$activityId"

    /**
     * The activity an upload created, when the answer says so.
     *
     * Garmin finishes some uploads before answering and names the activity
     * here. Most it accepts with a 202 and an empty list of successes, and
     * finishes afterwards - [uploadStatusUrl] is where to ask, and its answer has
     * this same shape once the work is done. Null means not yet, not at all, or
     * a body this does not recognise.
     */
    fun activityIdFrom(body: String): Long? {
        val result = (parse(body) as? JsonObject)?.get("detailedImportResult") as? JsonObject
        val first = (result?.get("successes") as? JsonArray)?.firstOrNull() as? JsonObject
        return number(first?.get("internalId"))?.toLong()
    }

    /**
     * Where to ask how an accepted upload is getting on: the Location Garmin
     * sends with a 202.
     *
     * Null for anything that is not that resource on Garmin's API host,
     * because whatever this returns is sent the rider's token. The path is
     * matched whole rather than by its prefix: an escaped `%2e%2e` survives
     * normalising and is resolved only by the HTTP stack, after the check.
     */
    fun uploadStatusUrl(location: String?): String? {
        val url = location?.let { runCatching { URI("https://$API_HOST/").resolve(it) }.getOrNull() } ?: return null
        val onGarmin = url.scheme == "https" && url.rawAuthority == API_HOST
        val isStatus = STATUS_PATH.matches(url.rawPath.orEmpty())
        return url.toString().takeIf { onGarmin && isStatus && url.rawQuery == null && url.rawFragment == null }
    }

    /**
     * The activity a finished upload became, from the Location sent with the
     * status resource's 201.
     */
    fun activityIdFromLocation(location: String?): Long? =
        location
            ?.substringAfter(ACTIVITY_PATH, "")
            ?.toLongOrNull()
            ?.takeIf { it > 0 }

    /**
     * The partial update that sets an activity's notes and nothing else.
     *
     * The id goes in the body as well as the path, and as a string, because
     * that is the shape the Python client sends and has seen accepted.
     */
    fun descriptionRequest(
        activityId: Long,
        description: String,
    ): String =
        buildJsonObject {
            put("activityId", activityId.toString())
            put("description", description)
        }.toString()

    private fun parse(body: String): JsonElement? = runCatching { json.parseToJsonElement(body) }.getOrNull()

    private fun number(element: JsonElement?): Double? = (element as? JsonPrimitive)?.content?.toDoubleOrNull()

    private val json = Json { ignoreUnknownKeys = true }

    private const val API_HOST = "connectapi.garmin.com"
    private const val ACTIVITY_PATH = "/activity-service/activity/"

    /** The upload's creation time in milliseconds, then its id in hex. */
    private val STATUS_PATH = Regex("/activity-service/activity/status/[0-9]+/[0-9a-fA-F-]+")

    /**
     * The credential keys, named once so both ends cannot drift apart - the
     * phone writing one spelling and the watch expecting another is invisible
     * until every upload silently declines to start.
     */
    const val ACCESS_TOKEN = "access_token"
    const val REFRESH_TOKEN = "refresh_token"
    const val EXPIRES_AT = "expires_at"

    /**
     * Which of Garmin's client ids issued the token. Kept because a refresh has
     * to name the same one, and [GarminSignIn] discovers it by trying several.
     */
    const val TOKEN_CLIENT_ID = "token_client_id"

    /**
     * What the rider supplies: their own Garmin login and password.
     *
     * There is no client secret to leak here - the credentials are the rider's
     * own - but there is a password, which is why it never leaves the phone.
     * Only the tokens travel to the watch.
     */
    val credentialFields =
        listOf(
            CredentialField(LOGIN, secret = false),
            CredentialField(PASSWORD, secret = true),
        )

    /**
     * What an upload status means for the queue.
     *
     * Garmin answers a file it already holds with 409, which is a success in
     * every sense that matters: the ride is there, and retrying would only ask
     * again.
     */
    fun classify(statusCode: Int): UploadResult =
        when {
            statusCode in SUCCESS_RANGE -> UploadResult.Success()
            statusCode == CONFLICT -> UploadResult.Success()
            statusCode == UNAUTHORIZED || statusCode == FORBIDDEN -> UploadResult.Retryable(SESSION_EXPIRED)
            statusCode == TOO_MANY_REQUESTS -> UploadResult.Retryable("rate limited")
            statusCode in SERVER_ERROR_RANGE -> UploadResult.Retryable("garmin error $statusCode")
            else -> UploadResult.Rejected("garmin refused the upload: $statusCode")
        }

    /**
     * The headers the mobile API expects alongside the bearer.
     *
     * The token was issued to Garmin's own Android app, so the request that
     * carries it says the same thing about itself. A bearer that arrives under a
     * user agent the issuer never heard of is the sort of mismatch bot
     * protection exists to notice.
     */
    fun apiHeaders(accessToken: String): Map<String, String> =
        nativeHeaders() +
            mapOf(
                "Authorization" to "Bearer $accessToken",
                "Accept" to "application/json",
                // Kept from the version that uploaded with a hand-pasted token,
                // which recorded that Garmin refuses an upload without it and
                // does not check the value. The Python client omits it on this
                // path, so it may well be unnecessary now - but the two answers
                // cost nothing and cannot be told apart from here, and the one
                // that is wrong fails every upload the rider ever makes.
                "NK" to "NT",
            )

    /** Shared with the token exchange, which sends them without a bearer. */
    internal fun nativeHeaders(): Map<String, String> =
        mapOf(
            "User-Agent" to "GCM-Android-5.23",
            "X-Garmin-User-Agent" to
                "com.garmin.android.apps.connectmobile/5.23; ; Google/sdk_gphone64_arm64/google; " +
                "Android/33; Dalvik/2.1.0",
            "X-Garmin-Paired-App-Version" to "10861",
            "X-Garmin-Client-Platform" to "Android",
            "X-App-Ver" to "10861",
            "X-Lang" to "en",
            "X-GCExperience" to "GC5",
            "Accept-Language" to "en-US,en;q=0.9",
        )

    /**
     * What the watch writes down when even a refreshed token is refused.
     *
     * Named rather than spelled out twice, because the phone matches on it: a
     * watch reporting this has a dead refresh token, and only a full sign-in
     * with the login and password - which exist on the phone and nowhere else -
     * can produce a new one. A literal compared in two modules is how that link
     * breaks silently the first time the wording is improved.
     */
    const val SESSION_EXPIRED = "session expired"

    const val LOGIN = "login"
    const val PASSWORD = "password"

    private const val UNAUTHORIZED = 401
    private const val FORBIDDEN = 403
    private const val CONFLICT = 409
    private const val TOO_MANY_REQUESTS = 429
    private val SUCCESS_RANGE = 200..299
    private val SERVER_ERROR_RANGE = 500..599
}
