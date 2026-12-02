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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.diagnostics.ChannelBalanceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.ConvolverDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.DvcDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DynamicTruthSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.EqDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.IronFurnaceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.RoomBuildFailure
import com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.ui.components.roomBuildFailureLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Anchored Ceiling G2b: the failure fact's carry chain (dynamic state -> projectConvolverRow -> ConvolverRowUiState) and the card's stage gate.
 * The composable cannot run on the JVM (RenderPipelineCardTranscodeRowSourceGrepTest header): the label function is called directly and the gate is a source pin.
 */
class RoomBuildFailureRowTest {

    private fun snap(failure: RoomBuildFailure?, master: Boolean = false) = ClassificationInputSnapshot(
        structural = StructuralTruth(
            outputSampleRateHz = 48_000, outputBitDepth = 24, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
            pipelineDomain = PipelineDomain.FLOAT32, sourceSampleRateHz = 48_000, channelTransforms = emptyList(), resamplerMode = null, resampleRatio = null,
            fidelityPolicy = FidelityPolicy.WIDE, dsdTransportOverride = DsdTransportOverride.DEFAULT, dvcEnabled = false, dspChain = listOf(DspStage.CONVOLVER),
        ),
        dynamic = DynamicTruthSnapshot(
            eq = EqDynamicState(masterEnabled = false),
            convolver = ConvolverDynamicState(masterEnabled = master, roomBuildFailure = failure),
            dvc = DvcDynamicState(gainDb = 0f), channelBalance = ChannelBalanceDynamicState(leftDb = 0f, rightDb = 0f),
            ironFurnace = IronFurnaceDynamicState(filterMode = ResamplerFilterMode.MATHEMATICAL),
        ),
        version = 1L,
    )

    /**
     * TA1 (what tested): projectConvolverRow carries the fact unchanged: BUILD at 352,800 and REFIT at 48,000 arrive as the same RoomBuildFailure on the row (masterEnabled false); a snapshot with
     *   none yields null (a successful build produces none). The label states the formatted rate (352,800 -> "352.8 kHz", 48,000 -> "48 kHz") and the two reasons read differently.
     * TA2 (user-observable): the Convolver row names the rate at which the room failed and why.
     * TA3 (semantics): AC-I6 / section 16 (ConvolverDynamicState -> projectConvolverRow -> ConvolverRowUiState).
     */
    @Test
    fun `the row carries the failure fact and the label names rate and reason`() {
        val b = RoomBuildFailure(352_800, RoomBuildFailure.Reason.BUILD)
        val r = RoomBuildFailure(48_000, RoomBuildFailure.Reason.REFIT)
        assertEquals(b, projectConvolverRow(snap(b)).roomBuildFailure)
        assertEquals(r, projectConvolverRow(snap(r)).roomBuildFailure)
        assertNull(projectConvolverRow(snap(null)).roomBuildFailure)
        assertNull(projectConvolverRow(snap(null, master = true)).roomBuildFailure)
        assertEquals("not built at 352.8 kHz: the native build failed", roomBuildFailureLabel(b))
        assertEquals("not built at 48 kHz: its IR could not be fitted", roomBuildFailureLabel(r))
        assertNotEquals(roomBuildFailureLabel(b.copy(rateHz = 48_000)), roomBuildFailureLabel(r))
    }

    /**
     * TA1 (what tested): the CONVOLUTION stage gate, as text: the failure stage opens on a PCM render with the fact set and no built room (`pcmRender != null && roomBuildFailure != null && !...masterEnabled`),
     *   states one "Room" row from roomBuildFailureLabel, and precedes the ordinary masterEnabled stage (the row is stated even with no processor).
     * TA2 / TA3: AC-I6 ("never hidden"; the gate must also open on the failure fact).
     */
    @Test
    fun `the stage opens on the failure fact with no processor`() {
        val t = listOf(File("src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt"), File("app/src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt"))
            .first { it.exists() }.readText().replace("\r\n", "\n")
        val gate = t.indexOf("pcmRender != null && roomBuildFailure != null && !convolverRowUiState.masterEnabled")
        assertTrue("failure gate present", gate > 0)
        val stage = t.indexOf("PipelineStage(\"CONVOLUTION\")", gate)
        val row = t.indexOf("PipelineRow(\"Room\", roomBuildFailureLabel(roomBuildFailure))", gate)
        val normal = t.indexOf("pcmRender != null && convolverRowUiState.masterEnabled", gate)
        assertTrue(stage in gate until row && row < normal)
    }

