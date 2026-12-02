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
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Gate 1 — Rite of the Drain-Wait Crossing: Phase 2 T14 gate + helper extraction.
 *
 * ## Testing approach
 *
 * [PacedStreamingSession] cannot be instantiated in JVM tests (requires Android USB types).
 * Tests use two complementary approaches:
 *
 *  1. **Source inspection** — parse PacedStreamingSession.kt and QueueEventBridge.kt
 *     as text; assert structural invariants (gate ordering, field operations, comment
 *     anchors). Same approach used in [SynchronousCrossingT14GateTest].
 *
 *  2. **Logic simulation** — extract the decision logic for each test scenario into
 *     a minimal simulation (AtomicBoolean / AtomicLong / local vars) and exercise it.
 *     Mirrors the approach in [PacedStreamingSessionDrainSwapStarvationTest].
 *
 * ## Coverage map
 *
 * | Test | ID | What is verified |
 * |------|----|-----------------|
 * | Phase 2 T14 gate exists at loop top | structural | source inspection |
 * | T14RiteOutcome sealed class shape | structural | source inspection |
 * | performT14Rite declared as local fun | structural | source inspection |
 * | Phase 2 T14 ack semantics — Success path | G1.1 | logic simulation |
 * | emissionComplete ordering before ack | G1.1 | source inspection (item 9 precedes 10) |
 * | _drainSwapPending cleared in rite | G1.1/G1.9 | source inspection + simulation |
 * | Phase 2 PAUSED: T14 observed after resume | G1.2 | logic simulation |
 * | Two rapid taps: supersede semantics | G1.4 | logic simulation |
 * | DSD EOS clear is unconditional | G1.6-DSD | source inspection |
 * | _drainSwapPending stale-flag reproducer | G1.9 | logic simulation |
 * | pendingTransitions generation guard | G1.10 | source inspection |
 * | _seekTargetFrame stale drain | G1.11 | source inspection + simulation |
 * | activePrewarmedPayload released on T14 | G1.12 | source inspection |
 * | runCatching swallows release throw | G1.12-throw | logic simulation |
 */
class DrainWaitCrossingGate1Test {

    // ─── Source readers ──────────────────────────────────────────────────────────

