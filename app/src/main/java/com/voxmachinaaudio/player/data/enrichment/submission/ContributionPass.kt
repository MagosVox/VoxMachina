/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.voxmachinaaudio.player.data.enrichment.submission

import com.voxmachinaaudio.player.data.enrichment.AttestedContributionCandidate
import com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.PollableSubmission
import com.voxmachinaaudio.player.data.enrichment.SubmittableFingerprintCandidate
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter

/**
 * `ContributionWorker`'s LIVE producer core.
 *
 * **A plain top-level `object`, deliberately NOT a [androidx.work.CoroutineWorker]
 * instance method — mirrors [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]'s
 * own "thin Android shell, fat testable core" split.** [run] takes every dependency as
 * a plain parameter — no `Context`, no `WorkerParameters` — so the entire
 * drain/quarantine/poll machinery is exercised by plain JVM tests against a
 * real in-memory Room DB + [mockwebserver3.MockWebServer], with ZERO
 * `CoroutineWorker` construction anywhere in the test suite.
 *
 * **Two phases, run ONCE in sequence per [run] call:**
 * - **Phase A (drain)** — sends every currently-attested-but-unsent row,
 *   chunked at [CHUNK_SIZE], committing each chunk's acks durably BEFORE
 *   moving to the next (resumability: a killed-mid-
 *   drain worker's NEXT run re-reads `attestedAtMs IS NOT NULL AND
 *   submittedAtMs IS NULL` and picks up only the remainder — a chunk already
 *   committed no longer matches that predicate, so it is never re-sent
 *   except in the accepted at-least-once crash window between a chunk's wire
 *   ack and its local commit).
 * - **Phase B (resolve)** — polls `/v2/submission_status` for every row still
 *   `pending`, batched at [POLL_BATCH_SIZE] (a SEPARATE, smaller constant
 *   than [CHUNK_SIZE] — sized for the GET query-string rather than
 *   the POST body), bounded by [EnrichmentBackoff]'s own give-up ceiling.
 *
 * **[run] is a SINGLE BOUNDED PASS, not a self-draining loop.** A
 * self-draining loop would reopen the CoroutineWorker ~10-minute execution-
 * ceiling risk for a large backlog (90k+ attested rows would chunk-loop for
 * many minutes in ONE `doWork`) and would consult [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor]'s
 * thermal/assay halt exactly ONCE at `doWork` entry, making a multi-minute
 * pass uninterruptible by a halt condition that arose mid-pass. [run] instead
 * bounds Phase A + Phase B TOGETHER by [MAX_PASS_WALL_MS] (a shared deadline
 * computed once at entry) and, whether the budget was hit or the pass swept
 * cleanly, re-reads the drain/poll queries ONE more time at the end: if
 * either still shows genuine work — [PendingEnrichmentDao.attestedUnsentCandidates]
 * non-empty (this is what picks up a Contribute tap landing WHILE
 * this pass was running) or a poll-
 * eligible (not give-up-exhausted) row remains — [run] returns
 * [Outcome.RETRY], which [ContributionWorker.doWork] maps to
 * `Result.retry()`: WorkManager re-dispatches on its own (bounded,
 * [ContributionWorker.contributionRequest]'s own [androidx.work.BackoffPolicy.LINEAR])
 * schedule, re-consulting [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor]
 * fresh on the NEXT `doWork`. Each individual `doWork` invocation therefore
 * stays bounded well under the execution ceiling, and a halt condition that
 * arises mid-backlog is honored on the very next re-dispatch rather than only
 * on the NEXT Contribute tap or the 24h backstop.
 *
 * **Consent is re-checked PER CHUNK, not once at pass entry.** A
 * listener flipping the submission-consent toggle off mid-drain stops the
 * run at the NEXT chunk boundary, never mid-chunk (a chunk already in flight
 * completes and commits — SQLite's own per-statement atomicity makes that
 * commit crash-safe regardless of what happens a moment later).
 */
