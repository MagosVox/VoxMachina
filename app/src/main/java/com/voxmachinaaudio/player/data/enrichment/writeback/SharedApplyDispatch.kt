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
import android.provider.DocumentsContract
import android.util.Log
import com.voxmachinaaudio.player.data.saf.SafTreeUriParsing
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState

/**
 * The shared **dispatch spine** both enrichment arms
 * ([com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel]
 * and [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel])
 * call into. Both take the arm's classifier output / candidate shape as an
 * OPAQUE input (an `Int`, a plain `String`/`Uri` triple) — this object
 * never references either arm's classifier type or candidate model
 * (sharing is confined to the dispatch/consent layer, never the classifiers).
 *
 * **`classifyWriteOutcome` — message-parameterized extraction.** The two
 * arms' outcome→[WriteVisibleState]-TYPE mapping is BYTE-IDENTICAL for every
 * [com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackOutcome]
 * subtype, differing ONLY in the three message-constant VALUES
 * (`RETRY_MESSAGE`/`NO_RETRY_MESSAGE`/`CHANGED_UNVERIFIED_MESSAGE`) each arm
 * owns independently. [classifyWriteOutcome] below holds the shared
 * mapping, parameterized on those three message strings — each arm's own
 * `classifyWriteOutcome` delegates here, passing its own constants, so
 * NEITHER arm's produced [WriteVisibleState] (type OR message) changes.
 */
object SharedApplyDispatch {

    /** [EnrichmentReviewViewModel]'s own playback-active deferral message,
     *  hoisted here (from that class's companion object) so both arms depend
     *  DOWNWARD on this shared dispatch layer rather than cross-referencing
     *  one VM's companion from the other. */
    const val DEFERRED_PLAYBACK_MESSAGE = "Couldn't save this change — this track is currently playing. Try again once playback moves on."

    /**
     * **Do not swap a file that is currently being played.** Extracted from
     * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel]'s
     * own inline guard to this shared dispatch layer (extract ONCE, do not
     * copy per-VM) — both
     * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel]
     * and [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel]
     * call this at their own `performAccept`, immediately after document-URI
     * derivation and before any further dispatch work.
     *
     * A positive match on [songId] against [activePlaybackSongId]'s
     * point-in-time read means the exact SAF document this accept is about
     * to swap is the one a native decoder may currently hold a live fd on —
     * Android FUSE / third-party SAF providers do not guarantee ext4's "an
     * open fd survives unlink" behavior. Returns
     * [WriteVisibleState.RetryableFailure] on that positive match — DEFERRED,
     * not failed; nothing was touched, so there is nothing to roll back, and
     * the row simply retries on the caller's NEXT dispatch (a later
     * accept-tier pass, or the listener's own manual Retry tap) once
     * playback moves off this track (re-dispatch is manual, not
     * auto-healing).
     *
     * **Fails OPEN on anything short of a positive match** (`null`/unknown
     * playback state) — proceeds normally. This is NOT the claim
     * "playback is definitely idle"; it is the deliberate fail-open posture:
     * blocking every write
     * pending a playback subsystem that has not bound yet (or a caller that
     * never wires playback state, e.g. every existing test's default
     * `{ null }`) would be a worse regression than the narrow same-file race
     * this closes. Returns `null` (proceed) in every other case.
     */
    fun checkNotActivelyPlaying(
        activePlaybackSongId: () -> Long?,
        songId: Long,
        logTag: String,
    ): WriteVisibleState.RetryableFailure? {
        if (activePlaybackSongId() != songId) return null
        Log.i(
            logTag,
            "performAccept: DEFERRED songId=$songId — this track is currently playing, refusing to swap the file the decoder may hold open",
        )
        return WriteVisibleState.RetryableFailure(DEFERRED_PLAYBACK_MESSAGE)
    }

    /**
     * **The pick predicate
     * every accept/batch path filters or guards against.** `true` when the
     * candidate carries more than one surviving edition/release
     * ([candidateCount] > 1) AND no [selectedRank] names which one the user
     * picked. Same `count > 1 && selectedRank == null` shape as
     * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.requiresPick]
     * and
     * [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.requiresPick],
     * once the arm-specific count source (`EnrichmentCandidate.verdict.candidateCount` vs
     * `DiscogsReviewCandidate.candidates.size`) is passed in as a plain [Int].
     */
    fun requiresPick(candidateCount: Int, selectedRank: Int?): Boolean =
        candidateCount > 1 && selectedRank == null

