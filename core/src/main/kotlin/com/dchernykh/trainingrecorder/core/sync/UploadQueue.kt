package com.dchernykh.trainingrecorder.core.sync

import com.dchernykh.trainingrecorder.core.connector.CredentialContract
import com.dchernykh.trainingrecorder.core.connector.UploadResult
import com.dchernykh.trainingrecorder.core.workout.UploadState
import com.dchernykh.trainingrecorder.core.workout.WorkoutSummary
import kotlin.math.min
import kotlin.math.pow

/** One outstanding attempt: a workout, a service, and when to try again. */
data class PendingUpload(
    val workoutId: String,
    val connectorId: String,
    val attempts: Int = 0,
    val nextAttemptAtEpochMs: Long = 0,
) {
    init {
        require(workoutId.isNotBlank()) { "a pending upload needs a workout id" }
        require(connectorId.isNotBlank()) { "a pending upload needs a connector id" }
        require(attempts >= 0) { "attempt count cannot be negative" }
    }
}

/**
 * Decides what to retry and when.
 *
 * Uploads fail for two very different reasons and the queue must not treat them
 * alike. A rejected file is never retried - retrying a duplicate only burns the
 * rider's rate limit. A retryable failure backs off exponentially, because the
 * usual cause is no signal, and hammering a dead connection is what empties a
 * battery on a long ride.
 */
object UploadQueue {
    /** First retry after half a minute; doubling from there. */
    const val BASE_BACKOFF_MS = 30_000L

    /** An hour is long enough that a queue left overnight costs nothing. */
    const val MAX_BACKOFF_MS = 3_600_000L

    /** Past this many failures the service is treated as broken, not busy. */
    const val MAX_ATTEMPTS = 10

    private const val BACKOFF_BASE = 2.0

    fun backoffMs(attempts: Int): Long {
        require(attempts >= 0) { "attempt count cannot be negative" }
        if (attempts == 0) return 0
        val grown = BASE_BACKOFF_MS.toDouble() * BACKOFF_BASE.pow(attempts - 1)
        return min(grown, MAX_BACKOFF_MS.toDouble()).toLong()
    }

    /**
     * Records a failure and schedules the next attempt. A server that asked for
     * a specific delay is obeyed rather than second-guessed - that is what a
     * `Retry-After` means.
     */
    fun afterFailure(
        pending: PendingUpload,
        nowEpochMs: Long,
        retryAfterSeconds: Int? = null,
    ): PendingUpload {
        val attempts = pending.attempts + 1
        val delay = retryAfterSeconds?.let { it.toLong() * MILLIS_PER_SECOND } ?: backoffMs(attempts)
        return pending.copy(attempts = attempts, nextAttemptAtEpochMs = nowEpochMs + delay)
    }

    fun hasGivenUp(pending: PendingUpload): Boolean = pending.attempts >= MAX_ATTEMPTS

    /**
     * What to record against the workout after an attempt.
     *
     * A queue entry that has given up must be written down as [UploadState.FAILED]
     * rather than left pending. Leaving it pending means the retention policy can
     * never consider the workout synced, so nothing is ever evicted and the watch
     * fills up - a storage leak caused entirely by a service that is down.
     */
    fun stateAfter(
        pending: PendingUpload,
        result: UploadResult,
    ): UploadState =
        when {
            result is UploadResult.Retryable && hasGivenUp(afterFailure(pending, 0)) -> UploadState.FAILED
            else -> result.state
        }

    /**
     * Puts back what a dead session took out.
     *
     * Ten refusals is how the queue decides a service is broken rather than
     * busy, and it is the right conclusion from the evidence it had. A fresh
     * authorization is new evidence: every one of those attempts was made
     * against a token that had expired, so the count says nothing about whether
     * the ride would be accepted now. A rider who reconnects a service and
     * watches eight rides stay refused has been given a button that does not
     * work.
     *
     * Only entries that ran out of attempts come back. A single refusal that
     * stuck - a duplicate activity, a file the service will not parse - keeps a
     * low count, and reinstating that would retry a rejection the queue was
     * right to abandon. The attempt count is what tells the two apart, which is
     * exactly why it is persisted.
     *
     * The entry is cleared rather than set back to pending: as far as this
     * service is concerned the ride has never been offered under these
     * credentials, so it is due immediately and the backoff starts from nothing.
     */
    fun reinstate(
        workouts: List<WorkoutSummary>,
        connectorIds: Set<String>,
    ): List<WorkoutSummary> =
        workouts.map { workout ->
            val exhausted = connectorIds.filter { ranOutOfAttempts(workout, it) }
            if (exhausted.isEmpty()) {
                workout
            } else {
                workout.copy(
                    uploads = workout.uploads - exhausted.toSet(),
                    uploadAttempts = workout.uploadAttempts - exhausted.toSet(),
                    uploadAttemptedAt = workout.uploadAttemptedAt - exhausted.toSet(),
                    uploadReasons = workout.uploadReasons - exhausted.toSet(),
                )
            }
        }

