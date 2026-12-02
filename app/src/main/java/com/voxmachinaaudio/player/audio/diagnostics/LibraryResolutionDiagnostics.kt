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

package com.voxmachinaaudio.player.audio.diagnostics

/**
 * Diagnostic record describing a graceful-fallback library resolution event.
 *
 * Populated by the ViewModel-layer resolver in [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]
 * when a `OneFilePlaybackRequest`'s original `songId` was found to point at a
 * dead physical file and a surviving sibling within the same logical group
 * was substituted. Threaded through [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.libraryResolution]
 * to the engine and forwarded verbatim into the published [PlaybackDiagnostics]
 * snapshot at session-build time.
 *
 * **Static tier** per `diag.T1` — settled at session build, mutates only via
 * session rebuild.
 *
 * **Stale-clearing semantics**: stored
 * verbatim INCLUDING null. When the request's `libraryResolution` is null,
 * the published snapshot's field is null — the previous session's value is
 * NOT retained.
 *
 * Per `diag.X1` (Silence Is Data) the surfacing of substitution makes
 * graceful-fallback playback lawful: the resolution is observable in the
 * diagnostic export, never silent.
 *
 */
data class LibraryResolutionDiagnostics(
    /** Original `songId` requested by the caller (e.g. the playlist entry). */
    val originalSongId: Long,
    /** `songId` actually dispatched to the engine after substitution. */
    val playedSongId: Long,
    /** Logical-group identifier ([com.voxmachinaaudio.player.data.db.LogicalSongEntity.id]). */
    val logicalSongId: Long,
)
