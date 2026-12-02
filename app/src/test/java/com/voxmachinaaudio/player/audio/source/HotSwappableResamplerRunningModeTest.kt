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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Even Interval G2: `HotSwappableResamplerSource.filterMode` IS the mode that RUNS, not the one last offered
 * (campaign section 2.4, Juris P2-2). Pure JVM: a fake resampler through the `resamplerFactory` seam, the ceiling and
 * replay-window predicates injected. Everything that names "the mode" (the doors' probes, the diagnostics configuration,
 * the Pipeline Card, the ViewModel's re-alignment) derives from this property, so its three behaviours are pinned here:
 * an accepted offer changes it only when the pacing thread DRAINS the offer; a refusal at the offer or at the drain leaves
 * it at the kept mode with the typed reason delivered; the applied callback carries the mode now running.
 */
class HotSwappableResamplerRunningModeTest {

    private class Pcm(override val sampleRateHz: Int, override val channelCount: Int = 2) : PcmFloatSource {
        override val sourceBitDepth = 24
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            target.fill(0.25f, 0, requestedFrames * channelCount)
            return requestedFrames
        }
        override fun close() = Unit
    }

    private class FakeResampler(private val up: PcmFloatSource, val plan: ResamplePlan) : PcmFloatSource {
        var closed = false
        override val sampleRateHz get() = plan.targetRateHz
        override val channelCount get() = up.channelCount
        override val sourceBitDepth get() = up.sourceBitDepth
        override val isExhausted get() = up.isExhausted
        override fun readInterleaved(target: FloatArray, requestedFrames: Int) = up.readInterleaved(target, requestedFrames)
        override fun close() { closed = true }
    }

    private val built = ArrayList<ResamplePlan>()

    private fun hws(
        inRate: Int, outRate: Int,
        mode: ResamplerFilterMode = ResamplerFilterMode.MATHEMATICAL,
        ceiling: (Int, Int, Int, Int) -> Boolean = { _, _, _, _ -> false },
        factory: (PcmFloatSource, ResamplePlan) -> PcmFloatSource = { up, plan -> built.add(plan); FakeResampler(up, plan) },
    ) = HotSwappableResamplerSource(
        inner = Pcm(inRate), inputRateHz = inRate, outputRateHz = outRate, filterMode = mode,
        resamplerFactory = factory, resamplerCeilingExceeded = ceiling, replayWindow = { _, _, _, _ -> 1_000 },
        stageExecutor = java.util.concurrent.Executor { it.run() },  // a DIRECT executor: the staged build runs at the offer, so the toggle drains at the next read
    )

    // TA1: construct under MATHEMATICAL at 44.1 -> 48; filterMode reads MATHEMATICAL. An ACCEPTED offer of BRICKWALL (no ceiling hit) returns null and filterMode STILL reads MATHEMATICAL (the offer is
    //   pending: running is not last-offered); after the pacing thread's next read drains it, filterMode reads BRICKWALL, the factory built exactly one successor under BRICKWALL at 44100 -> 48000,
    //   and onFilterModeApplied fired once with (BRICKWALL, 44100) -- the APPLIED mode and the source rate, never the preference.
    //   The control: a same-mode offer drains to nothing (no rebuild, no callback). Last write wins: two offers before one read apply only the second.
    // TA2: the card and the doors name the filter that plays, and a change shows when it plays.
    // TA3: HotSwappableResamplerSource.filterMode / offerFilterMode / drainPendingFilterMode / onFilterModeApplied.
    @Test
    fun `the running mode changes at the drain, and the applied callback carries it`() {
        val h = hws(44_100, 48_000)
        val applied = ArrayList<Pair<ResamplerFilterMode, Int>>()
        h.onFilterModeApplied = { m, r -> applied.add(m to r) }
        assertEquals(ResamplerFilterMode.MATHEMATICAL, h.filterMode)
        built.clear()

        assertNull(h.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        assertEquals("offered, not yet running", ResamplerFilterMode.MATHEMATICAL, h.filterMode)
        assertTrue(applied.isEmpty())

        h.readInterleaved(FloatArray(2 * 64), 64)
        assertEquals(ResamplerFilterMode.BRICKWALL, h.filterMode)
        assertEquals(listOf(ResamplerFilterMode.BRICKWALL to 44_100), applied)
        assertEquals(1, built.size)
        assertEquals(ResamplePlan(44_100, 48_000, filterMode = ResamplerFilterMode.BRICKWALL), built[0])

        assertNull(h.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        h.readInterleaved(FloatArray(2 * 64), 64)
        assertEquals("a same-mode offer is a no-op", 1, built.size)
        assertEquals(1, applied.size)

        h.offerFilterMode(ResamplerFilterMode.APODIZING)
        h.offerFilterMode(ResamplerFilterMode.MINIMUM_PHASE)
        h.readInterleaved(FloatArray(2 * 64), 64)
        assertEquals("last write wins", ResamplerFilterMode.MINIMUM_PHASE, h.filterMode)
        assertEquals(ResamplerFilterMode.MINIMUM_PHASE to 44_100, applied.last())
        assertEquals("staged at each accepted offer: BRICKWALL, APODIZING (superseded), MINIMUM_PHASE", 3, built.size)
    }

    // TA1: an offer the ceiling predicate refuses (BRICKWALL passes the ceiling for this pair, MATHEMATICAL does not -- the predicate is asked with the OFFERED native mode, 3) returns
    //   RESAMPLER_MEMORY_CEILING AT THE OFFER; filterMode stays MATHEMATICAL; nothing is queued (a later read builds nothing and fires nothing); a previously PENDING offer is left as it was
    //   (offer APODIZING accepted, then BRICKWALL refused: the read applies APODIZING).
    //   THE JURIS P2-2 SHAPE, against PRODUCTION (not the test's lambda): the wrapper's own `probeFilterMode(kept mode)` answers null (a near-ceiling pair playable under the kept mode is admitted) while
    //   `probeFilterMode(BRICKWALL)` answers the typed ceiling reason. (The doors ask with the PREFERENCE, `PlaybackEngine.preferredResamplerFilterMode()`, and fit-first falls back to the kept mode; source-pinned in
    //   ResamplerTruthSourcePinsTest and driven in HotSwappableResamplerStagedBuildTest / ResamplerCeilingDoorsTest.)
    // TA2: a listener who picks a filter the pair cannot hold keeps hearing the running one, uninterrupted, and the next track of the same pair is not refused on the strength of the refused choice.
    // TA3: F-RS-G (the 32 MB ceiling is asked by one predicate), P1-A (typed, never swallowed), Juris P2-2.
    @Test
    fun `an offer refused at the ceiling leaves the running mode, queues nothing, and the kept mode still admits the pair`() {
        val asked = ArrayList<List<Int>>()
        val ceiling: (Int, Int, Int, Int) -> Boolean = { s, t, c, m -> asked.add(listOf(s, t, c, m)); m == ResamplerFilterMode.BRICKWALL.nativeValue }
        val h = hws(44_100, 48_000, ceiling = ceiling)
        val applied = ArrayList<ResamplerFilterMode>()
        val refused = ArrayList<Pair<ResamplerFilterMode, AdmissionReason>>()
        h.onFilterModeApplied = { m, _ -> applied.add(m) }
        h.onFilterModeRefused = { m, r -> refused.add(m to r) }
        built.clear()

        assertEquals(AdmissionReason.RESAMPLER_MEMORY_CEILING, h.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        // fit-first: the construction asks the preferred mode (native 0) once, then the offer asks BRICKWALL (3)
        assertEquals(listOf(listOf(44_100, 48_000, 2, 0), listOf(44_100, 48_000, 2, 3)), asked)
        assertEquals(ResamplerFilterMode.MATHEMATICAL, h.filterMode)
        h.readInterleaved(FloatArray(2 * 64), 64)
        assertEquals(ResamplerFilterMode.MATHEMATICAL, h.filterMode)
        assertTrue(built.isEmpty()); assertTrue(applied.isEmpty()); assertTrue(refused.isEmpty())

        assertNull("the production probe admits the pair under the kept mode", h.probeFilterMode(h.filterMode))
        assertEquals("and refuses the preference's mode with the typed reason", AdmissionReason.RESAMPLER_MEMORY_CEILING, h.probeFilterMode(ResamplerFilterMode.BRICKWALL))

        assertNull(h.offerFilterMode(ResamplerFilterMode.APODIZING))
        assertEquals(AdmissionReason.RESAMPLER_MEMORY_CEILING, h.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        h.readInterleaved(FloatArray(2 * 64), 64)
        assertEquals("the earlier pending offer was left as it was", ResamplerFilterMode.APODIZING, h.filterMode)
        assertEquals(listOf(ResamplerFilterMode.APODIZING), applied)
    }

    private fun assertFalse(msg: String, v: Boolean) = assertTrue(msg, !v)

    // TA1: an offer accepted at the offer (ceiling clear) whose rebuild is REFUSED at the drain (the factory throws ResamplerBuildRefusedException(RESAMPLER_BUILD_FAILED) for the successor): filterMode stays
    //   at the kept mode, onFilterModeRefused fires once with (the refused mode, the typed reason), onFilterModeApplied does not fire, the running resampler is untouched (not closed), and the stream
    //   keeps reading. A later accepted offer under a working factory then applies normally.
    // TA2: the build can fail after the offer; the listener keeps their sound and the failure is typed, never swallowed.
    // TA3: drainPendingFilterMode refusal path; onFilterModeRefused; I-M-6.
    @Test
    fun `a rebuild refused at the drain keeps the running mode and the running resampler, with the typed reason`() {
        var failNext = false
        val made = ArrayList<FakeResampler>()
        val h = hws(44_100, 48_000, factory = { up, plan ->
            if (failNext) throw ResamplerBuildRefusedException(AdmissionReason.RESAMPLER_BUILD_FAILED, plan.sourceRateHz, plan.targetRateHz)
            FakeResampler(up, plan).also { made.add(it) }
        })
        val applied = ArrayList<ResamplerFilterMode>()
        val refused = ArrayList<Pair<ResamplerFilterMode, AdmissionReason>>()
        h.onFilterModeApplied = { m, _ -> applied.add(m) }
        h.onFilterModeRefused = { m, r -> refused.add(m to r) }

        failNext = true
        assertNull(h.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        assertEquals(64, h.readInterleaved(FloatArray(2 * 64), 64))
        assertEquals(ResamplerFilterMode.MATHEMATICAL, h.filterMode)
        assertEquals(listOf(ResamplerFilterMode.BRICKWALL to AdmissionReason.RESAMPLER_BUILD_FAILED), refused)
        assertTrue(applied.isEmpty())
        assertEquals(1, made.size)
        assertTrue("the running resampler was not closed", !made[0].closed)

        failNext = false
        assertNull(h.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        h.readInterleaved(FloatArray(2 * 64), 64)
        assertEquals(ResamplerFilterMode.BRICKWALL, h.filterMode)
        assertEquals(listOf(ResamplerFilterMode.BRICKWALL), applied)
        assertEquals(1, refused.size)
    }

    // TA1: in BYPASS (input rate == output rate: no resampler) an offer updates the running mode field at the drain (it will be the mode when a later track activates the resampler) but fires NO
    //   applied callback and builds nothing; the ceiling predicate is not asked (no conversion). Reconfiguring to a rate pair then builds under the offered mode, not the construction mode.
    // TA2: a bit-perfect-rate play has no filter to report; the chosen mode waits for the track that needs it.
    // TA3: drainPendingFilterMode bypass arm (I-M-4); reconfigure uses runningMode.
    @Test
    fun `in bypass an offer sets the running mode without a callback and the next conversion builds under it`() {
        var asked = 0
        val h = hws(48_000, 48_000, ceiling = { _, _, _, _ -> asked++; false })
        val applied = ArrayList<ResamplerFilterMode>()
        h.onFilterModeApplied = { m, _ -> applied.add(m) }
        built.clear()
        assertNull(h.offerFilterMode(ResamplerFilterMode.APODIZING))
        h.readInterleaved(FloatArray(2 * 64), 64)
        assertEquals(ResamplerFilterMode.APODIZING, h.filterMode)
        assertTrue(applied.isEmpty()); assertTrue(built.isEmpty()); assertEquals(0, asked)
        h.reconfigure(44_100)
        assertEquals(listOf(ResamplePlan(44_100, 48_000, filterMode = ResamplerFilterMode.APODIZING)), built)
    }
}
