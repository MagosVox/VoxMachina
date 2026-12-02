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

package com.voxmachinaaudio.player.audio.source

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerBuildRefusedException
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.engine.policy.AdmissionReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Rite of the Even Interval, G1-A act 3 fixup (P1-A): the typed refusal of [HotSwappableResamplerSource.offerFilterMode]
 * and of a rebuild that cannot be made, proven on the JVM with the ceiling predicate and the resampler factory injected.
 * No native library is loaded: the tail-drain half of the swap seam is native-backed and is witnessed on a device by
 * `HotSwappableResamplerSourceSwapWitnessTest` (androidTest).
 *
 * Every test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per
 * Doctrine/test_attestation_charter.md.
 */
class HotSwappableResamplerSourceRefusalTest {

    private class Upstream(
        override val sampleRateHz: Int = 44_100,
        override val channelCount: Int = 2,
    ) : PcmFloatSource {
        override val sourceBitDepth: Int = 24
        override val isExhausted: Boolean = false
        var closed = false
            private set
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            target.fill(0.25f, 0, requestedFrames * channelCount)
            return requestedFrames
        }
        override fun close() { closed = true }
    }

    private class FakeResampler(private val upstream: PcmFloatSource, val plan: ResamplePlan) : PcmFloatSource {
        var closed = false
            private set
        override val sampleRateHz: Int get() = plan.targetRateHz
        override val channelCount: Int get() = upstream.channelCount
        override val sourceBitDepth: Int get() = upstream.sourceBitDepth
        override val isExhausted: Boolean get() = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            target.fill(plan.filterMode.nativeValue.toFloat() + 0.5f, 0, requestedFrames * channelCount)
            return requestedFrames
        }
        override fun close() { closed = true; upstream.close() }
    }

    /** A factory that builds [FakeResampler]s, and refuses (throws the typed exception) for the modes in [refuse]. */
    private class Factory(val refuse: MutableMap<ResamplerFilterMode, AdmissionReason> = mutableMapOf()) {
        val built = mutableListOf<FakeResampler>()
        val fn: (PcmFloatSource, ResamplePlan) -> PcmFloatSource = { up, plan ->
            val why = refuse[plan.filterMode]
            if (why != null) throw ResamplerBuildRefusedException(why, plan.sourceRateHz, plan.targetRateHz)
            FakeResampler(up, plan).also { built.add(it) }
        }
    }

    private class Probe(var answer: (Int, Int, Int, Int) -> Boolean = { _, _, _, _ -> false }) {
        val asked = mutableListOf<List<Int>>()
        val fn: (Int, Int, Int, Int) -> Boolean = { s, t, c, m -> asked.add(listOf(s, t, c, m)); answer(s, t, c, m) }
    }

    private fun subject(
        factory: Factory, probe: Probe, inRate: Int = 44_100, outRate: Int = 48_000, channels: Int = 2,
        mode: ResamplerFilterMode = ResamplerFilterMode.MATHEMATICAL,
    ) = HotSwappableResamplerSource(
        inner = Upstream(inRate, channels), inputRateHz = inRate, outputRateHz = outRate, filterMode = mode,
        resamplerFactory = factory.fn, resamplerCeilingExceeded = probe.fn,
        replayWindow = { _, _, _, _ -> 1_000 },  // gives the pair a ring: without one the staged toggle has nothing to share and never installs (see report)
        stageExecutor = java.util.concurrent.Executor { it.run() },  // a DIRECT executor: the staged build runs at the offer, so the toggle drains at the next read
    )

    // TA1: with the probe answering "exceeded", offerFilterMode(BRICKWALL) returns exactly AdmissionReason.RESAMPLER_MEMORY_CEILING;
    //      the probe is asked once with (44100, 48000, 2 channels, BRICKWALL.nativeValue = 3); after a read nothing was rebuilt
    //      (one resampler ever built), the running resampler is the original and is NOT closed, and onFilterModeApplied never fired.
    // TA2: a listener who chooses a sharper filter for a pair whose sharper build would not fit in memory keeps hearing the
    //      filter that is running, and is told why - the stream is never torn down for a build that cannot be made.
    // TA3: F-RS-G (the 32 MB per-handle ceiling is the sole refusal ground, asked by ONE predicate at admission, at every build and
    //      at the offer); P1-A (refused loud and typed, never swallowed); I-M-3 (no gap where the resampler is null).
    @Test
    fun `an offer whose rebuild passes the ceiling is refused typed and changes nothing`() {
        val factory = Factory()
        val probe = Probe { _, _, _, m -> m == ResamplerFilterMode.BRICKWALL.nativeValue }
        val s = subject(factory, probe)
        var applied = 0
        s.onFilterModeApplied = { _, _ -> applied++ }
        val buf = FloatArray(8)

        assertEquals(AdmissionReason.RESAMPLER_MEMORY_CEILING, s.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        // fit-first (Even Interval G2): the construction asks the PREFERRED mode (MATHEMATICAL, native 0) once, then the offer asks BRICKWALL (3)
        assertEquals(listOf(listOf(44_100, 48_000, 2, 0), listOf(44_100, 48_000, 2, 3)), probe.asked)

        assertEquals(4, s.readInterleaved(buf, 4))
        assertEquals("the running MATHEMATICAL resampler (fills 0.5) still serves", 0.5f, buf[0], 0f)
        assertEquals("nothing rebuilt", 1, factory.built.size)
        assertFalse("the running resampler was not closed", factory.built[0].closed)
        assertEquals(0, applied)
    }

    // TA1: POSITIVE CONTROL. The same offer with the probe answering "within the ceiling" returns null, and the next read rebuilds under
    //      the offered mode (a second resampler built with BRICKWALL, the first closed, the read served by the new one) and fires
    //      onFilterModeApplied(BRICKWALL, 44100) once: the refusal above comes from the probe's answer, not from the offer path.
    // TA2: a pair that fits must never be turned away: the sharper filter is applied when asked for.
    // TA3: F-RS-G "in-S never refused"; I-M-3; I-M-5.
    @Test
    fun `the same offer within the ceiling is queued and applied at the next read`() {
        val factory = Factory()
        val s = subject(factory, Probe())
        val applied = mutableListOf<Pair<ResamplerFilterMode, Int>>()
        s.onFilterModeApplied = { m, r -> applied.add(m to r) }
        val buf = FloatArray(8)

        assertNull(s.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        assertEquals(4, s.readInterleaved(buf, 4))

        assertEquals(2, factory.built.size)
        assertEquals(ResamplerFilterMode.BRICKWALL, factory.built[1].plan.filterMode)
        assertTrue(factory.built[0].closed)
        assertEquals("the new BRICKWALL resampler (fills 3.5) serves", 3.5f, buf[0], 0f)
        assertEquals(listOf(ResamplerFilterMode.BRICKWALL to 44_100), applied)
    }

    // TA1: a refused offer leaves an earlier ACCEPTED pending offer exactly as it was: offer(BRICKWALL) accepted then offer(MATHEMATICAL)
    //      refused leaves BRICKWALL pending (the next read builds BRICKWALL, not MATHEMATICAL and not nothing), and the refusal is
    //      not last-write-wins over it.
    // TA2: a listener's accepted choice is not silently overwritten by a refused later one.
    // TA3: I-M-5 (last accepted write wins; a refusal is not a write); P1-A.
    @Test
    fun `a refused offer does not displace an earlier accepted pending offer`() {
        val factory = Factory()
        // Start under BRICKWALL so that offering MATHEMATICAL is a real rebuild; the probe refuses only MATHEMATICAL.
        val probe = Probe { _, _, _, m -> m == ResamplerFilterMode.MATHEMATICAL.nativeValue }
        val s = subject(factory, probe, mode = ResamplerFilterMode.APODIZING)
        assertNull(s.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        assertEquals(AdmissionReason.RESAMPLER_MEMORY_CEILING, s.offerFilterMode(ResamplerFilterMode.MATHEMATICAL))
        s.readInterleaved(FloatArray(8), 4)
        assertEquals(ResamplerFilterMode.BRICKWALL, factory.built.last().plan.filterMode)
    }

    // TA1: in bypass (input rate == output rate) the probe is never consulted and the offer returns null (it only updates the mode field
    //      for the next activation); a zero-rate-unconfigured wrapper cannot occur (init configures), but the probe is asked with the
    //      CURRENT input rate after a reconfigure: reconfigure(96000) then offer asks (96000, 48000, ...).
    // TA2: a track that needs no conversion pays for and is refused by no resampler; a later track at another rate is probed at ITS rate.
    // TA3: I-0-2 (bypass allocates nothing); F-RS-G (the ceiling concerns conversions only); I-M-4.
    @Test
    fun `bypass never consults the probe and a reconfigured rate is the rate probed`() {
        val factory = Factory()
        val probe = Probe { _, _, _, _ -> true }
        val s = subject(factory, probe, inRate = 48_000, outRate = 48_000)
        assertNull(s.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        assertTrue("bypass: the probe was never asked", probe.asked.isEmpty())

        probe.answer = { _, _, _, _ -> false }
        s.reconfigure(96_000)
        probe.answer = { _, _, _, _ -> true }
        assertEquals(AdmissionReason.RESAMPLER_MEMORY_CEILING, s.offerFilterMode(ResamplerFilterMode.MATHEMATICAL))
        assertEquals(listOf(96_000, 48_000, 2, 0), probe.asked.last())
    }

    // TA1: the channel count handed to the probe is the inner's (a 6-channel track is probed at 6).
    // TA2: the working set grows per channel; a probe asked at stereo for a 6-channel track would admit a build that does not fit.
    // TA3: F-RS-G (ceiling measured at the handle's channel count, as built).
    @Test
    fun `the probe is asked at the inner's channel count`() {
        val probe = Probe()
        val s = subject(Factory(), probe, channels = 6)
        s.offerFilterMode(ResamplerFilterMode.BRICKWALL)
        assertTrue("the construction (fit-first) and the offer both ask: ${probe.asked}", probe.asked.size == 2)
        assertTrue("every ask is at the inner's 6 channels", probe.asked.all { it[2] == 6 })
    }

    // TA1: an offer ACCEPTED at offer time whose rebuild is then refused at the drain (the factory throws
    //      ResamplerBuildRefusedException(RESAMPLER_BUILD_FAILED)) keeps the current mode and the running resampler (not closed, still
    //      serving, no new one installed), fires onFilterModeRefused(BRICKWALL, RESAMPLER_BUILD_FAILED) exactly once, and never fires
    //      onFilterModeApplied; the read itself still returns the old resampler's frames (no starved call, no exception).
    // TA2: a native build that fails between the offer and the drain must not take the song down, nor leave the listener believing the
    //      filter changed.
    // TA3: P1-A (a late refusal at drain time keeps the old mode and is delivered, never swallowed); I-M-3.
    @Test
    fun `a rebuild refused at the drain keeps the old mode and reports the typed reason`() {
        val factory = Factory()
        val s = subject(factory, Probe())
        val refused = mutableListOf<Pair<ResamplerFilterMode, AdmissionReason>>()
        var applied = 0
        s.onFilterModeRefused = { m, r -> refused.add(m to r) }
        s.onFilterModeApplied = { _, _ -> applied++ }
        factory.refuse[ResamplerFilterMode.BRICKWALL] = AdmissionReason.RESAMPLER_BUILD_FAILED
        val buf = FloatArray(8)

        assertNull("accepted at offer time (the probe said it fits)", s.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        assertEquals(4, s.readInterleaved(buf, 4))

        assertEquals(listOf(ResamplerFilterMode.BRICKWALL to AdmissionReason.RESAMPLER_BUILD_FAILED), refused)
        assertEquals(0, applied)
        assertEquals("only the original resampler exists", 1, factory.built.size)
        assertFalse(factory.built[0].closed)
        assertEquals("the old MATHEMATICAL resampler (0.5) served the read", 0.5f, buf[0], 0f)

        // And the mode really is unchanged: a later, buildable BRICKWALL offer is a real change (not swallowed by a same-mode guard).
        factory.refuse.clear()
        assertNull(s.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        s.readInterleaved(buf, 4)
        assertEquals(2, factory.built.size)
        assertEquals(3.5f, buf[0], 0f)
        assertEquals("the retried change is applied once, now that it can be built", 1, applied)
    }

    // TA1: reconfigure to a new input rate whose build is refused throws the typed exception to the caller and leaves the wrapper as it
    //      was: the previous resampler is still active, NOT closed, and still serves (the factory is called before anything changes);
    //      a following reconfigure to the SAME old rate is a no-op (currentInputRateHz was not advanced).
    // TA2: a next track whose conversion cannot be built must not leave the stream with a half-installed resampler; the caller learns the
    //      refusal (the session skips the track) and the running one stays valid.
    // TA3: P1-A (refused everywhere, typed); I-0-1 (the old resampler closed only AFTER the new is installed); I-0-4.
    @Test
    fun `a refused reconfigure leaves the wrapper as it was`() {
        val factory = Factory()
        val s = subject(factory, Probe())
        factory.refuse[ResamplerFilterMode.MATHEMATICAL] = AdmissionReason.RESAMPLER_MEMORY_CEILING
        try {
            s.reconfigure(96_000)
            fail("the refusal must reach the caller")
        } catch (e: ResamplerBuildRefusedException) {
            assertEquals(AdmissionReason.RESAMPLER_MEMORY_CEILING, e.reason)
        }
        assertTrue(s.isResamplerActive)
        assertEquals(1, factory.built.size)
        assertFalse(factory.built[0].closed)
        val buf = FloatArray(8)
        assertEquals(4, s.readInterleaved(buf, 4))
        assertEquals(0.5f, buf[0], 0f)
        s.reconfigure(44_100)  // still the current rate: a no-op, no rebuild
        assertEquals(1, factory.built.size)
    }

    // TA1: the exception's reason survives into the typed accessor and its sentence names both rates; RESAMPLER_MEMORY_CEILING's sentence
    //      is the exact sentence "The sample-rate conversion from X Hz to Y Hz would take more memory than the resampler may hold, so it was not played.", RESAMPLER_BUILD_FAILED's the exact "...could not be built, so it was not played." and the reason's
    //      phrase "resampler could not be built"; the two reasons are distinct AdmissionReason entries with distinct messages.
    // TA2: the listener's skip card says what happened to THIS conversion (rates named) and why, in plain terms.
    // TA3: AdmissionReason.RESAMPLER_MEMORY_CEILING / RESAMPLER_BUILD_FAILED; E23.
    @Test
    fun `the typed exception carries the reason and a sentence naming both rates`() {
        val ceiling = ResamplerBuildRefusedException(AdmissionReason.RESAMPLER_MEMORY_CEILING, 44_101, 192_001)
        val failed = ResamplerBuildRefusedException(AdmissionReason.RESAMPLER_BUILD_FAILED, 44_101, 192_001)
        assertSame(AdmissionReason.RESAMPLER_MEMORY_CEILING, ceiling.reason)
        assertSame(AdmissionReason.RESAMPLER_BUILD_FAILED, failed.reason)
        for (e in listOf(ceiling, failed)) {
            assertTrue(e.message, e.message!!.contains("44101 Hz") && e.message!!.contains("192001 Hz"))
        }
        assertEquals("The sample-rate conversion from 44101 Hz to 192001 Hz would take more memory than the resampler may hold, so it was not played.", ceiling.message)
        assertEquals("The sample-rate conversion from 44101 Hz to 192001 Hz could not be built, so it was not played.", failed.message)
        assertEquals("resampler could not be built", AdmissionReason.RESAMPLER_BUILD_FAILED.message)
        assertTrue(AdmissionReason.RESAMPLER_MEMORY_CEILING.message != AdmissionReason.RESAMPLER_BUILD_FAILED.message)
    }
}
