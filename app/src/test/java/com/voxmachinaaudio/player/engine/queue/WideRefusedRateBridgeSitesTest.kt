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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdByteSource
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.session.WideDispatcherShell
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Second Coda of the Wide Measure, I4/I6: the refused-rate consult at the QueueEventBridge's classify sites, each driven
 * through production code with the connection's refused set seeded (`provisionalRejectedRates = {96,000}`) under a Wide
 * 96k/16 target on a PCM-ONLY DAC playing a DSD file (the PcmFallback route, where the Wide rate is consumed). Sites:
 * the cold-start classify (`executeQueueStartTrack`, the call shared by the DSD and PCM branches) and the DSD classify
 * (`classifyDsdRegime`, reached by reflection: it is the private helper every DSD prewarm and payload builder uses).
 * Each case carries its own control (empty refused set gives the chosen 96,000 Hz) so a pass cannot be an accident of
 * the DAC. DECLARED fakes (TA3): the allocated bridge and dispatcher shells, the DAC descriptors, the DoP payload over
 * an empty stream. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class WideRefusedRateBridgeSitesTest {

    private val dsd64Info = DsdStreamInfo(
        sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L * 300, dsdRate = DsdRate.DSD64,
        durationMs = 300_000, blockSizePerChannel = 4096, dataOffset = 92, dataSize = 2_822_400L * 300 / 8 * 2,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL, bitOrder = DsdBitOrder.LSB_FIRST,
    )
    private val pcmOnly: DescriptorProfile = TestProfiles.alt1S16().copy(sampleRates = setOf(48_000, 96_000, 192_000))
    private val chosen = WideOutputTarget(96_000, 16)
    private val scope = CoroutineScope(SupervisorJob())
    private var shell: WideDispatcherShell? = null

    @After fun tearDown() { shell?.scope?.cancel(); scope.cancel() }

    private fun shellFor(refused: Set<Int>): WideDispatcherShell {
        val profiles = listOf(pcmOnly)
        val baseline = (RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2, policy = FidelityPolicy.WIDE,
            sourceFormat = SourceFormat(48_000, 2, 24), codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected).streamSpec
        return WideDispatcherShell(
            profiles = profiles,
            scanner = ScannerResult(profiles = profiles, logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = baseline, live = chosen, dsdInfo = dsd64Info,
        ).also {
            shell = it
            it.usb.provisionalRejectedRates = refused
        }
    }

    private fun coldStartSelection(refused: Set<Int>): RegimeSelection.Selected {
        val s = shellFor(refused)
        val classified = CountDownLatch(1)
        val bridge = WideBridgeRig.bridgeOver(s, scope, chosen, onOverrideWrite = { classified.countDown() })
        val command = QueueCommand.StartTrack(
            request = OneFilePlaybackRequest(id = 1, uriString = "file:///a.dsf", displayName = "A"),
            payload = SessionPayload.DopPayload(DsdByteSource(java.io.ByteArrayInputStream(ByteArray(0)), dsd64Info), dsd64Info, DsdRate.DSD64),
            generation = 99L, // stale on purpose: the cold start discards after the classify
        )
        QueueEventBridge::class.java.getDeclaredMethod("executeQueueStartTrack", QueueCommand.StartTrack::class.java)
            .also { it.isAccessible = true }.invoke(bridge, command)
        assertTrue("the cold start classified", classified.await(10, TimeUnit.SECONDS))
        return s.regime as RegimeSelection.Selected
    }

    /**
     * TA1 (what tested): Runs the real bridge cold start of a DSD64 track on a PCM-only DAC under Wide 96k/16, twice:
     *   with an empty refused set (control) and with the connection's refused set {96,000}. Requires the control selection
     *   at 96,000 Hz and the refused one NOT at 96,000 Hz, while the selection still carries the un-neutralized chosen
     *   pair as its snapshot (the latch compares against the capture).
     * TA2 (user-observable): After the DAC refused a clock switch to 96 kHz, the next track that starts is prepared at the
     *   Auto rate, never at the rate the DAC just refused: no silence, no failed switch retried every track.
     * TA3 (semantics): Second Coda I4 (a refused Wide rate is never opened; the cold-start classify consults the
     *   connection's refused set) and I3 (the snapshot is the capture).
     */
    @Test
    fun `the cold start classify never selects a rate the connection refused`() {
        val control = coldStartSelection(emptySet())
        assertEquals("control: the chosen rate is opened", 96_000, control.streamSpec.sampleRateHz)
        val refused = coldStartSelection(setOf(96_000))
        assertNotEquals("the refused rate is not opened", 96_000, refused.streamSpec.sampleRateHz)
        assertEquals("the snapshot is the un-neutralized capture", chosen, refused.wideOutputTargetSnapshot)
    }

    /**
     * TA1 (what tested): Calls the bridge's private DSD classify (`classifyDsdRegime`) for a DSD64 file on a PCM-only
     *   DAC under Wide 96k/16 twice: refused set empty (control) and {96,000}. Requires 96,000 Hz for the control and a
     *   different rate for the refused connection.
     * TA2 (user-observable): The DSD tracks queued after a refused rate are prepared (prewarmed, gapless) at a rate the
     *   DAC accepts.
     * TA3 (semantics): Second Coda I4 at the DSD classify site (every DSD prewarm and payload builder shares it).
     */
    @Test
    fun `the dsd classify never selects a rate the connection refused`() {
        fun rateFor(refused: Set<Int>): Int {
            val s = shellFor(refused)
            val bridge = WideBridgeRig.bridgeOver(s, scope, chosen)
            // Chosen Measure G1: `classifyDsdRegime` gains the scan-baseline input (I-3). Its exact shape is the
            // Fabricator's, so the arguments are bound BY TYPE: (DsdStreamInfo, DsdRate, WideOutputTarget) and any Int
            // parameter receives the 48 kHz scan baseline; a parameter of another type fails the test loudly.
            val m = QueueEventBridge::class.java.declaredMethods.single { it.name == "classifyDsdRegime" }
                .also { it.isAccessible = true }
            val args = m.parameterTypes.map { t ->
                when (t) {
                    DsdStreamInfo::class.java -> dsd64Info
                    DsdRate::class.java -> DsdRate.DSD64
                    WideOutputTarget::class.java -> chosen
                    Int::class.javaPrimitiveType, Int::class.javaObjectType -> 48_000
                    else -> error("unexpected classifyDsdRegime parameter type $t: reconcile with the Fabricator")
                }
            }.toTypedArray()
            val result = m.invoke(bridge, *args) as RegimeSelection
            return (result as RegimeSelection.Selected).streamSpec.sampleRateHz
        }
        assertEquals("control", 96_000, rateFor(emptySet()))
        assertNotEquals("refused", 96_000, rateFor(setOf(96_000)))
    }
}
