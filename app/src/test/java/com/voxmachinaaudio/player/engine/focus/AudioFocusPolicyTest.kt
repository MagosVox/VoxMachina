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

package com.voxmachinaaudio.player.engine.focus

import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for [AudioFocusPolicy] and [decideFocusAction].
 *
 * Covers the full truth table from Rite of the Kept Pause §VIII + §IX:
 *  - Non-duckable transient (call) ⇒ PAUSE regardless of policy/DV (D1)
 *  - Duckable transient (notification) ⇒ IGNORE for BP+no-DV, DUCK otherwise
 *  - Permanent ⇒ PAUSE
 *  - Gain side: resume driven by captured [resumeOnFocusGain] intent; duck independent (§III.3)
 *  - Handler decision matrix via [decideFocusAction] (§IX — FIXUP 3)
 *
 * No Android dependency — all tests run on the JVM.
 */
class AudioFocusPolicyTest {

    private val policy = AudioFocusPolicy()

    // Helper — invoke decideFocusAction with defaults that can be overridden per-test.
    private fun decide(
        rawAction: AudioFocusAction,
        isUsbOwner: Boolean = true,
        fidelityPolicy: FidelityPolicy = FidelityPolicy.BIT_PERFECT,
        digitalVolumeActive: Boolean = false,
        wasPlaying: Boolean = true,
        currentResumeFlag: Boolean = false,
    ): FocusDecisionResult = decideFocusAction(
        rawAction = rawAction,
        isUsbOwner = isUsbOwner,
        policy = fidelityPolicy,
        digitalVolumeActive = digitalVolumeActive,
        wasPlaying = wasPlaying,
        currentResumeFlag = currentResumeFlag,
        focusPolicy = policy,
    )

    // ===== Permanent focus loss =====

    @Test
    fun `permanent focus loss WIDE -- PAUSE`() {
        assertEquals(AudioFocusAction.PAUSE, policy.onFocusLost(FidelityPolicy.WIDE))
    }

    @Test
    fun `permanent focus loss SOURCE_MATCHING -- PAUSE`() {
        assertEquals(AudioFocusAction.PAUSE, policy.onFocusLost(FidelityPolicy.SOURCE_MATCHING))
    }

    @Test
    fun `permanent focus loss BIT_PERFECT -- PAUSE`() {
        assertEquals(AudioFocusAction.PAUSE, policy.onFocusLost(FidelityPolicy.BIT_PERFECT))
    }

    // ===== Non-duckable transient (call, alarm) — D1: must PAUSE across every policy =====

    @Test
    fun `call non-duck BIT_PERFECT no-DV -- PAUSE (D1 -- call cannot be ignored)`() {
        assertEquals(
            AudioFocusAction.PAUSE,
            policy.onFocusLostTransient(
                duckable = false,
                policy = FidelityPolicy.BIT_PERFECT,
                digitalVolumeActive = false,
            )
        )
    }

    @Test
    fun `call non-duck BIT_PERFECT with-DV -- PAUSE`() {
        assertEquals(
            AudioFocusAction.PAUSE,
            policy.onFocusLostTransient(
                duckable = false,
                policy = FidelityPolicy.BIT_PERFECT,
                digitalVolumeActive = true,
            )
        )
    }

    @Test
    fun `call non-duck WIDE -- PAUSE`() {
        assertEquals(
            AudioFocusAction.PAUSE,
            policy.onFocusLostTransient(
                duckable = false,
                policy = FidelityPolicy.WIDE,
                digitalVolumeActive = false,
            )
        )
    }

    @Test
    fun `call non-duck WIDE with-DV -- PAUSE`() {
        assertEquals(
            AudioFocusAction.PAUSE,
            policy.onFocusLostTransient(
                duckable = false,
                policy = FidelityPolicy.WIDE,
                digitalVolumeActive = true,
            )
        )
    }

    @Test
    fun `call non-duck SOURCE_MATCHING -- PAUSE`() {
        assertEquals(
            AudioFocusAction.PAUSE,
            policy.onFocusLostTransient(
                duckable = false,
                policy = FidelityPolicy.SOURCE_MATCHING,
                digitalVolumeActive = false,
            )
        )
    }

    @Test
    fun `call non-duck SOURCE_MATCHING with-DV -- PAUSE`() {
        assertEquals(
            AudioFocusAction.PAUSE,
            policy.onFocusLostTransient(
                duckable = false,
                policy = FidelityPolicy.SOURCE_MATCHING,
                digitalVolumeActive = true,
            )
        )
    }

