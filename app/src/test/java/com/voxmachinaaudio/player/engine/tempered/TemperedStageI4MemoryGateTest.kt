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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.audio.assay.AssayCascade
import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.assay.KotlinRealFft
import com.voxmachinaaudio.player.audio.assay.LoudnessAccumulator
import com.voxmachinaaudio.player.audio.assay.TruePeakInterpolator
import com.voxmachinaaudio.player.audio.tempered.PunchFollower
import com.voxmachinaaudio.player.audio.tempered.SubOctaveSynthesiser
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.CrossfadeWindow
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedRow
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The memory kind (the Concillium) and the gate kind (the Errant).
 * I4 (execution doc §5.4-1, G3b; tier 2 is the phase-halving divider since G3d): the output's 4x true peak stays within `B·H_t` (so
 * within `P_full`) from rest and after a mid-track reset, over a sample of every rate family 8 k ... 768 k and every corner, with the
 * stress gains `a` = +2.98 and -0.749, sigma = 2 and tier 3 at the 3 dB cost; one test per kind per corner.
 * TA1: the kinds named by the class, each at the four admissible corners, from rest and at 16 (24 for the gate kind) mid-track reset
 * phases, each run on past the settle window, tier 3's fade and 125 ms of the shaping in force; the margins are reported.
 * TA2: the three tiers together never push a track above its own peak, from the first sample or after a seek.
 * TA3: the peak bound within G1's net margin of 0.012 dB (`STAGE_NET_MARGIN_DB`), `B` from the production resolver's own bound terms
 * (`TemperedResolution.synthesisBoundTerm`, `shapingBoundTerm`), the invariant I4 of the Build doc §5.4-1.
 */
class TemperedStageI4MemoryGateTest : TemperedStageTestBase() {
    // The memory kind: the loud bass that stops dead before quiet kicks, reset at 16 phases, five of them just before the stop.
    @Test fun `I4 - the loud bass then quiet kicks at corner 50 stays within the bound after a mid-track reset at 16 phases`() = i4Corner("loud bass then quiet kicks", StageStress.LOUD_BASS_STOP_KICKS, 50.0, { STAGE_BASS_STOP_S })
    @Test fun `I4 - the loud bass then quiet kicks at corner 63 stays within the bound after a mid-track reset at 16 phases`() = i4Corner("loud bass then quiet kicks", StageStress.LOUD_BASS_STOP_KICKS, 63.0, { STAGE_BASS_STOP_S })
    @Test fun `I4 - the loud bass then quiet kicks at corner 80 stays within the bound after a mid-track reset at 16 phases`() = i4Corner("loud bass then quiet kicks", StageStress.LOUD_BASS_STOP_KICKS, 80.0, { STAGE_BASS_STOP_S })
    @Test fun `I4 - the loud bass then quiet kicks at corner 100 stays within the bound after a mid-track reset at 16 phases`() = i4Corner("loud bass then quiet kicks", StageStress.LOUD_BASS_STOP_KICKS, 100.0, { STAGE_BASS_STOP_S })

    /**
     * The gate kind (the Errant's (2)): a band-centre tone faded in over 4 s, reset at 24 phases through the fade and
     * the hold, every sampled rate, one test per corner: I4 holds. The rate sample stops at 384 kHz for this kind
     * (declared): the 4 s fade and 24 phases at 768 kHz alone would take a test past its 30 s ceiling, and the gate is
     * rate-free in seconds (`SubOctaveSynthesiserTest` pins it to 768 kHz).
     */
    private fun i4Gate(corner: Double) =
        i4Corner("band-centre tone, 4 s fade-in", StageStress.BAND_TONE_FADE_IN, corner, { STAGE_BAND_FADE_S + 0.5 }, 24, STAGE_I4_RATES.filter { it <= 384_000 }.toIntArray())

    @Test fun `I4 - the band-centre tone fading in at corner 50 stays within the bound after a mid-track reset at 24 phases`() = i4Gate(50.0)
    @Test fun `I4 - the band-centre tone fading in at corner 63 stays within the bound after a mid-track reset at 24 phases`() = i4Gate(63.0)
    @Test fun `I4 - the band-centre tone fading in at corner 80 stays within the bound after a mid-track reset at 24 phases`() = i4Gate(80.0)
    @Test fun `I4 - the band-centre tone fading in at corner 100 stays within the bound after a mid-track reset at 24 phases`() = i4Gate(100.0)
}
