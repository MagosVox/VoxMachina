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

package com.voxmachinaaudio.player.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.voxmachinaaudio.player.engine.focus.AudioFocusAction

/**
 * Android-edge adapter for audio focus management.
 *
 * Wraps [AudioManager] and translates focus change callbacks into
 * [AudioFocusAction] via the [onAction] callback. The engine/service
 * decides what to do with each action.
 *
 * Duckability is carried as distinct actions:
 * - [AudioManager.AUDIOFOCUS_LOSS_TRANSIENT] (non-duckable — calls, alarms) → [AudioFocusAction.PAUSE_FOR_CALL]
 * - [AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK] (duckable — notifications) → [AudioFocusAction.DUCK]
 *
 * The two Android transient subtypes are never collapsed — the framework's
 * classification is preserved without inference.
 *
 * Charter §I.6 — Android at the edge. Policy logic lives in
 * [AudioFocusPolicy][com.voxmachinaaudio.player.engine.focus.AudioFocusPolicy].
 */
class AudioFocusAdapter(
    context: Context,
    private val onAction: (AudioFocusAction) -> Unit,
) {
    companion object {
        private const val TAG = "AudioFocusAdapter"
    }

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var focusRequest: AudioFocusRequest? = null

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        Log.i(TAG, "Focus change: $focusChange")
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                onAction(AudioFocusAction.PLAY)
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                onAction(AudioFocusAction.PAUSE)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Non-duckable transient — call, alarm. Must PAUSE on all paths.
                onAction(AudioFocusAction.PAUSE_FOR_CALL)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Duckable transient — notification. Policy decides DUCK vs IGNORE.
                onAction(AudioFocusAction.DUCK)
            }
        }
    }

    /**
     * Request audio focus. Call on play.
     *
     * Must be called from the main thread — the AudioManager focus listener is bound to the
     * caller's looper, and the focus handler's threading invariants (main-confined
     * [resumeOnFocusGain][PlaybackService] writes) depend on it.
     *
     * @return true if focus granted immediately.
     */
    fun requestFocus(): Boolean {
        // Declare framework-quiet
        // posture on the focus request so the framework spatializer does not
        // engage on Vox's USAGE_MEDIA stream. Mic-bearing USB headsets (UAC1
        // cohort)
        // otherwise trigger a recurring 30-32s spatializer-eligibility
        // re-evaluation, creating a 48 kHz mono float framework-side shadow
        // AudioTrack that cycles pause↔resume and disrupts native USB ISO
        // delivery.
        //
        // Set only the behavioral directive (SPATIALIZATION_BEHAVIOR_NEVER);
        // never call setIsContentSpatialized(true): that content-claim flag
        // crashed Samsung audioserver on first playback (~0.5s of audio then
        // device-level restart). The lie about content layout met a code path
        // that assumed multichannel; segfault.
        //
        // Behavior directive is wrapped in a private @RequiresApi(S_V2) nested
        // helper so ART defers verification of the API-32 reference until the
        // helper is first touched — gated by the SDK_INT check. Devices below
        // API 32 never load the helper.
        //
        // USAGE_MEDIA + CONTENT_TYPE_MUSIC unchanged: required for lockscreen
        // "Now Playing", media-key routing, and STREAM_MUSIC volume targeting.
        // Same as DaemonAudioAttributes' framework-quiet
        // posture, applied to the focus-policy seam.
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .also {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
                    SpatializerNeverHelper.applyTo(it)
                }
            }
            .build()

        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()

        focusRequest = request
        val result = audioManager.requestAudioFocus(request)
        val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        Log.i(TAG, "Focus requested: ${if (granted) "GRANTED" else "DENIED"}")
        return granted
    }

    /**
     * Abandon audio focus. Call on stop.
     */
    fun abandonFocus() {
        focusRequest?.let {
            audioManager.abandonAudioFocusRequest(it)
            Log.i(TAG, "Focus abandoned")
        }
        focusRequest = null
    }

    /**
     * API-32-only spatializer suppression helper. Nested + private so ART
     * defers verification of the `setSpatializationBehavior` reference until
     * the helper is first touched — which is gated by the SDK_INT check
     * at the call site. Devices below API 32 never load this object and
     * therefore never resolve the API-32 symbol.
     */
    @RequiresApi(Build.VERSION_CODES.S_V2)
    private object SpatializerNeverHelper {
        fun applyTo(builder: AudioAttributes.Builder) {
            builder.setSpatializationBehavior(
                AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER
            )
        }
    }
}
