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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * Gate 2 — Rite of the Synchronous Crossing: T14 primitive + pacing-loop gate.
 *
 * Source-inspection + primitive unit tests. Live-session tests are blocked by
 * the project's Mockito-less constraint ([PacedStreamingSessionTest] documents
 * the same friction under FR-1); Gate 5 addresses the end-to-end proof artifact
 * with dedicated test fixtures.
 *
 * Coverage here:
 *  - [T14Result] variant identity + equality.
 *  - [T14Request] data-class structural integrity.
 *  - Supersede pattern logic (standalone — mirrors the `enqueueImmediateCut`
 *    internal primitive without requiring a live session).
 *  - Source-inspection: pacing-loop T14 gate shape in [PacedStreamingSession.kt].
 *  - Source-inspection: [stop] drains both slots before setting `stopRequested`.
 */
class SynchronousCrossingT14GateTest {

    // ─── 1. T14Result — variant identity ────────────────────────────────────────

    @Test
    fun `T14Result Success is a singleton object`() {
        assertTrue(T14Result.Success === T14Result.Success)
    }

    @Test
    fun `T14Result Superseded is a singleton object`() {
        assertTrue(T14Result.Superseded === T14Result.Superseded)
    }

    @Test
    fun `T14Result Wedged equality respects reason string`() {
        val a = T14Result.Wedged("flushReservoir returned false")
        val b = T14Result.Wedged("flushReservoir returned false")
        val c = T14Result.Wedged("session terminating")
        assertEquals(a, b)
        assertNotEquals(a, c)
    }

    @Test
    fun `T14Result variants are distinct from each other`() {
        val s: T14Result = T14Result.Success
        val w: T14Result = T14Result.Wedged("any")
        val x: T14Result = T14Result.Superseded
        assertNotEquals(s, w)
        assertNotEquals(s, x)
        assertNotEquals(w, x)
    }

    // ─── 2. T14Request — structural integrity ──────────────────────────────────

    @Test
    fun `T14Request captures swappable, newSource, newPipeline, newTargetFrames, ack`() {
        val swappable = Any()
        val newSource = Any()
        val newPipeline = Any()
        val ack = CompletableDeferred<T14Result>()
        val req = T14Request(swappable, newSource, newPipeline, 12345L, ack)
        assertTrue(req.swappable === swappable)
        assertTrue(req.newSource === newSource)
        assertTrue(req.newPipeline === newPipeline)
        assertEquals(12345L, req.newTargetFrames)
        assertTrue(req.ack === ack)
    }

    @Test
    fun `T14Request allows null newPipeline for byte and DSD domains`() {
        val ack = CompletableDeferred<T14Result>()
        val req = T14Request(Any(), Any(), null, 0L, ack)
        assertTrue(req.newPipeline == null)
    }

    // ─── 3. Supersede pattern — load-bearing logic on the enqueue path ─────────

