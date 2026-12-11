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

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.voxmachinaaudio.player.data.db.NARROW_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.SONGS_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.drainKeyset
import com.voxmachinaaudio.player.data.db.tickerDrain
import kotlinx.coroutines.flow.Flow

/**
 * DAO over `pending_enrichment`.
 *
 * Minimal CRUD + the by-stage query the admission, fetch worker, and chip
 * counts need. The verdict CLASSIFIER
 * ([com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier]) is
 * a pure function over already-read fields, including its own album-cluster
 * aggregation ([com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.aggregateAlbumTier]);
 * there is no DAO-level album-atomic readiness check.
 */
@Dao
interface PendingEnrichmentDao {

    /** Point lookup by `songId` — the admission-time "is this song already
     *  queued" check and per-song status read. */
    @Query("SELECT * FROM pending_enrichment WHERE songId = :songId")
    suspend fun findBySongId(songId: Long): PendingEnrichmentEntity?

    /** Insert-or-replace, keyed on `songId` PK. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: PendingEnrichmentEntity)

    /**
     * Every row currently at [stage] — the fetch worker's own
     * work-list query.
     *
     * **Fair-ordered.** Sorted by `COALESCE(lastAttemptAtMs, createdAtMs)`
     * ascending — deliberately NOT a bare sort on `lastAttemptAtMs` (which
     * would put `null` first, unconditionally): under a continuous
     * stream of fresh admissions every tick, a bare nulls-first ordering
     * would let never-attempted rows perpetually outrank a row whose
     * self-widening backoff has genuinely elapsed and is due for retry.
     * The `createdAtMs` fallback gives a never-attempted row its `createdAtMs` as
     * its effective sort key instead of an eternal `null` — so it competes
     * on the SAME wait-time axis as a due retry, rather than always leading.
     * A row untouched since it was admitted (never attempted) and a row
     * whose last attempt was long ago (genuinely due) are both served by how
     * LONG they have waited, not by whether they have ever been tried.
     *
     * **Read in bounded pages, ordered after the drain.** [findByStagePage] pages the
     * `WHERE stage = :stage` subset by `songId` ([drainKeyset]), so no statement's cursor
     * refills; the assembled list is then sorted (stable, so equal keys stay in `songId`
     * order) by the fair key above. Same rows, same order as the former single
     * `ORDER BY COALESCE(lastAttemptAtMs, createdAtMs) ASC` statement.
     *
     * **Unindexed sort by design — correctness-sufficient, not
     * perf-final.** The sort covers the `stage = :stage` subset, never the whole 50k-row table; the
     * desired `(stage, lastAttemptAtMs)` composite index is KDoc-flagged here per
     * the `SongDao.kt:2114-2132` expression-index tripwire and deferred to a
     * release-tag migration on on-device `EXPLAIN QUERY PLAN` evidence.
     * No intra-dev schema bump; no `AppDatabase.version` touch.
     */
    suspend fun findByStage(stage: EnrichmentStage): List<PendingEnrichmentEntity> =
        drainKeyset(SONGS_PAGE_SIZE, { it.songId }) { afterId, limit -> findByStagePage(stage, afterId, limit) }
            .sortedBy { it.lastAttemptAtMs ?: it.createdAtMs }

    /** One bounded page of [findByStage]: the rows at [stage] after [afterId], in `songId` order. */
    @Query("SELECT * FROM pending_enrichment WHERE stage = :stage AND songId > :afterId ORDER BY songId LIMIT :limit")
    suspend fun findByStagePage(stage: EnrichmentStage, afterId: Long, limit: Int): List<PendingEnrichmentEntity>

    /** Count of rows currently at [stage] — the lighter-weight sibling of
     *  [findByStage] for chip-count / progress surfaces (no need to
     *  materialize full rows just to show a number). */
    @Query("SELECT COUNT(*) FROM pending_enrichment WHERE stage = :stage")
    suspend fun countByStage(stage: EnrichmentStage): Int

    /**
     * Advance (or park) [songId] to [newStage] at [updatedAtMs], resetting
     * [PendingEnrichmentEntity.attemptCount] to 0 for the new stage's own
     * budget (a stage transition is a fresh start for the per-stage
     * retry ceiling — mirrors
     * [com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureDao.clearOnSuccess]'s
     * "a partial recovery resets the budget to zero" posture). No-op if
     * [songId] has no row.
     *
     * **Does NOT clear [PendingEnrichmentEntity.failureReason] — unlike
     * [recordFingerprintAndAdvance]/[recordRecordingMbidAndAdvance]/
     * [recordReleaseMbidAndAdvance].** Every call site today reaches
     * this method with `failureReason` already `null` (the readmit skip's
     * own MBID/RELEASE call sites, and the "no candidates/no release
     * resolved, advance straight to DONE" absence branches). Named
     * explicitly so a future caller reaching this method FROM a row that
     * genuinely carries a stale `failureReason` (a state no call site
     * produces today) does not silently violate the "clear
     * failureReason on every successful stage advance" discipline every
     * OTHER advance-write in this DAO upholds.
     */
    @Query(
        "UPDATE pending_enrichment SET stage = :newStage, attemptCount = 0, " +
            "updatedAtMs = :updatedAtMs WHERE songId = :songId"
    )
    suspend fun advanceStage(songId: Long, newStage: EnrichmentStage, updatedAtMs: Long)

