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

package com.voxmachinaaudio.player.engine.policy

import com.voxmachinaaudio.player.audio.NativeResamplerBridge
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.engine.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Even Interval, G1-A: the resampler memory ceiling at ADMISSION (F-RS-G, E23 "resampler memory ceiling").
 *
 * The native describe answers the ceiling question without creating a handle; [SourceAdmissionPolicy.evaluate] takes the
 * answer as an injectable lambda so the JVM tests need no native library. The default lambda's behaviour on a host without
 * the library is pinned too (the whole existing suite relies on it).
 *
 * Every test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per
 * Doctrine/test_attestation_charter.md.
 */
class SourceAdmissionPolicyResamplerCeilingTest {

    /** The build probe, injected as "buildable": since G1-B evaluate takes TWO probes (ceiling, then build), and a TRAILING lambda binds to the build probe, so every call here names its probes. */
    private val buildable: (Int, Int, Int, Int) -> Boolean = { _, _, _, _ -> true }

    private val neverCalled: (Int, Int, Int, Int) -> Boolean = { s, t, c, m ->
        throw AssertionError("the ceiling probe must not be consulted here ($s -> $t, $c ch, mode $m)")
    }

    // TA1: when the probe says the conversion exceeds the ceiling, evaluate returns Rejected whose reasons are exactly
    //      [RESAMPLER_MEMORY_CEILING], and that reason's message is the phrase "resampler memory ceiling"; no resample plan or
    //      transformation survives (a rejection dominates).
    // TA2: a listener whose library holds a rate the device cannot convert is told the track is skipped, with the reason, before
    //      any buffer is allocated - not a crash or a stall mid-track.
    // TA3: F-RS-G (the 32 MB per-handle ceiling is the sole refusal ground); charter I.2 (policy before runtime); E23.
    @Test
    fun `a conversion over the ceiling is rejected with the typed reason`() {
        val result = SourceAdmissionPolicy.evaluate(SourceFormat(44101, 2, 32), 192001, 2, ResamplerFilterMode.MATHEMATICAL, resamplerCeilingExceeded = { _, _, _, _ -> true }, resamplerBuildable = buildable)
        assertTrue(result.toString(), result is SourceAdmissionResult.Rejected)
        val rejected = result as SourceAdmissionResult.Rejected
        assertEquals(listOf(AdmissionReason.RESAMPLER_MEMORY_CEILING), rejected.reasons)
        assertEquals("resampler memory ceiling", AdmissionReason.RESAMPLER_MEMORY_CEILING.message)
    }

    // TA1: when the BUILD probe says the conversion cannot be built (describe's status is a typed refusal other than the memory ceiling: status 1, 4 or 6), evaluate returns Rejected whose reasons are
    //      exactly [RESAMPLER_BUILD_FAILED] and carries the typed ResamplerBuildRefusedException naming both rates; the ceiling probe is NEVER consulted (it is the second ground, not the first).
    // TA2: a listener whose pair the engine cannot build is told the track is skipped before any buffer exists, with the typed reason, not left to the create backstop's stall.
    // TA3: SourceAdmissionPolicy.evaluateSampleRate (the build probe precedes the ceiling probe); resampler_cascade.h Status (1 = typed refusal; 2 = the sole memory ceiling).
    @Test
    fun `a conversion the engine cannot build is rejected with the build reason before the ceiling is asked`() {
        val result = SourceAdmissionPolicy.evaluate(
            SourceFormat(44100, 2, 32), 48000, 2, ResamplerFilterMode.MATHEMATICAL,
            resamplerCeilingExceeded = neverCalled, resamplerBuildable = { _, _, _, _ -> false },
        )
        assertTrue(result.toString(), result is SourceAdmissionResult.Rejected)
        val rejected = result as SourceAdmissionResult.Rejected
        assertEquals(listOf(AdmissionReason.RESAMPLER_BUILD_FAILED), rejected.reasons)
        assertNotNull(rejected.resamplerRefusal)
    }

