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

package com.voxmachinaaudio.player.data.dedup

import androidx.annotation.VisibleForTesting
import com.voxmachinaaudio.player.data.MusicRepository
import com.voxmachinaaudio.player.data.db.LogicalSongDao

/**
 * Thin orchestrator over the dedup rebuild pass. Owns no state.
 *
 * If a [MusicRepository] is provided, all rebuilds route through
 * [MusicRepository.runDedupSerialized], serializing against UI override /
 * split writers under the Repository's `dedupWriteMutex`. The DAO-only
 * constructor is retained for instrumented tests and migration
 * fixtures that have no Repository in scope; production code paths bind
 * the Repository overload.
 */
class GroupingPass private constructor(
    private val dao: LogicalSongDao?,
    private val repository: MusicRepository?,
) {
    /** Repository-bound constructor — production path. Serializes via Mutex. */
    constructor(repository: MusicRepository) : this(dao = null, repository = repository)

    /**
     * DAO-only constructor — test path. NO mutex serialization.
     *
     * Annotated
     * [VisibleForTesting] to prevent latent regression — production code
     * MUST go through the [MusicRepository] overload so the rebuild routes
     * through `dedupWriteMutex` serialization. A future caller using this
     * constructor in non-test code would silently bypass the Mutex and
     * race UI override / split writers.
     */
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    constructor(dao: LogicalSongDao) : this(dao = dao, repository = null)

    suspend fun run() {
        when {
            repository != null -> repository.runDedupSerialized()
            dao != null -> dao.rebuildMemberships()
            // else: no-op (defensive; constructors guarantee one is non-null)
        }
    }
}