    /**
     * The fingerprint-stage terminal transition — advances
     * [songId] to [newStage] (always [EnrichmentStage.MBID] at today's only
     * call site, [EnrichmentFingerprintRecorder]) AND persists the computed
     * [PendingEnrichmentEntity.fingerprint] string in the SAME statement, so
     * a crash between "fingerprint computed" and "stage advanced" can never
     * strand a row at [EnrichmentStage.MBID] with no fingerprint to look up
     * against (which would be indistinguishable from a still-mid-FINGERPRINT
     * row, per [EnrichmentStage.FINGERPRINT]'s own KDoc: "every row starts
     * here"). Distinct from the bare [advanceStage] — that method is used by
     * every OTHER stage transition (RELEASE/ART/DONE), none of
     * which write a fingerprint.
     *
     * **Also clears [PendingEnrichmentEntity.failureReason].** The general
     * "a successful stage advance must never leave a stale reason behind"
     * discipline applies to every advance-write in this DAO.
     *
     * **INSERT-OR-UPDATE, not a blind `UPDATE`.** The row is born HERE (at the
     * outcome), not up-front — a cancelled decode leaves no row at all, so this
     * statement must create one on first arrival rather than no-op against an
     * absent `songId`. Hand-written `INSERT ... ON CONFLICT(songId) DO UPDATE SET`
     * — **never** [upsert]'s `@Insert(onConflict = REPLACE)`, which is a
     * full-row DELETE+INSERT that would blank every sibling column
     * (`readmitCount`, `reviewedAtMs`, `attestedAtMs`, submission columns).
     * The `DO UPDATE SET` clause is scoped to EXACTLY the columns a plain
     * `UPDATE` would set. The `INSERT` branch
     * populates every NOT NULL, no-SQL-DEFAULT column
     * ([PendingEnrichmentEntity]'s `songId`/`stage`/`attemptCount`/
     * `createdAtMs`/`updatedAtMs`/`readmitCount` — this table's CREATE TABLE
     * declares no SQL-level `DEFAULT` for any of these on a freshly-created
     * schema; `readmitCount`'s own `ALTER TABLE ... DEFAULT 0` only applies
     * when MIGRATING an existing database that predates that column, never on
     * a fresh install/Room-test schema built straight from the current
     * entity shape — confirmed against a real in-memory Room database, not
     * assumed) and leaves every other column at its entity default (`NULL`).
     * No new parameter is introduced — [updatedAtMs] doubles as `createdAtMs`
     * on the INSERT branch only (a fresh row's create time and update time
     * are the SAME instant by construction; the `DO UPDATE SET` clause never
     * references `createdAtMs` at all, so an existing row's original
     * `createdAtMs` is never disturbed). This keeps every existing caller
     * and every fake [PendingEnrichmentDao] test double source-compatible —
     * no signature change.
     * Single-statement crash-atomicity is preserved either way (one
     * `INSERT ... ON CONFLICT` is one SQLite statement).
     */
    @Query(
        "INSERT INTO pending_enrichment (songId, stage, fingerprint, attemptCount, failureReason, createdAtMs, updatedAtMs, readmitCount) " +
            "VALUES (:songId, :newStage, :fingerprint, 0, NULL, :updatedAtMs, :updatedAtMs, 0) " +
            "ON CONFLICT(songId) DO UPDATE SET " +
            "fingerprint = :fingerprint, stage = :newStage, attemptCount = 0, " +
            "failureReason = NULL, updatedAtMs = :updatedAtMs"
    )
    suspend fun recordFingerprintAndAdvance(
        songId: Long,
        fingerprint: String,
        newStage: EnrichmentStage,
        updatedAtMs: Long,
    )

    /**
     * Record one failed attempt at the CURRENT stage for [songId] — increments
     * [PendingEnrichmentEntity.attemptCount], refreshes
     * [PendingEnrichmentEntity.lastAttemptAtMs], and stamps
     * [PendingEnrichmentEntity.failureReason]. Does NOT itself transition
     * [PendingEnrichmentEntity.stage] to [EnrichmentStage.FAILED] — an
     * operational failure (429/5xx/timeout/IO/RuntimeException) NEVER
     * produces a terminal row; this is the row's ENTIRE outcome for that attempt. The row
     * stays at its current stage, retried per
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff]'s
     * self-widening interval, for as long as consent keeps the pass alive.
     * No-op if [songId] has no row.
     */
    @Query(
        "UPDATE pending_enrichment SET attemptCount = attemptCount + 1, " +
            "lastAttemptAtMs = :attemptAtMs, failureReason = :failureReason " +
            "WHERE songId = :songId"
    )
    suspend fun recordAttemptFailure(songId: Long, attemptAtMs: Long, failureReason: String?)

    /**
     * The FINGERPRINT stage's OWN atomic terminal-failure transition
     * (a [recordAttemptFailure] THEN [advanceStage](FAILED) pair would be two
     * non-transactional writes; a crash between them strands the row at
     * FINGERPRINT forever — starvation). A SINGLE `UPDATE` statement — SQLite's
     * own per-statement atomicity makes this crash-safe with no `@Transaction`
     * needed (a crash either lands before or after this ONE statement commits,
     * never mid-way). Distinct from the general-purpose [recordAttemptFailure] +
     * [advanceStage] pair the fetch stages use for their OWN non-terminal retry
     * bookkeeping (a network fetch attempt that fails but has NOT yet hit the
     * bounded max-attempts/max-age ceiling stays at its current
     * stage — [recordAttemptFailure] alone, no stage change) — the FINGERPRINT
     * stage has no such intermediate state ([EnrichmentFingerprintRecorder]'s own KDoc:
     * "a local decode either produces a fingerprint or it doesn't... nothing
     * transient to back off from at THIS stage"), so its failure is ALWAYS
     * immediately terminal, hence one statement covers it completely.
     * `attemptCount` resets to 0 (matches [advanceStage]'s own "a stage
     * transition is a fresh start" contract) rather than incrementing — the
     * single failed attempt IS the terminal one, there is no next attempt at
     * [EnrichmentStage.FAILED] to count toward.
     *
     * **INSERT-OR-UPDATE, not a blind `UPDATE`.**
     * **Load-bearing for the anti-livelock guarantee:** a genuine decode failure
     * on a song with NO pre-existing row
     * (the standard shape, since [recordFingerprintAndAdvance] also creates
     * its row at the outcome) must still land a durable FAILED row — if this
     * write stayed a blind `UPDATE` it would silently no-op against the
     * absent row, leaving `fingerprintCandidates()` re-selecting the SAME
     * song forever (a whole-file re-decode every tick, the exact livelock
     * class this DAO's own [findByStage]/candidate-query KDoc warns against).
     * Same `INSERT ... ON CONFLICT(songId) DO UPDATE SET` shape as
     * [recordFingerprintAndAdvance] — never [upsert]'s full-row
     * `@Insert(onConflict = REPLACE)` (which blanks sibling columns like
     * `readmitCount`/`reviewedAtMs`/`attestedAtMs`). `DO UPDATE SET` covers
     * exactly the columns a plain `UPDATE` would set. No new parameter
     * — [updatedAtMs] doubles as `createdAtMs` on the INSERT branch only
     * (same "fresh row's create time and update time are the SAME instant"
     * rationale [recordFingerprintAndAdvance]'s own KDoc documents); the
     * `DO UPDATE SET` clause never references `createdAtMs`, so an existing
     * row's original value is never disturbed. `readmitCount` is likewise
     * explicitly populated (`0`) on the INSERT branch — a freshly-created
     * schema declares no SQL-level `DEFAULT` for that NOT NULL column (see
     * [recordFingerprintAndAdvance]'s own KDoc for the ALTER-TABLE-vs-fresh-
     * schema distinction, confirmed against a real in-memory Room database).
     */
    @Query(
        "INSERT INTO pending_enrichment (songId, stage, attemptCount, lastAttemptAtMs, failureReason, createdAtMs, updatedAtMs, readmitCount) " +
            "VALUES (:songId, :newStage, 0, :attemptAtMs, :failureReason, :updatedAtMs, :updatedAtMs, 0) " +
            "ON CONFLICT(songId) DO UPDATE SET " +
            "attemptCount = 0, lastAttemptAtMs = :attemptAtMs, " +
            "failureReason = :failureReason, stage = :newStage, updatedAtMs = :updatedAtMs"
    )
    suspend fun recordFingerprintFailureAndAdvance(
        songId: Long,
        attemptAtMs: Long,
        failureReason: String?,
        newStage: EnrichmentStage,
        updatedAtMs: Long,
    )

