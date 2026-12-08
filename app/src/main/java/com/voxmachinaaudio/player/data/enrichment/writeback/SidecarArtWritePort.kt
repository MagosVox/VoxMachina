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
import android.util.Log
import com.voxmachinaaudio.player.data.saf.SafTreeUriParsing
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Outcome of [SidecarArtWritePort.writeFill] / [SidecarArtWritePort.writeConflict].
 */
sealed class SidecarWriteOutcome {
    /** A brand-new sidecar document was created and written — no swap, no
     *  marker, no backup (a FILL's revert is just deleting this document). */
    data class FillSuccess(val newUri: Uri) : SidecarWriteOutcome()

    /** An existing sidecar was replaced (consented conflict) —
     *  [newUri] is the promoted document's identity. */
    data class ReplaceSuccess(val newUri: Uri) : SidecarWriteOutcome()

    /** [DocumentWritePort.createAndWrite] failed (creation, name mismatch,
     *  or the byte write itself) — nothing was left behind; the caller's
     *  target document was never touched. */
    data object AbortedCreateOrWriteFailed : SidecarWriteOutcome()

    /**
     * [writeFill]'s own lock-held pre-check
     * ([DocumentWritePort.documentNamed]) found the target [displayName]
     * ALREADY present — either a genuinely concurrent second FILL for the
     * SAME folder won the race first, or a sidecar the caller's own
     * [SidecarArtLocator] pass simply missed (a stale/racy read of the same
     * folder). Either way, this call did NOT write — the target document is
     * whatever the pre-check found, UNTOUCHED by this call, never
     * overwritten and never disambiguated into an orphaned `folder (1).jpg`
     * sibling. Distinct from [AbortedCreateOrWriteFailed] because nothing
     * here actually FAILED to write — the honest story is "someone else's
     * bytes (or a pre-existing sidecar) are already there," not "the write
     * attempt itself broke."
     */
    data object AbortedTargetAlreadyExists : SidecarWriteOutcome()

    /**
     * [writeFill]'s lock-held
     * pre-check could not determine whether [displayName] already exists
     * ([DocumentWritePort.DocumentLookupResult.Undetermined] — a listing
     * failure, not a confirmed-absent result). Refusing here (rather than
     * proceeding on an unproven "probably absent") is the same fail-closed
     * posture [SwapMarkerRecovery] already applies to the identical
     * tri-state result for marker clearing — see
     * [DocumentWritePort.DocumentLookupResult.Undetermined]'s own KDoc for
     * why "could not determine" must never be treated as "confirmed safe."
     */
    data object AbortedTargetExistenceUndetermined : SidecarWriteOutcome()

    /** A CONFLICT motion could not read the existing sidecar's current bytes
     *  to capture the first-ever backup — the replace is REFUSED (same
     *  posture as the tag-write path: no backup means the write is
     *  FORBIDDEN): the existing sidecar is
     *  never overwritten without a durably-committed original to revert to. */
    data object AbortedBackupCaptureFailed : SidecarWriteOutcome()

    /** The original could not be cleared to make way for the promote, OR the
     *  durable swap marker could not be recorded — the original sidecar is
     *  UNTOUCHED, safe. Mirrors [DocumentWritePort.SwapOutcome.OriginalUntouched]
     *  / [MarkerGuardedSwapResult.MarkerRecordFailed]. */
    data object AbortedSwapFailed : SidecarWriteOutcome()

    /** The original WAS removed but promoting the temp failed — [tempUri] is
     *  now the SOLE SURVIVOR and MUST NEVER be reaped; the durable marker is
     *  deliberately left pending for [SwapMarkerRecovery]'s own startup pass
     *  — same contract as [DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery]. */
    data class SwapOrphaned(val tempUri: Uri) : SidecarWriteOutcome()
}

/** Outcome of [SidecarArtWritePort.revert]. */
sealed class SidecarRevertOutcome {
    /** The backup bytes were written back; [newUri] is the restored
     *  document's identity. */
    data class Success(val newUri: Uri) : SidecarRevertOutcome()

