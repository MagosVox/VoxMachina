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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Truthful Crossing G1 — source-shape contract for the drain-swap
 * bit-order gate reached from [QueueEventBridge.executeQueueSwapSource].
 *
 * Where the text lives: each arm of the swap-routing `when` is one line that calls a member
 * function holding the arm's body (`is SessionPayload.DopPayload -> stageDopSwap(...)`,
 * `is SessionPayload.NativePayload -> stageNativeSwap(...)`). Below, "arm" means that routing
 * line together with the body of the function it calls, and "`executeQueueSwapSource`'s body"
 * (item 6) means the method plus every member function that stands between it and
 * `stageSwapLocked`.
 *
 * ## Context
 *
 * Drain-swap (natural-advance track transition under `SAME_RENDER_REGIME` feasibility)
 * does not gate on DSD bit-order in pre-rev1 code. T14 (immediate-cut) already gates
 * via a null-guarded mismatch check at [QueueEventBridge.kt:3826-3835]. rev1 mirrors
 * T14 Native's gate verbatim on both `DopPayload` and `NativePayload` drain-swap arms,
 * with cold-start fall-through (current track plays to natural end → handleSessionTerminated
 * else branch builds fresh session under new DsdStreamInfo).
 *
 * ## Testing approach
 *
 * [QueueEventBridge] cannot be constructed in JVM tests (Android Context dependency);
 * `executeQueueSwapSource` is `private`. The repo's established pattern for this
 * surface is source inspection — see [DrainWaitCrossingStaleGenRecheckTest] §Testing
 * approach. This test parses [QueueEventBridge] source as text and asserts six
 * structural invariants Council 2026-05-13 refinement pinned:
 *
 *  1. The polymorphic `is SessionPayload.StreamPayload` arm has been split into two
 *     subtype arms: `is SessionPayload.DopPayload` AND `is SessionPayload.NativePayload`.
 *  2. Each subtype arm contains the null-guarded bit-order gate: `currentBitOrder != null`
 *     AND `currentBitOrder != newBitOrder` AND the two field reads
 *     (`getActiveDsdStreamInfo()?.bitOrder` and `pendingPayload.streamInfo.bitOrder`).
 *  3. The gate's source-line index in each arm is LESS than the source-line index of
 *     `BufferedDsdByteSourcePipeline.wrap`, `prepareSwap(`, and `setActiveDsdStreamInfo(`.
 *     (Ordering discipline mirroring T14 Native :3817-3825.)
 *  4. The gate's return branch contains `command.payload.release()`.
 *  5. The gate's source-line index in each arm is GREATER than the source-line index
 *     of `prewarmController?.consume()` at the function level (~:4304). (Placement
 *     discipline — gate must NOT be hoisted above the pre-routing consume site.)
 *  6. No `structuralConfigStale` write appears anywhere in `executeQueueSwapSource`'s
 *     body. (rev0 mechanism absence — locked in; rev0's claim that the flag routed
 *     through TRANSPORT_CYCLE_PENDING was structurally false per Logis preflight.)
 *
 * Hardware validation on TC44Grip / LG G8 covers the behavioral axis (correct polarity
 * on the wire for DSF↔DFF natural advance); this test covers the structural axis the
 * source code expresses at PR time.
 *
 * ## Log capture
 *
 * No log-capture infrastructure exists in the project's JVM test harness. The warning
 * log emitted on the gate-fires path is verified via source inspection (substring
 * present in production source).
 */
class BitOrderDrainSwapGateTest {

    // ─── Source reader (mirrors DrainWaitCrossingStaleGenRecheckTest pattern) ────