    // TA1: POSITIVE CONTROL. The same pair with the probe answering "within the ceiling" is admitted for transformation with a
    //      RESAMPLE requirement and a plan of the right rates: the refusal above comes from the probe, not from the pair.
    // TA2: a pair that fits must never be turned away (the ceiling is the sole ground).
    // TA3: F-RS-G "in-S never refused"; the as-built admission of a rate mismatch (unchanged).
    @Test
    fun `the same conversion within the ceiling is admitted for resampling`() {
        val result = SourceAdmissionPolicy.evaluate(SourceFormat(44100, 2, 32), 48000, 2, ResamplerFilterMode.MATHEMATICAL, resamplerCeilingExceeded = { _, _, _, _ -> false }, resamplerBuildable = buildable)
        assertTrue(result.toString(), result is SourceAdmissionResult.RequiresTransformation)
        val req = result as SourceAdmissionResult.RequiresTransformation
        assertTrue(TransformationRequirement.RESAMPLE in req.requirements)
        assertNotNull(req.resamplePlan)
        assertEquals(44100, req.resamplePlan!!.sourceRateHz)
        assertEquals(48000, req.resamplePlan!!.targetRateHz)
        assertFalse(AdmissionReason.RESAMPLER_MEMORY_CEILING in req.reasons)
    }

    // TA1: the probe receives (source rate, target rate, channels = max(source channels, target channels), the filter mode's
    //      native value) - for each of the four modes, mono-into-stereo and stereo-into-stereo.
    // TA2: the working set grows by a channel's state per channel; a probe asked at the wrong channel count would admit a
    //      6-channel track that does not fit or refuse a stereo one that does. The mode picks the cascade (BRICKWALL's longer FIR).
    // TA3: F-RS-G (ceiling measured at the handle's channel count, as built); ResamplerFilterMode.nativeValue mirrors the C++ enum.
    @Test
    fun `the probe is asked at the handle's channel count and the mode's native value`() {
        for (mode in ResamplerFilterMode.entries) {
            val seen = mutableListOf<List<Int>>()
            SourceAdmissionPolicy.evaluate(SourceFormat(96000, 6, 32), 44100, 2, mode, resamplerCeilingExceeded = { s, t, c, m -> seen += listOf(s, t, c, m); false }, resamplerBuildable = buildable)
            assertEquals(listOf(listOf(96000, 44100, 6, mode.nativeValue)), seen)
            seen.clear()
            SourceAdmissionPolicy.evaluate(SourceFormat(44100, 1, 32), 48000, 2, mode, resamplerCeilingExceeded = { s, t, c, m -> seen += listOf(s, t, c, m); false }, resamplerBuildable = buildable)
            assertEquals(listOf(listOf(44100, 48000, 2, mode.nativeValue)), seen)
        }
    }

    // TA1: a matching rate never consults the probe (it would throw) and is admitted; a zero source rate keeps its as-built
    //      rejection (ZERO_SAMPLE_RATE) without consulting the probe.
    // TA2: a track that needs no conversion must not pay for, nor be refused by, a resampler it does not use - bit-perfect
    //      playback has no resampler in the path.
    // TA3: F-RS-G (the ceiling concerns conversions only); SourceAdmissionPolicy as-built ordering (SAMPLE_RATE_MATCH, ZERO_SAMPLE_RATE arms first).
    @Test
    fun `a matching rate and a zero rate never consult the ceiling probe`() {
        val match = SourceAdmissionPolicy.evaluate(SourceFormat(48000, 2, 32), 48000, 2, ResamplerFilterMode.MATHEMATICAL, resamplerCeilingExceeded = neverCalled)
        assertTrue(match.toString(), match is SourceAdmissionResult.Admitted)
        val zero = SourceAdmissionPolicy.evaluate(SourceFormat(0, 2, 32), 48000, 2, ResamplerFilterMode.MATHEMATICAL, resamplerCeilingExceeded = neverCalled)
        assertTrue(zero.toString(), zero is SourceAdmissionResult.Rejected)
        assertTrue(AdmissionReason.ZERO_SAMPLE_RATE in (zero as SourceAdmissionResult.Rejected).reasons)
    }

