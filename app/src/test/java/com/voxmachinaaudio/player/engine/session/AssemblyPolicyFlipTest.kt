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
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Concordant Postures, G1 (C2, "one policy base per session build"): the assembly-start capture, driven through the
 * REAL `SessionCreationDispatcher.executeCreateSession` on the [WideDispatcherShell] (the dispatcher body, the real classifier,
 * the real `maybeOverrideDsdSpecForDsp`, the real `structuralLatchClearable`). The policy is FLIPPED on the live seam
 * (`fidelityPolicyLive`) right AFTER the preamble's capture (the first read of the refused-rate seam, which the preamble makes
 * once the capture is behind it) and BEFORE the early DSP decision and the in-lock latch decision. DECLARED fakes (TA3): those of
 * [WideDispatcherShell] (the Unsafe-allocated dispatcher/USB/DSP shells, the engine seam lambdas, the stopping seam before the
 * session builders). The build arms themselves (`buildInteger`, `buildFloat`, `buildDop`, ...) sit behind that stopping seam and
 * cannot run on a plain JVM: their "no live policy read" half is the source pin in [AssemblyPolicySourceGrepTest]; this class is
 * the behavioural half, at the two build-path consumers the shell does reach (the early DSP override, whose policy read is now a
 * snapshot, and the in-lock latch clear).
 */
class AssemblyPolicyFlipTest {

    private val dsd64Info = DsdStreamInfo(
        sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L * 300, dsdRate = DsdRate.DSD64,
        durationMs = 300_000, blockSizePerChannel = 4096, dataOffset = 92, dataSize = 2_822_400L * 300 / 8 * 2,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL, bitOrder = DsdBitOrder.LSB_FIRST,
    )
    private val dsdSource = SourceFormat(2_822_400, 2, 1, encoding = SourceEncoding.DSD, dsdRateMultiplier = 64)
    private val pcmAlt: DescriptorProfile = TestProfiles.alt1S16().copy(sampleRates = setOf(48_000, 96_000, 192_000))
    private val dopAlt: DescriptorProfile = TestProfiles.alt2S24().copy(sampleRates = setOf(176_400))
    private val dopCaps = DsdCapabilityScanner.DacDsdProfile(
        dopCapableRates = setOf(DsdRate.DSD64), dopProfiles = mapOf(DsdRate.DSD64 to dopAlt),
    )
    private val profiles = listOf(pcmAlt, dopAlt)
    private var shell: WideDispatcherShell? = null

    @After fun tearDown() { shell?.scope?.cancel() }

