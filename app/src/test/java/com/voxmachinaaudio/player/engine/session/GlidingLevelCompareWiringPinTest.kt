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
 * Rite of the Gliding Level, G2 Proof row 6: text pins on the deployed edges' compare, at the call sites the JVM cannot run
 * (the pacing loop's sink is a `NativeUsbByteSink` cast, so a session cannot run over a fake sink; the repo idiom is a source
 * pin, as in [PassageWiringPinTest]). DECLARED LIMIT (TA3 for every test here): a pin reads text; it proves the presence and
 * order of the cited statements, not their behaviour. The behaviour is proven where the JVM can reach it: the pure edge function
 * and the queue in [GlidingLevelEdgeQueueTest].
 *
 * The compare's call-site token is [GlidingSeam.COMPARE_CALL] (bound at the Fabricator's green). Anchors are existing texts of
 * `PacedStreamingSession.kt`: the Passage engagement comment (the top of the Passage block), the three 100 ms snapshot gates
 * (`heldNowMs`, `nowMs` in Phase 1, and Phase 2's `val depthBytes`), and the DoP native-pack loop.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class GlidingLevelCompareWiringPinTest {

    private fun session(): String {
        val rel = "engine/session/PacedStreamingSession.kt"
        val f = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, "app/src/main/java/com/voxmachinaaudio/player/$rel"), File(it, "src/main/java/com/voxmachinaaudio/player/$rel")) }
            .first { it.isFile }
        return f.readText().replace("\r\n", "\n")
    }

    /** Code with // comment tails removed and KDoc / block-comment lines dropped, so a token in a comment is not a call. */
    private fun code(s: String): String = s.lines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
        .joinToString("\n") { it.substringBefore("//") }

    private fun idx(s: String, needle: String, after: Int = 0): Int {
        val i = s.indexOf(needle, after)
        assertTrue("anchor not found: $needle", i >= 0)
        return i
    }

    private fun tokenBound() {
        assertTrue("the compare's token is the seam's", GlidingSeam.COMPARE_CALL == "settlePassageEdges()")
    }

    /** The code (comments stripped) of the raw source between two raw anchors. */
    private fun region(raw: String, from: String, to: String, after: Int = 0): String {
        val a = idx(raw, from, after)
        val b = idx(raw, to, a + from.length)
        return code(raw.substring(a, b))
    }

    private fun count(s: String, token: String): Int = s.windowed(token.length).count { it == token }

    private val passageBlockStart = "if (passageAssembler != null) {"
    private val heldGate = "heldNowMs - lastSnapshotMs >= 100"
    private val phase2Exit = "if (depthBytes <= nominalPacketBytes) {"

    /**
     * TA1 (what tested): In the pacing loop's Passage block (from `if (passageAssembler != null) {` to `val remainingDeclared`), the compare
     *   call appears, once, before `host.wantsEngagement(`, after the host's existing `skipSpanEndFrames` compare begins to be derived (the
     *   block's top, beside it), and outside any `lastSnapshotMs >= 100` gate (it runs once per chunk, not at the 100 ms cadence).
     * TA2 (user-observable): The level change at the end of a crossfade is detected every chunk (about a few milliseconds), not up to
     *   100 ms late, so with the DAC's own volume the step lands near the crossfade's edge.
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves order and presence, not behaviour): The lock's "The compare runs once per chunk at the
     *   top of the Passage block" and "(`PacedStreamingSession.kt:2813-2814`) beside the existing skipSpanEndFrames compare". Fails if the
     *   compare is absent from the block, sits only at a 100 ms site, or appears twice in the block.
     */
    @Test
    fun `the compare runs once per chunk at the top of the Passage block`() {
        tokenBound()
        val raw = session()
        val block = region(raw, passageBlockStart, "val remainingDeclared")
        assertEquals("exactly one compare in the block's top", 1, count(block, GlidingSeam.COMPARE_CALL))
        val at = block.indexOf(GlidingSeam.COMPARE_CALL)
        assertTrue("before the engagement test", !block.contains("host.wantsEngagement(") || at < block.indexOf("host.wantsEngagement("))
        assertFalse("not behind a 100 ms gate", block.substring(0, at).contains("lastSnapshotMs"))
        assertTrue("beside the existing span-end compare", block.contains("skipSpanEndFrames"))
    }

    /**
     * TA1 (what tested): The held-fill branch's 100 ms gate (`heldNowMs - lastSnapshotMs >= 100`) contains the compare call, between that gate
     *   and the next 100 ms gate (the starved site's `isModulatedDsd && starvedNowMs`), so it runs where A's held tail fills.
     * TA2 (user-observable): While a fade's tail is being held, the edge of an earlier crossfade is still noticed (within 100 ms plus a chunk),
     *   so the DAC-side volume step is not stranded until the next chunk the loop happens to run.
     * TA3 (semantics; STRUCTURE ONLY): The lock's "It also runs at the held-fill branch (:2940) ... gated at 100 ms". Fails if the held-fill branch
     *   has no compare.
     */
    @Test
    fun `the compare also runs at the held-fill branch`() {
        tokenBound()
        assertTrue("held-fill branch", region(session(), heldGate, "isModulatedDsd && starvedNowMs").contains(GlidingSeam.COMPARE_CALL))
    }

    /**
     * TA1 (what tested): The Produced path's 100 ms gate (`if (nowMs - lastSnapshotMs >= 100) {` of Phase 1, the one before Phase 2's `val nominalPacketBytes`)
     *   contains the compare call.
     * TA2 (user-observable): In ordinary playback the edge is still noticed at the snapshot cadence even when no earlier compare ran in that chunk.
     * TA3 (semantics; STRUCTURE ONLY): The lock's "the Produced path (:3116)". Fails if the Produced path has no compare.
     */
    @Test
    fun `the compare also runs at the Produced path`() {
        tokenBound()
        val raw = session()
        val end = idx(raw, "val nominalPacketBytes = bytesPerFrame * (spec.sampleRateHz / packetRateHz)")
        val gate = "if (nowMs - lastSnapshotMs >= 100) {"
        val from = raw.lastIndexOf(gate, end)
        assertTrue("Produced gate found", from >= 0 && from > idx(raw, "isModulatedDsd && starvedNowMs"))
        assertTrue("Produced path", code(raw.substring(from, end)).contains(GlidingSeam.COMPARE_CALL))
    }

    /**
     * TA1 (what tested): In Phase 2 (from Phase 2's `val nominalPacketBytes` to its depth exit `if (depthBytes <= nominalPacketBytes) {`) the compare call
     *   appears BEFORE the depth exit, so a natural COMPLETED end's last edge (a fade whose edge lies in the drain) is detected even on the
     *   iteration that exits.
     * TA2 (user-observable): The last crossfade of a track that ends the session still changes level at its edge, however close to the end of
     *   the audio the edge falls.
     * TA3 (semantics; STRUCTURE ONLY): The lock's "in Phase 2 before its depth exit (:3323, ahead of :3325)" and R8 ("the Phase 2 compare is the
     *   edge's last home"). Fails if the compare follows the exit or is absent.
     */
    @Test
    fun `the compare runs in Phase 2 before its depth exit`() {
        tokenBound()
        val raw = session()
        val region = region(raw, "val nominalPacketBytes = bytesPerFrame * (spec.sampleRateHz / packetRateHz)", phase2Exit)
        assertEquals("exactly one compare before the depth exit", 1, count(region, GlidingSeam.COMPARE_CALL))
        assertFalse("not nested behind the snapshot gate before the exit", region.substringAfter("val depthBytes").contains(GlidingSeam.COMPARE_CALL))
    }

    /**
     * TA1 (what tested): The DoP native-pack loop (from its `val bytesPerCh = when (val dr = dopReader!!)` to the Passage block's start) holds no compare call:
     *   the Passage never reaches DSD (DoP), so there is no edge to detect there.
     * TA2 (user-observable): DSD playback (DoP) is untouched by the rite: no new work in its loop, nothing that could disturb the bit-perfect path.
     * TA3 (semantics; STRUCTURE ONLY): The lock's "It does not run in the DoP loop (:2720)" and I5 ("SM, BP and DSD never reach an edge or a
     *   hold"). Fails if the compare is placed in the DoP loop.
     */
    @Test
    fun `the DoP loop has no compare`() {
        tokenBound()
        val raw = session()
        val loop = region(raw, "val bytesPerCh = when (val dr = dopReader!!) {", passageBlockStart)
        assertTrue("DoP loop found", loop.contains("dopReader"))
        assertFalse("no compare inside the DoP loop", loop.contains(GlidingSeam.COMPARE_CALL))
        assertFalse("nor its token anywhere before the DoP loop's gate", loop.contains("passageEdges"))
    }

    /**
     * TA1 (what tested): `disposePassage` clears the edge queue (`passageEdges.clear()` between its body's opening and its closing brace), and
     *   the compare is defined once as a local function that returns at once when the queue is empty (`passageEdges.isEmpty()` before `settle(`).
     * TA2 (user-observable): After a seek or a rate change no stale crossfade edge survives into the new position.
     * TA3 (semantics; STRUCTURE ONLY): The lock's "Disposal. A seek or a rate reopen clears the queue in `disposePassage`" and "Nothing is read
     *   while the queue is empty" (no per-chunk depth read when idle). Fails if the clear is missing, or the empty test follows the depth read.
     */
    @Test
    fun `disposePassage clears the queue and the compare reads nothing while it is empty`() {
        val raw = session()
        val dispose = region(raw, "private fun disposePassage(", "\n    }\n")
        assertTrue(dispose.contains("passageEdges.clear()"))
        val fn = region(raw, "fun settlePassageEdges() {", "\n            }\n")
        assertTrue(fn.indexOf("passageEdges.isEmpty()") in 0 until fn.indexOf("sourceDepthBytes"))
    }
}
