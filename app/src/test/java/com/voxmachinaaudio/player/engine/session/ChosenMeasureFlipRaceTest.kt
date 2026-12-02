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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, Gate 1: the policy-flip race (hazard H7, invariant CI-1) driven through the REAL
 * `SessionCreationDispatcher.executeCreateSession` on the [WideDispatcherShell] (the dispatcher body, the real classifier,
 * the real `structuralLatchClearable` and the new `policyClassifiedUnder` argument; DECLARED fakes as in that shell:
 * the Unsafe-allocated dispatcher/USB/DSP shells and the engine seam lambdas, the stopping seam before the builders).
 * The probe-stamped null leg (no per-track override spec, the scan probe's WIDE stamp on the published selection) IS
 * represented on this shell: the shell holds the selection and the override cell directly, so leaving the override cell
 * null reproduces what the probe leaves (`a scan-probe spec ...` test below); the predicate matrix is in
 * [ChosenMeasureLatchClearTest].
 */
class ChosenMeasureFlipRaceTest {

    private val dsd64Info = DsdStreamInfo(
        sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L * 300, dsdRate = DsdRate.DSD64,
        durationMs = 300_000, blockSizePerChannel = 4096, dataOffset = 92, dataSize = 2_822_400L * 300 / 8 * 2,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL, bitOrder = DsdBitOrder.LSB_FIRST,
    )
    private val dsdSource = SourceFormat(
        2_822_400, 2, 1, encoding = SourceEncoding.DSD, dsdRateMultiplier = 64,
    )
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

    /** The dispatcher under [live] holding the track the bridge classified under [classifiedUnder]. */
    private fun armed(
        classifiedUnder: FidelityPolicy,
        live: FidelityPolicy,
        probeStamped: Boolean = false,
    ): WideDispatcherShell {
        val selection = classifyDsd(classifiedUnder)
        val baseline = (RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2, policy = FidelityPolicy.WIDE,
            sourceFormat = SourceFormat(48_000, 2, 24), codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected).streamSpec
        return WideDispatcherShell(
            profiles = profiles,
            scanner = ScannerResult(profiles = profiles, logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = baseline,
            live = WideOutputTarget.AUTO,
            policy = live,
            dsdOverride = DsdTransportOverride.ForceDoP,
            dsdInfo = dsd64Info,
            dsdProfile = dopCaps,
            dvEnabled = false,
        ).also {
            it.regime = selection
            // A scan-probe spec leaves NO per-track override spec (the dispatcher then reads the scan-time spec).
            it.overrideSpec = if (probeStamped) null else selection.streamSpec
            shell = it
        }
    }

    /**
     * TA1 (what tested): the real dispatcher is handed a DSD track the bridge CLASSIFIED UNDER Source Matching (a DoP
     *   spec, ForceDoP) while the live policy has flipped to Wide before the in-lock latch decision. Requires the
     *   latch NOT cleared (and still set), and the session body to run to its stopping seam. Controls: classified under
     *   Source Matching with live Source Matching, and classified under Wide with live Wide, both clear the latch once
     *   and never force it.
     * TA2 (user-observable): a listener who switches to Wide while the next track is being prepared does not get a
     *   DoP session that Wide forbids silently locked in: the transport is rebuilt at the next track boundary under
     *   Wide, and the listener whose policy did not change is not rebuilt for nothing.
     * TA3 (semantics): Chosen Measure H7 / CI-1 (policy capture; the in-lock clear must not erase a forcer,
     *   `charter.B6`), Law T4 (the race track finishes as built; the rebuild waits for the next boundary).
     */
    @Test
    fun `a track classified under source matching does not clear the latch once the policy is wide`() {
        val flipped = armed(classifiedUnder = FidelityPolicy.SOURCE_MATCHING, live = FidelityPolicy.WIDE)
        assertTrue("the body reached its stopping seam", flipped.createSession())
        assertEquals("the in-lock clear was refused", 0, flipped.latchCleared.get())
        assertTrue("the latch is still set", flipped.latchSet)

        val sm = armed(classifiedUnder = FidelityPolicy.SOURCE_MATCHING, live = FidelityPolicy.SOURCE_MATCHING)
        assertTrue(sm.createSession())
        assertEquals(1, sm.latchCleared.get())
        assertEquals(0, sm.latchForced.get())
        assertFalse(sm.latchSet)

        val wide = armed(classifiedUnder = FidelityPolicy.WIDE, live = FidelityPolicy.WIDE)
        assertTrue(wide.createSession())
        assertEquals(1, wide.latchCleared.get())
        assertEquals(0, wide.latchForced.get())
        assertFalse(wide.latchSet)
    }

    /**
     * TA1 (what tested): the H7 null leg through the real dispatcher: the published selection is stamped WIDE by the scan
     *   probe and no per-track override spec exists (`overrideSpec = null`), so the dispatcher compares no classified-under
     *   policy. Live Source Matching and live Bit Perfect each: the session body reaches its stopping seam, the latch is
     *   cleared exactly once, never re-forced, and ends clear (so the next boundary does not rebuild).
     * TA2 (user-observable): a listener who plays on after a scan-time Wide stamp, on Source Matching or Bit Perfect, is
     *   not rebuilt at every track boundary: the first session clears the stale mark and the following tracks continue
     *   gaplessly.
     * TA3 (semantics): Chosen Measure H7 / CI-1 (a null classified-under policy matches the live policy; the clear must
     *   not become a rebuild every boundary), `charter.B6`.
     */
    @Test
    fun `a scan probe spec with no override clears the latch once under source matching and bit perfect`() {
        for (live in listOf(FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.BIT_PERFECT)) {
            val s = armed(classifiedUnder = FidelityPolicy.WIDE, live = live, probeStamped = true)
            assertEquals("the stamp is WIDE", FidelityPolicy.WIDE, (s.regime as RegimeSelection.Selected).policy)
            assertEquals("no per-track override spec", null, s.overrideSpec)
            assertTrue("$live: the body reached its stopping seam", s.createSession())
            assertEquals("$live: cleared exactly once", 1, s.latchCleared.get())
            assertEquals("$live: never forced", 0, s.latchForced.get())
            assertFalse("$live: the latch ends clear", s.latchSet)
        }
    }

    /**
     * TA1 (what tested): the reverse flip. A track classified under Wide (decimated PCM) while the live policy has
     *   become Source Matching before the latch decision; requires the latch to stay set. (The Bit Perfect row is the
     *   predicate matrix in ChosenMeasureLatchClearTest: this shell does not run the Bit Perfect cold-start guard.)
     * TA2 (user-observable): a listener who leaves Wide while the next track is prepared gets the native or DoP
     *   transport they chose at the next boundary, not the stale Wide conversion.
     * TA3 (semantics): H7 (the compare is symmetric: any classified-under/live difference holds the latch); charter.B6.
     */
    @Test
    fun `a track classified under wide does not clear the latch once the policy leaves wide`() {
        val s = armed(classifiedUnder = FidelityPolicy.WIDE, live = FidelityPolicy.SOURCE_MATCHING)
        assertTrue(s.createSession())
        assertEquals(0, s.latchCleared.get())
        assertTrue("the latch stays set", s.latchSet)
    }

    /**
     * TA1 (what tested): a track classified under Wide and live Wide at the compare; the policy flips to Source
     *   Matching INSIDE the clear (after the compare, before the re-read), modelled by the shell's `onLatchClear`.
     *   Requires exactly one clear, exactly one re-force, and the latch to end set. Control: no flip, no re-force.
     * TA2 (user-observable): a policy change that lands at the very instant the track finishes starting is never
     *   lost: the next boundary rebuilds under the new policy.
     * TA3 (semantics): H7 part 3 (after `clearStructuralConfigStale()`, re-read the policy and re-force on a change,
     *   mirroring `wideEditSinceAssemblyStart`); charter.B6 (a clear must not erase a forcer).
     */
    @Test
    fun `a policy flip landing inside the clear is re-forced`() {
        val s = armed(classifiedUnder = FidelityPolicy.WIDE, live = FidelityPolicy.WIDE)
        s.onLatchClear = { s.policy = FidelityPolicy.SOURCE_MATCHING }
        assertTrue(s.createSession())
        assertEquals(1, s.latchCleared.get())
        assertEquals("the lost flip was re-forced", 1, s.latchForced.get())
        assertTrue("the latch ends set", s.latchSet)

        val control = armed(classifiedUnder = FidelityPolicy.WIDE, live = FidelityPolicy.WIDE)
        assertTrue(control.createSession())
        assertEquals(0, control.latchForced.get())
        assertFalse(control.latchSet)
    }

    /**
     * TA1 (what tested): RE-POINTED by the Rite of the Concordant Postures G1 (C2). A DoP override spec reaches an assembly whose captured
     *   policy is WIDE (the published selection is cleared, so `assemblyPolicy` is the live policy, Wide) with digital volume pending ON, so
     *   the DSP-coercion door runs; the opened spec must be decimated PCM at the SAVED Wide pair, never a DoP wire (every assertion unchanged:
     *   not DoP or native, 96000 Hz, 16-bit). The shell cannot produce a DoP spec classified under Wide, so the spec is the Source Matching
     *   classification and the selection is dropped: the nearest WIDE-captured equivalent.
     * TA2 (user-observable): a DSD file that reaches a Wide session is still played as Wide's one PCM output at the listener's chosen format.
     * TA3 (semantics): scope I-1 ("the Wide branch of DSP coercion is kept and conformed to the pair, not deleted", which still runs whenever
     *   the assembly captures WIDE); Concordant Postures G1 C2 / I1 (the build belongs to its capture); CI-1 / CI-2.
     */
    @Test
    fun `the dsp coercion door conforms a DoP spec to the wide pair when the assembly captures wide`() {
        val chosen = WideOutputTarget(96_000, 16)
        val s = armed(classifiedUnder = FidelityPolicy.SOURCE_MATCHING, live = FidelityPolicy.WIDE)
        s.live = chosen
        s.dvEnabled = true
        assertEquals(PayloadFormat.DOP_24, s.overrideSpec!!.payloadFormat)
        s.regime = null // no published selection: the capture takes the live policy, WIDE
        assertTrue(s.createSession())
        val opened: StreamSpec = s.opened.single()
        assertTrue("not DoP/native: ${opened.payloadFormat}",
            opened.payloadFormat != PayloadFormat.DOP_24 && opened.payloadFormat != PayloadFormat.DSD_RAW)
        assertEquals(96_000, opened.sampleRateHz)
        assertEquals(16, opened.bitResolution)
    }

    /**
     * TA1 (what tested): the flip direction of the door. A DoP spec classified under Source Matching (captured), live policy WIDE (flipped
     *   before the build), digital volume ON. The opened spec is Source Matching's decimated PCM rate (192000 Hz), NOT the Wide pair, and the
     *   structural latch is HELD (never cleared, still set).
     * TA2 (user-observable): a listener who switches to Wide while a track is being prepared hears that one track exactly as the policy in
     *   force when it began would build it, and the transport is rebuilt under Wide at the next track boundary.
     * TA3 (semantics): Chosen Measure CI-1 ("a policy flip during assembly rebuilds at the next boundary"; the held latch carries the flip);
     *   Concordant Postures G1 invariant I1 (the build belongs to its capture); `charter.B6`.
     */
    @Test
    fun `a flip to wide after an SM capture builds the captured policy and holds the latch`() {
        val s = armed(classifiedUnder = FidelityPolicy.SOURCE_MATCHING, live = FidelityPolicy.WIDE)
        s.live = WideOutputTarget(96_000, 16)
        s.dvEnabled = true
        assertTrue(s.createSession())
        val opened: StreamSpec = s.opened.single()
        assertTrue("PCM, not DoP/native: ${opened.payloadFormat}",
            opened.payloadFormat != PayloadFormat.DOP_24 && opened.payloadFormat != PayloadFormat.DSD_RAW)
        assertEquals("Source Matching's rate, not the Wide pair", 192_000, opened.sampleRateHz)
        assertEquals("the latch was not cleared", 0, s.latchCleared.get())
        assertTrue("the latch is held for the next boundary", s.latchSet)
    }
}