object ContributionPass {

    /** Submit-body chunk size (500): generous enough that a
     *  single listener's whole attested batch drains in very few requests,
     *  bounded enough that one `/v2/submit` POST body (indexed
     *  `fingerprint.N`/`duration.N`/`track.N`/`artist.N`/`album.N` tuples,
     *  [AcoustIdSubmissionClient.submit]'s own shape) stays a reasonable
     *  size. Distinct from [POLL_BATCH_SIZE] — `CHUNK_SIZE`
     *  (submit body) and `POLL_BATCH_SIZE` (smaller, GET
     *  query-string) are distinct constants. */
    const val CHUNK_SIZE = 500

    /**
     * Phase B poll-batch size — deliberately SMALLER than
     * [CHUNK_SIZE] and sized for a GET query string rather than a POST body.
     * AcoustID submission ids are UUIDs (36 chars); each `&id=<uuid>` query
     * parameter costs ~40 bytes including the separator. 100 ids therefore
     * costs ~4,000 bytes plus the fixed `client=`/host/path prefix — safely
     * under the conventional ~8KB URL-length ceiling most HTTP servers and
     * intermediary proxies enforce.
     */
    const val POLL_BATCH_SIZE = 100

    /** AcoustID's own raw status string for a NULL-id ack — a
     *  null-id terminal, not stuck. Not
     *  one of AcoustID's own observed `pending`/`imported` values; this
     *  codebase's own synthetic terminal marker for an ack this app can never
     *  poll (no id to poll with). */
    const val STATUS_SENT = "sent"

    /**
     * **Shared Phase A + Phase B wall-clock budget for ONE [run] call.**
     * [run] computes `clock() + MAX_PASS_WALL_MS`
     * ONCE at entry and threads it through both phases as `deadlineMs`; each
     * phase checks it at every chunk/batch boundary and stops cleanly (never
     * mid-chunk) once it is reached, leaving the remainder for the next
     * dispatch (see [Outcome.RETRY]).
     *
     * Five minutes — chosen comfortably under
     * [androidx.work.WorkRequest]'s own ~10-minute default `doWork` execution
     * window (the ceiling a `CoroutineWorker` risks being killed past on most
     * OEMs absent a foreground-service promotion, which this worker does not
     * request): five minutes leaves a full five-minute margin for
     * [ContributionWorker.doWork]'s own governor-consult + Room/OkHttp
     * overhead on top of this budget, while still being generous enough that
     * ordinary attested batches (a few hundred to a few thousand rows) drain
     * to completion in a single pass without ever touching the budget at all.
     */
    const val MAX_PASS_WALL_MS: Long = 5L * 60L * 1_000L

    /** Outcome of one [run] invocation — the four lawful ways a pass can end.
     *  [PassResult.sentCount]/[PassResult.resolvedCount] are diagnostic
     *  progress counters only; no caller branches on them. */
    enum class Outcome {
        /** This bounded pass drained everything eligible and resolved every
         *  currently-pollable row — a fresh re-check of both queries at the
         *  end of [run] found nothing left. The lawful "nothing left to do
         *  this tick" ending. */
        COMPLETED,

        /** Either (a) the shared `ACOUSTID` host budget is under an active
         *  Retry-After/503 suspension — Phase A stopped at a chunk boundary
         *  without attempting the request — or (b) this pass
         *  ended (by [MAX_PASS_WALL_MS] budget or a clean sweep) with genuine
         *  work still outstanding — [PendingEnrichmentDao.attestedUnsentCandidates]
         *  non-empty (this is what picks up a Contribute tap landing
         *  mid-pass) or a poll-eligible row
         *  remains. Either way the caller ([ContributionWorker]) returns
         *  `Result.retry()` so WorkManager re-dispatches on its own bounded
         *  backoff, re-consulting [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor]
         *  fresh rather than parking until the 24h backstop. */
        RETRY,