    /**
     * The MBID-stage terminal transition. Persists
     * [PendingEnrichmentEntity.recordingMbid] (AcoustID's resolved candidate)
     * AND [PendingEnrichmentEntity.score] (AcoustID's match-confidence,
     * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdLookupResult.Matched.score] —
     * kept so a truthful match-confidence tier can be derived without
     * re-fetching) AND
     * advances [songId] to [newStage] (always [EnrichmentStage.RELEASE]
     * at today's only call site) in ONE atomic `UPDATE` — mirrors
     * [recordFingerprintAndAdvance]'s own "write the field and the stage
     * together so a crash between the two can never strand a row" shape.
     * No-op if [songId] has no row.
     *
     * **Also clears [PendingEnrichmentEntity.failureReason].**
     * [recordFingerprintAndAdvance]'s own KDoc explains the same discipline.
     */
    @Query(
        "UPDATE pending_enrichment SET recordingMbid = :recordingMbid, score = :score, " +
            "stage = :newStage, attemptCount = 0, failureReason = NULL, updatedAtMs = :updatedAtMs WHERE songId = :songId"
    )
    suspend fun recordRecordingMbidAndAdvance(
        songId: Long,
        recordingMbid: String,
        score: Double?,
        newStage: EnrichmentStage,
        updatedAtMs: Long,
    )

    /**
     * The RELEASE-stage terminal transition — same atomic shape as
     * [recordRecordingMbidAndAdvance], persisting the RECORDING-scoped
     * [PendingEnrichmentEntity.fetchedTitle]/[PendingEnrichmentEntity.fetchedArtist]
     * and advancing [songId] to [newStage] (always [EnrichmentStage.ART] at
     * today's only call site) together.
     *
     * **Grain split — release-scoped fields do not live here.** `releaseMbid` and
     * the four release-scoped `fetched*` columns live on
     * [EnrichmentCandidateEntity], written by
     * [EnrichmentCandidateDao.insertAll] as a SEPARATE statement the caller
     * ([EnrichmentFetchPass.processReleaseStage]) issues immediately before
     * this one (that method's own KDoc: "write ONE candidate row, THEN
     * advance stage" — not perfectly cross-table-atomic, but idempotent on
     * retry via [EnrichmentCandidateEntity]'s own `(songId, rank)` REPLACE
     * key, per that class's own KDoc argument). This method alone is still
     * atomic for what it DOES own (RECORDING-scoped fields + stage, same
     * table, one `UPDATE`) — no-op if [songId] has no row.
     *
     * **Also persists** [PendingEnrichmentEntity.fetchedGenre]/`fetchedIsrc`/
     * `fetchedComposer` in this SAME atomic statement, all RECORDING-scoped like
     * `fetchedTitle`/`fetchedArtist` and parsed from the SAME MusicBrainz
     * response (no second network call).
     *
     * **Also persists** [PendingEnrichmentEntity.fetchedProducer]/`fetchedMixer`/
     * `fetchedEngineer` — the three recording-grain credit columns. Written
     * UNCONDITIONALLY in the SAME statement as every other recording-scoped
     * field, so they survive a resolve that finds an empty `releases[]` — that
     * class's own KDoc "Deliberately on THIS entity, not EnrichmentCandidateEntity"
     * paragraph makes the exact counterexample this closes.
     *
     * **Also clears [PendingEnrichmentEntity.failureReason].**
     * [recordFingerprintAndAdvance]'s own KDoc explains the same discipline.
     */
    @Query(
        "UPDATE pending_enrichment SET fetchedTitle = :fetchedTitle, " +
            "fetchedArtist = :fetchedArtist, " +
            "fetchedGenre = :fetchedGenre, fetchedIsrc = :fetchedIsrc, fetchedComposer = :fetchedComposer, " +
            "fetchedProducer = :fetchedProducer, fetchedMixer = :fetchedMixer, fetchedEngineer = :fetchedEngineer, " +
            "stage = :newStage, attemptCount = 0, failureReason = NULL, updatedAtMs = :updatedAtMs WHERE songId = :songId"
    )
    suspend fun recordReleaseMbidAndAdvance(
        songId: Long,
        fetchedTitle: String?,
        fetchedArtist: String?,
        newStage: EnrichmentStage,
        updatedAtMs: Long,
        fetchedGenre: String?,
        fetchedIsrc: String?,
        fetchedComposer: String?,
        fetchedProducer: String?,
        fetchedMixer: String?,
        fetchedEngineer: String?,
    )

    /**
     * The GENERAL-PURPOSE atomic terminal-failure transition — the
     * non-fingerprint-specific sibling of
     * [recordFingerprintFailureAndAdvance] (same single-statement crash-safe
     * shape). Used for
     * every terminal-failure case that is NOT the FINGERPRINT stage — a
     * genuinely PERMANENT, deterministic outcome ONLY (content-negative/deterministic-
     * permanent routing terminates here at its own classification site; an
     * operational failure NEVER reaches this method, per
     * [recordAttemptFailure]'s own KDoc), such as
     * AcoustID answering
     * successfully with zero candidate recordings
     * ([com.voxmachinaaudio.player.data.enrichment.network.AcoustIdLookupResult.NoMatch] —
     * a genuine "no match," not a retry-worthy transient failure). Distinct
     * from [recordAttemptFailure] — that method is for a TRANSIENT
     * (operational) failure, which never advances the stage; this method is
     * for the row's genuinely TERMINAL landing. No-op if [songId] has no
     * row.
     */
    @Query(
        "UPDATE pending_enrichment SET attemptCount = 0, lastAttemptAtMs = :attemptAtMs, " +
            "failureReason = :failureReason, stage = :newStage, updatedAtMs = :updatedAtMs " +
            "WHERE songId = :songId"
    )
    suspend fun recordTerminalFailureAndAdvance(
        songId: Long,
        attemptAtMs: Long,
        failureReason: String?,
        newStage: EnrichmentStage,
        updatedAtMs: Long,
    )

