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
import com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient
import com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge

/**
 * Per-file ART carrier decision. The carrier is per FILE, and witnessed for
 * FREE.
 *
 * **NOT a classifier, NOT a probe of a new shape.** This makes no
 * cross-file/album guess.
 * [detect] reuses the EXACT SAME primitive [TagWriteBackOrchestrator] step 2
 * already calls before every write — [TagWorkerPort.captureCompleteTag] —
 * then reads the embedded-picture-presence signal that capture's own bytes
 * already carry ([TaglibNativeBridge.blobHasEmbeddedPicture], a pure
 * in-memory blob walk, no second file touch, no new native mechanism).
 *
 * **One physical capture does not serve both the routing decision AND the
 * write's own step-2 capture.** Achieving that would require restructuring
 * [TagWriteBackOrchestrator.writeBack] into a two-phase
 * capture-then-decide-then-write API (or threading a pre-captured blob
 * through [WriteBackRequest]) — surgery to a class documented
 * elsewhere as "sealed", and out of proportion to this class's scope. This
 * class instead performs its OWN read-only
 * capture call, via the SAME [TagWorkerPort]/[DocumentWritePort] primitives,
 * **only when [EnrichmentField.ART][com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField.ART]
 * is among the accepted fields** (never on an ordinary text-only accept —
 * zero extra native/IPC cost on the common path). This is a second CALL to
 * the existing capture primitive, not a second, NEW probing mechanism.
 *
 * **TOCTOU window against the actual write — bounded, documented, and
 * CLOSED at the one caller that could ever race it.**
 * [EnrichmentReviewViewModel.dispatchAccept] refuses a second concurrent
 * accept dispatch for the SAME `songId` while one is already
 * [com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState.InFlight]
 * (a synchronous, in-process single-flight check — see that method's own
 * KDoc for the full account, including why widening
 * [WriteBackLock]'s own scope around both calls was considered and
 * rejected as unsafe/deadlocking). That closes the window for the ONE
 * production caller this class has today. The window described below
 * remains architecturally real for any FUTURE caller that does not route
 * through [EnrichmentReviewViewModel]'s own single-flight guard.
 *
 * [detect] captures OUTSIDE [WriteBackLock] (this class holds
 * no lock reference at all); [TagWriteBackOrchestrator.writeBack]'s own
 * step 2 re-captures the SAME document INSIDE [WriteBackLock] moments
 * later, for its own, independent purpose (backup-commit / field-merge).
 * Between those two captures, a concurrent write against the SAME document
 * could change whether it carries embedded art, making [detect]'s routing
 * decision stale by the time the write actually lands (e.g. injecting art
 * into a file [detect] observed as art-less, now already carrying it, or
 * vice versa).
 *
 * **Why this is not closed by simply widening the caller's lock scope.**
 * The architecturally clean fix is
 * to derive the carrier from [TagWriteBackOrchestrator]'s OWN
 * lock-held step-2 capture (return the picture-presence signal in
 * [WriteBackOutcome]) so routing and write share one atomic snapshot. That
 * requires [TagWriteBackOrchestrator.writeBack] to become a genuine
 * two-phase capture-THEN-decide-THEN-write entry point — the SAME
 * restructure named and declined above. A NARROWER
 * attempt — having [EnrichmentReviewViewModel.performAccept] acquire
 * [WriteBackLock.shared] itself around BOTH [detect] and the subsequent
 * `writeBackOrchestrator.writeBack(request)` call for the SAME document —
 * is actively UNSAFE with the current lock, not merely incomplete:
 * [WriteBackLock.withLock] wraps a plain [kotlinx.coroutines.sync.Mutex],
 * which [WriteBackLock]'s own KDoc documents as "Not reentrant for the
 * same coroutine re-acquiring the same key in the same call stack" — and
 * `writeBack` itself immediately re-acquires that SAME per-document key.
 * Nesting the caller's own acquire around it would deadlock every accept
 * dispatch that reaches the write, not fix the race.
 *
 * **Bound of the window, as it stands.** The gap is exactly the time
 * between one [detect] call (one read-only capture) and one subsequent
 * `writeBack` dispatch for the SAME document — normally sub-millisecond to
 * low-millisecond, no I/O-bound waiting in between on the ordinary path.
 * It is reachable ONLY by a genuinely concurrent SECOND write against the
 * exact same SAF document landing in that narrow gap; no production caller
 * in this codebase today dispatches two concurrent accepts for the SAME
 * song (the review UI's own accept dispatch is per-song, one in flight at
 * a time — [EnrichmentReviewViewModel.dispatchAccept]'s own `_rowStates`
 * bookkeeping does not itself prevent a caller from firing twice, but no
 * shipped UI surface does). A second PROCESS or device writing the same
 * document concurrently is already outside [WriteBackLock]'s own stated
 * contract ("no cross-process... durability... needed", that class's
 * KDoc). Flagged here for whichever future change
 * gives [TagWriteBackOrchestrator] the two-phase entry point this note
 * describes.
 */
class ArtCarrierDetector(
    private val documentWritePort: DocumentWritePort,
    private val tagWorkerPort: TagWorkerPort,
) {
    /** [detect]'s outcome — which write surface [documentUri] should route ART through. */
    sealed class ArtCarrier {
    /** The file already carries ≥1 embedded picture — write the fetched
         *  art INTO the same tag write ("embedded = same write"). */
        data object Embedded : ArtCarrier()

    /** The file carries NO embedded picture. The CALLER (not this
         *  detector — `EnrichmentReviewViewModel.performAccept`'s own
         *  routing predicate) composes a second
         *  signal, whether an existing sidecar is already present, to decide
         *  the actual write surface: no existing sidecar → embed the art
         *  into the tag instead (never fabricate a `folder.jpg`); an
         *  existing sidecar → replace it in place at its detected name
         *  ([SidecarArtWritePort]). This detector's own contract stays
         *  binary (embedded picture or not) — it never widens to know about
         *  sidecars. */
        data object Sidecar : ArtCarrier()

        /** The capture itself could not be performed (unopenable document,
         *  worker crash/timeout/transport failure, unrecognized/fenced
         *  format) — the caller cannot make an honest carrier decision and
         *  must fail the ART leg cleanly/retryably rather than guess. */
        data object CaptureFailed : ArtCarrier()
    }

    suspend fun detect(documentUri: Uri): ArtCarrier {
        val blob = captureBlob(documentUri) ?: return ArtCarrier.CaptureFailed
        return if (TaglibNativeBridge.blobHasEmbeddedPicture(blob)) {
            ArtCarrier.Embedded
        } else {
            ArtCarrier.Sidecar
        }
    }

    /**
     * The bare capture primitive [detect] itself calls — also reused by the
     * accept flow's own art-write readback witness (a POST-write
     * re-capture of the JUST-SWAPPED document, to extract the landed picture
     * via [TaglibNativeBridge.extractFirstEmbeddedPicture] and dimension-
     * compare it against the fetched original). `null` on any capture
     * failure (unopenable document, worker crash/timeout/transport failure,
     * unrecognized/fenced format).
     */
    suspend fun captureBlob(documentUri: Uri): ByteArray? {
        val pfd = documentWritePort.openForRead(documentUri) ?: return null
        val outcome = tagWorkerPort.captureCompleteTag(pfd)
        return (outcome as? TagWorkerClient.CaptureOutcome.Success)?.blob
    }
}