    // TA1: the reason's sentence contains none of the substrings the coordinator's inferSkipCode arms key on before its default
    //      arm (does not support, Lossy sources, no exact, unsupported format, packet capacity, blacklisted, no device profiles,
    //      buffer headroom, Multichannel DSD, native DSD, DoP carrier, and the two shared phrases), so it falls to the default
    //      arm: E23 SKIP_UNSUPPORTED. The list is read from PlaybackCoordinator.inferSkipCode; a new arm that matches the
    //      sentence must be seen here.
    // TA2: the listener's skip card for this track reads "unsupported", the code the support documentation lists for it, not an
    //      unrelated DAC-capability code.
    // TA3: E23 (SKIP_UNSUPPORTED) "resampler memory ceiling"; AdmissionReason.RESAMPLER_MEMORY_CEILING's declared route.
    @Test
    fun `the ceiling reason's sentence reaches the default skip arm`() {
        val msg = AdmissionReason.RESAMPLER_MEMORY_CEILING.message
        val armKeys = listOf(
            ErrorCode.MODULATED_POLICY_PHRASE, ErrorCode.UNSENDABLE_NATIVE_DSD_PHRASE, "does not support", "Lossy sources", "no exact",
            "unsupported format", "packet capacity", "blacklisted", "no device profiles", "buffer headroom", "Multichannel DSD",
            "native DSD", "DoP carrier", "Track skipped",
        )
        for (key in armKeys) assertFalse("'$msg' would be claimed by the arm keyed on '$key'", msg.contains(key))
        assertEquals("E23", ErrorCode.SKIP_UNSUPPORTED)
    }

