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

package com.voxmachinaaudio.player.data.enrichment

import android.util.Log
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient
import com.voxmachinaaudio.player.data.enrichment.network.AcoustIdLookupResult
import com.voxmachinaaudio.player.data.enrichment.network.ArtDownloadResult
import com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient
import com.voxmachinaaudio.player.data.enrichment.network.CoverArtResult
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentFetchCache
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentRetryAfterHints
import com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient
import com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzRecordingResult
import com.voxmachinaaudio.player.data.enrichment.network.ReleaseCandidate
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import com.voxmachinaaudio.player.data.loudness.scan.ScanWorkClass
import java.io.File
import kotlin.random.Random

/**
 * `ScanWorkClass.ENRICHMENT_FETCH`'s LIVE producer core.
 *
 * **A plain top-level `object`, deliberately NOT a [androidx.work.CoroutineWorker]
 * instance method — mirrors [com.voxmachinaaudio.player.data.loudness.scan.BackfillPass]'s
 * own "`doWork` is a one-line delegator" precedent (that class's own KDoc: "no
 * `CoroutineWorker` machinery... needed" for the pass logic itself to be
 * unit-testable).** [run] takes every dependency
 * as a plain parameter — no `Context`, no `WorkerParameters` — so the
 * ENTIRE fetch/backoff/dedup/consent-gate machinery is exercised by plain
 * JVM tests against fake DAOs and [MockWebServer3]-backed clients, with
 * ZERO `CoroutineWorker` construction anywhere in the test suite (this
 * codebase has no `work-testing` dependency, per [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorker]'s
 * own documented constraint).
 *
 * **The consent gate — the FIRST thing [run] checks, before any DB read or network
 * call.** [EnrichmentFetchAdmission.isFetchAdmitted] gates the ENTIRE pass;
 * a `false` reading returns immediately with [PassResult.workRemaining] =
 * `false` (nothing pending — there is nothing this pass could have done),
 * having touched neither [pendingEnrichmentDao] nor any network client. This
 * is the single choke-point the zero-admission test (no `ENRICHMENT_FETCH`
 * admission when the flag is absent/false) verifies against.
 *
 * **Idempotent-on-resume, by construction rather than by explicit recovery
 * logic.** Every AcoustID /
 * MusicBrainz / Cover Art Archive call this pass makes is a pure, read-only
 * lookup (GET; AcoustID's OWN `/v2/lookup` is idempotent by API contract —
 * the lookup-only posture is what MAKES this idempotency free). A
 * crash between "network call succeeded" and "DB write committed" is
 * therefore never a double-submission hazard — the next pass simply re-reads
 * the row's CURRENT stage from Room and repeats the lookup for that stage,
 * which the remote service answers identically (modulo the ordinary
 * eventual-consistency window a distributed database might have, outside
 * our control). Each stage transition is a SINGLE atomic `UPDATE`
 * ([PendingEnrichmentDao.recordRecordingMbidAndAdvance] etc.), so a mid-write crash lands the
 * row at EITHER its pre-attempt stage (safe to retry) or its post-attempt
 * stage (already advanced, nothing left to do) — never a partially-written
 * intermediate.
 *
 * **Album-cluster dedup + response caching** ([EnrichmentFetchCache]) is
 * consulted BEFORE issuing a MusicBrainz/CAA network call at the RELEASE and
 * ART stages respectively — a release or its art already resolved for one
 * track in an album is reused for every sibling track without a second
 * network round-trip.
 */
object EnrichmentFetchPass {

    /** Result of one [run] invocation. [workRemaining] tells the caller
     *  ([EnrichmentFetchWorker]) whether more eligible-but-not-yet-attempted
     *  or backoff-waiting rows exist (feeding the self-rechain decision)
     *  or the queue drained/nothing was admitted. [processedCount] — the
     *  wake-storm guard's own input (mirrors
     *  [com.voxmachinaaudio.player.data.loudness.scan.BackfillPass]'s own
     *  `AtomicInteger` progress count) — counts rows that genuinely advanced
     *  or reached a terminal outcome this pass (ADVANCED or TERMINAL, never
     *  BACKOFF_WAITING). [featureFatal] is `true` when this
     *  pass abandoned via [RowOutcome.FEATURE_FATAL] (an invalid/blank
     *  AcoustID key, or an equivalent MusicBrainz/CAA config fault). A live
     *  401 mid-pass can leave `processedCount > 0` from EARLIER rows that
     *  genuinely advanced before the feature-fatal row was hit — without this
     *  signal, a naive progress-driven rechain would read that progress as
     *  "keep going" and re-hammer the doomed AcoustID request for as long as
     *  the config stays broken. */
    data class PassResult(val workRemaining: Boolean, val processedCount: Int = 0, val featureFatal: Boolean = false)

    /** Permissive default governor-inputs supplier. It is unconditionally
     *  [ScanGovernor.Verdict.Admitted] (never halts), so the per-row governor
     *  recheck is a strict no-op for every caller that does not explicitly
     *  inject a real device-state supplier. Production
     *  ([EnrichmentFetchWorker.doWork]) always supplies a real
     *  [com.voxmachinaaudio.player.data.loudness.scan.AndroidScanGovernorInputs]-backed
     *  snapshot. */
    private fun permissiveGovernorInputs(): ScanGovernor.ScanGovernorInputs = ScanGovernor.ScanGovernorInputs(
        isCharging = true,
        batteryLevelPercent = 100,
        isPowerSaveMode = false,
        coreCount = 8,
        isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE,
        msSinceThermalRecovery = null,
        sessionActive = false,
        assayInFlight = false,
        isInteractive = false,
    )

    /**
     * Drive one pass of the MBID -> RELEASE -> ART pipeline for every
     * eligible [PendingEnrichmentEntity] row. See class KDoc for the consent
     * gate, idempotency argument, and dedup/cache discipline.
     *
     * **Bounded — PER-STAGE wall-clock budget + per-row governor recheck,
     * converged on [EnrichmentFingerprintPass]'s shape.** Before
     * starting each new row (never mid-network-call — an in-progress row
     * always runs to completion), each STAGE's own segment
     * ([processStageSegment]) checks [EnrichmentPassTiming.budgetExceeded]
     * against [clock] (the SAME clock this pass already threads for attempt
     * timestamps) using that stage's OWN reserved-fraction sub-budget
     * ([EnrichmentPassTiming.stageSubBudgetMs]: `remaining wall-clock ÷ remaining stage count`, recomputed
     * from the ACTUAL elapsed clock at THAT stage's real segment start, not
     * a single shared [batchStartMs]) and re-checks
     * [ScanGovernor.decide]`(`[ScanWorkClass.ENRICHMENT_FETCH]`, ...)` via
     * [governorInputs] — either abandons the REMAINDER of that STAGE's own
     * snapshot at that row boundary (moving on to the NEXT stage's own
     * segment, never the whole pass, on a budget bail) or the whole pass (on
     * a governor Halt or [RowOutcome.FEATURE_FATAL]), reporting
     * [PassResult.workRemaining] = `true`, mirroring
     * [EnrichmentFingerprintPass.run]'s own uniform-ABANDON posture. **A
     * saturated MBID backlog therefore cannot consume the ENTIRE pass and
     * starve RELEASE/ART.**
     */
    suspend fun run(
        pendingEnrichmentDao: PendingEnrichmentDao,
        songDao: SongDao,
        acoustIdClient: AcoustIdApiClient,
        musicBrainzClient: MusicBrainzApiClient,
        coverArtClient: CoverArtArchiveClient,
        artCache: EnrichmentArtCache,
        egressConsentEnabled: Boolean,
        clock: () -> Long = System::currentTimeMillis,
        // The release-scoped candidate store
        // (EnrichmentCandidateDao's own class KDoc). Threaded through to
        // processReleaseStage/processArtStage, which write/read the
        // resolved release there instead of on PendingEnrichmentEntity (grain
        // split). A required (non-defaulted) parameter — every real
        // production caller (EnrichmentFetchWorker.doWork) supplies
        // AppDatabase.enrichmentCandidateDao(); no test double is exempt from
        // exercising the same seam the production write path depends on.
        candidateDao: EnrichmentCandidateDao,
        // Per-row governor recheck,
        // converged on EnrichmentFingerprintPass's own shape. Defaults to
        // permissiveGovernorInputs() (never halts); production supplies
        // the real device-state snapshot.
        governorInputs: () -> ScanGovernor.ScanGovernorInputs = ::permissiveGovernorInputs,
        // Fleet-desync jitter on the
        // identification-leg retry gate ([EnrichmentBackoff.isEligibleForAttemptJittered]).
        // Injectable exactly like [clock]/[governorInputs] above; production
        // accepts the default [Random.Default], tests inject a deterministic
        // double to keep asserting exact backoff-boundary deadlines.
        rng: Random = Random.Default,
    ): PassResult {
        // The sole admission choke-point (class KDoc). No DB read,
        // no network call, above this line's evaluation.
        if (!EnrichmentFetchAdmission.isFetchAdmitted(egressConsentEnabled)) {
            return PassResult(workRemaining = false)
        }

        // Once per admitted pass: delete every cached preview and original no
        // unreviewed candidate row points to. A failed sweep never fails the pass.
        try {
            artCache.sweep {
                candidateDao.unreviewedArtLocators().map { File(it).nameWithoutExtension }.toSet()
            }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "run: art cache sweep failed; continuing the pass", e)
        }

        val now = clock()
        val batchStartMs = now

        // Snapshot ALL THREE stage work-lists up front,
        // before ANY stage's loop begins, grouped BY STAGE — not a live
        // flattened re-query mid-pass. A row
        // [processRow] advances from RELEASE -> ART earlier in THIS SAME
        // pass must NOT be immediately re-picked-up by the ART iteration
        // below, preserving the "one stage transition per row per pass"
        // shape this class's idempotent-on-resume argument assumes. Three separate per-stage
        // lists let each stage below carry its OWN reserved-fraction sub-budget,
        // so a saturated MBID backlog cannot consume the
        // entire pass budget and starve RELEASE/ART permanently (the
        // AcoustID twin of the Discogs SEARCH/RESOLVE hazard).
        val stageWorkLists = listOf(
            EnrichmentStage.MBID to pendingEnrichmentDao.findByStage(EnrichmentStage.MBID),
            EnrichmentStage.RELEASE to pendingEnrichmentDao.findByStage(EnrichmentStage.RELEASE),
            EnrichmentStage.ART to pendingEnrichmentDao.findByStage(EnrichmentStage.ART),
        )