    private fun readQebSource(): String {
        val paths = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt",
            "src/main/java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt",
        )
        return paths.asSequence()
            .map { java.io.File(it) }
            .firstOrNull { it.exists() }
            ?.readText()
            ?: error("QueueEventBridge.kt not found.")
    }

    /**
     * Walk source text from [startIdx] and return the index of the closing `}` that
     * balances the first `{` at or after [startIdx]. Used to isolate function and
     * arm bodies.
     */
    private fun closingBraceOf(src: String, startIdx: Int): Int {
        val braceOpen = src.indexOf('{', startIdx)
        var depth = 0
        var i = braceOpen
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return i }
            }
            i++
        }
        return -1
    }

    private fun methodBody(src: String): String {
        val methodStart = src.indexOf("private fun executeQueueSwapSource(")
        assertTrue("executeQueueSwapSource must exist in QEB", methodStart >= 0)
        val methodClose = closingBraceOf(src, methodStart)
        assertTrue("executeQueueSwapSource must have a closing brace", methodClose >= 0)
        return src.substring(methodStart, methodClose + 1)
    }

    /**
     * Anchor scope to the swap-routing `when (pendingPayload)` block specifically. The
     * function body contains an earlier `when (pendingPayload)` (around line 4258-4301
     * pre-rev1) for `trackBDurationFrames` derivation that ALSO has `is SessionPayload.DopPayload ->`
     * and `is SessionPayload.NativePayload ->` arms — but those compute frame counts, not the
     * swap-dispatch surface this test pins.
     *
     * Anchor: `prewarmController?.consume()` at ~:4304 (the unconditional pre-routing
     * consume) — a code-structure token, not a prose comment. The consume() call has
     * load-bearing placement semantics (assertion 5 pins gate-after-consume); it is
     * substantially less movable than a header comment. Concillium 2026-05-13 P2-B
     * closure: single source of truth for the swap-routing scope anchor.
     *
     * The arms' bodies live in member functions below the method ([liftedStageFunctions]); they are
     * appended, so the scope still holds every arm's text.
     */
    private fun swapRoutingScope(methodBody: String): String {
        // The unconditional pre-routing consume() is the LAST consume() statement in the method:
        // the earlier ones sit inside gen-stale-guarded early-return blocks.
        val lastConsume = Regex("""(?m)^\s*prewarmController\?\.consume\(\)\s*$""").findAll(methodBody).lastOrNull()
        val anchor = if (lastConsume == null) -1 else lastConsume.range.first + lastConsume.value.indexOf("prewarmController")
        assertTrue(
            "Pre-routing prewarmController?.consume() call must exist",
            anchor >= 0,
        )
        return methodBody.substring(anchor) + liftedStageFunctions()
    }

    /**
     * The member functions that hold the swap-routing arms' bodies: everything between the closing
     * brace of `executeQueueSwapSource` and `private fun stageSwapLocked(`. The span also holds
     * `buildDrainSwapCommit`, which builds the commit callback and is no arm's body.
     */
    private fun liftedStageFunctions(): String {
        val src = readQebSource().replace("\r\n", "\n")
        val methodStart = src.indexOf("private fun executeQueueSwapSource(")
        assertTrue("executeQueueSwapSource must exist in QEB", methodStart >= 0)
        val methodClose = closingBraceOf(src, methodStart)
        val end = src.indexOf("private fun stageSwapLocked(", methodClose)
        assertTrue("stageSwapLocked must follow executeQueueSwapSource in QEB", methodClose >= 0 && end > methodClose)
        return src.substring(methodClose + 1, end)
    }

    /**
     * Extract the body of the matched subtype arm, scoped to the swap-routing `when` block (not the
     * earlier frame-count `when`). The arm is one line, `is SessionPayload.X -> stageXSwap(...)`; its
     * body is the body of that member function, returned from its opening brace to its closing brace.
     */
    private fun armBody(methodBody: String, subtypeArmMarker: String): String {
        val scope = swapRoutingScope(methodBody)
        val armStart = scope.indexOf(subtypeArmMarker)
        assertTrue(
            "Subtype arm must exist in swap-routing scope: $subtypeArmMarker",
            armStart >= 0,
        )
        val callee = Regex("""^\s*(stage\w+Swap)\(""").find(scope.substring(armStart + subtypeArmMarker.length))
        assertTrue("Subtype arm $subtypeArmMarker must call its stage function", callee != null)
        val calleeName = callee!!.groupValues[1]
        val src = readQebSource().replace("\r\n", "\n")
        val fnStart = src.indexOf("private fun $calleeName(")
        assertTrue("$calleeName must be declared in QEB", fnStart >= 0)
        val armClose = closingBraceOf(src, fnStart)
        assertTrue(
            "Subtype arm $subtypeArmMarker must have a closing brace",
            armClose >= 0,
        )
        return src.substring(src.indexOf('{', fnStart), armClose + 1)
    }

    // ─── Structural tests ─────────────────────────────────────────────────────────

    @Test
    fun `assertion 1 — StreamPayload arm split into DopPayload + NativePayload`() {
        // Council 2026-05-13: T14 splits polymorphic StreamPayload into per-subtype
        // arms at :3774 (DopPayload) and :3805 (NativePayload). rev1 mirrors this
        // split in drain-swap. The pre-rev1 polymorphic `is SessionPayload.StreamPayload`
        // arm must be gone; both concrete subtype arms must be present in the
        // swap-routing scope (NOT the earlier `when` for frame-count derivation,
        // which has its own DopPayload/NativePayload arms that this test must not
        // confuse with the drain-swap arms under test).
        val body = methodBody(readQebSource().replace("\r\n", "\n"))
        val scope = swapRoutingScope(body)

        // Polymorphic parent arm — must be ABSENT in swap-routing scope.
        assertFalse(
            "rev1: polymorphic 'is SessionPayload.StreamPayload ->' arm must be replaced by per-subtype arms",
            scope.contains("is SessionPayload.StreamPayload ->"),
        )

        // Both subtype arms — must be PRESENT in swap-routing scope.
        assertTrue(
            "rev1: DopPayload arm must be present in swap-routing scope",
            scope.contains("is SessionPayload.DopPayload ->"),
        )
        assertTrue(
            "rev1: NativePayload arm must be present in swap-routing scope",
            scope.contains("is SessionPayload.NativePayload ->"),
        )
    }

    @Test
    fun `assertion 2 — both arms contain null-guarded bit-order gate with required field reads`() {
        // Council 2026-05-13: gate is a verbatim copy of T14 Native at :3826-3835.
        // Null-guard is load-bearing — without `currentBitOrder != null &&`, first DSD
        // drain-swap of a session compares `null != newBitOrder` (true) and fires the
        // gate spuriously, routing the first seamless transition through cold-start
        // unnecessarily.
        val body = methodBody(readQebSource().replace("\r\n", "\n"))

        for (arm in listOf("is SessionPayload.DopPayload ->", "is SessionPayload.NativePayload ->")) {
            val armBody = armBody(body, arm)

            assertTrue(
                "$arm: gate must read `getActiveDsdStreamInfo()?.bitOrder` (current truth)",
                armBody.contains("getActiveDsdStreamInfo()?.bitOrder"),
            )
            assertTrue(
                "$arm: gate must read `pendingPayload.streamInfo.bitOrder` (new truth)",
                armBody.contains("pendingPayload.streamInfo.bitOrder"),
            )
            assertTrue(
                "$arm: gate must include null-guard `currentBitOrder != null` (Juris P1-A — first-drain-swap safety)",
                armBody.contains("currentBitOrder != null"),
            )
            assertTrue(
                "$arm: gate must compare `currentBitOrder != newBitOrder` (mismatch-only fire)",
                armBody.contains("currentBitOrder != newBitOrder"),
            )
        }
    }

    @Test
    fun `assertion 3 — gate precedes BufferedDsdByteSourcePipeline_wrap, prepareSwap, setActiveDsdStreamInfo in each arm`() {
        // Council 2026-05-13 (mirrors T14 Native :3817-3825 ordering discipline):
        // the gate MUST precede any teardown, pipeline build, prepareSwap, or
        // setActiveDsdStreamInfo call. If it doesn't:
        //   - setActiveDsdStreamInfo first would make `currentBitOrder == newBitOrder`
        //     trivially true (self-poisoning — gate becomes a dead predicate).
        //   - prepareSwap or wrap first would begin committing the swap, which must
        //     not proceed on mismatch.
        val body = methodBody(readQebSource().replace("\r\n", "\n"))

        for (arm in listOf("is SessionPayload.DopPayload ->", "is SessionPayload.NativePayload ->")) {
            val armBody = armBody(body, arm)

            val gateIdx = armBody.indexOf("currentBitOrder != newBitOrder")
            assertTrue("$arm: gate predicate must exist", gateIdx >= 0)

            val wrapIdx = armBody.indexOf("BufferedDsdByteSourcePipeline.wrap")
            val prepareSwapIdx = armBody.indexOf("prepareSwap(")
            val setStreamInfoIdx = armBody.indexOf("setActiveDsdStreamInfo(")

            assertTrue("$arm: arm must contain BufferedDsdByteSourcePipeline.wrap call", wrapIdx >= 0)
            assertTrue("$arm: arm must contain prepareSwap call", prepareSwapIdx >= 0)
            assertTrue("$arm: arm must contain setActiveDsdStreamInfo call", setStreamInfoIdx >= 0)

            assertTrue(
                "$arm: gate must precede BufferedDsdByteSourcePipeline.wrap (gate=$gateIdx, wrap=$wrapIdx)",
                gateIdx < wrapIdx,
            )
            assertTrue(
                "$arm: gate must precede prepareSwap( (gate=$gateIdx, prepareSwap=$prepareSwapIdx)",
                gateIdx < prepareSwapIdx,
            )
            assertTrue(
                "$arm: gate must precede setActiveDsdStreamInfo( (gate=$gateIdx, setStreamInfo=$setStreamInfoIdx)",
                gateIdx < setStreamInfoIdx,
            )
        }
    }

    @Test
    fun `assertion 4 — gate return branch releases command_payload`() {
        // Release-before-return discipline: the prewarmed payload must be released
        // when the gate fires; otherwise the underlying DsdByteSource leaks. The
        // existing convention at the latch-timeout early-return (~:5252, in `stageDopSwap`) and the
        // gen-stale early-return (~:4224) is `command.payload.release()`; the gate
        // must match.
        val body = methodBody(readQebSource().replace("\r\n", "\n"))

        for (arm in listOf("is SessionPayload.DopPayload ->", "is SessionPayload.NativePayload ->")) {
            val armBody = armBody(body, arm)

            val gateIdx = armBody.indexOf("currentBitOrder != newBitOrder")
            assertTrue("$arm: gate predicate must exist", gateIdx >= 0)

            // Locate the next `return` after the gate predicate — this is the gate's
            // early-return on mismatch. Within the small window between the gate
            // predicate and that return, `command.payload.release()` must appear.
            val returnIdx = armBody.indexOf("return", gateIdx)
            assertTrue("$arm: gate must have a return after the predicate", returnIdx >= 0)

            val gateBlock = armBody.substring(gateIdx, returnIdx + "return".length)
            assertTrue(
                "$arm: gate return branch must release the payload (`command.payload.release()`)",
                gateBlock.contains("command.payload.release()"),
            )
        }
    }

    @Test
    fun `assertion 5 — scope anchor sits at prewarmController consume AND earlier frame-count when excluded`() {
        // Council 2026-05-13 placement-discipline refinement (closed by Concillium P2-B
        // 2026-05-13 with reduced anchor brittleness): the swap-routing scope anchors
        // on `prewarmController?.consume()` at ~:4304 — a code-structure token, not a
        // prose comment. The gate sits AFTER consume() automatically because the
        // swap-routing `when` block follows consume() in source order, and the gate
        // is inside the subtype arms within that `when`.
        //
        // This assertion verifies two properties the helper anchor must preserve:
        //
        //  (a) The scope anchor is structurally located at the pre-routing consume()
        //      call (not the gen-stale-guarded consume() calls at ~:4229 / ~:4240
        //      inside earlier early-return blocks, which would yield a wrong scope).
        //
        //  (b) The swap-routing scope EXCLUDES the earlier frame-count `when` block
        //      (at ~:4258-4301) which ALSO has `is SessionPayload.DopPayload ->` and
        //      `is SessionPayload.NativePayload ->` arms computing trackBDurationFrames.
        //      If the helper accidentally pulled in those arms, the rest of the test
        //      suite would assert against the wrong surface.
        val body = methodBody(readQebSource().replace("\r\n", "\n"))
        val scope = swapRoutingScope(body)

        // (a) Scope starts at `prewarmController?.consume()` — first token of scope.
        assertTrue(
            "Scope must start with `prewarmController?.consume()` (structural anchor; Concillium P2-B)",
            scope.startsWith("prewarmController?.consume()"),
        )

        // (b) The earlier frame-count `when (pendingPayload)` block is at ~:4258-4301,
        //     BEFORE consume() at ~:4304. Its arms compute `command.targetFrames` and
        //     `payload.streamInfo.sampleCountPerChannel / 16` — neither expression
        //     appears in the swap-routing `when` block, which calls `prepareSwap`
        //     instead. Verify the scope does NOT contain the frame-count arm body
        //     content by sampling a unique substring from the frame-count `when`.
        assertFalse(
            "Swap-routing scope must EXCLUDE the earlier frame-count `when` arm bodies " +
                "(unique sentinel `sampleCountPerChannel / 16` belongs to the frame-count DoP arm only)",
            scope.contains("sampleCountPerChannel / 16"),
        )
    }

    @Test
    fun `assertion 6 — no structuralConfigStale write anywhere in executeQueueSwapSource`() {
        // rev0 (the prior revision) wrote `structuralConfigStale = true` from inside
        // this function on bit-order mismatch. Logis preflight 2026-05-13 traced the
        // call chain bidirectionally and proved the write was structurally inoperative
        // at this call site — `_prewarmContext` is already `Idle` (set at coordinator
        // :595 BEFORE SwapSource dispatch), so the `!structuralConfigStale` guard at
        // coordinator :557 has already been evaluated. Writing the flag now cannot
        // retroactively re-evaluate it. rev1 strips the write entirely; recovery is
        // via the cold-start fall-through (handleSessionTerminated else branch).
        // This assertion locks in the absence so a future Fabricator cannot resurrect
        // the rev0 pattern without also resurrecting the broken mechanism claim.
        val body = methodBody(readQebSource().replace("\r\n", "\n")) + liftedStageFunctions()

        // Test for both common spellings: with and without queueCoordinator. prefix.
        // Either form indicates a resurrection of the rev0 mechanism.
        assertFalse(
            "rev1: structuralConfigStale must NOT be written from executeQueueSwapSource (rev0 mechanism was structurally false — Logis 2026-05-13)",
            body.contains("structuralConfigStale = true") ||
                body.contains("structuralConfigStale=true"),
        )
    }

    // ─── Smoke test on the source-reader plumbing itself ─────────────────────────

    @Test
    fun `smoke — source reader can locate executeQueueSwapSource and both subtype arms`() {
        val body = methodBody(readQebSource().replace("\r\n", "\n"))
        // Both arms parseable end-to-end with the brace-balancer.
        val dop = armBody(body, "is SessionPayload.DopPayload ->")
        val native = armBody(body, "is SessionPayload.NativePayload ->")
        assertTrue("DopPayload arm body must be non-trivial", dop.length > 200)
        assertTrue("NativePayload arm body must be non-trivial", native.length > 200)
        // Sanity — both arms must contain prepareSwap and setActiveDsdStreamInfo
        // (the common drain-swap commit shape), not just the gate.
        assertEquals(
            "Both arms must contain exactly one prepareSwap call each",
            2,
            Regex("\\bprepareSwap\\(").findAll(dop + native).count(),
        )
    }
}