    private fun classifyDsd(policy: FidelityPolicy): RegimeSelection.Selected =
        RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, scanBaselineRateHz = 48_000, requestedChannelCount = 2, policy = policy,
            sourceFormat = dsdSource, codecClass = CodecClass.UNCOMPRESSED, dacDsdProfile = dopCaps,
            dsdOverride = DsdTransportOverride.ForceDoP,
        ) as RegimeSelection.Selected

    /**
     * The dispatcher holding the track classified under [classifiedUnder] with the live policy [captured] at the capture; the live
     * seam then reads [flipTo] from the first refused-rate read on (the point right after the preamble's capture). A null [flipTo]
     * is the control: no flip.
     */
    private fun armed(
        classifiedUnder: FidelityPolicy,
        captured: FidelityPolicy,
        flipTo: FidelityPolicy?,
        probeStamped: Boolean = false,
        dvEnabled: Boolean = false,
    ): WideDispatcherShell {
        val selection = classifyDsd(classifiedUnder)
        val baseline = (RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2, policy = FidelityPolicy.WIDE,
            sourceFormat = SourceFormat(48_000, 2, 24), codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected).streamSpec
        val s = WideDispatcherShell(
            profiles = profiles,
            scanner = ScannerResult(profiles = profiles, logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = baseline,
            live = WideOutputTarget.AUTO,
            policy = captured,
            dsdOverride = DsdTransportOverride.ForceDoP,
            dsdInfo = dsd64Info,
            dsdProfile = dopCaps,
            dvEnabled = dvEnabled,
        )
        s.regime = selection
        s.overrideSpec = if (probeStamped) null else selection.streamSpec
        if (flipTo != null) {
            val field = SessionCreationDispatcher::class.java.getDeclaredField("provisionalRejectedRates").also { it.isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val original = field.get(s.dispatcher) as () -> Set<Int>
            field.set(s.dispatcher, { s.policy = flipTo; original() })
        }
        shell = s
        return s
    }

    /**
     * TA1 (what tested): the real dispatcher is handed a DSD track classified under Source Matching (a DoP spec) with the live
     *   policy Source Matching at the capture and digital volume ON; right after the capture the live policy flips to Bit Perfect
     *   (a processor-chain-refusing posture). The early DSP override must still read the CAPTURED policy: the opened spec is the
     *   decimated PCM fallback, never the DoP wire (read live, Bit Perfect would permit no DSP, close the volume leg and leave
     *   the DoP spec standing). The control, no flip, opens the same PCM fallback.
     * TA2 (user-observable): a listener who switches policy while a track is being prepared gets that track exactly as the policy
     *   in force when it began assembling would build it, whole (volume applied, PCM from the DSD file), not a track torn between
     *   two policies (no headroom or TPDF yet stamped Bit Perfect, so a hot master can clip); the new policy lands at the next
     *   boundary.
     * TA3 (semantics): Concordant Postures G1 invariant I1 (every build-arm policy read in one session build resolves to the one
     *   `assemblyPolicy`) as witnessed at the two consumers this shell reaches (the early DSP override and the in-lock latch clear; the arms behind its stopping seam are pinned by `AssemblyPolicySourceGrepTest` and `IntegerBypassAdoptionTest`), C2 (one policy base per session build), Chosen Measure H7 / CI-1 (policy capture).
     */
    @Test
    fun `a flip after the capture leaves the early dsp override on the captured policy`() {
        val control = armed(FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.SOURCE_MATCHING, flipTo = null, dvEnabled = true)
        assertTrue(control.createSession())
        val controlOpened: StreamSpec = control.opened.single()
        assertNotEquals("control: DSP forces PCM under Source Matching", PayloadFormat.DOP_24, controlOpened.payloadFormat)

        val flipped = armed(FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.SOURCE_MATCHING, flipTo = FidelityPolicy.BIT_PERFECT, dvEnabled = true)
        assertTrue("the body reached its stopping seam", flipped.createSession())
        assertEquals("the live seam did flip", FidelityPolicy.BIT_PERFECT, flipped.policy)
        assertEquals("the early DSP override read the captured policy", controlOpened.payloadFormat, flipped.opened.single().payloadFormat)
        assertEquals(controlOpened.sampleRateHz, flipped.opened.single().sampleRateHz)
    }

    /**
     * TA1 (what tested): a track classified under Source Matching, live Source Matching at the capture, flipped to Wide and (in a
     *   second run) to Bit Perfect after the capture and before the in-lock latch decision. The latch must NOT be cleared (and
     *   must still be set), and the build must still reach its stopping seam: the compare is the captured policy against the live
     *   one. A control with no flip clears exactly once and never re-forces.
     * TA2 (user-observable): a listener who changes policy while the next track is prepared is rebuilt at the next track boundary
     *   under the policy they chose, not left on the old policy's transport.
     * TA3 (semantics): Concordant Postures G1 invariant I1 (the latch-clear's classified-under input is `assemblyPolicy`);
     *   Chosen Measure H7 / CI-1 and `charter.B6` (a clear must not erase a forcer).
     */
    @Test
    fun `a flip after the capture holds the latch and rebuilds at the next boundary`() {
        for (flipTo in listOf(FidelityPolicy.WIDE, FidelityPolicy.BIT_PERFECT)) {
            val s = armed(FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.SOURCE_MATCHING, flipTo = flipTo)
            assertTrue("$flipTo: the body reached its stopping seam", s.createSession())
            assertEquals("$flipTo: the in-lock clear was refused", 0, s.latchCleared.get())
            assertTrue("$flipTo: the latch is still set", s.latchSet)
        }
        val control = armed(FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.SOURCE_MATCHING, flipTo = null)
        assertTrue(control.createSession())
        assertEquals(1, control.latchCleared.get())
        assertEquals(0, control.latchForced.get())
        assertFalse(control.latchSet)
    }

    /**
     * TA1 (what tested): the NULL-CLASSIFIED window C2 would otherwise open. A scan-probe spec (no per-track override spec, the
     *   probe's WIDE stamp on the published selection) with live Source Matching at the capture, flipped to Bit Perfect (and, in a
     *   second run, to Wide) after the capture. The latch must be HELD: the in-lock compare reads the live policy against the
     *   captured `assemblyPolicy`, never against a null that "matches". The no-flip control clears exactly once.
     * TA2 (user-observable): a listener who changes policy while the first track after attach is prepared is rebuilt under the
     *   new policy at the next boundary; the first-track case is not special and does not leave a Source Matching build standing
     *   under a Bit Perfect listener.
     * TA3 (semantics): Concordant Postures G1 (Logis P0: `structuralLatchClearable` receives `assemblyPolicy`, never null), C2;
     *   Chosen Measure H7 part 1 (a probe carries no classified-under policy) as superseded for the compare by the captured policy.
     */
    @Test
    fun `a scan probe spec flipped after the capture holds the latch`() {
        for (flipTo in listOf(FidelityPolicy.BIT_PERFECT, FidelityPolicy.WIDE)) {
            val s = armed(FidelityPolicy.WIDE, FidelityPolicy.SOURCE_MATCHING, flipTo = flipTo, probeStamped = true)
            assertEquals("the stamp is WIDE", FidelityPolicy.WIDE, (s.regime as RegimeSelection.Selected).policy)
            assertEquals("no per-track override spec", null, s.overrideSpec)
            assertTrue("$flipTo: the body reached its stopping seam", s.createSession())
            assertEquals("$flipTo: the in-lock clear was refused", 0, s.latchCleared.get())
            assertTrue("$flipTo: the latch is still set", s.latchSet)
        }
        val control = armed(FidelityPolicy.WIDE, FidelityPolicy.SOURCE_MATCHING, flipTo = null, probeStamped = true)
        assertTrue(control.createSession())
        assertEquals(1, control.latchCleared.get())
        assertEquals(0, control.latchForced.get())
        assertFalse(control.latchSet)
    }
}