    private fun main(rel: String): String =
        listOf(File("src/main/java/com/voxmachinaaudio/player/$rel"), File("app/src/main/java/com/voxmachinaaudio/player/$rel"))
            .first { it.exists() }.readText().replace("\r\n", "\n")

    /**
     * TA1 (what tested): the live and session-build call sites, as text (the device test RoomBuildFailureEntrypointInstrumentedTest executes the manager's arms; this pins them where a JVM run can).
     *   DspChainManager.launchConvolverBuild: the null re-fit arm (`irForSession == null`) calls failConvolverBuild with `sampleRate` and Reason.REFIT; the catch calls it with `sampleRate` and Reason.BUILD;
     *   REFIT's call precedes BUILD's and each appears once. The session build (DspChainManager.buildSessionConvolver, executed by RoomBuildFailureSessionBuildInstrumentedTest): the re-fit at `sampleRateHz`,
     *   the null arm records REFIT at `sampleRateHz` BEFORE it returns that fact, the catch records BUILD before it returns that fact, REFIT first. SessionCreationDispatcher calls it exactly once with
     *   `ctx.spec.sampleRateHz` and `ctx.spec.channelCount`, takes processor and failure from its result, and records nothing itself. Swapping the reasons or passing another rate fails.
     * TA2 / TA3: AC-I6; section 17 (Logis P1-2).
     */
    @Test
    fun `the live and session-build arms pass the session rate and the right reason`() {
        val m = main("engine/dsp/DspChainManager.kt")
        val refit = "failConvolverBuild(gen, existing, session, sampleRate, ir.rawSamples, RoomBuildFailure.Reason.REFIT)"
        val build = "failConvolverBuild(gen, existing, session, sampleRate, ir.rawSamples, RoomBuildFailure.Reason.BUILD)"
        assertEquals(1, Regex(Regex.escape(refit)).findAll(m).count())
        assertEquals(1, Regex(Regex.escape(build)).findAll(m).count())
        val nullArm = m.indexOf("if (irForSession == null) {")
        assertTrue(nullArm in 0 until m.indexOf(refit) && m.indexOf(refit) < m.indexOf("} catch (t: Throwable) {", nullArm) && m.indexOf("} catch (t: Throwable) {", nullArm) < m.indexOf(build))
        // The session-build arm now lives in DspChainManager.buildSessionConvolver (cure round, P1-2 seam); the dispatcher calls it once at the session's rate.
        val s = m.substring(m.indexOf("internal fun buildSessionConvolver("))
        val sNull = s.indexOf("if (irForSession == null) {")
        val sRefitFact = s.indexOf("RoomBuildFailure(sampleRateHz, RoomBuildFailure.Reason.REFIT)")
        val sRefitRecord = s.indexOf("recordRoomBuildFailure(failure.rateHz, failure.reason,")
        val sRefitReturn = s.indexOf("SessionRoomBuild(null, failure, failedIr.rawSamples)")
        val sCatch = s.indexOf("} catch (t: Throwable) {")
        val sBuildFact = s.indexOf("RoomBuildFailure(sampleRateHz, RoomBuildFailure.Reason.BUILD)")
        val sBuildRecord = s.indexOf("recordRoomBuildFailure(failure.rateHz, failure.reason,", sCatch)
        val sBuildReturn = s.indexOf("SessionRoomBuild(null, failure, failedIr.rawSamples)", sCatch)
        assertTrue("the re-fit is at the session rate", s.indexOf("reresampleIrIfNeeded(ir, sampleRateHz)") in 0 until sNull)
        assertTrue("REFIT recorded before its return, before the catch; BUILD recorded before its return, in the catch",
            sNull in 0 until sRefitFact && sRefitFact < sRefitRecord && sRefitRecord < sRefitReturn && sRefitReturn < sCatch && sCatch < sBuildFact && sBuildFact < sBuildRecord && sBuildRecord < sBuildReturn)
        val d = main("engine/session/SessionCreationDispatcher.kt")
        assertEquals("the dispatcher builds the session room in one call", 1, Regex(Regex.escape("dspChainManager.buildSessionConvolver(")).findAll(d).count())
        val call = d.substring(d.indexOf("dspChainManager.buildSessionConvolver("), d.indexOf("val roomBuildFailure = roomBuild.failure"))
        assertTrue("at the session's rate", call.contains("sampleRateHz = ctx.spec.sampleRateHz,"))
        assertTrue("at the session's channel count", call.contains("channelCount = ctx.spec.channelCount,"))
        assertTrue(call.contains("val convolverProc = roomBuild.processor"))
        assertTrue("the dispatcher records no failure of its own", !d.contains("recordRoomBuildFailure("))
    }
}
