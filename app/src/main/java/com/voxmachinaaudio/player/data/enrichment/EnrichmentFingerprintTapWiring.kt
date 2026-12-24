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

import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.fingerprint.ChromaprintFingerprinter
import com.voxmachinaaudio.player.data.LibrarySyncManager
import com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderDao
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.MeasureEndReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Single shared derivation point wiring the fingerprint tap into an
 * ALREADY-HAPPENING [LoudnessMeasurementDecoder.measure] call (there is no
 * second decode pass: `QueueDomainScanner.measureOne` and `BackfillPass`'s
 * `measureOneBackfillTrack` already make the `decoder.measure(...)` call the
 * tap rides).
 *
 * Both
 * [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner.measureOne]
 * and [com.voxmachinaaudio.player.data.loudness.scan.BackfillPass]'s
 * `measureOneBackfillTrack` call THIS instead of `decoder.measure(...)`
 * directly — factored so the gate-check + tap-construct + outcome-record
 * sequence is written exactly ONCE.
 *
 * **Same decode CALL SHAPE — no second decode pass.** This function does not
 * decode anything itself; it wraps the ONE [LoudnessMeasurementDecoder.measure]
 * call the caller was already going to make, injecting an optional
 * [ChromaprintFingerprinter] as `fingerprintTap` only when the local-compute
 * toggle admits it.
 * When [pendingEnrichmentDao] is null OR the admission read (below) resolves
 * to `false`, `fingerprintTap` stays `null` and the DECODE ITSELF is
 * identical to calling `decoder.measure` directly ([LoudnessMeasurementDecoder]'s
 * `fingerprintTap` parameter defaults to `null`, every tap invocation inside
 * it is exception-isolated — see that class's KDoc). **This is NOT the same
 * as "this function costs nothing per track."** [enrichmentEnabledProvider]
 * — a cached [androidx.datastore.core.DataStore] read in production
 * ([com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.readEnrichmentEnabledOnce])
 * — runs once PER TRACK on both the live queue-scan and backfill decode
 * paths, every call, toggle on or off. Cheap (an in-memory `StateFlow`-backed
 * cache after first read, not a disk hit every time), but real.
 *
 * **Fault isolation — the enrichment subsystem must NEVER be able to affect
 * the loudness scan's own success/failure bookkeeping.**
 * Two DISTINCT failure classes, two DISTINCT correct outcomes:
 * - **An enrichment-READ failure** (the [enrichmentEnabledProvider] call
 *   itself throws — e.g. a corrupted DataStore preferences file with no
 *   `corruptionHandler`) must degrade to "not admitted" and STOP THERE —
 *   never reach [LoudnessMeasurementDecoder.measure] as a propagated
 *   exception, which the caller's own `catch (e: Exception)` would
 *   otherwise fold into a false "decode failed," eventually PARKING a
 *   perfectly healthy, never-actually-attempted track
 *   ([com.voxmachinaaudio.player.data.loudness.LoudnessRetryBackoff]'s
 *   parking ceiling). See the `admitted =` try/catch below.
 * - **A genuine decode failure** (the file itself is unreadable/corrupt)
 *   must reach the caller's own failure handling UNCHANGED — that is real,
 *   correct signal the loudness ledger depends on. The only ADDITIONAL
 *   responsibility on this path: if the tap was admitted (a
 *   `pending_enrichment` row was NOT already present, so a
 *   [ChromaprintFingerprinter] tap was constructed; the row is born only at
 *   the OUTCOME, never queued up-front), the song must not go un-recorded and
 *   silently re-decode forever (the anti-livelock counterpart — see
 *   [EnrichmentFingerprintRecorder]'s own class KDoc). See the
 *   `decoder.measure` try/catch below: record FAILED, then re-throw
 *   unchanged.
 *
 * **Dormant-by-default, wired at both production call sites.**
 * [pendingEnrichmentDao] defaults to `null` and [enrichmentEnabledProvider]
 * defaults to `{ false }` — every test call site that omits them is
 * source-compatible and inert. The two production callers
 * ([com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionController]'s
 * `QueueDomainScanner` construction, and [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorker.doWork]'s
 * `BackfillPass.run` call) supply live instances — but the local-compute toggle
 * ([com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.enrichmentEnabled])
 * stays default-OFF, so the fingerprint compute itself remains dormant until
 * the listener enables it.
 *
 * **Ordering, mirrors [runAccumulationLoop]'s own synchronous contract.**
 * [LoudnessMeasurementDecoder.measure] is a blocking (non-suspend) call that
 * fully completes — including [ChromaprintFingerprinter.onEnd] finalizing
 * the native handle and populating [ChromaprintFingerprinter.fingerprint] —
 * before returning. By the time this function reads `tap.fingerprint`
 * (after `measure` returns), the tap has already reached its terminal state
 * on every exit path (normal completion, cancellation, or an exception the
 * decoder itself caught) — no race, no separate synchronization needed.
 */
internal object EnrichmentFingerprintTapWiring {
    private const val TAG = "EnrichmentFingerprintTapWiring"

    /**
         * Runs [decoder]'s existing `measure` call, optionally riding it with a
         * fingerprint tap (gated by the local-compute toggle), and records the
         * outcome via [EnrichmentFingerprintRecorder] when admitted.
         *
         * @param songId The library song id — [EnrichmentFingerprintRecorder]'s
         *   queue-row key. Distinct from whatever identity the caller derives
         *   for [uriString]/[displayName]; callers pass the SAME songId they use
         *   for their own [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity]
         *   upsert.
         * @param requestMimeType Beyond its normal role selecting a decode path,
         *   also feeds the fenced-format admission gate below, together with
         *   [requestCompressionType].
         * @param requestCompressionType Beyond its normal role selecting a decode
         *   path, also feeds the fenced-format admission gate below: together
         *   with [requestMimeType], it
         *   reuses [TagWriteBackOrchestrator]'s own predicates
         *   ([TagWriteBackOrchestrator.isFingerprintableFormat],
         *   [TagWriteBackOrchestrator.isFencedCompressionType],
         *   [TagWriteBackOrchestrator.isWavpackCompressionTypeUnknown]) so a
         *   track our tagger cannot write, or a DSD/WavPack-DSD/DST track, is
         *   never fingerprinted via this opportunistic Path B tap, matching what
         *   Path A's SQL work-list ([FingerprintCandidateDao]) already excludes.
         * @param pendingEnrichmentDao `null` (default) means "enrichment not
         *   wired at this call site" — the fingerprint tap is never constructed,
         *   `fingerprintTap` is `null`, behavior is identical to calling
         *   `decoder.measure` directly. Non-null is necessary but not
         *   sufficient — [enrichmentEnabledProvider] is still consulted
         *   (the local-compute toggle is independent of whether the DAO is
         *   wired).
         * @param enrichmentEnabledProvider One-shot read of the local-compute
         *   toggle (e.g.
         *   [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.readEnrichmentEnabledOnce]),
         *   threaded as a suspend lambda rather than a `Context` reference —
         *   mirrors this codebase's established functional-DI idiom for
         *   [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor]'s
         *   own `governorInputs`/`workerCount` suppliers. Defaults to `{ false }`
         *   — a caller that omits this parameter never admits fingerprint
         *   compute, matching [pendingEnrichmentDao]'s own inert default.
         * @param canonicalLocation The song's [com.voxmachinaaudio.player.data.db.SongEntity.canonicalLocation],
         *   used ONLY by the folder-exclusion admission check below. Defaults to
         *   `""` — combined with [excludedFingerprintFolderDao] defaulting to
         *   `null`, an omitting caller never
         *   consults the exclusion set, matching [pendingEnrichmentDao]'s own
         *   inert-by-default shape.
         * @param excludedFingerprintFolderDao The folder-scope exclusion set
         *   ([com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderDao]).
         *   [FingerprintCandidateDao]'s SQL pre-filter applies it to Path A
         *   ([EnrichmentFingerprintWorker]) only.
         *   [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner.measureOne]
         *   and
         *   [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorker]'s
         *   `measureOneBackfillTrack` (Path B — the opportunistic tap off an
         *   ALREADY-HAPPENING loudness measurement, this class's whole reason for
         *   being) call THIS function directly, bypassing that SQL filter
         *   entirely — and because [FingerprintCandidateDao.fingerprintCandidates]
         *   keys on `pending_enrichment` row absence, a track Path B queues first
         *   never even reaches Path A's filter afterward. Gating HERE — the one
         *   choke point all three production callers
         *   ([EnrichmentFingerprintWorker], [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner],
         *   [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorker]) pass
         *   through before a tap is ever constructed — closes both paths with one
         *   admission check instead of two independently-maintained ones. `null`
         *   (default) means "exclusion set not wired at this call site" — no
         *   folder check runs, matching [pendingEnrichmentDao]'s own inert
         *   default; every production caller supplies a live instance.
         * @param cancelDecoderOnCancellation `false` (default): the blocking
         *   `decoder.measure` call is made directly, exactly as before, and a cancelled
         *   caller waits for it to return. `true`: the call is made inside
         *   `suspendCancellableCoroutine` with an `invokeOnCancellation` that calls
         *   [LoudnessMeasurementDecoder.cancel] (the bridge shape of the Engine's
         *   blocking-read bridge), so cancelling the calling coroutine stops the decode at
         *   its next slice and the call ends in the caller's `CancellationException`, with
         *   nothing recorded. The decoder's own `finally` still ends the tap. Only the
         *   library-measurement arm sets it; the queue scanner and the fingerprint worker
         *   leave it off. It fires on coroutine cancellation only, never on a time bound
         *   or a governor halt.
         * @param tempoTap The tempo ride-along, passed to the decoder as it is: it takes no part in any
         *   fingerprint admission or outcome.
         */
    suspend fun measureWithOptionalFingerprintTap(
        decoder: LoudnessMeasurementDecoder,
        songId: Long,
        uriString: String,
        displayName: String,
        requestMimeType: String?,
        producerPriority: Int,
        requestCompressionType: String? = null,
        durationMs: Long = 0L,
        onProgress: (Float) -> Unit = {},
        pendingEnrichmentDao: PendingEnrichmentDao? = null,
        enrichmentEnabledProvider: suspend () -> Boolean = { false },
        canonicalLocation: String = "",
        excludedFingerprintFolderDao: ExcludedFingerprintFolderDao? = null,
        cancelDecoderOnCancellation: Boolean = false,
        tempoTap: com.voxmachinaaudio.player.data.loudness.TempoDecodeTap? = null,
    ): LoudnessMeasurementDecoder.Result? {
        val recorder = pendingEnrichmentDao?.let { EnrichmentFingerprintRecorder(it) }

        // The admission read must never leak into the
        // loudness scan's own success/failure bookkeeping (class KDoc "Fault
        // isolation"). A preference-read failure (e.g. a corrupted DataStore
        // file with no corruptionHandler) degrades to "not admitted," never
        // to a propagated exception — the caller's own catch(Exception)
        // would otherwise fold it into a false "decode failed" and
        // eventually PARK a perfectly healthy, never-attempted track.
        val admittedByToggle = try {
            recorder != null && EnrichmentFingerprintGate.isFingerprintDecodeAdmitted(enrichmentEnabledProvider())
        } catch (e: CancellationException) {
            // Structured-concurrency rule: always rethrow cancellation — a
            // Doze-evicted doWork coroutine must propagate its cancellation
            // unchanged, never be mistaken for a genuine admission-read
            // failure (see catch(Exception) below, which this shadows).
            throw e
        } catch (e: Exception) {
            VoxLog.e(
                TAG,
                "enrichmentEnabledProvider() failed for songId=$songId — degrading to NOT admitted " +
                    "(loudness scan unaffected): ${e.message}",
                e,
            )
            false
        }

        // Folder-exclusion admission gate — the single choke point closing BOTH Path A
        // (EnrichmentFingerprintWorker's SQL pre-filter) and Path B (this
        // function's two other production callers, QueueDomainScanner/
        // BackfillWorker, which never touched that SQL filter — see
        // @param excludedFingerprintFolderDao). Only consulted when
        // admittedByToggle is already true (no folder-DAO round-trip on the
        // already-not-admitted path — the common case while the toggle
        // stays default-OFF). Reuses [LibrarySyncManager.isWithinGrantedScope]'s
        // OWN trailing-slash-bounded prefix primitive (one
        // prefix-matcher, no second copy) — the excluded-folder path list
        // plays the role that predicate's `scopePrefixes` parameter normally
        // plays for the MS-leg GRANTED scope; here `true` means
        // [canonicalLocation] sits under one of them, i.e. EXCLUDED. Fails
        // CLOSED (excluded) on a DAO-read failure — the same "degrade toward
        // not touching the file" posture [admittedByToggle]'s own try/catch
        // uses, just aimed at the opposite boolean: an unreadable exclusion
        // set must never silently ADMIT a track the listener meant to
        // exclude.
        val folderExcluded = if (admittedByToggle && excludedFingerprintFolderDao != null) {
            try {
                val excludedPrefixes = excludedFingerprintFolderDao.all().map { it.folderPath }
                LibrarySyncManager.isWithinGrantedScope(canonicalLocation, excludedPrefixes)
            } catch (e: CancellationException) {
                // Structured-concurrency rule: always rethrow cancellation.
                throw e
            } catch (e: Exception) {
                VoxLog.e(
                    TAG,
                    "excludedFingerprintFolderDao.all() failed for songId=$songId — degrading to " +
                        "EXCLUDED (fail-closed on the scope boundary; loudness scan unaffected): " +
                        "${e.message}",
                    e,
                )
                true
            }
        } else {
            false
        }

        // Fenced-format admission gate.
        // This function (Path B, the opportunistic
        // loudness tap) admits exactly what Path A's SQL work-list
        // ([FingerprintCandidateDao]) admits: a MIME the tagger maps and that is
        // not a fidelity-policy format ([TagWriteBackOrchestrator.isFingerprintableFormat];
        // a null MIME is not admitted), and neither compressionType guard
        // [TagWriteBackOrchestrator]'s `writeBack()` applies refuses it. Never a
        // locally-restated MIME/compressionType set. All three are
        // load-bearing: [TagWriteBackOrchestrator.isFingerprintableFormat] refuses
        // every MIME the tagger cannot write, and DSD under its own `dsf`/`dff`
        // MIME; [TagWriteBackOrchestrator.isFencedCompressionType]
        // catches WavPack-DSD by its `WVDSD`/`DST`/`DSD` compressionType 4CC (a
        // generic WavPack container MIME cannot distinguish PCM from DSD alone);
        // [TagWriteBackOrchestrator.isWavpackCompressionTypeUnknown] — the THIRD,
        // equally load-bearing guard — refuses a WavPack-family file whose
        // `compressionType` is `null` (a stale/un-rescanned row) rather than
        // silently treating "unknown" as "safe to fingerprint." Only evaluated when
        // `admittedByToggle` is already true (mirrors [folderExcluded]'s own
        // short-circuit — no wasted work on the common not-admitted path). A pure
        // boolean over already-in-hand parameters — cannot throw, so no fault-
        // isolation try/catch is needed here (unlike the DAO-backed checks above).
        val formatFenced = admittedByToggle && (
            !TagWriteBackOrchestrator.isFingerprintableFormat(requestMimeType) ||
                TagWriteBackOrchestrator.isFencedCompressionType(requestCompressionType) ||
                TagWriteBackOrchestrator.isWavpackCompressionTypeUnknown(requestMimeType.orEmpty(), requestCompressionType)
            )

        // The row is not created here; it is born only at the OUTCOME (see
        // EnrichmentFingerprintRecorder's own class KDoc). This gate
        // admits only when `findBySongId(songId) == null`: a song that already
        // holds ANY `pending_enrichment` row (mid-pipeline, terminal, or attested)
        // never gets a tap constructed here — otherwise an unconditional
        // `recordOutcome` on a loudness ride-along decode could regress an
        // already-advanced/attested row's stage. The read is fault-isolated
        // exactly as the folder-exclusion/fenced-format checks above: on
        // failure, degrade to NOT admitted (null tap) so the decode proceeds
        // untouched and no row is mis-recorded — never fail OPEN into a
        // clobber, and never poison the loudness ledger by propagating a
        // read failure into `decoder.measure`.
        val tap = if (admittedByToggle && !folderExcluded && !formatFenced) {
            try {
                if (pendingEnrichmentDao!!.findBySongId(songId) == null) {
                    ChromaprintFingerprinter()
                } else {
                    null
                }
            } catch (e: CancellationException) {
                // Structured-concurrency rule: always rethrow cancellation.
                throw e
            } catch (e: Exception) {
                VoxLog.e(
                    TAG,
                    "findBySongId pre-tap read failed for songId=$songId — degrading to NOT admitted " +
                        "(loudness scan unaffected): ${e.message}",
                    e,
                )
                null
            }
        } else {
            null
        }
        val admitted = tap != null

        val measureNow = {
            decoder.measure(
                uriString = uriString,
                displayName = displayName,
                requestMimeType = requestMimeType,
                producerPriority = producerPriority,
                requestCompressionType = requestCompressionType,
                durationMs = durationMs,
                onProgress = onProgress,
                fingerprintTap = tap,
                tempoTap = tempoTap,
            )
        }
        val result = try {
            if (cancelDecoderOnCancellation) {
                // A caller already cancelled starts no decode at all (the tap was never started, so nothing is held).
                currentCoroutineContext().ensureActive()
                // The blocking decode runs on the caller's thread inside the bridge; cancelling the coroutine calls
                // decoder.cancel() on the cancelling thread, and the decode returns at its next slice. A cancel that
                // arrives after the decode has returned finds the decoder finished: cancel() on it is inert, and a
                // cancel that lands before the result is taken drops it. A throw inside reaches the caller unchanged
                // unless the caller was cancelled, in which case the cancellation is what it sees.
                suspendCancellableCoroutine<LoudnessMeasurementDecoder.Result?> { cont ->
                    cont.invokeOnCancellation { decoder.cancel() }
                    try {
                        cont.resume(measureNow())
                    } catch (t: Throwable) {
                        cont.resumeWithException(t)
                    }
                }
            } else {
                measureNow()
            }
        } catch (e: CancellationException) {
            // Structured-concurrency rule: always rethrow cancellation.
            throw e
        } catch (e: Exception) {
            // A GENUINE decode failure must still reach the
            // caller's own catch(Exception)/failure bookkeeping UNCHANGED
            // (real, correct signal — the file failed to decode; class KDoc
            // "Fault isolation" second bullet). On the admitted path, no row
            // exists yet at all (the row is not created up-front);
            // recordOutcome(null) below is the row's INSERT-OR-
            // UPDATE birth at FAILED (EnrichmentFingerprintRecorder's own
            // class KDoc, "Load-bearing anti-livelock") — silently re-
            // throwing without it would leave the song with no row AND no
            // recorded failure... which self-heals via fingerprintCandidates()
            // rather than stranding, but would re-decode the SAME failing
            // file every tick forever with zero backoff. Record FAILED here,
            // THEN re-throw unchanged so the loudness ledger sees exactly
            // what it would have seen with no enrichment wiring at all.
            if (admitted) {
                try {
                    recorder!!.recordOutcome(songId, null)
                } catch (recordException: CancellationException) {
                    // Structured-concurrency rule: always rethrow cancellation.
                    throw recordException
                } catch (recordException: Exception) {
                    VoxLog.e(
                        TAG,
                        "Failed to record FINGERPRINT->FAILED after a decode exception for " +
                            "songId=$songId: ${recordException.message}",
                        recordException,
                    )
                }
            }
            throw e
        }

        // A null measure that was REJECTED or CANCELLED tried nothing about the file, so it writes nothing and
        // the song stays a candidate. A STALLED null DOES record the terminal FAILED fingerprint row: the
        // enrichment fingerprint worker (EnrichmentFingerprintWorker.processOneCandidate) charges no loudness ledger and
        // its candidate query keys on "no pending_enrichment row", so without the row a stalling file would be retried
        // every tick, stranding a pool thread each time. Likewise a FAILED end, or a null whose reason was never set (a
        // test double that returns null without setting it, read as FAILED as the arms read it), records the outcome.
        val endedWithoutVerdict = result == null && when (decoder.endReason) {
            MeasureEndReason.REJECTED, MeasureEndReason.CANCELLED -> true
            else -> false
        }

        if (admitted && !endedWithoutVerdict) {
            // Defensive fault isolation beyond the two enumerated items
            // (same principle, applied to the success path): a DB write
            // failure here must never surface as a thrown exception this far
            // up — that would turn an otherwise-SUCCESSFUL loudness
            // measurement into a false decode-failure for the caller.
            try {
                recorder!!.recordOutcome(songId, tap!!.fingerprint)
            } catch (e: CancellationException) {
                // Structured-concurrency rule: always rethrow cancellation —
                // a normal system-stop (e.g. Doze eviction) mid-record must not be logged
                // here as a "Failed to record fingerprint outcome ... Job was cancelled"
                // error line. Does not change resumption (the Job stays cancelled
                // regardless) — it just avoids the misleading log and honors
                // cooperative cancellation.
                throw e
            } catch (e: Exception) {
                VoxLog.e(
                    TAG,
                    "Failed to record fingerprint outcome for songId=$songId (loudness result " +
                        "unaffected — result is still returned below): ${e.message}",
                    e,
                )
            }
        }

        return result
    }
}