    /**
     * Models `enqueueImmediateCut`'s core logic:
     *   val prior = _t14Request.getAndSet(req)
     *   prior?.ack?.complete(T14Result.Superseded)
     *
     * Asserts that superseding a queued request completes its ack with
     * [T14Result.Superseded] — NOT [T14Result.Wedged]. Bridge must branch
     * on Superseded to no-op; Wedged would trigger cold-start fall-through
     * for every intermediate rapid-skip, which is the live semantic bug
     * Council P1-3 identified.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `supersede completes prior ack with Superseded not Wedged`() = runBlocking {
        val slot: AtomicReference<T14Request?> = AtomicReference(null)

        val ackA = CompletableDeferred<T14Result>()
        slot.set(T14Request(Any(), Any(), null, 1L, ackA))

        val reqB = T14Request(Any(), Any(), null, 2L, CompletableDeferred())
        val prior = slot.getAndSet(reqB)
        prior?.ack?.complete(T14Result.Superseded)

        assertTrue("prior ack must be completed after supersede", ackA.isCompleted)
        assertEquals(T14Result.Superseded, ackA.await())
    }

    @Test
    fun `supersede on empty slot is no-op`() {
        val slot: AtomicReference<T14Request?> = AtomicReference(null)
        val ackB = CompletableDeferred<T14Result>()
        val reqB = T14Request(Any(), Any(), null, 1L, ackB)

        val prior = slot.getAndSet(reqB)
        prior?.ack?.complete(T14Result.Superseded)  // null-safe, no-op

        assertFalse("ackB must NOT be completed by a no-op supersede", ackB.isCompleted)
    }

    /**
     * End-to-end ack round-trip: caller awaits; a separate coroutine drains
     * the slot and completes ack with Success. Caller resumes, observes
     * [T14Result.Success]. This proves the full handshake — enqueue →
     * getAndSet-drain → ack.complete → await returns — works as a unit.
     *
     * Covers the Success branch of the §Audit.A1 regression matrix row 1
     * at primitive tier. Full hardware-tier E2E remains for TC44Grip
     * re-validation per the campaign doc.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `end-to-end — enqueue then drain then ack completes caller's await with Success`() = runBlocking {
        val slot: AtomicReference<T14Request?> = AtomicReference(null)
        val ack = CompletableDeferred<T14Result>()
        slot.set(T14Request(Any(), Any(), null, 100L, ack))

        // Caller awaits in one coroutine; "pacing thread" drains and acks in another.
        val callerJob = async { ack.await() }
        val pacingJob = async {
            // Simulate pacing-thread drain: getAndSet(null) + atomic rite + ack.complete.
            val pending = slot.getAndSet(null)
            assertNotNull("drain must see the queued request", pending)
            pending!!.ack.complete(T14Result.Success)
        }
        pacingJob.await()
        val result = callerJob.await()
        assertEquals(T14Result.Success, result)
        assertTrue("slot must be empty after drain", slot.get() == null)
    }

    /**
     * End-to-end ack round-trip for the Wedged early-continue path
     * (flushReservoir returns false). The pacing-thread simulation acks with
     * Wedged before the caller's 500ms timeout elapses; the caller sees the
     * structured Wedged result rather than the fabricated timeout-Wedged.
     *
     * Covers §Audit.A1 regression matrix row 8 at primitive tier.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `end-to-end — pacing acks Wedged flush-false before caller timeout`() = runBlocking {
        val slot: AtomicReference<T14Request?> = AtomicReference(null)
        val ack = CompletableDeferred<T14Result>()
        slot.set(T14Request(Any(), Any(), null, 100L, ack))

        val callerJob = async {
            kotlinx.coroutines.withTimeoutOrNull(500) { ack.await() }
                ?: T14Result.Wedged("bridge-side await timeout")
        }
        val pacingJob = async {
            val pending = slot.getAndSet(null)
            pending!!.ack.complete(T14Result.Wedged("flushReservoir returned false"))
        }
        pacingJob.await()
        val result = callerJob.await()
        assertTrue("result must be Wedged (flushReservoir path)", result is T14Result.Wedged)
        assertEquals(
            "reason must be the pacing-thread's specific reason, not the bridge's timeout fabrication",
            "flushReservoir returned false",
            (result as T14Result.Wedged).reason,
        )
    }

    /**
     * End-to-end ack round-trip: caller awaits forever; pacing never drains;
     * bridge-side `withTimeoutOrNull(50)` expires → fabricated
     * `Wedged("bridge-side await timeout")`. Proves the timeout defense path
     * against a wedged pacing thread. Uses a 50ms timeout for test speed —
     * production uses 500ms.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `end-to-end — caller timeout fabricates Wedged when pacing does not ack`() = runBlocking {
        val ack = CompletableDeferred<T14Result>()
        // Slot enqueued but never drained — simulates wedged pacing thread.
        val result = kotlinx.coroutines.withTimeoutOrNull(50) { ack.await() }
            ?: T14Result.Wedged("bridge-side await timeout")
        assertTrue("result must be Wedged on timeout", result is T14Result.Wedged)
        assertEquals(
            "bridge-side timeout must fabricate its own reason string",
            "bridge-side await timeout",
            (result as T14Result.Wedged).reason,
        )
        assertFalse("underlying ack must remain uncompleted (it's the bridge that gave up)",
            ack.isCompleted)
    }

    /**
     * End-to-end supersede-then-drain-final: caller A awaits, supersede B
     * completes A's ack with Superseded, caller A resumes observing
     * Superseded, pacing drains B and completes with Success, caller B
     * observes Success. Proves the bridge's three-way `when` branch is
     * correctly driven by distinct ack completions per request.
     *
     * Covers §Audit.A1 regression matrix row 6 at primitive tier.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `end-to-end — supersede then drain-final runs obligations only for final`() = runBlocking {
        val slot: AtomicReference<T14Request?> = AtomicReference(null)

        val ackA = CompletableDeferred<T14Result>()
        slot.set(T14Request(Any(), Any(), null, 1L, ackA))
        val callerA = async { ackA.await() }

        // Supersede A with B — matches enqueueImmediateCut's internal logic.
        val ackB = CompletableDeferred<T14Result>()
        val reqB = T14Request(Any(), Any(), null, 2L, ackB)
        slot.getAndSet(reqB)?.ack?.complete(T14Result.Superseded)

        val callerB = async { ackB.await() }
        // Pacing drains B → Success.
        val pacing = async {
            val pending = slot.getAndSet(null)
            pending!!.ack.complete(T14Result.Success)
        }
        pacing.await()

        assertEquals("caller A must observe Superseded (no obligations run)",
            T14Result.Superseded, callerA.await())
        assertEquals("caller B must observe Success (obligations run for final track)",
            T14Result.Success, callerB.await())
    }

    /**
     * Multiple supersedes in a chain: each prior completes with Superseded;
     * the final slot holds only the most recent request.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `rapid supersede chain completes every intermediate with Superseded`() = runBlocking {
        val slot: AtomicReference<T14Request?> = AtomicReference(null)
        val acks = (1..5).map { CompletableDeferred<T14Result>() }

        for (i in acks.indices) {
            val req = T14Request(Any(), Any(), null, i.toLong(), acks[i])
            val prior = slot.getAndSet(req)
            prior?.ack?.complete(T14Result.Superseded)
        }

        // All but the final ack must be Superseded.
        for (i in 0 until acks.size - 1) {
            assertTrue("ack[$i] must be completed", acks[i].isCompleted)
            assertEquals("ack[$i] must be Superseded", T14Result.Superseded, acks[i].await())
        }
        // Final ack remains uncompleted — it's the one the pacing thread would drain.
        assertFalse("final ack must remain uncompleted (awaiting pacing drain)",
            acks.last().isCompleted)
    }

    // ─── 4. Source inspection — PacedStreamingSession.kt T14 gate shape ────────

    private fun readSessionSource(): String {
        val paths = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/engine/session/PacedStreamingSession.kt",
            "src/main/java/com/voxmachinaaudio/player/engine/session/PacedStreamingSession.kt",
        )
        return paths.asSequence()
            .map { File(it) }
            .firstOrNull { it.exists() }
            ?.readText()
            ?: error("PacedStreamingSession.kt not found on any known path.")
    }

    @Test
    fun `PacedStreamingSession declares _t14Request AtomicReference slot`() {
        val source = readSessionSource()
        assertTrue(
            "_t14Request must be declared as AtomicReference<T14Request?>",
            source.contains("_t14Request: AtomicReference<T14Request?>"),
        )
    }

    @Test
    fun `PacedStreamingSession declares _inFlightRequest @Volatile slot`() {
        val source = readSessionSource()
        // Tolerate whitespace/newline variation.
        assertTrue(
            "_inFlightRequest must be declared @Volatile",
            source.contains("@Volatile") && source.contains("_inFlightRequest"),
        )
    }

    @Test
    fun `isImmediateCutCommitPending accessor reads the two-slot disjunction only`() {
        val source = readSessionSource()
        // Extract the accessor body specifically — not comments or other code.
        // The accessor is a one-line `get() = <disjunction>` expression.
        val accessorBodyRegex = Regex(
            "val isImmediateCutCommitPending: Boolean\\s*\\n\\s*get\\(\\) = ([^\\n]+)",
        )
        val match = accessorBodyRegex.find(source)
        assertNotNull("isImmediateCutCommitPending accessor must exist as `get() = <body>`", match)
        val body = match!!.groupValues[1].trim()

        assertTrue(
            "Gate 4 accessor must read the queued T14 slot (_t14Request). Actual body: $body",
            body.contains("_t14Request.get() != null"),
        )
        assertTrue(
            "Gate 4 accessor must read the in-flight T14 slot (_inFlightRequest). Actual body: $body",
            body.contains("_inFlightRequest != null"),
        )
        // Gate 4 negative: the legacy resetPending disjunct must NOT appear in the
        // accessor body. The field was deleted; retaining `|| resetPending` would be
        // a dangling reference, and the surviving word "resetPending" in surrounding
        // comments must not silently mask this invariant.
        assertFalse(
            "Gate 4 accessor body must NOT include the deleted `resetPending` disjunct. Actual body: $body",
            body.contains("resetPending"),
        )
    }

    @Test
    fun `pacing-loop T14 gate exists and legacy resetPending block is deleted`() {
        val source = readSessionSource().replace("\r\n", "\n")
        val t14DrainIdx = source.indexOf("_t14Request.getAndSet(null)")
        assertTrue("T14 gate drain must exist in source", t14DrainIdx >= 0)
        // Gate 4: legacy resetPending block must be gone.
        assertFalse(
            "Legacy 'if (resetPending)' handshake must be deleted (Gate 4)",
            source.contains("if (resetPending)"),
        )
        assertFalse(
            "Legacy '@Volatile private var resetPending' field must be deleted (Gate 4)",
            source.contains("private var resetPending"),
        )
    }

    /**
     * Extract the Phase 1 T14 gate call-site block from the PSS source.
     * After Rite of the Drain-Wait Crossing Gate 1, the inline rite body was extracted
     * into [performT14Rite]. The call-site block spans from _t14Request.getAndSet(null)
     * to the unconditional continue at the end of the if-block.
     */
    private fun extractT14GateBody(source: String): String {
        val gateStart = source.indexOf("_t14Request.getAndSet(null)")
        assertTrue("T14 gate start must exist", gateStart >= 0)
        val gateEnd = source.indexOf("continue\n                }", gateStart)
        assertTrue("T14 gate must end with unconditional continue", gateEnd > gateStart)
        return source.substring(gateStart, gateEnd)
    }

