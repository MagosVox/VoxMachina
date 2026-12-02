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

import com.voxmachinaaudio.player.engine.session.GlidingSeam
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

/**
 * Rite of the Heard Level (§7, and §12's G2 lock): every track change
 * brings the DAC's hardware volume to the level of the track now heard, by one hook, `QueueEventBridge.onHardwareRgBoundary`.
 * Since G2 the hook carries no level: the dispatch reads the HEARD level itself (`engine.heardNormalizationGainDbForHvc`).
 *
 * THIS FILE proves the bridge's PLACEMENT (L2, L3''): the real `handleBoundaryEvent` -> `applyBoundaryTransition` invokes the
 * hook once per boundary, stacked or not, and once on the generation-stale discard; the T14 cut's call sits in source after
 * the seed. The value the dispatch then reads (the heard level inside and outside a window, the stacked swap, the T14 seed,
 * the Errant's hand-figure) is proven by the chain in `HeardLevelWindowTest`, which runs the same real boundary into a real
 * engine and a real `GainController` whose window follows the bridge's own count.
 *
 * RIG: the Unsafe bridge shell of [ModulatedTrackRepublishTest] (shared as `wireHeardLevelBoundary`), a REAL
 * [PlaybackQueueCoordinator] for the generation guard, and a hook that COUNTS its invocations. The REAL `handleBoundaryEvent`
 * runs each boundary, so the count is decremented by production code.
 * DECLARED LIMIT: the T14 cut's post-ack sequence lives inside the nested commit coroutine behind the pacing thread's ack
 * (harness-infeasible, as [ModulatedTrackRepublishTest] and [ImmediateCutWithheldCutTest] document); its call is pinned as
 * text, in order, in the last test. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class HeardLevelBoundaryTest {

    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { it.isAccessible = true; it.get(null) as Unsafe }

    private class Rig(val bridge: QueueEventBridge, val coordinator: PlaybackQueueCoordinator) {
        var invoked = 0
    }

    private fun rig(): Rig {
        val coordinator = PlaybackQueueCoordinator(QueueManager(listOf(heardLevelTrack("a"), heardLevelTrack("b"), heardLevelTrack("c"))))
        val b = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        wireHeardLevelBoundary(b, coordinator)
        val r = Rig(b, coordinator)
        b.onHardwareRgBoundary = { r.invoked++ }
        return r
    }

    private fun commit(
        r: Rig,
        to: String,
        generation: Long = r.coordinator.currentGeneration.get(),
        displayCommands: List<QueueCommand> = emptyList(),
    ) = commitHeardLevelTransition(r.bridge, r.coordinator, to, generation, displayCommands)

    private fun boundary(r: Rig) = r.bridge.handleBoundaryEvent(r.bridge.cancellationEpoch.get())

    /**
     * TA1 (what tested): One commit A -> B, then B's audible boundary through the REAL `handleBoundaryEvent` ->
     *   `applyBoundaryTransition`. The hook is invoked exactly once and the ledger is at 0 afterwards. Branch reached: the
     *   applied boundary with nothing stacked. It counts the invocation only; the value the dispatch reads is the chain's.
     * TA2 (user-observable): Proves only that a natural track change asks the DAC for a level at all: without it the next track
     *   plays at the outgoing track's hardware level until a volume press. Which level arrives is proven in `HeardLevelWindowTest`.
     * TA3 (semantics): Preserves campaign L2 (every track change invokes the one hook) and L3'' (every boundary publication is
     *   followed by a dispatch).
     */
    @Test
    fun `the last pending boundary invokes the hook once`() {
        val r = rig()
        commit(r, "b")
        boundary(r)
        assertEquals(1, r.invoked)
        assertEquals(0, r.bridge.pendingTransitionCount.get())
    }

    /**
     * TA1 (what tested): Stacked: A -> B and B -> C both committed before B is heard. B's boundary invokes the hook once (the
     *   count still 1 behind it), C's boundary once more. Since G2 the stacked boundary carries no value: the hook takes no
     *   argument, and the stacked conditional that chose a capture is gone. Branches reached: the applied boundary's stacked
     *   case, then its last case.
     * TA2 (user-observable): Proves only that each of two short back-to-back tracks asks the DAC for a level when it starts
     *   to sound. That the first plays at its own level, at the listener's current setpoint, is the chain's stacked test.
     * TA3 (semantics): Preserves L2 under the G2 lock's retirement (F-HL-3): one invocation per boundary, no level argument.
     */
    @Test
    fun `a stacked pair invokes the hook once per boundary`() {
        val r = rig()
        commit(r, "b")
        commit(r, "c")
        boundary(r)
        assertEquals(1, r.invoked)
        boundary(r)
        assertEquals(2, r.invoked)
    }

    /**
     * TA1 (what tested): One commit A -> B whose display commands hold one command that THROWS: [QueueCommand.EndHold], whose
     *   execution reads the bridge's `getActiveDsdPcmPipeline`, wired here to throw a marker exception (a display command the
     *   bare rig can make throw without touching the boundary's earlier steps). The REAL `handleBoundaryEvent` ->
     *   `applyBoundaryTransition` runs: the marker propagates out of the boundary (as before the cure), the hook is invoked
     *   exactly once, and the ledger is at 0. Branch reached: the `finally` around the display-command loop.
     * TA2 (user-observable): Proves that a failure in the boundary's display work (art, badge, snapshot) can no longer leave the
     *   DAC at the outgoing track's hardware level for the whole next track.
     * TA3 (semantics): Preserves L2 and L3'' under a throwing display command (Veritas cure round: Scrutator P2-1, Logis P2-3);
     *   the hook is isolated as at the T14 cut.
     */
    @Test
    fun `a throwing display command still invokes the hook once`() {
        val r = rig()
        QueueEventBridge::class.java.getDeclaredField("getActiveDsdPcmPipeline").let {
            it.isAccessible = true
            it.set(r.bridge, { throw DisplayCommandThrew() })
        }
        commit(r, "b", displayCommands = listOf(QueueCommand.EndHold))
        var thrown: Throwable? = null
        try {
            boundary(r)
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue("the display command's throw still propagates", thrown is DisplayCommandThrew)
        assertEquals(1, r.invoked)
        assertEquals(0, r.bridge.pendingTransitionCount.get())
    }

    private class DisplayCommandThrew : RuntimeException("display command threw")

    /**
     * TA1 (what tested): A commit whose generation is stale at its boundary (a navigation moved the generation after the
     *   commit) takes the REAL discard arm of `handleBoundaryEvent`: no display phase, and the hook is invoked exactly once.
     *   Branch reached: the §SC24 generation-stale discard.
     * TA2 (user-observable): Proves that the discard arm, where the new track is audible and nothing else dispatches, asks the
     *   DAC for a level; the value is the chain's subject.
     * TA3 (semantics): Preserves campaign L2 (every track change invokes the hook, the discard included) and L3''.
     */
    @Test
    fun `a generation-stale boundary invokes the hook once`() {
        val r = rig()
        commit(r, "b", generation = r.coordinator.currentGeneration.get() - 1)
        boundary(r)
        assertEquals(1, r.invoked)
    }

    /**
     * TA1 (what tested): The T14 cut's post-ack sequence, read as SOURCE TEXT (declared limit above), comments and whitespace
     *   removed so formatting cannot hide a call: between the `onDrainSwapSourceAdvanced` seed and the
     *   `onTemperedBoundaryReached` publish there is EXACTLY ONE mention of `onHardwareRgBoundary`, and it is the guarded,
     *   argument-free form `runCatching { onHardwareRgBoundary?.invoke() }`; that publish precedes the track-offset bookkeeping.
     *   Gliding Level G3 (TA3 re-evaluation): the search is anchored on the post-ack block; the seed pair sits inside the `if (skipFadeFrames == 0L)`
     *   block (a skip seeds in the rite via `seedAtCut`), and the resync is asserted OUTSIDE that block, so a skip still resyncs the DAC once.
     * TA2 (user-observable): Proves the PLACEMENT and ORDER of the call in the source, nothing more: it follows the seed
     *   (which writes the new track's credited level with its own dispatch suppressed), is isolated by `runCatching`, and
     *   precedes the steps a throw must not skip. It does NOT prove the call executes at a skip; the value the dispatch reads
     *   after that seed (with the ledger at 0, I-HL2-3) is proven by `HeardLevelWindowTest`'s T14 chain test.
     * TA3 (semantics): Preserves campaign L2 (the T14 invoke follows the seed and is isolated as its neighbour
     *   `onTemperedBoundaryReached` is), the G2 lock's no-argument hook (F-HL-3), and queue charter T14.
     */
    @Test
    fun `the T14 cut invokes the hook after the seed, isolated`() {
        val raw = listOf(
            java.io.File("src/main/java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt"),
            java.io.File("app/src/main/java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt"),
        ).first { it.isFile }.readText()
        // Line comments removed, then every whitespace: the check reads code, whatever its layout.
        val code = raw.lines().joinToString("") { it.substringBefore("//") }.replace(Regex("\\s+"), "")
        // Gliding Level G3 (TA3 re-evaluation, lock G3 step 1): the seed text now occurs TWICE in the T14 cut, in the rite's `seedAtCut` closure and in the
        // post-ack copy the bridge withholds on the skip route. The first match is therefore no longer the post-ack one: the search is ANCHORED on the post-ack
        // block (`val currentGenNow = ...`), the seed pair must sit inside the `if (skipFadeFrames == 0L) {` block (the offset reset's own predicate), and the
        // resync must stay outside that block, once, so a skip (whose seed ran in the rite) still resyncs the DAC after the ack.
        fun strip(s: String) = s.replace(Regex("\\s+"), "")
        val ack = code.indexOf(strip(GlidingSeam.Tokens.POST_ACK_START))
        assertTrue("the post-ack block is where this pin anchors", ack >= 0)
        val seed = code.indexOf(strip(GlidingSeam.Tokens.ADVANCED), ack)
        assertTrue("the T14 seed's post-ack copy is where the rite placed its hook", seed >= 0)
        val guard = code.lastIndexOf(strip(GlidingSeam.Tokens.WITHHOLD_GUARD) + "{", seed)
        assertTrue("the post-ack seed sits inside the withheld block (the skip route's seed ran in the rite)", guard > ack)
        val guardOpen = code.indexOf('{', guard)
        val guardClose = GlidingSeam.closeOf(code, guardOpen)
        assertTrue("the seed is inside the guard", seed in guardOpen..guardClose)
        assertTrue("the cleared hook is inside it too", code.indexOf(strip(GlidingSeam.Tokens.CLEARED), guardOpen) in guardOpen..guardClose)
        val tempered = code.indexOf("runCatching{onTemperedBoundaryReached?.invoke(temperedAtCut)}", guardClose)
        assertTrue("the tempered publish follows the guarded seed", tempered > guardClose)
        // String literals (the failure log's text names the hook) are not calls.
        val between = code.substring(guardClose, tempered).replace(Regex("\"[^\"]*\""), "")
        assertEquals("exactly one mention of the hook between the guarded seed and the tempered publish", 1,
            Regex("onHardwareRgBoundary").findAll(between).count())
        assertTrue("and it is the guarded invoke with no argument, outside the withheld block", between.contains("runCatching{onHardwareRgBoundary?.invoke()}"))
        val offset = code.indexOf("if(skipFadeFrames==0L)setTrackOffsetFrames(0L)", tempered)
        assertTrue("the tempered publish precedes the offset bookkeeping", offset > tempered)
    }

    /**
     * TA1 (what tested): I-HL2-3's precondition as SOURCE TEXT (KDoc lines, line comments and whitespace removed), closed-world:
     *   - the coordinator builds `QueueCommand.ImmediateCutSwap(` exactly three times, in `emitImmediateCut`, `handleSkipNext`
     *     and `handleSkipPrevious`, and no other main source file builds one;
     *   - `emitImmediateCut` is called exactly three times: in `handlePlayQueue` inside `if(continuous){`, in `handleJumpTo`, and
     *     in `handleRemoveTrack` inside `if(cutOver){` with `cutOver = continuous && _sessionActive`; `handleJumpTo` is reached
     *     only from `QueueEvent.JumpTo` and `handleWithdrawnCommitBoundary`, and each other cutting handler only from its own
     *     event (`handleRemoveTrack` also from `handleRemoveTrackByEntryId`);
     *   - no other main source file raises a cut-capable queue event;
     *   - each bridge dispatch of a cut-capable event exists once and is preceded on its route by `cancelSpeculation()`:
     *     `skipNext`, `skipPrevious` and `jumpToQueueIndex` within their bodies; `startQueuePlayback` and `removeCurrentOrEdit`
     *     on their `continuous` branch only, which is the only branch that can emit a cut (the other dispatch carries
     *     `continuous = false`); the commit-window removal's act immediately before its `WithdrawnCommitBoundary`.
     * TA2 (user-observable): Proves only that every route to a skip-style cut zeroes the transition ledger first, so the cut's
     *   seed refreshes the heard state and the DAC is set to the new track's level. The value is proven in `HeardLevelWindowTest`.
     * TA3 (semantics): I-HL2-3's precondition (Veritas cure round: Logis P2-1). A pin reads text; it does not run the routes.
     */
    @Test
    fun `every immediate-cut route cancels speculation before the cut is emitted`() {
        val coordinator = mainCode("PlaybackQueueCoordinator.kt")
        val bridge = mainCode("QueueEventBridge.kt")

        // The coordinator: three ImmediateCutSwap builders, in three known functions.
        assertEquals(3, count(coordinator, "QueueCommand.ImmediateCutSwap("))
        for (f in listOf("privatefunemitImmediateCut(", "privatefunhandleSkipNext()", "privatefunhandleSkipPrevious(")) {
            assertEquals("one cut in $f", 1, count(body(coordinator, f), "QueueCommand.ImmediateCutSwap("))
        }
        assertEquals("the declaration and three calls", 4, count(coordinator, "emitImmediateCut("))
        val play = body(coordinator, "privatefunhandlePlayQueue(")
        assertEquals(1, count(play, "emitImmediateCut("))
        assertTrue("PlayQueue cuts only when continuous", play.indexOf("emitImmediateCut(") > play.indexOf("if(continuous){"))
        assertEquals(1, count(body(coordinator, "privatefunhandleJumpTo("), "emitImmediateCut("))
        val remove = body(coordinator, "privatefunhandleRemoveTrack(")
        assertEquals(1, count(remove, "emitImmediateCut("))
        assertTrue(remove.contains("valcutOver=continuous&&_sessionActive"))
        assertTrue("RemoveTrack cuts only when cutOver", remove.indexOf("emitImmediateCut(") > remove.indexOf("if(cutOver){"))
        // Each cutting handler is reached only from its own event (handleRemoveTrack also via the by-id removal).
        assertEquals("the declaration and two callers", 3, count(coordinator, "handleJumpTo("))
        assertEquals(2, count(coordinator, "handleSkipNext("))
        assertTrue(coordinator.contains("isQueueEvent.SkipNext->handleSkipNext()"))
        assertEquals(2, count(coordinator, "handleSkipPrevious("))
        assertTrue(coordinator.contains("isQueueEvent.SkipPrevious->handleSkipPrevious("))
        assertEquals(2, count(coordinator, "handlePlayQueue("))
        assertTrue(coordinator.contains("isQueueEvent.PlayQueue->handlePlayQueue(event)"))
        assertEquals(3, count(coordinator, "handleRemoveTrack("))
        assertTrue(coordinator.contains("isQueueEvent.RemoveTrack->handleRemoveTrack("))
        assertTrue(body(coordinator, "privatefunhandleRemoveTrackByEntryId(").contains("handleRemoveTrack("))
        assertTrue(coordinator.contains("isQueueEvent.JumpTo->handleJumpTo("))
        assertTrue(body(coordinator, "privatefunhandleWithdrawnCommitBoundary(").contains("handleJumpTo("))

        // No other main source file builds a cut or raises a cut-capable event.
        val events = Regex("QueueEvent\\.(SkipNext|SkipPrevious|JumpTo|PlayQueue|RemoveTrack|RemoveTrackByEntryId|WithdrawnCommitBoundary)\\b")
        val owners = setOf("QueueEventBridge.kt", "PlaybackQueueCoordinator.kt", "QueueEvent.kt")
        mainRoot().walkTopDown().filter { it.isFile && it.extension == "kt" && it.name !in owners }.forEach { f ->
            val c = stripped(f.readText())
            // The declaration (`dataclassImmediateCutSwap(` in QueueCommand.kt) is not a build.
            assertTrue("${f.name} builds an ImmediateCutSwap", !Regex("(?<!class)ImmediateCutSwap\\(").containsMatchIn(c))
            assertTrue("${f.name} raises a cut-capable queue event", !events.containsMatchIn(c))
        }

        // The bridge: each cut-capable dispatch exists once, with the cancel ahead of it on its route.
        cancelBefore(bridge, "funskipNext(){", "dispatchQueueEvent(QueueEvent.SkipNext)")
        cancelBefore(bridge, "funskipPrevious(", "dispatchQueueEvent(QueueEvent.SkipPrevious(elapsedMs))")
        cancelBefore(bridge, "funjumpToQueueIndex(", "dispatchQueueEvent(QueueEvent.JumpTo(rawIndex,pointerReturned))")
        cancelBefore(
            bridge, "funstartQueuePlayback(", "dispatchQueueEvent(QueueEvent.PlayQueue(tracks,startIndex,continuous,",
            from = "if(continuous){soundingAtTap=",
        )
        cancelBefore(
            bridge, "privatefunremoveCurrentOrEdit(", "dispatchQueueEvent(eventFor(true))",
            from = "dispatchQueueEvent(eventFor(false))return}",
        )
        assertEquals(1, count(bridge, "eventFor(false)"))
        assertEquals(1, count(bridge, "dispatchQueueEvent(QueueEvent.WithdrawnCommitBoundary("))
        assertTrue(bridge.contains("cancelSpeculation()dispatchQueueEvent(QueueEvent.WithdrawnCommitBoundary("))
    }

    /** In [fn]'s body, [dispatch] occurs once in the whole file, and a `cancelSpeculation()` lies after [from] and before it. */
    private fun cancelBefore(code: String, fn: String, dispatch: String, from: String = fn) {
        assertEquals("one dispatch: $dispatch", 1, count(code, dispatch))
        val b = body(code, fn)
        val d = b.indexOf(dispatch)
        val f = b.indexOf(from)
        assertTrue("$fn: $from precedes $dispatch", f in 0 until d)
        val c = b.indexOf("cancelSpeculation()", f)
        assertTrue("$fn: cancelSpeculation() precedes $dispatch", c in 0 until d)
    }

    /** From [header] to the next function declaration (code is whitespace-stripped). */
    private fun body(code: String, header: String): String {
        val a = code.indexOf(header)
        assertTrue("missing: $header", a >= 0)
        val end = Regex("(private|internal)?fun[A-Za-z]+\\(").find(code, a + header.length)?.range?.first ?: code.length
        return code.substring(a, end)
    }

    private fun count(code: String, s: String) = Regex(Regex.escape(s)).findAll(code).count()

    private fun mainRoot(): java.io.File =
        listOf(java.io.File("src/main/java"), java.io.File("app/src/main/java")).first { it.isDirectory }

    private fun mainCode(name: String): String =
        stripped(java.io.File(mainRoot(), "com/voxmachinaaudio/player/engine/queue/$name").readText())

    /** Code only: KDoc / block-comment lines and line comments removed, then every whitespace (as `HeardLevelWindowTest`). */
    private fun stripped(text: String): String = text.lines()
        .filterNot { it.trimStart().let { t -> t.startsWith("*") || t.startsWith("/*") } }
        .joinToString("") { it.substringBefore("//") }
        .replace(Regex("\\s+"), "")
}
