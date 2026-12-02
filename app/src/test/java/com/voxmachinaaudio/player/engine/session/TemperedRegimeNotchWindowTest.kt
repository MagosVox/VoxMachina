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
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.dsp.DspApplyOrchestrator
import com.voxmachinaaudio.player.engine.dsp.DspApplyStage
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import com.voxmachinaaudio.player.ui.viewmodel.G5ReMarkCopy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Rite of the Resumed Print, three cures, L3 (I3): BassPrint moved between a DSD launch's demotion decision and its cold start
 * makes the new session's first snapshot (G5) re-mark TEMPERED, so the regime is re-decided at the live notch.
 *
 * Harness, two halves of one chain:
 * - The REAL `executeCreateSession` on the [WideDispatcherShell] over a DoP-capable DAC with PCM rates (the
 *   [com.voxmachinaaudio.player.engine.queue.ResumedPrintSongIdBridgeTest] DAC), the real `maybeOverrideDsdSpecForDsp`
 *   deciding the demotion. The slider is moved by the shell's `onSliderRead` hook right after the launch reads it, so every later
 *   read sees the new notch. The opened spec and the `setSessionTemperedRegimeNotch` write-back are recorded.
 * - G5: the written notch is put in a real (Unsafe-allocated) [PlaybackEngine]'s `sessionTemperedRegimeNotch` (the engine's
 *   write-back lambda, pinned in `TemperedWiringTest`), and [g5] runs on a real [DspApplyOrchestrator]. [g5] runs
 *   [com.voxmachinaaudio.player.ui.viewmodel.G5ReMarkCopy], the production body of the reservoir-edge re-mark in
 *   `PlaybackViewModel.bindService`, which no JVM test drives (a concrete Android service binding); every [g5] call first checks
 *   the copy against the production lines, so a drifted production compare fails these tests by name.
 *
 * DECLARED fakes (TA3): those of [WideDispatcherShell]; the row-in-hand check (`resolvableHeld`: a measured row, resolvable at
 * any notch above 0); the shown resolution's stamp, which production takes from the LIVE slider at the cold start
 * (`TemperedPublisher.resolveAndShow`) and so is modelled as the moved slider.
 */
class TemperedRegimeNotchWindowTest {

    private val dsd64Info = DsdStreamInfo(
        sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L * 300, dsdRate = DsdRate.DSD64,
        durationMs = 300_000, blockSizePerChannel = 4096, dataOffset = 92, dataSize = 2_822_400L * 300 / 8 * 2,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL, bitOrder = DsdBitOrder.LSB_FIRST,
    )
    private val pcmAlt: DescriptorProfile = TestProfiles.alt1S16().copy(sampleRates = setOf(48_000, 96_000, 192_000))
    private val dopAlt: DescriptorProfile = TestProfiles.alt2S24().copy(sampleRates = setOf(176_400))
    private val dopCaps = DsdCapabilityScanner.DacDsdProfile(dopCapableRates = setOf(DsdRate.DSD64), dopProfiles = mapOf(DsdRate.DSD64 to dopAlt))
    private val dopSpec = StreamSpec(
        sampleRateHz = 176_400, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.DOP_24,
        endpointAddress = 0x01, feedbackEndpointAddress = 0x81, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )
    private val pcmMeta = SourceMetadata(
        codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = 48_000, bitDepth = 24, channelCount = 2,
        durationMs = null, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )
    private val scope = CoroutineScope(SupervisorJob())
    private var shell: WideDispatcherShell? = null
    /** The notch each row-in-hand check was asked at. */
    private val askedAt = CopyOnWriteArrayList<Int>()

    @After fun tearDown() { shell?.scope?.cancel(); scope.cancel() }

