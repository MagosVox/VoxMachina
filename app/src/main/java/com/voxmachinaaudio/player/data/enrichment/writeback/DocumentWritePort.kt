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
import android.os.ParcelFileDescriptor

/**
 * Port abstracting the SAF temp/copy/swap file mechanics.
 *
 * Exists so [TagWriteBackOrchestrator] is unit-testable without a real
 * `content://` provider (Robolectric does not simulate third-party
 * [android.provider.DocumentsProvider] behavior). [SafDocumentWritePort] is
 * the sole production implementation, backed by
 * [android.provider.DocumentsContract]; test fakes implement this same
 * interface against an in-memory or real-`java.io.File`-backed model.
 */
interface DocumentWritePort {

    data class TempDocument(val uri: Uri, val displayName: String)

    sealed class SwapOutcome {
        /** The swap completed: [newUri] is the promoted document's identity
         *  (provider-dependent — may or may not equal the pre-swap original
         *  URI; the caller's step 7 re-read resolves the ACTUAL identity,
         *  never an assumption here). */
        data class Promoted(val newUri: Uri) : SwapOutcome()

        /** The original could not be cleared to make way for the promote —
         *  the original is UNTOUCHED, the temp is still present at whatever
         *  URI the caller holds. Safe to reap and abort cleanly. */
        data object OriginalUntouched : SwapOutcome()

        /** The original WAS removed but promoting the temp into its place
         *  failed (even after an in-process retry) — the orphan state
         *  the recovery contract exists for. [tempUri] is now the SOLE
         *  SURVIVOR and MUST NEVER be reaped; a caller reaching this outcome
         *  in the SAME session should treat it exactly as it would treat a
         *  post-crash [recoverOrphanedTemps] promote (the temp names the
         *  living file), and if it cannot resolve that immediately, must
         *  leave the temp in place for the next [recoverOrphanedTemps] pass
         *  — reaping it here would be a data-loss bug. */
        data class OrphanedNeedsRecovery(val tempUri: Uri) : SwapOutcome()
    }

    data class RecoveryReport(val promoted: List<Uri>, val reaped: List<Uri>)

    /**
     * Tri-state result of [documentNamed]. A two-state (`Uri?`) shape would
     * conflate two genuinely
     * different facts under one `null`: "the listing succeeded and found no
     * such child" (confirmed absent — safe to treat as resolved) and "the
     * listing itself could not be performed at all" (permission not yet
     * re-granted at cold boot, provider hiccup, SD not yet remounted —
     * UNDETERMINED, NOT evidence of absence). [SwapMarkerRecovery.recoverOne]
     * clearing a marker on a merely-UNDETERMINED result would risk the exact
     * permanent-loss bug this whole design exists to close: a transient
     * listing failure during recovery could clear a marker whose temp is
     * STILL genuinely on disk, and the orphan would then never be recovered.
     */
    sealed class DocumentLookupResult {
        /** The listing succeeded and a child named exactly the queried
         *  `displayName` was found. */
        data class Present(val uri: Uri) : DocumentLookupResult()

        /** The listing succeeded and NO child named exactly the queried
         *  `displayName` was found — the honest, confirmed-absent boundary
         *  (a genuinely deleted/unmounted directory that lists cleanly as
         *  empty falls here too; see [SwapMarkerRecovery]'s own "Scope
         *  boundary" note — that remains the correct, unrecoverable case,
         *  not a defect). */
        data object Absent : DocumentLookupResult()

        /** The listing itself could not be performed (an exception, a
         *  revoked permission, a provider that is temporarily gone) — this
         *  is NOT evidence the queried document is absent, merely that this
         *  ONE query could not determine either way. */
        data object Undetermined : DocumentLookupResult()
    }

    /**
     * Creates a temp document alongside [originalUri] (in [parentDocumentUri])
     * named per [SafDocumentWritePort.TEMP_SUFFIX], and copies [originalUri]'s
     * full byte content into it. Returns `null` on any failure (parent
     * resolution, creation, or copy) — the caller ABORTS the motion on
     * `null` (on any non-Success outcome → ABORT, reap the
     * temp, original untouched, honest skip).
     */
    suspend fun createAndCopy(
        parentDocumentUri: Uri,
        originalUri: Uri,
        originalDisplayName: String,
        mimeType: String,
    ): TempDocument?

    /**
     * Creates a document named [displayName] in [parentDocumentUri] and
     * writes [bytes] into it verbatim — the genuinely-new primitive
     * [createAndCopy] does not cover (that method's whole contract is
     * COPYING an existing document's bytes; this one writes FRESH bytes
     * that exist nowhere else). This is the sidecar-art (`folder.jpg`-family)
     * write surface.
     *
     * Two production shapes share this one primitive:
     *  - **FILL** (no pre-existing sidecar): [displayName] is the FINAL
     *    target name directly — nothing is at risk of being lost, so no
     *    temp/swap is needed at all; [SidecarArtWritePort.writeFill] calls
     *    this and is done.
     *  - **CONFLICT** (replacing a detected existing sidecar): [displayName]
     *    is a TEMP name (the detected filename + [SafDocumentWritePort.TEMP_SUFFIX]);
     *    the caller then promotes it over the existing sidecar via [swap] —
     *    see [SidecarArtWritePort] and the shared marker choreography in
     *    `SwapMarkerChoreography.kt` for why that promotion MUST carry the
     *    same durable-marker guarantee [createAndCopy]/[swap] give
     *    the tag-write path.
     *
     * Same failure/verification discipline as [createAndCopy]: verifies the
     * provider's ACTUAL returned display name matches [displayName] (a
     * silent auto-disambiguation is treated as an abort, the mismatched
     * document reaped, never left as an unrecoverable orphan), and a
     * write-failure after creation also reaps the just-created document.
     * Returns `null` on ANY failure (creation, name mismatch, or the byte
     * write itself) — the caller ABORTS on `null`, mirroring [createAndCopy]'s
     * own contract.
     */
    suspend fun createAndWrite(
        parentDocumentUri: Uri,
        displayName: String,
        mimeType: String,
        bytes: ByteArray,
    ): Uri?