    // ===== Duckable transient (notification) — fidelity-policy/DVC axis =====

    @Test
    fun `notification duckable BIT_PERFECT no-DV -- IGNORE (signal sacred, fidelity guard)`() {
        // Fidelity-critical: duckGainDb applied unconditionally in computeLinearGain.
        // IGNORE is the load-bearing guard preventing -12dB contamination of the bitstream
        // under BIT_PERFECT + no-DVC. (§III.2b, Rite of the Kept Pause)
        assertEquals(
            AudioFocusAction.IGNORE,
            policy.onFocusLostTransient(
                duckable = true,
                policy = FidelityPolicy.BIT_PERFECT,
                digitalVolumeActive = false,
            )
        )
    }

    @Test
    fun `notification duckable BIT_PERFECT with-DV -- DUCK (Contained Heresy broke seal)`() {
        assertEquals(
            AudioFocusAction.DUCK,
            policy.onFocusLostTransient(
                duckable = true,
                policy = FidelityPolicy.BIT_PERFECT,
                digitalVolumeActive = true,
            )
        )
    }

    @Test
    fun `notification duckable WIDE no-DV -- DUCK`() {
        assertEquals(
            AudioFocusAction.DUCK,
            policy.onFocusLostTransient(
                duckable = true,
                policy = FidelityPolicy.WIDE,
                digitalVolumeActive = false,
            )
        )
    }

    @Test
    fun `notification duckable WIDE with-DV -- DUCK`() {
        assertEquals(
            AudioFocusAction.DUCK,
            policy.onFocusLostTransient(
                duckable = true,
                policy = FidelityPolicy.WIDE,
                digitalVolumeActive = true,
            )
        )
    }

    @Test
    fun `notification duckable SOURCE_MATCHING no-DV -- DUCK`() {
        assertEquals(
            AudioFocusAction.DUCK,
            policy.onFocusLostTransient(
                duckable = true,
                policy = FidelityPolicy.SOURCE_MATCHING,
                digitalVolumeActive = false,
            )
        )
    }

    @Test
    fun `notification duckable SOURCE_MATCHING with-DV -- DUCK`() {
        assertEquals(
            AudioFocusAction.DUCK,
            policy.onFocusLostTransient(
                duckable = true,
                policy = FidelityPolicy.SOURCE_MATCHING,
                digitalVolumeActive = true,
            )
        )
    }

    // ===== Focus regained — gain side is resumeOnFocusGain, duck independent (§III.3) =====

    @Test
    fun `gain with resumeOnFocusGain true -- PLAY (we paused for focus)`() {
        // D2 close: resumeOnFocusGain is only set when a *playing* session was paused for focus.
        // A user-paused session never sets it; therefore no spurious resume on gain.
        assertEquals(AudioFocusAction.PLAY, policy.onFocusRegained(resumeOnFocusGain = true))
    }

    @Test
    fun `gain with resumeOnFocusGain false -- IGNORE (user-paused or IGNORE'd notification)`() {
        // D2: user-paused session stays paused.
        // D3: IGNORE'd notification does not trigger resume or HVC resync.
        assertEquals(AudioFocusAction.IGNORE, policy.onFocusRegained(resumeOnFocusGain = false))
    }

    // ===== Regression guard: non-duck axis is independent of duckable axis =====

    @Test
    fun `non-duck transient overrides policy check -- duckable=false always PAUSE`() {
        // All six policy×DV combinations with duckable=false must return PAUSE.
        // Guard against re-flattening the two transient subtypes into one code path.
        for (p in FidelityPolicy.values()) {
            for (dv in listOf(false, true)) {
                assertEquals(
                    "Expected PAUSE for policy=$p dv=$dv",
                    AudioFocusAction.PAUSE,
                    policy.onFocusLostTransient(duckable = false, policy = p, digitalVolumeActive = dv)
                )
            }
        }
    }

    // ===== Handler decision matrix — decideFocusAction (FIXUP 3, §IX) =====
    //
    // These tests cover the handler-level decision seam directly, without Android.
    // Each test corresponds to a named entry in the §IX spec matrix.

    // ----- D1: PLAYING + call (non-duck) ⇒ pause + resumeFlag=true -----

