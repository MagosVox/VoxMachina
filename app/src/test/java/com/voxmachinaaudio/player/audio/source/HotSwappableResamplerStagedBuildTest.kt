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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Rite of the Even Interval G2, the STAGED BUILD and FIT-FIRST (campaign section 2.3 "the offer side and its thread"). Pure JVM: a fake resampler through
 * the `resamplerFactory` seam, the ceiling probe and the replay window injected, the stage executor either a MANUAL queue (the test decides when the
 * build runs) or the default daemon thread.
 *
 * What is proven: the successor is built OFF the offering thread and off the pacing thread; the pacing read installs it only when finished AND still the
 * one for this pair; a stale one is destroyed and never installed; `stageForRate` is claimed by `reconfigure` (else the inline build is the declared
 * fallback); an uninstalled kernel is closed at `close()`; and fit-first builds a pair under MATHEMATICAL when the preference does not fit and says so.
 */
class HotSwappableResamplerStagedBuildTest {

    private class Pcm(override val sampleRateHz: Int, override val channelCount: Int = 2) : PcmFloatSource {
        override val sourceBitDepth = 24
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int { target.fill(0.25f, 0, requestedFrames * channelCount); return requestedFrames }
        override fun close() = Unit
    }

    private class Fake(private val up: PcmFloatSource, val plan: ResamplePlan, val builtOn: String) : PcmFloatSource {
        @Volatile var closed = false
        override val sampleRateHz get() = plan.targetRateHz
        override val channelCount get() = up.channelCount
        override val sourceBitDepth get() = up.sourceBitDepth
        override val isExhausted get() = up.isExhausted
        override fun readInterleaved(target: FloatArray, requestedFrames: Int) = up.readInterleaved(target, requestedFrames)
        override fun close() { closed = true }
    }

    /** The test decides when a staged build runs. */
    private class Manual : Executor {
        val tasks = ArrayList<Runnable>()
        override fun execute(command: Runnable) { tasks.add(command) }
        fun runAll() { val t = ArrayList(tasks); tasks.clear(); t.forEach { it.run() } }
    }

    private val built = ArrayList<Fake>()
    private var exceeded: (Int, Int, Int, Int) -> Boolean = { _, _, _, _ -> false }

    private fun hws(
        mode: ResamplerFilterMode = ResamplerFilterMode.MATHEMATICAL, inRate: Int = 44_100, executor: Executor? = Manual(),
        refuse: (ResamplePlan) -> Boolean = { false },
        window: Int? = 1_000,
    ) = HotSwappableResamplerSource(
        inner = Pcm(inRate), inputRateHz = inRate, outputRateHz = 48_000, filterMode = mode,
        resamplerFactory = { up, plan ->
            // the real funnel (NativeResamplingPcmSource's constructor) asks the same ceiling predicate and throws typed
            if (refuse(plan) || exceeded(plan.sourceRateHz, plan.targetRateHz, 2, plan.filterMode.nativeValue)) throw ResamplerBuildRefusedException(AdmissionReason.RESAMPLER_MEMORY_CEILING, plan.sourceRateHz, plan.targetRateHz)
            Fake(up, plan, Thread.currentThread().name).also { built.add(it) }
        },
        resamplerCeilingExceeded = { s, t, c, m -> exceeded(s, t, c, m) },
        replayWindow = { _, _, _, _ -> window },
        stageExecutor = executor,
    )

