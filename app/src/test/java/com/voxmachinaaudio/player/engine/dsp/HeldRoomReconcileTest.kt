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

package com.voxmachinaaudio.player.engine.dsp

import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.RoomBuildFailure
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Held Room (HR-I1, HR-I2, HR-I4; Stated Room SR-I11 verbatim): the engine owns the room's one intent, written by three delta acts
 * ([DspChainManager.setRoomEnabled], [DspChainManager.loadRoom], [DspChainManager.clearRoom]), and ONE reconcile compares it with what is built.
 *
 * DECLARED SEAMS (every test runs the REAL [DspChainManager], real constructor, real scope on Dispatchers.Default, real 20 ms watcher poll):
 *  - the IR re-fit is a counting fake [IrResampleDispatcher] (it can hold or refuse a call: a build "in flight" is a build parked inside it);
 *  - a PLAYING room is a real [ConvolverProcessor] over fake native ops, adopted through the real [DspChainManager.adoptSessionProcessors];
 *  - a warm FLIP (existing room, IR change) runs end to end on the JVM: prepare (ops.create), key check, commit, window. The COLD install
 *    (no processor) constructs a native-backed [ConvolverProcessor], which has no JVM seam; this file therefore observes a cold build by its
 *    launch (a re-fit call), and NEVER asserts on the failure a missing native library would produce. Where a kernel's arrival matters it
 *    is a flip.
 *  - a "stop" is `currentSession()` answering null; waits poll with a 5 s deadline.
 * No test writes the intent's fields: every write is one of the three acts.
 */
class HeldRoomReconcileTest {

    // ---- fakes ----

