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

package com.voxmachinaaudio.player.heretical.session

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Proof contract for [HereticalSessionFactory.Companion.pickSpeakerDeviceType].
 *
 * Banished Unset — FIX 2-1.
 *
 * ## What is tested
 *
 * The companion pure selector is the single derivation point for speaker-type priority
 * (TYPE_BUILTIN_SPEAKER over TYPE_BUILTIN_SPEAKER_SAFE). [resolveBuiltinSpeaker] delegates
 * to it; these tests verify the four coverage cases without requiring Android framework context.
 *
 * All tests run on the JVM. No AudioManager, no Robolectric, no instrumentation required.
 *
 * ## Coverage
 *
 * §1  Plain speaker wins when present (regardless of SAFE also being present).
 * §2  SAFE speaker used when plain speaker is absent.
 * §3  Null returned when neither type is present.
 * §4  Both types present → plain speaker selected.
 *
 * ## Scope limitation
 *
 * The full becomingNoisyReceiver → pause → speaker → first-Play-opens-speaker behavioral
 * path requires PlaybackService instrumentation (BroadcastReceiver dispatch, AudioFocus grant,
 * HereticalLifecycleManager session start). That end-to-end path is NOT covered at this JVM
 * unit tier and is an explicit obligation of the instrumentation suite.
 */
class PickSpeakerDeviceTypeTest {

    // AudioDeviceInfo integer constants — pulled as literals to avoid Android clinit in JVM tests.
    private val TYPE_BUILTIN_SPEAKER      = 2   // AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
    private val TYPE_BUILTIN_SPEAKER_SAFE = 24  // AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE (API 31+)
    private val TYPE_BLUETOOTH_A2DP       = 8   // control: unrelated type

    /**
     * §1 — plain speaker present (SAFE absent) → plain speaker returned.
     *
     * TA1 (what tested): Calls HereticalSessionFactory.pickSpeakerDeviceType with a list
     *   containing TYPE_BUILTIN_SPEAKER (2) and an unrelated type; asserts
     *   AudioDeviceInfo.TYPE_BUILTIN_SPEAKER is returned.
     *
     * TA2 (user-observable): When the phone exposes a standard built-in speaker and the user
     *   routes to Speaker, the Engine opens audio on the correct device — no silent fallback
     *   to a SAFE variant or to null.
     *
     * TA3 (semantics): Preserves Banished Unset speaker-type priority invariant —
     *   TYPE_BUILTIN_SPEAKER is preferred over TYPE_BUILTIN_SPEAKER_SAFE whenever present.
     */
    @Test
    fun plain_present_safe_absent_returns_plain() {
        val result = HereticalSessionFactory.pickSpeakerDeviceType(
            listOf(TYPE_BUILTIN_SPEAKER, TYPE_BLUETOOTH_A2DP),
        )
        assertEquals(
            "pickSpeakerDeviceType: plain speaker present — must return TYPE_BUILTIN_SPEAKER",
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            result,
        )
    }

    /**
     * §2 — plain speaker absent, SAFE present → SAFE returned.
     *
     * TA1 (what tested): Calls HereticalSessionFactory.pickSpeakerDeviceType with a list
     *   containing TYPE_BUILTIN_SPEAKER_SAFE (24) but not TYPE_BUILTIN_SPEAKER (2);
     *   asserts AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE is returned.
     *
     * TA2 (user-observable): On API-31+ devices that expose only the SAFE speaker variant,
     *   the Engine successfully opens audio on the SAFE device rather than failing with null
     *   (no "device not found" error shown to the user).
     *
     * TA3 (semantics): Preserves Banished Unset speaker-type priority invariant —
     *   TYPE_BUILTIN_SPEAKER_SAFE is the accepted fallback when the plain variant is absent.
     */
    @Test
    fun plain_absent_safe_present_returns_safe() {
        val result = HereticalSessionFactory.pickSpeakerDeviceType(
            listOf(TYPE_BUILTIN_SPEAKER_SAFE, TYPE_BLUETOOTH_A2DP),
        )
        assertEquals(
            "pickSpeakerDeviceType: plain absent, SAFE present — must return TYPE_BUILTIN_SPEAKER_SAFE",
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
            result,
        )
    }

    /**
     * §3 — neither type present → null returned (caller will reject).
     *
     * TA1 (what tested): Calls HereticalSessionFactory.pickSpeakerDeviceType with a list
     *   containing only TYPE_BLUETOOTH_A2DP; asserts null is returned.
     *
     * TA2 (user-observable): On a device that reports no built-in speaker (unlikely but
     *   defensive), the Engine does not silently route to a wrong device — instead the
     *   session is aborted and the user sees an honest error rather than audio on an
     *   unintended output.
     *
     * TA3 (semantics): Preserves Banished Unset speaker-type priority invariant —
     *   null is the explicit signal to the caller that no speaker device resolved;
     *   the caller must handle it as DEVICE_NOT_CONNECTED rather than proceeding blindly.
     */
    @Test
    fun neither_present_returns_null() {
        val result = HereticalSessionFactory.pickSpeakerDeviceType(
            listOf(TYPE_BLUETOOTH_A2DP),
        )
        assertNull(
            "pickSpeakerDeviceType: neither TYPE_BUILTIN_SPEAKER nor TYPE_BUILTIN_SPEAKER_SAFE " +
                "present — must return null",
            result,
        )
    }

    /**
     * §4 — both plain and SAFE present → plain wins (priority guarantee).
     *
     * TA1 (what tested): Calls HereticalSessionFactory.pickSpeakerDeviceType with a list
     *   containing both TYPE_BUILTIN_SPEAKER_SAFE (24) and TYPE_BUILTIN_SPEAKER (2);
     *   asserts AudioDeviceInfo.TYPE_BUILTIN_SPEAKER is returned.
     *
     * TA2 (user-observable): On devices that expose both speaker type variants,
     *   the Engine always pins to the non-SAFE plain speaker — consistent behavior
     *   across all API levels; no ambiguity in which device receives audio.
     *
     * TA3 (semantics): Preserves Banished Unset speaker-type priority invariant —
     *   TYPE_BUILTIN_SPEAKER must win over TYPE_BUILTIN_SPEAKER_SAFE when both are present;
     *   the priority order is documented and stable.
     */
    @Test
    fun both_present_plain_wins() {
        val result = HereticalSessionFactory.pickSpeakerDeviceType(
            listOf(TYPE_BUILTIN_SPEAKER_SAFE, TYPE_BUILTIN_SPEAKER, TYPE_BLUETOOTH_A2DP),
        )
        assertEquals(
            "pickSpeakerDeviceType: both types present — TYPE_BUILTIN_SPEAKER must win over SAFE",
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            result,
        )
    }
}
