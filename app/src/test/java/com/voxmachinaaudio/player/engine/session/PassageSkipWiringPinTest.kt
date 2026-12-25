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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Woven Passage, G2 (the skip fade): structural pins for the hunks the JVM cannot run. `performT14Rite` is a
 * local function inside the pacing loop over a `NativeUsbByteSink` (JNI), the Starved branch is in the same loop, and
 * `skipNext` needs the coordinator: the repo idiom is a source pin ([PassageWiringPinTest]). DECLARED LIMIT (TA3 for every
 * test here): a pin reads text; it proves order and presence of the cited statements, not their behaviour. The behaviour
 * they gate is proven where the JVM can reach it ([PassageHostSkipTest], QueueEventBridgeSkipFadeTapTest,
 * GainControllerSkipFadeRouteTest, PcmUnpackerTest) and on the device (the native withdrawal gtests).
 * Each test carries TA1 / TA2 / TA3 (Doctrine/test_attestation_charter.md).
 */
class PassageSkipWiringPinTest {

    private fun source(rel: String): String {
        val f = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, "app/src/main/java/com/voxmachinaaudio/player/$rel"), File(it, "src/main/java/com/voxmachinaaudio/player/$rel")) }
            .first { it.isFile }
        return f.readText().replace("\r\n", "\n")
    }

    private val session get() = source("engine/session/PacedStreamingSession.kt")
    private val bridge get() = source("engine/queue/QueueEventBridge.kt")
    private val gain get() = source("engine/gain/GainController.kt")
    private val engine get() = source("engine/PlaybackEngine.kt")

    private fun code(s: String): String = s.lines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
        .joinToString("\n") { it.substringBefore("//") }

    private fun between(s: String, from: String, to: String): String {
        val a = s.indexOf(from)
        assertTrue("anchor not found: $from", a >= 0)
        val b = s.indexOf(to, a + from.length)
        assertTrue("anchor not found after '$from': $to", b >= 0)
        return s.substring(a, b)
    }

    private fun idx(s: String, needle: String, after: Int = 0): Int {
        val i = s.indexOf(needle, after)
        assertTrue("missing: $needle", i >= 0)
        return i
    }

    // Gliding Level G3: widened from "// 6-bis" to the next local function, so the seed, the span-0 move and the ack (which sit after it) are inside.
    private val rite get() = code(between(session, GlidingSeam.Tokens.RITE_FROM, GlidingSeam.Tokens.RITE_TO))

    /**
     * TA1 (what tested): In `performT14Rite`: the skip decision is read as `t14Pending.skipFadeFrames` and the host only
     *   when it is positive (`if (skipSf > 0L) passageHost else null`); the withdrawal branch's condition names
     *   `skipHost.skipReady`, `isReservoirStrategy`, a `SwappablePcmSource` swappable, `pendingSeek.get() == null` and a
     *   `reservoirFillBytes()` floor of (SKIP_GUARD_MS in frames + `skipHost.skipFloorFrames`, fold 2: the host's own floor,
     *   max(20 ms, one chunk)) and `!pauseRequested.get()` (fold 2: a paused session takes the plain cut); the call passes the
     *   native `minBytes` derived from `skipFloorFrames` (`withdrawReservoir(guardBytes, maxBytes, minBytes, ...)`); its `else` is the unchanged line
     *   `flushOk = (sink as? NativeUsbByteSink)?.flushReservoir() ?: true`; the rite's single hand-over `disposePassage(<argument>)` (Gliding Level G3; the withdrawal branch has none
     *   of its own; `skipReady` already demands an IDLE host) precedes `loadSkip(`; a return of 0 or less becomes 0 withdrawn bytes (`maxOf(withdrawn, 0)`), and only
     *   WITHDRAW_WEDGED fails the rite (`flushOk = withdrawn != NativeUsbByteSink.WITHDRAW_WEDGED`); `withdrawReservoir`
     *   (the new native call) occurs once, and `flushReservoir()` still occurs once in the rite body.
     * TA2 (user-observable): With the fade off, off Wide, on the byte or DoP paths, during a seek, while paused, or with too little
     *   buffered, a skip does exactly what it does today: the old track is cut and the new one starts at its first sample.
     * TA3 (semantics; STRUCTURE ONLY): G2-a "off Wide, or with S = 0, the rite is byte-identical to today's: the flush
     *   call and the order of steps are unchanged" (the existing 4-flush-site pins stay unedited; Gliding Level G3/G4 re-evaluated: the flush
     *   `else` and its order still stand, and the hold, the seed's route and the hand-over's entry exist only inside the withdrawal branch), lock item 7 "A return
     *   of 0 or less is today's flush with S = 0" (the flush runs inside the native fallback; behaviour is the device
     *   gtest), CII-5 G2 (INLINE/byte/DoP/g_seek_active/guard + 20 ms). Does not prove the guard arithmetic.
     */
    @Test
    fun `the rite withdraws only inside the full reach gate and otherwise flushes exactly as today`() {
        val r = rite
        assertTrue(r.contains("val skipSf = t14Pending.skipFadeFrames"))
        assertTrue(r.contains("val skipHost = if (skipSf > 0L) passageHost else null"))
        val gate = between(r, "if (skipHost != null && skipSink != null", ") {")
        for (must in listOf("isReservoirStrategy", "SwappablePcmSource", "skipHost.skipReady", "pendingSeek.get() == null",
            "reservoirFillBytes()", "PassageHost.SKIP_GUARD_MS", "skipHost.skipFloorFrames", "!pauseRequested.get()")) assertTrue("gate must contain $must", gate.contains(must))
        assertFalse("the old 20 ms-only floor is gone from the gate", gate.contains("PassageHost.FLOOR_MS"))
        assertTrue("minBytes is the host floor in bytes", r.contains("val minBytes = (skipHost.skipFloorFrames * bytesPerFrame).toInt()"))
        // Gliding Level G3 (TA3 re-evaluation, lock section 5 "At close"): G1 left the hold flag a literal `false`; G3 derives it (DIGITAL with DVC
        // on, a skip-fade request), so the call is pinned by its six arguments, the fifth a predicate and never a literal, the sixth the cut pair out.
        val wargs = GlidingSeam.callArgs(r, "withdrawReservoir(")
        assertEquals(listOf("guardBytes", "maxBytes", "minBytes", "skipHost.skipSegmentBuffer!!"), wargs.take(4))
        assertEquals("skipCutPair", wargs[5])
        assertFalse("the hold flag is derived, not a literal", wargs[4] == "false" || wargs[4] == "true")
        val w = idx(r, "withdrawReservoir(")
        // The rite's single disposal is now the hand-over (it carries an argument; the bare `disposePassage()` is retired): still once, still
        // before the host load, and the withdrawal branch has none of its own.
        assertTrue("the rite's one disposal (the hand-over) precedes the host load", idx(r, GlidingSeam.Tokens.DISPOSE) < idx(r, "loadSkip("))
        assertEquals(1, Regex(Regex.escape(GlidingSeam.Tokens.DISPOSE)).findAll(r).count())
        assertTrue("the disposal carries the hand-over argument", GlidingSeam.callArgs(r, GlidingSeam.Tokens.DISPOSE).isNotEmpty())
        assertTrue(w >= 0)
        assertTrue(r.contains("withdrawnBytes = maxOf(withdrawn, 0)"))
        assertTrue(r.contains("flushOk = withdrawn != NativeUsbByteSink.WITHDRAW_WEDGED"))
        assertTrue(r.contains("} else {\n                    flushOk = (sink as? NativeUsbByteSink)?.flushReservoir() ?: true"))
        assertEquals(1, Regex("withdrawReservoir\\(").findAll(r).count())
        assertEquals(1, Regex("flushReservoir\\(\\)").findAll(r).count())
    }

    /**
     * TA1 (what tested): In `performT14Rite` the order is: shape floor, [withdraw | flush], `if (!flushOk)`, the source
     *   swap and `reconfigure(`, then the float DSP reset quartet (`activeEqProcessor`, `activeCrossfeedProcessor`,
     *   `activeAuditoryCompProcessor`, `activeConvolverProcessor` `?.resetState()`) inside
     *   `if (withdrawnBytes > 0 && skipHost != null)`, then `loadSkip(`, then `markPassageMix(0L, span)` only for
     *   `span > 0`, all before the integrity reset (`getIntegrityCrcs`); the track offset is reset in place with
     *   `if (skipSf > 0L) trackOffsetFramesSetter(0L)`; the quartet appears nowhere else in the rite.
     * TA2 (user-observable): The new track's filters start clean (no ring of the old track's sound leaks into its
     *   first notes), the label shows "Mixing" for the fade, and the new track's clock starts at zero.
     * TA3 (semantics; STRUCTURE ONLY): lock item 7 ("then the float DSP reset quartet (only when withdrawn > 0), then
     *   load the host"), CII-10 "B through a reset chain", the `markPassageMix` span for the label (CII-3 source),
     *   queue.T14(b) order. Does not prove the reset has effect (the processors' own tests) or the label.
     */
    @Test
    fun `the DSP reset and the host load come after the swap, only for a positive withdrawal`() {
        val r = rite
        val gate = idx(r, "if (withdrawnBytes > 0 && skipHost != null) {")
        val body = r.substring(gate, idx(r, "loadSkip(", gate) + 40)
        for (p in listOf("activeEqProcessor?.resetState()", "activeCrossfeedProcessor?.resetState()",
            "activeAuditoryCompProcessor?.resetState()", "activeConvolverProcessor?.resetState()")) {
            assertTrue("$p inside the withdrawn>0 gate", body.contains(p))
            assertEquals("$p once in the rite", 1, Regex(Regex.escape(p)).findAll(r).count())
        }
        // Gliding Level G3 (TA3 re-evaluation): the hand-over disposal sits between the Wedged return and the swap (it was always there, as the
        // bare call), and the route opens (`skipFadeActive = true`) right after the load, before the span-0 removal and the seed; the label's
        // `markPassageMix` stays in the positive-span branch, after the load and before the integrity reset.
        val order = listOf("val skipSf", "withdrawReservoir(", "if (!flushOk)", GlidingSeam.Tokens.DISPOSE, ".swapSource(", "reconfigure(", "if (withdrawnBytes > 0 && skipHost != null) {",
            "loadSkip(", GlidingSeam.Tokens.ROUTE_OPEN)
        var at = 0
        for (o in order) { at = idx(r, o, at) }
        val load = idx(r, "loadSkip(")
        val mark = idx(r, "markPassageMix(0L, span)", load)
        assertTrue("the label's mark follows the load and precedes the integrity reset", mark < idx(r, "getIntegrityCrcs()", mark))
        assertTrue("the offset reset follows the integrity reset", idx(r, "getIntegrityCrcs()", mark) < idx(r, "trackOffsetFramesSetter(0L)", mark))
        assertTrue("the mark is guarded by the positive span", between(r, "loadSkip(", "markPassageMix(0L, span)").contains("span > 0"))
        assertEquals("the mark occurs once in the rite", 1, Regex("markPassageMix\\(0L, span\\)").findAll(r).count())
        assertTrue(r.contains("if (skipSf > 0L) trackOffsetFramesSetter(0L)"))
    }

    /**
     * TA1 (what tested): In the rite's withdrawn-bytes block the gain route opens whatever `loadSkip` returns: the
     *   statement pair `skipFadeReady = false` / `skipFadeActive = true` sits at the SAME block level as
     *   `val span = skipHost.loadSkip(`, i.e. outside the `if (span > 0)` branch; that branch sets
     *   `skipSpanEndFrames = span.toLong()` and its `else` records `skipSpanEndFrames = 0L` (the defensive refusal) without
     *   touching the route; the publish comes before the integrity reset (`getIntegrityCrcs()`).
     * TA2 (user-observable): Once bytes have been withdrawn, the new track is levelled to its own loudness from the cut
     *   even in the (unreachable) case where the fade itself is refused; the new track is never left under the old
     *   track's level.
     * TA3 (semantics; STRUCTURE ONLY - the rite needs a USB sink): fold 2 item 1 and Logis P1-2 "after a positive
     *   withdrawal the route opens even if loadSkip refuses"; the Quenched Cog rule. Fails if the publish moves inside
     *   the `if (span > 0)` branch or the refusal branch drops its span marker.
     */
    @Test
    fun `after a positive withdrawal the gain route opens even if loadSkip refuses`() {
        val r = rite
        val m = Regex("\\n( +)val span = skipHost\\.loadSkip\\(").find(r)
        assertTrue("loadSkip call found", m != null)
        val indent = m!!.groupValues[1]
        // Gliding Level G3 (TA3 re-evaluation): the route opens at the load's block level, outside `if (span > 0)`, after the load and BEFORE the seed
        // (lock G3 step 1 (4): "so the seed's writes route UPDATE_PENDING"); the refusal's else-branch leaves it to that publish, and a held span 0 then
        // removes the hand-over's queue entry at once, so no hold can strand.
        assertTrue("the publish is at the load's block level, after the load and ahead of the seed",
            Regex("\n" + indent + "skipFadeActive = true").containsMatchIn(r) && idx(r, "loadSkip(") < idx(r, GlidingSeam.Tokens.ROUTE_OPEN) &&
                idx(r, GlidingSeam.Tokens.ROUTE_OPEN) < idx(r, GlidingSeam.Tokens.SEED_CALL))
        val branch = between(r, "if (span > 0) {", GlidingSeam.Tokens.ROUTE_OPEN)
        assertTrue(branch.contains("skipSpanEndFrames = span.toLong()"))
        assertTrue(branch.contains("} else {") && branch.contains("skipSpanEndFrames = 0L"))
        assertFalse("the refusal branch leaves the route to the publish below", branch.substringAfter("} else {").contains("skipFadeActive"))
        val removal = between(r, GlidingSeam.Tokens.ROUTE_OPEN, GlidingSeam.Tokens.SEED_CALL)
        assertTrue("a held span 0 removes the queue entry after the route opens", removal.contains("span == 0") && GlidingSeam.Tokens.REMOVE_ENTRY.any { removal.contains(it) })
        assertTrue(idx(r, "skipFadeActive = true") < idx(r, "getIntegrityCrcs()"))
    }

    /**
     * TA1 (what tested): In the Starved branch the prefix block is guarded by `starvedHost.skipPrefixPending` and
     *   `releaseDue(` with `reservoirFillBytes()` and `PassageHost.SKIP_GUARD_MS` (fill at or under G); it takes the bytes
     *   with `takePrefix()`, calls `extendTargetFrames(`, writes with `sink.write(`, advances `framesEmitted += framesPerChunk`
     *   and `_framesEmitted.set(framesEmitted)`, publishes `trackOffsetFramesSetter(framesEmitted)` (E0: B's position
     *   `framesEmitted - E0` is 0 while the prefix runs and never negative), re-marks the mix span, resets the starvation
     *   clock, and `continue`s; it contains NO `onFramesDelivered` (uncredited, G2-e) and no `clockStartNs` use other
     *   than the starvation-accumulation rebase; outside the gate the next statement is today's silence path.
     * TA2 (user-observable): While the new track is not ready the old one keeps playing; the elapsed-time display reads
     *   the new track at 0:00 (not a negative or a jumped figure), and the old tail is not counted as listening time for
     *   the new track (scrobble).
     * TA3 (semantics; STRUCTURE ONLY - the session loop needs a USB sink): G2-b/G2-e, CII-8 "position, credit and scrobble
     *   follow the commit", CII-10 "parked above G, advancing framesEmitted, uncredited" and the `extendTargetFrames`
     *   target correction. The host half (raw bytes, order, budget) is PassageHostSkipTest; the whole loop is
     *   device-proven only.
     */
    @Test
    fun `the A-alone prefix is gated at G, advances the frame count and the target, and credits nobody`() {
        val b = code(between(session, "fun appendSkipPrefix(host: PassageHost): Boolean {", "while (!stopRequested) {"))
        val starvedArm = code(between(session, "if (starvedHost != null && starvedHost.skipPrefixPending) {", "if (!holdResolving) onStreamStallChanged?.invoke(true)"))
        assertTrue("the Starved arm takes the prefix or parks, then continues",
            starvedArm.contains("if (!appendSkipPrefix(starvedHost)) LockSupport.parkNanos(1_000_000L)") && starvedArm.contains("continue"))
        for (must in listOf("host.skipPrefixPending", "releaseDue(", "reservoirFillBytes()", "PassageHost.SKIP_GUARD_MS", "takePrefix()", "extendTargetFrames(",
            "sink.write(", "framesEmitted += framesPerChunk", "_framesEmitted.set(framesEmitted)", "trackOffsetFramesSetter(framesEmitted)",
            "markPassageMix(", "lastSuccessfulReadNanos", "return true")) assertTrue("prefix block must contain $must", b.contains(must))
        assertFalse("the prefix is uncredited", b.contains("onFramesDelivered"))
        assertTrue(idx(b, "takePrefix()") < idx(b, "extendTargetFrames("))
        assertTrue("fold 2: the offset is published before the frame count", idx(b, "trackOffsetFramesSetter(framesEmitted)") < idx(b, "_framesEmitted.set(framesEmitted)"))
        assertTrue("the span end is recorded for the derived route", b.contains("skipSpanEndFrames = framesEmitted + host.mixSpanFrames"))
    }

    /**
     * TA1 (what tested): In the Starved arm, the block guarded by `starvedHost.skipPrefixPending` precedes the stall
     *   publication (`onStreamStallChanged?.invoke(true)`) and the `emptyReadCount++` of the silence path, and itself
     *   contains neither (it parks one millisecond when the prefix declines, then `continue`s), so while the prefix is
     *   pending the stall flag neither rises nor flaps; `appendSkipPrefix` itself only lowers the flag
     *   (`invoke(false)`) and never raises it.
     * TA2 (user-observable): While the old track's tail keeps sounding and the new track is still being prepared, the
     *   player does not flash its "stalled" state on and off.
     * TA3 (semantics; STRUCTURE ONLY): fold 2 item 5, Law T13 stall visibility (a stall is published only when it is
     *   one: A is sounding here, B is late by design). Does not prove the park cadence. Fails if the pending block
     *   moves behind the stall publication or gains a stall write.
     */
    @Test
    fun `the stall flag does not flap while the A-alone prefix is pending`() {
        val c = code(session)
        val start = idx(c, "if (starvedHost != null && starvedHost.skipPrefixPending) {")
        val stallTrue = idx(c, "onStreamStallChanged?.invoke(true)", start)
        val block = c.substring(start, stallTrue)
        val upToContinue = block.substringBefore("continue")
        assertTrue(block.contains("continue"))
        assertFalse("no stall write inside the pending block", upToContinue.contains("onStreamStallChanged"))
        assertFalse("no empty-read count inside the pending block", upToContinue.contains("emptyReadCount"))
        val ap = code(between(session, "fun appendSkipPrefix(host: PassageHost): Boolean {", "while (!stopRequested) {"))
        assertFalse(ap.contains("onStreamStallChanged?.invoke(true)"))
        assertTrue(ap.contains("onStreamStallChanged?.invoke(false)"))
    }

    /**
     * TA1 (what tested): In `skipNext`, `skipPrevious` and `jumpToQueueIndex`, `skipFadeAtTap` precedes
     *   `cancelSpeculation()` (so the ledger is read before it is zeroed); `skipFadeAtTap` reads
     *   `pendingTransitionCount.get()` INSIDE the `synchronized(queueLock)` that reads the queue (fold 2: one coherent
     *   view), refuses on `pending != 0`, and reads `skipFadeReady`, `config.skipEligible` and the floor
     *   `session.skipFadeFloorFrames` (fold 2: the host's floor, not the bare 20 ms); the stamp is read ONCE per cut, inside
     *   `enqueueImmediateCutUnderGuard`, with `takeTappedSkipFadeFrames(buildResult.payload, incomingUriString)` (honoured only
     *   for the stamped target URI and epoch), stored in `cutSkipFadeFrames` and passed to every `enqueueImmediateCut(` that
     *   carries it; the caller (under `commitGuardLock`, the call site passing `command.toTrack.uriString`) reads it back as
     *   `skipFadeFrames = cutSkipFadeFrames`, and the post-ack `setTrackOffsetFrames(0L)` is guarded by
     *   `if (skipFadeFrames == 0L)`. Hunks elsewhere (the other skip taps, e.g. the media-button and notification paths)
     *   go through these same three entries: no other caller of `cancelSpeculation()` precedes a skip T14 in this file.
     * TA2 (user-observable): The fade is decided from the state the listener actually pressed skip in; a crossfade
     *   already in progress is not mistaken for a clean ring, and the new track's time display is not reset twice.
     * TA3 (semantics; STRUCTURE ONLY): Antecessor (e) "the tap's cancelSpeculation zeroes the ledger, so it is read BEFORE
     *   that call"; the behaviour of the decision is QueueEventBridgeSkipFadeTapTest (which shows the same rig flips from 0
     *   to 24000 once the count is zeroed). Fails if the order is reversed in any of the three.
     */
    @Test
    fun `the tap reads the reach before cancelSpeculation in all three entries`() {
        val b = code(bridge)
        for (fn in listOf("fun skipNext()", "fun skipPrevious(", "fun jumpToQueueIndex(")) {
            val start = idx(b, fn)
            val end = idx(b, "dispatchQueueEvent(", start)
            val body = b.substring(start, end)
            val decide = idx(body, "skipFadeAtTap")
            val cancel = idx(body, "cancelSpeculation()")
            val stamp = idx(body, "stampSkipFade(")
            assertTrue("$fn: decide, cancelSpeculation, stamp (then dispatch)", decide < cancel && cancel < stamp)
        }
        val tap = between(b, "private fun skipFadeAtTap", "private fun stampSkipFade")
        for (must in listOf("config.skipEligible", "pendingTransitionCount.get()", "if (pendingAndCommits.first != 0) return null", "skipFadeReady",
            "dA / 2", "dB / 2", "session.skipFadeFloorFrames")) assertTrue("tap must contain $must", tap.contains(must))
        assertFalse("the bare 20 ms floor is retired", tap.contains("PassageHost.FLOOR_MS"))
        // fold 2: the ledger is read under queueLock, in the same hold as the queue
        val locked = between(tap, "synchronized(queueLock) {", "}\n")
        assertTrue(locked.contains("pendingTransitionCount.get()") && locked.contains("queueManager.currentTrack()") && locked.contains("target()"))
        assertFalse("not read outside the lock", tap.replace(locked, "").contains("pendingTransitionCount.get()"))
        val take = between(b, "private fun takeTappedSkipFadeFrames", "fun skipNext()")
        for (must in listOf("t.targetUri != toUri", "t.epoch != cancellationEpoch.get()", "SessionPayload.FloatPayload")) assertTrue(take.contains(must))
        // fold 2: the stamp is read ONCE per cut (inside the enqueue), then read back by the caller under the same guard hold
        assertEquals(2, Regex("takeTappedSkipFadeFrames\\(").findAll(b).count())   // the definition and the one read
        val enq = between(b, "private fun enqueueImmediateCutUnderGuard(", "is SessionPayload.IntegerPayload ->")
        assertTrue(enq.contains("val skipFade = takeTappedSkipFadeFrames(buildResult.payload, incomingUriString)"))
        assertTrue(enq.contains("cutSkipFadeFrames = skipFade"))
        assertEquals("both float arms carry the one read value", 2, Regex("skipFadeFrames = skipFade,").findAll(enq).count())
        assertTrue(b.contains("command.toTrack.uriString,"))
        assertTrue(b.contains("skipFadeFrames = cutSkipFadeFrames"))
        assertTrue(b.contains("if (skipFadeFrames == 0L) setTrackOffsetFrames(0L)"))
    }

    /**
     * TA1 (what tested): The commit counter is wired end to end. (1) `PacedStreamingSession.drainCommits` is an `AtomicLong`;
     *   (2) Re-cast for the Rite of the Sounding Track G1-a (the commit's two holds merged into one): the bridge's commit
     *   callback bumps `session.drainCommits.incrementAndGet()` exactly ONCE, inside the one `synchronized(queueLock)` hold,
     *   BEFORE `queueCoordinator.commitDrainSwap(`; the same hold then holds, in this order, the stale fence
     *   `if (attemptEpoch != cancellationEpoch.get()) return@synchronized emptyList<QueueCommand>()` AHEAD of the pointer
     *   advance (RE-CAST 2026-11-05 for the G1 fold item (d): formerly the fence was pinned AFTER `commitDrainSwap(`), then
     *   `pendingTransitionCount.incrementAndGet()` and `audibleFromUnpushed = audibleFrom`, so the count moves with the
     *   commit on the void and abort paths too, a stale-epoch commit returns before it can advance the pointer, and no tap
     *   can land between a moved pointer and a raised ledger; (3) `skipFadeAtTap` reads `session.drainCommits.get()`
     *   inside its `synchronized(queueLock)` hold and returns it as the third member; (4) `TappedSkip` carries `commits`,
     *   `stampSkipFade` passes `decided.third`, `takeTappedSkipFadeFrames` sets `cutSkipCommits = t.commits` only after the
     *   payload test passes; (5) both float arms of the enqueue pass `skipCommitSeq = cutSkipCommits` into the T14 request;
     *   (6) the withdrawal gate in `performT14Rite` names `t14Pending.skipCommitSeq == drainCommits.get()` inside the
     *   `if (skipHost != null && skipSink != null ...)` condition, whose `else` is the unchanged flush.
     * TA2 (user-observable): Skipping to a track in the instant the player has itself crossed into it never fades out of audio
     *   that has already been played: the skip is the plain cut to the new track's first note. A skip pressed while the
     *   player was about to move on is not undone by that late move (the stale commit leaves the queue where the skip put it).
     * TA3 (semantics; STRUCTURE ONLY - the rite runs over a native sink): queue.T14 (a user cut begins the new track at its own
     *   first sample) and the G2 reach rule "a commit since the tap gives today's flush"; the carried value is executed in
     *   QueueEventBridgeSkipFadeTapTest. The Regent's 2026-11-05 ruling "Close it" (the count moves with the commit, abort
     *   path included), now held by one hold: Sounding Track G1-a (Logis P1-3), and the fold's stale-epoch fence ahead of
     *   the advance (a stale commit does not advance the pointer). Fails if the bump leaves the commit's lock
     *   hold or a second hold reappears between the pointer advance and the ledger, the gate loses the comparison,
     *   or the count is not carried to the request.
     */
    @Test
    fun `the commit counter is bumped with the commit, read with the tap, carried to the request and compared at the gate`() {
        val s = code(session)
        assertTrue(s.contains("val drainCommits = java.util.concurrent.atomic.AtomicLong()"))
        val gate = between(rite, "if (skipHost != null && skipSink != null", ") {")
        assertTrue("the gate compares the carried count", gate.contains("t14Pending.skipCommitSeq == drainCommits.get()"))
        assertEquals(1, Regex("""skipCommitSeq == drainCommits\.get\(\)""").findAll(s).count())

        val b = code(bridge)
        assertEquals("one bump, in the commit's one queueLock hold", 1, Regex("""drainCommits\.incrementAndGet\(\)""").findAll(b).count())
        val bump = idx(b, "session.drainCommits.incrementAndGet()")
        val lockAt = b.lastIndexOf("synchronized(queueLock) {", bump)
        val commit = idx(b, "queueCoordinator.commitDrainSwap(", bump)
        assertTrue("the bump is inside the commit's lock hold, before commitDrainSwap", lockAt >= 0 && lockAt < bump && bump < commit &&
            !b.substring(lockAt, bump).contains("}\n"))
        val fence = idx(b, "if (attemptEpoch != cancellationEpoch.get()) return@synchronized emptyList<QueueCommand>()", bump)
        val ledger = idx(b, "pendingTransitionCount.incrementAndGet()", commit)
        val flag = idx(b, "audibleFromUnpushed = audibleFrom", ledger)
        assertTrue("the bump, then the stale fence, then the pointer advance, then the ledger and the flag, in the one hold",
            bump < fence && fence < commit && commit < ledger && ledger < flag &&
                !b.substring(lockAt + 1, flag).contains("synchronized(queueLock)"))
        assertFalse("the retired second hold is gone", b.contains("val epoch = synchronized(queueLock) {"))

        val tap = between(b, "private fun skipFadeAtTap", "private fun stampSkipFade")
        val locked = between(tap, "synchronized(queueLock) {", "}\n")
        assertTrue(locked.contains("session.drainCommits.get()"))
        assertTrue(tap.contains("SkipDecision(sf, to!!.uriString, pendingAndCommits.second, beats)"))
        assertTrue(Regex("""private class TappedSkip\(\s*val frames: Long, val targetUri: String\?, val epoch: Int, val commits: Long, val beats: SkipBeatRead\?,?\s*\)""")
            .containsMatchIn(b))
        assertTrue(between(b, "private fun stampSkipFade", "private fun takeTappedSkipFadeFrames").contains("decided.commits"))
        val take = between(b, "private fun takeTappedSkipFadeFrames", "fun skipNext()")
        assertTrue(idx(take, "SessionPayload.DsdPcmFloatPayload") < idx(take, "cutSkipCommits = t.commits"))
        val enq = between(b, "private fun enqueueImmediateCutUnderGuard(", "is SessionPayload.IntegerPayload ->")
        assertEquals("both float arms carry the count", 2, Regex("""skipCommitSeq = cutSkipCommits,""").findAll(enq).count())
        assertTrue(rite.contains("flushOk = (sink as? NativeUsbByteSink)?.flushReservoir() ?: true"))
    }

    /**
     * TA1 (what tested): `skipFadeActive()` appears in GainController only as a constructor parameter default and in
     *   `pushNormalizationLocked` (`inPendingWindow() || skipFadeActive() || edgePending()`, Gliding Level G2), never inside `inPendingWindow`'s body; the
     *   session's `skipFadeActive` is a computed property over `passageHost?.skipActive` (not a stored `var`); the engine
     *   wires `skipFadeActive =` to the active PacedStreamingSession's property; the host is created for a skip-eligible
     *   config (`naturalEligible || passageCfg.skipEligible`) and the segment is ensured only under `skipEligible`.
     * TA2 (user-observable): The loudness of the new track after a skip fade is the new track's, and sessions with the fade
     *   off behave as before.
     * TA3 (semantics; STRUCTURE ONLY): lock item 6 ("derived, not latched ... does NOT fold into pendingBoundaries()"),
     *   the Quenched Cog rule, Antecessor (f); the routing behaviour is GainControllerSkipFadeRouteTest. Fails if the route
     *   is latched or folded into the pending window.
     */
    @Test
    fun `the gain route is derived from the session, wired once and kept out of the pending window`() {
        val g = code(gain)
        assertEquals(1, Regex("skipFadeActive\\(\\)").findAll(g).count())
        assertTrue(g.contains("inPendingWindow() || skipFadeActive() || edgePending() -> NormalizationWrite.UPDATE_PENDING"))
        val ipw = between(g, "private fun inPendingWindow()", "\n")
        assertFalse(ipw.contains("skipFadeActive"))
        val s = code(session)
        assertTrue("derived each chunk from the host", s.contains("var active = host.skipActive") && s.contains("skipFadeActive = active") &&
            s.contains("val ready = host.skipReady") && s.contains("skipFadeReady = ready"))
        assertTrue(s.contains("@Volatile internal var skipFadeActive"))
        assertFalse("PassageHost holds no @Volatile", code(source("engine/session/PassageHost.kt")).contains("@Volatile"))
        assertTrue(code(engine).contains("skipFadeActive = {"))
        assertTrue(s.contains("passageCfg.naturalEligible || passageCfg.skipEligible"))
        assertFalse("no allocation on the pacing thread: ensureSkipSegment is retired", s.contains("ensureSkipSegment"))
    }

    /**
     * TA1 (what tested): The route `skipFadeActive` stays true until the skip span has DEPLOYED, not merely been emitted:
     *   the per-chunk derivation starts from `host.skipActive`, and while that is false and `skipSpanEndFrames >= 0` it
     *   compares `framesEmitted - depthFrames` (depth = `pipelineDepthBytes()` over `bytesPerFrame`) with
     *   `skipSpanEndFrames` (`<` keeps it true; otherwise the marker is cleared to -1); the marker is armed at the load
     *   (`span.toLong()`), re-armed with each raw prefix chunk (`framesEmitted + host.mixSpanFrames`) and cleared on the
     *   session's disposal reset.
     * TA2 (user-observable): The new track keeps its own loudness setting applied across the whole fade, including the
     *   last moments of the mix that are still queued in the transport when the mixer has finished.
     * TA3 (semantics; STRUCTURE ONLY - the session loop needs a USB sink; the host-leaves-MIX half is
     *   PassageHostSkipTest): fold 2 item 2 "the deployed position is compared with the mix span's end, not with
     *   emission"; the Quenched Cog rule (derived per tick, never latched). Fails if the comparison reads emission only.
     */
    @Test
    fun `the gain route stays open until the skip span has deployed`() {
        val s = code(session)
        val derive = between(s, "var active = host.skipActive", "if (active != skipFadeActive) skipFadeActive = active")
        assertTrue(derive.contains("!active && skipSpanEndFrames >= 0L"))
        assertTrue(derive.contains("pipelineDepthBytes()"))
        assertTrue(derive.contains("framesEmitted - depthFrames < skipSpanEndFrames"))
        assertTrue(derive.contains("active = true"))
        assertTrue(derive.contains("else skipSpanEndFrames = -1L"))
        assertTrue(s.contains("skipSpanEndFrames = span.toLong()"))
        assertTrue(s.contains("skipSpanEndFrames = framesEmitted + host.mixSpanFrames"))
        assertTrue(s.contains("skipSpanEndFrames = -1L"))
    }

    /**
     * TA1 (what tested): The skip segment is allocated once per session, off the pacing thread: `allocateSkipSegment(`
     *   occurs in the session once, inside a `Thread({ ... }, "SkipSegmentAlloc")` lambda started under
     *   `!skipSegmentRequested` after `skipSegmentRequested = true` (so once), publishing into a `@Volatile`
     *   `skipSegmentAlloc` holder (a whole immutable `SkipSegment`, so a failed allocation leaves null and the host
     *   without a segment); the adoption `host.adoptSkipSegment(it, spec)` happens only while
     *   `host.skipSegmentBuffer == null` and `skipSegmentRequested`; `PassageHost` has no `ensureSkipSegment`, and its
     *   adoption is guarded (IDLE, not yet held, `segment.spec != spec` refused) and assigns the buffer last.
     * TA2 (user-observable): A session start never hitches while the fade buffer is reserved, and a skip in the first
     *   moments of a session is the plain cut; the buffer is not reserved again as the listener skips.
     * TA3 (semantics; STRUCTURE ONLY; the adoption's behaviour is PassageHostSkipTest): fold 2 item 3 "allocated
     *   once per session, off the pacing thread, fields assigned atomically, keyed on the whole spec". Fails if the
     *   allocation moves onto the pacing thread, repeats, or the adoption becomes unguarded.
     */
    @Test
    fun `the skip segment is allocated once off the pacing thread and adopted only when absent`() {
        val s = code(session)
        assertEquals(1, Regex("allocateSkipSegment\\(").findAll(s).count())
        val spawn = between(s, "!skipSegmentRequested) {", "if (host != null && skipSegmentRequested && host.skipSegmentBuffer == null)")
        assertTrue(spawn.contains("skipSegmentRequested = true"))
        assertTrue(spawn.contains("Thread({ skipSegmentAlloc = allocateSkipSegment(segSpec, segChunk) }, \"SkipSegmentAlloc\")"))
        assertTrue(spawn.contains("isDaemon = true"))
        assertTrue(s.contains("@Volatile private var skipSegmentAlloc: SkipSegment? = null"))
        assertTrue(s.contains("skipSegmentAlloc?.let { host.adoptSkipSegment(it, spec) }"))
        assertFalse(s.contains("ensureSkipSegment"))
        val h = code(source("engine/session/PassageHost.kt"))
        assertFalse(h.contains("fun ensureSkipSegment"))
        val adopt = between(h, "fun adoptSkipSegment(", "val skipFloorFrames")
        assertTrue(adopt.contains("state != PassageState.IDLE || skipSegment != null || segment.spec != spec"))
        assertTrue("the buffer is assigned last, after the companions", idx(adopt, "skipSpec = segment.spec") < idx(adopt, "skipSegment = segment.buffer"))
    }

    /**
     * TA1 (what tested): In `PlaybackService.onCreate` the slice from the persisted-length reads
     *   (`val persistedTransitionSeconds =`) to the engine feed carries NO `BuildConfig.DEBUG`, no `seeded*` name and
     *   none of the retired literals (`) 6` / `) 2` branches); the engine is fed the persisted values,
     *   `engine.setPassageSliders(persistedTransitionSeconds, persistedSkipSeconds)`, and `setPassageSliders(` is
     *   called exactly once in the service; the persisted reads are the store's `readTransitionSecondsOnce` /
     *   `readSkipSecondsOnce`.
     * TA2 (user-observable): A debug build no longer fades 6 s / 2 s on its own: with the sliders at their saved
     *   positions (Seamless where never touched) the lengths the listener chose are the lengths the Engine plays,
     *   and a debug build behaves as the shipped build does.
     * TA3 (semantics; STRUCTURE ONLY): fold 2 item 4 / the Regent's "Seed S = 2 s in debug" ruling, which retires with
     *   the sliders at G3 (build lock 2026-11-05: "Both debug seeds retire. The pin is inverted."); the Wide-only
     *   default of Seamless. Fails if a debug guard or a seeded value returns, or the engine is fed anything but the
     *   persisted reads.
     */
    @Test
    fun `the debug seeds are retired and the engine is fed the persisted lengths`() {
        val svc = code(source("service/PlaybackService.kt"))
        val seed = between(svc, "val persistedTransitionSeconds =", "engine.setPassageSliders(")
        assertFalse(seed.contains("BuildConfig.DEBUG"))
        assertFalse(seed.contains("seeded"))
        assertFalse(Regex("""\)\s*[62]\s*\n?\s*else""").containsMatchIn(seed))
        assertTrue(seed.contains("readTransitionSecondsOnce("))
        assertTrue(seed.contains("val persistedSkipSeconds ="))
        assertTrue(seed.contains("readSkipSecondsOnce("))
        assertFalse("no seeded name survives anywhere in the service", svc.contains("seededTransitionSeconds") || svc.contains("seededSkipSeconds"))
        assertTrue(svc.contains("engine.setPassageSliders(persistedTransitionSeconds, persistedSkipSeconds)"))
        assertEquals(1, Regex("""\bsetPassageSliders\(""").findAll(svc).count())
    }

    /**
     * TA1 (what tested): In the bridge, `tappedSkip` is an `AtomicReference` (not a `@Volatile var`); `takeTappedSkipFadeFrames`
     *   consumes it with `tappedSkip.getAndSet(null)` (a single read per call, before the URI and epoch comparison, so a
     *   refused read also consumes) and `stampSkipFade` writes it with `tappedSkip.set(`; `startQueuePlayback` clears it
     *   with `tappedSkip.set(null)` as the first statement before the recovery-state reset (`setRecoveryBookmark(null)`).
     * TA2 (user-observable): Starting a fresh queue never inherits a half-made skip fade from the previous queue: its first
     *   track change is the plain cut.
     * TA3 (semantics; STRUCTURE ONLY - `startQueuePlayback` needs the whole bridge; the consume-once behaviour is
     *   QueueEventBridgeSkipFadeTapTest): Logis P1-1. Fails if the clear is removed, moved behind the recovery reset, or
     *   the take reverts to a plain read.
     */
    @Test
    fun `the stamp is consumed on read and cleared by a fresh queue start`() {
        val b = code(bridge)
        assertTrue(b.contains("val tappedSkip = java.util.concurrent.atomic.AtomicReference<TappedSkip?>(null)"))
        val take = between(b, "private fun takeTappedSkipFadeFrames", "fun skipNext()")
        assertTrue(take.contains("tappedSkip.getAndSet(null)"))
        assertEquals(1, Regex("tappedSkip\\.getAndSet\\(null\\)").findAll(b).count())
        assertTrue(idx(take, "tappedSkip.getAndSet(null)") < idx(take, "t.targetUri != toUri"))
        assertTrue(between(b, "private fun stampSkipFade", "private fun takeTappedSkipFadeFrames").contains("tappedSkip.set(TappedSkip("))
        val start = between(b, "fun startQueuePlayback(", "setRecoveryBookmark(null)")
        assertTrue(start.contains("tappedSkip.set(null)"))
    }
}
