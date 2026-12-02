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

package com.voxmachinaaudio.player.engine.workflow

/**
 * Explicit workflow state for one-file playback.
 *
 * Separate from coordinator session state. This tracks the workflow's
 * own lifecycle: source selection → probe → pipeline construction →
 * playback → terminal.
 */
enum class OneFilePlaybackState {
    /** No source selected. */
    IDLE,

    /** Source URI selected, not yet probed. */
    SOURCE_SELECTED,

    /** Probing source format and evaluating admission. */
    PROBING,

    /** Probe succeeded — source is admitted or transformable. Ready for pipeline construction. */
    READY,

    /** Constructing decode pipeline. */
    BUILDING_PIPELINE,

    /** Pipeline constructed, source prepared. Ready for coordinator start. */
    PIPELINE_READY,

    /** Session running, decoder active. */
    PLAYING,

    /** Stop requested, awaiting session termination. */
    STOPPING,

    /** Playback completed naturally. */
    COMPLETED,

    /** Playback stopped by user. */
    STOPPED,

    /** Playback or preparation failed. */
    FAILED,

    /** Source rejected by admission policy. */
    REJECTED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == STOPPED || this == FAILED || this == REJECTED

    val isActive: Boolean
        get() = this == PROBING || this == BUILDING_PIPELINE || this == PLAYING || this == STOPPING
}
