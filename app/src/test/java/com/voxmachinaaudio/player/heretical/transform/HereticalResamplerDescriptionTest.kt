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

package com.voxmachinaaudio.player.heretical.transform

import com.voxmachinaaudio.player.heretical.native.ResamplerDescription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Even Interval, G1-A act 3 fixup (P1-A), heretical lane: the mirror's ceiling arithmetic and the refusal-reason table,
 * the parts of the mirror that need no native library. The heretical bridge object loads the transport library in its static
 * initialiser, so its `parseDescription` and `ceilingExceeded` cannot run on the JVM; they are exercised on a device by
 * `HereticalHotSwappableResamplerSourceSwapWitnessTest` (androidTest), against the real `nativeDescribe`.
 *
 * Every test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per
 * Doctrine/test_attestation_charter.md.
 */
class HereticalResamplerDescriptionTest {

    private val mb = 1024L * 1024L

    // TA1: ResamplerDescription(status 2, ...) exceeds the ceiling (the native refusal), whatever its figures; an ok description whose working set (30 MB, AT its channel count) is under the
    //      32 MB ceiling does not exceed and one at 34 MB does; a ceilingBytes of 0 (unknown) never exceeds on arithmetic alone; a status that is not a memory refusal (status 1, the typed refusal
    //      of an invalid conversion -- the retired status 3 no longer exists) is NOT a ceiling refusal; the minimum-phase case (working set under the ceiling, status 2) is a ceiling excess.
    // TA2: the lane's admission decides which tracks the Wayward lane refuses: an arithmetic slip admits an unplayable pair or refuses a playable one, and a typed refusal read as a memory
    //      refusal would tell the listener the wrong cause for a skipped track.
    // TA3: mirror of the engine lane's ResamplerDescription.exceedsCeiling (SourceAdmissionPolicyResamplerCeilingTest); F-RS-G; resampler_cascade.h Status (1 = the typed refusal, 2 = the
    //      SOLE memory-refusal signal).
    @Test
    fun `the mirror's ceiling arithmetic matches the engine lane's`() {
        val refused = ResamplerDescription(status = 2, workingSetBytes = 40 * mb, perChannelBytes = mb, ceilingBytes = 32 * mb)
        assertTrue(refused.exceedsCeiling())
        val ok = ResamplerDescription(status = 0, workingSetBytes = 30 * mb, perChannelBytes = 2 * mb, ceilingBytes = 32 * mb)
        assertFalse(ok.exceedsCeiling())
        val tooBig = ResamplerDescription(status = 0, workingSetBytes = 34 * mb, perChannelBytes = 2 * mb, ceilingBytes = 32 * mb)
        assertTrue(tooBig.exceedsCeiling())
        val unknownCeiling = ResamplerDescription(status = 0, workingSetBytes = 900 * mb, perChannelBytes = mb, ceilingBytes = 0)
        assertFalse(unknownCeiling.exceedsCeiling())
        val minPhaseRefusal = ResamplerDescription(status = 2, workingSetBytes = 20 * mb, perChannelBytes = mb, ceilingBytes = 32 * mb, peakBuildBytes = 50 * mb)
        assertTrue("the minimum-phase build-peak refusal arrives as status 2 and is a ceiling excess", minPhaseRefusal.exceedsCeiling())
        val typedRefusal = ResamplerDescription(status = 1, workingSetBytes = 0, perChannelBytes = 0, ceilingBytes = 32 * mb)
        assertFalse("status 1 is the typed refusal of an invalid conversion, not a memory ceiling", typedRefusal.exceedsCeiling())
    }

    // TA1: the heretical reasons are exactly MEMORY_CEILING and BUILD_FAILED with the engine lane's two phrases, and the exception's
    //      sentence names both rates and the reason's phrase.
    // TA2: the Wayward lane's rejection text must say which cause stopped the track.
    // TA3: mirror of audio/transform/ResamplerBuildRefusedException (complete segregation: no shared type).
    @Test
    fun `the lane's refusal reasons and sentences mirror the engine lane's`() {
        assertEquals(listOf("MEMORY_CEILING", "BUILD_FAILED"), ResamplerRefusalReason.entries.map { it.name })
        assertEquals("resampler memory ceiling", ResamplerRefusalReason.MEMORY_CEILING.message)
        assertEquals("resampler could not be built", ResamplerRefusalReason.BUILD_FAILED.message)
        val e = ResamplerBuildRefusedException(ResamplerRefusalReason.MEMORY_CEILING, 44_101, 192_001)
        assertEquals("The sample-rate conversion from 44101 Hz to 192001 Hz would take more memory than the resampler may hold, so it was not played.", e.message)
        val f = ResamplerBuildRefusedException(ResamplerRefusalReason.BUILD_FAILED, 44_101, 192_001)
        assertEquals("The sample-rate conversion from 44101 Hz to 192001 Hz could not be built, so it was not played.", f.message)
    }
}