    /** Opens [uri] read-only. Caller owns the returned [ParcelFileDescriptor]
     *  exactly per [com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient]'s
     *  own discipline: it is handed to a `TagWorkerPort` call that closes it
     *  unconditionally; this method never retains a copy past return. */
    fun openForRead(uri: Uri): ParcelFileDescriptor?

    /** Opens [uri] read-write — same custody discipline as [openForRead]. */
    fun openForWrite(uri: Uri): ParcelFileDescriptor?

    /** Deletes [tempUri]. Best-effort; a failure here leaves an orphan temp
     *  for a LATER [recoverOrphanedTemps] pass to reap again — idempotent
     *  (reap-of-an-already-gone-temp is a no-op `false`, never an error the
     *  caller must handle specially). */
    fun reap(tempUri: Uri): Boolean

    /**
     * Forces [uri]'s just-written bytes to stable storage BEFORE the
     * destructive [swap] can ever be reached. Fail-closed: returns
     * `false` on a genuine I/O failure, and the caller must reap the temp
     * and abort rather than let an unsynced write reach [swap].
     */
    fun fsync(uri: Uri): Boolean

    /**
     * Crash-atomic promote-not-reap swap: removes the
     * document at [originalUri] and promotes [tempUri] into its place under
     * [finalDisplayName]. **The original's own bytes are never opened for
     * write by this method — it is never truncated**, only ever removed
     * wholesale once the fully-written, fully-witnessed temp is ready to
     * take its place. See [SwapOutcome] for the three ways this can resolve
     * and how each maps onto the recovery contract.
     */
    fun swap(originalUri: Uri, tempUri: Uri, finalDisplayName: String): SwapOutcome

    /**
     * Startup recovery enumeration. For each parent directory in
     * [parentDocumentUris], lists its direct children, and for every child
     * whose name carries the temp marker: if a sibling exists at the
     * marker-stripped name, the ORIGINAL is present and the temp is REAPED
     * (safe, duplicate/incomplete leftover); if no such sibling exists, the
     * ORIGINAL is absent and the temp is the sole survivor — PROMOTED, never
     * reaped.
     *
     * **Scope note.** This
     * method operates over an EXPLICIT list of parent directories the
     * caller supplies — it does not itself walk the whole library tree
     * (that would duplicate [com.voxmachinaaudio.player.data.SafFilesystemScanner]'s
     * own recursive walker; do not invent a parallel scanner). Deciding
     * WHICH parent directories to pass at real app startup (every known
     * library root, recursively enumerated) is the caller's responsibility.
     *
     * **Ordering.** This MUST run "on startup BEFORE any enrichment write
     * resumes" — i.e. before
     * [TagWriteBackOrchestrator.writeBack] is ever invoked again after a
     * process restart, so a crash-orphaned temp from a PRIOR run is always
     * resolved before a NEW motion could touch the same document. The real
     * startup call site must enforce that ordering (e.g. gate app-startup
     * library access on this method's completion); this KDoc does not.
     */
    suspend fun recoverOrphanedTemps(parentDocumentUris: List<Uri>): RecoveryReport

    /**
     * Direct single-name existence check: does [parentDocumentUri] currently
     * have a direct child named exactly [displayName]? Narrow,
     * single-directory, single-level — same discipline as
     * [recoverOrphanedTemps]'s own parent-scoped listing, NOT a recursive
     * scan.
     *
     * **Durable-marker resolved/unresolved signal.** [SwapMarkerRecovery]
     * uses this AFTER a [recoverOrphanedTemps] pass to decide whether a given
     * [PendingSwapMarker] is now safe to [PendingSwapStore.clear]: if
     * [documentNamed] for that marker's `tempName` returns [DocumentLookupResult.Present],
     * the temp is STILL the sole survivor (the promote-rename failed even
     * inside [recoverOrphanedTemps]'s own retry) and the marker MUST stay
     * pending for the next startup; [DocumentLookupResult.Absent] — the
     * listing genuinely succeeded and found nothing at that name (promoted,
     * reaped, or the document/directory no longer exists at all) — means
     * there is nothing left at that name to lose, so the marker is safe to
     * clear. [recoverOrphanedTemps]'s own [RecoveryReport] does not expose a
     * per-temp resolved signal (it batches an entire directory's worth of
     * temps in one pass), so this is a deliberately separate, minimal query
     * rather than a change to that report's shape.
     *
     * **Tri-state, not `Uri?`.** A `Uri?`
     * shape would conflate "confirmed absent" with "the listing
     * itself failed" under one `null` — see [DocumentLookupResult]'s own
     * KDoc for why that conflation risks exactly the permanent-loss bug
     * this whole design exists to close. [DocumentLookupResult.Undetermined]
     * is the third state a caller MUST treat as "keep the marker pending,"
     * never as "safe to clear."
     */
    suspend fun documentNamed(parentDocumentUri: Uri, displayName: String): DocumentLookupResult
}
