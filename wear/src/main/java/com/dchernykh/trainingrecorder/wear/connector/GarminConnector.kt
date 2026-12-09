package com.dchernykh.trainingrecorder.wear.connector

import com.dchernykh.trainingrecorder.core.connector.CredentialField
import com.dchernykh.trainingrecorder.core.connector.GarminProtocol
import com.dchernykh.trainingrecorder.core.connector.GarminSignIn
import com.dchernykh.trainingrecorder.core.connector.ServiceDiagnostics
import com.dchernykh.trainingrecorder.core.connector.StorageConnector
import com.dchernykh.trainingrecorder.core.connector.UploadResult
import com.dchernykh.trainingrecorder.core.connector.WorkoutUpload
import com.dchernykh.trainingrecorder.core.connector.withDiagnostic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Uploads a finished workout to Garmin Connect.
 *
 * The phone signs in and sends the tokens over; this spends them. Garmin's
 * access tokens are short - shorter than Strava's - so this refreshes before
 * uploading rather than discovering the expiry as a 401. Left to fail, an
 * evening ride would be retried until the queue gave up and marked it
 * permanently failed, which the retention policy is then entitled to delete.
 *
 * If uploads start failing at the transport layer rather than with a status
 * code, the cause is most likely the bot protection described in
 * [com.dchernykh.trainingrecorder.core.connector.GarminSignIn] - the Python
 * client gets past it by imitating a browser's TLS fingerprint, which this
 * cannot do.
 */