    /**
     * Extract the performT14Rite helper body from the PSS source.
     * The rite body (items 1-10) lives here after Rite of the Drain-Wait Crossing Gate 1.
     */
    private fun extractPerformT14RiteBody(source: String): String {
        val helperStart = source.indexOf("fun performT14Rite(t14Pending: T14Request): T14RiteOutcome")
        assertTrue("performT14Rite must exist", helperStart >= 0)
        val braceOpen = source.indexOf("{", helperStart)
        var depth = 0; var i = braceOpen
        while (i < source.length) {
            when (source[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) break } }
            i++
        }
        return source.substring(helperStart, i + 1)
    }

    @Test
    fun `T14 gate wraps rite body in try-catch-finally clearing _inFlightRequest`() {
        val source = readSessionSource().replace("\r\n", "\n")
        val gateBlock = extractT14GateBody(source)
        assertTrue("gate must assign _inFlightRequest = pending",
            gateBlock.contains("_inFlightRequest = t14Pending"))
        assertTrue("gate must clear _inFlightRequest in finally",
            gateBlock.contains("finally") && gateBlock.contains("_inFlightRequest = null"))
    }

    @Test
    fun `T14 gate catches exceptions and drains ack with Wedged before rethrowing`() {
        // Crusade-wide audit P1 (Code-Reviewer): without a catch, a throw inside
        // the helper (e.g., a when-branch cast failure) leaves the ack
        // unresolved. Bridge's withTimeoutOrNull(500) would fire only after the
        // full 500ms bound, fabricating a generic timeout-Wedged. The catch at
        // the call site translates the exception into a structured Wedged so the
        // bridge recovers immediately with the real cause in the reason string.
        val source = readSessionSource().replace("\r\n", "\n")
        val gateBlock = extractT14GateBody(source)
        assertTrue("gate must have `catch (e: Throwable)` between try and finally",
            gateBlock.contains("catch (e: Throwable)"))
        assertTrue("catch must complete ack with Wedged carrying exception info",
            gateBlock.contains("T14Result.Wedged(") &&
                gateBlock.contains("T14 rite threw"))
        // Ordering: ack-complete must precede rethrow, else ack never completes.
        val catchStart = gateBlock.indexOf("catch (e: Throwable)")
        val finallyStart = gateBlock.indexOf("finally", catchStart)
        assertTrue("finally must follow catch", finallyStart > catchStart)
        val catchBody = gateBlock.substring(catchStart, finallyStart)
        val ackIdx = catchBody.indexOf("t14Pending.ack.complete(")
        val throwIdx = catchBody.indexOf("throw e")
        assertTrue("ack.complete must appear in catch", ackIdx >= 0)
        assertTrue("throw e must appear in catch", throwIdx >= 0)
        assertTrue("ack.complete must precede throw e (else ack never completes)",
            ackIdx < throwIdx)
    }

    @Test
    fun `T14 gate performs single flushReservoir call`() {
        // After Gate 1 extraction, flushReservoir lives inside performT14Rite.
        // The helper body must contain exactly one flushReservoir call.
        val source = readSessionSource().replace("\r\n", "\n")
        val riteBody = extractPerformT14RiteBody(source)
        val flushCount = Regex("flushReservoir\\(\\)").findAll(riteBody).count()
        assertEquals("performT14Rite must call flushReservoir exactly once (single-flush doctrine)",
            1, flushCount)
    }

    @Test
    fun `T14 gate completes ack with Success on healthy path`() {
        // After Gate 1 extraction, ack.complete(Success) lives inside performT14Rite.
        val source = readSessionSource().replace("\r\n", "\n")
        val riteBody = extractPerformT14RiteBody(source)
        assertTrue("performT14Rite must complete ack with T14Result.Success",
            riteBody.contains("t14Pending.ack.complete(T14Result.Success)"))
    }

    @Test
    fun `T14 gate completes ack with Wedged on flushReservoir false`() {
        // After Gate 1 extraction, Wedged-on-flush lives inside performT14Rite.
        val source = readSessionSource().replace("\r\n", "\n")
        val riteBody = extractPerformT14RiteBody(source)
        assertTrue("performT14Rite must complete ack with Wedged on flush failure",
            riteBody.contains("T14Result.Wedged(\"flushReservoir returned false\")"))
    }

    @Test
    fun `T14 gate drains stale seek target before acking`() {
        // After Gate 1 extraction, seek drain lives inside performT14Rite.
        val source = readSessionSource().replace("\r\n", "\n")
        val riteBody = extractPerformT14RiteBody(source)
        val drainIdx = riteBody.indexOf("pendingSeek.set(null)")
        val ackIdx = riteBody.indexOf("ack.complete(T14Result.Success)")
        assertTrue("performT14Rite must drain _seekTargetFrame (§Audit.A1 seek-after-cut)",
            drainIdx >= 0)
        assertTrue("seek drain must precede ack.complete(Success)", drainIdx < ackIdx)
    }

    @Test
    fun `T14 gate reads native gen via getIntegrityCrcs index 6`() {
        // After Gate 1 extraction, integrity reset lives inside performT14Rite.
        val source = readSessionSource().replace("\r\n", "\n")
        val riteBody = extractPerformT14RiteBody(source)
        assertTrue("performT14Rite must call getIntegrityCrcs",
            riteBody.contains("getIntegrityCrcs()"))
        // Whole Witness G5 (R10): the raw magic index 6 was replaced by the named
        // constant NativeIntegritySnapshot.IDX_LIVE_GENERATION (== 6; renamed from
        // IDX_CHECKPOINT_GENERATION at Whole Witness G6, which introduced a second,
        // distinct generation index (9) for ledger-lookup coherence). Guard pins the
        // named constant — the semantic LIVE-generation index, not a bare literal,
        // and not the ledger-lookup index (9) T14 gen-sync must never read.
        assertTrue("performT14Rite must read the live-generation index (via IDX_LIVE_GENERATION)",
            riteBody.contains("IDX_LIVE_GENERATION"))
        assertTrue("performT14Rite must slave ledger via resetIntegrityCrcsToGeneration",
            riteBody.contains("resetIntegrityCrcsToGeneration"))
    }

    /**
     * Whole Witness G6 (Logis P0 closure): the load-bearing regression guard for the
     * generation-coherent snapshot fix. `buildIntegrity`'s ledger lookup MUST key on the
     * SNAPSHOT generation (`snap.generationForLedgerLookup`, index 9 — coherent with the
     * snapshot's own bytes/crc), NEVER on the LIVE generation (`snap.liveGeneration`,
     * index 6). Keying on the live generation reopens the false-MISMATCH-on-seek the whole
     * G6 gate exists to close (a fresh generation paired with stale checkpoint bytes hits an
     * unrelated ledger entry → false corruption verdict on a bit-perfect stream).
     *
     * `buildIntegrity` is a local `fun` — untestable via reflection — so this is a
     * source-pin (same pattern as the T14-gate guards above). A future edit reverting the
     * fix line to `snap.liveGeneration`, or adding a lookup keyed on the live generation,
     * fails here loudly. The mechanism itself is proven non-vacuously by
     * TrueMirrorGate2Test.g6t3; this guards the actual production WIRING.
     */
    @Test
    fun `buildIntegrity keys ledger lookup on snapshot generation, never the live generation`() {
        val source = readSessionSource().replace("\r\n", "\n")
        // The single load-bearing binding: the lookup generation comes from the coherent
        // snapshot generation (index 9), stamped inside the seqlock with the bytes it pairs.
        assertTrue(
            "buildIntegrity must bind the lookup generation from snap.generationForLedgerLookup " +
                "(the coherent snapshot gen) — reverting this to snap.liveGeneration reopens the " +
                "false-MISMATCH-on-seek bug",
            source.contains("val checkpointGeneration = snap.generationForLedgerLookup"),
        )
        // Belt-and-braces: no ledger.lookup anywhere may be keyed on the live generation.
        assertFalse(
            "no ledger.lookup may key on snap.liveGeneration — that is the exact bug shape " +
                "(fresh gen vs stale bytes → unrelated ledger hit → false MISMATCH)",
            source.contains("ledger.lookup(snap.liveGeneration") ||
                source.contains(".lookup(snap.liveGeneration"),
        )
    }

    // ─── 5. stop() drains both slots ───────────────────────────────────────────

    @Test
    fun `stop drains both T14 slots before setting stopRequested`() {
        val source = readSessionSource().replace("\r\n", "\n")
        val stopStart = source.indexOf("override fun stop()")
        assertTrue("stop() must exist", stopStart >= 0)
        // Locate the closing brace of stop().
        val braceOpen = source.indexOf("{", stopStart)
        // Walk forward balancing braces to find the matching close.
        var depth = 0
        var i = braceOpen
        while (i < source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) break
                }
            }
            i++
        }
        val stopBody = source.substring(stopStart, i + 1)

        val queuedDrainIdx = stopBody.indexOf("_t14Request.getAndSet(null)")
        val inflightDrainIdx = stopBody.indexOf("_inFlightRequest?.ack?.complete")
        val stopFlagIdx = stopBody.indexOf("stopRequested = true")

        assertTrue("stop() must drain _t14Request queued slot", queuedDrainIdx >= 0)
        assertTrue("stop() must drain _inFlightRequest active slot", inflightDrainIdx >= 0)
        assertTrue("stop() must set stopRequested", stopFlagIdx >= 0)
        assertTrue("queued-slot drain must precede stopRequested=true",
            queuedDrainIdx < stopFlagIdx)
        assertTrue("in-flight-slot drain must precede stopRequested=true",
            inflightDrainIdx < stopFlagIdx)
    }

    @Test
    fun `stop uses Wedged session terminating as the ack completion reason`() {
        val source = readSessionSource()
        assertTrue("stop() must use 'session terminating' as Wedged reason",
            source.contains("T14Result.Wedged("))
        assertTrue("stop() must use 'session terminating' as the reason string",
            source.contains("\"session terminating\""))
    }
}