        var workRemaining = false
        var processedCount = 0
        for ((index, stageAndRows) in stageWorkLists.withIndex()) {
            val (stage, rows) = stageAndRows
            val remainingStageCount = stageWorkLists.size - index
            val segmentResult = processStageSegment(
                stage = stage,
                rows = rows,
                batchStartMs = batchStartMs,
                remainingStageCount = remainingStageCount,
                now = now,
                pendingEnrichmentDao = pendingEnrichmentDao,
                songDao = songDao,
                acoustIdClient = acoustIdClient,
                musicBrainzClient = musicBrainzClient,
                coverArtClient = coverArtClient,
                artCache = artCache,
                candidateDao = candidateDao,
                governorInputs = governorInputs,
                clock = clock,
                rng = rng,
            )
            workRemaining = workRemaining || segmentResult.workRemaining
            processedCount += segmentResult.processedCount
            if (segmentResult.featureFatal) {
                // A feature-fatal outcome mirrors ScanGovernor.Verdict.Halt's
                // own whole-pass-abandon shape. This row and every remaining row in this pass's
                // snapshot (including any LATER stage's own work list) are
                // left AT THEIR CURRENT STAGE — abandon the ENTIRE pass, not
                // merely this stage's own segment.
                return PassResult(workRemaining = true, processedCount = processedCount, featureFatal = true)
            }
        }
        return PassResult(workRemaining = workRemaining, processedCount = processedCount, featureFatal = false)
    }

    private const val TAG = "EnrichmentFetchPass"

    private enum class RowOutcome { ADVANCED, TERMINAL, BACKOFF_WAITING, FEATURE_FATAL }

    /**
     * Result of one stage's own segment. [featureFatal] `true` means the caller must abandon the
     * ENTIRE pass (mirrors [PassResult.featureFatal]'s own contract), not
     * merely this stage's segment.
     */
    private data class StageSegmentResult(val workRemaining: Boolean, val processedCount: Int, val featureFatal: Boolean)

    /**
     * Walk ONE stage's already-snapshotted [rows] list under its OWN
     * reserved-fraction sub-budget. [batchStartMs]/[remainingStageCount] feed
     * [EnrichmentPassTiming.stageSubBudgetMs] — the sub-budget and the
     * segment-start clock read used to check it are BOTH taken fresh, right
     * here, at this stage's REAL segment start (never a value the caller
     * pre-computed before an earlier stage ran — dynamic recompute, not
     * static pre-allocation), so a caller iterating stages
     * in sequence naturally hands an under-saturated earlier stage's unused
     * slack forward to this one.
     */
    private suspend fun processStageSegment(
        stage: EnrichmentStage,
        rows: List<PendingEnrichmentEntity>,
        batchStartMs: Long,
        remainingStageCount: Int,
        now: Long,
        pendingEnrichmentDao: PendingEnrichmentDao,
        songDao: SongDao,
        acoustIdClient: AcoustIdApiClient,
        musicBrainzClient: MusicBrainzApiClient,
        coverArtClient: CoverArtArchiveClient,
        artCache: EnrichmentArtCache,
        candidateDao: EnrichmentCandidateDao,
        governorInputs: () -> ScanGovernor.ScanGovernorInputs,
        clock: () -> Long,
        rng: Random,
    ): StageSegmentResult {
        val stageStartMs = clock()
        val stageSubBudgetMs = EnrichmentPassTiming.stageSubBudgetMs(batchStartMs, stageStartMs, remainingStageCount)
        var workRemaining = false
        var processedCount = 0
        for (row in rows) {
            if (EnrichmentPassTiming.budgetExceeded(stageStartMs, clock(), stageSubBudgetMs)) {
                // This STAGE's own reserved-fraction sub-budget
                // — gates only the START of the next row, never an
                // in-progress network call. Bails on THIS stage's remaining
                // rows only; the caller's loop still proceeds to the NEXT
                // stage's own segment (its own fresh sub-budget, recomputed
                // from whatever wall-clock genuinely remains) — never a
                // whole-pass abandon, unlike the governor Halt below.
                workRemaining = true
                break
            }
            if (ScanGovernor.decide(ScanWorkClass.ENRICHMENT_FETCH, governorInputs()) is ScanGovernor.Verdict.Halt) {
                // Uniform ABANDON (ScanGovernor class KDoc) — the REMAINING
                // rows in THIS stage's snapshot are simply left for the next
                // tick. A device-state halt applies globally, not per-stage —
                // mirrors DiscogsFetchPass's own per-loop-break shape: the
                // NEXT stage's own segment immediately re-evaluates the SAME
                // governor verdict and halts too, so the net effect across
                // the whole pass is a whole-pass abandon, just expressed
                // per-segment.
                workRemaining = true
                break
            }

            val outcome = processRow(
                row = row,
                stage = stage,
                now = now,
                pendingEnrichmentDao = pendingEnrichmentDao,
                songDao = songDao,
                acoustIdClient = acoustIdClient,
                musicBrainzClient = musicBrainzClient,
                coverArtClient = coverArtClient,
                artCache = artCache,
                candidateDao = candidateDao,
                rng = rng,
            )
            when (outcome) {
                RowOutcome.BACKOFF_WAITING -> workRemaining = true
                RowOutcome.ADVANCED, RowOutcome.TERMINAL -> processedCount++
                RowOutcome.FEATURE_FATAL -> {
                    // NO recordAttemptFailure charged (processRow/its
                    // stage handlers never called it for this outcome), NO
                    // stage change. Log-only diagnostic — no persisted state,
                    // no UI surface. The caller (run()) abandons the ENTIRE
                    // pass on this signal, not merely this stage's segment.
                    Log.w(
                        TAG,
                        "Enrichment feature-fatal detected at stage=$stage songId=${row.songId} " +
                            "— abandoning pass, row left unchanged (no attempt charged). Fix the " +
                            "underlying config (API key / auth) and the queue resumes automatically.",
                    )
                    return StageSegmentResult(workRemaining = true, processedCount = processedCount, featureFatal = true)
                }
            }
        }
        return StageSegmentResult(workRemaining = workRemaining, processedCount = processedCount, featureFatal = false)
    }

    /** Maps a [EnrichmentStage] to the [EnrichmentHostRateLimiter.Host] its
     *  network call would target — `null` for a stage that fires no request
     *  (FINGERPRINT/DONE/FAILED are already handled as direct TERMINAL by
     *  [processRow]'s own `when`, never reaching the host-suspend check
     *  above, but this mapping stays total/exhaustive for clarity). */
    private fun hostForStage(stage: EnrichmentStage): EnrichmentHostRateLimiter.Host? = when (stage) {
        EnrichmentStage.MBID -> EnrichmentHostRateLimiter.Host.ACOUSTID
        EnrichmentStage.RELEASE -> EnrichmentHostRateLimiter.Host.MUSICBRAINZ
        EnrichmentStage.ART -> EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE
        EnrichmentStage.FINGERPRINT, EnrichmentStage.DONE, EnrichmentStage.FAILED -> null
    }

    private suspend fun processRow(
        row: PendingEnrichmentEntity,
        stage: EnrichmentStage,
        now: Long,
        pendingEnrichmentDao: PendingEnrichmentDao,
        songDao: SongDao,
        acoustIdClient: AcoustIdApiClient,
        musicBrainzClient: MusicBrainzApiClient,
        coverArtClient: CoverArtArchiveClient,
        artCache: EnrichmentArtCache,
        candidateDao: EnrichmentCandidateDao,
        rng: Random,
    ): RowOutcome {
        // An operational
        // failure (429/5xx/timeout/IO/RuntimeException) NEVER produces a
        // terminal row here — no attempt-count or age ceiling
        // exists. Every deterministic-permanent outcome (genuine no-match, malformed
        // request, not-found) routes DIRECTLY to terminal at its own
        // classification call site below.
        //
        // Thread the server's own Retry-After hint
        // (if one was recorded on a prior 429/503 for this row) as a FLOOR
        // on the ordinary exponential wait. A null hint (never rate-limited,
        // or the header was absent/unparseable) leaves the ordinary schedule
        // unchanged. See EnrichmentRetryAfterHints' own class KDoc.
        val retryAfterHintMs = EnrichmentRetryAfterHints.get(row.songId)
        // Jittered eligibility, not
        // the bare EnrichmentBackoff.isEligibleForAttempt. Jitter is folded
        // in ON TOP of the already-Retry-After-merged interval (see
        // isEligibleForAttemptJittered's own KDoc) so a uniform server hint
        // never swallows the fleet-desync jitter.
        //
        // INDEPENDENT of the host-level isSuspended
        // check just below: this gate reads PER-ROW state
        // (row.lastAttemptAtMs/attemptCount, its own rng draw); the check
        // below reads HOST-level state (EnrichmentHostRateLimiter's
        // suspendedUntilMs, its OWN separate rng draw at recordSuspension
        // time). Both are AND-gates a row must clear, evaluated
        // independently — the effective wait a row experiences is
        // max(this row-level jittered deadline, the host's own suspension
        // deadline), NEVER a sum of the two. A future "simplification"
        // threading one rng draw through both would silently reintroduce
        // the exact lockstep-stacking this gate exists to break.
        if (!EnrichmentBackoff.isEligibleForAttemptJittered(row, now, retryAfterHintMs, rng)) {
            return RowOutcome.BACKOFF_WAITING
        }

        // HOST-level Retry-After/503 suspension, checked BEFORE dispatching
        // to any client. A server's Retry-After is otherwise honored only
        // per-songId (EnrichmentRetryAfterHints above), so
        // during a whole-host outage (e.g. MusicBrainz answering 503
        // Retry-After: 120 to everything) the pass would keep firing one request
        // per second at the SAME host — a different row each time, each
        // carrying no hint of its own. EnrichmentHostRateLimiter.isSuspended
        // is the queue-level "stop" this row's own stage maps to; a
        // suspended host means this row is simply left at its current
        // stage — no network call, no attempt charged (host-level backoff is
        // not this row's own fault) — mirroring every other BACKOFF_WAITING
        // outcome's idempotent-on-resume shape.
        //
        // INDEPENDENT of the row-level jittered
        // eligibility gate just above (see that gate's own comment): this
        // is a SECOND, separate AND-gate over HOST state, not a
        // continuation of the row-level one. Do not fold the two rng draws
        // into one — they answer different questions on different clocks.
        val host = hostForStage(stage)
        if (host != null && EnrichmentHostRateLimiter.isSuspended(host)) {
            return RowOutcome.BACKOFF_WAITING
        }

        return when (stage) {
            EnrichmentStage.MBID -> processMbidStage(row, now, pendingEnrichmentDao, songDao, acoustIdClient)
            EnrichmentStage.RELEASE -> processReleaseStage(row, now, pendingEnrichmentDao, candidateDao, musicBrainzClient)
            EnrichmentStage.ART -> processArtStage(row, now, pendingEnrichmentDao, candidateDao, coverArtClient, artCache)
            EnrichmentStage.FINGERPRINT, EnrichmentStage.DONE, EnrichmentStage.FAILED -> RowOutcome.TERMINAL
        }
    }

    private suspend fun processMbidStage(
        row: PendingEnrichmentEntity,
        now: Long,
        dao: PendingEnrichmentDao,
        songDao: SongDao,
        client: AcoustIdApiClient,
    ): RowOutcome {
        // Idempotent stage-skip on
        // re-admission. Nothing in production currently sets readmitCount > 0,
        // so this branch is presently unreachable, kept as a defensive skip
        // should a re-admission mechanism populate readmitCount. A row
        // reaching here with a non-null recordingMbid therefore already
        // resolved AcoustID successfully in a PRIOR cycle — it was
        // re-admitted only because a LATER stage (RELEASE/ART) failed
        // transiently, never because AcoustID itself was ever the down
        // host this time. Re-issuing the AcoustID lookup here would charge
        // egress against a host that already succeeded, defeating the skip's
        // whole point. A fresh (never-re-admitted) row always has
        // recordingMbid == null — it cannot reach the MBID stage's own
        // success write before running this method for the first time.
        //
        // **Also gated on `readmitCount > 0`
        // — belt-and-suspenders, not strictly load-bearing here.**
        // [PendingEnrichmentDao.recordRecordingMbidAndAdvance] writes
        // recordingMbid AND advances the stage together in ONE atomic
        // `UPDATE` (that method's own KDoc), so unlike the RELEASE stage's
        // non-atomic candidate-then-advance pair, there is no crash window
        // that could strand a NEVER-re-admitted row at MBID with
        // recordingMbid already populated — `readmitCount > 0` is always
        // true whenever `recordingMbid != null` at this stage today. The
        // explicit check is kept anyway so this skip's scoping does not
        // silently depend on that atomicity argument staying true forever.
        //
        // **Write-shape choice — deliberately
        // reuses [PendingEnrichmentDao.recordRecordingMbidAndAdvance] here,
        // re-writing the row's OWN already-current `recordingMbid`/`score`
        // values, rather than the bare [PendingEnrichmentDao.advanceStage]
        // the RELEASE-stage sibling skip uses below.** Not full symmetry with
        // that sibling, and deliberately so: the RELEASE skip has NO fresh
        // field values to persist (the release-scoped candidate rows and the
        // recording-scoped `fetchedTitle`/`fetchedArtist`/etc. were already
        // durably written by a PRIOR cycle's real resolve — `advanceStage`'s
        // bare stage bump is all that call site needs). This MBID skip DOES
        // already hold the values worth persisting right here
        // (`existingRecordingMbid`/`row.score`, read off the row moments
        // above) — reusing the existing atomic write is simpler than
        // introducing a second single-purpose "just advance the stage" DAO
        // call for a skip whose one active branch already has the atomic
        // write it needs at hand, and keeps this method's OWN two code paths
        // (fresh resolve below, and this skip) converged on the identical
        // DAO call rather than forking write shapes for no behavioral gain.
        val existingRecordingMbid = row.recordingMbid
        if (row.readmitCount > 0 && existingRecordingMbid != null) {
            dao.recordRecordingMbidAndAdvance(
                row.songId,
                existingRecordingMbid,
                row.score,
                EnrichmentStage.RELEASE,
                now,
            )
            return RowOutcome.ADVANCED
        }
        val fingerprint = row.fingerprint
        val song = songDao.findSongById(row.songId)
        if (fingerprint == null || song == null) {
            // Defensive terminal transition — the fingerprint stage's contract guarantees
            // MBID-stage rows carry a non-null fingerprint (recordOutcome's
            // KDoc: written in the SAME statement as the FINGERPRINT->MBID
            // advance), and a songId with no library row is orphaned (a
            // rescan/delete raced ahead of this pass). Neither condition is
            // transient — retrying cannot self-heal a missing fingerprint or
            // a deleted song, so this is a direct terminal, not a
            // recordAttemptFailure candidate.
            dao.recordTerminalFailureAndAdvance(
                songId = row.songId,
                attemptAtMs = now,
                failureReason = if (fingerprint == null) FAILURE_REASON_MISSING_FINGERPRINT else FAILURE_REASON_ORPHANED_SONG,
                newStage = EnrichmentStage.FAILED,
                updatedAtMs = now,
            )
            return RowOutcome.TERMINAL
        }
        val durationSeconds = (song.durationMs / 1000L).toInt().coerceAtLeast(1)
        return try {
            when (val result = client.lookup(fingerprint, durationSeconds)) {
                is AcoustIdLookupResult.Matched -> {
                    EnrichmentRetryAfterHints.clear(row.songId)
                    dao.recordRecordingMbidAndAdvance(
                        row.songId,
                        result.recordingMbid,
                        result.score,
                        EnrichmentStage.RELEASE,
                        now,
                    )
                    RowOutcome.ADVANCED
                }
                is AcoustIdLookupResult.NoMatch -> {
                    // A genuine, deterministic non-match — the same fingerprint will not
                    // resolve differently, so there is no point retrying and this is
                    // terminal immediately (mirrors recordFingerprintFailureAndAdvance's
                    // direct-terminal posture for a deterministic outcome).
                    EnrichmentRetryAfterHints.clear(row.songId)
                    dao.recordTerminalFailureAndAdvance(
                        songId = row.songId,
                        attemptAtMs = now,
                        failureReason = FAILURE_REASON_ACOUSTID_NO_MATCH,
                        newStage = EnrichmentStage.FAILED,
                        updatedAtMs = now,
                    )
                    RowOutcome.TERMINAL
                }
                is AcoustIdLookupResult.Error.Http -> {
                    // Permanent-direct-terminal routing. A structurally-invalid
                    // fingerprint/duration request (400) or a genuinely
                    // not-found lookup (404) are DETERMINISTIC — retrying
                    // cannot self-heal either, so they route directly to
                    // terminal here rather than ever being treated as an
                    // operational (retry-forever) failure. Every OTHER
                    // Http code (5xx, and any other unclassified status) is
                    // operational — the ordinary backoff path.
                    EnrichmentRetryAfterHints.clear(row.songId)
                    when (result.code) {
                        400 -> {
                            dao.recordTerminalFailureAndAdvance(
                                songId = row.songId,
                                attemptAtMs = now,
                                failureReason = FAILURE_REASON_ACOUSTID_MALFORMED_REQUEST,
                                newStage = EnrichmentStage.FAILED,
                                updatedAtMs = now,
                            )
                            RowOutcome.TERMINAL
                        }
                        404 -> {
                            dao.recordTerminalFailureAndAdvance(
                                songId = row.songId,
                                attemptAtMs = now,
                                failureReason = FAILURE_REASON_ACOUSTID_NOT_FOUND,
                                newStage = EnrichmentStage.FAILED,
                                updatedAtMs = now,
                            )
                            RowOutcome.TERMINAL
                        }
                        else -> {
                            // Non-429 transient host backpressure:
                            // an unclassified/5xx Http code is host distress,
                            // not a row-content problem — widen ACOUSTID's
                            // steady-state pacing the same way a 429/503
                            // already does, without a hard suspension.
                            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.ACOUSTID)
                            dao.recordAttemptFailure(row.songId, now, "acoustid_http_${result.code}")
                            RowOutcome.BACKOFF_WAITING
                        }
                    }
                }
                is AcoustIdLookupResult.Error.Body -> {
                    // A body-origin
                    // error (a 2xx response AcoustID itself flagged
                    // non-"ok", or an unparseable body, code -1) is transient
                    // by DEFAULT here, regardless of its own numeric value —
                    // the dual-origin split's whole point (this class's own
                    // KDoc) is that a body code that numerically equals
                    // 400/404 must NEVER misroute to the Http branch's
                    // permanent-terminal handling above.
                    //
                    // **A narrow allow-list exception, each
                    // member independently justified.** AcoustID's
                    // `error.code` vocabulary includes `3`
                    // (ERROR_INVALID_FINGERPRINT) — CONFIRMED reachable from
                    // `/v2/lookup`: raised by `LookupHandlerParams._parse_query`
                    // in the canonical `acoustid-server` source
                    // (`acoustid/api/v2/__init__.py`). `8` (ERROR_INVALID_DURATION)
                    // is a deterministic client-malformed condition BY KIND —
                    // an invalid duration is a fixed property of the request,
                    // so retry never helps, and terminal is the correct
                    // classification IF the server ever emits it from this
                    // path. Its reachability from `/v2/lookup` specifically
                    // is UNVERIFIED: the `acoustid-server` source raises
                    // `InvalidDurationError` only from the
                    // `/v2/submit` path (`SubmitHandlerParams
                    // ._parse_duration_and_format`), not from
                    // `LookupHandlerParams._parse_query`. Code `8` is kept in
                    // this allow-list DEFENSIVELY: terminal-if-emitted
                    // (correct, deterministic) and inert-if-not (the branch
                    // simply never fires); a live `/v2/lookup` repro is the
                    // only definitive settle (see [ACOUSTID_DETERMINISTIC_BODY_ERROR_CODES]'s own
                    // KDoc). Treating either code as transient burns an
                    // unbounded retry-forever cadence (no ceiling exists) against a
                    // request AcoustID already rejected as structurally
                    // malformed, charged against the SAME shared fleet key
                    // every other row shares. Routed DIRECTLY to terminal
                    // here, mirroring the Http-branch's own permanent-
                    // direct-terminal shape immediately above. Every OTHER
                    // body code
                    // (including `6` = ERROR_INVALID_USER_APIKEY, a key/auth
                    // condition of the SAME species as code `4`'s existing
                    // FeatureFatal routing — see [AcoustIdApiClient]'s own
                    // `classifyHttpFailure`/`parseLookupResponse` KDoc) stays
                    // transient, the safe default that prevents a per-row
                    // terminal write from stranding one row while every
                    // sibling keeps burning its budget against a systemic
                    // cause.
                    //
                    // Code `6`'s
                    // transient routing is additionally INERT, not merely
                    // lenient: AcoustID's `/v2/lookup` accepts only `client`,
                    // `fingerprint`, and `duration` (never a user-key
                    // parameter), so ERROR_INVALID_USER_APIKEY is
                    // unreachable-by-construction from this call path.
                    EnrichmentRetryAfterHints.clear(row.songId)
                    if (result.code in ACOUSTID_DETERMINISTIC_BODY_ERROR_CODES) {
                        dao.recordTerminalFailureAndAdvance(
                            songId = row.songId,
                            attemptAtMs = now,
                            failureReason = FAILURE_REASON_ACOUSTID_MALFORMED_BODY,
                            newStage = EnrichmentStage.FAILED,
                            updatedAtMs = now,
                        )
                        RowOutcome.TERMINAL
                    } else {
                        // A non-deterministic body-error code is
                        // still host-side distress (not the caller's own
                        // content), same widen as the Http else-arm above.
                        EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.ACOUSTID)
                        dao.recordAttemptFailure(row.songId, now, "acoustid_body_error_${result.code}")
                        RowOutcome.BACKOFF_WAITING
                    }
                }
                is AcoustIdLookupResult.FeatureFatal -> {
                    // NO recordAttemptFailure (do not burn an
                    // attempt), NO stage change. run()'s own FEATURE_FATAL
                    // handling logs the diagnostic and abandons the pass.
                    RowOutcome.FEATURE_FATAL
                }
                is AcoustIdLookupResult.RateLimited -> {
                    // Transient, but honor the server's own
                    // Retry-After hint as a floor on the next attempt.
                    if (result.retryAfterMs != null) {
                        EnrichmentRetryAfterHints.record(row.songId, result.retryAfterMs)
                    }
                    // HOST-level suspend,
                    // not just this one row's own hint (see processRow's own
                    // check-side comment above for the full hazard this closes).
                    EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.ACOUSTID, result.retryAfterMs)
                    dao.recordAttemptFailure(row.songId, now, "acoustid_rate_limited")
                    RowOutcome.BACKOFF_WAITING
                }
            }
        } catch (e: java.io.IOException) {
            // An exception path resolves to neither
            // an advance nor a fresh rate-limited reading; a stale hint from
            // an EARLIER attempt at this stage must not mis-floor this row's
            // next attempt (EnrichmentRetryAfterHints.clear's own KDoc
            // contract).
            EnrichmentRetryAfterHints.clear(row.songId)
            // An IOException from the AcoustID call is host/transport
            // distress — widen the same way a 429/503 does.
            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.ACOUSTID)
            dao.recordAttemptFailure(row.songId, now, "acoustid_io_exception:${e.javaClass.simpleName}")
            RowOutcome.BACKOFF_WAITING
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // Defense-in-depth (symmetry): an uncaught
            // non-IO RuntimeException from the AcoustID call would otherwise
            // escape processRow/run()'s loop and abort the ENTIRE pass for
            // every remaining row, not just this one -- the same
            // defense-in-depth the RELEASE and ART stages already carry.
            EnrichmentRetryAfterHints.clear(row.songId)
            // An uncaught RuntimeException is unclassified host
            // distress by the same defense-in-depth logic — widen.
            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.ACOUSTID)
            dao.recordAttemptFailure(row.songId, now, "acoustid_runtime_exception:${e.javaClass.simpleName}")
            RowOutcome.BACKOFF_WAITING
        }
    }

    /**
     * **Writes EVERY candidate release, not
     * just `rank = 0`.** [dao]'s own
     * [PendingEnrichmentDao.recordReleaseMbidAndAdvance] persists ONLY the
     * recording-scoped `fetchedTitle`/`fetchedArtist` (grain split);
     * the release-scoped fields are written to
     * [candidateDao] as ONE [EnrichmentCandidateEntity] row PER candidate,
     * bounded to the first [MAX_CANDIDATES] MusicBrainz returned (rank
     * order), via a SINGLE [EnrichmentCandidateDao.insertAll] call,
     * issued IMMEDIATELY BEFORE the stage-advance statement below. **Not
     * cross-table-atomic** (Room affords no single statement across
     * `enrichment_candidate` and `pending_enrichment`) — but idempotent on
     * retry: a crash between the two leaves the row at RELEASE (candidate
     * rows already written), and the NEXT pass re-resolves the SAME
     * recording (`lookupRecording` is idempotent, class KDoc) and
     * re-inserts the SAME `(songId, rank)` rows via `OnConflictStrategy.REPLACE`
     * ([EnrichmentCandidateEntity]'s own class KDoc makes this exact
     * argument) rather than duplicating or failing.
     *
     * An empty candidate list (an honest "recording carries no release"
     * absence) writes ZERO candidate rows — [EnrichmentCandidateEntity.releaseMbid]
     * is non-null by contract (that class's own KDoc); "no release" is
     * represented by the ABSENCE of any row for this songId, not a row with
     * a null field.
     */
    private suspend fun processReleaseStage(
        row: PendingEnrichmentEntity,
        now: Long,
        dao: PendingEnrichmentDao,
        candidateDao: EnrichmentCandidateDao,
        client: MusicBrainzApiClient,
    ): RowOutcome {
        val recordingMbid = row.recordingMbid
        if (recordingMbid == null) {
            dao.recordTerminalFailureAndAdvance(
                songId = row.songId,
                attemptAtMs = now,
                failureReason = FAILURE_REASON_MISSING_RECORDING_MBID,
                newStage = EnrichmentStage.FAILED,
                updatedAtMs = now,
            )
            return RowOutcome.TERMINAL
        }

        // Idempotent stage-skip on
        // re-admission, RELEASE-stage sibling of processMbidStage's own
        // skip above. Nothing in production currently sets readmitCount > 0,
        // so this skip is presently unreachable, kept as a defensive skip
        // should a re-admission mechanism populate readmitCount. A
        // re-admission resets stage to MBID (from which processMbidStage's
        // own skip, when it fires, advances straight back here) but never
        // touches EnrichmentCandidateEntity rows — a
        // non-empty candidate set for a RE-ADMITTED row can therefore ONLY
        // exist because a PRIOR cycle's MusicBrainz resolve already
        // succeeded (writeCandidateRows is the sole writer, always called
        // together with the Resolved branch below) and this row was
        // re-admitted because a LATER stage (ART) failed transiently.
        // Re-querying MusicBrainz here would charge egress against a host
        // that already succeeded.
        //
        // **Gated on `readmitCount > 0`, NOT merely "candidates non-empty".**
        // A row that is
        // STILL at RELEASE (never advanced, `readmitCount == 0`) can ALSO
        // carry a non-empty candidate set — this method's own KDoc names
        // the exact mechanism: "a crash between the two [writeCandidateRows
        // and recordReleaseMbidAndAdvance] leaves the row at RELEASE
        // (candidate rows already written)," and the next pass is REQUIRED
        // to re-resolve (MusicBrainz answering differently, or the same,
        // across two lookups is the very case [writeCandidateRows]'s own
        // KDoc documents [EnrichmentCandidateDao.replaceAllForSong]
        // handling). Skipping the MB call there would silently strand a
        // STALE candidate set instead of replacing it. `readmitCount > 0`
        // is the one field that ONLY a genuine re-admission ever set, so
        // this skip fires ONLY for a row that has genuinely round-tripped
        // through FAILED -> re-admission at least once — never for an
        // ordinary crash-recovery resume.
        //
        // **Also requires `fetchedTitle != null`.**
        // `readmitCount > 0 && candidates.isNotEmpty()` alone is not quite
        // enough: a row can crash-strand mid the non-atomic
        // `writeCandidateRows` -> [dao]'s own
        // [PendingEnrichmentDao.recordReleaseMbidAndAdvance] pair — candidate
        // rows written, `fetchedTitle`/`fetchedArtist` NOT yet written, stage
        // STILL AT RELEASE (that write's own atomic advance never committed).
        // If that same row then separately reached a terminal state at
        // `readmitCount == 0` (a LATER, unrelated network failure at this same
        // stage) and was later re-admitted, `readmitCount > 0` and
        // `candidates.isNotEmpty()` both read true even though the RELEASE
        // resolve this row is sitting on was NEVER actually confirmed —
        // skipping here would permanently strand `fetchedTitle`/`fetchedArtist`
        // null instead of re-resolving. `fetchedTitle` is the field ONLY
        // [PendingEnrichmentDao.recordReleaseMbidAndAdvance] writes (that
        // method's own KDoc — MusicBrainz's own "reliably-available" recording
        // title, [MusicBrainzApiClient]'s own KDoc at its `inc` call site) and
        // is null on every row that has never completed a RELEASE resolve —
        // the sentinel that distinguishes "candidates exist because a resolve
        // genuinely completed" from "candidates exist because a crash left
        // them behind before the resolve committed." This only makes the skip
        // fire LESS eagerly (the safe direction — mirrors the "erring toward a
        // redundant-but-harmless re-resolve over silently
        // trusting stale state" precedent below): the ambiguous/crash-stranded
        // case falls through to a real MusicBrainz re-resolve instead of
        // silently trusting stale candidate rows.
        //
        // A re-admitted row keeps its existing `artLocator`, and art resolution
        // skips rows whose locator is non-null, so a preview the sweep or the OS
        // removed is not fetched again for it.
        if (row.readmitCount > 0) {
            val existingCandidates = candidateDao.findBySongId(row.songId)
            if (existingCandidates.isNotEmpty() && row.fetchedTitle != null) {
                dao.advanceStage(row.songId, EnrichmentStage.ART, now)
                return RowOutcome.ADVANCED
            }
        }

        // Album-cluster dedup — a recording already resolved
        // by an earlier row in this or a prior pass skips the network call
        // entirely. The cached ReleaseResolution also carries the five
        // fetched fields, so a dedup'd sibling reuses them too (class KDoc,
        // EnrichmentFetchCache), and the cached candidate SET is reused too.
        val cached = EnrichmentFetchCache.cachedRelease(recordingMbid)
        if (cached != null) {
            writeCandidateRows(row.songId, cached.candidates, candidateDao)
            dao.recordReleaseMbidAndAdvance(
                row.songId,
                cached.fetchedTitle,
                cached.fetchedArtist,
                EnrichmentStage.ART,
                now,
                // The dedup'd sibling
                // reuses the cached recording's genre/ISRC/composer, same
                // album-cluster payoff as the other fetched fields.
                cached.fetchedGenre,
                cached.fetchedIsrc,
                cached.fetchedComposer,
                // Same dedup payoff for the three
                // recording-grain credit fields.
                cached.fetchedProducer,
                cached.fetchedMixer,
                cached.fetchedEngineer,
            )
            return RowOutcome.ADVANCED
        }

        return try {
            when (val result = client.lookupRecording(recordingMbid)) {
                is MusicBrainzRecordingResult.Resolved -> {
                    EnrichmentRetryAfterHints.clear(row.songId)
                    EnrichmentFetchCache.putRelease(
                        recordingMbid,
                        EnrichmentFetchCache.ReleaseResolution(
                            releaseMbid = result.releaseMbid,
                            fetchedTitle = result.fetchedTitle,
                            fetchedArtist = result.fetchedArtist,
                            fetchedAlbum = result.fetchedAlbum,
                            fetchedAlbumArtist = result.fetchedAlbumArtist,
                            fetchedYear = result.fetchedYear,
                            // Wires the cache's own candidate set live
                            // (EnrichmentFetchCache.ReleaseResolution.candidates' own KDoc).
                            candidates = result.releaseCandidates,
                            // Carried into
                            // the cache so a dedup'd sibling reuses them.
                            fetchedGenre = result.fetchedGenre,
                            fetchedIsrc = result.fetchedIsrc,
                            fetchedComposer = result.fetchedComposer,
                            // Same "carry into the
                            // cache for dedup'd siblings" treatment for the
                            // three recording-grain credit fields.
                            fetchedProducer = result.fetchedProducer,
                            fetchedMixer = result.fetchedMixer,
                            fetchedEngineer = result.fetchedEngineer,
                        ),
                    )
                    writeCandidateRows(row.songId, result.releaseCandidates, candidateDao)
                    dao.recordReleaseMbidAndAdvance(
                        row.songId,
                        result.fetchedTitle,
                        result.fetchedArtist,
                        EnrichmentStage.ART,
                        now,
                        result.fetchedGenre,
                        result.fetchedIsrc,
                        result.fetchedComposer,
                        result.fetchedProducer,
                        result.fetchedMixer,
                        result.fetchedEngineer,
                    )
                    RowOutcome.ADVANCED
                }
                is MusicBrainzRecordingResult.Error -> {
                    // RELEASE-stage
                    // sibling of the MBID stage's own permanent-direct-
                    // terminal routing. [MusicBrainzRecordingResult.Error]
                    // is NOT dual-origin (unlike AcoustID's own [Error] —
                    // this class's own `code` is either a raw HTTP status,
                    // via [classifyHttpFailure], or the sentinel `-1` for an
                    // unparseable body, which never collides with 400/404),
                    // so checking `result.code` directly here is safe. A
                    // structurally-malformed request (400 — defensive; this
                    // client's own `inc` never sends a token that provokes
                    // one today) or a recording MBID MusicBrainz genuinely
                    // has no record of (404 — a stale/pruned AcoustID result)
                    // are deterministic; every other code (5xx, `-1`) is
                    // transient, the ordinary backoff path.
                    EnrichmentRetryAfterHints.clear(row.songId)
                    when (result.code) {
                        400 -> {
                            dao.recordTerminalFailureAndAdvance(
                                songId = row.songId,
                                attemptAtMs = now,
                                failureReason = FAILURE_REASON_MUSICBRAINZ_MALFORMED_REQUEST,
                                newStage = EnrichmentStage.FAILED,
                                updatedAtMs = now,
                            )
                            RowOutcome.TERMINAL
                        }
                        404 -> {
                            dao.recordTerminalFailureAndAdvance(
                                songId = row.songId,
                                attemptAtMs = now,
                                failureReason = FAILURE_REASON_MUSICBRAINZ_NOT_FOUND,
                                newStage = EnrichmentStage.FAILED,
                                updatedAtMs = now,
                            )
                            RowOutcome.TERMINAL
                        }
                        else -> {
                            // Unclassified/5xx code is host distress
                            // — widen MUSICBRAINZ's steady-state pacing.
                            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.MUSICBRAINZ)
                            dao.recordAttemptFailure(row.songId, now, "musicbrainz_http_${result.code}")
                            RowOutcome.BACKOFF_WAITING
                        }
                    }
                }
                is MusicBrainzRecordingResult.FeatureFatal -> {
                    // NO recordAttemptFailure, NO stage change; run()'s
                    // own FEATURE_FATAL handling logs + abandons the pass.
                    RowOutcome.FEATURE_FATAL
                }
                is MusicBrainzRecordingResult.RateLimited -> {
                    if (result.retryAfterMs != null) {
                        EnrichmentRetryAfterHints.record(row.songId, result.retryAfterMs)
                    }
                    // HOST-level suspend.
                    EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.MUSICBRAINZ, result.retryAfterMs)
                    dao.recordAttemptFailure(row.songId, now, "musicbrainz_rate_limited")
                    RowOutcome.BACKOFF_WAITING
                }
            }
        } catch (e: java.io.IOException) {
            EnrichmentRetryAfterHints.clear(row.songId)
            // IOException is host/transport distress — widen.
            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.MUSICBRAINZ)
            dao.recordAttemptFailure(row.songId, now, "musicbrainz_io_exception:${e.javaClass.simpleName}")
            RowOutcome.BACKOFF_WAITING
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // Defense-in-depth: a malformed upstream id or other
            // non-IO client fault must not escape run() uncaught -- that bypasses
            // attemptCount. Record + back off.
            EnrichmentRetryAfterHints.clear(row.songId)
            // Unclassified RuntimeException — widen, same defense-
            // in-depth posture as the IOException leg above.
            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.MUSICBRAINZ)
            dao.recordAttemptFailure(row.songId, now, "musicbrainz_runtime_exception:${e.javaClass.simpleName}")
            RowOutcome.BACKOFF_WAITING
        }
    }

    /**
     * Map [candidates] (already in MusicBrainz rank order — [ReleaseCandidate.rank]'s
     * own KDoc) into [EnrichmentCandidateEntity] rows and write them in ONE
     * [EnrichmentCandidateDao.insertAll] call, bounded to the first
     * [MAX_CANDIDATES] — the shared write path for both the cached-sibling
     * and fresh-resolve branches of [processReleaseStage]. A no-op on an
     * empty list (honest "no release resolved" absence, that method's own
     * KDoc) — [EnrichmentCandidateDao.insertAll] is never called with an
     * empty list here, mirroring every other DAO call site's "don't issue a
     * statement with nothing to do" posture in this file.
     *
     * **Clears stale higher-rank rows before
     * writing, atomically.** A re-resolve of the same recording can
     * legitimately return FEWER releases than a prior write did (an edition
     * delisted upstream, or simply MusicBrainz answering differently across
     * two lookups) — [EnrichmentCandidateDao.insertAll]'s `REPLACE` conflict
     * strategy only OVERWRITES the `(songId, rank)` rows it actually
     * rewrites; any higher-rank row from a wider prior write would otherwise
     * survive as an orphan pointing at a release no longer in this pass's
     * candidate set. [EnrichmentCandidateDao.replaceAllForSong] runs the
     * clear-then-insert as ONE Room `@Transaction`
     * (that method's own KDoc) — cross-statement-atomic: a crash mid-write
     * rolls back to the PRE-write candidate set, never a torn zero-row
     * state, and a concurrent sibling pass for the same [songId] can never
     * observe a transiently-empty candidate set between the clear and the
     * insert. Idempotent-on-resume exactly like every other write in this
     * class (this method's own KDoc, [EnrichmentCandidateEntity]'s own class
     * KDoc): the next RELEASE-stage pass re-resolves the SAME recording
     * (`lookupRecording` is idempotent) and rewrites the SAME rows from
     * scratch, never a partial or duplicated set.
     */
    private suspend fun writeCandidateRows(
        songId: Long,
        candidates: List<ReleaseCandidate>,
        candidateDao: EnrichmentCandidateDao,
    ) {
        if (candidates.isEmpty()) return
        candidateDao.replaceAllForSong(
            songId,
            candidates.take(MAX_CANDIDATES).map { candidate ->
                EnrichmentCandidateEntity(
                    songId = songId,
                    releaseMbid = candidate.releaseMbid,
                    fetchedAlbum = candidate.fetchedAlbum,
                    fetchedAlbumArtist = candidate.fetchedAlbumArtist,
                    fetchedYear = candidate.fetchedYear,
                    releaseGroupMbid = candidate.releaseGroupMbid,
                    rank = candidate.rank,
                    // The six release-grain
                    // fields, carried straight from the network model onto
                    // the Room entity (both classes' own KDocs).
                    fetchedDiscNumber = candidate.fetchedDiscNumber,
                    fetchedTrackNumber = candidate.fetchedTrackNumber,
                    fetchedMediaFormat = candidate.fetchedMediaFormat,
                    fetchedBarcode = candidate.fetchedBarcode,
                    fetchedCountry = candidate.fetchedCountry,
                    fetchedReleaseDate = candidate.fetchedReleaseDate,
                )
            },
        )
    }

    /**
     * **Seals art for EVERY candidate row, not
     * just `rank = 0`, with a release→release-group fallback per candidate.**
     * Reads the FULL candidate set
     * via [EnrichmentCandidateDao.findBySongId] (written by
     * [processReleaseStage], bounded to [MAX_CANDIDATES]) and, for EACH row
     * not already sealed, resolves art with [resolveCandidateArt]'s
     * two-leg precedence (this release's own front cover, falling back to
     * its release-group's cover when the release genuinely has none) and
     * writes the outcome onto that SAME row via
     * [EnrichmentCandidateDao.updateArtLocator]. **The review UI does
     * ZERO view-time network egress**: every candidate's [EnrichmentCandidateEntity.artLocator]
     * this stage writes is either an [EnrichmentArtCache]-sealed LOCAL
     * path or a null, never a bare remote URL. The file behind a local path
     * lasts only while an unreviewed candidate row points to it
     * ([EnrichmentArtCache.sweep]) and the OS may purge the cache sooner; a
     * missing file is a cache miss, never a displayed or reused path.
     *
     * **Continues through EVERY candidate even when an
     * earlier-ranked one hits a transient — never aborts the loop.**
     * Returning [RowOutcome.BACKOFF_WAITING] immediately on the
     * FIRST candidate that hit [CandidateArtOutcome.Transient] would leave every
     * LATER-ranked candidate that pass permanently unattempted. Because all N
     * candidates share ONE row-level attempt budget, a single
     * persistently-transient candidate (e.g. a release-specific CAA
     * bot-wall/503 that never clears) would starve every candidate ranked after it
     * forever even though
     * later-ranked candidates were readily sealable. So every candidate not
     * already sealed ([EnrichmentCandidateEntity.artLocator] `!= null`) is
     * attempted THIS pass, regardless of whether an earlier candidate hit a
     * transient. Once the full set has been walked:
     *
     * - if ANY candidate hit a [CandidateArtOutcome.Transient] outcome this
     *   pass, [PendingEnrichmentDao.recordAttemptFailure] is called EXACTLY
     *   ONCE for the whole row (row-level attempt accounting stays
     *   one-attempt-per-pass — it is
     *   never incremented once per transient candidate) and this stage
     *   returns [RowOutcome.BACKOFF_WAITING] WITHOUT advancing — the row
     *   retries and picks up the straggler(s) next pass, while every
     *   sealable candidate is ALREADY sealed (idempotent: the `artLocator !=
     *   null` skip below means a re-entry never re-fetches what is already
     *   sealed);
     * - else (every candidate reached a terminal outcome — a sealed path, or
     *   an honest null after both legs are exhausted, with NO transient
     *   anywhere in the set) this stage advances
     *   [PendingEnrichmentEntity.stage] to [EnrichmentStage.DONE] via
     *   [PendingEnrichmentDao.advanceStage] (no artLocator column on
     *   that table).
     *
     * A song with ZERO candidate rows at the ART stage (an honest RELEASE-
     * stage "no release resolved" absence, [processReleaseStage]'s own KDoc)
     * advances straight to DONE — nothing to seal.
     *
     * **Row is atomic-to-completion by design — worst-case per-row cost is bounded, not unbounded.**
     * This method walks the row's ENTIRE candidate set (up to [MAX_CANDIDATES]
     * = 6) in one call, each candidate potentially issuing up to TWO CAA legs
     * (release, then release-group fallback) via [resolveCandidateArt]. At
     * [EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE]'s serialized ~1
     * req/s pacing, the worst case is 6 candidates × 2 legs × ~1000ms ≈ 12s of
     * serialized CAA time for ONE row before [run]'s own per-row budget/
     * governor recheck runs again — comfortably bounded well under the ~8-
     * minute pass budget ([EnrichmentPassTiming.BATCH_WALL_CLOCK_BUDGET_MS]),
     * but worth naming explicitly: [run]'s wall-clock time-box and governor
     * Halt only gate the START of the NEXT row, never mid-row, so this ~12s
     * is real (if rare — most rows skip already-sealed candidates or hit the
     * cache) latency a single row can hold the pass for.
     */
    private suspend fun processArtStage(
        row: PendingEnrichmentEntity,
        now: Long,
        dao: PendingEnrichmentDao,
        candidateDao: EnrichmentCandidateDao,
        client: CoverArtArchiveClient,
        artCache: EnrichmentArtCache,
    ): RowOutcome {
        val candidates = candidateDao.findBySongId(row.songId)
        if (candidates.isEmpty()) {
            // No release resolved (an honest RELEASE-stage absence, not a
            // failure) — DONE with no art, never retried. Nothing to write
            // on the (nonexistent) candidate rows.
            dao.advanceStage(row.songId, EnrichmentStage.DONE, now)
            return RowOutcome.ADVANCED
        }

        // Continue-through-transients (this method's own KDoc)
        // — the LAST transient's own reason string is kept only as a
        // diagnostic (free-text, "no UI/logic branches on its content" per
        // this file's FAILURE_REASON_* block below); the row-level attempt
        // is recorded ONCE after the whole set has been walked, not per
        // transient candidate.
        var transientReason: String? = null
        var transientRetryAfterMs: Long? = null
        // Tracked INDEPENDENTLY of
        // transientReason. The walk breaking on CandidateArtOutcome.HostSuspended
        // must ALWAYS route this row to BACKOFF_WAITING, never fall through
        // to the "every candidate reached a terminal outcome" DONE branch
        // below — regardless of whether transientReason happens to be
        // non-null. Today it always IS (see this flag's own KDoc-equivalent
        // in the post-loop check below), but that is a property of THIS
        // walk's own single-flight shape, not something the post-loop logic
        // should silently depend on.
        var hostSuspended = false
        try {
            for (candidate in candidates) {
                // Idempotent-on-resume skip — a candidate already sealed to a
                // REAL path (either this pass, an earlier candidate before a
                // later one hit a transient, or a prior pass) is never
                // re-fetched. A candidate resolved to an honest null is
                // indistinguishable from "not yet attempted" by this field
                // alone (unlike EnrichmentFetchCache's own tri-state
                // ArtResolution) — it is simply re-checked on retry, which
                // the release/RG-level EnrichmentFetchCache dedup below
                // answers from cache at worst, never a wrong outcome, only a
                // possible redundant lookup.
                if (candidate.artLocator != null) continue
                // Re-check the host suspension BEFORE each
                // candidate's own dispatch, not just once at row entry
                // (processRow's own isSuspended check, above run() — that
                // check only gates the FIRST candidate this row would ever
                // attempt in this pass). A 429/503 recorded by an EARLIER
                // candidate in THIS SAME walk (via resolveCandidateArt's own
                // RateLimited branch below) must stop the walk from
                // advancing to the NEXT candidate — otherwise
                // candidates 1..MAX_CANDIDATES-1 (× 2 legs each) would keep firing
                // at an already-suspended host. `break`, not an immediate
                // return — the shared post-loop handling below still charges
                // exactly ONE row-level attempt and routes to BACKOFF_WAITING
                // ([hostSuspended], set here, is what GUARANTEES that routing
                // — independent of whether an
                // earlier candidate in this walk also left transientReason
                // non-null).
                if (EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE)) {
                    hostSuspended = true
                    break
                }
                when (val outcome = resolveCandidateArt(row.songId, candidate, candidateDao, client, artCache)) {
                    is CandidateArtOutcome.Transient -> {
                        transientReason = outcome.reason
                        // The walk BREAKS
                        // on the first host-suspending outcome (the
                        // loop-level isSuspended check and the
                        // CandidateArtOutcome.HostSuspended branch below both
                        // `break`, not `continue`), so in practice at most one
                        // candidate in a given walk ever contributes a
                        // rate-limited Retry-After here. The `maxOf` is kept
                        // for defense-in-depth against a non-rate-limited
                        // transient landing here too (only a RateLimited
                        // outcome ever carries a non-null retryAfterMs, so
                        // this only ever widens against `0L`) — the cross-candidate
                        // MAX lives one layer down, at
                        // EnrichmentHostRateLimiter.recordSuspension's own
                        // "widens the deadline, never narrows it" merge,
                        // which applies across DIFFERENT rows sharing
                        // the same host.
                        if (outcome.retryAfterMs != null) {
                            transientRetryAfterMs = maxOf(transientRetryAfterMs ?: 0L, outcome.retryAfterMs)
                        }
                    }
                    CandidateArtOutcome.Resolved -> {}
                    is CandidateArtOutcome.FeatureFatal -> {
                        // Mirrors the MBID/RELEASE stages: NO
                        // recordAttemptFailure, NO stage change, abandon the
                        // REST of this row's candidate walk immediately (not
                        // just this candidate) — the whole feature is broken
                        // by config, continuing to the next candidate would
                        // just repeat the same feature-fatal condition.
                        // run()'s own FEATURE_FATAL handling logs + abandons
                        // the pass.
                        return RowOutcome.FEATURE_FATAL
                    }
                    CandidateArtOutcome.HostSuspended -> {
                        // This candidate's OWN leg (release or release-group
                        // fallback) found the host suspended immediately
                        // before dispatch (resolveCandidateArt's own
                        // mid-resolve re-check, closing the window between
                        // the loop-level check above and a two-leg
                        // candidate's SECOND leg — see EnrichmentHostRateLimiter's
                        // own "Accepted TOCTOU" class KDoc for the concurrent-
                        // caller window this guards against). Break, same as
                        // the loop-level check — this candidate contributed no
                        // reason of its own. [hostSuspended] (set here)
                        // is what the post-loop
                        // logic below relies on to route to BACKOFF_WAITING —
                        // NOT a dependency on transientReason already being
                        // non-null from an earlier candidate, which today is
                        // always true (this is the only way the host CAN be
                        // suspended mid-walk, since processRow already
                        // guarantees it was NOT suspended at row entry) but is
                        // a property of this walk's shape, not a safe
                        // assumption for the post-loop code to lean on.
                        hostSuspended = true
                        break
                    }
                }
            }
        } catch (e: java.io.IOException) {
            EnrichmentRetryAfterHints.clear(row.songId)
            // IOException from the art stage is host/transport
            // distress — widen COVER_ART_ARCHIVE's steady-state pacing.
            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE)
            dao.recordAttemptFailure(row.songId, now, "caa_io_exception:${e.javaClass.simpleName}")
            return RowOutcome.BACKOFF_WAITING
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // Defense-in-depth: a malformed upstream id or other
            // non-IO client fault must not escape run() uncaught -- that bypasses
            // attemptCount. Record + back off.
            EnrichmentRetryAfterHints.clear(row.songId)
            // Unclassified RuntimeException — widen, same posture.
            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE)
            dao.recordAttemptFailure(row.songId, now, "caa_runtime_exception:${e.javaClass.simpleName}")
            return RowOutcome.BACKOFF_WAITING
        }

        if (hostSuspended || transientReason != null) {
            // Routes to BACKOFF_WAITING
            // whenever EITHER signal fired, not just transientReason. Closes
            // a latent trap: the walk breaking on
            // CandidateArtOutcome.HostSuspended for the FIRST candidate this
            // pass touches (transientReason still null — today unreachable,
            // since a host can only be suspended mid-walk by an EARLIER
            // candidate's own Transient(RateLimited) in this SAME walk, but
            // that is a property of the current single-flight shape, not a
            // safe assumption to hard-code here) must NEVER fall through to
            // the `else` branch below and be silently marked DONE with
            // candidates unattempted.
            //
            // Thread a rate-limited candidate's own Retry-After
            // (if any) as the row-level hint, same floor-on-next-attempt
            // seam the MBID/RELEASE stages use.
            if (transientRetryAfterMs != null) {
                EnrichmentRetryAfterHints.record(row.songId, transientRetryAfterMs)
            } else {
                // A non-rate-limited transient (a
                // bot-wall Silent, a download failure), or a HostSuspended
                // reading with no Transient of its own, carries no fresh
                // Retry-After; clear any STALE hint left by an earlier
                // rate-limited attempt at this row so it never mis-floors the
                // next attempt.
                EnrichmentRetryAfterHints.clear(row.songId)
            }
            // transientReason is null only when hostSuspended fired without
            // any candidate in this walk ever recording its own Transient —
            // a named, diagnostic-only fallback reason (never branched on by
            // content, per this file's FAILURE_REASON_* block KDoc).
            dao.recordAttemptFailure(row.songId, now, transientReason ?: "caa_host_suspended")
            return RowOutcome.BACKOFF_WAITING
        }
        EnrichmentRetryAfterHints.clear(row.songId)
        dao.advanceStage(row.songId, EnrichmentStage.DONE, now)
        return RowOutcome.ADVANCED
    }

    /** [Resolved] seals (a real path or an honest null); [Transient] carries
     *  the free-text diagnostic reason [processArtStage] rolls up into its
     *  OWN single row-level [PendingEnrichmentDao.recordAttemptFailure] call
     *  — [resolveCandidateArt] itself never calls `recordAttemptFailure`
     *  (that call lives in [processArtStage] so N transient
     *  candidates in one pass increment [PendingEnrichmentEntity.attemptCount]
     *  exactly once, not N times). [Transient.retryAfterMs]
     *  carries a rate-limited leg's own server `Retry-After` hint
     *  (milliseconds), or `null` for every other transient reading (a
     *  bot-wall Silent, a download failure); [processArtStage] rolls this
     *  into [EnrichmentRetryAfterHints] alongside the row-level attempt.
     *  [FeatureFatal] mirrors [AcoustIdLookupResult.FeatureFatal]'s
     *  own posture; [processArtStage] abandons the REST of the candidate
     *  walk immediately on this outcome, never just skipping one candidate.
     *  [HostSuspended] — [resolveCandidateArt] found
     *  [EnrichmentHostRateLimiter.isSuspended] `true` immediately before a
     *  network leg it would otherwise have dispatched (the release leg or
     *  the release-group fallback leg), itself the product of an EARLIER
     *  candidate in this SAME walk recording a suspension via its own
     *  [CandidateArtOutcome.Transient]`("caa_rate_limited", ...)`/
     *  [EnrichmentHostRateLimiter.recordSuspension] call. Distinct from
     *  [Transient]: this candidate attempted NO network call of its own and
     *  carries no reason string — [processArtStage] simply breaks the walk
     *  on this outcome, relying on the triggering candidate's own
     *  already-recorded [Transient] reason for the shared post-loop
     *  `recordAttemptFailure` call. */
    private sealed class CandidateArtOutcome {
        object Resolved : CandidateArtOutcome()
        data class Transient(val reason: String, val retryAfterMs: Long? = null) : CandidateArtOutcome()
        data class FeatureFatal(val reason: String) : CandidateArtOutcome()
        object HostSuspended : CandidateArtOutcome()
    }

    /** A cached art resolution is reusable when it is a durable NoArt (null
     *  locator) or its local file still exists and is non-empty. */
    private fun isReusable(resolution: EnrichmentFetchCache.ArtResolution): Boolean {
        val path = resolution.artLocator ?: return true
        val file = File(path)
        return file.isFile && file.length() > 0L
    }

    /**
     * Resolve + seal art for ONE [candidate] row — the per-candidate
     * two-leg precedence ([processArtStage]'s own KDoc):
     *
     * 1. **Release leg** — [CoverArtArchiveClient.fetchFrontCoverLocator] for
     *    [EnrichmentCandidateEntity.releaseMbid], dedup'd against
     *    [EnrichmentFetchCache.cachedArt] keyed by that same releaseMbid
     *    (class KDoc — one CAA fetch per RELEASE, not per TRACK/candidate;
     *    sibling songs/candidates sharing a release reuse the sealed path).
     * 2. **Release-group fallback leg** — only reached when the release leg
     *    resolved [CoverArtResult.NoArt] (a genuine, durable "this release
     *    has no cover" answer, never a transient) AND
     *    [EnrichmentCandidateEntity.releaseGroupMbid] is non-null.
     *    [CoverArtArchiveClient.fetchReleaseGroupFrontCoverLocator], dedup'd
     *    against the SAME [EnrichmentFetchCache.cachedArt] `artByRelease` map
     *    under a disjoint MusicBrainz-UUID keyspace (release vs release-group
     *    ids never collide) — a release-group's canonical cover commonly
     *    collapses MANY sibling releases (and therefore candidates/songs) to
     *    a single fetch, class KDoc's own "release-group canonical cover
     *    collapses most releases to a single fetch" payoff.
     *
     * On the release leg, the downloaded original bytes are also kept beside the
     * preview ([EnrichmentArtCache.storeOriginal]) when they fit
     * [CoverArtArchiveClient.MAX_EMBEDDED_PICTURES_BYTES]; the release-group leg
     * keeps no original. A cached local path whose file is gone or empty is
     * treated as a cache miss and downloaded again; a cached null (durable
     * NoArt) stays valid.
     *
     * Returns [CandidateArtOutcome.Transient] (download failure or
     * [CoverArtResult.Silent], either leg) without writing `artLocator` AND
     * without itself calling [PendingEnrichmentDao.recordAttemptFailure] —
     * [processArtStage] rolls every transient candidate's reason into ONE
     * row-level attempt-failure call after the full candidate set has been
     * walked (this class's own KDoc). Every other path (a sealed path, or an
     * honest null once both legs are exhausted) writes
     * [EnrichmentCandidateEntity.artLocator] via
     * [EnrichmentCandidateDao.updateArtLocator] and returns
     * [CandidateArtOutcome.Resolved].
     */
    private suspend fun resolveCandidateArt(
        songId: Long,
        candidate: EnrichmentCandidateEntity,
        candidateDao: EnrichmentCandidateDao,
        client: CoverArtArchiveClient,
        artCache: EnrichmentArtCache,
    ): CandidateArtOutcome {
        val releaseMbid = candidate.releaseMbid
        val releaseCached = EnrichmentFetchCache.cachedArt(releaseMbid)?.takeIf { isReusable(it) }
        if (releaseCached != null) {
            if (releaseCached.artLocator != null) {
                candidateDao.updateArtLocator(songId, candidate.rank, releaseCached.artLocator)
                return CandidateArtOutcome.Resolved
            }
            // A cached, durable NoArt at the release leg — proceed to the
            // release-group fallback leg below (the SAME artByRelease map
            // under the release-group's own disjoint MusicBrainz-UUID key; a
            // release genuinely lacking its own cover does not preclude its
            // release-group having one).
        } else {
            // Closes the
            // window between processArtStage's own loop-level check (above
            // the resolveCandidateArt call) and THIS candidate's own release
            // leg: the loop-level check runs once, before this call, but a
            // suspension recorded by a DIFFERENT concurrently-admitted
            // caller (or, defensively, one this same call itself is about to
            // trigger via the RateLimited branch below) between that check
            // and this dispatch would otherwise still fire the request.
            if (EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE)) {
                return CandidateArtOutcome.HostSuspended
            }
            when (val result = client.fetchFrontCoverLocator(releaseMbid)) {
                is CoverArtResult.Found -> {
                    // The locator RESOLVED (art
                    // exists); download the governed bytes (reusing the SAME
                    // allowlist/UA/rate-limit + Content-Type fail-closed
                    // client) and seal them to the local cache, storing the
                    // LOCAL PATH so the review UI displays art with zero
                    // view-time egress.
                    when (val downloadResult = client.downloadArt(result.locator)) {
                        is ArtDownloadResult.Bytes -> {
                            // Bytes in hand. A null from store() here is a genuine
                            // DECODE failure (corrupt/undecodable image) — permanent,
                            // not transient: sealed as an honest null, never retried.
                            val localPath = artCache.store(releaseMbid, downloadResult.bytes)
                            // The exact-pressing original rides beside its preview so the
                            // accept step can read it instead of downloading the cover
                            // again; only one that fits the embedded-picture budget is
                            // kept. A failed original write changes nothing here.
                            if (localPath != null &&
                                downloadResult.bytes.size <= CoverArtArchiveClient.MAX_EMBEDDED_PICTURES_BYTES
                            ) {
                                artCache.storeOriginal(releaseMbid, downloadResult.bytes)
                            }
                            EnrichmentFetchCache.putArt(releaseMbid, EnrichmentFetchCache.ArtResolution(localPath))
                            candidateDao.updateArtLocator(songId, candidate.rank, localPath)
                            return CandidateArtOutcome.Resolved
                        }
                        is ArtDownloadResult.FeatureFatal -> {
                            // A datanode 401/403 is
                            // THIS-CANDIDATE-fatal, NOT pass-fatal (the
                            // download leg's host is an EPHEMERAL
                            // archive.org datanode, unlike the locator leg's
                            // stable coverartarchive.org): seal THIS
                            // candidate's art null and skip it — no
                            // release-group fallback attempt for this
                            // candidate either, and NEVER
                            // CandidateArtOutcome.FeatureFatal (which would
                            // abandon the WHOLE pass on one datanode's
                            // hiccup — a much larger blast radius).
                            candidateDao.updateArtLocator(songId, candidate.rank, null)
                            return CandidateArtOutcome.Resolved
                        }
                        is ArtDownloadResult.RateLimited -> {
                            // The client
                            // already recorded the host suspension
                            // (CoverArtArchiveClient's own
                            // recordSuspensionAndFail); do NOT record again
                            // here. This Transient's own retryAfterMs
                            // is fed to EnrichmentRetryAfterHints.record
                            // automatically by processArtStage's own
                            // cross-candidate aggregation below (mirrors the
                            // locator leg's RateLimited handling exactly,
                            // minus its own recordSuspension
                            // call, which the download leg's client already
                            // made).
                            return CandidateArtOutcome.Transient("caa_art_download_rate_limited", downloadResult.retryAfterMs)
                        }
                        ArtDownloadResult.Failed, ArtDownloadResult.TooLarge -> {
                            // Download leg FAILED after a successful resolve — treat
                            // as TRANSIENT and retry. A bot-wall/503 on the byte-download must
                            // NOT be cached as permanent absence — that would deny
                            // the whole album cluster its art forever on one
                            // hiccup. NOT cached, NOT sealed; retried
                            // indefinitely.
                            //
                            // A download-leg failure is host distress
                            // from the ephemeral archive.org datanode fronting
                            // this download — widen COVER_ART_ARCHIVE the same
                            // way a 429/503 would.
                            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE)
                            return CandidateArtOutcome.Transient("caa_art_download_failed")
                        }
                    }
                }
                is CoverArtResult.NoArt -> {
                    EnrichmentFetchCache.putArt(releaseMbid, EnrichmentFetchCache.ArtResolution(null))
                    // Proceed to the release-group fallback leg below.
                }
                is CoverArtResult.Silent -> {
                    // NOT cached — a bot-wall/redirect-hazard reading is a
                    // per-attempt condition, not a durable fact about the
                    // release (unlike Found/NoArt, which ARE durable CAA
                    // answers). Caching a transient Silent would wrongly deny
                    // every sibling candidate/track the art it might still
                    // resolve on a later, successful attempt.
                    //
                    // A bot-wall/redirect-hazard Silent reading is
                    // judged here as a CAA-fronting host-distress signal
                    // (not purely content-ambiguous) — widen, same as an
                    // explicit RateLimited/Failed leg.
                    EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE)
                    return CandidateArtOutcome.Transient("caa_silent:${result.reason}")
                }
                is CoverArtResult.FeatureFatal -> {
                    return CandidateArtOutcome.FeatureFatal(result.reason)
                }
                is CoverArtResult.RateLimited -> {
                    // HOST-level suspend.
                    EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE, result.retryAfterMs)
                    return CandidateArtOutcome.Transient("caa_rate_limited", result.retryAfterMs)
                }
            }
        }

        // Release-group fallback leg — only reached when the release genuinely
        // carries no cover of its own (durable NoArt, cached or fresh).
        val releaseGroupMbid = candidate.releaseGroupMbid
        if (releaseGroupMbid == null) {
            // No release-group id to fall back to (an honest absence,
            // ReleaseCandidate.releaseGroupMbid's own KDoc) — sealed as an
            // honest null, never retried.
            candidateDao.updateArtLocator(songId, candidate.rank, null)
            return CandidateArtOutcome.Resolved
        }
        val rgCached = EnrichmentFetchCache.cachedArt(releaseGroupMbid)?.takeIf { isReusable(it) }
        if (rgCached != null) {
            candidateDao.updateArtLocator(songId, candidate.rank, rgCached.artLocator)
            return CandidateArtOutcome.Resolved
        }
        // The SECOND leg
        // of this SAME candidate's resolve, re-checked independently of the
        // release leg's own check above: the release leg itself may have
        // just recorded a suspension (its RateLimited branch already
        // short-circuits to Transient before reaching here, so this guards
        // the case where a DIFFERENT candidate's leg suspended the host in
        // the window between the loop-level check and this fallback leg).
        if (EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE)) {
            return CandidateArtOutcome.HostSuspended
        }
        return when (val rgResult = client.fetchReleaseGroupFrontCoverLocator(releaseGroupMbid)) {
            is CoverArtResult.Found -> {
                when (val downloadResult = client.downloadArt(rgResult.locator)) {
                    is ArtDownloadResult.Bytes -> {
                        val localPath = artCache.store(releaseGroupMbid, downloadResult.bytes)
                        EnrichmentFetchCache.putArt(releaseGroupMbid, EnrichmentFetchCache.ArtResolution(localPath))
                        candidateDao.updateArtLocator(songId, candidate.rank, localPath)
                        CandidateArtOutcome.Resolved
                    }
                    is ArtDownloadResult.FeatureFatal -> {
                        // Same THIS-CANDIDATE-fatal
                        // seal as the release leg's own handling above; this
                        // is already the terminal (release-group) leg, so
                        // there is no further fallback to skip past.
                        candidateDao.updateArtLocator(songId, candidate.rank, null)
                        CandidateArtOutcome.Resolved
                    }
                    is ArtDownloadResult.RateLimited -> {
                        // Same posture as the release leg's own
                        // RateLimited handling above: client already
                        // recorded the host suspension; the row hint is fed
                        // via this Transient's own retryAfterMs.
                        CandidateArtOutcome.Transient("caa_art_download_rate_limited", downloadResult.retryAfterMs)
                    }
                    ArtDownloadResult.Failed, ArtDownloadResult.TooLarge -> {
                        // Same download-leg host-distress widen as
                        // the release leg's own Failed handling above.
                        EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE)
                        CandidateArtOutcome.Transient("caa_art_download_failed")
                    }
                }
            }
            is CoverArtResult.NoArt -> {
                EnrichmentFetchCache.putArt(releaseGroupMbid, EnrichmentFetchCache.ArtResolution(null))
                candidateDao.updateArtLocator(songId, candidate.rank, null)
                CandidateArtOutcome.Resolved
            }
            is CoverArtResult.Silent -> {
                // Same CAA-fronting host-distress judgment as the
                // release leg's own Silent handling above — widen.
                EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE)
                CandidateArtOutcome.Transient("caa_silent:${rgResult.reason}")
            }
            is CoverArtResult.FeatureFatal -> {
                CandidateArtOutcome.FeatureFatal(rgResult.reason)
            }
            is CoverArtResult.RateLimited -> {
                // HOST-level suspend.
                EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE, rgResult.retryAfterMs)
                CandidateArtOutcome.Transient("caa_rate_limited", rgResult.retryAfterMs)
            }
        }
    }

    // Free-text failure reasons — diagnostic only for UI purposes, mirroring
    // PendingEnrichmentEntity.failureReason's own class KDoc.
    //
    // ONE live content-branch exists, in THIS package:
    // PendingEnrichmentDao.submittableFingerprintCandidates/recordAttested's
    // own SQL literal-splices FAILURE_REASON_ACOUSTID_NO_MATCH (the
    // submission pool's own eligibility predicate). Every OTHER reader of
    // this field (review UI diagnostics, logs) treats it as opaque free
    // text.
    internal const val FAILURE_REASON_MISSING_FINGERPRINT = "mbid_stage_missing_fingerprint"
    internal const val FAILURE_REASON_ORPHANED_SONG = "mbid_stage_orphaned_song"
    internal const val FAILURE_REASON_ACOUSTID_NO_MATCH = "acoustid_no_match"
    internal const val FAILURE_REASON_MISSING_RECORDING_MBID = "release_stage_missing_recording_mbid"

    /**
     * **Permanent-direct-terminal
     * reasons.** A structurally-malformed request (HTTP 400) or a genuinely
     * not-found lookup (HTTP 404) at the MBID (AcoustID) or RELEASE
     * (MusicBrainz) stage — deterministic, never retry-worthy, routed
     * directly to terminal at their own classification call site rather than
     * ever being treated as an operational (retry-forever) failure.
     */
    internal const val FAILURE_REASON_ACOUSTID_MALFORMED_REQUEST = "acoustid_malformed_request"
    internal const val FAILURE_REASON_ACOUSTID_NOT_FOUND = "acoustid_not_found"
    internal const val FAILURE_REASON_MUSICBRAINZ_MALFORMED_REQUEST = "musicbrainz_malformed_request"
    internal const val FAILURE_REASON_MUSICBRAINZ_NOT_FOUND = "musicbrainz_release_lookup_not_found"

    /**
     * **The body-origin counterpart to [FAILURE_REASON_ACOUSTID_MALFORMED_REQUEST].**
     * Distinct string (never reused across the [AcoustIdLookupResult.Error.Http]/
     * [AcoustIdLookupResult.Error.Body] origin split — same discrimination
     * discipline [AcoustIdLookupResult.Error]'s own class KDoc requires for
     * the codes themselves) so a diagnostics reader can tell "AcoustID
     * rejected the raw HTTP request" (`_REQUEST`) apart from "AcoustID's own
     * 2xx body reported a deterministic error.code" (`_BODY`) at a glance.
     */
    internal const val FAILURE_REASON_ACOUSTID_MALFORMED_BODY = "acoustid_malformed_body"

    /**
     * **The deterministic-client-malformed AcoustID body `error.code`
     * allow-list.** `3` = `ERROR_INVALID_FINGERPRINT`, `8` =
     * `ERROR_INVALID_DURATION`. Code `6` is
     * `ERROR_INVALID_USER_APIKEY`, a key/auth condition of the SAME species
     * as code `4` (already routed to [AcoustIdLookupResult.FeatureFatal] by
     * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient]),
     * and MUST NOT appear in this per-row-terminal set — a per-row terminal
     * write for a systemic key problem would strand one row while every
     * sibling keeps burning its budget against the same cause. Deliberately
     * a `Set`, not a `when`-branch enumeration — every code NOT in this set
     * stays transient (the safe default, preserving the dual-origin split's
     * anti-misroute guarantee).
     *
     * **Reachability provenance, per-code — the two members of this set are NOT equally verified.**
     * Code `3` is CONFIRMED reachable from `/v2/lookup`: raised by
     * `LookupHandlerParams._parse_query` in the canonical `acoustid-server`
     * source (`acoustid/api/v2/__init__.py`). Code `8` is a deterministic
     * client-malformed error BY KIND (an invalid duration is a fixed
     * property of the request; retry never helps), so terminal
     * classification is CORRECT if the server ever emits it — but its
     * reachability from `/v2/lookup` specifically is UNVERIFIED.
     * A route-trace of
     * `acoustid-server` finds `InvalidDurationError` (code 8) raised only
     * from the `/v2/submit` path (`SubmitHandlerParams
     * ._parse_duration_and_format`), with no matching range-check in
     * `LookupHandlerParams._parse_query`. Code `8` remains in this set
     * DEFENSIVELY: terminal-if-emitted (correct, deterministic) and
     * inert-if-not (the allow-list membership simply never fires) — safe
     * under either reading. Do NOT read this KDoc as asserting code `8` is
     * confirmed reachable, nor as asserting it is confirmed unreachable; a
     * live `/v2/lookup` repro against a malformed-duration request is the
     * only definitive settle.
     *
     * **Code `6`'s DISPOSITIVE
     * reason.** Beyond the "don't strand siblings" leniency argument above,
     * code `6` is actually unreachable-by-construction from this call path:
     * AcoustID's published `/v2/lookup` contract accepts only `client`,
     * `fingerprint`, and `duration` — it never carries a user-key parameter
     * — so `ERROR_INVALID_USER_APIKEY` can never legitimately arrive here.
     * Its transient classification is therefore inert, not a leniency
     * choice.
     */
    internal val ACOUSTID_DETERMINISTIC_BODY_ERROR_CODES: Set<Int> = setOf(3, 8)

    /**
     * **Bound on the per-song candidate write** ("bounded N=6 editions").
     * [processReleaseStage] writes at
     * most this many [EnrichmentCandidateEntity] rows per song, taken in
     * MusicBrainz's own `releases[]` response order
     * ([ReleaseCandidate.rank]'s own KDoc) — a recording with more editions
     * than this is truncated, never expanded; the point (surface
     * candidates, assert nothing) does not require surfacing an unbounded
     * set, and an unbounded write would be an unbounded per-song row count
     * against `enrichment_candidate`.
     */
    internal const val MAX_CANDIDATES = 6
}
