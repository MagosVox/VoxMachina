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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Chosen Measure Campaign I, G1 fold 4 (T21, session half): the T14 shape floor's WIRING, pinned from source because the
 * live `performT14Rite` runs on the pacing thread of a `PacedStreamingSession` over a USB sink, which no plain-JVM test can
 * run (declared). The installer's own refusal is pinned behaviourally in `SwappablePcmSourceTest`. Each pin is TA1-proven
 * against a mutated copy of the source text in the test itself. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class T14ShapeFloorWiringTest {

    private val base = "src/main/java/com/voxmachinaaudio/player"

    private fun sourceOf(relative: String): String {
        val file = listOf(File(relative), File("app/$relative")).firstOrNull { it.exists() }
            ?: run { fail("$relative not found from ${File(".").absolutePath}"); throw AssertionError("unreachable") }
        return file.readText().replace("\r\n", "\n")
    }

    /** Violations: the floor must precede the reservoir flush and ack Wedged; the bridge's Wedged branch must cold-start. */
    private fun violations(session: String, bridge: String): List<String> = buildList {
        val rite = session.indexOf("fun performT14Rite")
        val floor = session.indexOf("admitsSwapTarget(target)", rite)
        val flush = session.indexOf("flushReservoir()", rite)
        if (rite < 0 || floor < 0) add("performT14Rite has no admitsSwapTarget floor")
        else if (flush in 0 until floor) add("the shape floor comes AFTER the reservoir flush")
        val refusal = session.indexOf("SWAP_SHAPE_REFUSED", rite)
        val wedged = session.indexOf("T14Result.Wedged(\"swap target shape mismatch\")", rite)
        if (refusal < 0 || wedged < 0 || wedged < floor) add("the floor does not ack Wedged after logging SWAP_SHAPE_REFUSED")
        val branch = bridge.indexOf("is com.voxmachinaaudio.player.engine.session.T14Result.Wedged ->")
        val cold = bridge.indexOf("issueImmediateCutColdStart(", branch)
        if (branch < 0 || cold < 0 || cold - branch > 1200) add("the bridge's Wedged branch does not reach issueImmediateCutColdStart")
    }

    /**
     * TA1 (what tested): reads PacedStreamingSession.kt and QueueEventBridge.kt as text and asserts: performT14Rite checks
     *   `admitsSwapTarget(target)` before `flushReservoir()`, logs SWAP_SHAPE_REFUSED and completes the ack with
     *   `T14Result.Wedged("swap target shape mismatch")`; the bridge's Wedged branch calls `issueImmediateCutColdStart`
     *   within it. Then three mutated copies (the real floor block MOVED after the real flush; ack altered; cold start removed) are each reported. Mutation 1 injects nothing (fold 5, Logis P2-4).
     * TA2 (user-observable): tapping a track of another channel shape under Wide never garbles the audio or leaves the
     *   player stuck: the old track keeps its transport until the new track starts cleanly from a cold start.
     * TA3 (semantics): fold 4 item 5 (the `admitsSwapTarget` floor on the T14 installer, refusal reaching the existing
     *   cold start); queue.T14 failure path (Wedged means cold start).
     */
    @Test
    fun `T21 the T14 rite refuses a mismatched shape before the flush and the bridge cold-starts on Wedged`() {
        val session = sourceOf("$base/engine/session/PacedStreamingSession.kt")
        val bridge = sourceOf("$base/engine/queue/QueueEventBridge.kt")
        assertTrue(violations(session, bridge).toString(), violations(session, bridge).isEmpty())

        // Mutation 1 MOVES the real floor block (step 0, through its closing brace) to just before the real swap-source
        // `when`, i.e. AFTER the real step 1 flush. No text is injected; only the order of real text changes.
        val rite = session.indexOf("fun performT14Rite")
        val floorStart = session.indexOf("(t14Pending.swappable as? com.voxmachinaaudio.player.audio.source.SwappablePcmSource)?.let", rite)
        val flushMarker = session.indexOf("val skipSf = t14Pending.skipFadeFrames", rite)
        val swapMarker = session.indexOf("when (val s = t14Pending.swappable) {", rite)
        assertTrue("the real step anchors are found in order", rite in 0 until floorStart && floorStart < flushMarker && flushMarker < swapMarker)
        val floorBlock = session.substring(floorStart, flushMarker)
        val moved = session.substring(0, floorStart) + session.substring(flushMarker, swapMarker) + floorBlock + session.substring(swapMarker)
        assertEquals("the move changes order, not content", session.length, moved.length)
        assertTrue("the move changed the text", moved != session)
        assertTrue("mutation 1 detected", violations(moved, bridge).isNotEmpty())
        val noAck = session.replace("T14Result.Wedged(\"swap target shape mismatch\")", "T14Result.Superseded")
        assertTrue("mutation 2 detected", violations(noAck, bridge).isNotEmpty())
        val noCold = bridge.replace("issueImmediateCutColdStart(", "issueNothing(")
        assertTrue("mutation 3 detected", violations(session, noCold).isNotEmpty())
    }
}