    /**
     * **Two-bucket outcome taxonomy, shared.** The full [WriteBackOutcome] → [WriteVisibleState]-TYPE mapping,
     * message-parameterized so each arm passes its own copy text — see this
     * object's class KDoc for the byte-equivalence proof this extraction
     * relies on. Enumerates EVERY [WriteBackOutcome] subtype exhaustively
     * (a future new subtype fails to COMPILE here, never silently falls
     * through):
     *
     * - [WriteBackOutcome.Success] → [WriteVisibleState.Applied].
     * - Retry-able (transient — a second attempt has a real chance of
     *   landing): [WriteBackOutcome.WitnessUnavailable],
     *   [WriteBackOutcome.AbortedWriteFailed],
     *   [WriteBackOutcome.AbortedNoBackup],
     *   [WriteBackOutcome.AbortedFieldMergeFailed] →
     *   [WriteVisibleState.RetryableFailure]([retryMessage]).
     * - Do-NOT-blind-retry (a bare retry cannot be trusted not to compound
     *   the problem): [WriteBackOutcome.AbortedWitnessFailed],
     *   [WriteBackOutcome.AbortedFencedFormat] →
     *   [WriteVisibleState.DoNotRetryFailure]([noRetryMessage]).
     * - "The file DID change, unverified" (do-not-blind-retry, distinct
     *   copy): [WriteBackOutcome.SwapOrphaned],
     *   [WriteBackOutcome.WriteLandedRebindIncomplete] — both physically
     *   land the change (orphaned temp / post-swap re-key failure
     *   respectively); a blind retry would double-write →
     *   [WriteVisibleState.DoNotRetryFailure]([changedUnverifiedMessage]).
     */
    fun classifyWriteOutcome(
        outcome: WriteBackOutcome,
        retryMessage: String,
        noRetryMessage: String,
        changedUnverifiedMessage: String,
    ): WriteVisibleState = when (outcome) {
        is WriteBackOutcome.Success -> WriteVisibleState.Applied
        WriteBackOutcome.WitnessUnavailable,
        WriteBackOutcome.AbortedWriteFailed,
        WriteBackOutcome.AbortedNoBackup,
        WriteBackOutcome.AbortedFieldMergeFailed,
        -> WriteVisibleState.RetryableFailure(retryMessage)
        WriteBackOutcome.AbortedWitnessFailed,
        WriteBackOutcome.AbortedFencedFormat,
        -> WriteVisibleState.DoNotRetryFailure(noRetryMessage)
        is WriteBackOutcome.SwapOrphaned -> WriteVisibleState.DoNotRetryFailure(changedUnverifiedMessage)
        is WriteBackOutcome.WriteLandedRebindIncomplete -> WriteVisibleState.DoNotRetryFailure(changedUnverifiedMessage)
    }

    /**
     * Document-URI derivation, shared
     * verbatim between both arms' own `performAccept`. For a document-shaped
     * [songUri] (the SAF-origin cohort), that URI already IS the
     * file's own document URI, used as-is. For a MediaStore-origin row
     * (`uri` stays `content://media` for PLAYBACK), derives the
     * file's OWN document URI as the child of [parentDocumentUri] —
     * `buildDocumentUriUsingTree` extracts the tree id from any
     * document-shaped URI it's handed, so no second grant-tree resolution
     * round trip is needed here. `null` on any failure (no
     * `(parentDocId, fileName)` coordinates, or `buildDocumentUriUsingTree`
     * itself failing) — fail-closed; the caller treats `null` as
     * its own arm-specific retryable failure.
     *
     * [songId] and [logTag] are threaded through purely for diagnostic
     * `Log.w` calls (never behavior-affecting).
     */
    fun deriveDocumentUri(
        songUri: String,
        parentDocId: String?,
        fileName: String,
        parentDocumentUri: Uri,
        songId: Long,
        logTag: String,
    ): Uri? {
        return if (SafTreeUriParsing.isDocumentShaped(songUri)) {
            Uri.parse(songUri)
        } else {
            if (parentDocId.isNullOrBlank() || fileName.isBlank()) {
                Log.w(
                    logTag,
                    "performAccept: songId=$songId has a non-document-shaped " +
                        "uri and no (parentDocId, fileName) to derive the file's own SAF document URI — " +
                        "cannot write (fail-closed, INV-RF-2)",
                )
                return null
            }
            val childDocId = "$parentDocId/$fileName"
            runCatching { DocumentsContract.buildDocumentUriUsingTree(parentDocumentUri, childDocId) }
                .getOrNull()
                ?: run {
                    Log.w(
                        logTag,
                        "performAccept: songId=$songId — buildDocumentUriUsingTree " +
                            "failed deriving the file document URI for childDocId=$childDocId",
                    )
                    null
                }
        }
    }
}
