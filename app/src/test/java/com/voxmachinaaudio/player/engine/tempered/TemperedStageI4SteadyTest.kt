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
 * The steady set (Logis P0): a fading-in 60 Hz bass and a steady one.
 * I4 (execution doc §5.4-1, G3b; tier 2 is the phase-halving divider since G3d): the output's 4x true peak stays within `B·H_t` (so
 * within `P_full`) from rest and after a mid-track reset, over a sample of every rate family 8 k ... 768 k and every corner, with the
 * stress gains `a` = +2.98 and -0.749, sigma = 2 and tier 3 at the 3 dB cost; one test per kind per corner.
 * TA1: the kinds named by the class, each at the four admissible corners, from rest and at 16 (24 for the gate kind) mid-track reset
 * phases, each run on past the settle window, tier 3's fade and 125 ms of the shaping in force; the margins are reported.
 * TA2: the three tiers together never push a track above its own peak, from the first sample or after a seek.
 * TA3: the peak bound within G1's net margin of 0.012 dB (`STAGE_NET_MARGIN_DB`), `B` from the production resolver's own bound terms
 * (`TemperedResolution.synthesisBoundTerm`, `shapingBoundTerm`), the invariant I4 of the Build doc §5.4-1.
 */
class TemperedStageI4SteadyTest : TemperedStageTestBase() {
    @Test fun `I4 - the fading-in bass at corner 50 stays within the bound from rest and after a mid-track reset at 16 phases`() = i4Corner("fading-in bass", StageStress.FADE_IN_BASS, 50.0, { STAGE_FADE_IN_S + 1.0 })
    @Test fun `I4 - the fading-in bass at corner 63 stays within the bound from rest and after a mid-track reset at 16 phases`() = i4Corner("fading-in bass", StageStress.FADE_IN_BASS, 63.0, { STAGE_FADE_IN_S + 1.0 })
    @Test fun `I4 - the fading-in bass at corner 80 stays within the bound from rest and after a mid-track reset at 16 phases`() = i4Corner("fading-in bass", StageStress.FADE_IN_BASS, 80.0, { STAGE_FADE_IN_S + 1.0 })
    @Test fun `I4 - the fading-in bass at corner 100 stays within the bound from rest and after a mid-track reset at 16 phases`() = i4Corner("fading-in bass", StageStress.FADE_IN_BASS, 100.0, { STAGE_FADE_IN_S + 1.0 })

    @Test fun `I4 - the steady bass at corner 50 stays within the bound from rest and after a mid-track reset at 16 phases`() = i4Corner("steady bass", StageStress.STEADY_BASS, 50.0, { STAGE_FADE_IN_S + 1.0 })
    @Test fun `I4 - the steady bass at corner 63 stays within the bound from rest and after a mid-track reset at 16 phases`() = i4Corner("steady bass", StageStress.STEADY_BASS, 63.0, { STAGE_FADE_IN_S + 1.0 })
    @Test fun `I4 - the steady bass at corner 80 stays within the bound from rest and after a mid-track reset at 16 phases`() = i4Corner("steady bass", StageStress.STEADY_BASS, 80.0, { STAGE_FADE_IN_S + 1.0 })
    @Test fun `I4 - the steady bass at corner 100 stays within the bound from rest and after a mid-track reset at 16 phases`() = i4Corner("steady bass", StageStress.STEADY_BASS, 100.0, { STAGE_FADE_IN_S + 1.0 })
}