    /**
     * **The manual, whole-leg re-admit write.**
     *
     * **DELETE, not UPDATE-reset.**
     * An in-place UPDATE of every row back to
     * [EnrichmentStage.FINGERPRINT] would be a DB-write-only no-op for the
     * AcoustID leg: [FingerprintCandidateDao.fingerprintCandidates] (the
     * ONLY work-list query that ever re-selects a FINGERPRINT-stage song)
     * selects on `pe.songId IS NULL` — a song WITH a `pending_enrichment` row
     * at all, whatever its stage, is by definition not a candidate — and
     * [EnrichmentFingerprintPass.processOneCandidate] independently re-checks
     * `findBySongId(songId) != null -> skip` as a second, redundant guard
     * against the same axis. A reset-in-place row therefore sits at
     * FINGERPRINT forever, invisible to both admission paths — the AcoustID
     * leg of a restart would never actually re-run identification. (The Discogs
     * leg uses the same DELETE shape too, for a genuinely uniform
     * "tabula rasa" restart across both legs and to avoid stale-field
     * residue.)
     *
     * DELETING the row instead lets the NORMAL admission path do the
     * re-admitting: [FingerprintCandidateDao.fingerprintCandidates]'s own
     * `pe.songId IS NULL` predicate picks the now-rowless song straight back
     * up on the pass's very next tick, exactly as it would for a song that
     * had never been fingerprinted at all.
     *
     * **`AND attestedAtMs IS NULL`** — a mid-contribution Offered-Signature
     * row is never disturbed by this bulk write.
     *
     * Admission ([EnrichmentFingerprintRecorder.recordOutcome]'s
     * own INSERT-OR-UPDATE writes)
     * inserts a brand-new row with `readmitCount = 0` by construction; there
     * is no `readmitCount` field on an existing row to reset.
     *
     * Always called inside the SAME `db.withTransaction` block as
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateDao.deleteAll]
     * ([EnrichmentIdentificationRestart]'s own KDoc). **Not load-bearing
     * against orphans** — [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity]
     * DOES declare `onDelete = ForeignKey.CASCADE` against this table (see
     * that class's own class KDoc), so deleting these pending rows alone
     * would already cascade-clean `enrichment_candidate` behind them; the
     * explicit whole-table [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateDao.deleteAll]
     * call is kept as belt-and-suspenders table-scoped clarity, not because
     * orphans would otherwise survive.
     *
     * Deliberately does NOT touch `enrichment_records` — a DIFFERENT table
     * with no FK relationship to this one (this DAO's own class KDoc scope:
     * "durable record is [EnrichmentEntity], not this table"); a listener's
     * already-applied tags and revert history survive a restart untouched.
     */
    @Query("DELETE FROM pending_enrichment WHERE attestedAtMs IS NULL")
    suspend fun deleteAllForRestart()

    /**
     * **The one-time, idempotent startup backlog sweep.**
     *
     * Rows are born only at the outcome (MBID success or FAILED), never up-front
     * at [EnrichmentStage.FINGERPRINT]. That only prevents future strands; it
     * does nothing for a row already stuck at FINGERPRINT from a decode
     * cancelled (Doze eviction, WorkManager slice end, backgrounding) before
     * that behavior shipped. Such a
     * row is invisible to every automatic recovery path — see
     * [FingerprintCandidateDao.fingerprintCandidates]'s own `pe.songId IS
     * NULL` predicate — and the enrichment on/off toggle does not delete it
     * either. This
     * method is the one-time cure, run once at app startup (reuses
     * [deleteAllForRestart]'s own DELETE-to-re-admit mechanism, narrowed
     * to exactly the stranded cohort — a separate method; NEVER folded
     * into [deleteAllForRestart] itself, which remains the listener-tap
     * whole-queue "Restart Identification" action).
     *
     * **Safe: a FINGERPRINT row carries no durable outcome to lose.** The
     * fingerprint string is written only at the MBID transition
     * ([recordFingerprintAndAdvance]'s own KDoc — "the row is now born
     * HERE"); a row still sitting at FINGERPRINT has computed nothing worth
     * keeping. Deleting it costs nothing: the song re-admits naturally on
     * [FingerprintCandidateDao.fingerprintCandidates]'s very next pass via
     * the SAME `pe.songId IS NULL` predicate that already governs a
     * never-fingerprinted song (the normal self-heal, unmodified).
     *
     * **`attestedAtMs IS NULL` — symmetry with [deleteAllForRestart], not a
     * load-bearing guard.** A FINGERPRINT-stage row can never carry a set
     * `attestedAtMs` — that column is written only by [recordAttested],
     * which itself requires `stage = 'FAILED'` (its own `@Query` WHERE
     * clause) — so this clause excludes nothing reachable today. Kept so the
     * sweep's safety is self-evident by its own SQL rather than by a
     * column-provenance audit, mirroring [deleteAllForRestart]'s identical
     * defense-in-depth posture.
     *
     * **Idempotent; a permanent no-op once every install has run it.**
     * No production call site ever persists a FINGERPRINT-stage
     * row (every write into this table lands directly at MBID or
     * FAILED), so a second startup run — or the millionth — deletes zero
     * rows. This method exists solely to clear the legacy backlog; it is
     * intentionally never removed, since a stray legacy install could still
     * carry stranded rows indefinitely.
     */
    @Query("DELETE FROM pending_enrichment WHERE stage = 'FINGERPRINT' AND attestedAtMs IS NULL")
    suspend fun sweepStrandedFingerprintRows()

    /**
     * **The confirm dialog's own scope-count read.**
     * Queried once, at pill-tap time
     * (not reactively), so the confirm dialog can tell the listener roughly
     * how many songs a restart will re-check — the EXACT SAME predicate
     * [deleteAllForRestart] itself deletes on, so this count is never
     * approximate relative to what the restart actually does.
     */
    @Query("SELECT COUNT(*) FROM pending_enrichment WHERE attestedAtMs IS NULL")
    suspend fun countEligibleForRestart(): Int

    /**
     * **The terminal-action stamp.**
     * Sets [PendingEnrichmentEntity.reviewedAtMs], the review queue's own
     * soft, reversible "leave the queue" marker — see that column's own
     * KDoc for the full mechanism.
     *
     * Called from [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel]
     * at every terminal listener action: a successful accept dispatch
     * ([com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState.Applied],
     * across `acceptToggledFields`/`singleVerdictAccept`/`acceptTier` — all
     * three route through the SAME `dispatchAccept` core, so this is one
     * call site, not three) and "Retain Current"
     * ([com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.keepAsIs],
     * stamped immediately — declining every field IS the terminal "I'm done,
     * keep mine" gesture, with nothing to dispatch first). No-op if [songId]
     * has no row (mirrors every other by-`songId` write in this DAO).
     *
     * **`AND stage IN ('DONE', 'FAILED')`.**
     * No production writer currently moves a row OFF [EnrichmentStage.DONE]/
     * [EnrichmentStage.FAILED] back into the pipeline on the AcoustID leg —
     * the guard is kept as a narrowing, defensive precondition (a
     * `markReviewed` call can only ever mean anything against a genuinely
     * terminal row) rather than removed, so a future revisit mechanism
     * inherits the same safe default rather than needing to rediscover it.
     * Enum values are spliced as bare `'DONE'`/`'FAILED'` string literals —
     * Room's canonical enum-name-as-TEXT column mapping
     * ([submittableFingerprintCandidates]'s own KDoc restates the same
     * constraint: a `@Query` annotation argument must be a compile-time
     * constant, and an enum's `.name` is a runtime property, so `stage`
     * cannot be bound the way `songId`/`reviewedAtMs` are).
     */
    @Query("UPDATE pending_enrichment SET reviewedAtMs = :reviewedAtMs WHERE songId = :songId AND stage IN ('DONE', 'FAILED')")
    suspend fun markReviewed(songId: Long, reviewedAtMs: Long)

