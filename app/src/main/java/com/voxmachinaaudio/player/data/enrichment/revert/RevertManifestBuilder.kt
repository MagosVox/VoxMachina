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

package com.voxmachinaaudio.player.data.enrichment.revert

import com.voxmachinaaudio.player.data.enrichment.EnrichmentDao

/**
 * Manifest preview.
 *
 * **DATA function only — NO dialog/Compose.** Given a [RevertScope], returns
 * the affected-track count a confirm dialog needs before a
 * destructive-adjacent batch revert runs. Modeled loosely on
 * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.CleanupPreviewEntry]'s
 * "compute the preview as a pure data shape, let the UI layer render it"
 * split — but narrower: only a COUNT is needed (the confirm dialog
 * asks "revert N tracks?", not "which N, keeping which"), so
 * [RevertManifestPreview] is a plain count, not a per-entry list. The dialog
 * itself, and any richer per-track preview list, are UI.
 */
class RevertManifestBuilder(private val enrichmentDao: EnrichmentDao) {

    suspend fun preview(scope: RevertScope): RevertManifestPreview {
        val count = when (scope) {
            is RevertScope.Track -> {
                val row = enrichmentDao.findBySongId(scope.songId)
                // appliedFieldsJson, NOT
                // appliedAtMs -- see RevertManifestPreview.affectedTrackCount
                // KDoc.
                if (row?.appliedFieldsJson != null) 1 else 0
            }
            is RevertScope.Album -> enrichmentDao.countAppliedByAlbum(scope.albumId)
            is RevertScope.Batch -> enrichmentDao.countAppliedByBatch(scope.batchId)
            RevertScope.All -> enrichmentDao.countApplied()
        }
        return RevertManifestPreview(scope, count)
    }
}

/**
 * @param scope The scope this preview was computed for.
 * @param affectedTrackCount Count of rows in [scope] carrying a
 *   currently-applied overlay — the number a confirm dialog would revert.
 *   Zero means "nothing to revert in this scope" (a UI caller should
 *   treat zero as a disabled/no-op confirm, not an error).
 *
 *   **Discriminator.** "Currently-applied"
 *   means [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.appliedFieldsJson]
 *   is non-null — NOT [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.appliedAtMs],
 *   which is re-stamped on every successful write (including a revert) and
 *   would count just-reverted rows as still eligible.
 */
data class RevertManifestPreview(
    val scope: RevertScope,
    val affectedTrackCount: Int,
)