class GarminConnector(
    private val postRequest: (String, List<Part>, Map<String, String>) -> HttpUpload.Response = HttpUpload::post,
    private val formRequest: (
        String,
        Map<String, String>,
        Map<String, String>,
    ) -> HttpUpload.Response = HttpUpload::form,
    /** Asks how an accepted upload is getting on. */
    private val getRequest: (String, Map<String, String>) -> HttpUpload.Response = HttpUpload::get,
    /** Sets the notes of the activity an upload made. */
    private val putRequest: (String, String, Map<String, String>) -> HttpUpload.Response = HttpUpload::putJson,
    /** The wait between those questions, which a test has no reason to sit through. */
    private val pause: suspend (Long) -> Unit = { delay(it) },
    /**
     * Called with the credentials to keep whenever a refresh produces new ones.
     * Garmin rotates the refresh token, so the answer has to be written down or
     * the next expiry has nothing left to trade.
     */
    private val onTokensRefreshed: (Map<String, String>) -> Unit = {},
) : StorageConnector {
    override val id: String = GarminProtocol.ID

    /**
     * The access token alone. The rider's login and password are what they type
     * on the phone, but they never come here - the watch uploads with a token,
     * and requiring a password would make a connector that is perfectly usable
     * look unconfigured.
     */
    override val credentialFields: List<CredentialField> = listOf(ACCESS_TOKEN)

    override suspend fun upload(
        upload: WorkoutUpload,
        credentials: Map<String, String>,
    ): UploadResult {
        var made: Pair<HttpUpload.Response, Map<String, String>>? = null
        val result = withContext(Dispatchers.IO) { send(upload, credentials) { made = it } }
        // Only once the result is settled, and outside the block above: a
        // worker stopped while this waits on Garmin would otherwise end that
        // block with the cancellation, whatever it returned - and the ride
        // already on Garmin would be counted as a failed attempt, sent again,
        // refused as a duplicate and never credited.
        made?.let { (response, headers) -> credit(response, headers) }
        return result
    }

    /**
     * The upload, with one more try after a refused token. [onMade] hears of
     * the response that created an activity, for the credit.
     *
     * Each early return is a different answer for the queue, which is why
     * there are so many of them.
     */
    @Suppress("ReturnCount")
    private fun send(
        upload: WorkoutUpload,
        credentials: Map<String, String>,
        onMade: (Pair<HttpUpload.Response, Map<String, String>>) -> Unit,
    ): UploadResult {
        var refreshDiagnostic: String? = null
        val current = refreshed(credentials) { refreshDiagnostic = it }
        val first =
            runCatching { post(upload, current, onMade) }.getOrElse {
                return UploadResult
                    .Retryable(
                        ServiceDiagnostics.network(it),
                    ).withDiagnostic(refreshDiagnostic)
            } ?: return UploadResult.Retryable("not signed in yet").withDiagnostic(refreshDiagnostic)
        // A rejection is the other way a token can be spent. The expiry says
        // when it should have run out, but a watch whose clock drifted, or a
        // session Garmin invalidated early, says nothing until it refuses -
        // and without this the queue would retry against a dead token until
        // it gave up and marked a perfectly good ride permanently failed.
        if (first.statusCode != UNAUTHORIZED) return classify(first).withDiagnostic(refreshDiagnostic)
        val renewed =
            forceRefresh(current) { refreshDiagnostic = it }
                ?: return classify(first).withDiagnostic(refreshDiagnostic)
        val second =
            runCatching { post(upload, renewed, onMade) }.getOrElse {
                return UploadResult
                    .Retryable(
                        ServiceDiagnostics.network(it),
                    ).withDiagnostic(refreshDiagnostic)
            } ?: return UploadResult.Retryable("not signed in yet")
        return classify(second).withDiagnostic(refreshDiagnostic)
    }

    /** The complete response, or null when there is no token to send. */
    private fun post(
        upload: WorkoutUpload,
        credentials: Map<String, String>,
        onMade: (Pair<HttpUpload.Response, Map<String, String>>) -> Unit,
    ): HttpUpload.Response? {
        val token = credentials[GarminProtocol.ACCESS_TOKEN].orEmpty()
        if (token.isBlank()) return null
        val headers = GarminProtocol.apiHeaders(token)
        val response =
            postRequest(
                GarminProtocol.UPLOAD_URL,
                listOf(Part.File("file", upload.fileName, upload.openStream)),
                headers,
            )
        // Not after a 409: that is Garmin saying it holds this file already,
        // and the activity it holds is not one this upload made.
        if (response.statusCode in 200..299) onMade(response to headers)
        return response
    }

    /**
     * Puts [WorkoutUpload.CREDIT] in the notes of the activity the upload made.
     *
     * Best effort, and never at the ride's expense. The ride is on Garmin by
     * now, and a failure escaping from here would be recorded as a failed
     * upload - which the queue answers by uploading it again. That includes
     * the worker being stopped while this waits: the cancellation ends the
     * credit and nothing else.
     */
    private suspend fun credit(
        uploaded: HttpUpload.Response,
        headers: Map<String, String>,
    ) {
        runCatching {
            withContext(Dispatchers.IO) {
                val activityId = activityOf(uploaded, headers) ?: return@withContext
                putRequest(
                    GarminProtocol.activityUrl(activityId),
                    GarminProtocol.descriptionRequest(activityId, WorkoutUpload.CREDIT),
                    headers,
                )
            }
        }
    }

    /**
     * The activity the upload made, from Garmin's own answers about it.
     *
     * Never by looking for an activity that starts when the ride did: a rider
     * who also records on an Edge has one of those too, starting in the same
     * second, and this app's name does not belong on it.
     */
    private suspend fun activityOf(
        uploaded: HttpUpload.Response,
        headers: Map<String, String>,
    ): Long? =
        GarminProtocol.activityIdFrom(uploaded.body)
            ?: GarminProtocol.uploadStatusUrl(uploaded.location)?.let { status -> finishedActivity(status, headers) }

    /**
     * Asks the status resource a 202 pointed at until the upload is an
     * activity. Garmin answers 202 while it is still working, then 201 with the
     * activity in the Location - or 200 with the same body a finished upload
     * gets. Anything else is an answer too: a duplicate it found, a refusal.
     */
    private suspend fun finishedActivity(
        status: String,
        headers: Map<String, String>,
    ): Long? {
        repeat(STATUS_CHECKS) {
            pause(STATUS_INTERVAL_MS)
            val answer = getRequest(status, headers)
            if (answer.statusCode != ACCEPTED) {
                return when (answer.statusCode) {
                    CREATED -> GarminProtocol.activityIdFromLocation(answer.location)
                    OK -> GarminProtocol.activityIdFrom(answer.body)
                    else -> null
                }
            }
        }
        return null
    }

    /** A refresh asked for by a refusal rather than by the clock. */
    private fun forceRefresh(
        credentials: Map<String, String>,
        onFailure: (String) -> Unit,
    ): Map<String, String>? =
        exchangeRefreshToken(credentials, onFailure)?.let { tokens -> (credentials + tokens).also(onTokensRefreshed) }

    /**
     * The credentials to upload with, refreshing first if the token is spent.
     *
     * Returns what it was given when a refresh is not needed or does not work -
     * the upload still has a chance to succeed. If it fails too, the history
     * includes both answers rather than hiding the failed refresh.
     */
    private fun refreshed(
        credentials: Map<String, String>,
        onFailure: (String) -> Unit,
    ): Map<String, String> =
        newTokens(credentials, onFailure)?.let { tokens ->
            (credentials + tokens).also(onTokensRefreshed)
        } ?: credentials

    /** Null whenever the refresh is unnecessary, impossible, or unsuccessful. */
    private fun newTokens(
        credentials: Map<String, String>,
        onFailure: (String) -> Unit,
    ): Map<String, String>? {
        if (!GarminSignIn.needsRefresh(credentials, System.currentTimeMillis() / MILLIS_PER_SECOND)) return null
        return exchangeRefreshToken(credentials, onFailure)
    }

    /** Null when there is nothing to trade, or the trade was refused. */
    @Suppress("ReturnCount")
    private fun exchangeRefreshToken(
        credentials: Map<String, String>,
        onFailure: (String) -> Unit,
    ): Map<String, String>? {
        val now = System.currentTimeMillis() / MILLIS_PER_SECOND
        // The id the token was issued under, not the one this build would ask
        // for: Garmin refuses a refresh that names a different client.
        val clientId = credentials[GarminProtocol.TOKEN_CLIENT_ID].orEmpty()
        val refreshToken = credentials[GarminProtocol.REFRESH_TOKEN].orEmpty()
        if (clientId.isBlank() || refreshToken.isBlank()) return null
        val response =
            runCatching {
                formRequest(
                    GarminSignIn.TOKEN_URL,
                    GarminSignIn.refreshFields(clientId, refreshToken),
                    GarminSignIn.tokenHeaders(clientId),
                )
            }.getOrElse {
                onFailure("OAuth: ${ServiceDiagnostics.network(it)}")
                return null
            }
        val tokens = GarminSignIn.tokensFrom(response.body, clientId, now)
        if (response.statusCode !in 200..299 || tokens.isEmpty()) {
            onFailure("OAuth: ${ServiceDiagnostics.http(response.statusCode, response.body)}")
            return null
        }
        return tokens
    }

    private fun classify(response: HttpUpload.Response): UploadResult =
        GarminProtocol
            .classify(response.statusCode)
            .withDiagnostic(ServiceDiagnostics.http(response.statusCode, response.body))

    private companion object {
        val ACCESS_TOKEN = CredentialField(GarminProtocol.ACCESS_TOKEN, secret = true)
        const val MILLIS_PER_SECOND = 1000L
        const val UNAUTHORIZED = 401
        const val OK = 200
        const val CREATED = 201
        const val ACCEPTED = 202

        /**
         * How long to keep asking about an accepted upload: six looks two
         * seconds apart, as another client of this same API does. Garmin
         * suggests a second between them; a small ride is done in a few. Past
         * that the notes are left alone, and the queue moves on to the next ride.
         */
        const val STATUS_CHECKS = 6
        const val STATUS_INTERVAL_MS = 2_000L
    }
}