    /** Delete the queue row for [songId] — the terminal-cleanup step once
     *  the review UI finishes presenting a [EnrichmentStage.DONE] row (queue rows are
     *  disposable bookkeeping, class KDoc; the durable record is
     *  [EnrichmentEntity], not this table). No current caller. */
    @Query("DELETE FROM pending_enrichment WHERE songId = :songId")
    suspend fun deleteBySongId(songId: Long)

    /** Total row count — feeds a future overall-queue-size diagnostic. */
    @Query("SELECT COUNT(*) FROM pending_enrichment")
    suspend fun count(): Int

    /**
     * Live query over every `pending_enrichment` row.
     *
     * **The candidate-source read primitive the review queue consumes.**
     * Every other method here is `suspend`, one-shot; this is the reactive read:
     * [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentReviewRepository]
     * combines it with [com.voxmachinaaudio.player.data.db.SongDao.allSongsForRediscovery]'s
     * own live song Flow to build the queue's [com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow]
     * list (terminal-stage rows classify to a [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdict];
     * mid-pipeline rows render as a resolving/skeleton row).
     *
     * The review queue built on this Flow renders its honest empty state when
     * the table is empty, never a fabricated placeholder row.
     *
     * One `List` per emission: [pendingPage] pages drained in `songId` order ([drainKeyset]) and
     * re-read on every committed change to the table ([pendingChangeTicker]), so no statement's
     * cursor refills and a list assembled across a write converges on the next emission.
     */
    fun observeAll(): Flow<List<PendingEnrichmentEntity>> =
        tickerDrain(pendingChangeTicker()) {
            drainKeyset(SONGS_PAGE_SIZE, { it.songId }, ::pendingPage)
        }

    /**
     * One bounded page of [observeAll]: the rows after [afterId] in `songId` order. A row is 24
     * columns (384 B) plus the fingerprint (the Chromaprint string of a decode capped at 120 s,
     * about 2.7 KB) and about 0.4 KB of other text, about 3.5 KB; 200 rows is 0.7 MB.
     */
    @Query("SELECT * FROM pending_enrichment WHERE songId > :afterId ORDER BY songId LIMIT :limit")
    suspend fun pendingPage(afterId: Long, limit: Int): List<PendingEnrichmentEntity>

    /**
     * Change ticker for [observeAll]: re-runs on every committed change to `pending_enrichment`
     * (Room's invalidation tracker, no equality dedupe, UPDATE-only writes included), so each
     * emission is a cue to re-read the list, not a value. Never add `distinctUntilChanged`.
     */
    @Query("SELECT COUNT(*) FROM pending_enrichment")
    fun pendingChangeTicker(): Flow<Long>

    /**
     * **Submittable-candidate work-list.**
     *
     * Submittable = **fully fingerprinted ∧ queried ∧ no-match**, no more and no
     * less (no identity floor): `stage = 'FAILED'` (queried, not
     * merely fingerprinted — Room's canonical enum-name-as-TEXT column mapping,
     * [com.voxmachinaaudio.player.data.db.AppDatabase]'s own MIGRATION_30_31
     * KDoc: "`stage` TEXT NOT NULL, Room's canonical enum-name mapping" —
     * literal restated here rather than spliced — a Room `@Query` annotation
     * argument must be a compile-time constant expression and an enum's `.name`
     * is a runtime property, so `stage` cannot be spliced the way `failureReason`
     * below (a genuine `const val`) is; same restate-the-enum idiom
     * [FingerprintCandidateDao]'s own KDoc documents) AND `failureReason` equals
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH]
     * (the ONE `FAILED` cohort that reached AcoustID and got a genuine,
     * deterministic no-match — not any other terminal-failure reason
     * (malformed-request/not-found/orphaned-song/missing-fingerprint), which
     * never reached a stable verdict at all; an operational failure
     * never advances a row to `FAILED`) AND `fingerprint IS
     * NOT NULL`. **No metadata floor** —
     * `songs.title`/`artist`/`album` are projected for the caller's own
     * attestation-dialog display and optional submission fields, never
     * filtered on; a bare
     * fingerprint+duration row with generic/placeholder tags is still
     * submittable — the user warrants
     * their own contribution under their own key, this DAO vets nothing.
     *
     * **Excluded-folder exclusion — the EXACT `NOT EXISTS` SQL shape
     * [FingerprintCandidateDao.fingerprintCandidates] already established**,
     * reapplied here rather than re-derived: this table carries no
     * `canonicalLocation` of its own (class KDoc — disposable queue
     * bookkeeping), so the exclusion is only expressible by joining `songs`
     * (which this query already does for its metadata projection) and
     * re-running the same `SUBSTR(canonicalLocation || '/', 1, LENGTH+1) =
     * (folderPath || '/')` prefix comparison against
     * `excluded_fingerprint_folders`. A song admitted to the pipeline BEFORE
     * its folder was excluded (or one fingerprinted under a stale grant) is
     * therefore still correctly excluded from THIS query even though its
     * `pending_enrichment` row already exists — the exclusion is evaluated at
     * submit-candidate-read time, not admission time.
     *
     * **`INNER JOIN`, not `LEFT JOIN`** — a `pending_enrichment` row whose
     * `songs` counterpart no longer exists (the song was removed from the
     * library; a re-key moves the row with the song,
     * [com.voxmachinaaudio.player.data.db.SongDao.carryPendingEnrichment]) has
     * no duration/metadata to submit and no
     * `canonicalLocation` to scope-check; it is correctly absent from this
     * candidate set (this DAO's other queries never delete on song removal —
     * see [deleteBySongId] — so a genuinely orphaned
     * row is expected to exist and is silently skipped here, not surfaced as
     * an error).
     *
     * **Callers.**
     * [com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionRepository]
     * is this method's production caller (via its own
     * `loadSubmittableCandidates`/`submit`), reached from
     * [com.voxmachinaaudio.player.MainActivity]'s `acoustIdSubmissionVm`
     * factory.
     *
     * **This IS the "Unsubmitted" predicate.** Three conditions beyond the base
     * shape:
     * 1. `AND pe.submittedAtMs IS NULL` — a row [PendingEnrichmentDao.recordSubmissionAck]
     *    has already durably committed no longer reappears here, so the list
     *    honestly drains as the worker sends.
     * 2. **No read cap** — the list is read in bounded pages ([submittableFingerprintCandidatesPage]),
     *    every page drained, so libraries with more than 500
     *    no-match tracks stay fully reachable.
     *    `CHUNK_SIZE`/`POLL_BATCH_SIZE` govern REQUEST shape,
     *    ([com.voxmachinaaudio.player.data.enrichment.submission.ContributionPass]),
     *    never reachability of this read.
     * 3. **`AND pe.attestedAtMs IS NULL`.**
     *    A row the listener has ALREADY confirmed in the attestation dialog
     *    (`attestedAtMs` set) is enqueued to the worker but has not
     *    necessarily been ACKED yet (`submittedAtMs` still null for the
     *    seconds-to-minutes the worker takes to actually drain it) — without
     *    this clause the Unsubmitted list kept showing a just-queued row
     *    even as the "Queued — the Engine will contribute these in the
     *    background" toast implied it had left the pool, inviting a
     *    redundant re-tap of Contribute on the SAME row. Unsubmitted =
     *    submittable ∧ `submittedAtMs IS NULL` ∧ `attestedAtMs IS NULL` — a
     *    row leaves the Unsubmitted pool at ATTESTATION, not at send.
     */
    @Query(
        "SELECT pe.songId AS songId, pe.fingerprint AS fingerprint, " +
            "MAX(CAST(songs.durationMs / 1000 AS INTEGER), 1) AS durationSeconds, " +
            "songs.title AS title, songs.artist AS artist, songs.album AS album, " +
            "songs.albumArtUri AS albumArtUri " +
            "FROM pending_enrichment AS pe " +
            "INNER JOIN songs ON songs.id = pe.songId " +
            "WHERE pe.stage = 'FAILED' " +
            "AND pe.failureReason = '${EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH}' " +
            "AND pe.fingerprint IS NOT NULL " +
            "AND pe.submittedAtMs IS NULL " +
            "AND pe.attestedAtMs IS NULL " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM excluded_fingerprint_folders e WHERE " +
            "SUBSTR(songs.canonicalLocation || '/', 1, LENGTH(e.folderPath) + 1) = (e.folderPath || '/')" +
            ") " +
            "AND pe.songId > :afterId ORDER BY pe.songId LIMIT :limit"
    )
    suspend fun submittableFingerprintCandidatesPage(afterId: Long, limit: Int): List<SubmittableFingerprintCandidate>