    private class Ops : ConvolverNativeOps {
        val created: MutableList<Long> = Collections.synchronizedList(mutableListOf())
        val destroyed: MutableList<Long> = Collections.synchronizedList(mutableListOf())
        private val counter = AtomicInteger(0)
        override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int): Long =
            (-9000L - counter.incrementAndGet()).also { created += it }
        override fun destroy(handle: Long) { destroyed += handle }
        override fun process(handle: Long, buffer: FloatArray, frames: Int) {}
        override fun reset(handle: Long) {}
        override fun partitionCount(handle: Long) = 4
        override fun peakIrGainDb(handle: Long) = 0f
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int) = 0
    }

    /** Counts calls; can park the next call on a latch (a build in flight) or answer null (a REFIT failure). */
    private class Resampler : IrResampleDispatcher {
        val calls = AtomicInteger(0)
        @Volatile var lastTargetRate = -1
        @Volatile var returnNull = false
        private val hold = AtomicReference<CountDownLatch?>(null)
        val entered = AtomicReference(CountDownLatch(1))
        fun holdNextCall(gate: CountDownLatch) { entered.set(CountDownLatch(1)); hold.set(gate) }
        override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray? {
            calls.incrementAndGet()
            lastTargetRate = targetRate
            entered.get().countDown()
            hold.getAndSet(null)?.await(10, TimeUnit.SECONDS)
            if (returnNull) return null
            return FloatArray(80 * channels) { 0.5f }
        }
    }

    private class Rig {
        val ops = Ops()
        val resampler = Resampler()
        val stale = AtomicInteger(0)
        val sessionObj: PacedStreamingSession = unsafeSession()
        val session = AtomicReference<PacedStreamingSession?>(null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val m = DspChainManager(
            scope, {}, { stale.incrementAndGet() }, { session.get() }, { FidelityPolicy.WIDE }, { 2 },
            EngineDiagnosticsPublisher(), resampler, FakeIrPeakGainMeasurer(),
        )

        fun live() { session.set(sessionObj) }
        fun stop() { session.set(null) }

        /** A room that PLAYS: a real processor over [ir] (at 48,000 Hz), adopted through the real path. */
        fun playing(ir: ConvolverIr): ConvolverProcessor {
            val p = ConvolverProcessor(48_000, 2, 1024, ir, ops)
            m.adoptSessionProcessors(sessionObj, null, p, null, null)
            return p
        }

        /** Joins every job the manager launched (builds); only valid while no window is open (a watcher otherwise runs on). */
        fun quiesce() = runBlocking {
            withTimeout(5_000) {
                while (true) {
                    val kids = scope.coroutineContext[Job]!!.children.filter { it.isActive }.toList()
                    if (kids.isEmpty()) break
                    kids.forEach { it.join() }
                }
            }
        }

        fun close() { scope.cancel() }
    }

    private fun rig(block: (Rig) -> Unit) { val r = Rig(); try { block(r) } finally { r.close() } }

    // ---- helpers ----

    /** A room file stored at [finalRateHz]; every call allocates fresh arrays (a new identity), [value] makes the content distinct. */
    private fun ir(tag: String, originalRateHz: Int, finalRateHz: Int, value: Float, taps: Int = 64) = ConvolverIr(
        samples = FloatArray(taps) { value }, taps = taps, channels = 1, originalRateHz = originalRateHz, finalRateHz = finalRateHz,
        peakGainDb = 0f, displayName = tag, sourceUri = null, rawSamples = FloatArray(taps) { value },
    )

    private fun waitFor(what: String, ms: Long = 5_000, cond: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!cond()) {
            if (System.nanoTime() > end) org.junit.Assert.fail("timed out waiting for: $what")
            Thread.sleep(5)
        }
    }

    /** Feeds the processor on the test thread (the stand-in for the pacing thread) until its window ends or [maxFrames] pass. */
    private fun drive(p: ConvolverProcessor, maxFrames: Int = 400_000, until: () -> Boolean = { !p.isBusy || p.isRetireDue }) {
        val buf = FloatArray(441 * 2) { 1f }
        var fed = 0
        while (!until() && fed < maxFrames) { p.process(buf, 441); fed += 441 }
    }

    /** The intent set with no session, so nothing is built: enabled, IR [ir]. */
    private fun intent(r: Rig, ir: ConvolverIr, enabled: Boolean = true) {
        r.m.loadRoom(ir, ir.displayName, "uri:${ir.displayName}")
        r.m.setRoomEnabled(enabled)
    }

    private fun committedRaw(p: ConvolverProcessor): FloatArray = p.committedIrFacts.ir.rawSamples

    // ==== HR-I1: adoption defers, never drops ====

    /**
     * TA1 (what tested): Room A plays (real processor, adopted); intent is {on, A}. While a session adoption is open ([beginSessionAdoption]), [DspChainManager.loadRoom] writes B
     *   (48,000 Hz file) through the real act. Asserts, with the adoption still open, that the room was NOT touched (no kernel prepared, committed kernel still A's: the drop is real), then
     *   [endSessionAdoption] and asserts B's kernel is COMMITTED (committed raw samples identical to B's) with exactly one kernel prepared since.
     * TA2 (user-observable): a room picked while the next track is being set up plays once setup ends; it is not silently lost.
     * TA3 (semantics): HR-I1 (no act lost to adoption at `applyConvolverHotSwap`'s backstop); Fork 1 "Re-apply it"; arch.DSP.1(c)(i) I-ADOPTION-GATED as amended. Fails before: the act is dropped
     *   at the backstop and `endSessionAdoption` only lowers the gate, so B's kernel never commits (the wait times out).
     */
    @Test
    fun `an act during adoption is applied when adoption ends`() = rig { r ->
        val a = ir("A", 48_000, 48_000, 0.2f)
        val b = ir("B", 48_000, 48_000, 0.3f)
        intent(r, a)
        r.live()
        val p = r.playing(a)
        val created0 = r.ops.created.size

        r.m.beginSessionAdoption()
        r.m.loadRoom(b, "B", "uri:B")
        r.quiesce()
        assertEquals("control: during adoption nothing is prepared", created0, r.ops.created.size)
        assertSame("control: the old room still plays", a.rawSamples, committedRaw(p))
        assertSame("the intent already holds B", b.rawSamples, r.m.loadedConvolverIr!!.rawSamples)

        r.m.endSessionAdoption()
        waitFor("B's kernel to commit after adoption ends") { committedRaw(p) === b.rawSamples }
        assertEquals("one act, one kernel prepared", created0 + 1, r.ops.created.size)
        p.destroy()
    }

    /**
     * TA1 (what tested): Room A plays; the act loadRoom(B) (a 44,100 Hz file) launches a build that PARKS inside the re-fit (a latch in the fake resampler: a build in flight). Adoption begins
     *   ([beginSessionAdoption]), then the latch opens: the build prepares B's kernel and reaches its commit, where the key check (`convolverKeyHolds`, the second drop site) refuses it. Asserts the
     *   prepared kernel was discarded (destroyed), the committed kernel is still A's (the dropped commit is real), and one kernel was prepared; then [endSessionAdoption] and asserts B (by its raw
     *   samples) commits, with a second kernel prepared and the re-fit called once only (the first build's write-back stood).
     * TA2 (user-observable): a room picked just as the next track starts to set up is not lost with the build that was overtaken by the adoption.
     * TA3 (semantics): HR-I1, the SECOND drop site (`convolverKeyHolds`, adoption begun after the build launched); Fork 1. Fails before: the commit is dropped and nothing re-applies it, so B never commits.
     */
    @Test
    fun `a build in flight when adoption begins has its commit dropped and adoption end installs`() = rig { r ->
        val a = ir("A", 48_000, 48_000, 0.2f)
        val b = ir("B", 44_100, 44_100, 0.3f)
        intent(r, a)
        r.live()
        val p = r.playing(a)
        val created0 = r.ops.created.size
        val gate = CountDownLatch(1)
        r.resampler.holdNextCall(gate)

        r.m.loadRoom(b, "B", "uri:B")
        assertTrue("the build is in flight (parked in the re-fit)", r.resampler.entered.get().await(5, TimeUnit.SECONDS))
        r.m.beginSessionAdoption()
        gate.countDown()
        waitFor("the dropped build's prepared kernel to be discarded") { r.ops.destroyed.size >= 1 }
        assertEquals("the build did prepare one kernel", created0 + 1, r.ops.created.size)
        assertSame("control: its commit was dropped, the old room still plays", a.rawSamples, committedRaw(p))

        r.m.endSessionAdoption()
        waitFor("B to commit at adoption end") { committedRaw(p) === b.rawSamples }
        assertEquals(created0 + 2, r.ops.created.size)
        assertEquals("the re-fit stood (written back), so it ran once", 1, r.resampler.calls.get())
        p.destroy()
    }

    /**
     * TA1 (what tested): two adoptions with the same intent {on, B}. (1) The adopted processor holds B's kernel: after begin, adoptSessionProcessors, end, and the builds joined, NO kernel was
     *   prepared beyond the adopted one, the processor is idle, no re-fit ran and no structural-stale fired: the reconcile compared and found nothing to do. (2) CONTROL, the same intent
     *   but the adopted processor holds A's kernel: adoption end flips it to B (the reconcile does act when built and wanted differ).
     * TA2 (user-observable): a session start whose room already is the wanted room does not restart or crossfade the room (no flip under the music at a track boundary).
     * TA3 (semantics): HR-I2 (a reconcile whose built state matches the intent does nothing); precedent (c), compare by identity, never blind-resync. Fails before: if adoption end blindly re-applies,
     *   case (1) flips (a kernel is prepared and the window opens); if it never reconciles, the control (2) never flips.
     */
    @Test
    fun `adoption of the wanted room does not flip it and adoption of another room does`() {
        rig { r ->
            val b = ir("B", 48_000, 48_000, 0.3f)
            intent(r, b)
            r.m.beginSessionAdoption()
            r.live()
            val p = r.playing(b)
            val created0 = r.ops.created.size
            r.m.endSessionAdoption()
            r.quiesce()
            assertEquals("no kernel prepared", created0, r.ops.created.size)
            assertFalse("no window opened", p.isBusy)
            assertEquals("no re-fit", 0, r.resampler.calls.get())
            assertEquals("no structural-stale", 0, r.stale.get())
            p.destroy()
        }
        rig { r ->
            val a = ir("A", 48_000, 48_000, 0.2f)
            val b = ir("B", 48_000, 48_000, 0.3f)
            intent(r, b)
            r.m.beginSessionAdoption()
            r.live()
            val p = r.playing(a)
            r.m.endSessionAdoption()
            waitFor("control: the adopted A flips to the wanted B") { committedRaw(p) === b.rawSamples }
            p.destroy()
        }
    }

    /**
     * TA1 (what tested): the intent is {on, B file at 44,100 Hz, raw samples X}. The session's build fitted it to 48,000 Hz: the adopted processor holds a DIFFERENT IR object (48,000 Hz, new
     *   samples) that SHARES X as its raw samples (what the supersede branch of buildSessionConvolver adopts). Adoption begin, adopt, end: asserts no kernel was prepared and no window opened (match is
     *   by raw-sample identity and rate, not by object identity). Then, CONTROL on the identity: loadRoom of a RELOAD of the same file (a fresh array of equal content) flips (one new kernel):
     *   a new identity builds once.
     * TA2 (user-observable): a session whose room is the wanted file at the session's rate does not restart the room; reloading the same file does apply it.
     * TA3 (semantics): HR-I2; spec build step 2 ("compare by identity, never `==`; the re-fit preserves rawSamples"); Tests list "adoption of a processor that fitted a superseding IR -> no flip".
     *   Fails before/mutants: comparing the IR object (`===` on the ir) flips here; comparing by content (`==` on the raw samples) would not flip the reload.
     */
    @Test
    fun `an adopted processor that fitted the wanted IR is a match by raw identity, and a reload of the file is not`() = rig { r ->
        val file = ir("B", 44_100, 44_100, 0.3f)
        intent(r, file)
        val fitted = ConvolverIr(
            samples = FloatArray(80) { 0.5f }, taps = 80, channels = 1, originalRateHz = 44_100, finalRateHz = 48_000, peakGainDb = 0f,
            displayName = "B", sourceUri = null, rawSamples = file.rawSamples,
        )
        r.m.beginSessionAdoption()
        r.live()
        val p = r.playing(fitted)
        val created0 = r.ops.created.size
        r.m.endSessionAdoption()
        r.quiesce()
        assertEquals("a match: no kernel prepared", created0, r.ops.created.size)
        assertFalse(p.isBusy)

        val reload = ir("B", 48_000, 48_000, 0.3f)  // equal content, a fresh array: a new identity
        r.m.loadRoom(reload, "B", "uri:B")
        waitFor("the reload commits") { committedRaw(p) === reload.rawSamples }
        assertEquals("one kernel for the reload", created0 + 1, r.ops.created.size)
        p.destroy()
    }

    // ==== HR-I2: one act, at most one committed build ====

    /**
     * TA1 (what tested): Room A plays, intent {on, A}. ONE act, loadRoom(B), on the live session. Waits for B's kernel to commit and for the window to end (the processor fed on the test thread), then
     *   joins the builds and asserts exactly ONE kernel was prepared for the act (no second apply from an echo), B plays, and no structural-stale fired.
     * TA2 (user-observable): choosing a room changes the sound once; the room is not rebuilt two or three times behind it.
     * TA3 (semantics): HR-I2 ("one load causes three applies" is the cause the rite names); build step 1 (each act is one engine call). Fails before: a load made two engine calls
     *   (`loadConvolverIr`, then `updateConvolverConfiguration`), each launching its own build, so two kernels were prepared for one act.
     */
    @Test
    fun `one act prepares one kernel`() = rig { r ->
        val a = ir("A", 48_000, 48_000, 0.2f)
        val b = ir("B", 48_000, 48_000, 0.3f)
        intent(r, a)
        r.live()
        val p = r.playing(a)
        val created0 = r.ops.created.size
        r.m.loadRoom(b, "B", "uri:B")
        waitFor("B commits") { committedRaw(p) === b.rawSamples }
        drive(p)
        assertFalse("the window ended", p.isBusy)
        r.quiesce()
        assertEquals("one act, one kernel", created0 + 1, r.ops.created.size)
        assertEquals(0, r.stale.get())
        p.destroy()
    }

    /** A failed room: the intent {on, 44,100 Hz file}, no processor, the re-fit refuses. Returns the file. Waits for the failure to be stated (one structural-stale). */
    private fun failedRoom(r: Rig): ConvolverIr {
        r.live()
        r.resampler.returnNull = true
        val b = ir("B", 44_100, 44_100, 0.3f)
        r.m.loadRoom(b, "B", "uri:B")
        r.m.setRoomEnabled(true)
        waitFor("the failure is stated once") { r.stale.get() == 1 }
        assertEquals(1, r.resampler.calls.get())
        assertEquals(RoomBuildFailure.Reason.REFIT, r.m.buildLiveConvolverDynamicState().roomBuildFailure?.reason)
        return b
    }

    /**
     * TA1 (what tested): a REFIT failure is on file for the intent (re-fit refused once; one structural-stale). Then every reconcile that does not change the failure's key runs: a duplicate act
     *   (`setRoomEnabled(true)` again), and a begin/end of a session adoption. Asserts the re-fit was NOT called again and no further structural-stale fired. Then a key change, loadRoom of a new
     *   identity, retries (re-fit call 2).
     * TA2 (user-observable): a room that cannot be built is stated once and is not retried in a loop, but choosing another file tries again.
     * TA3 (semantics): HR-I2 ("a failed room is never retried until its key changes"); AC-I6 stands (stated once). Fails before: every `applyConvolverHotSwap` launched a build, so the duplicate act re-fitted.
     */
    @Test
    fun `a failed room is not retried until its key changes`() = rig { r ->
        failedRoom(r)
        r.m.setRoomEnabled(true)
        r.m.beginSessionAdoption()
        r.m.endSessionAdoption()
        r.quiesce()
        assertEquals("no retry", 1, r.resampler.calls.get())
        assertEquals("no second structural-stale", 1, r.stale.get())

        r.m.loadRoom(ir("B2", 44_100, 44_100, 0.4f), "B2", "uri:B2")
        waitFor("a new identity retries") { r.resampler.calls.get() == 2 }
    }

    /**
     * TA1 (what tested): after a REFIT failure, the user switches the room off and on (`setRoomEnabled(false)`, `setRoomEnabled(true)`): asserts the re-fit is called again (retry, call 2). In the same
     *   test, with the room now failed a second time (one more stale), a bare duplicate on-act does not retry: calls stay 2.
     * TA2 (user-observable): switching the room off and on again tries a failed room once more.
     * TA3 (semantics): HR-I2 (the key is "its identity, its rate, or an off act"); build step 2 (the off act clears the failure record). Fails before/mutants: a mutant that never retries leaves calls at 1.
     */
    @Test
    fun `off then on after a failure retries`() = rig { r ->
        failedRoom(r)
        r.m.setRoomEnabled(false)
        r.m.setRoomEnabled(true)
        waitFor("the retry") { r.resampler.calls.get() == 2 }
        waitFor("failed again, stated again") { r.stale.get() == 2 }
        r.m.setRoomEnabled(true)
        r.quiesce()
        assertEquals("a duplicate on-act is not a key change", 2, r.resampler.calls.get())
    }

    /**
     * TA1 (what tested): a REFIT failure is on file; a session adoption is open. During it the user switches the room off, then on (both dropped at the adoption backstop: re-fit calls stay 1,
     *   control). [endSessionAdoption] then reconciles: asserts the re-fit is called again (retry, call 2).
     * TA2 (user-observable): a room that failed and was switched off and on during a track change is tried again when the change ends.
     * TA3 (semantics): HR-I2 and HR-I1 together; build step 2 (the delta acts clear the failure key before the adoption backstop, so the record cannot still "match" at adoption end; Logis v3 P2).
     *   Fails before: the dropped acts leave nothing to retry at adoption end; or, if the acts did not clear the record, the failed state would still match and the retry would never come.
     */
    @Test
    fun `off then on during adoption after a failure retries at adoption end`() = rig { r ->
        failedRoom(r)
        r.m.beginSessionAdoption()
        r.m.setRoomEnabled(false)
        r.m.setRoomEnabled(true)
        r.quiesce()
        assertEquals("control: nothing applied during adoption", 1, r.resampler.calls.get())
        r.m.endSessionAdoption()
        waitFor("the retry at adoption end") { r.resampler.calls.get() == 2 }
    }

    // ==== HR-I1: order of acts ====

    /**
     * TA1 (what tested): Room A plays, intent {on, A}. loadRoom(B) (44,100 Hz) launches a build parked in the re-fit; then [setRoomEnabled]`(false)`; the build is released. Asserts the old room is
     *   fading out (the off act took effect), the committed kernel is STILL A's (the overtaken build's commit was refused), the prepared kernel was discarded, the intent ends off, and no
     *   structural-stale fired.
     * TA2 (user-observable): choosing a room and switching the room off right away ends with the room off, not with the chosen room fading back in.
     * TA3 (semantics): HR-I1 ("or is superseded by a later act"); build step 3.2 (the off path bumps the generation first, superseding the build in flight). Fails before/mutants: an off path that does not
     *   bump lets the parked build commit B after the off act (committed becomes B).
     */
    @Test
    fun `an off act supersedes a build in flight and the engine ends off`() = rig { r ->
        val a = ir("A", 48_000, 48_000, 0.2f)
        val b = ir("B", 44_100, 44_100, 0.3f)
        intent(r, a)
        r.live()
        val p = r.playing(a)
        val gate = CountDownLatch(1)
        r.resampler.holdNextCall(gate)
        r.m.loadRoom(b, "B", "uri:B")
        assertTrue(r.resampler.entered.get().await(5, TimeUnit.SECONDS))
        r.m.setRoomEnabled(false)
        assertTrue("the off act began the fade-out", p.isFadingOut)
        gate.countDown()
        waitFor("the overtaken kernel to be discarded") { r.ops.destroyed.size >= 1 }
        assertSame("the commit was refused: still A", a.rawSamples, committedRaw(p))
        assertFalse("the intent ends off", r.m.convolverConfiguration!!.enabled)
        assertEquals(0, r.stale.get())
        p.destroy()
    }

    /**
     * TA1 (what tested): Room A plays, intent {on, A}. The room is switched off: the processor fades out (busy, fading). While it fades the room is switched ON again (the request must WAIT: nothing rebuilt
     *   yet, the old processor still the room). The session's rate is then 96,000 Hz (a "next track" rate), and the processor is fed until its fade completes and the owner retires it. Asserts that, at settle,
     *   a build is LAUNCHED for the wanted room: the re-fit is called once, for 96,000 Hz (the cold install itself has no JVM seam; its launch is the observation).
     * TA2 (user-observable): switching the room off and on during its fade-out ends with the room ON.
     * TA3 (semantics): HR-I1; build step 3 ("the busy/fading test precedes the no-op test; Logis v2 P0"). Fails before/mutants: a no-op test that ran before the busy test would find the fading processor's
     *   kernel matching the intent, return, and never rebuild: the re-fit is never called and the room ends off.
     */
    @Test
    fun `off then on during the fade-out ends on`() = rig { r ->
        val a = ir("A", 48_000, 48_000, 0.2f)
        intent(r, a)
        r.live()
        val p = r.playing(a)
        val created0 = r.ops.created.size
        r.m.setRoomEnabled(false)
        assertTrue("fading out", p.isFadingOut && p.isBusy)
        r.m.setRoomEnabled(true)
        Thread.sleep(150)  // the fade's watcher is running, so the builds cannot be joined; a build launched against the fading room would have prepared a kernel by now
        assertEquals("the request waits: no kernel prepared while it fades", created0, r.ops.created.size)
        assertTrue("the old processor is still the room", r.m.activeConvolverProcessor === p)

        r.m.activeDspProcessingRateHz = 96_000
        drive(p)
        assertTrue("the fade completed", p.isRetireDue)
        waitFor("the room is retired and a build is launched at settle") { r.resampler.calls.get() == 1 }
        assertEquals(96_000, r.resampler.lastTargetRate)
        assertTrue("the intent ends on", r.m.convolverConfiguration!!.enabled)
    }

    /**
     * TA1 (what tested): room OFF (intent {off, X}, X a 44,100 Hz file; the session runs at 48,000 Hz), no processor. ON launches build A (re-fit of X), parked in the fake re-fit; OFF (the off act bumps the
     *   generation, superseding A); ON again launches build B (re-fit of the SAME X), also parked. A is released FIRST: its re-fit writes back `loadedConvolverIr` = X fitted to 48,000 Hz (a NEW object sharing X's
     *   raw samples), and its install is refused on generation. B is then released and the builds are joined. Asserts both builds fitted (re-fit calls 2), the held IR is the 48,000 Hz fit of X (A's write-back
     *   landed: the race happened), and NO REFIT failure is on file for the wanted room (B's re-fit was not mistaken for a superseded one).
     *   OBSERVATION: the cold build is observed by its launch and by the ABSENCE of a REFIT failure. The cold install itself constructs a native-backed processor with no JVM seam, so after the cure B ends in an
     *   install failure of the missing native library on the JVM (reason BUILD); this test never asserts on that (file header), so the structural-stale count and the "room built" fact are asserted by the warm sibling below.
     * TA2 (user-observable): switching the room off and on quickly while it is being prepared ends with the room playing, not with a false "room failed" statement and a silent chain.
     * TA3 (semantics): HR-I1 (the last act's build is the one that stands) and HR-I2 (a failure is stated only for a true failure); the resurrection guard in `reresampleIrIfNeeded` keys on the raw-sample
     *   identity of the wanted IR, not on the IR object, because a concurrent fit of the same file legitimately replaces the object. Fails before: the guard compared the IR OBJECT, A's write-back replaced it, B's
     *   re-fit then read "replaced", answered null, and `failConvolverBuild` recorded a REFIT failure for the current generation (reason REFIT on the card).
     */
    @Test
    fun `on off on during a re-fit states no failure`() = rig { r ->
        val x = ir("X", 44_100, 44_100, 0.3f)
        intent(r, x, enabled = false)
        r.live()
        val gateA = CountDownLatch(1)
        r.resampler.holdNextCall(gateA)
        r.m.setRoomEnabled(true)  // build A launches and parks in the re-fit
        assertTrue("build A is in flight", r.resampler.entered.get().await(5, TimeUnit.SECONDS))
        val gateB = CountDownLatch(1)
        r.resampler.holdNextCall(gateB)
        r.m.setRoomEnabled(false)  // supersedes A
        r.m.setRoomEnabled(true)   // build B launches (re-fit of the same X) and parks
        assertTrue("build B is in flight", r.resampler.entered.get().await(5, TimeUnit.SECONDS))

        gateA.countDown()
        waitFor("A's re-fit writes the fit back (the held IR is X fitted to 48,000 Hz)") { r.m.loadedConvolverIr!!.finalRateHz == 48_000 }
        assertSame("control: the write-back shares X's raw samples", x.rawSamples, r.m.loadedConvolverIr!!.rawSamples)
        assertTrue("control: the write-back is a NEW object (the old guard's blind spot)", r.m.loadedConvolverIr !== x)

        gateB.countDown()
        r.quiesce()
        assertEquals("both builds fitted", 2, r.resampler.calls.get())
        val failure = r.m.buildLiveConvolverDynamicState().roomBuildFailure
        assertTrue("no REFIT failure is stated for the room (was: $failure)", failure?.reason != RoomBuildFailure.Reason.REFIT)
    }

    /**
     * TA1 (what tested): the WARM form of the same race, run end to end on the JVM. Room A (48,000 Hz) plays, intent {on, W}. loadRoom(X) (a 44,100 Hz file) launches build A (re-fit of X), parked. A DUPLICATE
     *   on-act (`setRoomEnabled(true)`: the built room is not X, so it is a key mismatch, not a no-op) bumps the generation and launches build B (re-fit of the SAME X), parked. A is released first: its write-back
     *   replaces the held IR with X's 48,000 Hz fit (a new object sharing X's raw samples) and its flip is refused on generation. B is then released. Asserts B's flip COMMITS (the committed kernel's raw samples are
     *   X's), no REFIT failure was recorded (the failure's observation is the structural-stale count, which stays 0), and the old room was not faded out by a failure.
     * TA2 (user-observable): choosing a room twice in quick succession during its preparation changes the sound to that room once; it is not reported failed and the old room keeps playing until it does.
     * TA3 (semantics): as above (resurrection guard keyed on raw-sample identity). Fails before: B's re-fit sees the object replaced, answers null, `failConvolverBuild` records a REFIT failure, fires the
     *   structural-stale and fades the old room out; B's kernel never commits.
     */
    @Test
    fun `a second build of the same file during a re-fit installs the room and states no failure`() = rig { r ->
        val w = ir("W", 48_000, 48_000, 0.2f)
        val x = ir("X", 44_100, 44_100, 0.3f)
        intent(r, w)
        r.live()
        val p = r.playing(w)
        val gateA = CountDownLatch(1)
        r.resampler.holdNextCall(gateA)
        r.m.loadRoom(x, "X", "uri:X")  // build A
        assertTrue("build A is in flight", r.resampler.entered.get().await(5, TimeUnit.SECONDS))
        val gateB = CountDownLatch(1)
        r.resampler.holdNextCall(gateB)
        r.m.setRoomEnabled(true)  // build B (same X)
        assertTrue("build B is in flight", r.resampler.entered.get().await(5, TimeUnit.SECONDS))

        gateA.countDown()
        waitFor("A's write-back lands") { r.m.loadedConvolverIr!!.finalRateHz == 48_000 }
        assertSame("control: A's flip was refused, the old room still plays", w.rawSamples, committedRaw(p))
        assertTrue("control: the write-back is a new object", r.m.loadedConvolverIr !== x)

        gateB.countDown()
        waitFor("B resolves (its kernel commits, or its failure is stated)") { committedRaw(p) === x.rawSamples || r.stale.get() > 0 }
        assertSame("B's kernel committed: the room X plays", x.rawSamples, committedRaw(p))
        assertEquals("no failure was stated", 0, r.stale.get())
        assertFalse("the old room was not faded out by a failure", p.isFadingOut)
        p.destroy()
    }

    // ==== HR-I2: a no-op reconcile does not supersede ====

    /**
     * TA1 (what tested): Room A plays; loadRoom(B) (44,100 Hz) launches a build parked in the re-fit (in flight, generation g). A session-build failure for B's own identity at 48,000 Hz is then
     *   recorded ([DspChainManager.recordRoomBuildFailure]) so the failed state MATCHES the intent, and a duplicate act runs a reconcile (setRoomEnabled(true)): it must return with NO generation bump.
     *   The build is released. Asserts the in-flight build was not superseded: its kernel COMMITS (committed raw samples are B's).
     * TA2 (user-observable): a repeated tap on the room switch does not cancel the room that is being built.
     * TA3 (semantics): HR-I2, build step 3.4 ("no `convGeneration` bump, so a no-op never supersedes an in-flight build"). Fails before/mutants: a reconcile that bumps before it compares supersedes the build,
     *   its commit is refused and B never plays. DECLARED: the matching failed-state is reached through the public failure recorder, the session build's own entry; the state is only reachable that way.
     */
    @Test
    fun `a no-op reconcile does not supersede a build in flight`() = rig { r ->
        val a = ir("A", 48_000, 48_000, 0.2f)
        val b = ir("B", 44_100, 44_100, 0.3f)
        intent(r, a)
        r.live()
        val p = r.playing(a)
        val gate = CountDownLatch(1)
        r.resampler.holdNextCall(gate)
        r.m.loadRoom(b, "B", "uri:B")
        assertTrue(r.resampler.entered.get().await(5, TimeUnit.SECONDS))
        recordFailureFor(r, b, 48_000)
        r.m.setRoomEnabled(true)
        gate.countDown()
        waitFor("the build in flight still commits") { committedRaw(p) === b.rawSamples }
        p.destroy()
    }

    /** Records the session build's REFIT failure for [file] at [rateHz] (the failed state keyed by the file's raw-sample identity). */
    private fun recordFailureFor(r: Rig, file: ConvolverIr, rateHz: Int) {
        r.m.recordRoomBuildFailure(rateHz, RoomBuildFailure.Reason.REFIT, file.rawSamples)
    }

    // ==== SR-I11 verbatim ====

    /**
     * TA1 (what tested): Room A plays at 48,000 Hz. The next track's prewarm re-fits the loaded IR to 96,000 Hz (the real reresampleIrIfNeeded writes it back: the engine's held IR is now R, not A).
     *   The session STOPS (currentSession() answers null) and an adoption begins and ends with no session (an aborted adoption: the one new reconcile caller). Asserts the room-IR flow, which the DSP
     *   screen's box reads, still states A (the last committed kernel, by identity), and the processor is still the active one.
     * TA2 (user-observable): after Stop the DSP screen's box, chart and badges keep showing the room that last played (nothing changes on screen).
     * TA3 (semantics): SR-I11 verbatim (the box states the room that plays, and after a stop the engine's last built room), Fork 2 "Leave the box as is"; "Nothing else user-facing changes". Fails if the
     *   adoption-end reconcile takes the "no session" path (today's off path), which unlinks the processor and moves the box to the held IR R.
     */
    @Test
    fun `the box after a stop and an aborted adoption states the last committed kernel`() = rig { r ->
        val a = ir("A", 48_000, 48_000, 0.2f)
        val l = ir("L", 44_100, 44_100, 0.3f)
        intent(r, a)
        r.live()
        val p = r.playing(a)
        assertSame(a.rawSamples, r.m.roomIrFlow.value!!.rawSamples)
        r.m.loadRoom(l, "L", "uri:L")  // the intent moves while the room plays...
        waitFor("...and the room flips to it") { committedRaw(p) === l.rawSamples }
        drive(p)
        val committed = p.committedIrFacts.ir
        val refit = r.m.reresampleIrIfNeeded(r.m.loadedConvolverIr!!, 96_000)
        assertNotNull(refit)
        assertTrue("the engine's held IR is now the re-fit, not the playing kernel", r.m.loadedConvolverIr!! !== committed)
        r.stop()
        r.m.beginSessionAdoption()
        r.m.endSessionAdoption()
        r.quiesce()
        assertSame("the box still states the last committed kernel", committed, r.m.roomIrFlow.value)
        assertTrue(r.m.activeConvolverProcessor === p)
        p.destroy()
    }

    // ==== HR-I4: the acts are deltas on one intent ====

    /**
     * TA1 (what tested): with no session, loadRoom(A, "A", "uri:A") then setRoomEnabled(true) then setRoomEnabled(false) then clearRoom(), each read back through the engine's intent getters.
     *   Asserts: load keeps `enabled` as it was (false) and writes IR, name and URI; the on act keeps the IR, name and URI; the off act keeps them; clear drops IR, name and URI and keeps `enabled`.
     * TA2 (user-observable): switching the room on or off does not forget the loaded file, and clearing the file does not switch the room off by itself.
     * TA3 (semantics): HR-I4 (three DELTA acts applied to the engine's current intent; no whole-config write from a stale copy).
     */
    @Test
    fun `the three acts are deltas on the engine's intent`() = rig { r ->
        val a = ir("A", 48_000, 48_000, 0.2f)
        r.m.loadRoom(a, "A", "uri:A")
        assertEquals(com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration(enabled = false, activeIrUri = "uri:A", activeIrDisplayName = "A"), r.m.convolverConfiguration)
        assertSame(a, r.m.loadedConvolverIr)
        r.m.setRoomEnabled(true)
        assertEquals(com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration(enabled = true, activeIrUri = "uri:A", activeIrDisplayName = "A"), r.m.convolverConfiguration)
        assertSame(a, r.m.loadedConvolverIr)
        r.m.setRoomEnabled(false)
        assertEquals(com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration(enabled = false, activeIrUri = "uri:A", activeIrDisplayName = "A"), r.m.convolverConfiguration)
        r.m.setRoomEnabled(true)
        r.m.clearRoom()
        assertEquals(com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration(enabled = true, activeIrUri = null, activeIrDisplayName = null), r.m.convolverConfiguration)
        assertNull(r.m.loadedConvolverIr)
    }

    companion object {
        fun unsafeSession(): PacedStreamingSession {
            val f = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }
            return (f.get(null) as sun.misc.Unsafe).allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        }
    }
}
