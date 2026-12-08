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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.net.Uri
import android.util.Log
import com.voxmachinaaudio.player.audio.dsd.WAVPACK_SNIFFABLE_MIMES
import com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient
import com.voxmachinaaudio.player.audio.tagworker.TaglibTagKind
import com.voxmachinaaudio.player.data.dedup.fingerprintOf
import com.voxmachinaaudio.player.data.db.SongEnrichmentGenerationDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.review.mergeAppliedJson
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao
import com.voxmachinaaudio.player.data.loudness.RemapEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Write-back orchestrator.
 *
 * Ties [TagWorkerPort] (`:tagworker`), [EnrichmentDao],
 * [LoudnessMeasurementDao], [DocumentWritePort] (the SAF temp/swap
 * primitive), [AudioPayloadWitness] (the audio-payload-equality seam), and
 * [LibraryReReadPort] (the post-swap re-read seam) into the ONE coherent,
 * crash-safe, lock-held motion — main coordinates every step; the worker
 * only ever touches one fd at a time, synchronously, per [TagWorkerClient]'s
 * own design.
 *
 * [writeBack] is constructed with REAL ports and called from production —
 * `MainActivity`'s `EnrichmentReviewViewModel` factory (`MainActivity.kt`)
 * builds a real instance and
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.performAccept]
 * dispatches through it on every accepted text-field write. This class is
 * also tested against fakes for every port.
 *
 * **Fenced-format guard.** [isFencedFormat] refuses the
 * fidelity-policy formats WAV/AIFF/DSD (by MIME; see
 * `FENCED_WRITE_MIME_TYPES`) and [isFencedCompressionType] refuses WavPack-DSD (by
 * `compressionType` — a generic WavPack
 * container MIME cannot distinguish DSD from PCM content, mirroring
 * [SongEntity]'s own `isDsd` derivation) before the lock is even acquired —
 * these formats should never reach this orchestrator in practice (an
 * upstream caller would not offer a write button for them), but the guard
 * is asserted here too, defense-in-depth.
 *
 * **Backup is IMMUTABLE once captured.**
 * Step 3 (COMMIT BACKUP) does not overwrite [EnrichmentEntity.backupTagBlob]/
 * [EnrichmentEntity.backupCapturedAtMs] on an EXISTING row — only a
 * FIRST-EVER apply (no existing row) captures the backup at all; every
 * subsequent successful write (forward-apply OR revert) updates ONLY the
 * anchor-stamp columns (fingerprint/bitDepth/sampleRate/mimeType/fileSize)
 * and preserves the backup, applied-overlay, batch, and revert-timestamp
 * columns verbatim from the existing row.
 *
 * **Why:** [EnrichmentEntity.backupTagBlob]'s own class KDoc calls it "the
 * ORIGINAL". Re-capturing the CURRENT
 * on-disk state into `backupTagBlob` on EVERY write, including a revert's
 * own restore-write, would decay
 * the backup one field at a time: revert TITLE from a multi-field-enriched
 * row → the write's own step-3 capture overwrites `backupTagBlob` with the
 * (still-enriched-on-every-OTHER-field) POST-revert state → a later revert
 * of ALBUM reads that decayed backup and "restores" ALBUM to the ENRICHED
 * value, reporting success — a fidelity-truth violation this engine exists
 * to prevent. Freezing the backup at
 * first capture makes every revert, whole or partial, present or future,
 * restore the SAME pristine original — the only value the word
 * "original" can honestly mean.
 *
 * **First-ever-apply path.** [performMotion]'s `?:` fallback
 * (no existing row) constructs a fresh [EnrichmentEntity] with the
 * freshly-captured blob as its backup — there is no PRIOR backup to
 * preserve, so "capture now" and "preserve the immutable original" are the
 * same operation on that path.
 *
 * **Field-level merge inside the lock.**
 * [WriteBackRequest.fieldMergeSpec], when non-null, tells
 * this class to compute the actual write payload itself — via
 * [TagWorkerPort.mergeTagBlobs] against the SAME step-2 capture this
 * class already takes under [writeBackLock] — instead of trusting a
 * caller-supplied [WriteBackRequest.intendedTagBlob]. This closes a
 * capture-TOCTOU window:
 * [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator]
 * capturing "current" UNLOCKED for its own merge while this class captured
 * AGAIN under its lock for the backup-commit step would be two captures,
 * a concurrent writer could slip between them, and the merge would apply
 * against a state that was already stale by the time it landed. One
 * capture, one lock, no window. See [WriteBackRequest.fieldMergeSpec]'s
 * own KDoc for the field-merge-spec shape and
 * [WriteBackOutcome.AbortedFieldMergeFailed] for the failure contract.
 */
class TagWriteBackOrchestrator(
    private val tagWorkerPort: TagWorkerPort,
    private val enrichmentDao: EnrichmentDao,
    private val loudnessMeasurementDao: LoudnessMeasurementDao,
    private val documentWritePort: DocumentWritePort,
    private val audioPayloadWitness: AudioPayloadWitness,
    private val libraryReReadPort: LibraryReReadPort,
    private val writeBackLock: WriteBackLock,
    /**
     * Durable in-flight-swap marker ledger. Recorded
     * (durably, awaited) immediately BEFORE step 6's destructive
     * [DocumentWritePort.swap] call, cleared on [DocumentWritePort.SwapOutcome.Promoted]/
     * [DocumentWritePort.SwapOutcome.OriginalUntouched] (no orphan resulted),
     * and deliberately left PENDING on
     * [DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery] — see the step-6
     * block below for the full lifecycle and why same-session recovery is
     * out of scope here.
     */
    private val pendingSwapStore: PendingSwapStorePort,
    /**
     * [rebind]'s own coupled re-anchor guard records
     * a [StrandedRebindEntry] here whenever a sibling table's occupied
     * destination forces it to skip ALL re-anchors — see [rebind]'s own
     * KDoc for the full account and [StrandedRebindStore]'s own class KDoc
     * for why this is a durable ledger, not merely a `Log.w`. Defaults to
     * [StrandedRebindStorePort.NoOp] — see that default's own KDoc.
     */
    private val strandedRebindStore: StrandedRebindStorePort = StrandedRebindStorePort.NoOp,
    /**
     * **Enrichment-generation staleness marker — the bump writer.**
     * Optional — defaults `null` so no pre-existing
     * construction site (every test in this module) is forced to thread a
     * new dependency through.
     *
     * **Contract: bumps [SongEntity.enrichmentWriteBackGeneration] on
     * the WRITE-LANDED fact, not on `rebind()`/re-read completion.** Step
     * 6's atomic swap (or the destructive half of it committing even when
     * the FULL swap does not cleanly resolve) is the actual write-landed
     * moment; steps 7/8 (post-swap re-read, `rebind()`) are downstream
     * bookkeeping that can independently fail WITHOUT undoing the write.
     * **THREE landed-adjacent outcomes, THREE call sites, each firing
     * EXACTLY ONCE off the SAME landed write — never a double-bump, since
     * each is on its own mutually-exclusive branch of the same `when`:**
     * 1. `ReReadResult.Found` → [rebind]'s own final step bumps at the
     *    resolved `finalSongId` (see that method's own KDoc) — the ordinary
     *    path.
     * 2. `ReReadResult.NotFound` → `writeBack`'s own branch bumps at
     *    [WriteBackRequest.songId] directly (no `newSongId` was ever
     *    resolved) before returning [WriteBackOutcome.WriteLandedRebindIncomplete].
     * 3. `DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery` →
     *    `writeBack`'s own swap-outcome branch bumps at [WriteBackRequest.songId]
     *    (same "no re-key resolved on this path" reasoning as #2 — this
     *    branch returns before step 7 ever runs) before returning
     *    [WriteBackOutcome.SwapOrphaned]. The ORIGINAL document is already
     *    deleted here (the orphan condition itself proves the destructive
     *    half of the swap committed), so staleness is exactly as real as
     *    outcomes #1/#2 — [SwapMarkerRecovery]'s own later promote-the-orphan
     *    pass does NOT also bump this marker (kept colocated with the ONE
     *    place that already knows the byte-write landed, per this
     *    branch's own KDoc).
     *
     * A landed write never fails to bump this marker under any of the three
     * outcomes above. Deliberately [SongEnrichmentGenerationDao] — a dedicated
     * single-method DAO, NOT [com.voxmachinaaudio.player.data.db.SongDao]
     * itself — see that DAO's own class KDoc for why (blast-radius avoidance
     * across dozens of hand-written [com.voxmachinaaudio.player.data.db.SongDao]
     * test fakes).
     */
    private val songEnrichmentGenerationDao: SongEnrichmentGenerationDao? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * **Post-write art re-bake seam.** Step 7 below
     * re-arms a landed row's art (`artResolved=0`, `embeddedArtPath=null`)
     * for EVERY caller of [writeBack], so the re-bake lives HERE, at the
     * tail of [writeBack] itself, covering every STRUCTURAL caller of
     * [writeBack] at one point, present or future — see [writeBack]'s own
     * tail call (below `performMotion`'s invocation) for the fire condition
     * and ordering guarantee (after step 7's re-arm). The structural callers
     * are [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.performAccept],
     * [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.performAccept],
     * [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator]
     * and [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator].
     * **The LIVE paths this guarantee actually exercises are the two accept VMs
     * and [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator] —
     * [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator]'s
     * own [revertTrack][com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator.revertTrack]
     * and its sibling scope methods are currently DORMANT (zero production
     * callers, per that class's own class KDoc); the structural guarantee holds for it
     * the moment it is wired to a real caller, but it is not wired today.**
     * Defaults to a no-op implementation
     * so no pre-existing construction site (every test in this module) is
     * forced to thread a new dependency through.
     */
    private val artResolvePort: ArtResolvePort = object : ArtResolvePort {
        override suspend fun resolveArtAfterWrite() {}
    },
    /**
     * Dispatcher the tag motion runs on. [writeBack] hops onto it once,
     * inside the held [writeBackLock], so no capture, write, fsync, witness,
     * swap or re-read step runs on the caller's (possibly Main) thread.
     */
    private val motionDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    /**
     * Runs the full motion for [request]. Returns once every step has
     * either completed or the motion has ABORTED per the failure contract —
     * never leaves the write-lock held past return (released in
     * [WriteBackLock.withLock]'s own `finally`, which wraps the ENTIRE
     * motion including step 7/8). The motion itself runs on
     * [motionDispatcher]; the post-write art re-bake and the return to the
     * caller happen back on the caller's context.
     */
    suspend fun writeBack(request: WriteBackRequest): WriteBackOutcome {
        // Programming-contract guard, not a runtime/user-facing failure —
        // every caller (RevertOrchestrator, FieldRevertOrchestrator,
        // any future forward-apply caller) always supplies exactly one of
        // the two; this only fires on a NEW caller's construction bug.
        //
        // **True XOR, not OR.** `require(intendedTagBlob != null || fieldMergeSpec != null)`
        // would only reject BOTH-null — it would silently ACCEPT both-non-null
        // too (step 2.5 below would then silently prefer fieldMergeSpec
        // and discard a caller-supplied intendedTagBlob without any signal
        // that happened). `(a == null) != (b == null)` is true iff exactly
        // one of the two is null — the genuine XOR.
        require((request.intendedTagBlob == null) != (request.fieldMergeSpec == null)) {
            "WriteBackRequest must supply exactly one of intendedTagBlob / fieldMergeSpec"
        }
        if (isFencedFormat(request.mimeType) ||
            isFencedCompressionType(request.compressionType) ||
            isWavpackCompressionTypeUnknown(request.mimeType, request.compressionType)
        ) {
            return WriteBackOutcome.AbortedFencedFormat
        }

        val outcome = writeBackLock.withLock(request.documentUri.toString()) {
            withContext(motionDispatcher) { performMotion(request) }
        }

        // Post-write art re-bake, at the orchestrator tail (see [artResolvePort]'s
        // own KDoc). Fires OUTSIDE the held
        // [writeBackLock] (the lock only needs to guard [performMotion]'s own
        // motion), AFTER step 7's re-arm has already run for
        // every one of these three "the file DID change" outcomes — never
        // alters [outcome] itself, this is a best-effort side effect only.
        // Same three landed-adjacent outcomes step 7 re-arms art for; a
        // thrown [CancellationException] propagates normally (this call's own
        // coroutine scope), anything else is swallowed — a display-refresh
        // hiccup must never downgrade an otherwise-successful write.
        if (outcome is WriteBackOutcome.Success ||
            outcome is WriteBackOutcome.WriteLandedRebindIncomplete ||
            outcome is WriteBackOutcome.SwapOrphaned
        ) {
            try {
                artResolvePort.resolveArtAfterWrite()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "writeBack: post-write resolveArt failed for songId=${request.songId} — display may stay stale until next sync", e)
            }
        }

        return outcome
    }

    private suspend fun performMotion(request: WriteBackRequest): WriteBackOutcome {
        // --- Step 2: CAPTURE ---
        // `currentBlob` is CURRENT on-disk state, captured under THIS
        // motion's held lock. Two independent uses read it below: step 3's
        // backup-commit (only on a first-ever apply — see the immutable-
        // backup class KDoc) and, when `request.fieldMergeSpec` is present,
        // step 2.5's field-merge (the ONE capture serving
        // BOTH purposes is exactly what closes the capture-TOCTOU window).
        val originalPfdForCapture = documentWritePort.openForRead(request.documentUri)
            ?: return WriteBackOutcome.AbortedNoBackup
        val captureOutcome = try {
            tagWorkerPort.captureCompleteTag(originalPfdForCapture)
        } catch (e: CancellationException) {
            throw e
        }
        val currentBlob = (captureOutcome as? TagWorkerClient.CaptureOutcome.Success)?.blob
            ?: return WriteBackOutcome.AbortedNoBackup

        // --- Step 2.5: FIELD MERGE ---
        // Resolves the ACTUAL write payload: a field-level revert's own
        // merge (against the SAME lock-held `currentBlob` above — see class
        // KDoc), or an ordinary caller-supplied `intendedTagBlob` verbatim.
        // A merge failure aborts here, BEFORE step 3 touches the DB and
        // BEFORE step 4 touches a file — original untouched, no Room row
        // written, honest outcome (mirrors AbortedNoBackup's own posture).
        val intendedBlob: ByteArray = if (request.fieldMergeSpec != null) {
            val mergeOutcome = tagWorkerPort.mergeTagBlobs(
                currentBlob = currentBlob,
                backupBlob = request.fieldMergeSpec.backupBlob,
                fieldCodes = request.fieldMergeSpec.fieldCodes,
            )
            (mergeOutcome as? TagWorkerClient.MergeOutcome.Success)?.blob
                ?: return WriteBackOutcome.AbortedFieldMergeFailed
        } else {
            // `writeBack`'s own entry guard already proved this non-null
            // whenever fieldMergeSpec is null.
            requireNotNull(request.intendedTagBlob)
        }

        // --- Step 3: COMMIT BACKUP — anchored to CURRENT songId ---
        // Durably persisted BEFORE the write dispatches — this upsert
        // completing IS the "backup-commit attempted" fact for this songId
        // (EnrichmentEntity class KDoc's two-phase lifecycle). It does NOT,
        // by itself, prove a NON-null backupTagBlob landed (see
        // EnrichmentEntity.backupTagBlob's own KDoc): the
        // three-way split immediately below is exactly what decides whether
        // THIS upsert captures a real backup or preserves a row that never
        // had one (a sidecar-only anchoring row taking its first-ever
        // text-tag write).
        //
        // **Backup is IMMUTABLE once captured (see class KDoc for the full
        // "why," including the sequential-partial-revert decay this
        // closes).** An EXISTING row's
        // [EnrichmentEntity.backupTagBlob]/[EnrichmentEntity.backupCapturedAtMs]
        // are DELIBERATELY left untouched below — `.copy()` updates ONLY the
        // anchor-stamp columns (fingerprint/bitDepth/sampleRate/mimeType/
        // fileSize), preserving `backupTagBlob`/`backupCapturedAtMs` AND
        // every applied-overlay/batch/revert-timestamp column verbatim. Only a
        // FIRST-EVER apply (no existing row, the `?:` branch) captures
        // `currentBlob` as the backup at all — there is no prior original to
        // preserve on that path, so "capture now" and "preserve the
        // immutable original" are the same act.
        //
        // **MERGE-onto-existing-row discipline.** Reading the
        // existing row first and `.copy()`-ing only specific columns onto it
        // — rather than constructing a fresh [EnrichmentEntity] that would
        // blind-REPLACE the whole row via `@Insert(onConflict = REPLACE)` —
        // keeps the applied-overlay/batch/revert columns (and
        // backupTagBlob/backupCapturedAtMs) from being overwritten.
        val existingRow = enrichmentDao.findBySongId(request.songId)
        // The "does a backup already exist" gate is
        // existingRow?.backupTagBlob != null, NOT
        // merely existingRow != null. A row can exist with backupTagBlob ==
        // null: a sidecar-carrier ART accept (EnrichmentReviewViewModel.
        // recordSidecarArtAppliedHistory) mints a minimal anchoring row with
        // NO text-tag backup, since a sidecar write never touches the tag.
        // If THIS song later takes its first-ever TEXT-TAG write, that row
        // already exists but still has no backup to preserve — treating it
        // like an ordinary "existing row, backup already immutable" case
        // would silently skip capturing a backup at all (a real tag write
        // landing with no backup ever committed for it). The three-way
        // split below: (a) a genuine existing backup is preserved verbatim
        // (immutable-backup discipline); (b) an existing row with
        // NO backup yet captures one now, exactly as a first-ever apply
        // would, while still preserving that row's own applied-overlay/
        // batch/revert-timestamp columns (it is not a fresh row); (c) no row
        // at all is the original first-ever-apply path.
        val backupRow = when {
            existingRow != null && existingRow.backupTagBlob != null -> existingRow.copy(
                fingerprint = fingerprintOf(request.title, request.artist, request.durationMs),
                bitDepth = request.bitDepth,
                sampleRate = request.sampleRate,
                mimeType = request.mimeType,
                fileSize = request.fileSize,
                // canonicalLocation/fileName refreshed alongside
                // the rest of the anchor stamp on EVERY backup-commit, same
                // discipline as the fingerprint/format columns immediately
                // above — see EnrichmentEntity.canonicalLocation's own KDoc
                // (captured from the pre-write songs row, never
                // re-derived post-write).
                canonicalLocation = request.canonicalLocation,
                fileName = request.fileName,
                // backupTagBlob / backupCapturedAtMs: DELIBERATELY UNCHANGED — see
                // the immutable-backup note above and the class KDoc.
            )
            existingRow != null -> existingRow.copy(
                fingerprint = fingerprintOf(request.title, request.artist, request.durationMs),
                bitDepth = request.bitDepth,
                sampleRate = request.sampleRate,
                mimeType = request.mimeType,
                fileSize = request.fileSize,
                canonicalLocation = request.canonicalLocation,
                fileName = request.fileName,
                // No prior backup existed on this row (sidecar-art-only
                // anchoring row) — capture one now, the SAME act a
                // first-ever apply performs, while keeping this row's own
                // existing applied-overlay/batch/revert-timestamp columns.
                backupTagBlob = currentBlob,
                backupCapturedAtMs = clock(),
            )
            else -> EnrichmentEntity(
                songId = request.songId,
                fingerprint = fingerprintOf(request.title, request.artist, request.durationMs),
                bitDepth = request.bitDepth,
                sampleRate = request.sampleRate,
                mimeType = request.mimeType,
                fileSize = request.fileSize,
                canonicalLocation = request.canonicalLocation,
                fileName = request.fileName,
                backupTagBlob = currentBlob,
                backupCapturedAtMs = clock(),
            )
        }
        enrichmentDao.upsert(backupRow)

        // --- Step 4: WRITE to TEMP ---
        val temp = documentWritePort.createAndCopy(
            parentDocumentUri = request.parentDocumentUri,
            originalUri = request.documentUri,
            originalDisplayName = request.displayName,
            mimeType = request.mimeType,
        ) ?: return WriteBackOutcome.AbortedWriteFailed

        // The `finally` below reaps the temp on any exit before the guarded
        // swap (abort return, throw, cancellation). A cancel inside the marker
        // record is reaped by [performMarkerGuardedSwap] itself. After
        // `swapBegun` is set, only the two outcomes that prove the original
        // intact reap explicitly: `MarkerRecordFailed` (swap never called) and
        // `OriginalUntouched` (original not deleted). Nothing is reaped once
        // the swap may have promoted the temp; the durable marker plus
        // [SwapMarkerRecovery] own that window.
        var swapBegun = false
        val documentUriKey = request.documentUri.toString()
        val marker: PendingSwapMarker
        try {
            val tempPfdForWrite = documentWritePort.openForWrite(temp.uri)
            if (tempPfdForWrite == null) return WriteBackOutcome.AbortedWriteFailed
            val writeOutcome = try {
                tagWorkerPort.writeTag(tempPfdForWrite, intendedBlob)
            } catch (e: CancellationException) {
                throw e
            }
            if (writeOutcome != TagWorkerClient.WriteOutcome.Success) {
                return WriteBackOutcome.AbortedWriteFailed
            }

            // Durability fsync via the fd-based `fsyncDocument` primitive the
            // byte-copy and sidecar-art legs also use (a raw-path reopen is
            // illegal under scoped storage). `fsync` is
            // inode-scoped, not fd/stdio-buffer-scoped, so this is correct even
            // though the bytes were written by the `:tagworker` process's
            // taglib `fclose`, not this process.
            if (!documentWritePort.fsync(temp.uri)) {
                return WriteBackOutcome.AbortedWriteFailed
            }

            // --- Step 5: WITNESS readback ---
            // Three-way verdict: Unequal (genuine
            // corruption catch) and Unavailable (witness not wired / could not
            // compute) are BOTH fail-closed — neither lets the write count — but
            // surfaced as DISTINCT outcomes so the rare genuine-corruption signal
            // never drowns in expected-stub noise once a production caller is
            // wired ahead of the FFmpeg hook landing (AudioPayloadWitness KDoc).
            when (val verdict = audioPayloadWitness.verify(request.documentUri, temp.uri)) {
                AudioPayloadWitness.Verdict.Equal -> Unit
                AudioPayloadWitness.Verdict.Unequal -> {
                    return WriteBackOutcome.AbortedWitnessFailed
                }
                AudioPayloadWitness.Verdict.Unavailable -> {
                    return WriteBackOutcome.WitnessUnavailable
                }
            }

            // --- Step 6 prelude: the marker, built before the swap flag is set ---
            marker = PendingSwapMarker(
                documentUriKey = documentUriKey,
                parentDocumentUri = request.parentDocumentUri.toString(),
                tempName = temp.displayName,
                finalDisplayName = request.displayName,
                createdAtMs = clock(),
            )
            swapBegun = true
        } finally {
            if (!swapBegun) documentWritePort.reap(temp.uri)
        }

        // --- Step 6: CRASH-ATOMIC SWAP — promote-not-reap ---
        // Durable marker recorded and AWAITED BEFORE the destructive swap
        // call — a crash in the delete-original/rename-temp window this
        // marker exists for must never find an un-persisted marker. Still
        // runs under the SAME held [writeBackLock] as the whole motion
        // — no separate lock needed for the marker itself.
        //
        // **Choreography in [performMarkerGuardedSwap].**
        // The record-before-swap / clear-after-swap
        // discipline is a SHARED
        // helper (`SwapMarkerChoreography.kt`) so the sidecar-art write
        // path ([com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort])
        // reuses the actual crash-safety GUARANTEE, not merely the bare
        // [DocumentWritePort.swap] primitive underneath it — see that file's
        // own KDoc for the full "why."
        val guardedSwap = performMarkerGuardedSwap(
            documentWritePort = documentWritePort,
            pendingSwapStore = pendingSwapStore,
            marker = marker,
            originalUri = request.documentUri,
            tempUri = temp.uri,
            finalDisplayName = request.displayName,
            logTag = TAG,
        )
        val swappedUri: Uri = when (guardedSwap) {
            MarkerGuardedSwapResult.MarkerRecordFailed -> {
                // The durable marker could not be persisted, so the destructive
                // swap was never attempted — the original is intact, so reap the
                // temp here (the `finally` no longer covers this exit), never
                // propagate uncaught to any of the
                // four callers ([com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.performAccept],
                // [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.performAccept],
                // [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator],
                // [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator] — the
                // last currently DORMANT, no production caller wired, per its own class KDoc).
                documentWritePort.reap(temp.uri)
                return WriteBackOutcome.AbortedWriteFailed
            }
            is MarkerGuardedSwapResult.SwapCompleted -> when (val swapOutcome = guardedSwap.outcome) {
                is DocumentWritePort.SwapOutcome.Promoted -> {
                    // Swap succeeded — the marker is already cleared
                    // (best-effort, inside the shared helper). A later
                    // re-read/rebind failure does not, by itself, orphan any
                    // bytes, so there is nothing left for startup recovery to
                    // do for this document regardless of how the REST of
                    // this motion concludes.
                    swapOutcome.newUri
                }
                DocumentWritePort.SwapOutcome.OriginalUntouched -> {
                    // The original was never deleted — the temp is reaped
                    // here, never becomes an orphan. The marker is already
                    // cleared (best-effort, inside the shared helper).
                    documentWritePort.reap(temp.uri)
                    return WriteBackOutcome.AbortedWriteFailed
                }
                is DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery -> {
                    // The temp genuinely IS the orphan — the marker is
                    // DELIBERATELY left pending (inside the shared helper).
                    // Same-session immediate recovery is out of scope for
                    // this path (it would introduce write-success/re-key
                    // semantic ambiguity — does THIS call report Success or
                    // SwapOrphaned if it recovered itself inline?); the
                    // durable marker plus [SwapMarkerRecovery]'s own startup
                    // pass already closes the byte-loss risk without
                    // that ambiguity.
                    //
                    // Staleness marker: THIRD landed-adjacent outcome (with
                    // `Found`/rebind() and `NotFound`/`WriteLandedRebindIncomplete`
                    // above): the ORIGINAL document is already deleted on
                    // this branch (the orphan condition itself proves the
                    // destructive half of the swap committed) — the tags a
                    // Discogs candidate matched against are genuinely gone,
                    // staleness is real. Bumps at
                    // [request]'s PRE-write `songId` — no re-key is ever
                    // resolved on this path (this `return` fires before step
                    // 7's re-read even runs), the same best-effort/
                    // no-op-if-missing justification as the NotFound
                    // branch's own bump. Deliberately NOT bumped inside
                    // [SwapMarkerRecovery]'s own later promote-the-orphan
                    // pass — kept colocated with THIS write-landed decision,
                    // the single place that already knows the byte-write
                    // committed; a later recovery pass has no independent
                    // "did this land" judgment to make, it only finishes
                    // what this branch already knows happened.
                    songEnrichmentGenerationDao?.bumpEnrichmentWriteBackGeneration(request.songId)
                    return WriteBackOutcome.SwapOrphaned(swapOutcome.tempUri)
                }
            }
        }

        // --- Step 7: RE-READ + RE-KEY ---
        val newSongId = when (val reRead = libraryReReadPort.reReadAfterSwap(swappedUri)) {
            is LibraryReReadPort.ReReadResult.Found -> reRead.newSongId
            LibraryReReadPort.ReReadResult.NotFound -> {
                // Staleness marker. The atomic swap at step 6 ALREADY
                // landed the new tag bytes on disk by this point (`swappedUri`
                // is only ever reached via `SwapOutcome.Promoted` above) — the
                // write-landed fact this marker exists to record is already
                // true here, independent of whether THIS re-read/rebind
                // resolves. Bumping ONLY inside `rebind()` (below) would miss this
                // exact branch: a landed write whose post-swap MediaStore
                // re-read comes back empty never reaches `rebind()` at all,
                // so `enrichmentWriteBackGeneration` would never move and
                // `findStaleTerminalRows` would silently miss a real tag change.
                // Bumps at [request]'s PRE-write
                // `songId` — the only id known at this point (no `newSongId`
                // resolved); the DAO's own no-op-if-missing contract makes
                // this a safe best-effort against a row that has, by this
                // exact failure mode, gone temporarily unfindable by re-read.
                songEnrichmentGenerationDao?.bumpEnrichmentWriteBackGeneration(request.songId)
                return WriteBackOutcome.WriteLandedRebindIncomplete(request.songId)
            }
        }

        // --- Step 8: REBIND ---
        val finalSongId = rebind(request, newSongId)
        return WriteBackOutcome.Success(finalSongId, newSongId)
    }

    /**
     * Step 8: re-anchors the backup row AND the `loudness_measurements`
     * row to the ACTUAL observed post-re-read `songId`, then records what
     * actually landed via a second [EnrichmentDao.upsert] populating
     * [EnrichmentEntity.appliedFieldsJson]/[EnrichmentEntity.appliedProvenanceJson]/
     * [EnrichmentEntity.appliedAtMs]/[EnrichmentEntity.batchId] (a stamp of
     * [WriteBackRequest.batchId] — see that field's own KDoc). Returns the id the row ends up living
     * at (usually [newSongId]; [request]'s pre-write id only if the COUPLED
     * collision guard below skipped both re-anchors — see [EnrichmentDao.reanchorGuarded]).
     *
     * **Coupled re-anchor.** [EnrichmentDao.reanchorGuarded]
     * and [LoudnessMeasurementDao.remapOne] are NOT fired as two INDEPENDENT
     * collision-guarded operations against two different tables — if one
     * table's destination happened to be occupied while the sibling's was
     * free, the backup and loudness rows for the SAME song would end up anchored
     * at DIFFERENT `songId`s after one "same motion." Instead
     * BOTH destinations are pre-checked before committing EITHER re-anchor: if either is
     * occupied, BOTH are skipped (both rows stay at [WriteBackRequest.songId],
     * still revert-reachable there); only when both destinations are free are
     * both re-anchors attempted. [LoudnessMeasurementDao.remapOne]'s own
     * boolean return is honored — a residual,
     * narrow TOCTOU window between this pre-check and the actual commits
     * below (a DIFFERENT document's motion claiming the same destination
     * `songId` in that gap) is logged loudly if it is ever hit, rather than
     * silently treated as success; closing it fully would need a single
     * transaction spanning both tables, which this method does not introduce
     * (no schema/cross-DAO-transaction change — kept to the existing
     * per-table guarded primitives).
     *
     * **No sidecar leg.** `sidecar_art_backup` is keyed by the
     * sidecar's own stable folder location (`treeAuthority`, `parentDocId`,
     * `backupFileName`), never by `songId` — see [SidecarArtBackupEntity]'s
     * own class KDoc. A path-keyed table has nothing to re-anchor on a
     * `songId` churn: the row is found again by folder location regardless
     * of which `songId` this motion observes post-re-read, so the coupling
     * this method's own class KDoc otherwise cares about does not apply to
     * it.
     */
    private suspend fun rebind(request: WriteBackRequest, newSongId: Long): Long {
        val finalSongId: Long
        if (request.songId != newSongId) {
            val enrichmentDestinationFree = enrichmentDao.findBySongId(newSongId) == null
            val loudnessAtOld = loudnessMeasurementDao.findBySongId(request.songId)
            val loudnessDestinationFree = loudnessMeasurementDao.findBySongId(newSongId) == null

            // The OUTER gate only
            // needs the loudness destination free when there is a loudness
            // row at the OLD id to actually move. Requiring it unconditionally
            // would let an UNRELATED stale loudness row occupying
            // newSongId for a song that was never LUFS-scanned (loudnessAtOld
            // == null) strand the enrichment/backup row at the stale pre-write
            // id — it has nothing to do with THIS song's coupling.
            if (enrichmentDestinationFree &&
                (loudnessAtOld == null || loudnessDestinationFree)
            ) {
                val enrichmentMoved = enrichmentDao.reanchorGuarded(request.songId, newSongId)
                // Loudness overlay: a title/artist write
                // changes the fingerprint+fileSize, orphaning the loudness
                // anchor — its own fileSize-only tier does NOT save it, so
                // this same motion re-anchors it too (never a separate,
                // later pass). Nothing to move if there was no loudness row
                // at the old id at all — that case is genuinely EXEMPT
                // from the outer gate, not merely defaulted to
                // `true` here; this branch's own default stays as the
                // matching inner-logic mirror of that exemption.
                val loudnessMoved = if (loudnessAtOld != null) {
                    loudnessMeasurementDao.remapOne(
                        RemapEntry(oldSongId = request.songId, newSongId = newSongId, refreshFileSize = null),
                    )
                } else {
                    true
                }
                if (!enrichmentMoved || !loudnessMoved) {
                    Log.e(
                        TAG,
                        "rebind: residual TOCTOU divergence for songId ${request.songId} -> $newSongId " +
                            "(enrichmentMoved=$enrichmentMoved loudnessMoved=$loudnessMoved) — a concurrent " +
                            "motion claimed a destination between the pre-check and this commit",
                    )
                }
                finalSongId = if (enrichmentMoved) newSongId else request.songId
            } else {
                val reason = "sibling-table destination collision at songId $newSongId " +
                    "(enrichmentFree=$enrichmentDestinationFree loudnessFree=$loudnessDestinationFree)"
                Log.w(TAG, "rebind: $reason — skipping ALL re-anchors, staying at ${request.songId}")
                // A log line alone would leave this song's backup row
                // logically unreachable-by-current-id though the blob itself
                // is intact. Durably
                // recording the stranded mapping here — BEFORE this method
                // returns — is what makes a future reconciliation pass/
                // revert-UI surface able to FIND this row again, rather than
                // relying on a listener (or a future engineer) reading
                // logcat at the exact right moment. See [StrandedRebindStore]'s
                // own class KDoc for the "not itself a reconciliation UI"
                // scope boundary. Guarded the same shape as
                // [SwapMarkerChoreography.performMarkerGuardedSwap]'s own
                // `pendingSwapStore.record()` call: the durable byte-write
                // already succeeded by this point, so a DataStore `IOException`
                // here must never escalate past a logged warning — it would
                // otherwise crash or leave this row permanently `InFlight`.
                try {
                    strandedRebindStore.record(
                        StrandedRebindEntry(
                            staleSongId = request.songId,
                            intendedSongId = newSongId,
                            reason = reason,
                            recordedAtMs = clock(),
                        ),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.e(
                        TAG,
                        "rebind: strandedRebindStore.record() threw for songId ${request.songId} -> " +
                            "$newSongId -- swallowing, the durable byte-write already succeeded",
                        e,
                    )
                }
                finalSongId = request.songId
            }
        } else {
            finalSongId = newSongId
        }

        val current = enrichmentDao.findBySongId(finalSongId)
        if (current != null) {
            // See [WriteBackRequest.mergeAppliedJsonOntoCurrent]'s own KDoc. `false` (every
            // revert path — [RevertOrchestrator]/[FieldRevertOrchestrator])
            // keeps the ORIGINAL wholesale-replace exactly: those callers
            // already computed `request.appliedFieldsJson` as the FULL,
            // FINAL intended state (often null, or a PRUNED shrink) — a
            // merge onto `current` would silently UN-PRUNE a key the revert
            // exists to remove. `true` (the two accept paths,
            // [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.performAccept]/
            // [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.performAccept])
            // re-merges the caller's already-computed
            // `request.appliedFieldsJson`/`appliedProvenanceJson` ONE MORE
            // TIME, here, INSIDE the lock, onto the FRESHLY-read `current`
            // row — closing the race where a second, near-simultaneous
            // writer's own PRE-LOCK merge never saw a first writer's
            // just-landed field.
            val nextFieldsJson: String?
            val nextProvenanceJson: String?
            if (request.mergeAppliedJsonOntoCurrent) {
                nextFieldsJson = mergeAppliedJson(current.appliedFieldsJson, request.appliedFieldsJson)
                nextProvenanceJson = mergeAppliedJson(current.appliedProvenanceJson, request.appliedProvenanceJson)
            } else {
                nextFieldsJson = request.appliedFieldsJson
                nextProvenanceJson = request.appliedProvenanceJson
            }
            enrichmentDao.upsert(
                current.copy(
                    appliedFieldsJson = nextFieldsJson,
                    appliedProvenanceJson = nextProvenanceJson,
                    appliedAtMs = clock(),
                    // Stamp; see WriteBackRequest.batchId KDoc; null for single-track applies and every revert-write.
                    batchId = request.batchId,
                ),
            )
        }

        // Staleness marker: the `ReReadResult.Found` path's OWN
        // bump call (the NotFound and orphan siblings live in
        // `writeBack` itself, ahead of this method; see the constructor
        // `songEnrichmentGenerationDao` KDoc). Fires HERE — the LAST
        // step of the motion, after finalSongId is fully resolved — so a
        // re-key mid-motion bumps the generation at the id the row actually
        // landed at, never the stale pre-write id. Deliberately
        // unconditional on whether an EnrichmentEntity row existed above
        // (`current != null`): this marker's own contract (SongEntity KDoc)
        // is "an enrichment-apply write landed", which is true for THIS
        // motion regardless of that branch. `songEnrichmentGenerationDao`
        // defaults null (constructor KDoc) — a no-op for every pre-existing
        // construction site until a real instance is threaded through.
        songEnrichmentGenerationDao?.bumpEnrichmentWriteBackGeneration(finalSongId)
        return finalSongId
    }

    companion object {
        private const val TAG = "TagWriteBackOrchestrator"

        /**
         * Fenced-format guard's own definition of the non-writable MIME set
         * (no other canonical "writable formats" set exists in the engine). WAV/AIFF/DSD are never writable, by
         * fidelity policy: these MIME types are refused unconditionally, by
         * write-back, field revert and full revert alike. This set holds the
         * policy formats only. A MIME our tagger cannot write is refused
         * before write-back, by `EnrichmentApplyEncoder` (no
         * [com.voxmachinaaudio.player.audio.tagworker.TaglibTagKind]
         * mapping), so it does not need to be listed here.
         *
         * **The fingerprint fence is a separate predicate,
         * [isFingerprintableFormat].** It admits only a MIME the tagger maps
         * ([com.voxmachinaaudio.player.audio.tagworker.TaglibTagKind.KIND_BY_MIME_TYPE])
         * that is not in this set; every other MIME, null and "" included, is
         * not fingerprinted.
         * The admitted MIMEs are restated in SQL once, in
         * [com.voxmachinaaudio.player.data.enrichment.WRITABLE_FORMAT_FENCE_SQL],
         * which the fingerprint and Discogs admission queries and the Discogs
         * withdrawal all use; a change to the tagger's table or to this set
         * changes that one list.
         *
         * **MIME-only — not sufficient alone.** [isFencedFormat] catches DSD carried under its OWN
         * `dsf`/`dff` MIMEs via [SongEntity.DSD_MIME_TYPES]. It does NOT
         * catch WavPack-DSD, which carries the GENERIC WavPack container
         * MIME (`audio/x-wavpack`) — indistinguishable from a WavPack-PCM
         * file by MIME alone. [isFencedCompressionType] is the SECOND,
         * MANDATORY half of the fence for that cohort; [writeBack] checks
         * BOTH, never just this one.
         */
        private val FENCED_WRITE_MIME_TYPES: Set<String> = SongEntity.DSD_MIME_TYPES + setOf(
            "audio/wav", "audio/x-wav", "audio/vnd.wave",
            "audio/aiff", "audio/x-aiff",
        )

        internal fun isFencedFormat(mimeType: String): Boolean =
            mimeType.lowercase() in FENCED_WRITE_MIME_TYPES

        /**
         * The fingerprint fence, by MIME: true iff the lowercased [mimeType]
         * is a key of
         * [com.voxmachinaaudio.player.audio.tagworker.TaglibTagKind.KIND_BY_MIME_TYPE]
         * and not in `FENCED_WRITE_MIME_TYPES`. Null and "" are not admitted.
         * A row our tagger cannot write could never have a match saved, so it
         * is not decoded for a fingerprint.
         *
         * MIME only: callers also apply [isFencedCompressionType] and
         * [isWavpackCompressionTypeUnknown], as [writeBack] does.
         * [com.voxmachinaaudio.player.data.enrichment.WRITABLE_FORMAT_FENCE_SQL]
         * restates the admitted MIMEs in SQL.
         */
        internal fun isFingerprintableFormat(mimeType: String?): Boolean {
            val lower = mimeType?.lowercase() ?: return false
            return lower in TaglibTagKind.KIND_BY_MIME_TYPE && lower !in FENCED_WRITE_MIME_TYPES
        }

        /**
         * The WavPack-DSD half of the fence. Mirrors
         * [SongEntity]'s own `isDsd` derivation, which requires
         * `compressionType` in [SongEntity.DSD_COMPRESSION_TYPES] as the
         * discriminator a generic container MIME cannot supply — checked
         * against that SAME canonical set (never a locally-redefined copy;
         * [SongEntity.DSD_COMPRESSION_TYPES] is `internal`, module-visible,
         * imported directly here).
         *
         * **`.trimEnd()`.**
         * [SongEntity.toSong]'s own `isDsd` derivation trims the 4CC before
         * membership (`isDsdByMimeOrCompression`, trailing spaces); this fence
         * trims any trailing whitespace, erring toward fencing — a stored
         * 4CC can legitimately carry trailing whitespace (the raw on-disk
         * chunk convention several of this codebase's own DSD ingest sites
         * document). A RAW, un-trimmed check would let a
         * `compressionType` of `"WVDSD "` (trailing space) read as DSD to
         * [SongEntity.isDsd] (refusing to PLAY it as anything but DSD) while
         * silently reading as non-fenced HERE, letting a genuine WavPack-DSD
         * file reach the taglib write path. `.trimEnd()` closes that
         * divergence. The
         * fence is deliberately WIDER than the union's `trimEnd(' ')`: it
         * also fences a 4CC with a trailing tab or newline, which the
         * union reads as non-DSD. On the parser's printable-ASCII 4CC the
         * two agree; where they could differ, the fence errs toward
         * refusing the write.
         */
        internal fun isFencedCompressionType(compressionType: String?): Boolean =
            compressionType != null && compressionType.trimEnd() in SongEntity.DSD_COMPRESSION_TYPES

        /**
         * **The THIRD half of the fence — an UNKNOWN
         * `compressionType` on a WavPack-family MIME is refused, not
         * silently treated as PCM.**
         *
         * [isFencedCompressionType] only fires when [SongEntity.compressionType]
         * is POSITIVELY populated with a DSD 4CC — a `null` compressionType
         * (a stale row from before this column existed, an incomplete
         * fingerprint/rescan pass, or any other gap in the pipeline that
         * populates it) reads as "not fenced" there, which is only SAFE if
         * `null` genuinely means "known PCM." It does not: `null` means
         * "unknown." A `.wv` file whose true on-disk content is DSD, but
         * whose DB row never got `compressionType` populated, would
         * silently pass BOTH [isFencedFormat] (generic WavPack MIME, not a
         * `dsf`/`dff` MIME) and [isFencedCompressionType]
         * (`null !in` any set) and reach taglib's write path — corrupting a
         * WavPack-DSD file by writing PCM-shaped tag structures into it.
         *
         * This closes that gap at the DB-trust layer: for [mimeType] in
         * [WAVPACK_SNIFFABLE_MIMES] (`audio/x-wavpack` / `audio/wavpack` —
         * the SAME canonical WavPack-MIME set
         * [com.voxmachinaaudio.player.audio.dsd.DsdHeaderProbe]'s own
         * magic-byte sniff dispatches on, reused rather than
         * locally-redefined), a `null` [compressionType] is treated as
         * "cannot prove this is safe to write" and refused — fail-closed,
         * (when unsure, fail closed). A genuine PCM WavPack file whose row is
         * merely missing `compressionType` is a real, if rare, false
         * positive this trades for: it is refused permanently. It is outside
         * both queues (the fingerprint and Discogs admission queries apply
         * the same fence) and is never written. The cost is bounded, unlike
         * the alternative (silently corrupting an irreplaceable DSD file).
         *
         * **Deliberately NOT a real on-disk header probe.** A byte-level
         * WavPack-DSD detector already exists in this codebase
         * ([com.voxmachinaaudio.player.audio.wavpack.WavpackHeaderProbe.parseFromStream]),
         * but wiring it HERE would turn this cheap, synchronous,
         * pre-lock guard into an I/O-bound one (opening and reading the
         * file's own header on every write dispatch, before the write-lock
         * is even acquired) — a larger, riskier restructure. The DB-trust boundary this method
         * closes (refuse on unknown, never guess) is the correct-sized fix
         * for "a stale/null DB row bypassing the fence"; a real header
         * probe remains available as a STRONGER future fix if a null-
         * `compressionType`-on-WavPack cohort ever proves field-material.
         */
        internal fun isWavpackCompressionTypeUnknown(mimeType: String, compressionType: String?): Boolean =
            mimeType.lowercase() in WAVPACK_SNIFFABLE_MIMES && compressionType == null
    }
}
