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

package com.voxmachinaaudio.player.audio

/**
 * User-selected ReplayGain normalisation mode.
 *
 * On/off state is governed separately by the `replayGainEnabled` Boolean in
 * [com.voxmachinaaudio.player.persistence.PlaybackStateStore]. This enum
 * holds only the *mode* preference and is persisted independently — disabling
 * ReplayGain and re-enabling it restores the previously selected mode.
 *
 * Used by the scalar computation (via `ReplayGainScalar`) and the Settings UI.
 */
enum class ReplayGainMode {
    /** Normalise each track individually to the target loudness (-23 LUFS / EBU R128). */
    TRACK,

    /**
     * Normalise relative to the album peak, preserving intentional inter-track
     * dynamic differences. Falls back to [TRACK] gain when album gain tag is absent.
     */
    ALBUM,
}