    /** No [SidecarArtBackupEntity] row exists for this folder location —
     *  either it was never a CONFLICT-replace (a FILL has nothing to
     *  revert; the caller should offer "delete the sidecar we created"
     *  instead), or revert was attempted twice with no intervening replace. */
    data object NoBackupAvailable : SidecarRevertOutcome()

    /** The restore-write itself failed — see [SidecarWriteOutcome] siblings
     *  for the specific reason ([revert] maps them onto this narrower shape). */
    data object AbortedWriteFailed : SidecarRevertOutcome()

    /** Same orphan contract as [SidecarWriteOutcome.SwapOrphaned]. */
    data class SwapOrphaned(val tempUri: Uri) : SidecarRevertOutcome()
}

/**
 * Sidecar art (`folder.jpg`/`cover.png`/etc.) write + backup + revert
 * mechanism.
 *
 * **Scope.** This class is the mechanism to write a `folder.jpg` sidecar and
 * back one up — NOT the accept-path wiring, NOT the per-file
 * embedded-vs-sidecar carrier decision. `MainActivity`'s
 * `EnrichmentReviewViewModel` factory (`MainActivity.kt`) constructs a real
 * instance and
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.performAccept]
 * dispatches the SIDECAR-carrier ART leg through it on every accepted art
 * write that carrier detection routes to a sidecar. This class is also
 * tested against fakes for every port.
 *
 * **Two shapes:**
 *  - **FILL** ([writeFill]) — no existing sidecar. [DocumentWritePort.createAndWrite]
 *    creates the document directly at its FINAL name; nothing is at risk of
 *    being lost, so there is no temp, no swap, no marker, and no backup — a
 *    FILL's revert is simply deleting the document this method created.
 *  - **CONFLICT** ([writeConflict]) — an existing sidecar is detected
 *    (only reachable via the caller's own explicit consent to
 *    overwrite). Writes the NEW bytes to a TEMP document via
 *    [DocumentWritePort.createAndWrite], then promotes it over the existing
 *    sidecar via the SAME [performMarkerGuardedSwap] durable-marker
 *    choreography [TagWriteBackOrchestrator] uses for tag writes —
 *    crash-safety is NOT inherited by reusing `swap()`. REPLACES at the
 *    DETECTED filename
 *    always — never a blind `folder.jpg` write when e.g. `cover.png` is
 *    what's actually there (the caller supplies [writeConflict]'s own
 *    `existingSidecarDisplayName` parameter from its OWN detection, e.g.
 *    [com.voxmachinaaudio.player.data.FolderArtFinder]).
 *
 * **Backup is CONFLICT-only and immutable-once-captured, keyed by folder
 * location.** [writeConflict]
 * captures the CURRENT on-disk sidecar bytes into [SidecarArtBackupDao] ONLY
 * on the first-ever conflict-replace for a given `(treeAuthority,
 * parentDocId, backupFileName)` folder location (no existing backup row) —
 * mirroring [TagWriteBackOrchestrator]'s own immutable-backup
 * discipline for the identical "a rolling
 * snapshot would decay the true original" reason. `(treeAuthority,
 * parentDocId)` is derived from the already-supplied [parentDocumentUri]
 * (`Uri.authority` + [SafTreeUriParsing.extractDocumentId]) — the SAME
 * coordinate pair this port already locks writes on, promoted here from a
 * lock key to the backup table's own identity, so a `songId` re-key can
 * never orphan the backup.
 * A capture failure REFUSES the replace entirely
 * ([SidecarWriteOutcome.AbortedBackupCaptureFailed]) — never overwrite an
 * existing sidecar without a durably-committed original to fall back to.
 *
 * **[revert] reuses [writeConflict] directly, not a parallel code path.**
 * A revert IS a conflict-replace whose "new bytes" happen to be the backed-up
 * originals — [writeConflict]'s own immutable-backup guard (only capture on
 * a first-ever conflict) is exactly correct here too: the backup row already
 * exists (that is WHY revert is possible), so the guard naturally skips
 * re-capturing and the restore-write proceeds unchanged.
 */