    /**
     * Every submittable candidate, in `songId` order, read as [submittableFingerprintCandidatesPage]
     * pages ([drainKeyset]). A row is the Chromaprint string (about 2.7 KB) plus about 0.5 KB of
     * text, about 3.3 KB; 200 rows is 0.66 MB.
     */
    suspend fun submittableFingerprintCandidates(): List<SubmittableFingerprintCandidate> =
        drainKeyset(SONGS_PAGE_SIZE, { it.songId }, ::submittableFingerprintCandidatesPage)

    /** [Flow] mirror of [submittableFingerprintCandidates] — the "Unsubmitted"
     *  tab's own reactive read. SAME predicate as
     *  [submittableFingerprintCandidates] — one WHERE shape, two access forms,
     *  including the `attestedAtMs IS NULL` clause (see
     *  that method's own KDoc point 3). One `List` per emission, re-read on every
     *  committed change to any of the three tables the predicate reads
     *  ([unsubmittedCandidatesTicker]). */
    fun observeUnsubmittedCandidates(): Flow<List<SubmittableFingerprintCandidate>> =
        tickerDrain(unsubmittedCandidatesTicker()) { submittableFingerprintCandidates() }

    /**
     * Change ticker for [observeUnsubmittedCandidates]: reads the same three tables as the
     * candidate predicate (`pending_enrichment`, `songs`, `excluded_fingerprint_folders`), so it
     * emits once per committed change to any of them, as the former single list query did. A cue
     * to re-read, not a value. Never add `distinctUntilChanged`.
     */
    @Query(
        "SELECT (SELECT COUNT(*) FROM excluded_fingerprint_folders) + COUNT(*) " +
            "FROM pending_enrichment AS pe INNER JOIN songs ON songs.id = pe.songId"
    )
    fun unsubmittedCandidatesTicker(): Flow<Long>

    /**
     * **Attestation write.**
     *
     * Set-based `UPDATE ... WHERE songId IN (:songIds)`, transactionally
     * atomic per SQLite's own per-statement guarantee (same "one statement,
     * no `@Transaction` needed" posture [recordTerminalFailureAndAdvance]'s
     * own KDoc lineage establishes) — every row named in [songIds] that is
     * ELIGIBLE is stamped in the SAME commit, never a partial subset from a
     * crash mid-loop.
     *
     * **Guarded — mirrors the exact [submittableFingerprintCandidates]
     * predicate PLUS `submittedAtMs IS NULL`**, so this method can never:
     * (a) re-attest a row that has ALREADY been sent (write-once on
     * [PendingEnrichmentEntity.attestedAtMs] in practice — a `submittedAtMs`-set
     * row is permanently excluded from ever being re-stamped here), or
     * (b) attest a row that is not (or no longer) genuinely submittable — a
     * caller passing a stale `songId` list (the same mid-flight-shrink risk
     * [com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionRepository]'s
     * own class KDoc documents for `submit`) silently attests only the
     * subset still eligible; songIds outside that subset are silently
     * no-opped, never erroring.
     */
    @Query(
        "UPDATE pending_enrichment SET attestedAtMs = :attestedAtMs " +
            "WHERE songId IN (:songIds) " +
            "AND submittedAtMs IS NULL " +
            "AND stage = 'FAILED' " +
            "AND failureReason = '${EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH}' " +
            "AND fingerprint IS NOT NULL"
    )
    suspend fun recordAttested(songIds: List<Long>, attestedAtMs: Long)

    /**
     * [ContributionPass][com.voxmachinaaudio.player.data.enrichment.submission.ContributionPass]
     * Phase A's own per-ack atomic commit — persists [submissionId] +
     * [submissionStatus] + [submittedAtMs] together, mirroring
     * [recordRecordingMbidAndAdvance]'s "write the field(s) and the terminal
     * marker together so a crash between the two can never strand a row"
     * shape. Called ONCE per acked songId
     * within a drained chunk — the caller resolves `songId` from the ack's
     * `index` against that SAME chunk's own ordered candidate list (mirrors [com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionRepository]'s
     * own "index -> songId" join discipline, never a stored/older ordering).
     */
    @Query(
        "UPDATE pending_enrichment SET submissionId = :submissionId, " +
            "submissionStatus = :submissionStatus, submittedAtMs = :submittedAtMs " +
            "WHERE songId = :songId"
    )
    suspend fun recordSubmissionAck(songId: Long, submissionId: String?, submissionStatus: String, submittedAtMs: Long)

    /** Phase B's own resolve write — advances [submissionStatus] alone (e.g.
     *  `pending -> imported`) once `/v2/submission_status` resolves it. Never
     *  touches [submissionId]/[submittedAtMs] — those are write-once, set only
     *  by [recordSubmissionAck]. */
    @Query("UPDATE pending_enrichment SET submissionStatus = :submissionStatus WHERE songId = :songId")
    suspend fun recordSubmissionStatus(songId: Long, submissionStatus: String)