    @Test
    fun `D1 -- PLAYING + call (USB, BP+no-DVC) -- pause, unduck, resumeFlag=true, no resync`() {
        val d = decide(
            rawAction = AudioFocusAction.PAUSE_FOR_CALL,
            isUsbOwner = true,
            fidelityPolicy = FidelityPolicy.BIT_PERFECT,
            digitalVolumeActive = false,
            wasPlaying = true,
            currentResumeFlag = false,
        )
        assertTrue("shouldUnduck", d.shouldUnduck)
        assertTrue("shouldPause", d.shouldPause)
        assertFalse("shouldDuck", d.shouldDuck)
        assertFalse("shouldResume", d.shouldResume)
        assertTrue("nextResumeFlag", d.nextResumeFlag)
        assertFalse("fireHvcResync", d.fireHvcResync)
    }

    @Test
    fun `D1 -- PLAYING + call (wayward) -- pause, unduck, resumeFlag=true (owner-agnostic)`() {
        // D1 applies universally across both paths; isUsbOwner=false must still pause.
        val d = decide(
            rawAction = AudioFocusAction.PAUSE_FOR_CALL,
            isUsbOwner = false,
            fidelityPolicy = FidelityPolicy.BIT_PERFECT,
            digitalVolumeActive = false,
            wasPlaying = true,
            currentResumeFlag = false,
        )
        assertTrue("shouldUnduck", d.shouldUnduck)
        assertTrue("shouldPause", d.shouldPause)
        assertFalse("shouldDuck", d.shouldDuck)
        assertFalse("shouldResume", d.shouldResume)
        assertTrue("nextResumeFlag (wayward)", d.nextResumeFlag)
        assertFalse("fireHvcResync", d.fireHvcResync)
    }

    @Test
    fun `D1 -- GAIN with resumeFlag=true -- resume + resync, flag cleared`() {
        val d = decide(
            rawAction = AudioFocusAction.PLAY,
            isUsbOwner = true,
            wasPlaying = false,  // irrelevant for GAIN path
            currentResumeFlag = true,
        )
        assertTrue("shouldUnduck", d.shouldUnduck)
        assertFalse("shouldPause", d.shouldPause)
        assertFalse("shouldDuck", d.shouldDuck)
        assertTrue("shouldResume", d.shouldResume)
        assertFalse("nextResumeFlag (cleared)", d.nextResumeFlag)
        assertTrue("fireHvcResync", d.fireHvcResync)
    }

    // ----- D2: user-PAUSED + call + GAIN ⇒ resumeFlag stays false ⇒ no resume, no resync -----

    @Test
    fun `D2 -- user-PAUSED + call -- no resumeFlag set (wasPlaying=false)`() {
        val d = decide(
            rawAction = AudioFocusAction.PAUSE_FOR_CALL,
            isUsbOwner = true,
            wasPlaying = false,
            currentResumeFlag = false,
        )
        assertTrue("shouldUnduck", d.shouldUnduck)
        assertTrue("shouldPause", d.shouldPause)
        assertFalse("nextResumeFlag (D2 — stay paused)", d.nextResumeFlag)
    }

    @Test
    fun `D2 -- GAIN with resumeFlag=false -- no resume, no resync`() {
        val d = decide(
            rawAction = AudioFocusAction.PLAY,
            isUsbOwner = true,
            wasPlaying = false,
            currentResumeFlag = false,
        )
        assertTrue("shouldUnduck", d.shouldUnduck)
        assertFalse("shouldResume", d.shouldResume)
        assertFalse("fireHvcResync", d.fireHvcResync)
        assertFalse("nextResumeFlag", d.nextResumeFlag)
    }

    // ----- D3: PLAYING + notification (duckable) + BP+no-DVC (USB) -----
    // Loss side: no duck (IGNORE from policy), no resume flag.
    // GAIN side: no resume, no resync.

    @Test
    fun `D3 -- PLAYING + duckable notification + BP+no-DVC (USB) -- no duck, no resumeFlag`() {
        val d = decide(
            rawAction = AudioFocusAction.DUCK,
            isUsbOwner = true,
            fidelityPolicy = FidelityPolicy.BIT_PERFECT,
            digitalVolumeActive = false,
            wasPlaying = true,
            currentResumeFlag = false,
        )
        assertFalse("shouldUnduck", d.shouldUnduck)
        assertFalse("shouldPause", d.shouldPause)
        assertFalse("shouldDuck (IGNORE: BIT_PERFECT+no-DVC)", d.shouldDuck)
        assertFalse("shouldResume", d.shouldResume)
        assertFalse("nextResumeFlag (D3 — duckable never sets flag)", d.nextResumeFlag)
        assertFalse("fireHvcResync", d.fireHvcResync)
    }