class SidecarArtWritePort(
    private val documentWritePort: DocumentWritePort,
    private val sidecarArtBackupDao: SidecarArtBackupDao,
    private val writeBackLock: WriteBackLock,
    private val pendingSwapStore: PendingSwapStorePort,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Dispatcher every sidecar write motion (fill, conflict-replace, fill delete) runs on: one hop, inside the held lock where one is taken. */
    private val motionDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    /**
     * FILL: no existing sidecar. Creates a brand-new document named
     * [displayName] (the caller's chosen convention — e.g. `"folder.jpg"`)
     * in [parentDocumentUri] and writes [bytes] into it. No swap, no
     * marker, no backup — nothing PRE-EXISTING is at risk.
     *
     * **Lock + existence pre-check.** Without the lock and pre-check, two genuinely concurrent FILL calls for the SAME
     * [parentDocumentUri]/[displayName] (e.g. two accepts racing on
     * siblings in the same album folder, both concluding "no sidecar yet"
     * from their own, independently-stale [SidecarArtLocator] read) would
     * BOTH call [DocumentWritePort.createAndWrite] for the identical name —
     * the SAF provider disambiguates the loser to `folder (1).jpg` (a
     * SILENT, ORPHANED sidecar the read-side locator convention never looks
     * for again, and with no [SidecarArtBackupEntity] row to make it
     * revert-reachable). Runs under [writeBackLock], keyed on
     * `"$parentDocumentUri/$displayName"` (the SAME per-target-identity
     * locking discipline [writeConflict] applies to an EXISTING document's
     * URI — here there is no existing URI yet, so the intended target's own
     * parent+name IS the identity being guarded), and re-checks
     * [DocumentWritePort.documentNamed] for that EXACT name INSIDE the
     * lock immediately before creating — the one point in time that
     * matters, never the caller's own earlier (unlocked, potentially
     * stale) [SidecarArtLocator] read. A confirmed-present result means a
     * concurrent motion already won ([SidecarWriteOutcome.AbortedTargetAlreadyExists] —
     * a clean no-op, not an orphan, not a silent overwrite); an
     * [DocumentWritePort.DocumentLookupResult.Undetermined] result fails
     * closed too ([SidecarWriteOutcome.AbortedTargetExistenceUndetermined])
     * rather than proceed on an unproven "probably absent."
     */
    suspend fun writeFill(
        parentDocumentUri: Uri,
        displayName: String,
        mimeType: String,
        bytes: ByteArray,
    ): SidecarWriteOutcome = writeBackLock.withLock("$parentDocumentUri/$displayName") {
        withContext(motionDispatcher) {
            when (val lookup = documentWritePort.documentNamed(parentDocumentUri, displayName)) {
                is DocumentWritePort.DocumentLookupResult.Present -> {
                    Log.w(TAG, "writeFill: target already exists at $parentDocumentUri/$displayName (lost a concurrent FILL race, or a stale locator read) — no-op, not overwriting")
                    SidecarWriteOutcome.AbortedTargetAlreadyExists
                }
                DocumentWritePort.DocumentLookupResult.Undetermined -> {
                    Log.e(TAG, "writeFill: could not determine whether $parentDocumentUri/$displayName already exists — failing closed, refusing to guess")
                    SidecarWriteOutcome.AbortedTargetExistenceUndetermined
                }
                DocumentWritePort.DocumentLookupResult.Absent -> {
                    val newUri = documentWritePort.createAndWrite(parentDocumentUri, displayName, mimeType, bytes)
                        ?: return@withContext SidecarWriteOutcome.AbortedCreateOrWriteFailed
                    SidecarWriteOutcome.FillSuccess(newUri)
                }
            }
        }
    }

    /**
     * CONFLICT: replaces the DETECTED existing sidecar at
     * [existingSidecarUri]/[existingSidecarDisplayName] with [newBytes].
     * [parentDocumentUri]'s own `(treeAuthority, parentDocId)` coordinates —
     * paired with [existingSidecarDisplayName] — key the
     * immutable-once-captured backup row (see class KDoc). Runs under [writeBackLock] keyed on
     * [existingSidecarUri] — the SAME per-document-URI lock discipline
     * [TagWriteBackOrchestrator] uses, so a concurrent motion against the
     * SAME sidecar document (a second sidecar write, or a future
     * library-sync prune consulting [WriteBackLock.isLocked]) can never
     * race this one. The motion runs on [motionDispatcher].
     */
    suspend fun writeConflict(
        parentDocumentUri: Uri,
        existingSidecarUri: Uri,
        existingSidecarDisplayName: String,
        mimeType: String,
        newBytes: ByteArray,
    ): SidecarWriteOutcome = writeBackLock.withLock(existingSidecarUri.toString()) {
        withContext(motionDispatcher) {
            performConflictMotion(parentDocumentUri, existingSidecarUri, existingSidecarDisplayName, mimeType, newBytes)
        }
    }

    /**
     * Deletes a FILL sidecar this port created — [writeFill] never captures a backup (nothing pre-existing
     * was at risk), so there is nothing to restore; deleting the document is
     * the entire, honest revert story for that case. Best-effort — mirrors
     * [DocumentWritePort.reap]'s own idempotent contract (deleting an
     * already-gone document is a harmless `false`, never an error the caller
     * must handle specially).
     */
    suspend fun deleteFill(uri: Uri): Boolean = withContext(motionDispatcher) { documentWritePort.reap(uri) }

    /**
     * Restores the backed-up sidecar bytes for [currentSidecarDisplayName]
     * in [parentDocumentUri]'s own folder over [currentSidecarUri] — see
     * class KDoc for why this is a plain [writeConflict] call, not a
     * separate code path. [NoBackupAvailable][SidecarRevertOutcome.NoBackupAvailable]
     * if no [SidecarArtBackupEntity] row exists (never a silent no-op that
     * looks like success). [currentSidecarDisplayName] is the CURRENTLY
     * on-disk sidecar's own detected name (the caller's own
     * [SidecarArtLocator] result) — since a conflict-replace promotes to the
     * SAME name it replaced, this is the identical name the
     * original backup was captured under.
     */
    suspend fun revert(
        parentDocumentUri: Uri,
        currentSidecarUri: Uri,
        currentSidecarDisplayName: String,
        mimeType: String,
    ): SidecarRevertOutcome {
        val (treeAuthority, parentDocId) = folderKeyOf(parentDocumentUri) ?: run {
            Log.e(TAG, "revert: could not derive (treeAuthority, parentDocId) from parentDocumentUri=$parentDocumentUri — failing closed")
            return SidecarRevertOutcome.AbortedWriteFailed
        }
        val backup = sidecarArtBackupDao.findByFolderKey(treeAuthority, parentDocId, currentSidecarDisplayName)
            ?: return SidecarRevertOutcome.NoBackupAvailable

        val outcome = writeConflict(
            parentDocumentUri = parentDocumentUri,
            existingSidecarUri = currentSidecarUri,
            existingSidecarDisplayName = currentSidecarDisplayName,
            mimeType = mimeType,
            newBytes = backup.backupArtBytes,
        )
        // FillSuccess is unreachable — writeConflict never returns it. The
        // remaining Aborted* cases (create/write failed, backup capture
        // failed, swap failed) all collapse to the one honest "the
        // restore-write itself failed" outcome — see class KDoc.
        return when (outcome) {
            is SidecarWriteOutcome.ReplaceSuccess -> SidecarRevertOutcome.Success(outcome.newUri)
            is SidecarWriteOutcome.SwapOrphaned -> SidecarRevertOutcome.SwapOrphaned(outcome.tempUri)
            else -> SidecarRevertOutcome.AbortedWriteFailed
        }
    }

    private suspend fun performConflictMotion(
        parentDocumentUri: Uri,
        existingSidecarUri: Uri,
        existingSidecarDisplayName: String,
        mimeType: String,
        newBytes: ByteArray,
    ): SidecarWriteOutcome {
        val (treeAuthority, parentDocId) = folderKeyOf(parentDocumentUri) ?: run {
            Log.e(TAG, "performConflictMotion: could not derive (treeAuthority, parentDocId) from parentDocumentUri=$parentDocumentUri — refusing, cannot safely guard/capture a backup without a folder identity")
            return SidecarWriteOutcome.AbortedBackupCaptureFailed
        }

        // Backup capture (CONFLICT-only, immutable-once-captured): only a FIRST-EVER
        // conflict-replace for this folder location captures the backup —
        // see class KDoc and SidecarArtBackupEntity's own KDoc for the full
        // "why." A second song sharing this SAME folder finds the existing
        // row here too (free consequence of the folder key).
        if (sidecarArtBackupDao.findByFolderKey(treeAuthority, parentDocId, existingSidecarDisplayName) == null) {
            val currentBytes = readAllBytes(existingSidecarUri)
                ?: return SidecarWriteOutcome.AbortedBackupCaptureFailed
            sidecarArtBackupDao.upsert(
                SidecarArtBackupEntity(
                    treeAuthority = treeAuthority,
                    parentDocId = parentDocId,
                    backupArtBytes = currentBytes,
                    backupFileName = existingSidecarDisplayName,
                    backupCapturedAtMs = clock(),
                ),
            )
        }

        val tempName = existingSidecarDisplayName + SafDocumentWritePort.TEMP_SUFFIX
        val tempUri = documentWritePort.createAndWrite(parentDocumentUri, tempName, mimeType, newBytes)
            ?: return SidecarWriteOutcome.AbortedCreateOrWriteFailed

        val documentUriKey = existingSidecarUri.toString()
        val guarded = performMarkerGuardedSwap(
            documentWritePort = documentWritePort,
            pendingSwapStore = pendingSwapStore,
            marker = PendingSwapMarker(
                documentUriKey = documentUriKey,
                parentDocumentUri = parentDocumentUri.toString(),
                tempName = tempName,
                finalDisplayName = existingSidecarDisplayName,
                createdAtMs = clock(),
            ),
            originalUri = existingSidecarUri,
            tempUri = tempUri,
            finalDisplayName = existingSidecarDisplayName,
            logTag = TAG,
        )
        return when (guarded) {
            MarkerGuardedSwapResult.MarkerRecordFailed -> {
                documentWritePort.reap(tempUri)
                SidecarWriteOutcome.AbortedSwapFailed
            }
            is MarkerGuardedSwapResult.SwapCompleted -> when (val swapOutcome = guarded.outcome) {
                is DocumentWritePort.SwapOutcome.Promoted -> SidecarWriteOutcome.ReplaceSuccess(swapOutcome.newUri)
                DocumentWritePort.SwapOutcome.OriginalUntouched -> {
                    documentWritePort.reap(tempUri)
                    SidecarWriteOutcome.AbortedSwapFailed
                }
                is DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery -> SidecarWriteOutcome.SwapOrphaned(swapOutcome.tempUri)
            }
        }
    }

    /**
     * Derives the `(treeAuthority, parentDocId)` folder-location coordinate
     * pair from [parentDocumentUri]. Identical
     * extraction to [SidecarArtLocatorImpl.find]'s own derivation
     * (`Uri.authority` + [SafTreeUriParsing.extractDocumentId]) — the SAME
     * coordinates this port already trusts as its write-lock key, promoted
     * here to the backup table's own identity. Returns `null` when either
     * half cannot be derived (a malformed/non-document-shaped
     * [parentDocumentUri]) — callers fail closed rather than guess.
     */
    private fun folderKeyOf(parentDocumentUri: Uri): Pair<String, String>? {
        val treeAuthority = parentDocumentUri.authority ?: return null
        val parentDocId = SafTreeUriParsing.extractDocumentId(parentDocumentUri.toString()) ?: return null
        return treeAuthority to parentDocId
    }

    /** Reads [uri]'s full byte content, or `null` on any failure. Same pfd
     *  custody discipline as the rest of this port family (jni.fd5): the
     *  [ParcelFileDescriptor] [DocumentWritePort.openForRead] returns is
     *  closed exactly once, unconditionally, via [ParcelFileDescriptor.AutoCloseInputStream]'s
     *  own `use`. */
    private fun readAllBytes(uri: Uri): ByteArray? {
        val pfd = documentWritePort.openForRead(uri) ?: return null
        return runCatching {
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        }.getOrNull()
    }

    companion object {
        private const val TAG = "SidecarArtWritePort"
    }
}
