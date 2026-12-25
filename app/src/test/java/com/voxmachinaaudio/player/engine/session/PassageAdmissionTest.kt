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

import com.voxmachinaaudio.player.common.PassageAdmission
import com.voxmachinaaudio.player.common.PassageSourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Passage's cost-ceiling table (Rite of the Woven Passage, G1a; "Cap at admission"; the lock's
 * "Close loop, open G1a" delegated item 2). Pure JVM; no declared fake.
 */
class PassageAdmissionTest {

    private val dsd256 = 11_289_600
    private val dsd512 = 22_579_200
    private val k705 = 705_600
    private val k768 = 768_000

    /**
     * TA1 (what tested): Calls PassageAdmission.admits with the benched envelope's edge cases:
     *   (DSD, DSD256 bit rate, 705.6 kHz), (DSD, DSD256, 768 kHz), (PCM, 384 kHz, 384 kHz),
     *   (PCM, 384 kHz, 768 kHz), (PCM, 705.6 kHz, 705.6 kHz), (PCM, 705.6 kHz, 768 kHz), a plain
     *   44.1 kHz pair and (DSD64, 176.4 kHz); asserts each returns true.
     *
     * TA2 (user-observable): A listener on Wide with a crossfade length set, playing a PCM or DSD up to
     *   DSD256 to a DAC at up to 768 kHz, is offered the crossfade between tracks (the pair is not
     *   silently refused), as the benched envelope promises.
     *
     * TA3 (semantics): Preserves the G0 bench envelope in the lock's "Close loop, open G1a" delegation
     *   (every case SUSTAINED up to DSD256 -> 705.6 kHz) and its CII-6 extension to a 768 kHz output
     *   (every case SUSTAINED on the G8, 2026-11-11): pairs inside it are admitted.
     */
    @Test
    fun `admission admits every pair at or inside the benched envelope`() {
        assertTrue(PassageAdmission.admits(PassageSourceKind.DSD, dsd256, k705))
        assertTrue(PassageAdmission.admits(PassageSourceKind.DSD, dsd256, k768))
        assertTrue(PassageAdmission.admits(PassageSourceKind.PCM, 384_000, 384_000))
        assertTrue(PassageAdmission.admits(PassageSourceKind.PCM, 384_000, k768))
        assertTrue(PassageAdmission.admits(PassageSourceKind.PCM, k705, k705))
        assertTrue(PassageAdmission.admits(PassageSourceKind.PCM, k705, k768))
        assertTrue(PassageAdmission.admits(PassageSourceKind.PCM, 44_100, 44_100))
        assertTrue(PassageAdmission.admits(PassageSourceKind.DSD, 2_822_400, 176_400))
    }

    /**
     * TA1 (what tested): Calls PassageAdmission.admits one step beyond each bound: output 768 kHz+1
     *   with an admitted source (PCM and DSD256); a DSD512 source and a DSD256+1 source with an admitted
     *   output; a PCM source of 705.6 kHz+1 (also into 768 kHz); and a DSD512 source with a 768 kHz
     *   output; asserts each returns false.
     *
     * TA2 (user-observable): A pair the engine has not been measured to sustain (an output above
     *   768 kHz, a PCM source above 705.6 kHz, or a source above DSD256) plays gapless with no
     *   crossfade, never a half-sustained mix that could glitch or starve the DAC.
     *
     * TA3 (semantics): Preserves "pairs outside it are refused until CII-6 measures them" (lock,
     *   "Close loop, open G1a") and CII-0's cost-ceiling term: a pair over it plays no crossfade.
     */
    @Test
    fun `admission refuses every pair beyond the benched envelope`() {
        assertFalse(PassageAdmission.admits(PassageSourceKind.PCM, 384_000, k768 + 1))
        assertFalse(PassageAdmission.admits(PassageSourceKind.DSD, dsd256, k768 + 1))
        assertFalse(PassageAdmission.admits(PassageSourceKind.DSD, dsd512, k705))
        assertFalse(PassageAdmission.admits(PassageSourceKind.DSD, dsd256 + 1, k705))
        assertFalse(PassageAdmission.admits(PassageSourceKind.PCM, k705 + 1, k705))
        assertFalse(PassageAdmission.admits(PassageSourceKind.PCM, k705 + 1, k768))
        assertFalse(PassageAdmission.admits(PassageSourceKind.DSD, dsd512, k768))
    }

    /**
     * TA1 (what tested): Calls PassageAdmission.admits with a zero or negative source rate or output rate
     *   for both kinds; asserts false. Also pins the three published constants.
     *
     * TA2 (user-observable): A pair whose rate is not yet known never gets a crossfade by assumption; the
     *   listener hears today's gapless join.
     *
     * TA3 (semantics): Preserves the table's own KDoc: "an unknown source rate is refused: admission is
     *   never assumed" (CII-0 cost ceiling; arch.DSP.1(b) safety posture).
     */
    @Test
    fun `admission refuses unknown rates and pins its constants`() {
        for (kind in PassageSourceKind.values()) {
            assertFalse(PassageAdmission.admits(kind, 0, k705))
            assertFalse(PassageAdmission.admits(kind, -1, k705))
            assertFalse(PassageAdmission.admits(kind, 44_100, 0))
            assertFalse(PassageAdmission.admits(kind, 44_100, -48_000))
        }
        assertEquals(768_000, PassageAdmission.MAX_OUTPUT_RATE_HZ)
        assertEquals(705_600, PassageAdmission.MAX_PCM_SOURCE_RATE_HZ)
        assertEquals(dsd256, PassageAdmission.MAX_DSD_SOURCE_RATE_HZ)
    }
}
