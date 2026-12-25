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

import com.voxmachinaaudio.player.common.PassageLaw
import com.voxmachinaaudio.player.common.PassageMix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Gliding Level, G2: the placement's text pins (`QueueEventBridge.placeBody`, a local lambda the JVM cannot call) and the two
 * declared deviations of the Fabricator's green. DECLARED LIMIT (TA3 for every test here): a pin reads text; it proves presence and order, not
 * behaviour. The behaviour each pin gates is proven in [GlidingLevelHeardLawTest] (the law and the move's return) and [GlidingLevelEdgeQueueTest]
 * (the queue). Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class GlidingLevelPlacementPinTest {

    private fun bridge(): String {
        val rel = "engine/queue/QueueEventBridge.kt"
        val f = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, "app/src/main/java/com/voxmachinaaudio/player/$rel"), File(it, "src/main/java/com/voxmachinaaudio/player/$rel")) }
            .first { it.isFile }
        return f.readText().replace("\r\n", "\n")
    }

    private fun code(s: String): String = s.lines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
        .joinToString("\n") { it.substringBefore("//") }

    /** The placement's arm block: from `val span = armHost.armMix(` to the `finally` that follows. */
    private fun armBlock(): String {
        val raw = bridge()
        val a = raw.indexOf("val span = armHost.armMix(levelA, levelB)")
        assertTrue("arm anchor", a >= 0)
        val b = raw.indexOf("} finally {", a)
        assertTrue(b > a)
        return code(raw.substring(a, b))
    }

    private fun count(s: String, t: String) = s.windowed(t.length).count { it == t }

    /**
     * TA1 (what tested): In the arm block the edge is queued once, by `session.appendPassageEdge(edgeFrames)`, inside `if (law.gA != law.gB) {`
     *   (a pair of equal levels, which is what a DVC-off DIGITAL sink or DISABLED reads, queues nothing), and that guard follows
     *   `session.markPassageMix(cutFrames, span)`.
     * TA2 (user-observable): Two tracks at the same level, or a sink with no normalization, never schedule or hold a level change.
     * TA3 (semantics; STRUCTURE ONLY): The lock's "Every crossfade with gA != gB ... DIGITAL with DVC off enters nothing" and I1. Fails if the
     *   append moves outside the guard or is duplicated.
     */
    @Test
    fun `the edge is queued once and only for unequal levels`() {
        val blk = armBlock()
        assertEquals(1, count(blk, "session.appendPassageEdge("))
        val mark = blk.indexOf("session.markPassageMix(cutFrames, span)")
        val guard = blk.indexOf("if (law.gA != law.gB) {")
        val append = blk.indexOf("session.appendPassageEdge(")
        assertTrue(mark in 0 until guard && guard < append)
        // Gliding Level G4: the entry also carries the outgoing snapshot and the `moved` mirror (the edge lies past the cut), which the skip's HARDWARE cap reads.
        val args = GlidingSeam.callArgs(blk, "session.appendPassageEdge(")
        assertEquals(listOf("edgeFrames", "outgoingSnapshot", "moved = edgeFrames > cutFrames"), args)
    }

    /**
     * TA1 (what tested): The law follows the move's RETURN, never the request. In the arm block, `armHost.holdWireThroughFade()` appears exactly
     *   once, only after `session.moveNewestPendingNormalization(span.toLong()) == span.toLong()` (an `else if` on the return), inside the
     *   `law.gA > law.gB` (into a quieter track) branch and the `getPassageNormalizationOnWire()` test; a louder or equal pair makes no move.
     * TA2 (user-observable): If the native side could not place the level change at the crossfade's end, the crossfade plays today's level law
     *   instead of a glide that the wire would contradict.
     * TA3 (semantics; STRUCTURE ONLY): G2 step 3 "The law follows the move's return; on -1 the mix uses today's law" and G1 step 1 "The float law
     *   follows that return, never the request". Fails if the hold is unconditional or conditioned on the request.
     */
    @Test
    fun `the wire is held only when the move returned the span`() {
        val blk = armBlock()
        // Gliding Level G4 (TA3 re-evaluated, not weakened): a second hold exists, the DAC's, in the not-on-wire branch behind `outgoingSnapshot != null`
        // (pinned in the next test); THIS test still gates the native hold: exactly one, and only on the move's return.
        assertEquals(2, count(blk, "armHost.holdWireThroughFade()"))
        assertEquals(1, count(blk, "session.moveNewestPendingNormalization("))
        val quieter = blk.indexOf("if (law.gA > law.gB) {")
        val onWire = blk.indexOf("getPassageNormalizationOnWire()")
        val move = blk.indexOf("session.moveNewestPendingNormalization(span.toLong()) == span.toLong()")
        val hold = blk.indexOf("armHost.holdWireThroughFade()", move)
        assertTrue("quieter branch, then the on-wire test, then the move compared with its return, then the hold",
            quieter in 0 until onWire && onWire < move && move < hold)
        assertTrue("the hold is the body of the return test", blk.substring(move, hold).substringAfter("{").trim().isEmpty())
    }

    /**
     * TA1 (what tested): DECLARED DEVIATION 1, a -1 move under DIGITAL leaves the edge at W. `edgeFrames` starts at `cutFrames` (W); it becomes
     *   `cutFrames + span` (W + R) in exactly two places: the not-on-wire branch (HARDWARE's queued edge) and the branch whose move returned the
     *   span. A move that returned -1 reaches neither, so the queued edge is W, the wire's real edge (the factor stays B's from the cut under
     *   today's law).
     * TA2 (user-observable): When a crossfade cannot be placed at its end, the level change still happens exactly where the wire makes it
     *   (the start), and any hold keyed on the edge ends there, so nothing is held for a change that already happened.
     * TA3 (semantics; STRUCTURE ONLY): The lock's G2 step 3 "on -1 the mix uses today's law" with I8 (a hold never outlives the change it waits
     *   for). Fails if the edge is set to W + R without the move having returned R.
     */
    @Test
    fun `a minus 1 move leaves the edge at W`() {
        val blk = armBlock()
        assertEquals(1, count(blk, "var edgeFrames = cutFrames"))
        assertEquals(2, count(blk, "edgeFrames = cutFrames + span"))
        val notOnWire = blk.indexOf("if (!getPassageNormalizationOnWire()) {")
        val first = blk.indexOf("edgeFrames = cutFrames + span")
        val move = blk.indexOf("} else if (session.moveNewestPendingNormalization(")
        val second = blk.indexOf("edgeFrames = cutFrames + span", first + 1)
        assertTrue(notOnWire < first && first < move && move < second)
        assertTrue("nothing follows the second assignment's branch before the append except closing braces",
            !blk.substring(second + 1, blk.indexOf("session.appendPassageEdge(")).contains("edgeFrames ="))
    }

    /**
     * TA1 (what tested): [G4 re-evaluation: the G2 deviation "not held under HARDWARE" is discharged by G4; the branch now holds once, behind the snapshot.]
     *   The not-on-wire branch (HARDWARE, or DIGITAL with DVC off) contains exactly one `holdWireThroughFade`, behind `outgoingSnapshot != null`; and the law as armed, `PassageLaw.of(1.0, 0.5)`, is not held, with wire = gB = 0.5, gFrom = gB
     *   and every scale exactly 1 in the mix (today's law). Only `withWireHeld()` (the hold) changes it to wire = U = 1.0, gFrom = gA = 1.0.
     * TA2 (user-observable): With the DAC's own volume the outgoing track still drops at the crossfade's start as today; the glide for that
     *   sink is built by the next gate (G4), not half-built here.
     * TA3 (semantics): Preserves the Fabricator's declared deviation and the lock's G4 "the hold" being G4's. Fails if G2 holds the wire under a
     *   sink whose DAC step it does not yet own.
     */
    @Test
    fun `under HARDWARE the quieter law is held only with the outgoing snapshot`() {
        val blk = armBlock()
        val branch = blk.substring(blk.indexOf("if (!getPassageNormalizationOnWire()) {"), blk.indexOf("} else if (session.moveNewestPendingNormalization("))
        // Gliding Level G4 (TA3 re-evaluated: the premise "the hold is G4's" is now discharged): the not-on-wire branch holds the wire at U, once, and
        // only when a snapshot exists (exactly under HARDWARE; DIGITAL with DVC off carries none and stays today's law).
        assertEquals(1, count(branch, "holdWireThroughFade"))
        assertTrue(branch.contains("if (outgoingSnapshot != null) armHost.holdWireThroughFade()"))
        val law = PassageLaw.of(1.0f, 0.5f)
        assertFalse(law.held)
        assertEquals(0.5f, law.wire, 0f)
        assertEquals(0.5f, law.gFrom, 0f)
        val a = FloatArray(16) { 0.3f + 0.01f * it }
        val b = FloatArray(16) { -0.2f + 0.01f * it }
        val out = FloatArray(16)
        PassageMix.mix(a, 0, b, 0, out, 0, 8, 2, 0, 8, law)
        val unity = FloatArray(16)
        PassageMix.mix(a, 0, b, 0, unity, 0, 8, 2, 0, 8, PassageLaw.UNITY)
        for (i in 0 until 16) assertEquals("sample $i is today's", unity[i], out[i], 0f)
        val held = law.withWireHeld()
        assertTrue(held.held)
        assertEquals(1.0f, held.wire, 0f)
        assertEquals(1.0f, held.gFrom, 0f)
    }

    private fun source(rel: String): String {
        val f = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, "app/src/main/java/com/voxmachinaaudio/player/$rel"), File(it, "src/main/java/com/voxmachinaaudio/player/$rel")) }
            .first { it.isFile }
        return f.readText().replace("\r\n", "\n")
    }

    /** Code with comments stripped and every whitespace run collapsed to one space. */
    private fun flat(s: String): String = code(s).replace(Regex("\\s+"), " ")

    /**
     * TA1 (what tested): `PlaybackEngine.kt` hands the controller the session's published edge pair: its `GainController(...)` construction
     *   contains `edgePending = { (activeSession as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession)?.passageEdges?.published?.pending == true }`,
     *   once, and the constructor default of `edgePending` in GainController stays `{ false }` (so the engine's line is the only wiring).
     * TA2 (user-observable): A loudness change that arrives during a crossfade into a quieter track really reaches the next track at the crossfade's
     *   end in the shipped app, not just in a unit rig: the predicate is connected to the live session.
     * TA3 (semantics; STRUCTURE ONLY): G2 step 4 "The routing predicate gains `edgePending`", wired as `skipFadeActive` is. Both defaults are `{ false }`,
     *   so an unwired build would pass every behavioural test; this pin fails on it. Fails if the engine does not wire the pair, wires another field,
     *   or compares anything but `pending == true`.
     */
    @Test
    fun `the engine wires edgePending to the session's published pair`() {
        val engine = flat(source("engine/PlaybackEngine.kt"))
        val want = "edgePending = { (activeSession as? com.voxmachinaaudio.player.engine.session.PacedStreamingSession)?.passageEdges?.published?.pending == true }"
        assertEquals("wired exactly once in the engine", 1, count(engine, want))
        val gain = flat(source("engine/gain/GainController.kt"))
        assertTrue("the controller's default stays false", gain.contains("private val edgePending: () -> Boolean = { false },"))
    }

    /**
     * TA1 (what tested): `PlaybackEngine.kt` hands the bridge the sink fact the placement reads: `getPassageNormalizationOnWire = { gainController.normalizationOnWire() }`
     *   appears once in the bridge's construction, beside `getPassageLevelLinear = { passageLevelLinear() }`, and the bridge's default stays `{ false }`.
     * TA2 (user-observable): A crossfade into a quieter track under the software volume moves its level change to the crossfade's end in the shipped
     *   app; an unwired build would silently keep today's step at the start.
     * TA3 (semantics; STRUCTURE ONLY): G2 step 3 "(DVC on, gA > gB ...) placeBoundary moves B's entry". The default `{ false }` makes an unwired build take the
     *   not-on-wire branch, which every behavioural test also accepts; this pin fails on it. Fails if the engine does not pass the controller's own predicate.
     */
    @Test
    fun `the engine wires the on-wire sink fact to the bridge`() {
        val engine = flat(source("engine/PlaybackEngine.kt"))
        val level = "getPassageLevelLinear = { passageLevelLinear() },"
        val wire = "getPassageNormalizationOnWire = { gainController.normalizationOnWire() },"
        assertEquals(1, count(engine, wire))
        assertTrue("beside the level read", engine.indexOf(level) in 0 until engine.indexOf(wire))
        val bridge = flat(bridge())
        assertTrue(bridge.contains("private val getPassageNormalizationOnWire: () -> Boolean = { false },"))
    }

    /**
     * TA1 (what tested): Admission caps every fade at half of each track: `fadeFramesBound` in PassageHost.kt returns -1 for an unknown duration and
     *   otherwise `min(config.transitionSeconds.toLong() * config.outputRateHz, min(dA / 2, dB / 2))`, and both `wantsEngagement` and `engage` take their
     *   fade from it (`val fade = fadeFramesBound(config)`, twice).
     * TA2 (user-observable): A crossfade never reaches past the middle of either track, so the next crossfade can only be placed after the earlier one's
     *   mix is written and its level change has been placed.
     * TA3 (semantics; STRUCTURE ONLY): The lock's "Admission caps each fade at half of its track (PassageHost.kt:256-264, :290-293), so W1 + R1 <= W2" and
     *   "The last row is unreachable under admission" (a stage behind a moved entry). Fails if the half-track cap is dropped or a caller bypasses the bound.
     */
    @Test
    fun `admission caps every fade at half of each track`() {
        val host = flat(source("engine/session/PassageHost.kt"))
        val fn = host.substring(host.indexOf("private fun fadeFramesBound(config: PassageConfig): Long {"))
        val body = fn.substring(0, fn.indexOf("private fun minFrames(").takeIf { it > 0 } ?: fn.length.coerceAtMost(600))
        assertTrue(body.contains("val dA = config.outgoingDurationFrames ?: return -1L"))
        assertTrue(body.contains("val dB = config.nextDurationFrames ?: return -1L"))
        assertTrue(body.contains("return min(config.transitionSeconds.toLong() * config.outputRateHz, min(dA / 2, dB / 2))"))
        assertEquals("both admission sites use the bound", 2, count(host, "val fade = fadeFramesBound(config)"))
    }
}
