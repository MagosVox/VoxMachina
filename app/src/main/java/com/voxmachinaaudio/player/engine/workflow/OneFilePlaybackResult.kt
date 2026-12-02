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

import com.voxmachinaaudio.player.engine.policy.AdmissionReason

/**
 * Terminal result of a one-file playback workflow.
 *
 * Separate from raw session result ([com.voxmachinaaudio.player.engine.session.SessionOutcome])
 * and raw coordinator result ([com.voxmachinaaudio.player.engine.coordinator.CoordinatorSessionState]).
 * This is workflow truth — it carries enough context to explain what happened and why.
 */
sealed class OneFilePlaybackResult {

    /** Playback completed naturally — the entire file was played. */
    data class Completed(val framesPlayed: Long) : OneFilePlaybackResult()

    /** Playback stopped by user request. */
    data class Stopped(val framesPlayed: Long) : OneFilePlaybackResult()

    /** Source rejected by admission policy before runtime. */
    data class Rejected(val reasons: List<AdmissionReason>) : OneFilePlaybackResult()

    /** Playback or preparation failed. */
    data class Failed(val error: String) : OneFilePlaybackResult()
}
