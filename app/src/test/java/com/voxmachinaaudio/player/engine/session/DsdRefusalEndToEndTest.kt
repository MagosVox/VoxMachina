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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Rite of the Concordant Postures, G1 (D6, Veritas cure C3): the typed DSD refusal END TO END. The real `executeCreateSession` (on the
 * [WideDispatcherShell]) is handed a DoP override spec that the DSP-coercion door must decimate (digital volume ON) on a DAC that cannot be
 * decimated to; the test captures what the listener is told (the coordinator error, typed or plain) and what the rejection ladder records
 * (`recordClassifyRejection`), by replacing those two seams, and asserts the TRUE cause. DECLARED fakes (TA3): those of [WideDispatcherShell].
 */
class DsdRefusalEndToEndTest {

    private var shell: WideDispatcherShell? = null
    private val texts = CopyOnWriteArrayList<String>()
    private val typed = CopyOnWriteArrayList<EngineError>()
    private val recorded = CopyOnWriteArrayList<TrackRejectionReason>()

    @After fun tearDown() { shell?.scope?.cancel() }

    private val meta = SourceMetadata(
        codec = "DSF", codecClass = CodecClass.UNCOMPRESSED, sampleRateHz = 48_000, bitDepth = null, channelCount = 2,
        durationMs = null, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )
    private val dopSpec = StreamSpec(
        sampleRateHz = 176_400, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.DOP_24,
        endpointAddress = 0x01, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 512,
    )

    private fun run(policy: FidelityPolicy, profiles: List<DescriptorProfile>, baseline: Boolean) {
        val s = WideDispatcherShell(
            profiles = profiles,
            scanner = ScannerResult(profiles = profiles, logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = dopSpec.copy(payloadFormat = PayloadFormat.S24_3LE, sampleRateHz = 48_000),
            live = WideOutputTarget.AUTO, policy = policy, dvEnabled = true, sourceMeta = meta,
            dsdInfo = com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo(
                sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L * 300,
                dsdRate = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64, durationMs = 300_000, blockSizePerChannel = 4096,
                dataOffset = 92, dataSize = 2_822_400L * 300 / 8 * 2,
                interleaveMode = com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode.BLOCK_PER_CHANNEL,
                bitOrder = com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST,
            ),
        )
        shell = s
        s.overrideSpec = dopSpec
        if (!baseline) {
            // No scan baseline: the Wide pair has nothing to be named from.
            val f = s.usb.javaClass.getDeclaredField("currentSpec").also { it.isAccessible = true }
            f.set(s.usb, null)
        }
        fun seam(name: String, value: Any?) = SessionCreationDispatcher::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(s.dispatcher, value)
        seam("addCoordinatorError", { m: String -> texts.add(m); Unit })
        seam("addCoordinatorEngineError", { e: EngineError -> typed.add(e); Unit })
        seam("recordClassifyRejection", { r: TrackRejectionReason -> recorded.add(r); null as com.voxmachinaaudio.player.engine.queue.RejectionLadder.TripVerdict? })
        assertTrue("the body terminated", s.createSession())
    }

    private fun told(): String = (texts + typed.map { it.summary + " " + (it.detail ?: "") }).joinToString(" | ")

    /**
     * TA1 (what tested): the real dispatcher under SOURCE_MATCHING with a DoP spec, digital volume ON, and a DAC whose profile list advertises no PCM
     *   rate (empty): the DSP-coercion door cannot name a PCM rate. The ladder records exactly DSD_NO_FALLBACK_RATE; the listener is told the
     *   reason-to-text table's sentence for that reason (the DSD file requires a PCM fallback and the DAC advertises no PCM rates), and NOT the old
     *   fixed "DAC has no PCM rate for ... DSP fallback" text; the session terminates SKIPPED (no session was opened).
     * TA2 (user-observable): a listener who turns on digital volume for a DSD file their DAC cannot decimate to is told the true cause, and the
     *   one-line remedy the text carries, and the track is skipped cleanly.
     * TA3 (semantics): Concordant Postures G1 D6 (the typed refusal reaches the listener through the one reason-to-text table); `charter.B2`
     *   (truth-bearing rejections, no generic text); Veritas cure C3.
     */
    @Test
    fun `a dsd file whose pcm fallback has no advertised rate is refused with that cause`() {
        run(FidelityPolicy.SOURCE_MATCHING, emptyList(), baseline = true)
        assertEquals(listOf(TrackRejectionReason.DSD_NO_FALLBACK_RATE), recorded.toList())
        val expected = SessionCreationDispatcher.humanizeRejection(TrackRejectionReason.DSD_NO_FALLBACK_RATE, meta, "unknown")
        val phrase = "this DAC advertises no PCM rates"
        assertTrue("told the true cause: ${told()}", told().contains(phrase) && expected.contains(phrase))
        assertFalse("not the old fixed text: ${told()}", told().contains("DAC has no PCM rate for"))
        assertEquals("no session was opened", 0, shell!!.opened.size)
    }

    /**
     * TA1 (what tested): the real dispatcher under WIDE with a DoP spec, digital volume ON, a PCM-bearing DAC and NO scan baseline (the connection's
     *   scan spec is absent): the Wide pair cannot be named. The ladder records exactly WIDE_OUTPUT_TARGET_CONFLICT (the classifier's `wideNoBaselineDsdReason`
     *   for a PCM-bearing list); the listener is told through the Wide typed door (an `EngineError` whose code is the typed Wide refusal's), not
     *   the old fixed text and not "no PCM output"; no session was opened.
     * TA2 (user-observable): a Wide listener whose output choice cannot be met for a DSD file is told that the Wide choice has no pair, not that their
     *   DAC lacks PCM output (which would blame the hardware).
     * TA3 (semantics): Concordant Postures G1 D6; Chosen Measure G-2 / I-7 (never "no PCM output" on a PCM-bearing list), `charter.B2`; Veritas cure C3.
     */
    @Test
    fun `a wide dsd file with no baseline pair is refused with that cause`() {
        run(FidelityPolicy.WIDE, listOf(TestProfiles.alt1S16(), TestProfiles.alt2S24()), baseline = false)
        assertEquals(listOf(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT), recorded.toList())
        val code = SessionCreationDispatcher.rejectionErrorCode(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT)
        assertTrue("typed Wide door: ${told()} code=$code", typed.any { it.code == code } || texts.any { it.contains("[$code]") })
        assertFalse("not the old fixed text: ${told()}", told().contains("DAC has no PCM rate for"))
        assertFalse("does not blame the DAC with no PCM output: ${told()}", told().contains("no PCM output"))
        assertEquals("no session was opened", 0, shell!!.opened.size)
    }
}