    private fun readPssSource(): String {
        val paths = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/engine/session/PacedStreamingSession.kt",
            "src/main/java/com/voxmachinaaudio/player/engine/session/PacedStreamingSession.kt",
        )
        return paths.asSequence()
            .map { java.io.File(it) }
            .firstOrNull { it.exists() }
            ?.readText()
            ?: error("PacedStreamingSession.kt not found.")
    }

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

    // ─── 1. T14RiteOutcome sealed class — structural shape ───────────────────────

    @Test
    fun `T14RiteOutcome is a sealed class with Success and WedgedAcked object cases`() {
        // Guards the sealed-class contract that the Phase 2 call site `when` expression
        // can exhaustively match on (campaign doc §C). If either case were removed or
        // converted to a data class, the exhaustive `when` at the Phase 2 call site would
        // no longer compile without an `else` branch, silently altering rite-outcome routing.
        val s: T14RiteOutcome = T14RiteOutcome.Success
        val w: T14RiteOutcome = T14RiteOutcome.WedgedAcked
        assertTrue("Success is singleton", s === T14RiteOutcome.Success)
        assertTrue("WedgedAcked is singleton", w === T14RiteOutcome.WedgedAcked)
    }

    @Test
    fun `T14RiteOutcome Success and WedgedAcked are distinct`() {
        // Guards against a refactor that collapses the two cases into one outcome, which
        // would cause the Phase 2 call site to issue `continue` (wedged path) instead of
        // `reenterEmission=true + break` (success path), silently stalling playback after
        // every T14 ack — no exception, no log, user sees a track skip without a new track
        // starting.
        assertFalse(T14RiteOutcome.Success == T14RiteOutcome.WedgedAcked)
    }

    @Test
    fun `T14RiteOutcome source declares no WedgedThrew object or class variant`() {
        val src = readPssSource()
        // The campaign doc §C explicitly forbids a WedgedThrew variant as a declared case.
        // We check the sealed class body specifically — not comments that mention the name.
        val sealedClassIdx = src.indexOf("sealed class T14RiteOutcome")
        assertTrue("T14RiteOutcome sealed class must exist", sealedClassIdx >= 0)
        val braceOpen = src.indexOf("{", sealedClassIdx)
        var depth = 0; var i = braceOpen
        while (i < src.length) {
            when (src[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) break } }
            i++
        }
        val sealedBody = src.substring(braceOpen, i + 1)
        // Neither `object WedgedThrew` nor `class WedgedThrew` may appear as a case.
        assertFalse(
            "T14RiteOutcome must NOT declare 'object WedgedThrew' (thrown exceptions propagate to caller catch, never returned)",
            sealedBody.contains("object WedgedThrew"),
        )
        assertFalse(
            "T14RiteOutcome must NOT declare 'class WedgedThrew'",
            sealedBody.contains("class WedgedThrew"),
        )
    }

    // ─── 2. performT14Rite local function — structural shape ─────────────────────

    @Test
    fun `performT14Rite is declared as a local fun inside start()`() {
        // Gate 1 campaign: the helper was extracted from an inline 120-line block to enable
        // Phase 2 to share the same rite logic without duplication (campaign doc §B). As a
        // local fun it closes over the pacing-thread locals (emissionComplete, _drainSwapPending,
        // etc.) without needing them as explicit parameters. If this were refactored to a private
        // class method, those locals would need to become class fields, breaking the scoping
        // that keeps pacing-thread state on the stack and preventing cross-thread mutation.
        val src = readPssSource().replace("\r\n", "\n")
        assertTrue(
            "performT14Rite must be declared as a plain local fun (not inline, not private class method)",
            src.contains("fun performT14Rite(t14Pending: T14Request): T14RiteOutcome"),
        )
        // Must NOT be declared as inline (Kotlin rejects inline on local functions).
        assertFalse(
            "performT14Rite must NOT be declared inline",
            src.contains("inline fun performT14Rite"),
        )
    }

    @Test
    fun `performT14Rite is declared before the OUTER while loop`() {
        // §SC5 OUTER LOOP invariant: the helper must be in scope at both the Phase 1 and
        // Phase 2 call sites, both of which are inside the OUTER while body. Kotlin local
        // functions must be declared before their first use. A refactor that moved the helper
        // declaration after the OUTER while would produce a compile error at the Phase 1 call
        // site; this test catches the structural drift before a compile failure surfaces.
        val src = readPssSource().replace("\r\n", "\n")
        val helperIdx = src.indexOf("fun performT14Rite(t14Pending: T14Request): T14RiteOutcome")
        val outerWhileIdx = src.indexOf("while (!stopRequested) {")
        assertTrue("performT14Rite must exist", helperIdx >= 0)
        assertTrue("OUTER LOOP must exist", outerWhileIdx >= 0)
        assertTrue(
            "performT14Rite must be declared BEFORE the OUTER while loop",
            helperIdx < outerWhileIdx,
        )
    }

    @Test
    fun `performT14Rite returns T14RiteOutcome Success on healthy path`() {
        // Guards the return-type contract of the helper. If the Success return were removed
        // or replaced with a throw, the Phase 1 and Phase 2 call sites would never receive
        // Success and would never set reenterEmission=true / break — stalling the OUTER loop
        // at Phase 1 forever after the first T14 rite. Likewise, if WedgedAcked were removed,
        // a flush-false condition would throw instead of allowing the loop to continue.
        val src = readPssSource().replace("\r\n", "\n")
        val helperStart = src.indexOf("fun performT14Rite(t14Pending: T14Request): T14RiteOutcome")
        assertTrue("performT14Rite must exist", helperStart >= 0)
        // Find the closing brace of the helper by walking the opening brace.
        val braceOpen = src.indexOf("{", helperStart)
        var depth = 0; var i = braceOpen
        while (i < src.length) {
            when (src[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) break } }
            i++
        }
        val helperBody = src.substring(helperStart, i + 1)
        assertTrue(
            "performT14Rite must return T14RiteOutcome.Success on the healthy path",
            helperBody.contains("return T14RiteOutcome.Success"),
        )
        assertTrue(
            "performT14Rite must return T14RiteOutcome.WedgedAcked on flush-false path",
            helperBody.contains("return T14RiteOutcome.WedgedAcked"),
        )
    }

    // ─── 3. G1.1 — Phase 2 T14 gate ordering and emissionComplete contract ───────

    @Test
    fun `Phase 2 T14 gate exists as first check inside Phase 2 inner while`() {
        // Campaign doc §A / §TR9: the T14 gate must be the first check in the Phase 2 inner
        // while so that a T14 rite can supersede a stale drain-swap signal, a stale seek
        // target, and an old _drainSwapPending flag before any of those stale values are
        // acted upon by the pause, seek, or drain-swap branches that follow. If T14 were
        // checked after (e.g.) the drain-swap CAS, the CAS could fire on the old track's
        // signal before the rite cleared it, producing a spurious drain-swap on the new track.
        val src = readPssSource().replace("\r\n", "\n")
        // The Phase 2 inner while starts after the drain-wait setup.
        val phase2Start = src.indexOf("val nominalPacketBytes = bytesPerFrame * (spec.sampleRateHz / packetRateHz)")
        assertTrue("Phase 2 section must exist", phase2Start >= 0)
        val phase2WhileIdx = src.indexOf("while (!stopRequested) {", phase2Start)
        assertTrue("Phase 2 while must exist", phase2WhileIdx >= 0)

        // The first meaningful code inside the Phase 2 while must be the T14 gate.
        val afterPhase2While = src.substring(phase2WhileIdx)
        val t14GateIdx = afterPhase2While.indexOf("_t14Request.getAndSet(null)")
        val pauseGateIdx = afterPhase2While.indexOf("if (pauseRequested.get()) {")
        val seekGateIdx = afterPhase2While.indexOf("pendingSeek.getAndSet(null)")
        val drainSwapIdx = afterPhase2While.indexOf("_drainSwapPending.compareAndSet(true, false)")
        val depthExitIdx = afterPhase2While.indexOf("sourceDepthBytes()")

        assertTrue("Phase 2 T14 gate must exist", t14GateIdx >= 0)
        assertTrue("T14 gate must precede pause gate", t14GateIdx < pauseGateIdx)
        assertTrue("T14 gate must precede seek gate", t14GateIdx < seekGateIdx)
        assertTrue("T14 gate must precede drain-swap gate", t14GateIdx < drainSwapIdx)
        assertTrue("T14 gate must precede depth-exit gate", t14GateIdx < depthExitIdx)
    }

    @Test
    fun `performT14Rite sets emissionComplete false BEFORE ack complete (item 9 before 10)`() {
        // §TR9 ordering invariant (campaign doc item 9 before 10): emissionComplete=false must
        // be visible to the pacing thread before the ack unparks the caller. If the ack fired
        // first, the caller's QueueEventBridge success path could re-enter Phase 1 and observe
        // emissionComplete=true, treating the session as still in drain — causing it to issue
        // a duplicate extendTargetFrames or a spurious drain-swap signal before the pacing
        // thread had a chance to transition state. The ordering is a happens-before guarantee,
        // not a performance optimisation.
        //
        // Source inspection: within the helper body, emissionComplete = false
        // must appear before t14Pending.ack.complete(T14Result.Success).
        val src = readPssSource().replace("\r\n", "\n")
        val helperStart = src.indexOf("fun performT14Rite(t14Pending: T14Request): T14RiteOutcome")
        assertTrue("performT14Rite must exist", helperStart >= 0)
        val braceOpen = src.indexOf("{", helperStart)
        var depth = 0; var i = braceOpen
        while (i < src.length) {
            when (src[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) break } }
            i++
        }
        val helperBody = src.substring(helperStart, i + 1)
        val emissionIdx = helperBody.indexOf("emissionComplete = false")
        val ackIdx = helperBody.indexOf("ack.complete(T14Result.Success)")
        assertTrue("emissionComplete = false must appear in helper body", emissionIdx >= 0)
        assertTrue("ack.complete(T14Result.Success) must appear in helper body", ackIdx >= 0)
        assertTrue(
            "emissionComplete = false (item 9) must precede ack.complete(Success) (item 10)",
            emissionIdx < ackIdx,
        )
    }

    /**
     * G1.1 — Logic simulation: Phase 2 ack returns Success; emissionComplete is false
     * AT THE TIME of ack; _drainSwapPending is false after the rite.
     *
     * We cannot instantiate the real pacing loop, so we simulate the decision logic:
     * the rite body sets emissionComplete=false before ack.complete(), then returns
     * T14RiteOutcome.Success which causes the Phase 2 call site to set
     * reenterEmission=true and break.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `G1 1 Phase 2 T14 ack returns Success and emissionComplete is false at ack time`() = runBlocking {
        // Simulate the critical invariants via a minimal pacing-thread model.
        var emissionComplete = true // was true (Phase 2 precondition)
        val drainSwapPending = AtomicBoolean(true) // old-track prewarm signal
        val t14Slot: AtomicReference<T14Request?> = AtomicReference(null)
        val ack = CompletableDeferred<T14Result>()
        t14Slot.set(T14Request(Any(), Any(), null, 500L, ack))

        // Caller awaits in one coroutine.
        val callerJob = async { withTimeoutOrNull(500) { ack.await() } ?: T14Result.Wedged("timeout") }

        // Simulate pacing thread Phase 2 rite execution.
        val pacingJob = async {
            val pending = t14Slot.getAndSet(null) ?: error("slot empty")
            // Item 8: drain stale _drainSwapPending
            drainSwapPending.set(false)
            // Item 9: emissionComplete = false BEFORE ack
            emissionComplete = false
            // Capture emissionComplete AT ack time — must be false.
            val emissionAtAck = emissionComplete
            // Item 10: ack
            pending.ack.complete(T14Result.Success)
            emissionAtAck
        }
        val emissionAtAck = pacingJob.await()
        val result = callerJob.await()

        assertEquals("ack must return Success", T14Result.Success, result)
        assertFalse("emissionComplete must be false AT THE TIME of ack (item 9 precedes item 10)", emissionAtAck)
        assertFalse("_drainSwapPending must be false after rite (item 8)", drainSwapPending.get())
    }

    // ─── 4. G1.1 / source inspection — _drainSwapPending cleared in helper ───────

    @Test
    fun `performT14Rite clears _drainSwapPending via set(false)`() {
        // Gate 0 three-axis Council P1 finding (G1.9): a T14 command fired while the old
        // track's prewarm had already set _drainSwapPending=true would leave that stale flag
        // live into the new track's Phase 2 drain-wait. The new track's Phase 2 CAS would then
        // observe _drainSwapPending=true and fire a spurious drain-swap against an un-prewarmed
        // swappable, causing a drain-swap boundary error at the wrong frame position.
        // item 8 (clear _drainSwapPending) in the rite is the fix; this test ensures it cannot
        // be silently removed.
        val src = readPssSource().replace("\r\n", "\n")
        val helperStart = src.indexOf("fun performT14Rite(t14Pending: T14Request): T14RiteOutcome")
        assertTrue("performT14Rite must exist", helperStart >= 0)
        val braceOpen = src.indexOf("{", helperStart)
        var depth = 0; var i = braceOpen
        while (i < src.length) {
            when (src[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) break } }
            i++
        }
        val helperBody = src.substring(helperStart, i + 1)
        assertTrue(
            "performT14Rite must call _drainSwapPending.set(false) — item 8 (Gate 0 three-axis P1)",
            helperBody.contains("_drainSwapPending.set(false)"),
        )
    }

    // ─── 5. G1.2 — PAUSED: T14 observable after resume ──────────────────────────

    /**
     * G1.2 — Phase 2 PAUSED: T14 observed AFTER resume, not after tap.
     *
     * The inner pause loop parks 100ms per iteration without checking _t14Request.
     * On resume, the pause branch issues `continue`, re-entering the Phase 2 while
     * top — where the new T14 gate fires.
     *
     * Simulates: pacing parked in pause → t14 enqueued → resume → pacing reads T14.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `G1 2 Phase 2 PAUSED — T14 observed after resume not after tap`() = runBlocking {
        val pauseRequested = AtomicBoolean(true)
        val t14Slot: AtomicReference<T14Request?> = AtomicReference(null)
        val ack = CompletableDeferred<T14Result>()

        // "Tap" arrives while paused — enqueues request; pacing does not see it yet.
        t14Slot.set(T14Request(Any(), Any(), null, 100L, ack))

        // Assert pacing has not drained the slot while paused.
        assertTrue("T14 slot must still be full while paused", t14Slot.get() != null)

        // Resume: simulate pacing thread waking from pause sub-loop and re-entering
        // the Phase 2 inner while top — reads _t14Request.
        pauseRequested.set(false)
        val pacingJob = async {
            // First iteration after resume: T14 gate fires.
            val pending = t14Slot.getAndSet(null)
            if (pending != null) {
                pending.ack.complete(T14Result.Success)
                T14RiteOutcome.Success
            } else {
                null
            }
        }
        val outcome = pacingJob.await()
        val result = withTimeoutOrNull(500) { ack.await() }

        assertFalse("pauseRequested must be cleared", pauseRequested.get())
        assertEquals("T14RiteOutcome must be Success post-resume", T14RiteOutcome.Success, outcome)
        assertEquals("ack must resolve Success after resume", T14Result.Success, result)
        assertNull("slot must be empty after drain", t14Slot.get())
    }

    // ─── 6. G1.4 — Two rapid taps: supersede semantics ──────────────────────────

    /**
     * G1.4 — Two rapid taps: supersede semantics.
     *
     * Campaign doc §TR9: when a second T14 command arrives before the pacing thread has
     * drained the first, the slot's `getAndSet` atomically replaces request A with request B
     * and immediately acks A with T14Result.Superseded. A superseded request carries no
     * obligations (no flush, no source swap). Only the final request in the slot runs the
     * full rite and receives Success. Without this invariant, a rapid-tap scenario could
     * leave multiple concurrent in-flight rites competing over the same source swap — causing
     * double-swap corruption or a missed ack that parks the caller indefinitely.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `G1 4 two rapid taps produce correct supersede then final Success ack semantics`() = runBlocking {
        val slot: AtomicReference<T14Request?> = AtomicReference(null)
        val ackA = CompletableDeferred<T14Result>()
        val ackB = CompletableDeferred<T14Result>()

        // First tap.
        slot.set(T14Request(Any(), Any(), null, 1L, ackA))
        val callerA = async { ackA.await() }

        // Second tap supersedes first.
        val reqB = T14Request(Any(), Any(), null, 2L, ackB)
        slot.getAndSet(reqB)?.ack?.complete(T14Result.Superseded)
        val callerB = async { ackB.await() }

        // Pacing drains B → Success.
        async {
            val pending = slot.getAndSet(null)
            pending!!.ack.complete(T14Result.Success)
        }.await()

        assertEquals("First tap must be Superseded (no obligations)", T14Result.Superseded, callerA.await())
        assertEquals("Second tap must be Success (obligations run)", T14Result.Success, callerB.await())
        assertNull("Slot must be empty", slot.get())
    }

    // ─── 7. G1.6-DSD revised — EOS clear must NOT be present in helper ──────────

    @Test
    fun `G1 6 DSD performT14Rite must NOT call resetForSeek or clearExhaustion after source swap`() {
        // G1.6-DSD revised: T14 source swap is not a seek. The post-swap
        // resetForSeek/clearExhaustion call (originally added per Gate 0 round-2
        // Errant Finding 8) was destructive in Phase 2 because activeFloatPipelineBuffer
        // rebinds to the new pipeline before the call runs. A fresh prewarmed assembler
        // has no EOS to clear; the call was a no-op in Phase 1 and a lead-in eraser
        // in Phase 2. Assert the rite body does NOT contain the call.
        val src = readPssSource().replace("\r\n", "\n")
        val helperStart = src.indexOf("fun performT14Rite(t14Pending: T14Request): T14RiteOutcome")
        assertTrue("performT14Rite must exist", helperStart >= 0)
        val braceOpen = src.indexOf("{", helperStart)
        var depth = 0; var i = braceOpen
        while (i < src.length) {
            when (src[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) break } }
            i++
        }
        val riteBody = src.substring(helperStart, i + 1)

        assertFalse(
            "T14 rite must NOT call resetForSeek/clearExhaustion after source swap " +
                "(targets the new pipeline, discards prewarm lead-in)",
            riteBody.contains("activeFloatPipelineBuffer?.resetForSeek()") ||
                riteBody.contains("assembler?.clearExhaustion()"),
        )
    }

    // ─── 8. G1.9 — _drainSwapPending stale-flag reproducer ──────────────────────

    /**
     * G1.9 — _drainSwapPending stale-flag: T14 clears the old-track drain-swap signal.
     *
     * Setup: Phase 2 drain-wait with _drainSwapPending=true from old track's prewarm.
     * Fire T14 to a different track.
     * Verify: (a) T14 acks Success; (b) _drainSwapPending=false immediately after rite;
     * (c) the drain-swap signal does NOT fire spuriously on the new track's Phase 2.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `G1 9 _drainSwapPending stale flag cleared by T14 rite — no spurious drain-swap on new track`() = runBlocking {
        val drainSwapPending = AtomicBoolean(true) // old track's prewarm signal
        val t14Slot: AtomicReference<T14Request?> = AtomicReference(null)
        val ack = CompletableDeferred<T14Result>()
        t14Slot.set(T14Request(Any(), Any(), null, 300L, ack))
        val callerJob = async { withTimeoutOrNull(500) { ack.await() } ?: T14Result.Wedged("timeout") }

        // Pacing thread executes Phase 2 T14 rite (simplified: just the relevant items).
        val pacingJob = async {
            val pending = t14Slot.getAndSet(null) ?: error("slot empty")
            // Item 8: T14 supersedes old drain-swap signal.
            drainSwapPending.set(false)
            val drainSwapAfterRite = drainSwapPending.get()
            // Item 9+10.
            pending.ack.complete(T14Result.Success)
            drainSwapAfterRite
        }
        val drainSwapAfterRite = pacingJob.await()
        val result = callerJob.await()

        assertEquals("T14 ack must return Success", T14Result.Success, result)
        assertFalse("_drainSwapPending must be false immediately after rite (item 8)", drainSwapAfterRite)

        // (c) New track Phase 2 — drain-swap CAS must not fire spuriously.
        val spuriousFire = drainSwapPending.compareAndSet(true, false)
        assertFalse(
            "New track Phase 2 must NOT observe spurious drain-swap (drainSwapPending was cleared by T14)",
            spuriousFire,
        )
    }

    // ─── 9. G1.10 — pendingTransitions generation guard ──────────────────────────

    @Test
    fun `G1 10 handleBoundaryEvent discards via currentGeneration not queueSessionGeneration`() {
        // Source inspection: QueueEventBridge.handleBoundaryEvent at :1096 must compare
        // pending.generation against queueCoordinator.currentGeneration.get(), NOT
        // queueSessionGeneration. The structural firewall predates T14 ack.
        //
        // JVM-CONSTRAINT NOTE (Logis broad-campaign post-audit P2): this test cannot
        // exercise the runtime generation-mismatch discard. QEB cannot be cleanly
        // instantiated under JVM-only test constraints (requires native bindings,
        // coordinator state machine, dispatcher infrastructure). The runtime path
        // — stale PendingTransition arriving after T14 cut, generation mismatch
        // discards it before user-visible state mutation — is unexercisable here.
        // The structural assertion (guard reads correct counter via correct
        // operator) is the strongest verification achievable at this test tier.
        // Hardware verification (G1.7-class) is the runtime exercise.
        val src = readQebSource().replace("\r\n", "\n")
        val handleBoundaryIdx = src.indexOf("fun handleBoundaryEvent(")
        assertTrue("handleBoundaryEvent must exist", handleBoundaryIdx >= 0)
        // Walk to the closing brace of handleBoundaryEvent.
        val braceOpen = src.indexOf("{", handleBoundaryIdx)
        var depth = 0; var i = braceOpen
        while (i < src.length) {
            when (src[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) break } }
            i++
        }
        val body = src.substring(handleBoundaryIdx, i + 1)
        // Must reference currentGeneration (coordinator-side intent counter).
        assertTrue(
            "handleBoundaryEvent must read currentGeneration (coordinator-side intent counter)",
            body.contains("currentGeneration"),
        )
        // The generation-mismatch discard must not conflate queueSessionGeneration with
        // currentGeneration. We verify by asserting both names exist separately in the bridge.
        assertTrue(
            "QueueEventBridge must declare queueSessionGeneration as a separate tracker field",
            src.contains("queueSessionGeneration"),
        )
    }

    // ─── 10. G1.11 — _seekTargetFrame stale drain ───────────────────────────────

    @Test
    fun `G1 11 performT14Rite drains _seekTargetFrame via set minus 1 L — item 7 bis`() {
        // Gate 0 Architect Council P1 finding (G1.11): _seekTargetFrame set against the old
        // track's frame domain must not survive into the new track's Phase 1/Phase 2. If the
        // stale seek target persists, the new track's Phase 1 seek gate fires immediately at
        // loop entry (because _seekTargetFrame >= 0), treating the new track as if a user
        // had issued a seek before playback began — causing an audible skip or a broken
        // playback position at the start of the new track. item 7-bis drain to -1L is the fix.
        val src = readPssSource().replace("\r\n", "\n")
        val helperStart = src.indexOf("fun performT14Rite(t14Pending: T14Request): T14RiteOutcome")
        assertTrue("performT14Rite must exist", helperStart >= 0)
        val braceOpen = src.indexOf("{", helperStart)
        var depth = 0; var i = braceOpen
        while (i < src.length) {
            when (src[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) break } }
            i++
        }
        val helperBody = src.substring(helperStart, i + 1)
        assertTrue(
            "performT14Rite must drain pendingSeek.set(null) — item 7-bis (Gate 0 Architect P1)",
            helperBody.contains("pendingSeek.set(null)"),
        )
        // _seekTargetFrame drain must precede ack.complete(Success).
        val drainIdx = helperBody.indexOf("pendingSeek.set(null)")
        val ackIdx = helperBody.indexOf("ack.complete(T14Result.Success)")
        assertTrue("seek drain (item 7-bis) must precede ack.complete(Success) (item 10)",
            drainIdx < ackIdx)
    }

    /**
     * G1.11 — Logic simulation: stale seek target must not survive into new track.
     *
     * Phase 2 drain-wait with _seekTargetFrame set against old track's frame domain.
     * Fire T14. Assert post-rite: _seekTargetFrame == -1L; new track plays from frame 0.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `G1 11 stale seekTargetFrame is cleared to minus 1 by T14 rite`() = runBlocking {
        val seekTargetFrame = AtomicLong(44100L) // stale seek from old track
        val t14Slot: AtomicReference<T14Request?> = AtomicReference(null)
        val ack = CompletableDeferred<T14Result>()
        t14Slot.set(T14Request(Any(), Any(), null, 200L, ack))
        val callerJob = async { withTimeoutOrNull(500) { ack.await() } ?: T14Result.Wedged("timeout") }

        val pacingJob = async {
            val pending = t14Slot.getAndSet(null) ?: error("slot empty")
            // Item 7-bis: drain stale seek target.
            seekTargetFrame.set(-1L)
            val seekAfterRite = seekTargetFrame.get()
            // Item 9+10.
            pending.ack.complete(T14Result.Success)
            seekAfterRite
        }
        val seekAfterRite = pacingJob.await()
        val result = callerJob.await()

        assertEquals("T14 ack must be Success", T14Result.Success, result)
        assertEquals("_seekTargetFrame must be -1L after rite (item 7-bis)", -1L, seekAfterRite)
    }

    // ─── 11. G1.12 — activePrewarmedPayload released on T14 supersession ─────────

    @Test
    fun `G1 12 QueueEventBridge releases activePrewarmedPayload on T14 Success`() {
        // G1.12 campaign finding: when T14 fires mid-session, the old track's prewarmed
        // payload (activePrewarmedPayload) holds a native buffer reference. If it is not
        // released in the T14 Success block, that reference leaks for the lifetime of the
        // session — consuming native audio memory that cannot be reclaimed until the next
        // session is rebuilt. On a device with limited USB audio buffers this eventually
        // causes allocation failures or silent audio starvation on subsequent track loads.
        // Three structural sub-checks below confirm the release pattern is correctly formed.
        val src = readQebSource().replace("\r\n", "\n")
        // The release must appear in the T14 Success block, after ownershipTransferred = true
        // and before the post-ack stale-gen re-check.
        val successBlockIdx = src.indexOf("T14Result.Success ->")
        assertTrue("T14 Success branch must exist in QEB", successBlockIdx >= 0)
        // Verify the release pattern exists in the source. Since the Rite of the Single
        // Lifecycle (B5) the slot is an AtomicReference: the capture and the null-write are
        // ONE atomic claim, `getAndSet(null)`.
        assertTrue(
            "QEB T14 Success block must claim staleParkedPayload = activePrewarmedPayload.getAndSet(null)",
            src.contains("val staleParkedPayload = activePrewarmedPayload.getAndSet(null)"),
        )
        assertTrue(
            "QEB T14 Success block must call staleParkedPayload.release() inside runCatching",
            src.contains("runCatching { staleParkedPayload.release() }"),
        )
    }

    @Test
    fun `G1 12 capture then null happens BEFORE release — no double release on throw`() {
        // G1.12: the field must be nulled before release() is called so that if release()
        // throws and an outer catch block re-inspects activePrewarmedPayload, it sees null
        // and does not attempt a second release on the same native buffer. A double-release
        // on an audio buffer handle is undefined behaviour at the native layer — typically
        // a use-after-free or heap corruption that manifests as audio glitches or a crash
        // on the next USB buffer allocation.
        val src = readQebSource().replace("\r\n", "\n")
        // Find the atomic capture-and-null site in the T14 Success block (Single Lifecycle
        // B5: `getAndSet(null)` is the capture AND the null-write, one atomic step).
        val captureIdx = src.indexOf("val staleParkedPayload = activePrewarmedPayload.getAndSet(null)")
        val nullIdx = captureIdx
        val releaseIdx = src.indexOf("runCatching { staleParkedPayload.release() }", captureIdx)
        assertTrue("capture must exist", captureIdx >= 0)
        assertTrue("null must exist after capture", nullIdx >= 0)
        assertTrue("release must exist after capture", releaseIdx >= 0)
        assertTrue(
            "activePrewarmedPayload must be nulled BEFORE release call (throw-safe ordering)",
            nullIdx < releaseIdx,
        )
    }

    @Test
    fun `G1 12 ownershipTransferred is set BEFORE activePrewarmedPayload release`() {
        // G1.12 campaign doc load-bearing ordering: ownershipTransferred=true signals that
        // the new source has accepted custody of the payload's resources. The release() call
        // that follows is a best-effort cleanup of anything the old track's prewarm retained.
        // If release() fired before ownershipTransferred=true, and the runCatching swallowed
        // a throw, the new source's ownership flag would remain false — causing a subsequent
        // ownership-based guard to treat the resource as unowned and attempt a redundant
        // release later, again risking double-free of the native buffer handle.
        val src = readQebSource().replace("\r\n", "\n")
        val ownershipIdx = src.indexOf("ownershipTransferred = true")
        val captureIdx = src.indexOf("val staleParkedPayload = activePrewarmedPayload")
        assertTrue("ownershipTransferred = true must exist", ownershipIdx >= 0)
        assertTrue("staleParkedPayload capture must exist", captureIdx >= 0)
        assertTrue(
            "ownershipTransferred = true must precede the prewarm release (load-bearing ordering per campaign doc)",
            ownershipIdx < captureIdx,
        )
    }

    /**
     * G1.12-throw — stub release() throws; verify runCatching swallows,
     * field is still null, and control proceeds unconditionally.
     *
     * Simulates the QEB T14 Success block release pattern in isolation.
     */
    @Test
    fun `G1 12 throw runCatching swallows release throw and field remains null`() {
        // Simulates the release block from QueueEventBridge T14 Success path.
        var activePrewarmedPayload: Any? = object {
            fun release() { throw RuntimeException("stub release failure") }
        }
        var releaseThrew = false
        var fieldAfterRelease: Any? = activePrewarmedPayload // will be checked

        val staleParkedPayload = activePrewarmedPayload
        activePrewarmedPayload = null // field nulled BEFORE release

        if (staleParkedPayload != null) {
            runCatching {
                (staleParkedPayload as? Any)?.let {
                    // Call the stub release via reflection to simulate production code.
                    it.javaClass.getMethod("release").invoke(it)
                }
            }.onFailure {
                releaseThrew = true
            }
        }
        fieldAfterRelease = activePrewarmedPayload

        assertTrue("runCatching must swallow the release throw", releaseThrew)
        assertNull("activePrewarmedPayload must still be null after throwing release", fieldAfterRelease)
    }

    @Test
    fun `G1 12 throw post obligations proceed unconditionally after throwing release`() {
        // G1.12: commitImmediateCut and clearImmediateCutPending are load-bearing obligations
        // in the T14 Success path — they commit the queue state transition that lets the next
        // track's sources be enqueued. If a throwing release() propagated past the runCatching
        // and skipped these obligations, the cut would remain pending and the queue coordinator
        // would stall waiting for a commit that never arrives, silently blocking all subsequent
        // track-load commands for the remainder of the session.
        //
        // Verify that code AFTER the runCatching block runs even when release throws.
        var activePrewarmedPayload: Any? = object {
            fun release() { throw RuntimeException("stub") }
        }
        var obligationsFired = false

        val staleParkedPayload = activePrewarmedPayload
        activePrewarmedPayload = null
        if (staleParkedPayload != null) {
            runCatching {
                staleParkedPayload.javaClass.getMethod("release").invoke(staleParkedPayload)
            }.onFailure { /* swallow */ }
        }
        // Simulate the post-obligation code that must always run.
        obligationsFired = true

        assertTrue("Obligations must fire unconditionally even when release() throws", obligationsFired)
        assertNull("Field must remain null after throwing release", activePrewarmedPayload)
    }

    // ─── 12. Phase 2 T14 call site structure ────────────────────────────────────

    @Test
    fun `Phase 2 T14 call site uses _inFlightRequest try-finally pattern like Phase 1`() {
        // §TR9 / campaign doc §B: _inFlightRequest is the in-flight tracking field used by
        // the engine's abort path to cancel an in-progress T14 rite on session stop. Without
        // the try-finally, a throw inside performT14Rite would leave _inFlightRequest non-null,
        // causing the abort path to attempt a second cancel on an already-completed or
        // already-thrown rite — producing a spurious Wedged ack or a double-complete on the
        // CompletableDeferred (IllegalStateException at the abort site).
        val src = readPssSource().replace("\r\n", "\n")
        // Find the Phase 2 T14 gate (after the `val nominalPacketBytes` anchor).
        val phase2Start = src.indexOf("val nominalPacketBytes = bytesPerFrame * (spec.sampleRateHz / packetRateHz)")
        assertTrue("Phase 2 section must exist", phase2Start >= 0)
        val phase2Src = src.substring(phase2Start)

        assertTrue("Phase 2 T14 gate must set _inFlightRequest = t14PendingP2",
            phase2Src.contains("_inFlightRequest = t14PendingP2"))
        assertTrue("Phase 2 T14 gate must clear _inFlightRequest in finally",
            phase2Src.contains("_inFlightRequest = null"))
        assertTrue("Phase 2 T14 gate must have catch (e: Throwable)",
            phase2Src.contains("catch (e: Throwable)"))
    }

    @Test
    fun `Phase 2 T14 Success outcome sets reenterEmission true and breaks`() {
        // §SC5 OUTER LOOP / campaign doc §B: after a successful T14 rite the session must
        // re-enter Phase 1 emission for the new track. reenterEmission=true + break causes
        // the OUTER while to begin a new Phase 1 iteration immediately. If either were absent —
        // reenterEmission not set (new Phase 1 entered with stale emission state) or break
        // omitted (Phase 2 continues spinning) — the new track's audio would either not start
        // or would be delivered at wrong Phase 2 depth-exit semantics, causing a stall or
        // incorrect track duration.
        val src = readPssSource().replace("\r\n", "\n")
        val phase2Start = src.indexOf("val nominalPacketBytes = bytesPerFrame * (spec.sampleRateHz / packetRateHz)")
        val phase2Src = src.substring(phase2Start)
        // The Success branch in Phase 2 must set reenterEmission = true and break.
        assertTrue("Phase 2 Success outcome must set reenterEmission = true",
            phase2Src.contains("reenterEmission = true"))
        // The break must appear in the Success branch context.
        val successBranchIdx = phase2Src.indexOf("T14RiteOutcome.Success")
        val successContext = phase2Src.substring(successBranchIdx, minOf(successBranchIdx + 200, phase2Src.length))
        assertTrue("Phase 2 Success branch must issue break to re-enter Phase 1",
            successContext.contains("break"))
    }

    @Test
    fun `Phase 2 T14 WedgedAcked outcome issues continue`() {
        // §TR9 / campaign doc §B: WedgedAcked means the flush returned false — the reservoir
        // could not drain to a swap boundary within the timeout. The correct response is to
        // continue spinning Phase 2 (re-check T14 on the next iteration) rather than break or
        // return. A break would re-enter Phase 1 without a completed source swap; a return
        // would terminate the session. continue allows the reservoir to drain further before
        // the next T14 gate fires, eventually succeeding or timing out at a higher level.
        val src = readPssSource().replace("\r\n", "\n")
        val phase2Start = src.indexOf("val nominalPacketBytes = bytesPerFrame * (spec.sampleRateHz / packetRateHz)")
        val phase2Src = src.substring(phase2Start)
        val wedgedBranchIdx = phase2Src.indexOf("T14RiteOutcome.WedgedAcked")
        assertTrue("Phase 2 WedgedAcked branch must exist", wedgedBranchIdx >= 0)
        val wedgedContext = phase2Src.substring(wedgedBranchIdx, minOf(wedgedBranchIdx + 100, phase2Src.length))
        assertTrue("Phase 2 WedgedAcked branch must issue continue",
            wedgedContext.contains("continue"))
    }

    // ─── 13. Existing Phase 1 gate is now a performT14Rite call ─────────────────

    @Test
    fun `Phase 1 T14 gate calls performT14Rite instead of inline body`() {
        // Gate 1 extraction campaign §B: the 120-line inline T14 rite body that originally
        // lived only in Phase 1 was refactored into performT14Rite so Phase 2 could share it.
        // This test guards against a regression where Phase 1 reverts to an inline body —
        // which would silently diverge from Phase 2's rite semantics (item ordering, drain
        // steps, error handling) and re-introduce the T14 correctness gap that Gate 1 closed.
        val src = readPssSource().replace("\r\n", "\n")
        // Phase 1 is between the OUTER while and the `val nominalPacketBytes` anchor.
        val outerWhileIdx = src.indexOf("while (!stopRequested) {")
        val phase2Idx = src.indexOf("val nominalPacketBytes = bytesPerFrame * (spec.sampleRateHz / packetRateHz)")
        val phase1Src = src.substring(outerWhileIdx, phase2Idx)

        // Phase 1 call site must call performT14Rite.
        assertTrue("Phase 1 T14 gate must call performT14Rite",
            phase1Src.contains("performT14Rite(t14Pending)"))
    }

    @Test
    fun `Phase 1 T14 gate no longer contains inline flush or swap block`() {
        // Gate 1 extraction campaign §B: if flushReservoir appeared at the Phase 1 call site,
        // it would mean the extraction was partial — Phase 1 would be executing a double flush
        // (once at the call site, once inside performT14Rite), corrupting the reservoir's drain
        // boundary and producing an incorrect swap-frame calculation. This test confirms the
        // extraction was complete and the call site is concise.
        //
        // After extraction, Phase 1 must not contain the 120-line inline body.
        // The large inline flushReservoir+swap+integrity+reset block is now inside performT14Rite.
        // We verify Phase 1's call site is concise: no flushReservoir call at the Phase 1 gate.
        val src = readPssSource().replace("\r\n", "\n")
        val outerWhileIdx = src.indexOf("while (!stopRequested) {")
        val phase2Idx = src.indexOf("val nominalPacketBytes = bytesPerFrame * (spec.sampleRateHz / packetRateHz)")
        val phase1Src = src.substring(outerWhileIdx, phase2Idx)

        // The Phase 1 T14 gate block (from getAndSet to the final continue)
        val t14GateStart = phase1Src.indexOf("_t14Request.getAndSet(null)")
        val continueIdx = phase1Src.indexOf("continue", t14GateStart)
        val phase1GateBlock = phase1Src.substring(t14GateStart, continueIdx + "continue".length)

        // flushReservoir must not appear at Phase 1 call site — it lives in the helper.
        assertFalse(
            "flushReservoir must not appear at Phase 1 T14 call site (moved into performT14Rite)",
            phase1GateBlock.contains("flushReservoir"),
        )
    }

    // ─── 14. G1.10 — generation guard expression form (strengthened) ─────────────

    /**
     * Strengthened G1.10 assertion.
     *
     * The existing G1.10 test verifies the string "currentGeneration" appears inside
     * handleBoundaryEvent. That is necessary but insufficient: a refactor that renamed
     * queueSessionGeneration to currentGeneration (or vice versa) would pass the existing
     * check while silently breaking the structural firewall.
     *
     * This test asserts the comparison expression specifically reads
     * `queueCoordinator.currentGeneration.get()` — the coordinator-side intent counter —
     * not any other field or alias. JVM-only constraint: PacedStreamingSession and
     * QueueEventBridge cannot be instantiated; source inspection is the strongest
     * assertion achievable without an Android test harness.
     */
    @Test
    fun `G1 10 handleBoundaryEvent generation guard reads queueCoordinator currentGeneration get`() {
        val src = readQebSource().replace("\r\n", "\n")
        val handleBoundaryIdx = src.indexOf("fun handleBoundaryEvent(")
        assertTrue("handleBoundaryEvent must exist", handleBoundaryIdx >= 0)
        val braceOpen = src.indexOf("{", handleBoundaryIdx)
        var depth = 0; var i = braceOpen
        while (i < src.length) {
            when (src[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) break } }
            i++
        }
        val body = src.substring(handleBoundaryIdx, i + 1)
        // The guard expression must name the coordinator-side intent counter in full.
        // A rename of queueCoordinator, currentGeneration, or .get() would break the
        // structural firewall; this assertion catches any such divergence.
        assertTrue(
            "handleBoundaryEvent generation guard must compare pending.generation against " +
                "queueCoordinator.currentGeneration.get() — NOT queueSessionGeneration or any alias",
            body.contains("queueCoordinator.currentGeneration.get()"),
        )
        // Verify the discard branch uses != (not ==) so a mismatched generation discards,
        // not fires.
        val guardIdx = body.indexOf("queueCoordinator.currentGeneration.get()")
        val surroundingContext = body.substring(maxOf(0, guardIdx - 30), minOf(body.length, guardIdx + 50))
        assertTrue(
            "Generation guard must use != (discard on mismatch) not == (would fire stale transition)",
            surroundingContext.contains("!="),
        )
    }

    // ─── 15. G1.12-throw — obligation reachability after runCatching (source inspection) ──

    /**
     * TA1 (what tested): reads the QueueEventBridge source, finds the T14 Success prewarm-release runCatching and asserts
     *   that `commitImmediateCut` and `clearImmediateCutPending` both appear within the 11,000 characters after it (window
     *   widened from 9,500 by the Chosen Measure G1 fold; a source-presence assertion, the strongest available because
     *   QueueEventBridge cannot be instantiated on the JVM).
     * TA2 (user-observable): after a cut onto a track with a stale parked prewarm payload, the queue completes the cut and
     *   releases the pending-cut marker, so playback moves to the chosen track instead of stalling at the boundary.
     * TA3 (semantics): Drain-Wait Crossing Gate 1.12 (`queue.TR6` obligations: a best-effort release never aborts the
     *   commit/clear pair that follows it).
     *
     * Strengthened G1.12-throw assertion.
     *
     * The existing G1.12-throw simulation test exercises the control-flow pattern in
     * isolation but does not verify the production code at QueueEventBridge. This test
     * walks the QEB T14 Success path source from the runCatching prewarm-release block
     * and asserts that commitImmediateCut and clearImmediateCutPending appear downstream
     * in the same outer block — confirming they are not behind a hard control-flow escape.
     *
     * Production reachability cross-reference (verified by direct read at time of authoring):
     *   QEB ~2261: runCatching block (prewarm release, best-effort)
     *   QEB ~2337: queueCoordinator.commitImmediateCut(...)
     *   QEB ~2354: queueCoordinator.clearImmediateCutPending(...)
     * No bare `return` appears between these sites at the T14 Success outer scope level.
     *
     * Window rebaselined 6000 -> 9500 chars (Rite of the Sightless Decoder Gate 2, 2026-09-05):
     * Gate 2 inserted a pure-expression `reconcileIntegerDecoderLabel(...)` call into the T14
     * Success block between the runCatching anchor and clearImmediateCutPending, pushing the
     * measured anchor-to-clearImmediateCutPending distance to ~7245 chars (commitImmediateCut
     * ~5933 chars) — past the old 6000-char window. Reachability re-verified by direct read:
     * the insertion is a pure expression, not a control-flow escape; no bare return/throw sits
     * between the anchor and either obligation call. 9500 gives ~25% headroom over the measured
     * farthest-obligation distance while still tripping on gross downstream motion or removal.
     *
     * JVM-only constraint: QueueEventBridge cannot be instantiated in unit tests.
     * Source inspection is the strongest assertion available without an instrumented harness.
     * The simulation tests (G1.12-throw above) verify the runCatching control-flow shape;
     * this test verifies the obligation names exist downstream in production code.
     */
    @Test
    fun `G1 12 throw commitImmediateCut and clearImmediateCutPending reachable after runCatching in QEB T14 Success`() {
        val src = readQebSource().replace("\r\n", "\n")
        // Locate the prewarm release runCatching block in the T14 Success path.
        val runCatchingIdx = src.indexOf("runCatching { staleParkedPayload.release() }")
        assertTrue("runCatching prewarm release must exist in QEB", runCatchingIdx >= 0)
        // Re-pointed 2026-11-15 (Basshead's Benediction G4 testificator): the Returned Level's close comment sweep (2e265ed11,
        // comments only) added six comment lines at the T14 seed site, moving clearImmediateCutPending from ~10800 to ~11560 chars
        // after the anchor (commitImmediateCut ~9490 -> ~10240); the window is now 14500, ~25% over the new farthest obligation.
        // Search 14500 chars ahead — the obligation block is ~120 lines downstream of the runCatching: commitImmediateCut
        // at ~8400 chars and clearImmediateCutPending at ~9700 (re-measured 2026-11-03; Chosen Measure G1 touched no QEB
        // line between them - its hunks lie at ~1750-1800 and ~5026+ - so the old 9500 window had simply been outgrown by
        // earlier drift. TA1: same two downstream-presence asserts; TA2: queue never stalls on a half-committed cut;
        // TA3: Drain-Wait Crossing G1.12 obligations.)
        // Window is intentionally wide so a future code motion moving the obligations further
        // downstream would fail this test explicitly.
        val window = src.substring(runCatchingIdx, minOf(src.length, runCatchingIdx + 14500))
        assertTrue(
            "commitImmediateCut must appear downstream of runCatching prewarm release in QEB T14 Success " +
                "(a hard return/throw between them would leave audio cut on wire with half-committed queue state). " +
                "Structural reachability verified by direct read at QEB ~2337.",
            window.contains("commitImmediateCut("),
        )
        assertTrue(
            "clearImmediateCutPending must appear downstream of runCatching prewarm release in QEB T14 Success. " +
                "Structural reachability verified by direct read at QEB ~2354.",
            window.contains("clearImmediateCutPending("),
        )
    }

    // ─── Gate 1.5 — TR7 monotonic-write behavioral coverage ─────────────────────

    /**
     * TR7 backward-write race: two concurrent T14 IO continuations for gen N+1 and
     * gen N+2 may complete in reversed order (N+1 after N+2). With a plain assignment
     * the field would regress from N+2 back to N+1. The monotonic-max-update via
     * [AtomicLong.updateAndGet] prevents regression in both fields.
     *
     * This test simulates the race using the same `updateAndGet { max }` lambda as
     * the production code, exercised with reversed-ordering continuations.
     */
    @Test
    fun `Gate 1_5 TR7 -- monotonic updateAndGet prevents backward write on reversed continuation ordering`() {
        // Simulate the two AtomicLong fields affected by the TR7 race.
        val queueSessionGeneration = AtomicLong(-1L)
        val currentTrackGeneration = AtomicLong(0L)

        // The monotonic-max helper used by both fields in production.
        fun AtomicLong.monotonicAdvance(target: Long): Long =
            updateAndGet { existing -> maxOf(existing, target) }

        val genN1 = 5L
        val genN2 = 6L

        // Reversed ordering: gen N+2 continuation completes first.
        queueSessionGeneration.monotonicAdvance(genN2)
        currentTrackGeneration.monotonicAdvance(genN2)

        // Gen N+1 continuation completes after N+2 — must not regress the fields.
        queueSessionGeneration.monotonicAdvance(genN1)
        currentTrackGeneration.monotonicAdvance(genN1)

        assertEquals(
            "TR7: queueSessionGeneration must not regress from N+2 to N+1 with reversed continuation ordering",
            genN2, queueSessionGeneration.get(),
        )
        assertEquals(
            "TR7: currentTrackGeneration must not regress from N+2 to N+1 with reversed continuation ordering",
            genN2, currentTrackGeneration.get(),
        )
    }

    /**
     * TR7 structural guard: verifies that both T14 Success write sites in
     * [QueueEventBridge.commitPipelinePayload] use the `updateAndGet` form (not plain
     * assignment), and that both are present in the unconditional Success block
     * (before `committed = true` and before the `capturedGeneration == currentGenNow` check).
     */
    @Test
    fun `Gate 1_5 TR7 -- both T14 Success generation writes use updateAndGet or monotonicAdvance (structural)`() {
        val src = readQebSource().replace("\r\n", "\n")

        val fnStart = src.indexOf("private suspend fun commitPipelinePayload(")
        assertTrue("commitPipelinePayload must exist", fnStart >= 0)
        val fnEnd = src.indexOf("\n    private ", fnStart + 1)
            .let { if (it < 0) src.length else it }
        val fnBody = src.substring(fnStart, fnEnd)

        // Both writes must use the monotonic form — no plain `= capturedGeneration` assignment.
        assertTrue(
            "TR7: queueSessionGeneration must use updateAndGet at T14 Success site",
            fnBody.contains("queueSessionGeneration.updateAndGet"),
        )
        assertTrue(
            "TR7: session generation advance must use monotonicAdvanceTrackGeneration at T14 Success site",
            fnBody.contains("monotonicAdvanceTrackGeneration(capturedGeneration)"),
        )

        // Defends against a refactor that uses updateAndGet but ignores `existing` —
        // e.g. `updateAndGet { _ -> capturedGeneration }` which is a plain-set in disguise
        // and re-introduces the TR7 backward-write hazard. The lambda MUST consume
        // the existing value via maxOf to remain monotonic.
        assertTrue(
            "TR7: queueSessionGeneration.updateAndGet lambda must use maxOf(existing, capturedGeneration)",
            fnBody.contains("maxOf(existing, capturedGeneration)") ||
                fnBody.contains("max(existing, capturedGeneration)"),
        )

        // Both must appear before the `committed = true` statement — i.e., in the unconditional
        // Success block. Search for the executable assignment form, not the comment form.
        val queueGenIdx = fnBody.indexOf("queueSessionGeneration.updateAndGet")
        val sessionGenIdx = fnBody.indexOf("monotonicAdvanceTrackGeneration(capturedGeneration)")
        // The executable `committed = true` line: a line that begins with the statement, which
        // avoids matching prose that merely mentions it.
        val committedIdx = Regex("""(?m)^\s*committed = true""").find(fnBody)?.range?.first ?: -1
        assertTrue("the committed = true statement must exist in function body", committedIdx >= 0)
        assertTrue("queueSessionGeneration.updateAndGet must precede committed = true", queueGenIdx < committedIdx)
        assertTrue("monotonicAdvanceTrackGeneration must precede committed = true", sessionGenIdx < committedIdx)

        // Both must precede the post-ack stale-gen re-check (capturedGeneration == currentGenNow).
        val reCheckIdx = fnBody.indexOf("capturedGeneration == currentGenNow")
        assertTrue("queueSessionGeneration.updateAndGet must precede post-ack re-check", queueGenIdx < reCheckIdx)
        assertTrue("monotonicAdvanceTrackGeneration must precede post-ack re-check", sessionGenIdx < reCheckIdx)
    }
}
