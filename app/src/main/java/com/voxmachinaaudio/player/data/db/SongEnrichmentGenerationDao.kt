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

package com.voxmachinaaudio.player.data.db

import androidx.room.Dao
import androidx.room.Query

/**
 * **Enrichment-generation staleness marker — the bump writer's own
 * dedicated, minimal DAO.**
 *
 * **Deliberately its OWN DAO, not a new method on [SongDao].** [SongDao] is
 * implemented by dozens of hand-written test fakes across this module
 * (`StubSongDao`/`FakeSongDao`/`NoopSongDao` and siblings) — adding a new
 * abstract member there would force every one of those fakes to grow a
 * stub implementation for a method most of them have no reason to care
 * about, pure incidental churn unrelated to what each of those tests
 * actually exercises. A single-method interface carries none of that
 * blast radius: nothing implements [SongEnrichmentGenerationDao] as a fake
 * today, so introducing it is purely additive.
 *
 * Sole writer: [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator]'s
 * own post-write `rebind` step (that class's own `songEnrichmentGenerationDao`
 * KDoc explains exactly where in the motion this fires and why). Sole
 * reader: [com.voxmachinaaudio.player.data.enrichment.discogs.PendingDiscogsEnrichmentDao]'s
 * own stale-terminal-row sweep, which reads
 * [SongEntity.enrichmentWriteBackGeneration] directly via its own `songs`
 * join rather than through this DAO.
 */
@Dao
interface SongEnrichmentGenerationDao {

    /**
     * Monotonically increments [SongEntity.enrichmentWriteBackGeneration]
     * for [songId]. No-op if [songId] has no row (mirrors every
     * `record*`-shaped DAO method's own "No-op if songId has no row"
     * contract in this codebase). Plain increment, never a `MAX(...)` or
     * timestamp — this column's only contract is "changed since the last
     * observed value," never an absolute ordering across songs.
     */
    @Query("UPDATE songs SET enrichmentWriteBackGeneration = enrichmentWriteBackGeneration + 1 WHERE id = :songId")
    suspend fun bumpEnrichmentWriteBackGeneration(songId: Long)
}
