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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.transform.ResamplerBuildRefusedException
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.policy.AdmissionReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Even Interval, G1-A act 3 fixup (P1-A): a resampler build the native layer cannot make reaches the listener as
 * the skip code the admission refusal of the same reason already reaches (E23), through the dispatcher's one humanizer.
 *
 * Every test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per
 * Doctrine/test_attestation_charter.md.
 */
class ResamplerBuildRefusedHumanizeTest {

    // TA1: humanizeSessionError(ResamplerBuildRefusedException(reason, 44101, 192001)) returns code ErrorCode.SKIP_UNSUPPORTED ("E23")
    //      for BOTH reasons (RESAMPLER_MEMORY_CEILING and RESAMPLER_BUILD_FAILED), and the message starts "Track skipped" and names
    //      both rates ("44101 Hz", "192001 Hz") - the arm is keyed on the exception CLASS, not on the sentence.
    // TA2: a track the resampler cannot convert is skipped with the documented "unsupported" card and a sentence naming the conversion,
    //      not a generic transport error or a silent track of zeros.
    // TA3: P1-A (typed refusal at the one construction funnel); E23 SKIP_UNSUPPORTED; AdmissionReason.RESAMPLER_MEMORY_CEILING's route.
    @Test
    fun `a resampler build refusal is humanized to E23 for both reasons`() {
        for (reason in listOf(AdmissionReason.RESAMPLER_MEMORY_CEILING, AdmissionReason.RESAMPLER_BUILD_FAILED)) {
            val error = SessionCreationDispatcher.humanizeSessionError(ResamplerBuildRefusedException(reason, 44_101, 192_001))
            assertEquals(reason.toString(), ErrorCode.SKIP_UNSUPPORTED, error.code)
            assertEquals("E23", error.code)
            assertTrue(error.summary, error.summary.startsWith("Track skipped"))
            assertTrue(error.summary, error.summary.contains("44101 Hz") && error.summary.contains("192001 Hz"))
        }
    }

    // TA1: the keying is the class: an IllegalStateException carrying the SAME sentence as the typed refusal does NOT reach the class arm
    //      (it takes the humanizer's generic ISE arm, PLAYBACK_ERROR, not E23), while the typed exception does (E23): the arm is reached
    //      by the exception and not by string coincidence.
    // TA2: a coincidental phrase elsewhere in the system must not be mistaken for a resampler refusal (nor the reverse).
    // TA3: the dispatcher's class-keyed arms (the Doubted Tongue / DSDIFF precedent): typed refusal by class, never by sentence.
    @Test
    fun `the arm is reached by the exception class not by its sentence`() {
        val typed = ResamplerBuildRefusedException(AdmissionReason.RESAMPLER_MEMORY_CEILING, 44_101, 192_001)
        val viaClass = SessionCreationDispatcher.humanizeSessionError(typed)
        val viaWords = SessionCreationDispatcher.humanizeSessionError(IllegalStateException(typed.message))
        assertEquals(ErrorCode.SKIP_UNSUPPORTED, viaClass.code)
        assertEquals(ErrorCode.PLAYBACK_ERROR, viaWords.code)
    }
}