        /** Submission consent read `false` at a per-chunk re-check
         *  — the run stopped cleanly; whatever chunks already
         *  committed stay committed, the remainder resumes on the next run
         *  once consent is back on. */
        CONSENT_STOPPED,

        /** [AcoustIdSubmissionClient.submit] (or the loaded user key) was
         *  broken by config — a blank/missing personal key. Nothing was
         *  attempted; the run stops cleanly (mirrors
         *  [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdLookupResult.FeatureFatal]'s
         *  own "whole-pass-abandon" shape one layer up). */
        FEATURE_FATAL,
    }

    data class PassResult(val outcome: Outcome, val sentCount: Int = 0, val resolvedCount: Int = 0)

    /**
     * Drive ONE BOUNDED Phase A (drain) + Phase B (resolve) pass — see object
     * KDoc for the phase shapes, [MAX_PASS_WALL_MS]'s own budget, and the
     * per-chunk consent re-check.
     *
     * [loadUserKey] / [submissionConsentEnabled] are suspend lambdas, not a
     * `Context` — mirrors [ContributionWorker]'s own production binding
     * ([com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdKeystore.load] /
     * [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.readSubmissionConsentEnabledOnce])
     * so this whole pass stays plain-JVM testable with fakes, the SAME seam
     * shape [EnrichmentFetchPass.run]'s own `egressConsentEnabled: Boolean`
     * parameter establishes for its sibling pass (a `Boolean` there because
     * that pass checks consent exactly once at entry; a suspend lambda HERE
     * because consent must be re-read per chunk, not once).
     *
     * **The final remaining-work re-check
     * deliberately re-filters BOTH raw DAO reads by their own code-side
     * ceiling, never their raw non-emptiness alone:**
     * [PendingEnrichmentDao.pollableSubmissions] by [eligibleForPoll], and
     * [PendingEnrichmentDao.attestedUnsentCandidates] by [hasReachedPollCeiling].
     * Both raw queries stay non-empty forever for a row that has already
     * given up under [EnrichmentBackoff.MAX_ATTEMPTS] — a Phase B row gives up
     * honestly and is never re-polled, and Phase A's poison rows are
     * bounded-quarantined. Treating either raw
     * non-emptiness as "work remaining" would make [run] return
     * [Outcome.RETRY] forever for a row that will never be attempted again —
     * an infinite-retry regression this pair of re-filters exists to avoid.
     * A row still genuinely eligible (backoff interval elapsed / attempt
     * ceiling not yet reached) correctly DOES count as remaining work.
     */
    suspend fun run(
        pendingEnrichmentDao: PendingEnrichmentDao,
        client: AcoustIdSubmissionClient,
        loadUserKey: suspend () -> String?,
        submissionConsentEnabled: suspend () -> Boolean,
        clock: () -> Long = System::currentTimeMillis,
        // Test seam ONLY — every production caller (ContributionWorker.doWork)
        // relies on the defaults. Overriding these lets ContributionPassTest
        // exercise genuine multi-chunk drain/poison-quarantine/batched-poll
        // behavior with a handful of rows instead of CHUNK_SIZE+1 (500+) real
        // Room rows — the SAME "inject the seam, keep production on the real
        // constant" posture [clock] itself already establishes one parameter
        // earlier.
        chunkSize: Int = CHUNK_SIZE,
        pollBatchSize: Int = POLL_BATCH_SIZE,
    ): PassResult {
        if (!submissionConsentEnabled()) {
            return PassResult(Outcome.CONSENT_STOPPED)
        }
        val userKey = loadUserKey()?.takeIf { it.isNotBlank() }
            ?: return PassResult(Outcome.FEATURE_FATAL)

        val deadlineMs = clock() + MAX_PASS_WALL_MS

        val phaseA = runPhaseA(pendingEnrichmentDao, client, userKey, submissionConsentEnabled, clock, chunkSize, deadlineMs)
        // CONSENT_STOPPED / FEATURE_FATAL / a suspension-triggered RETRY all
        // stop the WHOLE pass immediately — Phase B never runs against a
        // consent state that just read false, nor after a fatal config error.
        if (phaseA.outcome != Outcome.COMPLETED) return phaseA

        val resolvedCount = runPhaseB(pendingEnrichmentDao, client, clock, pollBatchSize, deadlineMs)

        val now = clock()
        val workRemains = pendingEnrichmentDao.attestedUnsentCandidates().any { !it.hasReachedPollCeiling() } ||
            pendingEnrichmentDao.pollableSubmissions().any { it.eligibleForPoll(now) }
        val outcome = if (workRemains) Outcome.RETRY else Outcome.COMPLETED
        return PassResult(outcome, sentCount = phaseA.sentCount, resolvedCount = resolvedCount)
    }