    /**
     * **Reuses [PendingEnrichmentEntity.attemptCount]/[PendingEnrichmentEntity.lastAttemptAtMs] —
     * the SAME idle columns the fetch stages' own per-stage retry bookkeeping owns —
     * rather than a new column.** Mostly-safe reuse: by the time a row reaches
     * [PendingEnrichmentDao.recordAttested] it is permanently at the
     * terminal `FAILED` stage and never re-visited by
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]
     * (which only processes MBID/RELEASE/ART-stage rows), so these columns
     * are genuinely idle for THIS row from that point forward as far as the
     * FETCH pass is concerned.
     *
     * Used for TWO distinct bounded-attempt purposes, both of which the
     * SAME [com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff]
     * constants (not its `PendingEnrichmentEntity`-typed functions — the
     * caller adapts the bound VALUES to its own row-shaped projection, see
     * [com.voxmachinaaudio.player.data.enrichment.submission.ContributionPass]'s
     * own KDoc) bound: Phase A's poison-chunk quarantine (a
     * whole-chunk `Error` bumps every un-acked row in that chunk once, so a
     * persistently-poison chunk is eventually excluded from the drain by the
     * SAME attempt ceiling — attempt-count ONLY, per [com.voxmachinaaudio.player.data.enrichment.submission.ContributionPass]'s
     * own KDoc; age is never consulted), and Phase B's own poll
     * give-up (the bounded poll — a row polled past the ceiling stays
     * `pending` honestly, never polled again).
     */
    @Query("UPDATE pending_enrichment SET attemptCount = attemptCount + 1, lastAttemptAtMs = :atMs WHERE songId = :songId")
    suspend fun recordPollAttempt(songId: Long, atMs: Long)

    /**
     * **Worker drain query.**
     * `attestedAtMs IS NOT NULL AND submittedAtMs IS NULL`, `ORDER BY songId`
     * (determinism, so a
     * killed-mid-drain worker's resume reasons about the SAME ordering the
     * interrupted run used, rather than an arbitrary SQLite row order that
     * could otherwise differ between two reads of an unindexed predicate).
     *
     * A `pending_enrichment` row whose `songs` counterpart no longer exists
     * has no duration/metadata to submit and is correctly absent
     * (`INNER JOIN`, mirrors [submittableFingerprintCandidates]'s own
     * orphan-exclusion posture) — [ContributionPass] never crashes on, nor
     * silently mis-submits, an orphaned attested row.
     *
     * Projects [PendingEnrichmentEntity.attemptCount]/[PendingEnrichmentEntity.lastAttemptAtMs]/
     * [PendingEnrichmentEntity.createdAtMs] alongside the submission payload
     * fields — [ContributionPass]'s own drain-quarantine bound
     * needs these to exclude a persistently-poison, attempt/age-ceiling-
     * exhausted row from an otherwise-eligible chunk, in the SAME read that
     * builds the submission batch (no second query).
     */
    @Query(
        "SELECT pe.songId AS songId, pe.fingerprint AS fingerprint, " +
            "MAX(CAST(songs.durationMs / 1000 AS INTEGER), 1) AS durationSeconds, " +
            "songs.title AS title, songs.artist AS artist, songs.album AS album, " +
            "pe.attemptCount AS attemptCount, pe.lastAttemptAtMs AS lastAttemptAtMs, pe.createdAtMs AS createdAtMs " +
            "FROM pending_enrichment AS pe " +
            "INNER JOIN songs ON songs.id = pe.songId " +
            "WHERE pe.attestedAtMs IS NOT NULL AND pe.submittedAtMs IS NULL " +
            "AND pe.songId > :afterId ORDER BY pe.songId LIMIT :limit"
    )
    suspend fun attestedUnsentCandidatesPage(afterId: Long, limit: Int): List<AttestedContributionCandidate>

    /**
     * Every attested-unsent candidate, in `songId` order, read as [attestedUnsentCandidatesPage]
     * pages ([drainKeyset]); about 3.3 KB a row (the fingerprint), 200 rows is 0.66 MB.
     */
    suspend fun attestedUnsentCandidates(): List<AttestedContributionCandidate> =
        drainKeyset(SONGS_PAGE_SIZE, { it.songId }, ::attestedUnsentCandidatesPage)

    /**
     * **Phase B poll query.** `submissionId IS NOT NULL AND submissionStatus
     * = 'pending'` — the resolve set (a `'sent'` or `'imported'`
     * row is already terminal and never re-enters this query).
     * [ContributionPass] filters the result by
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff]'s
     * bound on [PendingEnrichmentEntity.attemptCount]/[PendingEnrichmentEntity.lastAttemptAtMs]
     * IN CODE — not in
     * this SQL, so the bound stays defined in ONE place
     * ([com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff]'s
     * own constants) rather than duplicated into a literal-spliced WHERE
     * clause.
     */
    @Query(
        "SELECT songId, submissionId, attemptCount, lastAttemptAtMs " +
            "FROM pending_enrichment " +
            "WHERE submissionId IS NOT NULL AND submissionStatus = 'pending' " +
            "AND songId > :afterId ORDER BY songId LIMIT :limit"
    )
    suspend fun pollableSubmissionsPage(afterId: Long, limit: Int): List<PollableSubmission>

    /**
     * Every pollable submission, in `songId` order, read as [pollableSubmissionsPage] pages
     * ([drainKeyset]); 4 columns and one short text, about 0.1 KB a row, [NARROW_PAGE_SIZE] rows is
     * 0.5 MB.
     */
    suspend fun pollableSubmissions(): List<PollableSubmission> =
        drainKeyset(NARROW_PAGE_SIZE, { it.songId }, ::pollableSubmissionsPage)

    /**
     * **Submitted ledger — the reactive read.**
     * `attestedAtMs IS NOT NULL` — every COMMITTED contribution, not merely
     * every SENT one: a row is attested (durably marked)
     * the instant the listener confirms the attestation dialog, but is not
     * necessarily acked by [ContributionWorker][com.voxmachinaaudio.player.data.enrichment.submission.ContributionWorker]
     * yet (`submittedAtMs` still null). Keying on `submittedAtMs IS NOT NULL`
     * would exclude that row from BOTH tabs (already gone from Unsubmitted per
     * [observeUnsubmittedCandidates]'s own `attestedAtMs IS NULL` clause,
     * not yet admitted here), an invisible window the listener could
     * observe directly after tapping Contribute. The partition is
     * clean: Unsubmitted = `attestedAtMs IS NULL`, Submitted =
     * `attestedAtMs IS NOT NULL` — every committed row lands in exactly one
     * tab, always. The UI layer (`AcoustIdSubmissionScreen`) renders the
     * not-yet-acked subset with a "Queued" display status, derived from
     * [SubmittedContributionRow.submittedAtMs] being null — NOT from
     * [SubmittedContributionRow.submissionStatus], which stays null until
     * the worker's own ack write.
     *
     * Still deliberately **WITHOUT** the
     * [submittableFingerprintCandidates]/[attestedUnsentCandidates] folder-
     * exclusion `NOT EXISTS` clause (a sent contribution is history; a
     * contribution already attested is a historical fact, not a
     * live-scope-gated candidate — excluding it from the ledger after the
     * fact would hide the truth of what was actually committed, which is
     * exactly what a HISTORY ledger must never do).
     *
     * Ordered newest-first by `COALESCE(submittedAtMs, attestedAtMs)` — a
     * sent/resolved row sorts by its send time as before; a still-queued row
     * (no send time yet) falls back to its attest time, so it still sorts
     * among its true chronological peers instead of collapsing to the head
     * or tail of the list.
     *
     * One `List` per emission: [submittedRowsPage] pages drained in `songId` order ([drainKeyset]),
     * then sorted (stable) by that key, re-read on every committed change to either table
     * ([submittedRowsTicker]).
     */
    fun observeSubmittedRows(): Flow<List<SubmittedContributionRow>> =
        tickerDrain(submittedRowsTicker()) {
            drainKeyset(SONGS_PAGE_SIZE, { it.songId }, ::submittedRowsPage)
                .sortedByDescending { it.submittedAtMs ?: it.attestedAtMs }
        }