    /**
     * Takes rides off services the rider has disconnected.
     *
     * Whatever a service has not taken becomes [UploadState.SKIPPED], including
     * rides it was never offered: left pending they would say "waiting to
     * upload" for a service nobody is waiting on, and go the moment it was
     * reconnected. The attempts and reasons go too - they describe a connection
     * that no longer exists, and the history would otherwise keep explaining a
     * failure the rider has dealt with.
     *
     * [recordedBefore] limits it to rides older than a reconnection, which are
     * all a reconnected service can be owed nothing for.
     */
    fun abandon(
        workouts: List<WorkoutSummary>,
        connectorIds: Set<String>,
        recordedBefore: Long = Long.MAX_VALUE,
    ): List<WorkoutSummary> =
        workouts.map { workout ->
            val dropped =
                connectorIds
                    .filter { workout.startedAtEpochMs < recordedBefore && workout.uploads[it] != UploadState.UPLOADED }
                    .toSet()
            if (dropped.isEmpty()) {
                workout
            } else {
                workout.copy(
                    uploads = workout.uploads + dropped.associateWith { UploadState.SKIPPED },
                    uploadAttempts = workout.uploadAttempts - dropped,
                    uploadAttemptedAt = workout.uploadAttemptedAt - dropped,
                    uploadReasons = workout.uploadReasons - dropped,
                )
            }
        }

    /**
     * Every ride brought into line with the rider's connections.
     *
     * A disconnected service is owed nothing. One connected again is owed what
     * was recorded from the reconnection on, and nothing before it - including
     * rides the watch saved as skipped because it had not yet heard of the
     * reconnection, which go back to waiting. Applied to every delivery and
     * every save alike, so the outcome does not depend on which came first.
     */
    fun followConnections(
        workouts: List<WorkoutSummary>,
        credentials: Map<String, Map<String, String>>,
    ): List<WorkoutSummary> =
        CredentialContract.owedFrom(credentials).entries.fold(
            abandon(workouts, CredentialContract.disconnected(credentials)),
        ) { rides, (connectorId, from) ->
            abandon(rides, setOf(connectorId), from).map { ride ->
                if (ride.startedAtEpochMs >= from && ride.uploads[connectorId] == UploadState.SKIPPED) {
                    ride.copy(uploads = ride.uploads + (connectorId to UploadState.PENDING))
                } else {
                    ride
                }
            }
        }

    /**
     * Whether an attempt's outcome may be written over what the ride says now.
     *
     * Not over [UploadState.SKIPPED] unless the service took the ride. An
     * upload already under way when the rider pressed Disconnect still
     * finishes, and its failure written down would put the ride back to
     * waiting - for a service nobody is waiting on, and to be sent the moment
     * it is reconnected. A success is simply true, and recorded.
     */
    fun mayRecord(
        current: UploadState?,
        outcome: UploadState,
    ): Boolean = current != UploadState.SKIPPED || outcome == UploadState.UPLOADED

    private fun ranOutOfAttempts(
        workout: WorkoutSummary,
        connectorId: String,
    ): Boolean =
        workout.uploads[connectorId] == UploadState.FAILED &&
            (workout.uploadAttempts[connectorId] ?: 0) >= MAX_ATTEMPTS

    /**
     * Everything still owed, whether or not its backoff has elapsed.
     *
     * The difference from [due] is the whole reason a ride can sit at "waiting
     * to upload" forever. A drain that finds nothing *due* has still not
     * finished the job if something is merely waiting out an hour's backoff, and
     * a worker that reports itself finished there is a worker nothing will wake
     * again until the rider opens the app or records another ride.
     */
    fun outstanding(queue: List<PendingUpload>): List<PendingUpload> = queue.filterNot { hasGivenUp(it) }

    /** The uploads due now, oldest first, excluding the ones that gave up. */
    fun due(
        queue: List<PendingUpload>,
        nowEpochMs: Long,
    ): List<PendingUpload> =
        queue
            .filterNot { hasGivenUp(it) }
            .filter { it.nextAttemptAtEpochMs <= nowEpochMs }
            .sortedBy { it.nextAttemptAtEpochMs }

    /**
     * Builds the queue from what each workout still owes. Anything already
     * uploaded or permanently rejected is left out.
     */
    fun from(
        workouts: List<WorkoutSummary>,
        connectorIds: Set<String>,
        nowEpochMs: Long = 0,
    ): List<PendingUpload> =
        workouts
            .sortedBy { it.startedAtEpochMs }
            .flatMap { workout ->
                connectorIds
                    .sorted()
                    .filter { isOwed(workout, it) }
                    .map {
                        PendingUpload(
                            workoutId = workout.id,
                            connectorId = it,
                            // Carried over from the workout, so a restart resumes
                            // the backoff rather than starting it again.
                            attempts = workout.uploadAttempts[it] ?: 0,
                            nextAttemptAtEpochMs = nextAttemptFor(workout, it, nowEpochMs),
                        )
                    }
            }

    /**
     * Whether a ride is still owed to a service: never offered, or offered and
     * not settled. One definition, because the queue is built from it and an
     * upload already queued asks it again just before it goes.
     */
    fun isOwed(
        workout: WorkoutSummary,
        connectorId: String,
    ): Boolean = workout.uploads[connectorId].let { it == null || it == UploadState.PENDING }

    /**
     * When this pair may next be tried.
     *
     * Measured from the last attempt, not from now. Restarting the delay each
     * time the queue is rebuilt would mean it has never elapsed by the time the
     * same pass asks what is due - so a workout that failed once would never be
     * tried again. Never attempted means due immediately, which is the point of
     * having just recorded it.
     */
    private fun nextAttemptFor(
        workout: WorkoutSummary,
        connectorId: String,
        nowEpochMs: Long,
    ): Long {
        val attempts = workout.uploadAttempts[connectorId] ?: 0
        if (attempts == 0) return nowEpochMs
        val lastAttempt = workout.uploadAttemptedAt[connectorId] ?: return nowEpochMs
        return lastAttempt + backoffMs(attempts)
    }

    private const val MILLIS_PER_SECOND = 1000L
}