    // TA1: parseDescription reads the version-3 layout (header 18, stride 13): a ceiling-status array yields status 2 and exceedsCeiling() true; an ok array whose working set (30 MB, AT its
    //      channel count) is under the 32 MB ceiling does not exceed, and the same array with a 34 MB working set does (the figure is read AT the described channels: there is no per-channel add
    //      on top any more); the stage records parse (kind, p, q, rates, taps, engine in slot [12]); the header slots read at their indices ([12] peakBuildBytes, [13] channels, [14] span,
    //      [15] passbandRippleDb, [16] minus3dBHz, [17] phaseDeviationDeg, NaN = unmeasured and kept NaN); a minimum-phase refusal -- status 2 with a peakBuildBytes above the ceiling while the
    //      working set is under it -- is a ceiling excess; the VERSION-1 layout (12-value header, stride 12), the VERSION-2 layout (15-value header: a v3 reader on it would read stage
    //      records as header slots), an array of any other version, a too-short array (17 header values), a wrong stride (12) and an array announcing a stage it does not carry all yield null.
    // TA2: the Kotlin reader of the native description decides which tracks are refused and which figures the settings screen prints; a layout slip (the v2 reader on a v3 array) admits an
    //      unplayable pair, refuses a playable one, or prints a stage's block size as the measured -3 dB point of the filter.
    // TA3: resampler_cascade.h kDescribe* layout (version 3, header 18, stride 13); F-RS-G (the minimum-phase peak-build rule folded into status 2); NativeResamplerBridge.parseDescription.
    @Test
    fun `the description reader honours the layout and the ceiling arithmetic`() {
        fun header(
            status: Double, stages: Int, ws: Double, perCh: Double, peak: Double = ws, channels: Double = 1.0, span: Double = 900.0,
            ripple: Double = Double.NaN, f3: Double = Double.NaN, phase: Double = Double.NaN,
        ): DoubleArray = doubleArrayOf(
            3.0, status, stages.toDouble(), 13.0, 100.0, 50.0, 1000.0, ws, perCh, 33554432.0, 147.0, 160.0, peak, channels, span, ripple, f3, phase,
        )
        val stage = doubleArrayOf(4.0, 2.0, 1.0, 44100.0, 88200.0, 1339.0, 8192.0, 0.0, 0.98, 21.08, 669.0, 4096.0, 2.0)
        val over = NativeResamplerBridge.parseDescription(header(2.0, 1, 40e6, 1e6, peak = 90e6) + stage)
        assertNotNull(over)
        assertEquals(NativeResamplerBridge.STATUS_MEMORY_CEILING, over!!.status)
        assertTrue(over.exceedsCeiling())
        assertEquals(1, over.stages.size)
        assertEquals(4, over.stages[0].kind)
        assertEquals(2, over.stages[0].p)
        assertEquals(88200, over.stages[0].rateOut)
        assertEquals(1339, over.stages[0].taps)
        assertEquals(2, over.stages[0].engine)
        assertEquals(90_000_000L, over.peakBuildBytes)
        assertEquals(1, over.channels)
        assertEquals(900.0, over.spanSourceFrames, 0.0)
        assertTrue("unmeasured figures stay NaN", over.passbandRippleDb.isNaN() && over.minus3dBHz.isNaN() && over.phaseDeviationDeg.isNaN())

        val measured = NativeResamplerBridge.parseDescription(header(0.0, 0, 1.0, 1.0, ripple = 0.0012, f3 = 21_900.0, phase = 1.5))
        assertNotNull(measured)
        assertEquals(0.0012, measured!!.passbandRippleDb, 0.0)
        assertEquals(21_900.0, measured.minus3dBHz, 0.0)
        assertEquals(1.5, measured.phaseDeviationDeg, 0.0)

        val ok = NativeResamplerBridge.parseDescription(header(0.0, 0, 30.0 * 1024 * 1024, 2.0 * 1024 * 1024))
        assertNotNull(ok)
        assertFalse("30 MB at its own channel count is under the 32 MB ceiling", ok!!.exceedsCeiling())
        val tooBig = NativeResamplerBridge.parseDescription(header(0.0, 0, 34.0 * 1024 * 1024, 2.0 * 1024 * 1024))
        assertNotNull(tooBig)
        assertTrue("34 MB at its own channel count exceeds the 32 MB ceiling (no per-channel add on top)", tooBig!!.exceedsCeiling())

        // a minimum-phase refusal: the working set fits, the BUILD PEAK does not -- native folds it into status 2, and the reader honours it
        val minPhaseRefusal = NativeResamplerBridge.parseDescription(header(2.0, 0, 20.0 * 1024 * 1024, 1.0 * 1024 * 1024, peak = 50.0 * 1024 * 1024))
        assertNotNull(minPhaseRefusal)
        assertTrue(minPhaseRefusal!!.exceedsCeiling())

        val v1 = doubleArrayOf(1.0, 0.0, 0.0, 12.0, 100.0, 50.0, 1000.0, 1.0, 1.0, 33554432.0, 147.0, 160.0)   // version 1, header 12, stride 12
        assertNull("a version-1 array must not be read as version 3", NativeResamplerBridge.parseDescription(v1))
        val v2 = header(0.0, 0, 1.0, 1.0).copyOf(15).also { it[0] = 2.0 }   // version 2: header 15
        assertNull("a version-2 array must not be read as version 3", NativeResamplerBridge.parseDescription(v2))
        assertNull(NativeResamplerBridge.parseDescription(doubleArrayOf(4.0) + header(0.0, 0, 1.0, 1.0).drop(1)))
        assertNull(NativeResamplerBridge.parseDescription(header(0.0, 0, 1.0, 1.0).copyOf(17)))
        assertNull(NativeResamplerBridge.parseDescription(header(0.0, 1, 1.0, 1.0)))   // announces a stage it does not carry
        val badStride = header(0.0, 0, 1.0, 1.0).also { it[3] = 12.0 }
        assertNull(NativeResamplerBridge.parseDescription(badStride))
    }

    // TA1: the DEFAULT probe on a host without the native library answers "not exceeded" (it neither throws nor refuses), so
    //      evaluate with its default argument admits a 44.1 -> 48 conversion for transformation, as before the rite.
    // TA2: nothing: test infrastructure and fail-open on a build without the engine; on a device the library is always present
    //      (the Engine cannot play without it), so this arm never decides a listener's track.
    // TA3: SourceAdmissionPolicy.nativeResamplerCeilingExceeded "a host without the native library answers not exceeded";
    //      the existing admission suites (ResamplingArchitectureTest) run on this default.
    @Test
    fun `the default probe fails open on a host without the native library`() {
        assertFalse(nativeResamplerCeilingExceeded(44100, 48000, 2, ResamplerFilterMode.MATHEMATICAL.nativeValue))
        val result = SourceAdmissionPolicy.evaluate(SourceFormat(44100, 2, 32), 48000, 2)
        assertTrue(result.toString(), result is SourceAdmissionResult.RequiresTransformation)
    }
}