    @Test
    fun `D3 -- GAIN after ignored notification -- no resume, no resync`() {
        // After an IGNORE'd notification, resumeOnFocusGain was never set (false).
        val d = decide(
            rawAction = AudioFocusAction.PLAY,
            isUsbOwner = true,
            wasPlaying = false,
            currentResumeFlag = false,
        )
        assertFalse("shouldResume", d.shouldResume)
        assertFalse("fireHvcResync (D3 — no resync on ignored notification GAIN)", d.fireHvcResync)
    }

    // ----- Permanent loss: PLAYING + PAUSE ⇒ pause + resumeFlag=true (§VI ruling) -----

    @Test
    fun `permanent -- PLAYING + permanent loss -- pause, resumeFlag=true, focus kept (§VI)`() {
        val d = decide(
            rawAction = AudioFocusAction.PAUSE,
            isUsbOwner = true,
            wasPlaying = true,
            currentResumeFlag = false,
        )
        assertTrue("shouldUnduck", d.shouldUnduck)
        assertTrue("shouldPause", d.shouldPause)
        assertFalse("shouldDuck", d.shouldDuck)
        assertFalse("shouldResume", d.shouldResume)
        assertTrue("nextResumeFlag (§VI permanent keeps focus)", d.nextResumeFlag)
        assertFalse("fireHvcResync", d.fireHvcResync)
    }

    @Test
    fun `permanent -- user-PAUSED + permanent loss -- no resumeFlag (D2 applies to permanent)`() {
        val d = decide(
            rawAction = AudioFocusAction.PAUSE,
            isUsbOwner = true,
            wasPlaying = false,
            currentResumeFlag = false,
        )
        assertTrue("shouldPause", d.shouldPause)
        assertFalse("nextResumeFlag (D2 — user-paused stays paused)", d.nextResumeFlag)
    }

    // ----- Wayward (non-USB) + call ⇒ pause (owner-agnostic, D1) -----
    // Wayward + duckable ⇒ no policy consult, shouldDuck=false (framework auto-ducks).

    @Test
    fun `wayward + duckable notification -- no duck (framework auto-ducks), resumeFlag unchanged`() {
        val d = decide(
            rawAction = AudioFocusAction.DUCK,
            isUsbOwner = false,
            fidelityPolicy = FidelityPolicy.WIDE,
            digitalVolumeActive = false,
            wasPlaying = true,
            currentResumeFlag = false,
        )
        assertFalse("shouldDuck (wayward: framework auto-ducks, our duck is no-op)", d.shouldDuck)
        assertFalse("nextResumeFlag", d.nextResumeFlag)
        assertFalse("fireHvcResync", d.fireHvcResync)
    }

    // ----- Sacred USB + duckable + WIDE ⇒ duck -----

    @Test
    fun `USB + duckable + WIDE -- shouldDuck=true (no fidelity guard for WIDE)`() {
        val d = decide(
            rawAction = AudioFocusAction.DUCK,
            isUsbOwner = true,
            fidelityPolicy = FidelityPolicy.WIDE,
            digitalVolumeActive = false,
            wasPlaying = true,
            currentResumeFlag = false,
        )
        assertTrue("shouldDuck (WIDE: always duck)", d.shouldDuck)
        assertFalse("nextResumeFlag", d.nextResumeFlag)
    }

    @Test
    fun `USB + duckable + SOURCE_MATCHING -- shouldDuck=true`() {
        val d = decide(
            rawAction = AudioFocusAction.DUCK,
            isUsbOwner = true,
            fidelityPolicy = FidelityPolicy.SOURCE_MATCHING,
            digitalVolumeActive = false,
            wasPlaying = true,
            currentResumeFlag = false,
        )
        assertTrue("shouldDuck (SOURCE_MATCHING: always duck)", d.shouldDuck)
    }

    @Test
    fun `USB + duckable + BP + DVC on -- shouldDuck=true (Contained Heresy broke seal)`() {
        val d = decide(
            rawAction = AudioFocusAction.DUCK,
            isUsbOwner = true,
            fidelityPolicy = FidelityPolicy.BIT_PERFECT,
            digitalVolumeActive = true,
            wasPlaying = true,
            currentResumeFlag = false,
        )
        assertTrue("shouldDuck (BP+DVC: Contained Heresy broke seal)", d.shouldDuck)
    }

    // ----- Fidelity invariant: NO duck under BIT_PERFECT + no-DVC regardless of wasPlaying -----