    // TA1: with a MANUAL stage executor: an accepted offer builds NOTHING on the caller's thread (only the construction's kernel exists, one queued task); a read BEFORE the task runs serves the running kernel, installs nothing, fires nothing
    //   and leaves the offer pending (isFilterModeOfferPending true, filterMode still MATHEMATICAL); after the task runs (the build on the executor), the next read installs it: filterMode BRICKWALL, the old kernel closed, onFilterModeApplied(BRICKWALL, 44100)
    //   once, the offer no longer pending. The installed kernel is the one the task built.
    // TA2: a minimum-phase create takes 35 to 130 ms on a host and more on a phone; on the pacing thread it would underrun the transport. The pacing read never waits for a build.
    // TA3: HotSwappableResamplerSource.stage / drainPendingFilterMode (staged build).
    @Test
    fun `an offer builds on the executor and the pacing read installs only a finished kernel`() {
        val ex = Manual()
        val s = hws(executor = ex)
        val applied = ArrayList<Pair<ResamplerFilterMode, Int>>()
        s.onFilterModeApplied = { m, r -> applied.add(m to r) }
        val initial = built[0]

        assertNull(s.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        assertEquals("nothing was built on the offering thread", 1, built.size)
        assertEquals(1, ex.tasks.size)
        assertTrue(s.isFilterModeOfferPending)

        assertEquals(8, s.readInterleaved(FloatArray(16), 8))
        assertEquals("the read waits for nothing and installs nothing", ResamplerFilterMode.MATHEMATICAL, s.filterMode)
        assertFalse(initial.closed); assertTrue(applied.isEmpty()); assertTrue(s.isFilterModeOfferPending)

        ex.runAll()
        assertEquals(2, built.size)
        assertEquals(ResamplerFilterMode.BRICKWALL, built[1].plan.filterMode)
        s.readInterleaved(FloatArray(16), 8)
        assertEquals(ResamplerFilterMode.BRICKWALL, s.filterMode)
        assertTrue(initial.closed); assertFalse(built[1].closed)
        assertEquals(listOf(ResamplerFilterMode.BRICKWALL to 44_100), applied)
        assertFalse(s.isFilterModeOfferPending)
    }

    // TA1: the DEFAULT executor is a daemon thread named "resampler-stage": the factory is invoked on it (not the test thread); the pending offer then drains at a later read without any explicit wait by the reader (polled up to 3 s here).
    // TA2: the build happens off the pacing thread in production, with no executor to configure.
    // TA3: the lazily created single-thread daemon executor; shut down in close().
    @Test
    fun `the default executor is a daemon thread of its own`() {
        val s = hws(executor = null)
        val gate = CountDownLatch(1)
        s.onFilterModeApplied = { _, _ -> gate.countDown() }
        assertNull(s.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (gate.count > 0 && System.nanoTime() < deadline) { s.readInterleaved(FloatArray(16), 8); Thread.sleep(5) }
        assertEquals("the offer drained", 0L, gate.count)
        assertEquals("resampler-stage", built[1].builtOn)
        assertNotEquals(Thread.currentThread().name, built[1].builtOn)
        s.close()
    }

    // TA1: STALE: a kernel staged for 44.1 kHz whose pair then changes (reconfigure to 88.2 kHz before the pacing read) is never installed: reconfigure builds the new pair inline (it does not claim a kernel of another key), the stale toggle slot
    //   is discarded at the rate change so its queued build is cancelled and never runs (wave 9), the offer does not rebuild the old pair, and the mode (BRICKWALL, the preference the offer recorded) survives the rate change: the new pair was built under it.
    // TA2: a rate change between the offer and the drain must not resurrect a kernel for the wrong rate.
    // TA3: Staged.matches (source rate, mode, channels, shares-ring, ring identity); "uninstalled staged kernels destroyed on replacement".
    @Test
    fun `a staged kernel for another pair is destroyed and never installed`() {
        val ex = Manual()
        val s = hws(executor = ex)
        assertNull(s.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        s.reconfigure(88_200)
        ex.runAll()
        // wave 9: the rate change discards the toggle slot, so its queued build is CANCELLED and skips: the stale kernel is never even built.
        assertEquals("init + the rate change's inline build; the stale toggle build was cancelled and skipped", 2, built.size)
        assertTrue("no stale 44.1 kHz toggle kernel was built", built.none { it.plan.sourceRateHz == 44_100 && it !== built[0] })
        val inline = built.first { it.plan.sourceRateHz == 88_200 }
        assertEquals(ResamplerFilterMode.BRICKWALL, inline.plan.filterMode)
        assertFalse(inline.closed)
        s.readInterleaved(FloatArray(16), 8)  // the drain finds the running mode already equal to the offer
        assertEquals(ResamplerFilterMode.BRICKWALL, s.filterMode)
        assertFalse("the new pair's kernel keeps playing", inline.closed)
    }

    // TA1: stageForRate(96000) (the queue bridge calls it just before prepareSwap) builds the next pair's kernel on the executor under the fit mode; reconfigure(96000) CLAIMS it: the factory is not called again, the claimed kernel is the active one,
    //   the old kernel is retired. The declared fallback: stageForRate(96000) then reconfigure(88200) builds the 88.2 kHz kernel inline and destroys the unclaimed one. stageForRate(48000) (the output rate: bypass) stages nothing.
    // TA2: the gapless rate change installs a finished kernel inside the commit instead of building one there.
    // TA3: HotSwappableResamplerSource.stageForRate / reconfigure claim; QueueEventBridge FloatPayload arm.
    @Test
    fun `stageForRate is claimed by the matching reconfigure, else the inline build is the fallback`() {
        val ex = Manual()
        val s = hws(executor = ex)
        s.stageForRate(48_000)
        assertTrue("the output rate is bypass: nothing staged", ex.tasks.isEmpty())
        s.stageForRate(96_000)
        assertEquals(1, ex.tasks.size)
        ex.runAll()
        assertEquals(2, built.size)
        val staged = built[1]
        s.reconfigure(96_000)
        assertEquals("claimed: no further build", 2, built.size)
        assertFalse(staged.closed); assertTrue(built[0].closed)

        val s2 = hws(executor = ex)
        built.clear()
        s2.stageForRate(96_000); ex.runAll()
        val unclaimed = built.last()
        s2.reconfigure(88_200)
        assertEquals("the declared fallback builds inline", 88_200, built.last().plan.sourceRateHz)
        assertTrue("the unclaimed staged kernel is destroyed", unclaimed.closed)
    }

    // TA1: an uninstalled staged kernel is closed at close() (a session ends with a toggle pending): offer, run the build, close without a read: the staged kernel and the running one are both closed.
    // TA2: no native handle outlives the session.
    // TA3: close() discards the staged kernel.
    @Test
    fun `an uninstalled staged kernel is closed with the session`() {
        val ex = Manual()
        val s = hws(executor = ex)
        s.offerFilterMode(ResamplerFilterMode.BRICKWALL)
        ex.runAll()
        val stagedKernel = built[1]
        s.close()
        assertTrue(stagedKernel.closed); assertTrue(built[0].closed)
    }

    // TA1: a staged build the factory REFUSES (typed) reaches onFilterModeRefused(mode, reason) at the pacing read, once; the running kernel and mode are untouched and the offer is no longer pending (no retry loop).
    // TA2: a build that cannot be made is a typed refusal, never a hang.
    // TA3: drainPendingFilterMode refusal path (staged).
    @Test
    fun `a refused staged build is delivered typed at the read and the running kernel is kept`() {
        val ex = Manual()
        val s = hws(executor = ex, refuse = { it.filterMode == ResamplerFilterMode.BRICKWALL })
        val refused = ArrayList<Pair<ResamplerFilterMode, AdmissionReason>>()
        s.onFilterModeRefused = { m, r -> refused.add(m to r) }
        assertNull(s.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        ex.runAll()
        s.readInterleaved(FloatArray(16), 8)
        assertEquals(listOf(ResamplerFilterMode.BRICKWALL to AdmissionReason.RESAMPLER_MEMORY_CEILING), refused)
        assertEquals(ResamplerFilterMode.MATHEMATICAL, s.filterMode)
        assertFalse(built[0].closed); assertFalse(s.isFilterModeOfferPending)
    }

    // ---- D3: A TOGGLE WITH NO RING ----

    // TA1: D3 (the ring-less toggle). A pair whose modes have NO description (the replay window answers null for every mode: a host without the native library, an undescribed mode, or replay switched off) has no input ring, so a toggle has
    //   nothing to replay from: it must still INSTALL, as the declared cold splice. With a direct stage executor: the offer is accepted (null), the next read installs the staged kernel -- filterMode BRICKWALL, onFilterModeApplied(BRICKWALL, 44100)
    //   once, the old kernel closed, the new one built under BRICKWALL (staged with a null ring), the offer no longer pending, and the read keeps returning frames (strict: no zero). The same through the MANUAL executor: pending until the
    //   build runs, installed at the read after. THE CURRENT CODE'S NEVER-INSTALL IS THE TA1: `stage()` returns without staging when `ring == null`, and `drainPendingFilterMode` then returns on every read, so the offer stays pending forever
    //   (this test fails there with filterMode still MATHEMATICAL and isFilterModeOfferPending still true).
    // TA2: a listener on a pair the native cannot describe who chooses a filter still gets it; the choice is never silently dropped.
    // TA3: HotSwappableResamplerSource.stage / drainPendingFilterMode, the declared cold splice (campaign section 2.3); Juris/Testificator finding D3.
    @Test
    fun `a toggle on a pair with no ring still installs, as a declared cold splice`() {
        val ex = Manual()
        val s = hws(executor = ex, window = null)
        val applied = ArrayList<Pair<ResamplerFilterMode, Int>>()
        s.onFilterModeApplied = { m, r -> applied.add(m to r) }
        val initial = built[0]
        assertNull(s.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        assertTrue(s.isFilterModeOfferPending)
        assertEquals("still the running kernel until the staged build is finished", 8, s.readInterleaved(FloatArray(16), 8))
        assertEquals(ResamplerFilterMode.MATHEMATICAL, s.filterMode)
        ex.runAll()
        assertEquals("the staged kernel was built under BRICKWALL", ResamplerFilterMode.BRICKWALL, built.last().plan.filterMode)
        assertEquals(8, s.readInterleaved(FloatArray(16), 8))
        assertEquals("the toggle installed at the read after the build", ResamplerFilterMode.BRICKWALL, s.filterMode)
        assertEquals(listOf(ResamplerFilterMode.BRICKWALL to 44_100), applied)
        assertTrue(initial.closed); assertFalse(built.last().closed)
        assertFalse(s.isFilterModeOfferPending)

        // and with a direct executor the same toggle installs at the very next read
        built.clear()
        val d = hws(executor = Executor { it.run() }, window = null)
        assertNull(d.offerFilterMode(ResamplerFilterMode.APODIZING))
        assertEquals(8, d.readInterleaved(FloatArray(16), 8))
        assertEquals(ResamplerFilterMode.APODIZING, d.filterMode)
    }

    // ---- WAVE 4: the staging slots, the CAS, close, orphans ----

    // TA1: stageForRate for the rate that is ALREADY running builds nothing: with a manual executor no task is queued and the factory is not called again (one kernel, the construction's); and a rate that differs does queue one build.
    // TA2: the queue bridge's call just before prepareSwap costs nothing when the next track shares the rate.
    // TA3: stageForRate same-rate guard (Even Interval G2 wave 4).
    @Test
    fun `stageForRate for the running rate builds nothing`() {
        val ex = Manual()
        val s = hws(executor = ex)
        val before = built.size
        s.stageForRate(44_100)
        assertTrue("no task for the running rate", ex.tasks.isEmpty())
        ex.runAll()
        assertEquals("the factory was not called", before, built.size)
        s.stageForRate(96_000)
        assertEquals("a different rate does queue one build", 1, ex.tasks.size)
    }

    // TA1: (wave 8, d) A TOGGLE OFFERED BETWEEN PREPARE AND COMMIT RESTAGES THE RATE SLOT UNDER THE NEW PREFERENCE, so the commit installs a FINISHED kernel and builds nothing inline. A DIRECT executor (a build runs at once, on the calling thread, recorded by the
    //   factory): stageForRate(96,000) stages a 96 kHz kernel under MATHEMATICAL; offerFilterMode(BRICKWALL) stages its own toggle kernel (44.1 kHz, the OTHER slot -- the next-rate kernel is not destroyed by it) AND restages the 96 kHz kernel under BRICKWALL
    //   (the stale MATHEMATICAL one is closed). Then reconfigure(96,000) runs on a thread named "pacing": the factory is NOT called (no kernel is built on the pacing thread), the active kernel is the restaged BRICKWALL 96 kHz one and still open.
    //   TA1 (the pre-wave-8 build): the commit found a kernel staged under the old fit, closed it at the mismatch and built the pair inline on the pacing thread (count + 1, built on "pacing").
    // TA2: a listener who changes the filter just before a gapless rate change gets the rate change installed from a finished kernel, never built inside the commit.
    // TA3: Staged slots (toggle vs next-rate); stage()/restage on a preference change; reconfigure claim.
    @Test
    fun `a toggle offered between prepare and commit restages the rate slot and the commit builds nothing`() {
        val s = hws(executor = Executor { it.run() })
        s.stageForRate(96_000)
        val firstRate = built.last()
        assertEquals(96_000, firstRate.plan.sourceRateHz)
        assertEquals(ResamplerFilterMode.MATHEMATICAL, firstRate.plan.filterMode)
        assertNull(s.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        assertTrue("the stale rate-slot kernel (old preference) was closed by the restage", firstRate.closed)
        val restaged = built.last { it.plan.sourceRateHz == 96_000 }
        assertEquals("the rate slot was restaged under the new preference", ResamplerFilterMode.BRICKWALL, restaged.plan.filterMode)
        assertFalse(restaged.closed)
        val toggle = built.last { it.plan.sourceRateHz == 44_100 && it !== built[0] }
        assertFalse("the toggle's own kernel (the other slot) is alive", toggle.closed)
        val count = built.size
        var pacingBuilt = -1
        val t = Thread({ s.reconfigure(96_000); pacingBuilt = built.size }, "pacing")
        t.start(); t.join()
        assertEquals("the commit built nothing (a finished kernel was installed)", count, pacingBuilt)
        assertTrue("no kernel was built on the pacing thread", built.none { it.builtOn == "pacing" })
        assertEquals(96_000, s.inputRateHz)
        assertEquals(ResamplerFilterMode.BRICKWALL, s.filterMode)
        assertFalse("the installed kernel is the restaged one and is open", restaged.closed)
    }

    // TA1: (wave 8, f) A SPAM OF OFFERS builds ONLY THE LIVE ONE. Twelve accepted offers cycling BRICKWALL, APODIZING, MINIMUM_PHASE are queued on a MANUAL executor; when the tasks run, every task whose staged kernel was replaced is CANCELLED and skips the build:
    //   the factory is called once more in total (built.size == 2: the construction's kernel + the last offer's), that kernel was built under the LAST offered mode, the read installs it, and onFilterModeApplied fires once, for that mode. TA1 (the pre-wave-8 build): every
    //   queued task built its kernel and then closed it (built.size == 13), a burst of throwaway native builds on the stage thread.
    // TA2: a listener who spins a filter selector does not pay for the builds they scrolled past.
    // TA3: Staged.cancelled / complete (cancelled skip); AtomicReference staged slot, CAS result honoured.
    @Test
    fun `a spam of offers builds only the live one and the cancelled tasks skip`() {
        val ex = Manual()
        val s = hws(executor = ex)
        val applied = ArrayList<ResamplerFilterMode>()
        s.onFilterModeApplied = { m, _ -> applied.add(m) }
        val cycle = listOf(ResamplerFilterMode.BRICKWALL, ResamplerFilterMode.APODIZING, ResamplerFilterMode.MINIMUM_PHASE)
        val n = 12
        for (i in 0 until n) s.offerFilterMode(cycle[i % cycle.size])
        val last = cycle[(n - 1) % cycle.size]
        assertEquals(n, ex.tasks.size)
        ex.runAll()
        assertEquals("only the construction's kernel and the live offer's were built", 2, built.size)
        assertEquals(last, built[1].plan.filterMode)
        s.readInterleaved(FloatArray(16), 8)
        assertEquals(last, s.filterMode)
        assertFalse(built[1].closed)
        assertEquals(listOf(last), applied)
    }

    // TA1: after close(), offerFilterMode, stageForRate and reconfigure neither throw nor stage: no task is queued on the executor and the factory is not called; the staged kernel and the running one were closed by close().
    // TA2: a late offer from another thread at teardown cannot leak a native handle.
    // TA3: the closed flag (wave 4); close() discards the staged kernel.
    @Test
    fun `stage after close neither throws nor stages`() {
        val ex = Manual()
        val s = hws(executor = ex)
        s.offerFilterMode(ResamplerFilterMode.BRICKWALL)
        ex.runAll()
        s.close()
        val count = built.size
        ex.tasks.clear()
        s.offerFilterMode(ResamplerFilterMode.APODIZING)
        s.stageForRate(96_000)
        assertTrue("nothing was queued after close", ex.tasks.isEmpty())
        ex.runAll()
        assertEquals("the factory was not called after close", count, built.size)
        assertTrue(built.all { it.closed })
    }

    // TA1: an offer BACK to the running mode leaves no orphan: BRICKWALL is offered and its kernel built (staged), then MATHEMATICAL (the running mode) is offered: the staged BRICKWALL kernel is closed, the next read installs nothing (filterMode
    //   MATHEMATICAL, no applied callback, the running kernel open), and the offer is no longer pending.
    // TA2: changing your mind before the change lands costs no leaked kernel.
    // TA3: drainPendingFilterMode same-mode guard discards the orphan toggle kernel (wave 4).
    @Test
    fun `an offer back to the running mode discards the orphan staged kernel`() {
        val ex = Manual()
        val s = hws(executor = ex)
        var applied = 0
        s.onFilterModeApplied = { _, _ -> applied++ }
        val running = built[0]
        s.offerFilterMode(ResamplerFilterMode.BRICKWALL)
        ex.runAll()
        val orphan = built.last()
        s.offerFilterMode(ResamplerFilterMode.MATHEMATICAL)
        s.readInterleaved(FloatArray(16), 8)
        assertEquals(ResamplerFilterMode.MATHEMATICAL, s.filterMode)
        assertEquals(0, applied)
        assertTrue("the orphan staged kernel was destroyed", orphan.closed)
        assertFalse(running.closed)
        assertFalse(s.isFilterModeOfferPending)
    }

    // TA1: (wave 8, e) A BYPASS NEXT TRACK WITH A TOGGLE STAGED DESTROYS THE TOGGLE SLOT. BRICKWALL is offered and its kernel built (staged, 44.1 kHz); the commit to a track at the OUTPUT rate (48 kHz: bypass, no kernel) then discards it: the staged
    //   toggle kernel is closed, the running kernel retired, no applied callback fires, and reconfigure back to 44.1 kHz builds the pair under the recorded preference (BRICKWALL). TA1 (the pre-wave-8 build): the toggle slot survived the bypass, an orphan kernel.
    // TA2: no native handle outlives a toggle that a bypass track made moot.
    // TA3: reconfigure bypass branch (stagedToggle.getAndSet(null)?.discard()).
    @Test
    fun `a bypass next track with a toggle staged destroys the toggle slot`() {
        val ex = Manual()
        val s = hws(executor = ex)
        var applied = 0
        s.onFilterModeApplied = { _, _ -> applied++ }
        assertNull(s.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        ex.runAll()
        val toggle = built.last()
        assertEquals(ResamplerFilterMode.BRICKWALL, toggle.plan.filterMode)
        assertFalse(toggle.closed)
        s.reconfigure(48_000)
        assertTrue("the staged toggle kernel was destroyed by the bypass track", toggle.closed)
        assertEquals("no filter change was announced for a bypass track", 0, applied)
        s.reconfigure(44_100)
        assertEquals("the next resampled pair is built under the recorded preference", ResamplerFilterMode.BRICKWALL, built.last().plan.filterMode)
    }

    // TA1: (wave 9) TOGGLE TO X THEN BACK TO THE OLD MODE BEFORE X IS HEARD fires nothing. With a DIRECT executor (X's kernel is built at the offer): BRICKWALL is offered, then MATHEMATICAL (the installed kernel's mode) before any read; the reads that follow fire NO
    //   onFilterModeApplied, the running mode is still MATHEMATICAL, the offer is no longer pending, X's kernel was closed, and exactly ONE kernel is open at the end (the construction's). TA1 (a build that compared against the preference alone, or kept the held mode):
    //   the callback fired for X, or the orphan stayed open.
    // TA2: changing your mind before the change is heard is silent and leaks no kernel.
    // TA3: offerFilterMode same-mode guard against catchUpMode ?: runningMode; stagedToggle discard.
    @Test
    fun `a toggle to X then back to the old mode before X is heard fires nothing and leaves one kernel`() {
        val s = hws(executor = Executor { it.run() })
        var applied = 0
        s.onFilterModeApplied = { _, _ -> applied++ }
        assertNull(s.offerFilterMode(ResamplerFilterMode.BRICKWALL))
        assertNull(s.offerFilterMode(ResamplerFilterMode.MATHEMATICAL))
        repeat(3) { s.readInterleaved(FloatArray(16), 8) }
        assertEquals("nothing was announced", 0, applied)
        assertEquals(ResamplerFilterMode.MATHEMATICAL, s.filterMode)
        assertFalse(s.isFilterModeOfferPending)
        assertEquals("exactly one kernel is open", 1, built.count { !it.closed })
        assertFalse("the construction's kernel keeps playing", built[0].closed)
    }

    // ---- WAVE 4: the ring skip-ahead and the self-heal inside the discard read (reflection into the private wrapper state) ----

    private fun field(target: Any, name: String): java.lang.reflect.Field {
        var c: Class<*>? = target.javaClass
        while (c != null) { try { return c.getDeclaredField(name).also { it.isAccessible = true } } catch (_: NoSuchFieldException) { c = c.superclass } }
        throw NoSuchFieldException(name)
    }

    // TA1: THE RING SKIP-AHEAD KEEPS catchingUp HONEST. A primed successor reads its replay window from the ring; if its cursor has fallen BEHIND the ring (an overrun), the wrapper skips ahead to the ring's start. The skipped gap must count as
    //   read, else framesRead never reaches ring.end and catchingUp stays true forever (and every later toggle is deferred forever). The state is built as a replay start does it (framesRead = replayCursor = 100) over a ring that has wrapped far past 100
    //   (about 4,200 frames held of 20,000 read); after the catch-up reads, catchingUp is FALSE and framesRead == ring.end exactly (100 + the gap + the frames copied).
    // TA2: a toggle after an overrun is not deferred for the rest of the session.
    // TA3: NonOwningWrapper.readInterleaved (framesRead += at - replayCursor); catchingUp = ring != null && (replayCursor >= 0 || framesRead != ring.end).
    @Test
    fun `the ring skip-ahead keeps catchingUp false after the gap`() {
        val s = hws(executor = Manual())
        repeat(30) { s.readInterleaved(FloatArray(2 * 700), 700) }  // 21,000 frames through the wrapper: the ring (about 4,195 frames) has wrapped
        val wrapper = field(s, "activeWrapper").get(s)!!
        val ring = field(s, "ring").get(s)!!
        val ringEnd = ring.javaClass.getMethod("getEnd").invoke(ring) as Long
        val ringStart = ring.javaClass.getMethod("getStart").invoke(ring) as Long
        assertTrue("the ring has wrapped past frame 100 (start $ringStart)", ringStart > 100L)
        field(wrapper, "framesRead").setLong(wrapper, 100L)
        field(wrapper, "replayCursor").setLong(wrapper, 100L)
        val catching = wrapper.javaClass.getMethod("getCatchingUp")
        assertTrue("primed behind the ring: catching up", catching.invoke(wrapper) as Boolean)
        var reads = 0
        while (catching.invoke(wrapper) as Boolean && reads++ < 50) s.readInterleaved(FloatArray(2 * 700), 700)
        assertTrue("the catch-up settled within 50 reads (took $reads)", reads < 50)
        assertFalse("catchingUp is false after the gap", catching.invoke(wrapper) as Boolean)
        val framesRead = field(wrapper, "framesRead").getLong(wrapper)
        val endNow = ring.javaClass.getMethod("getEnd").invoke(ring) as Long
        assertEquals("framesRead counts the skipped gap: it equals the ring's end", endNow, framesRead)
        assertTrue(ringEnd <= endNow)
    }

    // TA1: A SELF-HEAL INSIDE THE DISCARD READ cannot drive the debt negative: a successor owing 5,000 discards is read; its first read resets the wrapper (the native self-heal's onReset hook calls resetCounters -> debt 0; invoked by reflection here, identically on both lanes) and returns 100 frames. After
    //   the call discardDebt is 0, NOT -100 (the loop returns when the debt is no longer positive and subtracts nothing from a reset), the read still returns the requested frames, and the next read is an ordinary one.
    // TA2: a seek or heal during a replay never leaves the wrapper owing a negative discard that would swallow frames later.
    // TA3: discardReplayed (`if (discardDebt <= 0L) return`); resetCounters via NativeResamplingPcmSource.onReset.
    @Test
    fun `a self-heal inside the discard read leaves the debt at zero`() {
        var ref: HotSwappableResamplerSource? = null
        var armed = false
        class Healing(val up: PcmFloatSource, val plan: ResamplePlan) : PcmFloatSource by up {
            override val sampleRateHz get() = plan.targetRateHz
            override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
                if (armed) { armed = false; ref!!.javaClass.getDeclaredMethod("resetCounters").also { it.isAccessible = true }.invoke(ref); target.fill(0.25f, 0, requestedFrames * channelCount); return requestedFrames }
                return up.readInterleaved(target, requestedFrames)
            }
        }
        val s = HotSwappableResamplerSource(
            inner = Pcm(44_100), inputRateHz = 44_100, outputRateHz = 48_000, filterMode = ResamplerFilterMode.MATHEMATICAL,
            resamplerFactory = { up, plan -> Healing(up, plan) }, resamplerCeilingExceeded = { _, _, _, _ -> false },
            replayWindow = { _, _, _, _ -> 1_000 }, stageExecutor = Executor { it.run() },
        )
        ref = s
        field(s, "discardDebt").setLong(s, 5_000L)
        armed = true
        assertEquals("the read still returns the requested frames", 8, s.readInterleaved(FloatArray(16), 8))
        assertEquals("the debt is zero after the heal, never negative", 0L, field(s, "discardDebt").getLong(s))
        assertEquals("the next read is an ordinary one", 8, s.readInterleaved(FloatArray(16), 8))
    }

    // ---- FIT-FIRST ----

    // TA1: a stored BRICKWALL on a pair that fits only MATHEMATICAL (the ceiling predicate refuses native mode 3, admits 0): construction BUILDS under MATHEMATICAL (no refusal, no skip): filterMode MATHEMATICAL, preferredFilterMode BRICKWALL, the factory
    //   saw a MATHEMATICAL plan. A later reconfigure to another pair that ALSO fits only MATHEMATICAL fires onModeFallback(BRICKWALL, MATHEMATICAL, rate); a pair that fits BRICKWALL is built under BRICKWALL with no fallback callback (the preference
    //   is asked again at every pair); and when NO mode fits, reconfigure throws the typed RESAMPLER_MEMORY_CEILING (the door's E23) and changes nothing.
    // TA2: a listener whose preferred filter does not fit one rare pair hears the track under the nearest filter that does, and is told; only a pair nothing fits is skipped.
    // TA3: fitMode / onModeFallback (campaign section 2.3, fit-first admission; Ergonomicus cure).
    @Test
    fun `a preference that does not fit builds under MATHEMATICAL and says so, and only no-fit refuses`() {
        exceeded = { s, _, _, m -> (s == 44_100 || s == 96_000) && m == ResamplerFilterMode.BRICKWALL.nativeValue }
        val s = hws(mode = ResamplerFilterMode.BRICKWALL, executor = Manual())
        assertEquals(ResamplerFilterMode.MATHEMATICAL, s.filterMode)
        assertEquals(ResamplerFilterMode.BRICKWALL, s.preferredFilterMode)
        assertEquals(ResamplerFilterMode.MATHEMATICAL, built[0].plan.filterMode)

        val falls = ArrayList<Triple<ResamplerFilterMode, ResamplerFilterMode, Int>>()
        s.onModeFallback = { p, u, r -> falls.add(Triple(p, u, r)) }
        s.reconfigure(96_000)
        assertEquals(listOf(Triple(ResamplerFilterMode.BRICKWALL, ResamplerFilterMode.MATHEMATICAL, 96_000)), falls)
        assertEquals(ResamplerFilterMode.MATHEMATICAL, built.last().plan.filterMode)

        s.reconfigure(88_200)  // fits BRICKWALL: the preference is asked again at every pair
        assertEquals(ResamplerFilterMode.BRICKWALL, built.last().plan.filterMode)
        assertEquals(ResamplerFilterMode.BRICKWALL, s.filterMode)
        assertEquals("no further fallback", 1, falls.size)

        exceeded = { s2, _, _, _ -> s2 == 176_400 }  // nothing fits 176.4 kHz
        val count = built.size
        try { s.reconfigure(176_400); fail("no mode fits: the refusal must be typed") } catch (e: ResamplerBuildRefusedException) {
            assertEquals(AdmissionReason.RESAMPLER_MEMORY_CEILING, e.reason)
        }
        assertEquals("nothing built or changed", count, built.size)
        assertEquals(88_200, s.inputRateHz)
    }
}
