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
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.RegimeSelectionSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Rite of the Concordant Postures, G2 (Logis P0-1, Scrutator P1-1): the wiring proof for the session policy witness at the
 * ViewModel boundary. The pure rows prove `sessionPolicyOf`; nothing else proves that the snapshot's structural truth actually
 * REACHES `StaticDiagnostics.structural` through `launchStaticDiagnosticsCollector`. A collector that dropped the `structural`
 * flow would pass every pure row yet leave the seam open (the probe's WIDE stamp winning). Drives the production collector with a
 * fake structural flow. Single [UnconfinedTestDispatcher], per the sibling idiom (`PlaybackViewModelTranscodeVerdictWiringTest`).
 * That the PRODUCTION call site feeds `eng.classificationInputFlow` is pinned by source in `SessionPolicyWitnessSourcePinTest`.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelStructuralWiringTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun render() = RenderTruth.PcmRender(
        outputSampleRateHz = 48_000, outputBitDepth = 24, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
        resamplerMode = null, resampleRatio = null, channelTransforms = emptyList(), headroomDb = null,
        fidelity = RenderFidelity.LOSSLESS_PROCESSING, pipelineDomain = PipelineDomain.FLOAT32,
    )

    private fun structural(policy: FidelityPolicy, rate: Int = 48_000) = StructuralTruth(
        outputSampleRateHz = rate, outputBitDepth = 24, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
        pipelineDomain = PipelineDomain.FLOAT32, sourceSampleRateHz = rate, channelTransforms = emptyList(),
        resamplerMode = null, resampleRatio = null, fidelityPolicy = policy, dsdTransportOverride = DsdTransportOverride.DEFAULT,
        dvcEnabled = false, dspChain = listOf(DspStage.SOURCE_DECODE),
    )

    private fun device(stamp: FidelityPolicy) = DeviceDiagnostics(
        vendorId = 1, productId = 2, deviceName = "Test DAC", audioSpecVersion = 0x0200, altSettingCount = 1,
        chosenAltSetting = 1, endpointAddress = 1, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS,
        clockRangeQuerySucceeded = true, setCurSucceeded = true, discoveredSampleRates = setOf(48_000), scanLog = emptyList(),
        regimeSelection = RegimeSelectionSnapshot(
            policy = stamp, selected = true, chosenAlternateSetting = 1, chosenBitResolution = 24, chosenSubslotSize = 3,
            chosenPayloadFormat = "S24_3LE", descriptorBitDepth = 24, principle = "TEST", rejectionReason = null,
            totalCandidates = 1, admittedCandidates = 1, excludedCandidates = 0, selectionLog = emptyList(),
            realizedCase = AdmissionCase.NATIVE,
        ),
    )

    /**
     * TA1 (what tested): the production `launchStaticDiagnosticsCollector` driven with a diagnostics flow (PcmRender, device
     *   stamped WIDE: a scan-probe's stamp) beside a structural flow holding a BIT_PERFECT snapshot of the same output format:
     *   `staticDiagnostics.value.structural` is that very snapshot, `sessionPolicy` is BIT_PERFECT, `sessionLockedByCreed` is
     *   false, and the production `deriveSessionConditions(...).isBitPerfect` (the lock) is true. Then the snapshot is cleared
     *   (the stamp WIDE returns, the lock releases), re-published as SOURCE_MATCHING, and replaced by one of another rate
     *   (rejected: the stamp stands).
     * TA2 (user-observable): on the first track after attach (probe stamp WIDE, build Bit Perfect) the lockouts hold and the
     *   Annex reel is the Bypass; when the snapshot goes, the lockout releases with it; a late or stale snapshot never
     *   re-locks a session it does not belong to.
     * TA3 (semantics): Concordant Postures C1 and the G2 named seam (Logis P0-1, Scrutator P1-1; "Witness-only in G2"): the
     *   collector must combine the structural flow into `StaticDiagnostics`; `StructuralTruth.fidelityPolicy` is the
     *   build-truthful base (`SessionFactory`, from `assemblyPolicy`); session lock base (`architecture.md` ~:801).
     */
    @Test
    fun `the collector carries the snapshot into StaticDiagnostics and the build policy beats the probe stamp`() =
        runTest(testDispatcher) {
            val vm = PlaybackViewModel()
            val diagnostics = MutableStateFlow(PlaybackDiagnostics(render = render(), device = device(FidelityPolicy.WIDE)))
            val structuralFlow = MutableStateFlow<StructuralTruth?>(null)
            vm.launchStaticDiagnosticsCollector(diagnostics = diagnostics, structural = structuralFlow)
            advanceUntilIdle()

            assertNull(vm.staticDiagnostics.value.structural)
            assertEquals("no snapshot: the stamp is all there is", FidelityPolicy.WIDE, vm.staticDiagnostics.value.sessionPolicy)
            assertFalse(deriveSessionConditions(vm.staticDiagnostics.value, isReservoir = false).isBitPerfect)

            val bp = structural(FidelityPolicy.BIT_PERFECT)
            structuralFlow.value = bp
            advanceUntilIdle()
            val held = vm.staticDiagnostics.value
            assertSame("the snapshot reaches StaticDiagnostics", bp, held.structural)
            assertEquals(FidelityPolicy.BIT_PERFECT, held.sessionPolicy)
            assertFalse(held.sessionLockedByCreed)
            assertTrue("the BP lock holds", deriveSessionConditions(held, isReservoir = false).isBitPerfect)

            structuralFlow.value = null
            advanceUntilIdle()
            assertEquals(FidelityPolicy.WIDE, vm.staticDiagnostics.value.sessionPolicy)
            assertFalse("the lock releases with the snapshot", deriveSessionConditions(vm.staticDiagnostics.value, isReservoir = false).isBitPerfect)

            structuralFlow.value = structural(FidelityPolicy.SOURCE_MATCHING)
            advanceUntilIdle()
            assertEquals(FidelityPolicy.SOURCE_MATCHING, vm.staticDiagnostics.value.sessionPolicy)

            structuralFlow.value = structural(FidelityPolicy.BIT_PERFECT, rate = 96_000)
            advanceUntilIdle()
            assertEquals("a snapshot of another output is not this render's", FidelityPolicy.WIDE, vm.staticDiagnostics.value.sessionPolicy)
        }
}
