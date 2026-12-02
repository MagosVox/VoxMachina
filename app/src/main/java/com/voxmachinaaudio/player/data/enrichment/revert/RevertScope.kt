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

/**
 * The four WHOLE-blob full-restore scopes [RevertOrchestrator] and
 * [RevertManifestBuilder] both operate over.
 *
 * Field-selective (single-field) revert is not modeled here. Every scope
 * below reverts each affected row's COMPLETE backup blob; there is no
 * per-field partial-restore variant.
 */
sealed class RevertScope {
    /** One song. */
    data class Track(val songId: Long) : RevertScope()

    /** Every song sharing `songs.albumId`. Resolved via
     *  [com.voxmachinaaudio.player.data.db.SongDao.songIdsByAlbum]. */
    data class Album(val albumId: Long) : RevertScope()

    /** Every row sharing the batch group key —
     *  see [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.batchId]. */
    data class Batch(val batchId: String) : RevertScope()

    /** Every row with a currently-applied overlay, library-wide. */
    data object All : RevertScope()
}
