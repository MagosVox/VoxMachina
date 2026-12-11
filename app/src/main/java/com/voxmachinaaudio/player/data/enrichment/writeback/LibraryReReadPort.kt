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
import com.voxmachinaaudio.player.data.LibrarySyncManager

/**
 * Post-swap library re-read seam.
 *
 * After a successful crash-atomic swap ([SafDocumentWritePort.SwapOutcome.Promoted]),
 * the written file must be re-read into Vox's own library index so main can
 * hold the OBSERVED new `songId` directly — never a fingerprint-match guess,
 * never a prediction (`Doctrine/architecture.md`, "Sanctum Identity Persistence — Stable-Anchor
 * Recovery" — a title/artist write
 * defeats the fingerprint-match cascade
 * [com.voxmachinaaudio.player.data.loudness.LoudnessAnchor] otherwise
 * relies on).
 *
 * [Real] is backed by
 * [com.voxmachinaaudio.player.data.LibrarySyncManager.reReadSingleDocument] —
 * a single-document ingest primitive extracted from
 * [com.voxmachinaaudio.player.data.LibrarySyncManager]'s existing per-file
 * `buildEntity`/upsert/docid-rotation-repossession machinery, deliberately
 * bypassing the whole-library dedup / album-identity-recompute machinery
 * ([com.voxmachinaaudio.player.data.LibrarySyncManager.recomputeAlbumIdentities]
 * and siblings): a single tag-write re-read must not
 * trigger a library-wide regrouping pass. `MainActivity`'s
 * `EnrichmentReviewViewModel` factory constructs a dedicated
 * [LibrarySyncManager] instance for this seam (deliberately not
 * `playbackVm.librarySyncManager`, which is nullable pre-service-bind) and
 * threads it into [Real], which is threaded into [TagWriteBackOrchestrator].
 */
interface LibraryReReadPort {

    sealed class ReReadResult {
        data class Found(val newSongId: Long) : ReReadResult()

        /** The write's document could not be re-resolved to a library row —
         *  MUST be treated as a step 7 FAILURE by the orchestrator (a guess
         *  is never substituted for an observed id). The backup row
         *  stays anchored at the pre-write `songId` (still revert-reachable). */
        data object NotFound : ReReadResult()
    }

    suspend fun reReadAfterSwap(swappedDocumentUri: Uri): ReReadResult

    /**
     * Production implementation — delegates to [librarySyncManager]'s
     * [LibrarySyncManager.reReadSingleDocument]. Maps a null result (document
     * no longer resolves, or [LibrarySyncManager] was constructed with a null
     * `Context` — test path) to [ReReadResult.NotFound]; a resolved
     * [com.voxmachinaaudio.player.data.db.SongEntity] to
     * [ReReadResult.Found] carrying its `id`.
     */
    class Real(private val librarySyncManager: LibrarySyncManager) : LibraryReReadPort {
        override suspend fun reReadAfterSwap(swappedDocumentUri: Uri): ReReadResult {
            val entity = librarySyncManager.reReadSingleDocument(swappedDocumentUri)
                ?: return ReReadResult.NotFound
            return ReReadResult.Found(entity.id)
        }
    }
}