    @Test
    fun `fidelity guard -- DUCK under BP+no-DVC never sets shouldDuck (§III-2b)`() {
        // wasPlaying=true and wasPlaying=false must both produce shouldDuck=false.
        for (playing in listOf(true, false)) {
            val d = decide(
                rawAction = AudioFocusAction.DUCK,
                isUsbOwner = true,
                fidelityPolicy = FidelityPolicy.BIT_PERFECT,
                digitalVolumeActive = false,
                wasPlaying = playing,
                currentResumeFlag = false,
            )
            assertFalse(
                "shouldDuck must be false under BP+no-DVC (wasPlaying=$playing)",
                d.shouldDuck,
            )
        }
    }

    // ===== Preparing-window arm (P2 edge hardening) =====
    //
    // wasPlaying is derived from TransportState at the service layer: the predicate is
    // (Playing || Preparing). These tests exercise [decideFocusAction] with wasPlaying=true
    // representing a Preparing session, confirming the decision function arms the flag
    // correctly. The TransportState.Preparing branch itself is service-layer state; the
    // pure [decideFocusAction] function receives wasPlaying as a pre-computed boolean, so
    // the tests below cover both the armed and disarmed cases against the decision function
    // directly. Service-layer mapping (Preparing → wasPlaying=true) is a field/threading
    // concern not directly unit-testable on the JVM — noted here as a documented carry.

    @Test
    fun `preparing-window -- PAUSE_FOR_CALL with wasPlaying=true (Preparing) -- arms resumeFlag`() {
        // Simulates a focus-pause arriving while the session is in TransportState.Preparing
        // (auto-advancing or initial load). wasPlaying=true because Preparing is intent to play.
        // decideFocusAction must set nextResumeFlag=true so the call-end GAIN resumes.
        val d = decide(
            rawAction = AudioFocusAction.PAUSE_FOR_CALL,
            isUsbOwner = true,
            fidelityPolicy = FidelityPolicy.BIT_PERFECT,
            digitalVolumeActive = false,
            wasPlaying = true,
            currentResumeFlag = false,
        )
        assertTrue("shouldPause", d.shouldPause)
        assertTrue("nextResumeFlag -- Preparing treated as intent to play", d.nextResumeFlag)
        assertFalse("fireHvcResync", d.fireHvcResync)
    }

    @Test
    fun `preparing-window -- PAUSE (permanent) with wasPlaying=true (Preparing) -- arms resumeFlag`() {
        // Same invariant for the permanent-loss path.
        val d = decide(
            rawAction = AudioFocusAction.PAUSE,
            isUsbOwner = true,
            wasPlaying = true,
            currentResumeFlag = false,
        )
        assertTrue("shouldPause", d.shouldPause)
        assertTrue("nextResumeFlag -- Preparing is intent to play (§VI)", d.nextResumeFlag)
    }

    @Test
    fun `preparing-window -- user-Paused (wasPlaying=false) -- no resumeFlag (D2 preserved)`() {
        // Paused, Idle, and Stopped must NOT arm the resume flag — D2 invariant must hold.
        // wasPlaying=false represents any of those non-intent-to-play states.
        val d = decide(
            rawAction = AudioFocusAction.PAUSE_FOR_CALL,
            isUsbOwner = true,
            wasPlaying = false,
            currentResumeFlag = false,
        )
        assertTrue("shouldPause", d.shouldPause)
        assertFalse("nextResumeFlag -- Paused/Idle/Stopped must NOT arm (D2)", d.nextResumeFlag)
    }

    @Test
    fun `preparing-window -- GAIN after Preparing-window call -- resumes (wasPlaying mapped to true)`() {
        // Verifies that a GAIN arriving after a focus-pause of a Preparing session correctly
        // resumes: the resume flag was armed (nextResumeFlag=true set on pause), and GAIN
        // with currentResumeFlag=true produces shouldResume=true + fireHvcResync=true.
        val d = decide(
            rawAction = AudioFocusAction.PLAY,
            isUsbOwner = true,
            wasPlaying = false,       // irrelevant for the GAIN path
            currentResumeFlag = true, // set by the preceding Preparing-window pause
        )
        assertTrue("shouldResume -- call ended, Preparing-session resumes", d.shouldResume)
        assertTrue("fireHvcResync -- HVC re-assert after call-end", d.fireHvcResync)
        assertFalse("nextResumeFlag -- cleared on GAIN", d.nextResumeFlag)
    }