    /** One bounded page of [observeSubmittedRows]: the attested rows after [afterId] in `songId`
     *  order (7 columns and three short texts, about 0.3 KB a row, 200 rows is 0.06 MB). */
    @Query(
        "SELECT pe.songId AS songId, pe.submittedAtMs AS submittedAtMs, " +
            "pe.attestedAtMs AS attestedAtMs, " +
            "pe.submissionStatus AS submissionStatus, " +
            "songs.title AS title, songs.artist AS artist, songs.album AS album " +
            "FROM pending_enrichment AS pe " +
            "INNER JOIN songs ON songs.id = pe.songId " +
            "WHERE pe.attestedAtMs IS NOT NULL AND pe.songId > :afterId " +
            "ORDER BY pe.songId LIMIT :limit"
    )
    suspend fun submittedRowsPage(afterId: Long, limit: Int): List<SubmittedContributionRow>

    /** Change ticker for [observeSubmittedRows]: the same join, one emission per committed change to
     *  either table. Never add `distinctUntilChanged`. */
    @Query("SELECT COUNT(*) FROM pending_enrichment AS pe INNER JOIN songs ON songs.id = pe.songId")
    fun submittedRowsTicker(): Flow<Long>
}

/**
 * Projection for [PendingEnrichmentDao.attestedUnsentCandidates]. Carries BOTH the
 * [SubmittableFingerprintCandidate]-shaped submission payload (`songId`
 * through `album`, same fields/derivation as that class) AND the three
 * [PendingEnrichmentEntity] columns [ContributionPass][com.voxmachinaaudio.player.data.enrichment.submission.ContributionPass]'s
 * own drain-quarantine bound needs — a SEPARATE type rather than
 * reusing [SubmittableFingerprintCandidate] because that class has no room
 * for the ceiling-bound fields without growing every OTHER caller
 * (`AcoustIdSubmissionRepository`/the single-list screen) a set of
 * columns they never asked for and never populate meaningfully.
 */
data class AttestedContributionCandidate(
    val songId: Long,
    val fingerprint: String,
    val durationSeconds: Int,
    val title: String,
    val artist: String,
    val album: String,
    val attemptCount: Int,
    val lastAttemptAtMs: Long?,
    val createdAtMs: Long,
)

/**
 * Projection for [PendingEnrichmentDao.pollableSubmissions] — exactly the
 * fields [ContributionPass][com.voxmachinaaudio.player.data.enrichment.submission.ContributionPass]'s
 * Phase B needs: `songId` to write back, `submissionId` as the
 * `/v2/submission_status` GET's own `id=` parameter value, and
 * `attemptCount`/`lastAttemptAtMs` to apply the
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff] poll
 * bound in code. [submissionId] is declared non-null here even though the
 * underlying column is nullable — [PendingEnrichmentDao.pollableSubmissions]'s
 * own `WHERE submissionId IS NOT NULL` clause guarantees every projected row
 * carries one.
 */
data class PollableSubmission(
    val songId: Long,
    val submissionId: String,
    val attemptCount: Int,
    val lastAttemptAtMs: Long?,
)

/**
 * Projection for [PendingEnrichmentDao.observeSubmittedRows] — the Submitted
 * ledger's own row shape. `title`/`artist`/`album` mirror
 * [SubmittableFingerprintCandidate]'s own non-null projection (backed by
 * [com.voxmachinaaudio.player.data.db.SongEntity]'s non-null columns —
 * adds no new nullability).
 *
 * **[submittedAtMs] is nullable** — the owning query's widened `WHERE
 * pe.attestedAtMs IS NOT NULL` clause admits attested-but-not-yet-acked
 * ("queued") rows, which carry no send time yet. A `null` here is the UI
 * layer's own signal to render the "Queued" display status (derived from
 * THIS field, never from [submissionStatus] — that column stays null for a
 * queued row too, so keying the display status off it would misclassify a
 * queued row as an unrecognized/defensive-fallback status).
 *
 * [attestedAtMs] is declared non-null — the owning query's `WHERE
 * pe.attestedAtMs IS NOT NULL` clause guarantees every projected row carries
 * one; it is the row's fallback sort/date key when [submittedAtMs] is still
 * null.
 *
 * [submissionStatus] stays nullable — although [PendingEnrichmentDao.recordSubmissionAck]
 * always writes both together in practice, the column itself carries no
 * `NOT NULL` constraint (class KDoc symmetry with [PendingEnrichmentEntity.submissionStatus]'s
 * own declared nullability), so this projection does not silently assume a
 * guarantee the schema itself does not enforce.
 */
data class SubmittedContributionRow(
    val songId: Long,
    val submittedAtMs: Long?,
    val attestedAtMs: Long,
    val submissionStatus: String?,
    val title: String,
    val artist: String,
    val album: String,
)

/**
 * Projection for [PendingEnrichmentDao.submittableFingerprintCandidates] —
 * exactly the fields
 * [com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionClient.submit]
 * needs: the portable `(fingerprint, durationSeconds)` pair
 * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient.lookup]
 * already consumes (the fingerprint is portable — no
 * re-fingerprint) — `durationSeconds` is floored to ≥1 via `MAX(…, 1)` to
 * match the `coerceAtLeast(1)` the lookup path applies, so a sub-second track
 * never submits `duration=0`; plus the recording's own title/artist/album for the
 * caller's attestation-dialog display and the submission's optional
 * `track`/`artist`/`album` fields. `title`/`artist`/`album` are non-null here
 * because [com.voxmachinaaudio.player.data.db.SongEntity] declares them
 * non-null — this projection adds no new nullability, it does not imply a
 * metadata floor (the DAO query this backs applies none, per its own KDoc).
 */
data class SubmittableFingerprintCandidate(
    val songId: Long,
    val fingerprint: String,
    val durationSeconds: Int,
    val title: String,
    val artist: String,
    val album: String,
    /** The song's own resolved album-art
     *  URI (`SongEntity.albumArtUri`), so the Unsubmitted candidate row can
     *  present art · title · artist like the enrichment review-findings row.
     *  Nullable — a genuinely art-less song falls to the vinyl placeholder. */
    val albumArtUri: String? = null,
)