    /**
     * Phase A — drain. Reads [PendingEnrichmentDao.attestedUnsentCandidates]
     * ONCE (no in-pass self-drain loop; a batch
     * attested WHILE this pass is running is picked up by [run]'s own
     * end-of-pass remaining-work re-check, which triggers a fresh dispatch
     * rather than a fresh sweep of THIS call), excludes any row
     * [hasReachedPollCeiling] already (a persistently-poison
     * chunk's rows eventually attempt-count out of every future drain,
     * bounding the quarantine — bounded on drain
     * `attemptCount` alone, NEVER on the row's admission-time `createdAtMs`
     * age; a never-attempted row is always eligible regardless of how old its
     * original fingerprint admission was), then chunks the remainder at
     * [chunkSize] and drains chunk by chunk, stopping cleanly at
     * [deadlineMs] (never mid-chunk) if [MAX_PASS_WALL_MS] is exhausted first.
     */
    private suspend fun runPhaseA(
        dao: PendingEnrichmentDao,
        client: AcoustIdSubmissionClient,
        userKey: String,
        submissionConsentEnabled: suspend () -> Boolean,
        clock: () -> Long,
        chunkSize: Int,
        deadlineMs: Long,
    ): PassResult {
        var sentCount = 0
        val drainRows = dao.attestedUnsentCandidates()
        val eligibleRows = drainRows.filterNot { it.hasReachedPollCeiling() }

        for (chunk in eligibleRows.chunked(chunkSize)) {
            // The shared Phase A + Phase B
            // budget, checked at EVERY chunk boundary (never mid-chunk).
            // Once exhausted, this pass stops cleanly HERE; [run]'s own
            // end-of-pass re-check finds the remainder still
            // attested-and-unsent and returns RETRY so the next dispatch
            // resumes it.
            if (clock() >= deadlineMs) {
                // Outcome.COMPLETED here means "stopped cleanly on budget",
                // NOT "drained everything" — see Outcome.COMPLETED's own
                // KDoc; run()'s end-of-pass remaining-work re-check is what
                // turns this into an eventual RETRY if rows are still left.
                return PassResult(Outcome.COMPLETED, sentCount = sentCount)
            }
            // Re-checked at EVERY chunk boundary, not once at
            // pass entry (already checked once in [run] before Phase A even
            // starts — this is the PER-CHUNK re-check that guards a toggle
            // flip mid-drain).
            if (!submissionConsentEnabled()) {
                return PassResult(Outcome.CONSENT_STOPPED, sentCount = sentCount)
            }
            // Check-before-send — the SAME shared-suspension posture
            // [AcoustIdSubmissionClient.submit] itself re-checks one layer
            // down; checking here too lets this pass short-circuit to
            // RETRY without even attempting the (doomed) request.
            if (EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.ACOUSTID)) {
                return PassResult(Outcome.RETRY, sentCount = sentCount)
            }

            val submitCandidates = chunk.map { it.toSubmittableCandidate() }
            when (val result = client.submit(submitCandidates, userKey)) {
                is AcoustIdSubmitResult.Ok -> {
                    val commitAtMs = clock()
                    result.acks.forEach { ack ->
                        // The index -> songId join against THIS
                        // chunk's own ordered list, never a stored/older
                        // ordering.
                        val songId = chunk.getOrNull(ack.index)?.songId ?: return@forEach
                        // A null ack.id is TERMINAL ("sent"), not
                        // pollable and not stuck: nothing further will ever
                        // resolve it, so it must not linger as "pending"
                        // forever in Phase B's own poll query.
                        val status = if (ack.id == null) STATUS_SENT else ack.status
                        dao.recordSubmissionAck(songId, ack.id, status, commitAtMs)
                        sentCount++
                    }
                    // Any candidate in this chunk NOT covered by an ack
                    // (AcoustID accepted the batch but silently dropped an
                    // individual tuple) is left attested-and-unsent — it
                    // naturally reappears in a LATER pass's own fresh
                    // attestedUnsentCandidates() read, no special handling
                    // needed here.
                }
                AcoustIdSubmitResult.Suspended -> return PassResult(Outcome.RETRY, sentCount = sentCount)
                is AcoustIdSubmitResult.FeatureFatal -> return PassResult(Outcome.FEATURE_FATAL, sentCount = sentCount)
                is AcoustIdSubmitResult.Error -> {
                    // A whole-chunk poison Error quarantines
                    // every row in THIS chunk (bump the shared attempt
                    // bound) and CONTINUES to the next chunk — never
                    // head-of-line-blocks the healthy remainder.
                    val attemptAtMs = clock()
                    chunk.forEach { row -> dao.recordPollAttempt(row.songId, attemptAtMs) }
                }
            }
        }
        // Every chunk in this pass's own single sweep completed without an
        // early return — genuinely COMPLETED for THIS pass. [run]'s own
        // end-of-pass re-check (after Phase B) is what decides whether a
        // batch-B row attested mid-pass still needs a follow-up dispatch.
        return PassResult(Outcome.COMPLETED, sentCount = sentCount)
    }

    /**
     * Phase B — resolve. Loads [PendingEnrichmentDao.pollableSubmissions],
     * filters by [eligibleForPoll] ([EnrichmentBackoff]-bound
     * give-up — a row polled past the ceiling is simply excluded, staying
     * `pending` honestly), then batches the remainder at [POLL_BATCH_SIZE]
     * and issues ONE `/v2/submission_status` GET per batch.
     *
     * **Never abandons the whole pass on a poll failure** — unlike Phase A
     * (whose `Suspended`/`FeatureFatal` stop the ENTIRE [run]), a Phase B
     * batch error simply counts a poll attempt for that batch's rows and
     * moves to the next batch. A stalled poll never blocks Phase A's own
     * drain progress on a LATER pass — poll resolution is a courtesy
     * (Phase B legitimately recurs over time), never a
     * gate on new sends.
     *
     * **Shares [deadlineMs] with Phase A** —
     * checked at every batch boundary; a budget hit here simply leaves the
     * remaining batches un-polled for [run]'s own end-of-pass remaining-work
     * re-check to pick up on a later dispatch, the SAME "stop cleanly, never
     * mid-batch" posture [runPhaseA] establishes for its own chunks.
     */
    private suspend fun runPhaseB(
        dao: PendingEnrichmentDao,
        client: AcoustIdSubmissionClient,
        clock: () -> Long,
        pollBatchSize: Int,
        deadlineMs: Long,
    ): Int {
        val now = clock()
        val pollable = dao.pollableSubmissions().filter { it.eligibleForPoll(now) }
        var resolvedCount = 0

        for (batch in pollable.chunked(pollBatchSize)) {
            if (clock() >= deadlineMs) break
            val ids = batch.map { it.submissionId }
            val attemptAtMs = clock()
            when (val result = client.submissionStatus(ids)) {
                is AcoustIdSubmissionStatusResult.Ok -> {
                    batch.forEach { row ->
                        val resolved = result.statuses[row.submissionId]
                        if (resolved != null) {
                            dao.recordSubmissionStatus(row.songId, resolved.status)
                            resolvedCount++
                        }
                        // Every polled row counts an attempt, resolved or
                        // not — an id AcoustID's response omitted still
                        // consumed a real poll slot toward the give-up
                        // bound.
                        dao.recordPollAttempt(row.songId, attemptAtMs)
                    }
                }
                // Error/FeatureFatal/Suspended — count the attempt for every
                // row in this batch (bounded give-up applies to a chronically
                // failing poll too), advance nothing, move to the next batch.
                is AcoustIdSubmissionStatusResult.Error,
                is AcoustIdSubmissionStatusResult.FeatureFatal,
                AcoustIdSubmissionStatusResult.Suspended,
                -> batch.forEach { row -> dao.recordPollAttempt(row.songId, attemptAtMs) }
            }
        }
        return resolvedCount
    }

    private fun AttestedContributionCandidate.toSubmittableCandidate() = SubmittableFingerprintCandidate(
        songId = songId,
        fingerprint = fingerprint,
        durationSeconds = durationSeconds,
        title = title,
        artist = artist,
        album = album,
    )

    /**
     * The quarantine bound, adapted to
     * [AttestedContributionCandidate]'s projection shape rather than
     * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity]
     * itself: the BOUND VALUE is reused verbatim
     * via [EnrichmentBackoff.MAX_ATTEMPTS], the shape adapts to this
     * caller's own row type — this is a SEPARATE, submission-only bound,
     * unrelated to the identification-leg retry ceiling. A whole-chunk-poison row that has
     * *repeatedly failed drain attempts* is excluded from ALL future drains
     * — permanently quarantined, bounded by EnrichmentBackoff/attemptCount.
     *
     * **ATTEMPT-COUNT ONLY, `nowMs`/age deliberately NOT consulted here.**
     * Consulting [AttestedContributionCandidate.createdAtMs] — the row's
     * ORIGINAL fingerprint-admission timestamp, set long before attestation
     * ever happens — would silently and PERMANENTLY exclude every
     * no-match track older than the age ceiling at attestation time from ever being
     * drained — `attemptCount` never even incrementing, yet the UI reporting
     * "Queued". A never-attempted row (`attemptCount == 0`) is therefore
     * ALWAYS eligible on its first drain sweep regardless of age; only
     * REPEATED drain failures (this method's own attempt-count bump) ever
     * quarantine a row.
     *
     * No `nowMs` parameter: an unused parameter kept for a hypothetical
     * future bound is not carried; a future age-aware bound would
     * reintroduce it with a genuine caller.
     */
    private fun AttestedContributionCandidate.hasReachedPollCeiling(): Boolean =
        attemptCount >= EnrichmentBackoff.MAX_ATTEMPTS

    /**
     * The poll give-up bound, adapted to [PollableSubmission]'s
     * projection shape — reuses [EnrichmentBackoff.nextBackoffMs] (the
     * self-widening interval function, unmodified) and
     * [EnrichmentBackoff.MAX_ATTEMPTS] (the hard ceiling) verbatim; a row
     * past [EnrichmentBackoff.MAX_ATTEMPTS] polls is never eligible again
     * (age is not separately checked here — a `pending` submission has no
     * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity.createdAtMs]-
     * equivalent in this projection, and the attempt-count ceiling alone is
     * sufficient to bound Phase B's own wall-time cost, which is this
     * bound's whole purpose).
     */
    private fun PollableSubmission.eligibleForPoll(nowMs: Long): Boolean {
        if (attemptCount >= EnrichmentBackoff.MAX_ATTEMPTS) return false
        val last = lastAttemptAtMs ?: return true
        return (nowMs - last) >= EnrichmentBackoff.nextBackoffMs(attemptCount)
    }
}