    // ----- onFocusRegained is the canonical resume-decision surface (FIXUP 3 doc-compliance) -----

    @Test
    fun `onFocusRegained routes through decideFocusAction PLAY path -- consistent`() {
        // Verify that the PLAY branch of decideFocusAction uses onFocusRegained's logic.
        // With resumeFlag=true → PLAY action → shouldResume=true.
        val directPolicy = policy.onFocusRegained(true)
        val fromDecide = decide(
            rawAction = AudioFocusAction.PLAY,
            currentResumeFlag = true,
        )
        assertEquals("policy returns PLAY", AudioFocusAction.PLAY, directPolicy)
        assertTrue("decideFocusAction agrees", fromDecide.shouldResume)

        // With resumeFlag=false → IGNORE → shouldResume=false.
        val directIgnore = policy.onFocusRegained(false)
        val fromDecide2 = decide(
            rawAction = AudioFocusAction.PLAY,
            currentResumeFlag = false,
        )
        assertEquals("policy returns IGNORE", AudioFocusAction.IGNORE, directIgnore)
        assertFalse("decideFocusAction agrees", fromDecide2.shouldResume)
    }

    // ===== Rite of the Shaped Bit G0: the MODULATED_DSD creed's focus row =====

    /**
     * TA1 (what tested): [AudioFocusPolicy.onFocusLostTransient] for [FidelityPolicy.MODULATED_DSD]
     *   with a duckable transient returns IGNORE for BOTH values of `digitalVolumeActive`; a
     *   non-duckable transient still returns PAUSE; a permanent loss still returns PAUSE.
     *
     * TA2 (user-observable): a notification chime never attenuates, and never perturbs, a creed
     *   stream (the modulator owns the level; ducking would need the software volume the creed
     *   holds off), yet a phone call still pauses playback and a permanent loss still pauses it.
     *
     * TA3 (semantics): campaign invariant I3 (the effective state is derived: the focus row reads
     *   the POSTURE of the policy it is handed, not the session-captured DVC flag; the service hands
     *   it the session regime's policy, so a policy change takes effect at the next track, F-M) and
     *   `charter.I.2`; sacred three unchanged (I9) - see the pins above.
     */
    @Test
    fun `MODULATED_DSD duckable transient -- IGNORE regardless of digitalVolumeActive`() {
        for (dv in listOf(false, true)) {
            assertEquals(
                "creed + duckable + dv=$dv must IGNORE",
                AudioFocusAction.IGNORE,
                policy.onFocusLostTransient(
                    duckable = true,
                    policy = FidelityPolicy.MODULATED_DSD,
                    digitalVolumeActive = dv,
                ),
            )
        }
        assertEquals(
            AudioFocusAction.PAUSE,
            policy.onFocusLostTransient(
                duckable = false,
                policy = FidelityPolicy.MODULATED_DSD,
                digitalVolumeActive = false,
            ),
        )
        assertEquals(AudioFocusAction.PAUSE, policy.onFocusLost(FidelityPolicy.MODULATED_DSD))
    }

    /**
     * TA1 (what tested): [decideFocusAction] with a raw DUCK, USB owner and policy MODULATED_DSD
     *   yields shouldDuck=false (and no pause, no resume flag), even when the session-captured
     *   `digitalVolumeActive` is true; the same input under SOURCE_MATCHING with the flag true
     *   still ducks (the sacred three are unmoved).
     *
     * TA2 (user-observable): a notification during creed playback neither ducks the stream nor
     *   pauses it; under the ordinary policies a duckable notification behaves exactly as before.
     *
     * TA3 (semantics): campaign invariants I3 and I9; `charter.I.2`.
     */
    @Test
    fun `MODULATED_DSD handler row -- no duck even with captured DVC flag, sacred three unmoved`() {
        val creed = decide(
            rawAction = AudioFocusAction.DUCK,
            fidelityPolicy = FidelityPolicy.MODULATED_DSD,
            digitalVolumeActive = true,
        )
        assertFalse("creed must not duck", creed.shouldDuck)
        assertFalse("creed must not pause on a duckable transient", creed.shouldPause)
        assertFalse("creed duckable never sets the resume flag", creed.nextResumeFlag)

        val sacred = decide(
            rawAction = AudioFocusAction.DUCK,
            fidelityPolicy = FidelityPolicy.SOURCE_MATCHING,
            digitalVolumeActive = true,
        )
        assertTrue("SOURCE_MATCHING duckable still ducks (I9)", sacred.shouldDuck)
    }
}
