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

package com.voxmachinaaudio.player.engine

/**
 * Captured on non-user-initiated session death. Provides enough
 * context for [PlaybackEngine.tryRecovery] to rebuild the session
 * at the exact queue position and playback offset.
 *
 * Not persisted to disk — app death clears the bookmark.
 * Immutable after creation.
 */
data class RecoveryBookmark(
    /** Index in the queue at time of death. */
    val queueIndex: Int,
    /** Playback position in milliseconds at time of death. Applied as deferred seek on recovery. */
    val positionMs: Long,
    /** Wall-clock time of death (System.currentTimeMillis). */
    val timestampMs: Long,
    /** Human-readable cause string for diagnostics. */
    val cause: String,
)
