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

package com.voxmachinaaudio.player.service.scheduler

import android.media.AudioAttributes
import android.media.AudioManager

/**
 * AudioAttributes for the Bounded Malediction Daemon's silent AudioTrack.
 *
 * Ward III — Of the Severed Focus:
 * - [AudioAttributes.USAGE_UNKNOWN] + [AudioAttributes.CONTENT_TYPE_SONIFICATION] opts
 *   out of media-class implicit ducking and volume-key routing that
 *   [AudioAttributes.USAGE_MEDIA] would grant.
 * - Built via [AudioAttributes.Builder], NOT the legacy stream-type constructor.
 * - [STREAM_SYSTEM_ENFORCED_VALUE] (= 7) is the `AudioManager.STREAM_SYSTEM_ENFORCED`
 *   constant from the Android source, which is `@hide` and inaccessible to app code.
 *   Using the raw value avoids a reflection lookup while matching the intent: non-media,
 *   non-ring, non-call stream. Avoids polluting the STREAM_MUSIC index (value 3) that
 *   the engine reads for digital volume cross-talk.
 */
internal object DaemonAudioAttributes {

    /**
     * `AudioManager.STREAM_SYSTEM_ENFORCED` value (7). This constant is `@hide` in
     * the Android SDK; we use the raw integer to avoid reflection. Confirmed stable
     * since API 9 (Android Gingerbread) and present in AOSP through API 36.
     */
    private const val STREAM_SYSTEM_ENFORCED_VALUE = 7

    /** Build and return the Ward-III-compliant [AudioAttributes]. */
    fun build(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_UNKNOWN)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .setLegacyStreamType(STREAM_SYSTEM_ENFORCED_VALUE)
        .build()
}
