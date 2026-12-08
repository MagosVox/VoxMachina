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

package com.voxmachinaaudio.player.data.enrichment.discogs

import com.voxmachinaaudio.player.common.normalizeTagText
import com.voxmachinaaudio.player.data.PlaceholderSentinels
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff
import com.voxmachinaaudio.player.data.enrichment.EnrichmentPassTiming
import com.voxmachinaaudio.player.data.enrichment.network.DiscogsApiClient
import com.voxmachinaaudio.player.data.enrichment.network.DiscogsResourceResult
import com.voxmachinaaudio.player.data.enrichment.network.DiscogsSearchCandidate
import com.voxmachinaaudio.player.data.enrichment.network.DiscogsSearchResult
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentFetchCache
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import com.voxmachinaaudio.player.data.loudness.scan.ScanWorkClass
import kotlin.random.Random

/**
 * Producer core for the Discogs read pipeline.
 *
 * **Mirrors [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]'s
 * own "thin Android shell, fat testable core" split** —
 * [DiscogsFetchWorker] is the one-line WorkManager delegator; every
 * real decision (consent gate, self-widening backoff, per-stage
 * network calls, staleness re-admission) lives here, a plain `object`
 * with an injectable `clock`/`governorInputs`, testable without Android.
 *
 * **Operational failures never terminate.** An operational failure
 * (429/5xx/timeout/IO/RuntimeException)
 * NEVER produces a terminal row here — no attempt-count or age ceiling
 * exists. It records one attempt + self-widening backoff
 * ([EnrichmentBackoff.nextBackoffMs]) and the row stays eligible for retry
 * for as long as [discogsEgressConsentEnabled] stays true. Only a genuine
 * content-negative ([DiscogsSearchResult.NoMatch]) or a deterministic-
 * permanent outcome (malformed request, not-found, song-missing) terminates
 * — at its own classification site.
 *
 * **Consent default-DENY — the FIRST check in [run].** No `/database/
 * search` or resource request is admitted while [discogsEgressConsentEnabled]
 * is false, mirroring
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass.run]'s
 * own consent gate.
 *
 * **No audio, no fingerprint, ever.** Every call this pass makes
 * derives from [com.voxmachinaaudio.player.data.db.SongEntity] TEXT tags
 * (artist/album/title) — never a decode, never a Chromaprint fingerprint.
 *
 * **Admission — the FIRST producer of a [PendingDiscogsEnrichmentEntity]
 * row.** Runs immediately after the consent gate, before the staleness sweep:
 * [DiscogsAdmissionCandidateDao.discogsAdmissionCandidates] surfaces every
 * song with usable keying tags (artist AND title both present; album is
 * never required — it is usually what Discogs FILLS) and no
 * existing queue row of any kind, and this pass upserts a fresh
 * [DiscogsFetchStage.SEARCH] row for each — without this, `pending_discogs_enrichment`
 * would stay permanently empty and unreachable, even with consent lifted.
 *
 * **Driven in production by the live
 * [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsScanner]
 * poll loop, with [DiscogsFetchWorker] as the
 * dead-process periodic backstop** — both invoke [run] through the same
 * single-flight slot ([DiscogsFetchWorker]'s own class KDoc).
 *
 * **Staleness re-admission runs AFTER admission, BEFORE either stage
 * sweep**, so a row an enrichment-apply write just staled is re-queued to
 * [DiscogsFetchStage.SEARCH] in the SAME pass that then walks the SEARCH
 * work-list — no extra tick needed for a freshly-staled row to be picked
 * back up.
 *
 * **Snapshot-then-walk, same shape as [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]** —
 * each stage's work-list is read once via `findByStage`, then walked in
 * order; a row admitted mid-pass by a concurrent write is picked up on the
 * NEXT pass, never this one (no live-Flow re-snapshot mid-walk).
 */
object DiscogsFetchPass {

    /** Bounded ceiling on candidates persisted per song — mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass.MAX_CANDIDATES]'s
     *  own bound (kept local rather than importing that constant — this
     *  pass's own independent tuning knob, not coupled to AcoustID's). */
    const val MAX_CANDIDATES = 5

    /** Bounded ceiling on how many songs ONE pass admits via
     *  [DiscogsAdmissionCandidateDao.discogsAdmissionCandidates] — mirrors
     *  that DAO's own class KDoc ("bounds one admission sweep's write
     *  cost... not a correctness concern, the next pass picks up the rest"). */
    const val ADMISSION_BATCH_LIMIT = 200

    /** [PendingDiscogsEnrichmentEntity.failureReason] for a deterministic,
     *  genuine "Discogs answered successfully with zero results" outcome —
     *  never retried (mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH]'s
     *  own "genuine no-match, not transient" posture). */
    const val FAILURE_REASON_NO_MATCH = "discogs_no_match"

    /**
     * [PendingDiscogsEnrichmentEntity.failureReason] for a deterministic,
     * permanent HTTP 400 (structurally-malformed request).
     * Retrying cannot self-heal a malformed request, so this
     * routes directly to terminal rather than ever being treated as an
     * operational (retry-forever) failure.
     */
    const val FAILURE_REASON_MALFORMED_REQUEST = "discogs_malformed_request"

    /**
     * [PendingDiscogsEnrichmentEntity.failureReason] for a deterministic,
     * permanent HTTP 404 reached via [DiscogsSearchResult.Error] (the
     * `/database/search` leg — a theoretical/defensive bucket; Discogs'
     * search endpoint does not itself 404 in practice, but the routing is
     * kept symmetric with the malformed-request bucket for the SAME reason
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]'s
     * own MBID-stage 404 routing is kept defensive). **Not used on the
     * RESOLVE leg** — [DiscogsResourceResult.NotFound] already carries a
     * dedicated, non-`Error` outcome for that 404 (an honest absence,
     * advances to DONE, never touches this reason at all).
     */
    const val FAILURE_REASON_NOT_FOUND = "discogs_not_found"

    /** [PendingDiscogsEnrichmentEntity.failureReason] for a song whose
     *  `songs` row no longer exists by the time this pass reached it (a
     *  re-key or removal race) — an honest terminal outcome, never retried
     *  (there is nothing left to search for). */
    const val FAILURE_REASON_SONG_MISSING = "discogs_song_missing"

