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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.PassageConfig
import com.voxmachinaaudio.player.engine.session.PassageHost
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Woven Passage, G2: the skip fade's DECISION at the tap (G2-d, CII-4, CII-5 G2). RIG: the sibling
 * [QueueEventBridgePassagePointerReturnTest] idiom, REAL `recordSkipFadeAtTap` / `takeTappedSkipFadeFrames` (reflection
 * on the private methods) over an Unsafe-allocated bridge shell, a REAL [QueueManager], a REAL [PassageHost], and an
 * Unsafe-allocated [PacedStreamingSession] shell carrying only the three fields the decision reads (spec, passageConfig,
 * passageHost). DECLARED fakes (TA3): both shells. The ORDER relative to `cancelSpeculation` cannot run here (`skipNext`
 * needs the coordinator and a dispatch); it is source-pinned in PassageSkipWiringPinTest.
 * Each test carries TA1 / TA2 / TA3 (Doctrine/test_attestation_charter.md).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueEventBridgeSkipFadeTapTest {

    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { it.isAccessible = true; it.get(null) as Unsafe }
    private val rate = 8_000
    private val spec = StreamSpec(
        sampleRateHz = rate, channelCount = 2, subslotSize = 2, bitResolution = 16, payloadFormat = PayloadFormat.S16_LE,
        endpointAddress = 7, feedbackEndpointAddress = 0x81, feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    private fun req(name: String, seconds: Double?, id: Long = 0L) =
        OneFilePlaybackRequest(id = id, uriString = "content://t/$name", displayName = name, durationMs = seconds?.let { (it * 1000).toLong() })

    private class Rig(val bridge: QueueEventBridge, val session: PacedStreamingSession, val host: PassageHost, val count: AtomicInteger, val manager: QueueManager)

    private fun setField(o: Any, name: String, v: Any?) = o.javaClass.getDeclaredField(name).let { it.isAccessible = true; it.set(o, v) }

    private fun cfg(s: Int, eligible: Boolean = true) = PassageConfig(
        transitionSeconds = 0, skipSeconds = s, nextEntryId = null, nextDurationFrames = null, outgoingDurationFrames = null,
        outputRateHz = rate, naturalEligible = false, skipEligible = eligible,
    )

    /** Queue [z, a, b], pointer on a (current), next = b. */
    private fun rig(aSec: Double? = 10.0, bSec: Double? = 10.0, s: Int = 3, withSession: Boolean = true, eligible: Boolean = true, segment: Boolean = true): Rig {
        val z = req("z", 10.0, 1L); val a = req("a", aSec, 2L); val b = req("b", bSec, 3L)
        val manager = QueueManager(listOf(z, a, b)).also { check(it.advanceTo(a)) }
        val host = PassageHost(2, 256, rate).also { if (segment) it.adoptSkipSegment(com.voxmachinaaudio.player.engine.session.allocateSkipSegment(spec, 256)!!, spec) }
        val session = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        setField(session, "spec", spec)
        setField(session, "passageConfig", cfg(s, eligible))
        setField(session, "passageHost", host)
        setField(session, "drainCommits", AtomicLong(0L))   // the shell skips field initialisers
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        val count = AtomicInteger(0)
        setField(bridge, "pendingTransitionCount", count)
        setField(bridge, "queueManager", manager)
        setField(bridge, "queueLock", Any())
        setField(bridge, "passagePublishLock", Any())
        setField(bridge, "cancellationEpoch", AtomicInteger(0))
        setField(bridge, "tappedSkip", java.util.concurrent.atomic.AtomicReference<Any?>(null))   // the shell skips field initialisers
        val provider: () -> Any? = { if (withSession) session else null }
        setField(bridge, "getActiveSession", provider)
        return Rig(bridge, session, host, count, manager)
    }

    /** The decision (Sf, target URI) or null, from the real `skipFadeAtTap`; the session's per-chunk view is derived from the host first. */
    private fun decide(r: Rig): Any? {
        val live = r.session.javaClass.getDeclaredField("passageHost").also { it.isAccessible = true }.get(r.session) as PassageHost?
        setField(r.session, "skipFadeReady", live?.skipReady == true)   // the session derives this each chunk (pinned in PassageSkipWiringPinTest)
        // fold 2: the session publishes the host's floor with the ready flag; the tap reads it (the host's max(20 ms, one chunk))
        if (live?.skipReady == true) setField(r.session, "skipFadeFloorFrames", live.skipFloorFrames)
        val m = QueueEventBridge::class.java.getDeclaredMethod("skipFadeAtTap", Function0::class.java).also { it.isAccessible = true }
        val next: () -> OneFilePlaybackRequest? = { r.manager.nextTrack() }
        @Suppress("UNCHECKED_CAST")
        return m.invoke(r.bridge, next)
    }

    private fun stamp(r: Rig, d: Any?) {
        QueueEventBridge::class.java.declaredMethods.single { it.name == "stampSkipFade" }.also { it.isAccessible = true }.invoke(r.bridge, d)
    }

    /** The decided fade length of a tap's decision, whose class is private to the bridge. */
    private fun frames(decision: Any?): Long? =
        decision?.let { d -> d.javaClass.getDeclaredField("frames").also { it.isAccessible = true }.getLong(d) }

    private fun tap(r: Rig): Long = frames(decide(r)) ?: 0L

    /** The commit count the bridge handed the T14 request for the cut it just read the stamp for (`cutSkipCommits`). */
    private fun cutCommits(r: Rig) = QueueEventBridge::class.java.getDeclaredField("cutSkipCommits").also { it.isAccessible = true }.getLong(r.bridge)

    private fun take(r: Rig, payloadClass: Class<*>, to: OneFilePlaybackRequest): Long {
        val m = QueueEventBridge::class.java.getDeclaredMethod("takeTappedSkipFadeFrames", SessionPayload::class.java, String::class.java)
            .also { it.isAccessible = true }
        return m.invoke(r.bridge, unsafe.allocateInstance(payloadClass), to.uriString) as Long
    }

    private fun epoch(r: Rig) = QueueEventBridge::class.java.getDeclaredField("cancellationEpoch").also { it.isAccessible = true }.get(r.bridge) as AtomicInteger

    /**
     * TA1 (what tested): At 8 kHz with S = 3 s, A and B 10 s: Sf = min(3 s = 24000, dA/2 = 40000, dB/2 = 40000) = 24000;
     *   with B 4 s: 16000 (dB/2); with A 4 s: 16000 (dA/2); with S = 1: 8000. A pair whose half is under the 20 ms
     *   floor (A 0.02 s: 80 < 160) gives 0.
     * TA2 (user-observable): The skip fade is as long as the listener set but never longer than half of either song,
     *   and a sliver of a song gets a plain skip.
     * TA3 (semantics; JVM, decision logic only): lock item 4 and J-1 "min(S*R, dA/2, dB/2)". Fails if a bound is dropped.
     */
    @Test
    fun `Sf is the least of S times R, half of A and half of the target`() {
        assertEquals(24_000L, tap(rig()))
        assertEquals(16_000L, tap(rig(bSec = 4.0)))
        assertEquals(16_000L, tap(rig(aSec = 4.0)))
        assertEquals(8_000L, tap(rig(s = 1)))
        assertEquals(0L, tap(rig(aSec = 0.02)))
    }

    /**
     * TA1 (what tested): The tap's Sf floor is the HOST's `skipFloorFrames` (fold 2: max(20 ms, one chunk)), not the bare
     *   20 ms. At 8 kHz with a chunk of 256 the floor is 256 frames (32 ms): with A 0.05 s (dA/2 = 200 frames, which the
     *   old 20 ms = 160 floor admitted) the tap gives 0; with A 0.07 s (dA/2 = 280) it gives 280; with A 0.064 s
     *   (dA/2 = 256, exactly the floor) it gives 256. The session shell's published floor is the one read: with the
     *   floor field set to 300 the 280-frame case gives 0.
     * TA2 (user-observable): A skip between two very short songs, whose half-length is shorter than one processing chunk,
     *   is the plain cut; it never starts a fade the engine could not honour (the withdrawal would refuse it and flush).
     * TA3 (semantics; JVM, decision logic only): fold 2 item 1 "the tap's Sf floor becomes the host's minFrames()", so the
     *   tap, the native minBytes and `loadSkip` agree on one floor. Fails if the tap reverts to the 20 ms constant or
     *   ignores the published floor.
     */
    @Test
    fun `Sf is zero below the hosts minFrames, which is the published floor`() {
        assertEquals("below max(20 ms, a chunk)", 0L, tap(rig(aSec = 0.05)))
        assertEquals(280L, tap(rig(aSec = 0.07)))
        assertEquals("exactly the floor", 256L, tap(rig(aSec = 0.064)))
        val r = rig(aSec = 0.07)
        val live = r.session.javaClass.getDeclaredField("passageHost").also { it.isAccessible = true }.get(r.session) as PassageHost
        assertEquals(256L, live.skipFloorFrames)
        setField(r.session, "skipFadeReady", true)
        setField(r.session, "skipFadeFloorFrames", 300L)
        val m = QueueEventBridge::class.java.getDeclaredMethod("skipFadeAtTap", Function0::class.java).also { it.isAccessible = true }
        val next: () -> OneFilePlaybackRequest? = { r.manager.nextTrack() }
        assertEquals("the published floor is the one read", null, m.invoke(r.bridge, next))
    }

    /**
     * TA1 (what tested): Sf is 0 when: the ledger count is 1 (a pending transition) - and the SAME rig gives 24000 once
     *   the count is zeroed (the zeroing `cancelSpeculation` performs, which is why the read comes first); the host is
     *   in HOLD; in the natural MIX; skip-loaded (a skip during a skip fade); the config is not skip-eligible (off
     *   Wide, S = 0, INLINE: decided by PassageEligibility, covered in PassageEligibilityTest); no session; no host; no
     *   segment; A's duration is unknown; the target's duration is unknown. A zero tap after a non-zero one resets the
     *   stored value to 0.
     * TA2 (user-observable): Skipping while a crossfade or another skip fade is in progress, or with an unknown song
     *   length, or off the Wide policy, is the plain skip of today.
     * TA3 (semantics; JVM): G2-d "at most two branches; a skip during a skip-loaded host gives S = 0", CII-4, CII-5 G2
     *   (unknown duration), and the Antecessor (e) trap: the count must be read BEFORE it is zeroed. The call order in
     *   skipNext/skipPrevious/jumpToQueueIndex is source-pinned (PassageSkipWiringPinTest) because a behavioural
     *   run needs the dispatch. Fails if any reach condition is missing.
     */
    @Test
    fun `Sf is zero in every state the reach rule excludes`() {
        val p = rig(); p.count.set(1)
        assertEquals("pending transition", 0L, tap(p))
        p.count.set(0)
        assertEquals("count zeroed: the trap", 24_000L, tap(p))

        val hold = rig()
        val c = cfg(3).copy(transitionSeconds = 3, nextEntryId = 9L, nextDurationFrames = 80_000L, outgoingDurationFrames = 80_000L, naturalEligible = true)
        check(hold.host.engage(c, 200_000_000, 8, 1_000_000_000L))
        assertEquals("HOLD", 0L, tap(hold))
        val scratch = FloatArray(256 * 2)
        repeat(2) { hold.host.process(scratch, 256) }
        check(hold.host.armMix(1f, 1f) > 0)
        assertEquals("natural MIX", 0L, tap(hold))

        val loaded = rig()
        check(loaded.host.loadSkip(3_000 * 4, 1_200L) > 0)
        assertEquals("skip-loaded", 0L, tap(loaded))

        assertEquals("not skip-eligible", 0L, tap(rig(eligible = false)))
        assertEquals("no session", 0L, tap(rig(withSession = false)))
        assertEquals("no segment", 0L, tap(rig(segment = false)))
        assertEquals("unknown dA", 0L, tap(rig(aSec = null)))
        assertEquals("unknown dB", 0L, tap(rig(bSec = null)))
        val noHost = rig(); setField(noHost.session, "passageHost", null)
        assertEquals("no host", 0L, tap(noHost))

        val again = rig()
        assertEquals(24_000L, tap(again))
        again.count.set(1)
        assertEquals("a zero tap clears the stale value", 0L, tap(again))
    }

    /**
     * TA1 (what tested): With a stamp for target b (URI content://t/b, Sf 24000; the stamp is keyed by URI plus epoch) in the current epoch, `takeTappedSkipFadeFrames`
     *   for a cut to b returns 24000 for a FloatPayload and a DsdPcmFloatPayload and 0 for IntegerPayload, DopPayload,
     *   NativePayload and ModulatedPayload (the byte, DoP and native branches), each read against a freshly stamped
     *   tap (a read consumes the stamp). With no stamp at all it returns 0.
     * TA2 (user-observable): On a DAC path that plays integer or DSD bytes, skipping is the plain skip of today.
     * TA3 (semantics; JVM): CII-5 G2 "the byte and DoP branches take S = 0". Payloads are Unsafe-allocated (only their
     *   type is read). Fails if a non-float payload can carry an Sf.
     */
    @Test
    fun `only the float payloads carry the tap's stamped Sf`() {
        val r = rig()
        val b = r.manager.nextTrack()!!
        assertEquals("no stamp", 0L, take(r, SessionPayload.FloatPayload::class.java, b))
        // every read consumes the stamp (Logis P1-1), so each payload kind is read against its own fresh stamp
        stamp(r, decide(r))
        assertEquals(24_000L, take(r, SessionPayload.FloatPayload::class.java, b))
        stamp(r, decide(r))
        assertEquals(24_000L, take(r, SessionPayload.DsdPcmFloatPayload::class.java, b))
        stamp(r, decide(r))
        assertEquals(0L, take(r, SessionPayload.IntegerPayload::class.java, b))
        stamp(r, decide(r))
        assertEquals(0L, take(r, SessionPayload.DopPayload::class.java, b))
        stamp(r, decide(r))
        assertEquals(0L, take(r, SessionPayload.NativePayload::class.java, b))
        stamp(r, decide(r))
        assertEquals(0L, take(r, SessionPayload.ModulatedPayload::class.java, b))
    }

    /**
     * TA1 (what tested): The stamp is self-validating. (a) A tap decides Sf 24000 for b and stamps, but never enqueues;
     *   a later cut to ANOTHER target (another URI) in the same epoch takes 0, and that read consumed the stamp, so
     *   the stamped target is then refused too (single use). (b) The same target b after another
     *   `cancelSpeculation` (modelled by the epoch counter it bumps) takes 0. (c) A tap whose decision is none stamps
     *   nothing: a stamp left by an earlier tap is untouched by it, and with no earlier stamp a cut to b takes 0.
     *   (d) The stamp carries the epoch the tap's own `cancelSpeculation` left: bump, then stamp, then the cut to b in
     *   that epoch takes 24000.
     * TA2 (user-observable): A skip that was abandoned (the queue changed, a cold start, a different song chosen
     *   meanwhile) never leaves a fade armed for some later, unrelated track change: that change is the plain cut.
     * TA3 (semantics; JVM, the bridge's stamp logic over shells; the real dispatch order tap -> cancel -> stamp is
     *   source-pinned): the Fabricator's fold-1 cure for the stale-Sf latch (immutable TappedSkip(frames, targetUri, epoch), now consumed on every read by getAndSet(null): a stamp serves at most one read).
     *   Fails if the target URI or the epoch is not compared, or a none decision writes a stamp.
     */
    @Test
    fun `a stamp that was never enqueued cannot serve another target or a later epoch`() {
        val b = rig().manager.nextTrack()!!
        val other = req("other", 10.0, 9L)

        val a = rig()
        stamp(a, decide(a))
        assertEquals("(a) another target", 0L, take(a, SessionPayload.FloatPayload::class.java, other))
        assertEquals("the read above consumed the stamp: the stamped target is refused too", 0L, take(a, SessionPayload.FloatPayload::class.java, b))

        val a2 = rig()
        stamp(a2, decide(a2))
        epoch(a2).incrementAndGet()
        assertEquals("(b) the same target after another cancelSpeculation", 0L, take(a2, SessionPayload.FloatPayload::class.java, b))

        val c = rig()
        c.count.set(1)
        stamp(c, decide(c))
        assertEquals("(c) a none decision stamps nothing", 0L, take(c, SessionPayload.FloatPayload::class.java, b))

        val d = rig()
        val decided = decide(d)
        epoch(d).incrementAndGet()          // the tap's own cancelSpeculation
        stamp(d, decided)                   // stamped with the epoch it left
        assertEquals("(d) the stamp's own epoch", 24_000L, take(d, SessionPayload.FloatPayload::class.java, b))
    }

    /**
     * TA1 (what tested): A stamp for target b (Sf 24000) in the current epoch is honoured ONCE: the first
     *   `takeTappedSkipFadeFrames` for b on a FloatPayload reads 24000; a second read for the SAME URI in the SAME epoch
     *   reads 0 (no replay). A stamp is consumed by a read that does not honour it too: a read for ANOTHER URI returns 0
     *   and the later read for b also reads 0.
     * TA2 (user-observable): After a skip fade, a later plain track change to the same song (the queue came round, a
     *   repeat) is the plain cut, not a second fade that the listener never asked for.
     * TA3 (semantics; JVM, the bridge's stamp logic over shells): Logis P1-1 "the stamp is consumed by getAndSet(null)";
     *   the stamp validates itself (target URI + epoch) and now also expires on use. Fails if a stamp can serve two reads.
     */
    @Test
    fun `a stamp is honoured once and is not replayed to a later cut to the same target in the same epoch`() {
        val r = rig()
        val b = r.manager.nextTrack()!!
        stamp(r, decide(r))
        assertEquals("the first read honours it", 24_000L, take(r, SessionPayload.FloatPayload::class.java, b))
        assertEquals("the second read to the same URI, same epoch: no replay", 0L, take(r, SessionPayload.FloatPayload::class.java, b))

        val other = rig()
        val ob = other.manager.nextTrack()!!
        stamp(other, decide(other))
        assertEquals("a read for another URI is refused", 0L, take(other, SessionPayload.FloatPayload::class.java, req("elsewhere", 10.0, 9L)))
        assertEquals("and it consumed the stamp", 0L, take(other, SessionPayload.FloatPayload::class.java, ob))
    }

    /**
     * TA1 (what tested): A tap decides Sf 24000 for b while the session's commit count is 0 (the tap reads the count in the
     *   same hold as the ledger). Then a natural gapless commit lands before the tap's own `cancelSpeculation` (the count
     *   becomes 1, the ledger is zeroed and the epoch bumped, as `cancelSpeculation` does), the tap stamps, and the cut to
     *   the SAME URI b reads the stamp: the URI and epoch checks pass and the stamp is honoured (24000), but the count it
     *   hands the T14 request (`cutSkipCommits`) is the TAP's 0, not the live 1; `cutSkipCommits == drainCommits.get()` (the
     *   expression the withdrawal gate evaluates) is false. Fails if the stamp records the count at the take instead of the
     *   tap, or never records it.
     * TA2 (user-observable): Skipping to a track while the player is crossing into that same track by itself never starts
     *   a fade out of a tail that has already been consumed: the skip is the plain cut to the track's first note, with no
     *   splice of already-played audio and no replayed or doubled passage.
     * TA3 (semantics; JVM, bridge shell; the gate's comparison inside the pacing loop is source-pinned in
     *   PassageSkipWiringPinTest because `performT14Rite` runs over a native sink): lock item "a commit since the tap gives
     *   today's flush", queue.T14 (a user cut begins the new track at its own first sample); the URI-plus-epoch stamp alone
     *   cannot see this commit because the same-URI jump passes both checks.
     */
    @Test
    fun `a commit between the tap's read and its stamp leaves the stamp's count behind the live one`() {
        val r = rig()
        val b = r.manager.nextTrack()!!
        val decided = decide(r)
        assertEquals("the tap decided a fade", 24_000L, frames(decided))
        // a gapless commit lands before the tap's cancelSpeculation: count and pointer move, then the cancel zeroes the ledger
        r.session.drainCommits.incrementAndGet()
        r.count.set(0)
        epoch(r).incrementAndGet()
        stamp(r, decided)
        assertEquals("the stamp still passes the URI and epoch checks", 24_000L, take(r, SessionPayload.FloatPayload::class.java, b))
        assertEquals("the T14 request carries the tap's count", 0L, cutCommits(r))
        assertEquals("the live count has moved", 1L, r.session.drainCommits.get())
        assertTrue("the withdrawal gate's comparison fails: today's flush", cutCommits(r) != r.session.drainCommits.get())
    }

    /**
     * TA1 (what tested): With NO commit between the tap and the cut (the count stays where the tap read it), the same
     *   stamp is honoured (24000) and the count handed to the T14 request equals the live count, so the gate's
     *   comparison holds; run at count 0 and at a count of 5 (earlier commits in the session are irrelevant: the gate
     *   compares the count, not a flag).
     * TA2 (user-observable): An ordinary skip mid-track still fades into the next track as the listener's skip length
     *   promises; the commit guard does not turn the skip fade off in general.
     * TA3 (semantics; JVM, bridge shell): the control for the case above: the fade is refused for a commit since the
     *   tap and for nothing else (G2-d, CII-4). Fails if the stamped count and the live count could differ without a commit.
     */
    @Test
    fun `with no commit since the tap the stamp's count equals the live count and the fade is honoured`() {
        for (before in listOf(0L, 5L)) {
            val r = rig()
            r.session.drainCommits.set(before)
            val b = r.manager.nextTrack()!!
            val decided = decide(r)
            epoch(r).incrementAndGet()   // the tap's own cancelSpeculation
            stamp(r, decided)
            assertEquals("honoured at count $before", 24_000L, take(r, SessionPayload.FloatPayload::class.java, b))
            assertEquals("the T14 request carries the count the tap read", before, cutCommits(r))
            assertTrue("the gate's comparison holds at $before", cutCommits(r) == r.session.drainCommits.get())
        }
    }

    /**
     * TA1 (what tested): RE-CAST (Rite of the Sounding Track G1-a, Logis P1-2, 2026-11-05). RETIRED: "a tap between the
     *   commit's two holds carries a count the second hold then outruns", which replayed a two-hold commit (count bumped in
     *   hold 1 with the ledger still 0, bumped again in hold 2) that production no longer has. NOW the commit is ONE hold:
     *   the pointer, the session's commit count and the ledger move together, so no tap can read "count moved, ledger 0".
     *   Replayed as one step (count +1 and ledger 1 together): the REAL `skipFadeAtTap` then declines (null: the pending
     *   ledger is not 0), so no stamp is written and the take reads 0 (the plain cut). CONTROL: once that commit's
     *   boundary has passed (ledger back to 0, count 1, nothing since), a tap decides 24000, and the count it hands the
     *   T14 request equals the live count (1), so the gate's comparison holds.
     * TA2 (user-observable): Skipping to the track the player is just crossing into by itself is the plain cut to the new
     *   track's first note, never a fade out of audio already played; a skip made later in that new track fades normally.
     * TA3 (semantics; JVM, bridge shell; the one bump's placement in the commit's one hold is source-pinned in
     *   PassageSkipWiringPinTest): the Regent's 2026-11-05 ruling "Close it" (a commit since the tap gives today's flush,
     *   queue.T14), now held by the single hold (Sounding Track G1-a). Fails if a tap after the commit's hold could
     *   decide a fade, or the control's count diverges from the live one.
     */
    @Test
    fun `a tap after the commit's one hold sees the ledger raised and decides no fade`() {
        val r = rig()
        val b = r.manager.nextTrack()!!
        r.session.drainCommits.incrementAndGet(); r.count.set(1)   // the commit's ONE hold: count and ledger together
        val decided = decide(r)
        assertEquals("the tap declines: a commit is pending", null, decided)
        r.count.set(0); epoch(r).incrementAndGet()                 // the tap's own cancelSpeculation
        stamp(r, decided)
        assertEquals("no stamp: the plain cut", 0L, take(r, SessionPayload.FloatPayload::class.java, b))

        val after = rig()
        val ab = after.manager.nextTrack()!!
        after.session.drainCommits.set(1L)                         // a commit whose boundary has passed: ledger 0 again
        val d2 = decide(after)
        assertEquals("control: the tap decides a fade", 24_000L, frames(d2))
        epoch(after).incrementAndGet()
        stamp(after, d2)
        assertEquals(24_000L, take(after, SessionPayload.FloatPayload::class.java, ab))
        assertEquals("control: nothing since the tap", after.session.drainCommits.get(), cutCommits(after))
    }
}