    private fun shell(dsd: Boolean): WideDispatcherShell {
        val profiles = listOf(pcmAlt, dopAlt)
        val baseline = (RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2, policy = FidelityPolicy.SOURCE_MATCHING,
            sourceFormat = SourceFormat(48_000, 2, 24), codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected).streamSpec
        val s = WideDispatcherShell(
            profiles = profiles,
            scanner = ScannerResult(profiles = profiles, logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = baseline, live = WideOutputTarget.AUTO, policy = FidelityPolicy.SOURCE_MATCHING,
            dsdInfo = if (dsd) dsd64Info else null, dsdProfile = dopCaps, dvEnabled = false,
            sourceMeta = if (dsd) null else pcmMeta,
        ).also { shell = it }
        if (dsd) s.overrideSpec = dopSpec
        s.resolvableHeld = { _, _, notch -> askedAt.add(notch); notch > 0 }
        return s
    }

    /** Launches with the slider at [decidedAt], moved to [movedTo] right after the launch read it; the opened spec. */
    private fun launch(s: WideDispatcherShell, decidedAt: Int, movedTo: Int): StreamSpec {
        s.slider = decidedAt
        s.onSliderRead = { s.slider = movedTo }
        assertTrue("the launch reached its stopping seam", s.createSession())
        return s.opened.single()
    }

    private val unsafe: Unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe

    /** A real engine holding the session's decided notch (as its write-back lambda stores it) and the live slider. */
    private fun engine(decided: Int?, live: Int): PlaybackEngine {
        val eng = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        PlaybackEngine::class.java.getDeclaredField("sessionTemperedRegimeNotch").also { it.isAccessible = true }.set(eng, decided)
        PlaybackEngine::class.java.getDeclaredField("temperedSlider").also { it.isAccessible = true }.setInt(eng, live)
        return eng
    }

    private fun sessionTemperedRegimeNotch(eng: PlaybackEngine): Int? =
        PlaybackEngine::class.java.getDeclaredField("sessionTemperedRegimeNotch").also { it.isAccessible = true }.get(eng) as Int?

    /** The G5 re-mark at a new session's first snapshot, the production body (class KDoc), on a cleaned orchestrator. */
    private fun g5(eng: PlaybackEngine, stamped: Int?): Boolean {
        G5ReMarkCopy.assertG5CopyMatchesProduction()
        val orchestrator = DspApplyOrchestrator(scope, { })
        orchestrator.markAllClean()
        G5ReMarkCopy.reMark(orchestrator, decided = sessionTemperedRegimeNotch(eng), stamped = stamped, live = eng.temperedSlider)
        return orchestrator.isDirty(DspApplyStage.TEMPERED)
    }

    /**
     * TA1 (what tested): G5's two-notch compare on its own, over a real engine and orchestrator:
     *   - Logis's counterexample: decided 5, stamped 0, live 5 re-marks (the slider moved 5 to 0 before the cold start, which
     *     stamped 0, then 0 to 5 before the first snapshot: the regime is decimated at 5, the stage resolved at 0, silent);
     *   - decided 0 with the stamp matching live 5 re-marks (the decided notch alone differs);
     *   - decided and stamped both equal to live leaves the stage clean;
     *   - decided null keeps the stamp compare (stamp 3 under live 5 re-marks; stamp 5 does not).
     *   On the previous build (`decided ?: stamped` against live) the counterexample compares 5 with 5 and leaves the stage clean.
     * TA2 (user-observable): BassPrint turned off and back on while a DSD track is starting ends with BassPrint sounding (one more
     *   restart at the real position), where before the track stayed decimated with BassPrint silent until the next track.
     * TA3 (semantics): campaign "Veritas cure round", "G5 checks both notches" (Logis P0). DECLARED fakes: class KDoc.
     */
    @Test
    fun `G5 re-marks when either the decided notch or the stamp differs from the live notch`() {
        assertTrue("Logis: decided 5, stamped 0, live 5", g5(engine(decided = 5, live = 5), stamped = 0))
        assertTrue("decided differs, stamp matches", g5(engine(decided = 0, live = 5), stamped = 5))
        assertFalse("both equal live: clean", g5(engine(decided = 5, live = 5), stamped = 5))
        assertTrue("decided null: a stale stamp re-marks", g5(engine(decided = null, live = 5), stamped = 3))
        assertFalse("decided null: a current stamp is clean", g5(engine(decided = null, live = 5), stamped = 5))
    }

    /**
     * TA1 (what tested): a DoP launch decided at notch 0 (BassPrint off), the slider turned on (5) right after the launch read it.
     *   The row check is asked at 0 only, the session opens native DoP, and the dispatcher writes back the decided notch 0, not the
     *   live 5. G5 on that session (decided 0, live 5, the shown stamp 5) re-marks TEMPERED. On 213d7b1b8 nothing is written back
     *   (no such seam), and G5 compared the stamp 5 with the live 5: no re-mark.
     * TA2 (user-observable): BassPrint turned on while a DSD track is starting ends with the track decimated and BassPrint sounding
     *   (one more restart at the real position), where before it played native, without BassPrint, until the next track.
     * TA3 (semantics): `campaign_rite_of_the_resumed_print_three_cures.md` §3 L3 and invariant I3. DECLARED fakes: class KDoc.
     */
    @Test
    fun `a DSD launch decided native then turned on writes back 0, and G5 re-marks the stage`() {
        val s = shell(dsd = true)
        val opened = launch(s, decidedAt = 0, movedTo = 5)
        assertEquals("the row check was asked at the decided notch only", listOf(0), askedAt.toList())
        assertEquals("decided native: the session opens DoP", PayloadFormat.DOP_24, opened.payloadFormat)
        assertEquals("the decided notch is written back, not the live one", listOf<Int?>(0), s.regimeNotchWrites.toList())
        assertTrue("G5 re-marks TEMPERED", g5(engine(decided = s.regimeNotchWrites.single(), live = s.slider), stamped = s.slider))
    }

    /**
     * TA1 (what tested): a DoP launch decided at notch 5 (BassPrint on, a measured row), turned off (0) right after the read. The
     *   row check is asked at 5, the session is demoted to PCM, and the decided 5 is written back. G5 (decided 5, live 0, stamp 0)
     *   re-marks TEMPERED. On 213d7b1b8 nothing is written back, and G5 compared the stamp 0 with the live 0: no re-mark.
     * TA2 (user-observable): BassPrint turned off while a DSD track is starting ends with the track back on its native DSD
     *   transport, where before it stayed decimated to PCM, with no BassPrint, until the next track.
     * TA3 (semantics): campaign §3 L3 and I3 ("both directions"). DECLARED fakes: class KDoc.
     */
    @Test
    fun `a DSD launch decided demoted then turned off writes back its notch, and G5 re-marks the stage`() {
        val s = shell(dsd = true)
        val opened = launch(s, decidedAt = 5, movedTo = 0)
        assertEquals("the row check was asked at the decided notch only", listOf(5), askedAt.toList())
        assertTrue("decided demoted: the session opens PCM: $opened",
            opened.payloadFormat != PayloadFormat.DOP_24 && opened.payloadFormat != PayloadFormat.DSD_RAW)
        assertEquals("the decided notch is written back", listOf<Int?>(5), s.regimeNotchWrites.toList())
        assertTrue("G5 re-marks TEMPERED", g5(engine(decided = s.regimeNotchWrites.single(), live = s.slider), stamped = s.slider))
        assertFalse("control: unmoved (decided 5, live 5) is left clean", g5(engine(decided = 5, live = 5), stamped = 5))
    }

    /**
     * TA1 (what tested): a PCM launch never reads the slider for a regime decision and writes back null; G5 on a null decided notch
     *   keeps the display compare: a stamp 3 under a live 5 re-marks, a stamp 5 under a live 5 does not. On 213d7b1b8 nothing is
     *   written back.
     * TA2 (user-observable): PCM tracks behave exactly as before: a BassPrint move during their build is applied once; an unmoved
     *   one causes no extra rewind.
     * TA3 (semantics): campaign §3 L3 ("null for a PCM source"; "a PCM session keeps today's compare") and invariant I4.
     */
    @Test
    fun `a PCM launch records null and keeps the display compare`() {
        val s = shell(dsd = false)
        var reads = 0
        s.slider = 5
        s.onSliderRead = { reads++ }
        assertTrue("the launch reached its stopping seam", s.createSession())
        assertEquals("a PCM source reads no notch for a regime", 0, reads)
        assertTrue("and asks no row check", askedAt.isEmpty())
        assertEquals("a PCM source records null", listOf<Int?>(null), s.regimeNotchWrites.toList())
        assertTrue("a stale stamp still re-marks", g5(engine(decided = null, live = 5), stamped = 3))
        assertFalse("a current stamp leaves it clean", g5(engine(decided = null, live = 5), stamped = 5))
    }
}