    /**
     * [workRemaining] — an eligibility-
     * filtered coarse heuristic, NOT a DB-row-existence signal — see
     * [anyStageRowsObserved]'s own KDoc for why this distinction matters.
     *
     * **The two fields below feed
     * [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsScanner]'s
     * own admission-fast-path watermark.**
     *
     * [admittedThisPass] — the raw count [admitEligibleSongs] returned this
     * call (defaults to `0`, source- and
     * behavior-compatible for call sites that do not name it). `0` means either genuinely zero eligible songs
     * existed, OR the caller ran this pass with [run]'s own
     * [admissionScanEnabled] `false` (the admission query was skipped
     * entirely this tick) — [DiscogsScanner] distinguishes the two by
     * tracking, at ITS OWN call site, whether it asked for the scan to run.
     *
     * **[anyStageRowsObserved] — "every stage
     * work-list is empty" MUST mean DB-row-existence (`findByStage` returns
     * zero rows), NEVER an eligibility-filtered count.** `true` when either
     * [pendingDiscogsEnrichmentDao]'s own `findByStage(SEARCH)` or
     * `findByStage(RESOLVE)` snapshot (below) returned at least one row THIS
     * pass — the raw pre-filter row count, taken BEFORE
     * [isEligibleForAttempt]/host-suspension/budget filtering ever runs, so a
     * backoff-parked row (present in the DB, merely not eligible RIGHT NOW)
     * still counts. [workRemaining] cannot serve this role: it is set `true`
     * only on specific pre-processing branches (budget exceeded, governor
     * Halt, host-suspended, `!isEligibleForAttempt`) — a row that WAS
     * eligible, got dispatched, and hit a genuine operational failure
     * ([recordOperationalFailure], reached via [processSearchStage]/
     * [processResolveStage]'s own `IOException`/`RuntimeException`/
     * `RateLimited`/transient-`Error` branches, every one of which returns
     * [StepOutcome.CONTINUE]) leaves [workRemaining] unset for that row even
     * though it is now sitting in the DB with a fresh backoff clock ticking.
     * Defaults to `true` (the SAFE reading — "assume rows exist" — for test
     * call sites that construct [PassResult]
     * directly without naming this field; never a disarm-by-accident).
     */
    data class PassResult(
        val workRemaining: Boolean,
        val admittedThisPass: Int = 0,
        val anyStageRowsObserved: Boolean = true,
    )

    /** Never-halts default — mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]'s
     *  own `permissiveGovernorInputs()` private default verbatim,
     *  so a test exercising this pass's own admission/
     *  network/staleness logic does not need to construct a full
     *  [ScanGovernor.ScanGovernorInputs] snapshot just to get past the
     *  governor gate; production ([DiscogsFetchWorker.doWork]) always
     *  supplies its own real device-state snapshot explicitly. */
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

    suspend fun run(
        pendingDiscogsEnrichmentDao: PendingDiscogsEnrichmentDao,
        candidateDao: DiscogsCandidateDao,
        songDao: SongDao,
        admissionCandidateDao: DiscogsAdmissionCandidateDao,
        discogsClient: DiscogsApiClient,
        discogsEgressConsentEnabled: Boolean,
        governorInputs: () -> ScanGovernor.ScanGovernorInputs = ::permissiveGovernorInputs,
        clock: () -> Long = System::currentTimeMillis,
        /**
         * Threaded (not resolved from a
         * captured `AppDatabase`) because this pass is a plain `object`
         * taking its DAOs as parameters — mirrors that SAME DI shape rather
         * than reaching for a heavier "inject an `AppDatabase`" idiom this
         * file has never used. [DiscogsFetchWorker.doWork] (the one caller
         * that HAS the `AppDatabase` instance) supplies `db::withTransaction`;
         * defaults to a plain pass-through here so every existing test
         * call site is unaffected (`{ block -> block() }` — no transactional
         * semantics, matching this pass's OWN test-default posture for
         * [governorInputs]/[clock]). See [reAdmitStaleTerminalRows]'s own
         * KDoc for what this closes.
         */
        transactionRunner: suspend (suspend () -> Unit) -> Unit = { block -> block() },
        /**
         * **Admission fast-path.**
         * Defaults to `true`.
         * `false` skips ONLY the admission step: the write-fence withdrawal
         * ([PendingDiscogsEnrichmentDao.deleteWriteFenced]) and [admitEligibleSongs] —
         * the latter being the non-sargable
         * `TRIM(artist)`/`TRIM(title)` full-`songs`-table scan
         * ([DiscogsAdmissionCandidateDao]'s own class KDoc, `:107-119`) that this
         * flag exists to stop re-running every tick once
         * [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsScanner]'s
         * own watermark has gone empty. [reAdmitStaleTerminalRows] and BOTH
         * stage walks below are UNCONDITIONALLY unaffected by this flag —
         * they always run. This is deliberate, not an oversight: unlike
         * [admitEligibleSongs] (whose sole job is discovering BRAND NEW
         * candidates — a "did the library grow" question the caller's own
         * [DiscogsAcquisitionController]-driven `nudge()` re-arm answers),
         * the stage walks carry the class KDoc's never-terminal guarantee
         * — an operationally-failed row must keep retrying for as long as
         * consent stays on, with NO caller-side gate. Skipping them here
         * whenever the watermark happened to read disarmed would silently
         * reopen the "identifying gets stuck" defect that guarantee prevents.
         */
        admissionScanEnabled: Boolean = true,
        // Fleet-desync jitter on the
        // identification-leg retry gate (this file's own private
        // isEligibleForAttempt, mirroring EnrichmentFetchPass's identical
        // rng threading). Production accepts the default [Random.Default];
        // tests inject a deterministic double to keep asserting exact
        // backoff-boundary deadlines.
        rng: Random = Random.Default,
    ): PassResult {
        // Default-DENY, first check, no work admitted while off.
        if (!discogsEgressConsentEnabled) return PassResult(workRemaining = false)

        val admittedThisPass = if (admissionScanEnabled) {
            // Withdraw queued rows the write fence refuses before admitting more.
            pendingDiscogsEnrichmentDao.deleteWriteFenced()
            admitEligibleSongs(pendingDiscogsEnrichmentDao, admissionCandidateDao, clock)
        } else {
            0
        }

        reAdmitStaleTerminalRows(pendingDiscogsEnrichmentDao, candidateDao, songDao, clock, transactionRunner)

        // A full page (== ADMISSION_BATCH_LIMIT) means genuinely MORE
        // eligible songs likely remain past this pass's own LIMIT — signal
        // work-remaining so a caller's own re-tick cadence does not treat
        // this pass as "fully drained" prematurely. Fewer than a full page
        // means every currently-eligible song was admitted THIS pass.
        var workRemaining = admittedThisPass >= ADMISSION_BATCH_LIMIT

        // Inter-stage-safe time-box. batchStartMs is read ONCE, here,
        // AFTER admission/staleness re-admission (their own cost is real wall-clock the pass
        // already spent, and correctly eats into the budget both stages
        // below share). Per-stage reserved fraction: each
        // stage's own sub-budget is `remaining wall-clock ÷ remaining stage
        // count`, recomputed from the ACTUAL elapsed clock at that stage's
        // REAL segment start (EnrichmentPassTiming.stageSubBudgetMs's own
        // KDoc — never a static up-front pre-allocation), so a SEARCH loop
        // that finishes under its own share hands the slack forward to
        // RESOLVE, and a SEARCH loop saturated for its own full share still
        // leaves RESOLVE its own guaranteed floor (algebraically ≥ B/N)
        // rather than one shared
        // `batchStartMs` letting a saturated SEARCH consume the entire
        // budget and starve RESOLVE completely (class KDoc). The Discogs
        // leg's OWN same-pass SEARCH→RESOLVE cascade below does not widen
        // the "remaining stage count" denominator here: it is a static 2/1.
        val batchStartMs = clock()

        val searchStageStartMs = clock()
        val searchSubBudgetMs = EnrichmentPassTiming.stageSubBudgetMs(batchStartMs, searchStageStartMs, remainingStageCount = 2)
        // Snapshotted to a val (not a bare `for (row in
        // findByStage(...))` iterable expression) so its raw, pre-filter
        // size is available below for [PassResult.anyStageRowsObserved] —
        // the SAME query, no extra DB round-trip.
        val searchRows = pendingDiscogsEnrichmentDao.findByStage(DiscogsFetchStage.SEARCH)
        for (row in searchRows) {
            if (EnrichmentPassTiming.budgetExceeded(searchStageStartMs, clock(), searchSubBudgetMs)) {
                workRemaining = true
                break
            }
            if (ScanGovernor.decide(ScanWorkClass.ENRICHMENT_FETCH, governorInputs()) is ScanGovernor.Verdict.Halt) {
                workRemaining = true
                break
            }
            // `continue`, not `break`. A suspended host must not
            // abandon the REST of this stage's work-list; every other
            // ROW still gets its own eligibility check this same
            // tick (mirrors EnrichmentFetchPass.processRow's own
            // BACKOFF_WAITING "leave this row, keep walking" posture — the
            // outer run() loop there CONTINUES to the next row/stage rather
            // than breaking the whole pass).
            if (EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.DISCOGS)) {
                workRemaining = true
                continue
            }
            if (!isEligibleForAttempt(row, clock(), rng)) {
                workRemaining = true
                continue
            }
            val outcome = processSearchStage(row, pendingDiscogsEnrichmentDao, candidateDao, songDao, discogsClient, clock)
            when (outcome) {
                StepOutcome.CONTINUE -> Unit
                StepOutcome.HALT_PASS -> {
                    workRemaining = true
                    return PassResult(
                        workRemaining = workRemaining,
                        admittedThisPass = admittedThisPass,
                        anyStageRowsObserved = searchRows.isNotEmpty(),
                    )
                }
            }
        }

