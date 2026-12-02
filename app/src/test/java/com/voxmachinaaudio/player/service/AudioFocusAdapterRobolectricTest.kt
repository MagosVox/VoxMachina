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

import android.media.AudioManager
import com.voxmachinaaudio.player.engine.focus.AudioFocusAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Coverage gap F21 — [AudioFocusAdapter]'s raw Android focus-change `Int`
 * constant → [AudioFocusAction] mapping, the private `OnAudioFocusChangeListener`
 * lambda at construction (AudioFocusAdapter.kt ~:57-75). [AudioFocusPolicy] is
 * well covered downstream of the mapping; this test closes the seam upstream
 * of it — the translation itself had zero coverage.
 *
 * This is the SOLE guard that makes an incoming call pause music
 * ([AudioManager.AUDIOFOCUS_LOSS_TRANSIENT] → [AudioFocusAction.PAUSE_FOR_CALL]),
 * and the sole guard that keeps the two Android transient subtypes
 * (non-duckable call/alarm vs. duckable notification) from being collapsed
 * into a single action — see the class KDoc's "never collapsed" claim.
 *
 * Drives the REAL [AudioFocusAdapter] against a Robolectric [AudioManager],
 * registers its real listener via [AudioFocusAdapter.requestFocus] (the real
 * registration path — an [android.media.AudioFocusRequest] built with the real
 * listener), then recovers that listener through
 * [org.robolectric.shadows.ShadowAudioManager.getLastAudioFocusRequest] and
 * fires each of the four focus-change constants directly, asserting the
 * emitted [AudioFocusAction] against the adapter's real `when` mapping.
 *
 * Mirrors the shape of [com.voxmachinaaudio.player.data.loudness.scan.AndroidScanGovernorInputsTest]
 * (`Shadows.shadowOf(...)` on a system manager) and
 * [com.voxmachinaaudio.player.MainActivityOrientationGateRobolectricTest]
 * (closing a "pure-logic-tested / real-Android-wiring-untested" gap).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34]) // Robolectric 4.13 caps at SDK 34; the app targets 36. Pin to the supported max.
class AudioFocusAdapterRobolectricTest {

    private fun buildAdapterAndListener(): Pair<MutableList<AudioFocusAction>, AudioManager.OnAudioFocusChangeListener> {
        val context = RuntimeEnvironment.getApplication()
        val emitted = mutableListOf<AudioFocusAction>()

        val adapter = AudioFocusAdapter(context) { action -> emitted.add(action) }
        val granted = adapter.requestFocus()
        assertEquals("Robolectric's ShadowAudioManager grants focus requests by default", true, granted)

        val audioManager = context.getSystemService(AudioManager::class.java)
        val shadow = Shadows.shadowOf(audioManager)
        val lastRequest = shadow.lastAudioFocusRequest
        assertNotNull(
            "requestFocus() must register a real listener with the AudioManager",
            lastRequest,
        )

        return emitted to lastRequest!!.listener
    }

    @Test
    fun `AUDIOFOCUS_GAIN maps to PLAY`() {
        val (emitted, listener) = buildAdapterAndListener()

        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)

        assertEquals(listOf(AudioFocusAction.PLAY), emitted)
    }

    @Test
    fun `AUDIOFOCUS_LOSS maps to PAUSE`() {
        val (emitted, listener) = buildAdapterAndListener()

        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)

        assertEquals(listOf(AudioFocusAction.PAUSE), emitted)
    }

    @Test
    fun `AUDIOFOCUS_LOSS_TRANSIENT maps to PAUSE_FOR_CALL — the call-pause guard`() {
        val (emitted, listener) = buildAdapterAndListener()

        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)

        assertEquals(
            "AUDIOFOCUS_LOSS_TRANSIENT (non-duckable — call, alarm) must map to " +
                "PAUSE_FOR_CALL; this is the sole seam that pauses music for an " +
                "incoming call",
            listOf(AudioFocusAction.PAUSE_FOR_CALL),
            emitted,
        )
    }

    @Test
    fun `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK maps to DUCK`() {
        val (emitted, listener) = buildAdapterAndListener()

        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)

        assertEquals(listOf(AudioFocusAction.DUCK), emitted)
    }

    @Test
    fun `the two transient subtypes are never collapsed into the same action`() {
        val (emitted, listener) = buildAdapterAndListener()

        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)

        assertEquals(
            listOf(AudioFocusAction.PAUSE_FOR_CALL, AudioFocusAction.DUCK),
            emitted,
        )
        assertNotEquals(
            "the non-duckable call/alarm transient and the duckable notification " +
                "transient must never collapse to the same AudioFocusAction " +
                "(Rite of the Kept Pause §III.1)",
            emitted[0],
            emitted[1],
        )
    }
}
