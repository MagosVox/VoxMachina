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

import com.voxmachinaaudio.player.audio.diagnostics.RoomBuildFailure
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.io.File
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Anchored Ceiling G2b (AC-I6): the engine lane's failed room build is a stated FACT on [ConvolverDynamicState.roomBuildFailure].
 *
 * DECLARED SEAMS. A bare [DspChainManager] (Unsafe.allocateInstance, the StatedRoomLiveStateTest idiom) with only the fields each path reads injected; the real
 * private methods (failConvolverBuild, flipConvolverKernel) are invoked by reflection, a real [ConvolverProcessor] runs over a fake native layer. The first
 * install (installNewConvolver) and the session-build catch construct a native ConvolverProcessor, which has no JVM seam: those two sites are pinned as source text
 * (the codebase's idiom, see SessionCreationDispatcherEqRateTest) and proven on the device.
 */
class RoomBuildFailureStateTest {

    private class FakeOps : ConvolverNativeOps {
        private var c = 0L
        override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int) = -(++c) - 5000
        override fun destroy(handle: Long) {}
        override fun process(handle: Long, buffer: FloatArray, frames: Int) {}
        override fun reset(handle: Long) {}
        override fun partitionCount(handle: Long) = 4
        override fun peakIrGainDb(handle: Long) = 0f
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int) = 0
    }

    private val unsafe: Unsafe by lazy { Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe }
    private fun f(name: String): Field = DspChainManager::class.java.getDeclaredField(name).also { it.isAccessible = true }
    private fun put(m: Any, name: String, v: Any?) = unsafe.putObject(m, unsafe.objectFieldOffset(f(name)), v)

    private val session: PacedStreamingSession = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession

    /** The identity every recorded failure here names (the key's array); this file reads the record's REASON and rate, never the compare. */
    private val raw = FloatArray(64)
    private fun failure(rateHz: Int, reason: RoomBuildFailure.Reason) = RoomBuildFailure(rateHz, reason)

    private fun ir(taps: Int = 64) = ConvolverIr(FloatArray(taps), taps, 1, 48000, 48000, 0f, "room", null, FloatArray(taps))

    private fun manager(enabled: Boolean = true, loaded: ConvolverIr? = ir(), policy: FidelityPolicy = FidelityPolicy.WIDE): DspChainManager {
        val m = DspChainManagerShell.allocate()
        put(m, "convolverHotSwapLock", Any())
        put(m, "eqHotSwapLock", Any()); put(m, "crossfeedHotSwapLock", Any()); put(m, "auditoryCompHotSwapLock", Any())
        put(m, "_sessionAdopting", MutableStateFlow(false))
        put(m, "convGeneration", AtomicLong(0L))
        val cur: () -> PacedStreamingSession? = { session }
        put(m, "currentSession", cur)
        val pol: () -> FidelityPolicy = { policy }
        put(m, "currentFidelityPolicy", pol)
        val ch: () -> Int = { 2 }
        put(m, "currentChannelCount", ch)
        val noop: () -> Unit = { }
        put(m, "onStructuralConfigStale", noop)
        put(m, "onDspStateChanged", noop)
        put(m, "scope", CoroutineScope(Job().also { it.cancel() }))
        m.setRoomIntentForTest(ConvolverConfiguration(enabled = enabled, activeIrUri = "u", activeIrDisplayName = "room"), loaded)
        return m
    }

    private fun fail(m: DspChainManager, gen: Long, existing: ConvolverProcessor?, rate: Int, reason: RoomBuildFailure.Reason) {
        val meth = DspChainManager::class.java.declaredMethods.first { it.name == "failConvolverBuild" }.also { it.isAccessible = true }
        meth.invoke(m, gen, existing, session, rate, raw, reason)
    }

    /**
     * TA1 (what tested): failConvolverBuild under the key (gen 0 = convGeneration, no existing room) sets the fact: reason BUILD at 352,800 Hz reads back as
     *   RoomBuildFailure(352800, BUILD), reason REFIT at 48,000 Hz as RoomBuildFailure(48000, REFIT), through buildLiveConvolverDynamicState with the room wanted (enabled, IR loaded, WIDE) and no processor.
     *   A SUPERSEDED request (gen 7 != 0) states nothing. A fresh manager states nothing. The fact is derived live: with the room switched off in the configuration, with no IR loaded, or under BIT_PERFECT
     *   (processor chain refused), the same record states nothing; a built room (real processor over fake ops) states nothing.
     * TA2 (user-observable): a room that could not be built is stated on the card with its reason and rate; a request that was overtaken, a room not wanted, or a room that is playing states no failure.
     * TA3 (semantics): AC-I6, section 16 lifetime rule (the record gives the reason, live state decides whether it shows; no latch).
     */
    @Test
    fun `a failed build sets the fact and live state decides whether it shows`() {
        assertNull(manager().buildLiveConvolverDynamicState().roomBuildFailure)
        val m = manager()
        fail(m, 0L, null, 352_800, RoomBuildFailure.Reason.BUILD)
        assertEquals(failure(352_800, RoomBuildFailure.Reason.BUILD), m.buildLiveConvolverDynamicState().roomBuildFailure)
        fail(m, 0L, null, 48_000, RoomBuildFailure.Reason.REFIT)
        assertEquals(failure(48_000, RoomBuildFailure.Reason.REFIT), m.buildLiveConvolverDynamicState().roomBuildFailure)
        val stale = manager()
        fail(stale, 7L, null, 48_000, RoomBuildFailure.Reason.BUILD)
        assertNull("a superseded request owns no outcome", stale.buildLiveConvolverDynamicState().roomBuildFailure)

        m.setRoomIntentForTest(ConvolverConfiguration(enabled = false), m.loadedConvolverIr)
        assertNull("room not wanted", m.buildLiveConvolverDynamicState().roomBuildFailure)
        m.setRoomIntentForTest(ConvolverConfiguration(enabled = true), null)
        assertNull("no IR loaded", m.buildLiveConvolverDynamicState().roomBuildFailure)
        val bp = manager(policy = FidelityPolicy.BIT_PERFECT)
        fail(bp, 0L, null, 48_000, RoomBuildFailure.Reason.BUILD)
        assertNull("chain refused", bp.buildLiveConvolverDynamicState().roomBuildFailure)

        val built = manager()
        fail(built, 0L, null, 48_000, RoomBuildFailure.Reason.BUILD)
        val proc = ConvolverProcessor(48_000, 2, 1024, ir(), FakeOps())
        built.activeConvolverProcessor = proc
        assertNull("a built room states no failure", built.buildLiveConvolverDynamicState().roomBuildFailure)
        proc.destroy()
    }

    /**
     * TA1 (what tested): each clear site. (a) ROOM OFF: with a failure recorded, applyConvolverHotSwap under a disabled configuration clears the record: re-enabling the configuration afterwards states nothing
     *   (no resurrection). (b) CLEAN ADOPTION: adoptSessionProcessors with a built room clears it: after the room is later absent again (processor nulled) and still wanted, nothing is stated. (c) COMMITTED FLIP:
     *   flipConvolverKernel on a live room (fake ops) commits the flip and clears the record: with the processor nulled afterwards, nothing is stated. Control: before each clear the record DOES state the failure
     *   (asserted first), so a missing clear fails the test.
     * TA2 (user-observable): once the room is switched off, replaced cleanly, or a new file is flipped in, the stated failure is gone and does not return.
     * TA3 (semantics): section 16 "clears on a successful install, a committed flip, room off or cleared, and a clean session adoption".
     */
    @Test
    fun `room off a clean adoption and a committed flip each clear the fact`() {
        val off = manager()
        fail(off, 0L, null, 48_000, RoomBuildFailure.Reason.BUILD)
        assertTrue(off.buildLiveConvolverDynamicState().roomBuildFailure != null)
        off.setRoomEnabled(false)
        off.setRoomEnabled(true)
        assertNull("room off cleared the record", off.buildLiveConvolverDynamicState().roomBuildFailure)

        val adopt = manager()
        fail(adopt, 0L, null, 48_000, RoomBuildFailure.Reason.BUILD)
        assertTrue(adopt.buildLiveConvolverDynamicState().roomBuildFailure != null)
        val p1 = ConvolverProcessor(48_000, 2, 1024, ir(), FakeOps())
        adopt.adoptSessionProcessors(session, null, p1, null, null)
        adopt.activeConvolverProcessor = null
        assertNull("a clean adoption cleared the record", adopt.buildLiveConvolverDynamicState().roomBuildFailure)
        p1.destroy()

        val flip = manager()
        val live = ConvolverProcessor(48_000, 2, 1024, ir(), FakeOps())
        fail(flip, 0L, null, 48_000, RoomBuildFailure.Reason.REFIT)
        assertTrue(flip.buildLiveConvolverDynamicState().roomBuildFailure != null)
        flip.activeConvolverProcessor = live
        val meth = DspChainManager::class.java.declaredMethods.first { it.name == "flipConvolverKernel" }.also { it.isAccessible = true }
        meth.invoke(flip, 0L, live, session, ir(128))
        assertTrue("the flip committed", live.isBusy)
        flip.activeConvolverProcessor = null
        assertNull("a committed flip cleared the record", flip.buildLiveConvolverDynamicState().roomBuildFailure)
    }

    /**
     * TA1 (what tested): adoptSessionProcessors(roomBuildFailure) re-keys the record to the ADOPTED session's own outcome (Rite of the Anchored Ceiling close, B7; the Errant's P2-3), the room wanted
     *   throughout (enabled, IR loaded, WIDE) and no processor live when read. (a) A stale record REFIT at 96,000 Hz is on file; adoption of a null room with the session's failure BUILD at 48,000 Hz
     *   publishes BUILD at 48,000 Hz (the adopted session's, not the stale one). (b) A record on file; adoption of a BUILT room passed together with a failure clears it (a built room states nothing):
     *   after the processor is later nulled, nothing is stated. (c) The case the old line missed: a record on file, adoption of a null room with NO failure clears it. Control for (b) and (c): the record
     *   states its failure before the adoption (asserted first), so a missing clear fails.
     *   (d) The build-time record is unchanged: buildSessionConvolver still records at build time in both arms (pinned in `the install clear and the session build arms are pinned`, executed on the G8 by
     *   RoomBuildFailureSessionBuildInstrumentedTest), and the dispatcher hands the session's own seed failure to the adoption, as text: `roomBuildFailure = assemblyResult.classificationInput?.dynamic?.convolver?.roomBuildFailure`
     *   inside the `adoptSessionProcessors(` call.
     * TA2 (user-observable): the card states the failure of the session that is playing: a superseded build's failure, or a live clear before the track began, never outlives the adoption of the track that plays.
     * TA3 (semantics): AC-I6 lifetime rule (section 16) as amended at the campaign close (the adoption sets the record to the adopted session's outcome).
     */
    @Test
    fun `adoption sets the record to the adopted session's own outcome`() {
        val wantBuild = failure(48_000, RoomBuildFailure.Reason.BUILD)
        val a = manager()
        fail(a, 0L, null, 96_000, RoomBuildFailure.Reason.REFIT)
        assertEquals(failure(96_000, RoomBuildFailure.Reason.REFIT), a.buildLiveConvolverDynamicState().roomBuildFailure)
        a.adoptSessionProcessors(session, null, null, null, null, roomBuildFailure = wantBuild)
        assertEquals("(a) the adopted session's failure is published", wantBuild, a.buildLiveConvolverDynamicState().roomBuildFailure)

        val b = manager()
        fail(b, 0L, null, 48_000, RoomBuildFailure.Reason.REFIT)
        assertTrue(b.buildLiveConvolverDynamicState().roomBuildFailure != null)
        val built = ConvolverProcessor(48_000, 2, 1024, ir(), FakeOps())
        b.adoptSessionProcessors(session, null, built, null, null, roomBuildFailure = wantBuild)
        b.activeConvolverProcessor = null
        assertNull("(b) a built room clears the record, a failure passed with it notwithstanding", b.buildLiveConvolverDynamicState().roomBuildFailure)
        built.destroy()

        val c = manager()
        fail(c, 0L, null, 48_000, RoomBuildFailure.Reason.BUILD)
        assertTrue(c.buildLiveConvolverDynamicState().roomBuildFailure != null)
        c.adoptSessionProcessors(session, null, null, null, null, roomBuildFailure = null)
        assertNull("(c) a null room with no failure clears the record", c.buildLiveConvolverDynamicState().roomBuildFailure)

        val d = src("src/main/java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt")
        val call = d.substring(d.indexOf("adoptSessionProcessors("))
        val end = call.indexOf("\n            )")
        assertTrue("the adopt call closes", end > 0)
        assertTrue("(d) the session's seed failure rides to the adoption",
            call.substring(0, end).contains("roomBuildFailure = assemblyResult.classificationInput?.dynamic?.convolver?.roomBuildFailure,"))
        val mgr = src("src/main/java/com/voxmachinaaudio/player/engine/dsp/DspChainManager.kt")
        assertTrue(mgr.contains("if (convolver != null || roomBuildFailure == null) clearRoomBuildFailure()"))
        assertTrue("the failed IR rides to the adoption beside the fact", call.substring(0, end).contains("roomBuildFailureIrRawSamples = roomFailedIrRawSamples,"))
    }

    /**
     * TA1 (what tested): the failed IR's identity rides to the adoption as its own argument and is held privately beside the record (Held Room C3). With a stale record on file, adoption of a null room with the session's
     *   failure BUILD and the identity `idA` leaves the private identity `idA` (same array, by reference); a following adoption of a null room with a failure and identity `idB` leaves `idB`; adoption of a null room with NO
     *   failure clears the identity to null; adoption of a BUILT room passed together with a failure and an identity clears it to null.
     * TA2 (user-observable): a room that failed to build stays stated as failed only for the file that failed; a repeated tap on the switch re-runs no build while the same file's failure stands, and a different file is tried.
     * TA3 (semantics): HR-I2 (the failed state matches the intent by rate and the IR's identity); C3 (the public fact carries rate and reason; the identity is private and threaded as a separate parameter). Fails before: the
     *   adoption took no identity, so the private identity stayed null (or the stale one) and a matching failed state could never be re-established by an adopted session.
     */
    @Test
    fun `adoption threads the failed IR's identity beside the fact`() {
        fun identity(m: DspChainManager): Any? = DspChainManager::class.java.getDeclaredField("roomBuildFailureIr").also { it.isAccessible = true }.get(m)
        val idA = FloatArray(8); val idB = FloatArray(8)
        val wantBuild = failure(48_000, RoomBuildFailure.Reason.BUILD)
        val m = manager()
        fail(m, 0L, null, 96_000, RoomBuildFailure.Reason.REFIT)
        assertSame("the stale record's identity is on file first", raw, identity(m))
        m.adoptSessionProcessors(session, null, null, null, null, roomBuildFailure = wantBuild, roomBuildFailureIrRawSamples = idA)
        assertSame("the adopted session's identity replaces it", idA, identity(m))
        m.adoptSessionProcessors(session, null, null, null, null, roomBuildFailure = wantBuild, roomBuildFailureIrRawSamples = idB)
        assertSame("and the next adoption's replaces that", idB, identity(m))
        m.adoptSessionProcessors(session, null, null, null, null, roomBuildFailure = null, roomBuildFailureIrRawSamples = idA)
        assertNull("no failure: the identity is cleared with the record", identity(m))
        m.adoptSessionProcessors(session, null, null, null, null, roomBuildFailure = wantBuild, roomBuildFailureIrRawSamples = idA)
        val built = ConvolverProcessor(48_000, 2, 1024, ir(), FakeOps())
        m.adoptSessionProcessors(session, null, built, null, null, roomBuildFailure = wantBuild, roomBuildFailureIrRawSamples = idA)
        assertNull("a built room clears the identity too", identity(m))
        m.activeConvolverProcessor = null
        built.destroy()
    }

    private fun src(path: String): String =
        listOf(File(path), File("app/$path"), File("../app/$path")).first { it.exists() }.readText().replace("\r\n", "\n")

    /**
     * TA1 (what tested): the two sites with no JVM seam, as text. (a) DspChainManager.installNewConvolver clears the record inside the keyed install (after convolverKeyHolds, before `installed = true`).
     *   (b) The session build, DspChainManager.buildSessionConvolver (the cure round's seam): the null re-fit arm records REFIT at sampleRateHz (to the manager, and returns the fact), the catch records BUILD
     *   likewise; SessionCreationDispatcher takes `roomBuild.failure` from its one call at ctx.spec.sampleRateHz and hands it to the factory (`roomBuildFailure = roomBuildFailure`); SessionFactory seeds the Convolver dynamic state with `if (convolverProcessor == null) roomBuildFailure else null`, so a built room never carries one.
     * TA2 (user-observable): a room dropped at session build ("continuing without convolver") is stated, with the right reason.
     * TA3 (semantics): AC-I6; section 16 sites (SessionCreationDispatcher catch and the null re-fit arm, the seed).
     */
    @Test
    fun `the install clear and the session build arms are pinned`() {
        val mgr = src("src/main/java/com/voxmachinaaudio/player/engine/dsp/DspChainManager.kt")
        val install = mgr.substring(mgr.indexOf("private fun installNewConvolver("))
        val key = install.indexOf("convolverKeyHolds(gen, null, session)")
        val clear = install.indexOf("clearRoomBuildFailure()")
        val flag = install.indexOf("installed = true")
        assertTrue("clear sits inside the keyed install", key in 0 until clear && clear < flag)
        // Cure round (P1-2 seam): the session build's arms live in DspChainManager.buildSessionConvolver; the dispatcher hands its fact to the factory.
        val fn = mgr.substring(mgr.indexOf("internal fun buildSessionConvolver("), mgr.indexOf("private fun installNewConvolver("))
        val refit = fn.indexOf("Reason.REFIT"); val build = fn.indexOf("Reason.BUILD"); val catch = fn.indexOf("catch (t: Throwable)")
        assertTrue("REFIT arm before the catch, BUILD in the catch", refit in 0 until catch && catch < build)
        assertEquals("each arm builds its fact at the session rate, the fact is the session rate and the reason; the failed IR is the manager's own key, not the fact's", 2,
            Regex("""RoomBuildFailure\(sampleRateHz, RoomBuildFailure\.Reason\.(REFIT|BUILD)\)""").findAll(fn).count())
        assertEquals("each arm records that fact to the manager", 2, Regex("""recordRoomBuildFailure\(failure\.rateHz, failure\.reason,""").findAll(fn).count())
        assertEquals("each arm returns that same fact", 2, Regex("""SessionRoomBuild\(null, failure, failedIr\.rawSamples\)""").findAll(fn).count())
        val d = src("src/main/java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt")
        val block = d.substring(d.indexOf("val roomBuild = dspChainManager.buildSessionConvolver("), d.indexOf("roomBuildFailure = roomBuildFailure"))
        assertTrue("the fact is the session build's", block.contains("val roomBuildFailure = roomBuild.failure"))
        assertTrue("the rate is the session's", block.contains("sampleRateHz = ctx.spec.sampleRateHz,"))
        val sf = src("src/main/java/com/voxmachinaaudio/player/engine/session/SessionFactory.kt")
        assertTrue(sf.contains("roomBuildFailure = if (convolverProcessor == null) roomBuildFailure else null"))
    }
}