        val resolveStageStartMs = clock()
        val resolveSubBudgetMs = EnrichmentPassTiming.stageSubBudgetMs(batchStartMs, resolveStageStartMs, remainingStageCount = 1)
        // Same snapshot-to-val treatment as [searchRows] above.
        val resolveRows = pendingDiscogsEnrichmentDao.findByStage(DiscogsFetchStage.RESOLVE)
        for (row in resolveRows) {
            if (EnrichmentPassTiming.budgetExceeded(resolveStageStartMs, clock(), resolveSubBudgetMs)) {
                workRemaining = true
                break
            }
            if (ScanGovernor.decide(ScanWorkClass.ENRICHMENT_FETCH, governorInputs()) is ScanGovernor.Verdict.Halt) {
                workRemaining = true
                break
            }
            // `continue`, not `break` (same rationale as the SEARCH
            // loop above).
            if (EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.DISCOGS)) {
                workRemaining = true
                continue
            }
            if (!isEligibleForAttempt(row, clock(), rng)) {
                workRemaining = true
                continue
            }
            val outcome = processResolveStage(row, pendingDiscogsEnrichmentDao, candidateDao, songDao, discogsClient, clock)
            when (outcome) {
                StepOutcome.CONTINUE -> Unit
                StepOutcome.HALT_PASS -> {
                    workRemaining = true
                    return PassResult(
                        workRemaining = workRemaining,
                        admittedThisPass = admittedThisPass,
                        anyStageRowsObserved = searchRows.isNotEmpty() || resolveRows.isNotEmpty(),
                    )
                }
            }
        }

        return PassResult(
            workRemaining = workRemaining,
            admittedThisPass = admittedThisPass,
            anyStageRowsObserved = searchRows.isNotEmpty() || resolveRows.isNotEmpty(),
        )
    }

    /**
     * **Admission — the producer of the FIRST [PendingDiscogsEnrichmentEntity]
     * row for a song (class KDoc "Admission"
     * paragraph).** Every song [DiscogsAdmissionCandidateDao.discogsAdmissionCandidates]
     * surfaces (usable keying tags, no existing queue row) gets a fresh
     * [DiscogsFetchStage.SEARCH] row — [admittedAtGeneration] is stamped from
     * the song's OWN [com.voxmachinaaudio.player.data.db.SongEntity.enrichmentWriteBackGeneration]
     * at admission time (the staleness snapshot semantics
     * [PendingDiscogsEnrichmentEntity.admittedAtGeneration]'s own KDoc
     * documents — "the value observed at the moment this row was last
     * (re-)admitted"), so a song admitted here never false-positives as
     * stale before its own SEARCH stage has even resolved once. Idempotent
     * on resume by construction — the admission query's own `LEFT JOIN ...
     * IS NULL` predicate excludes any song that already has a queue row
     * (at ANY stage), so a song is never admitted twice. Returns the count
     * admitted this call — [run]'s own `workRemaining` signal (class KDoc
     * "Admission" paragraph, [ADMISSION_BATCH_LIMIT]'s own KDoc).
     */
    private suspend fun admitEligibleSongs(
        pendingDiscogsEnrichmentDao: PendingDiscogsEnrichmentDao,
        admissionCandidateDao: DiscogsAdmissionCandidateDao,
        clock: () -> Long,
    ): Int {
        val candidates = admissionCandidateDao.discogsAdmissionCandidates(ADMISSION_BATCH_LIMIT)
        for (song in candidates) {
            val now = clock()
            pendingDiscogsEnrichmentDao.upsert(
                PendingDiscogsEnrichmentEntity(
                    songId = song.id,
                    stage = DiscogsFetchStage.SEARCH,
                    createdAtMs = now,
                    updatedAtMs = now,
                    admittedAtGeneration = song.enrichmentWriteBackGeneration,
                ),
            )
        }
        return candidates.size
    }

    /**
     * **Staleness re-admission sweep.** Every
     * terminal row [PendingDiscogsEnrichmentDao.findStaleTerminalRows]
     * surfaces (its own `songs.enrichmentWriteBackGeneration != pde.admittedAtGeneration`
     * predicate) is re-admitted to [DiscogsFetchStage.SEARCH] with a fresh
     * generation snapshot — a song this same pass then walks in its own
     * SEARCH sweep below.
     *
     * ALSO clears
     * [DiscogsCandidateEntity] rows for the song via [candidateDao]'s own
     * `deleteBySongId` BEFORE calling [PendingDiscogsEnrichmentDao.recordReAdmission] —
     * closes the collision between this staleness mechanism and the
     * `readmitCount > 0`-gated idempotent SEARCH-stage skip
     * ([processSearchStage]'s own "existingCandidates.isNotEmpty()" check).
     * Without this clear, a row transiently re-admitted once earlier in its
     * life (`readmitCount = 1`, reaching DONE) that a LATER tag edit
     * re-admits here would still carry its OLD, pre-edit candidate set;
     * `readmitCount` stays at `1` (deliberately untouched by
     * [PendingDiscogsEnrichmentDao.recordReAdmission] — a tag edit is not a
     * chargeable re-admission), so the skip would wrongly fire on
     * the stale candidate and never re-search against the corrected tags —
     * an identity-relevant staleness regression. Deleting the candidates here means the skip's
     * OWN `existingCandidates.isNotEmpty()` guard can never see them, so a
     * genuinely fresh `/database/search` always runs after a tag-staleness
     * re-admission, regardless of the row's lifetime `readmitCount`.
     *
     * **Per-row ATOMIC via [transactionRunner].**
     * The delete and
     * [recordReAdmission] for ONE `staleRow` commit as a single unit via
     * [transactionRunner] (production: `db.withTransaction { }`) — a crash
     * mid-sweep cannot strand the row at DONE/FAILED with an EMPTY
     * candidate set, which
     * [DiscogsReviewRepository.observeQueueRows] would otherwise have
     * silently dropped the row from until the next tick. A
     * crash inside the transaction rolls BOTH writes back — the row is left
     * exactly as it was before this sweep touched it: still terminal, its
     * OLD candidates still attached, [PendingDiscogsEnrichmentEntity.admittedAtGeneration]
     * still stale — so [findStaleTerminalRows] surfaces it again on the very
     * next tick and this same transaction reapplies cleanly, atomically,
     * before that tick's own SEARCH sweep runs (the row can never be
     * OBSERVED at SEARCH with stale candidates still
     * attached, whether via a clean run or a retried one). **Deliberately
     * one transaction PER `staleRow`, not one transaction around the whole
     * loop** — each song's re-admission stays independent; a crash (or a
     * future per-row failure) never rolls back a SIBLING row's already-
     * committed re-admission.
     *
     * **Ordering INSIDE the transaction is delete-THEN-recordReAdmission** —
     * atomic commit means neither
     * write is ever independently observable mid-transaction, so the
     * ordering carries no crash-safety argument of its own; it is kept as the natural read order
     * ("clear the stale set, then stamp the fresh admission").
     */
    private suspend fun reAdmitStaleTerminalRows(
        pendingDiscogsEnrichmentDao: PendingDiscogsEnrichmentDao,
        candidateDao: DiscogsCandidateDao,
        songDao: SongDao,
        clock: () -> Long,
        transactionRunner: suspend (suspend () -> Unit) -> Unit,
    ) {
        for (staleRow in pendingDiscogsEnrichmentDao.findStaleTerminalRows()) {
            val song = songDao.findSongById(staleRow.songId) ?: continue
            transactionRunner {
                candidateDao.deleteBySongId(staleRow.songId)
                pendingDiscogsEnrichmentDao.recordReAdmission(staleRow.songId, song.enrichmentWriteBackGeneration, clock())
            }
        }
    }

    private enum class StepOutcome { CONTINUE, HALT_PASS }

    private suspend fun processSearchStage(
        row: PendingDiscogsEnrichmentEntity,
        pendingDiscogsEnrichmentDao: PendingDiscogsEnrichmentDao,
        candidateDao: DiscogsCandidateDao,
        songDao: SongDao,
        discogsClient: DiscogsApiClient,
        clock: () -> Long,
    ): StepOutcome {
        val song = songDao.findSongById(row.songId)
        if (song == null) {
            pendingDiscogsEnrichmentDao.recordTerminalFailureAndAdvance(
                songId = row.songId,
                attemptAtMs = clock(),
                failureReason = FAILURE_REASON_SONG_MISSING,
                newStage = DiscogsFetchStage.FAILED,
                updatedAtMs = clock(),
            )
            return StepOutcome.CONTINUE
        }

        // Idempotent stage-skip on re-admission. A row with readmitCount > 0 AND an
        // already-persisted candidate set skips the redundant
        // /database/search call and advances straight to RESOLVE. Nothing in
        // production increments readmitCount, so this
        // branch is presently unreachable, kept rather than pruned as a
        // defensive skip should a future re-admission mechanism (or a
        // widened staleness sweep) ever populate readmitCount again.
        //
        // **No fetchedTitle-equivalent sentinel exists here.** The RESOLVE-stage
        // skip guards against a crash-stranded candidate write with a SECOND
        // condition (`fetchedTitle != null`) because that sentinel is
        // written by a SEPARATE, later, single-table atomic call
        // (`recordReleaseMbidAndAdvance`) that ONLY commits once the resolve
        // is genuinely confirmed. No equivalent sentinel field exists on
        // [PendingDiscogsEnrichmentEntity] for the SEARCH stage — its own
        // completing write here is a plain [advanceStage] call carrying no
        // domain marker. The accepted, narrower residual:
        // candidateDao.replaceAllForSong is itself
        // atomic FOR THE CANDIDATE TABLE (an all-or-nothing delete+insert),
        // so any candidates present are always a COMPLETE, well-formed
        // result from SOME genuinely-successful search — never a partial
        // write. The only ambiguity a crash between that insert and this
        // row's own advanceStage could leave behind is BOOKKEEPING (was the
        // stage transition itself confirmed), not data corruption — and a
        // row stranded that way is picked up by the ordinary findByStage
        // sweep on the very next pass tick regardless (it never even reaches
        // FAILED from this alone), long before any 7-day readmission
        // cooldown would matter.
        //
        // **This skip is SAFE against staleness by construction.**
        // The candidates it trusts here can ONLY
        // ever be genuinely fresh: [reAdmitStaleTerminalRows] (the tag-staleness
        // mechanism, the one other producer of a row that
        // reaches SEARCH with `readmitCount > 0` and pre-existing
        // candidates) clears this song's candidate set BEFORE
        // re-admitting it, so a row whose keying tags changed since its
        // candidates were last resolved can never reach this branch with
        // stale candidates still attached — an IDENTITY-relevant
        // staleness, not mere bookkeeping.
        //
        // **That clear-then-re-admit is ATOMIC.**
        // [reAdmitStaleTerminalRows] wraps its delete + recordReAdmission in
        // a single transaction; a crash between them rolls BOTH back rather than
        // leaving the row observable at a terminal stage with an empty
        // candidate set. This branch therefore can never observe a row that
        // reached SEARCH with `readmitCount > 0` via a HALF-completed
        // clear — either the clear-and-re-admit fully committed (this
        // branch's own guarantee above holds) or it never ran at all (the
        // row is still terminal, [findByStage(SEARCH)] never even reaches
        // it this pass).
        if (row.readmitCount > 0) {
            val existingCandidates = candidateDao.findBySongId(row.songId)
            if (existingCandidates.isNotEmpty()) {
                pendingDiscogsEnrichmentDao.advanceStage(row.songId, DiscogsFetchStage.RESOLVE, clock())
                return StepOutcome.CONTINUE
            }
        }

        // Search-leg request coalescing. A dozen tracks on one album carry the SAME (artist,
        // album) search key; a sibling that already resolved it (this pass
        // or an earlier one) hits this cache and skips the network call
        // entirely. The hit still REPLAYS this row's own per-row
        // outcome below (re-scored Matched candidates, or a replayed NoMatch
        // terminal write) — coalescing must never defeat this row's own
        // fair-ordering advance.
        //
        // **Sentinel/blank cross-song collision.** [discogsSearchCacheKey] returns `null` for
        // an "<unknown>"/blank (artist, album) pair — two genuinely UNRELATED
        // untagged songs both key to that same degenerate pair, and (since
        // both are untagged) the per-row re-scoring below has nothing
        // distinguishing to score against, so the second song would silently
        // inherit the first's raw candidate set — cross-identity metadata
        // bleed from unwitnessed tags, never a real album-cluster dedup.
        // `null` here means NON-CACHEABLE: fall through to a per-row fetch
        // (never a cache read, never a cache write, below).
        val searchKey = discogsSearchCacheKey(song.artist, song.album)
        val cachedSearch = searchKey?.let { EnrichmentFetchCache.cachedDiscogsSearch(it) }
        if (cachedSearch != null) {
            return applySearchOutcome(row, song, cachedSearch.candidates, pendingDiscogsEnrichmentDao, candidateDao, clock)
        }

        // Inclusion is decided SOLELY by the mandatory structured
        // artist=/release_title= primary search (DiscogsApiClient.search's
        // own class KDoc); title/year do not ride the request at all.
        // Both are still passed to DiscogsMatchEngine.scoreCandidates below
        // as LOCAL priority-scoring inputs — catno/year are
        // best-effort precision, never search filters.
        // Mirrors
        // EnrichmentFetchPass's own catch(IOException)/catch(RuntimeException)
        // + recordAttemptFailure containment verbatim
        // (EnrichmentFetchPass.kt:679-705), mirrored in place rather than
        // extracted into a shared helper.
        // discogsClient.search only catches JSONException internally
        // (DiscogsApiClient.parseSearchResponse/search) — a raw IOException
        // from OkHttp's executeCancellable() (DNS failure, connect/read
        // timeout, connection reset) propagates OUT of search() uncaught.
        // Without this catch, the row records no attempt/backoff AND the
        // whole pass tick aborts for every sibling row (DiscogsScanner's own
        // loop-level catch prevents the crash but not either of those two
        // costs — see this pass's own class KDoc). This catch is
        // PER-ROW: it maps only to CONTINUE/advance for THIS row, never to
        // HALT_PASS — the existing RateLimited/FeatureFatal -> HALT_PASS
        // branches inside the when below are untouched.
        try {
            when (val result = discogsClient.search(artist = song.artist, album = song.album)) {
                is DiscogsSearchResult.Matched -> {
                    // Cache the RAW, unbounded candidate
                    // set (the [MAX_CANDIDATES] bound + scoring below are
                    // re-applied PER ROW, on the cache-hit path too — a
                    // genuine content-determinate outcome). `searchKey == null` means a
                    // sentinel/blank pair (see the note above);
                    // never write the cache for it.
                    if (searchKey != null) {
                        EnrichmentFetchCache.putDiscogsSearch(searchKey, EnrichmentFetchCache.DiscogsSearchResolution(result.candidates))
                    }
                    return applySearchOutcome(row, song, result.candidates, pendingDiscogsEnrichmentDao, candidateDao, clock)
                }
                DiscogsSearchResult.NoMatch -> {
                    // A genuine, deterministic "zero
                    // results" is cache-worthy; an empty candidate list is
                    // this map's own tri-state signal for it (class KDoc).
                    // Same sentinel/blank guard as the Matched
                    // branch above.
                    if (searchKey != null) {
                        EnrichmentFetchCache.putDiscogsSearch(searchKey, EnrichmentFetchCache.DiscogsSearchResolution(emptyList()))
                    }
                    return applySearchOutcome(row, song, emptyList(), pendingDiscogsEnrichmentDao, candidateDao, clock)
                }
                is DiscogsSearchResult.Error -> {
                    // Permanent-direct-terminal routing.
                    // DiscogsSearchResult.Error
                    // is flat/single-origin (no dual Http/Body split — that
                    // ambiguity is specific to AcoustID's own body-embedded
                    // error.code; a plain when(result.code) is safe here).
                    // 400 (malformed) and 404 are
                    // deterministic — retrying cannot self-heal either — so they
                    // route directly to terminal; every other code (5xx, -1
                    // malformed-body) is transient, the ceiling-free operational-failure path.
                    when (result.code) {
                        400 -> pendingDiscogsEnrichmentDao.recordTerminalFailureAndAdvance(
                            songId = row.songId,
                            attemptAtMs = clock(),
                            failureReason = FAILURE_REASON_MALFORMED_REQUEST,
                            newStage = DiscogsFetchStage.FAILED,
                            updatedAtMs = clock(),
                        )
                        404 -> pendingDiscogsEnrichmentDao.recordTerminalFailureAndAdvance(
                            songId = row.songId,
                            attemptAtMs = clock(),
                            failureReason = FAILURE_REASON_NOT_FOUND,
                            newStage = DiscogsFetchStage.FAILED,
                            updatedAtMs = clock(),
                        )
                        else -> {
                            // Non-429 transient host backpressure:
                            // an unclassified/5xx/-1 code here is host
                            // distress, not row content — widen DISCOGS'
                            // steady-state pacing the same way a 429 already
                            // does. NOT inside recordOperationalFailure
                            // itself (that helper is ALSO called from the
                            // RateLimited branch below, which already
                            // widens via recordSuspension — folding the
                            // widen into the shared helper would double-widen
                            // a rate-limited event).
                            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.DISCOGS)
                            recordOperationalFailure(row, pendingDiscogsEnrichmentDao, clock)
                        }
                    }
                    return StepOutcome.CONTINUE
                }
                is DiscogsSearchResult.FeatureFatal -> {
                    // Whole-pass abandon — mirrors AcoustIdLookupResult.FeatureFatal's
                    // own posture (that class's own KDoc): the row is left AT ITS
                    // CURRENT STAGE, never advanced, never marked FAILED, no
                    // attempt charged. A config problem (blank/invalid
                    // credentials, or a 401/403), not a per-track condition.
                    return StepOutcome.HALT_PASS
                }
                is DiscogsSearchResult.RateLimited -> {
                    // Route through
                    // recordOperationalFailure (records the attempt +
                    // self-widening backoff, same as every other operational
                    // branch in this method) rather than a raw
                    // recordAttemptFailure call site of its own, and return
                    // CONTINUE, not HALT_PASS — a 429 on ONE row must not
                    // abort the rest of this tick's SEARCH (or the sibling
                    // RESOLVE) work-list. Mirrors
                    // EnrichmentFetchPass.processMbidStage's own
                    // AcoustIdLookupResult.RateLimited handling (that branch
                    // also charges dao.recordAttemptFailure and resolves to
                    // RowOutcome.BACKOFF_WAITING, never an abandon-the-pass
                    // outcome). The host-level EnrichmentHostRateLimiter
                    // suspension call still stops FURTHER
                    // rows from attempting DISCOGS this tick via the
                    // isSuspended check above.
                    EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.DISCOGS, result.retryAfterMs)
                    recordOperationalFailure(row, pendingDiscogsEnrichmentDao, clock)
                    return StepOutcome.CONTINUE
                }
            }
        } catch (e: java.io.IOException) {
            // The no-response outage case (DNS failure, connect/read
            // timeout, connection reset). Bounded per-row
            // attempt+backoff, never a terminal write, never HALT_PASS.
            //
            // Host/transport distress — widen DISCOGS pacing.
            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.DISCOGS)
            recordOperationalFailure(row, pendingDiscogsEnrichmentDao, clock)
            return StepOutcome.CONTINUE
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // Defense-in-depth, symmetry with EnrichmentFetchPass's own
            // catch(RuntimeException) — an uncaught non-IO RuntimeException
            // from the Discogs call would otherwise escape this row's stage
            // and abort the ENTIRE pass tick for every remaining row.
            //
            // Unclassified RuntimeException — widen, same posture.
            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.DISCOGS)
            recordOperationalFailure(row, pendingDiscogsEnrichmentDao, clock)
            return StepOutcome.CONTINUE
        }
    }

    /**
     * **Search-leg cache key.** [normalizeTagText] (NUL-split/
     * control-strip/trim/blank-fold — [com.voxmachinaaudio.player.common])
     * does **NOT** case-fold, so an explicit [String.lowercase] is added on
     * top of it here — Discogs' `/database/search` is case-insensitive
     * server-side (`"The Beatles"` and `"the beatles"` return the identical
     * result set), so folding case here is safe and is what lets those two
     * spellings coalesce onto the SAME cache entry. Various-artists albums do
     * NOT collide: a blank/differing [artist] per track yields a genuinely
     * different key, correctly not coalesced.
     *
     * **`null` for a
     * sentinel/blank pair, meaning NON-CACHEABLE.**
     * Two genuinely UNRELATED, untagged songs both fall back to the
     * FS-walker's own `"<unknown>"` sentinel (`MediaAnnalist.kt:588`,
     * `SongDao.kt:887`) for BOTH artist and album — without this guard they
     * would key to the SAME cache entry, and the second song would silently
     * inherit the first's candidate set with no distinguishing `catno`/`year`
     * to re-score against (cross-identity metadata bleed from unwitnessed
     * tags — a blank discriminator is never fabricated). Reuses
     * [PlaceholderSentinels.KNOWN_ALBUM_ARTIST] (already lowercased,
     * trim+lowercase-matched — the SAME shape this method's own [normArtist]/
     * [normAlbum] are already folded to) rather than a new sentinel literal;
     * that set is broader than the bare `"<unknown>"` literal (also catches
     * `"[unknown]"`/`"none"`/`"n/a"` etc.) — strictly the SAFE direction here,
     * since declining to coalesce a few extra genuinely-blank-ish pairs only
     * forgoes a request-count optimization, never causes an incorrect
     * result. A blank/empty normalized value (`normalizeTagText` can yield
     * `null`) is guarded the same way. The RESOLVE leg is NOT
     * susceptible to this collision shape — it keys on the exact numeric
     * `discogsReleaseId` Discogs itself assigned (parsed via
     * `result.optLong("id", -1L).takeIf { it > 0 } ?: continue` in
     * [DiscogsApiClient] — never reached with a fabricated/sentinel id), so
     * two unrelated songs can only share a RESOLVE-leg cache entry when they
     * genuinely resolved to the SAME real release, exactly the payoff
     * coalescing exists for.
     */
    private fun discogsSearchCacheKey(artist: String, album: String): Pair<String, String>? {
        val normArtist = normalizeTagText(artist)?.lowercase()
        val normAlbum = normalizeTagText(album)?.lowercase()
        if (normArtist.isNullOrBlank() || normAlbum.isNullOrBlank()) return null
        if (normArtist in PlaceholderSentinels.KNOWN_ALBUM_ARTIST || normAlbum in PlaceholderSentinels.KNOWN_ALBUM_ARTIST) return null
        return normArtist to normAlbum
    }

    /**
     * **The SEARCH-stage outcome, shared by the fresh-fetch
     * and cache-hit call sites.** [candidates] is the RAW, unbounded set
     * ([DiscogsSearchResult.Matched.candidates], or a cached
     * [EnrichmentFetchCache.DiscogsSearchResolution.candidates]); [MAX_CANDIDATES]
     * bounding and [DiscogsMatchEngine.scoreCandidates] re-scoring both run
     * HERE, per row, against [song]'s own `catno`/`year` tags — a coalesced
     * cache hit re-scores locally exactly as a fresh response would. An empty [candidates] is
     * this method's own genuine-NoMatch branch — a cached NoMatch
     * still REPLAYS this row's own [recordTerminalFailureAndAdvance] terminal
     * write, never merely a skip.
     */
    private suspend fun applySearchOutcome(
        row: PendingDiscogsEnrichmentEntity,
        song: SongEntity,
        candidates: List<DiscogsSearchCandidate>,
        pendingDiscogsEnrichmentDao: PendingDiscogsEnrichmentDao,
        candidateDao: DiscogsCandidateDao,
        clock: () -> Long,
    ): StepOutcome {
        if (candidates.isEmpty()) {
            pendingDiscogsEnrichmentDao.recordTerminalFailureAndAdvance(
                songId = row.songId,
                attemptAtMs = clock(),
                failureReason = FAILURE_REASON_NO_MATCH,
                newStage = DiscogsFetchStage.FAILED,
                updatedAtMs = clock(),
            )
            return StepOutcome.CONTINUE
        }
        val bounded = candidates.take(MAX_CANDIDATES)
        val scored = DiscogsMatchEngine.scoreCandidates(
            queryArtist = song.artist,
            queryAlbum = song.album,
            candidates = bounded,
            tagCatalogNumber = song.albumCatalogNumber,
            tagYear = song.releaseYear?.toString(),
        )
        val rows = scored.map { scoredCandidate ->
            val candidate = scoredCandidate.candidate
            DiscogsCandidateEntity(
                songId = row.songId,
                discogsReleaseId = candidate.discogsReleaseId,
                title = candidate.title,
                year = candidate.year,
                genres = candidate.genres.joinToString(","),
                styles = candidate.styles.joinToString(","),
                labels = candidate.labels.joinToString(","),
                catalogNumber = candidate.catalogNumber,
                country = candidate.country,
                relevance = scoredCandidate.relevance,
                isExactMatch = scoredCandidate.isExactMatch,
                rank = candidate.rank,
                // Already parsed off this SAME search
                // response (DiscogsApiClient.parseSearchResponse), no
                // extra fetch.
                imageUrl = candidate.imageUrl,
            )
        }
        candidateDao.replaceAllForSong(row.songId, rows)
        pendingDiscogsEnrichmentDao.advanceStage(row.songId, DiscogsFetchStage.RESOLVE, clock())
        return StepOutcome.CONTINUE
    }

    private suspend fun processResolveStage(
        row: PendingDiscogsEnrichmentEntity,
        pendingDiscogsEnrichmentDao: PendingDiscogsEnrichmentDao,
        candidateDao: DiscogsCandidateDao,
        songDao: SongDao,
        discogsClient: DiscogsApiClient,
        clock: () -> Long,
    ): StepOutcome {
        val top = candidateDao.findTopCandidate(row.songId)
        if (top == null) {
            // No candidate was actually persisted for this row (an edge case
            // the SEARCH-stage write should never produce for a Matched
            // outcome, but honest-absence handling beats a stuck row) —
            // nothing to resolve, advance straight to DONE.
            pendingDiscogsEnrichmentDao.advanceStage(row.songId, DiscogsFetchStage.DONE, clock())
            return StepOutcome.CONTINUE
        }

        // Resolve-leg request
        // coalescing. Keyed by the exact numeric discogsReleaseId (no fold
        // risk — the easier, safer half; a natural sibling to
        // EnrichmentFetchCache.artByRelease's own release-keyed dedup). A
        // sibling row sharing the SAME top candidate's release (the common
        // same-release-album case) hits this cache and skips the
        // `/releases/{id}` fetch entirely. The hit still REPLAYS
        // this row's OWN per-row track-match/credits/advance below — a
        // coalesced RESOLVE never defeats this row's own outcome.
        val cachedRelease = EnrichmentFetchCache.cachedDiscogsRelease(top.discogsReleaseId)
        if (cachedRelease != null) {
            return if (cachedRelease.resolved != null) {
                applyResolvedRelease(row, top, cachedRelease.resolved, songDao, candidateDao, pendingDiscogsEnrichmentDao, clock)
            } else {
                // Cached DiscogsResourceResult.NotFound — the search-stage
                // summary fields still stand, same as the live NotFound path.
                pendingDiscogsEnrichmentDao.advanceStage(row.songId, DiscogsFetchStage.DONE, clock())
                StepOutcome.CONTINUE
            }
        }

        // Same
        // containment as processSearchStage's own try/catch above; fetchRelease
        // (DiscogsApiClient.fetchResource) also catches only JSONException
        // internally, so a raw IOException from OkHttp's executeCancellable()
        // propagates OUT uncaught without this wrap.
        try {
            when (val result = discogsClient.fetchRelease(top.discogsReleaseId)) {
                is DiscogsResourceResult.Resolved -> {
                    // A genuine, deterministic resolve
                    // (never a transient outcome) is cache-worthy.
                    EnrichmentFetchCache.putDiscogsRelease(top.discogsReleaseId, EnrichmentFetchCache.DiscogsReleaseResolution(result))
                    return applyResolvedRelease(row, top, result, songDao, candidateDao, pendingDiscogsEnrichmentDao, clock)
                }
                DiscogsResourceResult.NotFound -> {
                    // A genuine, deterministic 404 is
                    // cache-worthy; a null `resolved` is this map's own
                    // tri-state signal for it (class KDoc).
                    EnrichmentFetchCache.putDiscogsRelease(top.discogsReleaseId, EnrichmentFetchCache.DiscogsReleaseResolution(null))
                    // The search-stage summary fields still stand — an honest
                    // absence at the resource leg does not invalidate them.
                    pendingDiscogsEnrichmentDao.advanceStage(row.songId, DiscogsFetchStage.DONE, clock())
                    return StepOutcome.CONTINUE
                }
                is DiscogsResourceResult.Error -> {
                    // The
                    // RESOLVE-leg sibling of processSearchStage's own routing.
                    // 404 does NOT reach here (DiscogsResourceResult.NotFound
                    // already carries a dedicated, non-Error outcome for it,
                    // handled above — an honest absence, never a failure at
                    // all); only 400 (malformed) is checked as a deterministic-
                    // permanent bucket here, defensively (this client's own
                    // fetchRelease never sends a request shape that provokes
                    // one today) — every other code is transient.
                    when (result.code) {
                        400 -> pendingDiscogsEnrichmentDao.recordTerminalFailureAndAdvance(
                            songId = row.songId,
                            attemptAtMs = clock(),
                            failureReason = FAILURE_REASON_MALFORMED_REQUEST,
                            newStage = DiscogsFetchStage.FAILED,
                            updatedAtMs = clock(),
                        )
                        else -> {
                            // RESOLVE-leg sibling of the SEARCH
                            // stage's own else-arm widen above — same
                            // reasoning, same NOT-inside-recordOperationalFailure
                            // placement to avoid double-widening the RateLimited
                            // branch below.
                            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.DISCOGS)
                            recordOperationalFailure(row, pendingDiscogsEnrichmentDao, clock)
                        }
                    }
                    return StepOutcome.CONTINUE
                }
                is DiscogsResourceResult.FeatureFatal -> return StepOutcome.HALT_PASS
                is DiscogsResourceResult.RateLimited -> {
                    // RESOLVE-leg sibling of processSearchStage's own
                    // RateLimited handling above; same rationale.
                    EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.DISCOGS, result.retryAfterMs)
                    recordOperationalFailure(row, pendingDiscogsEnrichmentDao, clock)
                    return StepOutcome.CONTINUE
                }
            }
        } catch (e: java.io.IOException) {
            // The no-response outage case — RESOLVE-leg sibling of
            // processSearchStage's own catch above.
            //
            // Host/transport distress — widen DISCOGS pacing.
            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.DISCOGS)
            recordOperationalFailure(row, pendingDiscogsEnrichmentDao, clock)
            return StepOutcome.CONTINUE
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // Unclassified RuntimeException — widen, same posture.
            EnrichmentHostRateLimiter.recordTransientDistress(EnrichmentHostRateLimiter.Host.DISCOGS)
            recordOperationalFailure(row, pendingDiscogsEnrichmentDao, clock)
            return StepOutcome.CONTINUE
        }
    }

    /**
     * **The RESOLVE-stage outcome for a genuine
     * [DiscogsResourceResult.Resolved], shared by the fresh-fetch and
     * cache-hit call sites.** A coalesced cache hit
     * REPLAYS the exact same per-row track-match/credits/boost/write,
     * never merely a skip. [songDao] is re-queried fresh on every
     * call (cache hit or not) — the per-row [DiscogsTrackMatcher.match]
     * guardrail this pass's own class KDoc documents depends on THIS song's
     * current title/track/disc, which a coalesced sibling may not share.
     */
    private suspend fun applyResolvedRelease(
        row: PendingDiscogsEnrichmentEntity,
        top: DiscogsCandidateEntity,
        result: DiscogsResourceResult.Resolved,
        songDao: SongDao,
        candidateDao: DiscogsCandidateDao,
        pendingDiscogsEnrichmentDao: PendingDiscogsEnrichmentDao,
        clock: () -> Long,
    ): StepOutcome {
        // The SAME
        // /releases/{id} fetch (or cached resolution) that resolved
        // label/catalog/genre/style also carries tracklist[]; match it
        // against THIS song's own current title/track/disc (the fidelity
        // guardrail — DiscogsTrackMatcher.match returns null on anything
        // short of a confident match, never a guess).
        //
        // This read is fresh at the moment
        // RESOLVE runs, but RESOLVE fires exactly ONCE per row (`resolved =
        // 1` marks it done, never re-run in place). A song title/track/disc
        // edit AFTER this resolve already landed does NOT retroactively
        // re-derive `matched` here — no fix needed: the staleness marker
        // (`enrichmentWriteBackGeneration` mismatch)
        // re-admits a stale-terminal row to SEARCH on its next tag write,
        // and RESOLVE re-runs this SAME fresh read against the then-current
        // song — the pipeline self-heals on re-resolve, it just doesn't
        // retroactively patch a row that hasn't been re-admitted yet.
        val song = songDao.findSongById(row.songId)
        val matched = DiscogsTrackMatcher.match(
            songTitle = song?.title,
            songExistingTrackNumber = song?.trackNumber,
            songExistingDiscNumber = song?.discNumber,
            tracklist = result.tracklist,
        )
        // The
        // SAME /releases/{id} fetch's own extraartists[], scoped against
        // THIS song's own confidently-matched track position (null when no
        // confident match exists — release-wide credits still land,
        // track-scoped ones are excluded, DiscogsMatchEngine.normalizeCredits'
        // own class KDoc).
        val credits = DiscogsMatchEngine.normalizeCredits(result.extraArtists, matched?.entry?.position)
        // RESOLVE-stage soft
        // boosts (format + confirmed track-title), folded onto the
        // SEARCH-stage relevance/isExactMatch this same row already
        // carries. Additive/soft ONLY — never downgrades, never
        // flips isExactMatch on its own; catno (DiscogsMatchEngine.scoreCandidates'
        // own SEARCH-stage hard boost) remains the sole path to
        // isExactMatch = true.
        val resolveBoost = DiscogsMatchEngine.applyResolveBoost(
            baseRelevance = top.relevance,
            baseIsExactMatch = top.isExactMatch,
            songMedia = song?.albumMedia,
            candidateMedia = result.media,
            trackTitleConfidentlyMatched = matched != null,
        )
        candidateDao.updateResolvedFields(
            songId = row.songId,
            rank = top.rank,
            catalogNumber = result.catalogNumber ?: top.catalogNumber,
            genres = if (result.genres.isNotEmpty()) result.genres.joinToString(",") else top.genres,
            styles = if (result.styles.isNotEmpty()) result.styles.joinToString(",") else top.styles,
            labels = if (result.labels.isNotEmpty()) result.labels.joinToString(",") else top.labels,
            relevance = resolveBoost.relevance,
            isExactMatch = resolveBoost.isExactMatch,
            matchedTrackTitle = matched?.entry?.title,
            matchedTrackArtist = matched?.entry?.artists?.takeIf { it.isNotEmpty() }?.joinToString(","),
            matchedTrackNumber = matched?.parsedPosition?.trackNumber,
            matchedTrackDiscNumber = matched?.parsedPosition?.discNumber,
            matchedTrackConfidence = if (matched != null) 1.0 else null,
            matchedTrackIsConfident = matched != null,
            // `released`/`identifiers`/`formats` ride straight
            // through (already guarded/normalized at parse time,
            // DiscogsApiClient's own parseReleasedDate/parseBarcode/
            // parseMedia); no SEARCH-stage fallback exists for these three
            // (the summary /database/search response never carries them,
            // unlike catalogNumber/genres/styles/labels above).
            releaseDate = result.releaseDate,
            barcode = result.barcode,
            media = result.media,
            composer = credits[DiscogsCreditRole.COMPOSER]?.takeIf { it.isNotEmpty() }?.joinToString("; "),
            producer = credits[DiscogsCreditRole.PRODUCER]?.takeIf { it.isNotEmpty() }?.joinToString("; "),
            engineer = credits[DiscogsCreditRole.ENGINEER]?.takeIf { it.isNotEmpty() }?.joinToString("; "),
            mixer = credits[DiscogsCreditRole.MIXER]?.takeIf { it.isNotEmpty() }?.joinToString("; "),
        )
        pendingDiscogsEnrichmentDao.advanceStage(row.songId, DiscogsFetchStage.DONE, clock())
        return StepOutcome.CONTINUE
    }

    /**
     * **Records one operational
     * failure: attempt + self-widening backoff ONLY, never a
     * terminal write.** By construction (every deterministic-permanent
     * [DiscogsSearchResult.Error]/[DiscogsResourceResult.Error] code routes
     * DIRECTLY to terminal at its own call site above, never reaching
     * here), every call to this method is genuinely operational
     * (429/5xx/timeout/IO/RuntimeException) — no ceiling, no age
     * cap, no attempt cap exists, so a row this method touches
     * simply stays at its current stage, eligible for its next attempt once
     * [EnrichmentBackoff.nextBackoffMs]'s self-widening interval elapses.
     */
    private suspend fun recordOperationalFailure(
        row: PendingDiscogsEnrichmentEntity,
        pendingDiscogsEnrichmentDao: PendingDiscogsEnrichmentDao,
        clock: () -> Long,
    ) {
        pendingDiscogsEnrichmentDao.recordAttemptFailure(row.songId, clock())
    }

    /** Self-widening backoff eligibility — reuses
     *  [EnrichmentBackoff.nextBackoffMs] (a pure function of `attemptCount`,
     *  no [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity]
     *  coupling) rather than duplicating the exponential-widening formula.
     *
     *  **Fleet-desync jitter, folded
     *  in ON TOP of this stage's interval** (no `Retry-After` hint exists on
     *  this leg — [EnrichmentBackoff.nextBackoffMs]`(attemptCount)`'s
     *  single-arg overload IS already the "merged" interval for this call
     *  site) via [EnrichmentBackoff.jitteredBackoffMs], mirroring
     *  [EnrichmentBackoff.isEligibleForAttemptJittered]'s own shape. [rng]
     *  defaults to [Random.Default] in production; tests inject a
     *  deterministic double to keep asserting exact backoff-boundary
     *  deadlines. */
    private fun isEligibleForAttempt(row: PendingDiscogsEnrichmentEntity, nowMs: Long, rng: Random = Random.Default): Boolean {
        val last = row.lastAttemptAtMs ?: return true
        val merged = EnrichmentBackoff.nextBackoffMs(row.attemptCount)
        return (nowMs - last) >= EnrichmentBackoff.jitteredBackoffMs(merged, rng)
    }
}
