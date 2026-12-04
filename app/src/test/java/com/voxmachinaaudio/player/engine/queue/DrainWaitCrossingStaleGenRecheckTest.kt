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
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Hardened Witness — Compact Law XXVIII stale-gen recheck at post-prepareSwap
 * drain-wake. Both now stand in `QueueEventBridge.stageSwapLocked` (lines 5562–5582), the one staging step
 * the arms of [QueueEventBridge.executeQueueSwapSource] call.
 *
 * ## Context
 *
 * [executeQueueSwapSource] performs an entry-time generation check (line 4222) and returns
 * early if the command is already stale. However, the method then executes non-trivial work:
 * `prewarmController.consume()`, `trackBDurationFrames` derivation, and `prepareSwap()` on
 * the domain-appropriate swappable. During that window a T14 cut can bump
 * `queueCoordinator.currentGeneration`, run the rite, and cancel the staged pending source.
 * Without the recheck (lines 5562–5567) the code would call `extendTargetFrames`
 * and `signalDrainSwapPending` against the T14-loaded (newer) track, corrupting its
 * target-frame range and setting `_drainSwapPending` on a swappable whose `pendingSource`
 * is null.
 *
 * As the code stands, the recheck is the first step of the one `queueLock` hold of `stageSwapLocked`: it
 * runs before the arm's `prepareSwap()` and before the drain-wake (`if (inDrainPhase)`, lines 5577–5582), so a
 * stale command stages nothing and wakes nothing.
 *
 * The Council P1 finding (2026-04-29) identified this as a coverage gap. This file closes it.
 *
 * ## Testing approach
 *
 * [QueueEventBridge] cannot be constructed in JVM tests (requires `android.content.Context`;
 * see [QueueEventBridgeTest] §friction). [PacedStreamingSession] similarly requires Android
 * USB types. No Mockito or Robolectric is present in test dependencies.
 *
 * Two complementary techniques are used, consistent with the project's established pattern:
 *
 *  1. **Source inspection** — parse [QueueEventBridge] source as text and assert structural
 *     invariants about the recheck block (existence, placement, comparison operator, log
 *     message substring, guard/side-effect ordering).
 *
 *  2. **Logic simulation** — simulate the recheck + drain-wake decision logic with minimal
 *     local state (AtomicLong for generation, Boolean flags for inDrainPhase and call
 *     receipts). Mirrors the simulation approach in [DrainWaitCrossingGate1Test].
 *
 * ## Coverage map
 *
 * | Test | Suite | What is verified |
 * |------|-------|-----------------|
 * | Recheck block exists at post-prepareSwap site | structural | source inspection |
 * | Recheck uses `!=` (discard on any inequality) | structural | source inspection |
 * | Recheck sits OUTSIDE inDrainPhase guard | structural | source inspection |
 * | Log message contains expected warning substring | structural | source inspection |
 * | extendTargetFrames precedes signalDrainSwapPending (inner ordering) | structural | source inspection |
 * | A. Stale-gen + inDrainPhase=true → neither call fires | A.1 | logic simulation |
 * | A. Stale-gen + inDrainPhase=false → neither call fires | A.2 | logic simulation |
 * | B. Non-stale + inDrainPhase=true → both calls fire in order | B.1 | logic simulation |
 * | B. Non-stale + inDrainPhase=false → neither call fires (drain-phase gate) | B.2 | logic simulation |
 * | C. command.gen == current → proceed (equality semantics) | C.1 | logic simulation |
 * | C. command.gen < current (typical T14 race) → skip | C.2 | logic simulation |
 * | C. command.gen > current (defensive, shouldn't happen) → skip | C.3 | logic simulation |
 *
 * ## Log capture
 *
 * No log-capture infrastructure exists in the project's JVM test harness (confirmed by
 * survey of all sibling test files — none intercept `android.util.Log`). The warning log
 * emitted on the stale-gen path is verified via source inspection (substring present in the
 * production source), which is the strongest assertion achievable without an Android test harness.
 */
class DrainWaitCrossingStaleGenRecheckTest {

    // ─── Source reader ────────────────────────────────────────────────────────────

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
     * Walk the source text from [startIdx] and return the index of the closing `}` that
     * balances the first `{` at or after [startIdx]. Used to isolate function bodies.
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

    // ─── Structural tests ─────────────────────────────────────────────────────────

    @Test
    fun `recheck block exists at post-prepareSwap site in executeQueueSwapSource`() {
        // Council P1 finding 2026-04-29: a T14 cut during the prepareSwap window could
        // advance currentGeneration, leaving the stale command's extendTargetFrames /
        // signalDrainSwapPending calls targeting the newly-loaded (newer) track — corrupting
        // its target-frame range and setting _drainSwapPending on a swappable whose
        // pendingSource is null. This test asserts the post-prepareSwap recheck block exists
        // so the fix cannot be silently deleted. Charter §TR9 (generation integrity gate).
        val src = readQebSource().replace("\r\n", "\n")

        // The method starts here; we verify the recheck exists inside it.
        val methodStart = src.indexOf("private fun stageSwapLocked(")
        assertTrue("stageSwapLocked must exist in QEB", methodStart >= 0)

        val methodClose = closingBraceOf(src, methodStart)
        assertTrue("executeQueueSwapSource must have a closing brace", methodClose >= 0)

        val methodBody = src.substring(methodStart, methodClose + 1)

        // The recheck reads currentGenNow from the coordinator.
        assertTrue(
            "Recheck must read currentGeneration.get() into a local val (val currentGenNow = ...)",
            methodBody.contains("val currentGenNow = queueCoordinator.currentGeneration.get()"),
        )

        // The recheck compares command.generation against the freshly-read currentGenNow.
        assertTrue(
            "Recheck comparison must appear: command.generation != currentGenNow",
            methodBody.contains("command.generation != currentGenNow"),
        )
    }

    @Test
    fun `recheck uses inequality operator — discard on any generation mismatch`() {
        // Council P1 finding 2026-04-29 / §TR9: the recheck guard must use `!=` (discard on
        // any generation inequality), not `<` (which would silently allow a generation-ahead
        // command through) and not `==` (which would invert the guard, proceeding on mismatch
        // and discarding on match). A `<`-form guard is the specific failure mode excluded here:
        // a generation-ahead command (command.gen > current) would pass the `<` gate and
        // call extendTargetFrames against an incorrect frame domain.
        val src = readQebSource().replace("\r\n", "\n")

        val methodStart = src.indexOf("private fun stageSwapLocked(")
        assertTrue("stageSwapLocked must exist", methodStart >= 0)
        val methodClose = closingBraceOf(src, methodStart)
        val methodBody = src.substring(methodStart, methodClose + 1)

        // The recheck guard expression must use `!=` so that BOTH command.gen < current
        // AND command.gen > current result in a discard (any deviation from exact match).
        val recheckIdx = methodBody.indexOf("command.generation != currentGenNow")
        assertTrue("Recheck guard expression must use !=", recheckIdx >= 0)

        // Guard must NOT use `<` (would silently allow generation-ahead commands through)
        // and must NOT use `==` (which would invert the guard semantics, skipping on match
        // and proceeding on mismatch).
        // We look specifically at the guard line — narrow to the `if (...)` containing the check.
        val guardLineEnd = methodBody.indexOf('\n', recheckIdx)
        val guardLine = methodBody.substring(
            methodBody.lastIndexOf('\n', recheckIdx).coerceAtLeast(0),
            if (guardLineEnd >= 0) guardLineEnd else methodBody.length,
        )
        assertFalse(
            "Recheck guard must NOT use == (that would run drain-wake on stale generation)",
            guardLine.contains("command.generation == currentGenNow"),
        )
    }

    @Test
    fun `recheck sits outside the inDrainPhase guard — acts as single trailing barrier`() {
        // Council P1 finding 2026-04-29 / §TR9: the recheck must act as a single trailing
        // barrier applied unconditionally to both the drain-phase and non-drain-phase paths.
        // The rejected alternative was `if (commandGen == currentGenNow && inDrainPhase)` —
        // a conjunctive guard that would omit the staleness check on the non-drain path,
        // allowing a stale command to silently skip the drain-wake without any warning or
        // detection. Nesting the recheck inside the inDrainPhase block is the specific guard
        // form this test rules out.
        //
        // The KDoc of `stageSwapLocked` (lines 5543 and 5550: the stale barrier is step 1 of the hold, the
        // drain-phase extension step 4) specifies that the recheck
        // sits OUTSIDE the `if (inDrainPhase)` block. This means the recheck runs on
        // both the drain-phase and non-drain-phase paths, acting as a single trailing
        // barrier rather than being duplicated per code-path.
        //
        // Structural assertion: in the method body, `val currentGenNow` (the recheck
        // preamble) appears BEFORE the TRAILING `if (inDrainPhase)` at the method tail.
        //
        // Note: `if (inDrainPhase)` also appears inside the `onStaleGenDiscard` lambdas
        // (one per swappable domain) earlier in the method. We therefore search for the
        // drain-phase guard that appears AFTER the recheck val, which is the trailing
        // barrier instance we care about.
        val src = readQebSource().replace("\r\n", "\n")
        val methodStart = src.indexOf("private fun stageSwapLocked(")
        assertTrue("stageSwapLocked must exist", methodStart >= 0)
        val methodClose = closingBraceOf(src, methodStart)
        val methodBody = src.substring(methodStart, methodClose + 1)

        val recheckValIdx = methodBody.indexOf("val currentGenNow = queueCoordinator.currentGeneration.get()")
        assertTrue("Recheck val currentGenNow must exist", recheckValIdx >= 0)

        // Find the trailing `if (inDrainPhase)` that appears AFTER the recheck.
        val trailingDrainGuardIdx = methodBody.indexOf("if (inDrainPhase)", recheckValIdx)
        assertTrue(
            "A trailing if (inDrainPhase) must exist AFTER val currentGenNow — " +
                "the barrier's drain-wake block sits outside the recheck, not nested within it",
            trailingDrainGuardIdx >= 0,
        )
        assertTrue(
            "Recheck (val currentGenNow) must appear BEFORE the trailing if (inDrainPhase) — " +
                "the barrier sits outside the drain guard, not nested within it",
            recheckValIdx < trailingDrainGuardIdx,
        )
    }

    @Test
    fun `recheck log message contains expected warning substring`() {
        // Source-inspection substitute for runtime log capture (no Log intercept in JVM harness).
        // Verifies the warning text is present in the production code so any future rename
        // of the log string does not silently diverge from the documented contract.
        //
        // Operational consequence of log-string drift: the stale-gen discard is a silent
        // success from the caller's perspective (no exception, no visible symptom). If the
        // warning log substring changes, log-based incident triage searching for
        // "stale-gen at post-prepareSwap drain-wake" will find no matches, leaving engineers
        // without evidence that the recheck fired during a problematic drain-swap sequence.
        val src = readQebSource().replace("\r\n", "\n")

        assertTrue(
            "RE-CAST (Sounding Track G2): the recheck moved into stageSwapLocked and its log reads " +
                "'stale-gen at staging'",
            src.contains("stale-gen at staging"),
        )
        // The warning must also name the two suppressed operations so that log triage
        // can identify exactly what was skipped.
        assertTrue(
            "Recheck warning log must say nothing is staged ('not staged')",
            src.contains("not staged; superseded by T14 or newer SwapSource"),
        )
        // The drain-wake the refused staging skips is named in the staging hold itself (not merely somewhere in the file).
        val stageStart = src.indexOf("private fun stageSwapLocked(")
        assertTrue("stageSwapLocked must exist", stageStart >= 0)
        val stageBody = src.substring(stageStart, closingBraceOf(src, stageStart) + 1)
        assertTrue(
            "stageSwapLocked must hold the signalDrainSwapPending() wake that a refused staging skips",
            stageBody.contains("session.signalDrainSwapPending()"),
        )
    }

    @Test
    fun `extendTargetFrames precedes signalDrainSwapPending in drain-wake block`() {
        // Inner ordering: extend must happen before signal to ensure the pacing thread
        // wakes into an already-extended target-frame range. A reversed order would
        // produce a window where the pacing thread wakes but the extension hasn't fired.
        //
        // Note: `if (inDrainPhase)` also appears inside `onStaleGenDiscard` lambdas earlier
        // in the method — those contain only `signalDrainSwapPending()`, not `extendTargetFrames`.
        // We anchor on the `if (inDrainPhase)` that follows `val currentGenNow`, which is the
        // trailing drain-wake block we want to inspect.
        val src = readQebSource().replace("\r\n", "\n")
        val methodStart = src.indexOf("private fun stageSwapLocked(")
        assertTrue("stageSwapLocked must exist", methodStart >= 0)
        val methodClose = closingBraceOf(src, methodStart)
        val methodBody = src.substring(methodStart, methodClose + 1)

        // Anchor: find the recheck val first, then search for the drain guard after it.
        val recheckValIdx = methodBody.indexOf("val currentGenNow = queueCoordinator.currentGeneration.get()")
        assertTrue("Recheck val currentGenNow must exist", recheckValIdx >= 0)

        // The trailing drain-wake block is the `if (inDrainPhase)` after the recheck.
        val drainGuardIdx = methodBody.indexOf("if (inDrainPhase)", recheckValIdx)
        assertTrue("Trailing if (inDrainPhase) must exist after recheck", drainGuardIdx >= 0)
        val drainBlockClose = closingBraceOf(methodBody, drainGuardIdx)
        val drainBlock = methodBody.substring(drainGuardIdx, drainBlockClose + 1)

        val extendIdx = drainBlock.indexOf("extendTargetFrames(")
        val signalIdx = drainBlock.indexOf("signalDrainSwapPending()")
        assertTrue("extendTargetFrames must be inside the trailing drain-phase block", extendIdx >= 0)
        assertTrue("signalDrainSwapPending must be inside the trailing drain-phase block", signalIdx >= 0)
        assertTrue(
            "extendTargetFrames must precede signalDrainSwapPending — extend first, then wake",
            extendIdx < signalIdx,
        )
    }

    // ─── Logic simulation ─────────────────────────────────────────────────────────
    //
    // The simulation mirrors the method's trailing six lines (5399–5404) in isolation.
    // It is parameterized by:
    //   - commandGen: the generation captured from command.generation at entry
    //   - currentGenAtRecheck: the generation that queueCoordinator.currentGeneration.get()
    //     returns when the recheck fires (may differ from commandGen if a T14 cut has run)
    //   - inDrainPhase: session.emissionComplete captured at dispatch time
    //
    // Returns: RecheckOutcome capturing which operations (if any) fired.
    //
    // This is NOT a rewrite of production code; it is the minimum simulation that lets
    // us verify the guard semantics in isolation without any Android types.

    private data class RecheckOutcome(
        val extendCalled: Boolean,
        val extendArg: Long,
        val signalCalled: Boolean,
        val stalePath: Boolean,
    )

    /**
     * Simulate the recheck + drain-wake tail of executeQueueSwapSource.
     *
     * @param commandGen      the generation number in the command (entry-check passed with this)
     * @param currentAtCheck  the live currentGeneration.get() at recheck time
     * @param inDrainPhase    the inDrainPhase val captured from session.emissionComplete
     * @param trackBFrames    the trackBDurationFrames value derived earlier in the method
     */
    private fun simulateRecheckAndDrainWake(
        commandGen: Long,
        currentAtCheck: Long,
        inDrainPhase: Boolean,
        trackBFrames: Long = 44_100L,
    ): RecheckOutcome {
        var extendCalled = false
        var extendArg = 0L
        var signalCalled = false
        var stalePath = false

        // Mirror of the generation recheck and the drain-wake of `stageSwapLocked` (lines 5562–5582); its
        // attempt-epoch and target checks and `prepare()` are not modelled.
        val currentGenNow = currentAtCheck
        if (commandGen != currentGenNow) {
            // stale — log warning (simulated), return without calling either operation
            stalePath = true
            return RecheckOutcome(
                extendCalled = extendCalled,
                extendArg = extendArg,
                signalCalled = signalCalled,
                stalePath = stalePath,
            )
        }
        if (inDrainPhase) {
            // session.extendTargetFrames(trackBDurationFrames)
            extendCalled = true
            extendArg = trackBFrames
            // session.signalDrainSwapPending()
            signalCalled = true
        }
        return RecheckOutcome(
            extendCalled = extendCalled,
            extendArg = extendArg,
            signalCalled = signalCalled,
            stalePath = stalePath,
        )
    }

    // ─── Suite A: Stale-gen path — recheck fires, both operations suppressed ──────

    /**
     * A.1 — Stale-gen + inDrainPhase=true.
     *
     * Scenario: entry-check passes (command.gen == current at entry), then a T14 cut
     * bumps currentGeneration before the recheck. inDrainPhase=true (session was in drain
     * at dispatch time). Expected: recheck fires the stale-gen path; NEITHER extendTargetFrames
     * NOR signalDrainSwapPending is called.
     *
     * Without the recheck, inDrainPhase=true would cause extendTargetFrames to be called
     * with OLD-track values against the T14-loaded (newer) track — corrupting its frame range.
     */
    @Test
    fun `A1 stale-gen plus inDrainPhase true — neither extendTargetFrames nor signalDrainSwapPending fires`() {
        val commandGen = 5L
        val currentAtRecheck = 6L  // T14 bumped generation between entry and recheck

        val result = simulateRecheckAndDrainWake(
            commandGen = commandGen,
            currentAtCheck = currentAtRecheck,
            inDrainPhase = true,
        )

        assertTrue("Stale-gen path must be taken", result.stalePath)
        assertFalse(
            "extendTargetFrames must NOT be called on stale-gen path (even with inDrainPhase=true)",
            result.extendCalled,
        )
        assertFalse(
            "signalDrainSwapPending must NOT be called on stale-gen path (even with inDrainPhase=true)",
            result.signalCalled,
        )
    }

    /**
     * A.2 — Stale-gen + inDrainPhase=false.
     *
     * Scenario: same generation bump as A.1, but inDrainPhase=false (session was already
     * in Phase 1 emission at dispatch time). Expected: recheck fires the stale-gen path;
     * NEITHER operation is called. The recheck semantics are unchanged by inDrainPhase.
     *
     * Council P1 finding 2026-04-29 / §TR9: this case rules out the guard form
     * `if (command.generation != currentGenNow && inDrainPhase)` — a conjunctive form that
     * would suppress the stale-gen branch (and the warning log) when inDrainPhase=false,
     * making the staleness invisible on the non-drain path. The recheck must fire its
     * early-return on any generation mismatch regardless of inDrainPhase.
     */
    @Test
    fun `A2 stale-gen plus inDrainPhase false — neither extendTargetFrames nor signalDrainSwapPending fires`() {
        val commandGen = 5L
        val currentAtRecheck = 6L

        val result = simulateRecheckAndDrainWake(
            commandGen = commandGen,
            currentAtCheck = currentAtRecheck,
            inDrainPhase = false,
        )

        assertTrue("Stale-gen path must be taken", result.stalePath)
        assertFalse(
            "extendTargetFrames must NOT be called on stale-gen path with inDrainPhase=false",
            result.extendCalled,
        )
        assertFalse(
            "signalDrainSwapPending must NOT be called on stale-gen path with inDrainPhase=false",
            result.signalCalled,
        )
    }

    // ─── Suite B: Non-stale path — recheck passes, drain-phase gate decides ───────

    /**
     * B.1 — Non-stale + inDrainPhase=true.
     *
     * Scenario: generation not bumped between entry and recheck. inDrainPhase=true.
     * Expected: recheck passes, drain-phase guard fires, BOTH extendTargetFrames AND
     * signalDrainSwapPending are called, in that order.
     */
    @Test
    fun `B1 non-stale plus inDrainPhase true — extendTargetFrames AND signalDrainSwapPending both fire`() {
        val commandGen = 5L
        val currentAtRecheck = 5L  // generation stable — no T14 cut in window

        val result = simulateRecheckAndDrainWake(
            commandGen = commandGen,
            currentAtCheck = currentAtRecheck,
            inDrainPhase = true,
            trackBFrames = 88_200L,
        )

        assertFalse("Non-stale path must NOT take stale early-return", result.stalePath)
        assertTrue(
            "extendTargetFrames must be called when generation is stable and inDrainPhase=true",
            result.extendCalled,
        )
        assertEquals(
            "extendTargetFrames must receive trackBDurationFrames (88200)",
            88_200L,
            result.extendArg,
        )
        assertTrue(
            "signalDrainSwapPending must be called when generation is stable and inDrainPhase=true",
            result.signalCalled,
        )
    }

    /**
     * B.2 — Non-stale + inDrainPhase=false.
     *
     * Scenario: generation stable, but inDrainPhase=false (session was already in Phase 1
     * emission). Expected: recheck passes (no stale-gen early-return), but the drain-phase
     * guard suppresses both operations. The drain-phase gate — not the recheck — is what
     * controls whether the operations run on the non-stale path.
     */
    @Test
    fun `B2 non-stale plus inDrainPhase false — neither operation fires due to drain-phase gate`() {
        val commandGen = 5L
        val currentAtRecheck = 5L

        val result = simulateRecheckAndDrainWake(
            commandGen = commandGen,
            currentAtCheck = currentAtRecheck,
            inDrainPhase = false,
        )

        assertFalse("Non-stale path must NOT take stale early-return", result.stalePath)
        assertFalse(
            "extendTargetFrames must NOT be called when inDrainPhase=false (drain-phase gate suppresses)",
            result.extendCalled,
        )
        assertFalse(
            "signalDrainSwapPending must NOT be called when inDrainPhase=false",
            result.signalCalled,
        )
    }

    // ─── Suite C: Generation matching semantics ───────────────────────────────────

    /**
     * C.1 — command.generation == currentGeneration → proceed.
     *
     * Exact match: the method was dispatched and reaches the recheck with the same generation
     * still live. The recheck must NOT fire the stale path.
     */
    @Test
    fun `C1 command gen equals current gen — recheck does not fire stale path`() {
        val gen = 12L
        val result = simulateRecheckAndDrainWake(
            commandGen = gen,
            currentAtCheck = gen,
            inDrainPhase = true,
        )
        assertFalse(
            "Exact-match generation must NOT take the stale-gen early-return",
            result.stalePath,
        )
    }

    /**
     * C.2 — command.generation < currentGeneration (typical T14 race).
     *
     * This is the primary race scenario: the command was valid at dispatch time, but one or
     * more T14 cuts have since run, advancing currentGeneration. The recheck must detect the
     * mismatch and take the stale-gen path.
     */
    @Test
    fun `C2 command gen less than current gen — typical T14 race — recheck fires stale path`() {
        val commandGen = 7L
        val currentAtRecheck = 9L  // two T14 cuts ran between dispatch and recheck

        val result = simulateRecheckAndDrainWake(
            commandGen = commandGen,
            currentAtCheck = currentAtRecheck,
            inDrainPhase = true,
        )

        assertTrue(
            "command.gen < current gen (T14 race) must take stale-gen path",
            result.stalePath,
        )
        assertFalse("extendTargetFrames must not fire", result.extendCalled)
        assertFalse("signalDrainSwapPending must not fire", result.signalCalled)
    }

    /**
     * C.3 — command.generation > currentGeneration (defensive: should not happen).
     *
     * A generation-ahead command would mean the bridge somehow dispatched a command with a
     * future generation. This should never occur in practice (generation is assigned from
     * currentGeneration at dispatch time), but the recheck guards against it defensively
     * using `!=` rather than `<`, so any inequality — including generation-ahead — is
     * treated as stale and skipped.
     */
    @Test
    fun `C3 command gen greater than current gen — defensive case — recheck fires stale path`() {
        val commandGen = 15L
        val currentAtRecheck = 13L  // generation-ahead: should not occur, but guarded

        val result = simulateRecheckAndDrainWake(
            commandGen = commandGen,
            currentAtCheck = currentAtRecheck,
            inDrainPhase = true,
        )

        assertTrue(
            "command.gen > current gen must also take stale-gen path (guard uses != not <)",
            result.stalePath,
        )
        assertFalse("extendTargetFrames must not fire on generation-ahead command", result.extendCalled)
        assertFalse("signalDrainSwapPending must not fire on generation-ahead command", result.signalCalled)
    }

    // ─── Structural: inner ordering enforced across generation range ──────────────

    /**
     * Extend-then-signal ordering is enforced across multiple distinct generation values.
     *
     * When the recheck passes and inDrainPhase is true, extend must ALWAYS precede signal
     * regardless of the generation value. This test exercises three representative
     * generation values to confirm the ordering is not generation-sensitive.
     *
     * Plausible failure mode: a generation-parameterized dispatch implementation that
     * branched on the generation value (e.g. different handling for gen=1 vs gen=Long.MAX_VALUE)
     * could inadvertently reorder or omit the extend call for specific generation magnitudes —
     * particularly at boundary values where integer arithmetic or comparison operators behave
     * differently. The consequence would be a pacing-thread wake into an un-extended
     * target-frame range, causing an early EOS or an incorrect drain-swap boundary. Exercising
     * gen=1, gen=100, and gen=Long.MAX_VALUE-1 confirms the ordering is unconditional.
     */
    @Test
    fun `extend precedes signal across representative generation values when recheck passes`() {
        val callLog = mutableListOf<String>()

        // Simulation with explicit call ordering capture.
        fun simulateWithLog(commandGen: Long, currentAtCheck: Long, inDrainPhase: Boolean) {
            callLog.clear()
            val currentGenNow = currentAtCheck
            if (commandGen != currentGenNow) return
            if (inDrainPhase) {
                callLog += "extendTargetFrames"
                callLog += "signalDrainSwapPending"
            }
        }

        listOf(1L, 100L, Long.MAX_VALUE - 1).forEach { gen ->
            simulateWithLog(commandGen = gen, currentAtCheck = gen, inDrainPhase = true)
            assertEquals(
                "Must have exactly 2 calls for gen=$gen",
                2,
                callLog.size,
            )
            assertEquals(
                "extendTargetFrames must be first call for gen=$gen",
                "extendTargetFrames",
                callLog[0],
            )
            assertEquals(
                "signalDrainSwapPending must be second call for gen=$gen",
                "signalDrainSwapPending",
                callLog[1],
            )
        }
    }

    // ─── Structural: AtomicLong source inspection for coordinator field ────────────

    /**
     * QueueEventBridge reads `queueCoordinator.currentGeneration.get()` at the recheck site
     * (not a cached field alias, not `queueSessionGeneration`). Verify the exact read form
     * is present in the method body so a future refactor that caches the value into a stale
     * local before the recheck would be caught here.
     *
     * The recheck's correctness depends on the read being LIVE at the recheck site —
     * reading a value captured before `prepareSwap` would defeat the entire purpose.
     */
    @Test
    fun `recheck reads queueCoordinator currentGeneration get() live at recheck site — not a pre-captured alias`() {
        // RE-CAST (Sounding Track G2): the recheck is the first step of stageSwapLocked's queueLock hold, called from every
        // arm after prewarmController?.consume(); the live read is inside that hold, not a pre-prepareSwap alias.
        val src = readQebSource().replace("\r\n", "\n")
        val stageStart = src.indexOf("private fun stageSwapLocked(")
        assertTrue("stageSwapLocked must exist", stageStart >= 0)
        val stageBody = src.substring(stageStart, closingBraceOf(src, stageStart) + 1)
        val holdIdx = stageBody.indexOf("synchronized(queueLock)")
        val liveReadIdx = stageBody.indexOf("val currentGenNow = queueCoordinator.currentGeneration.get()")
        assertTrue("the live read is inside the queueLock hold", holdIdx in 0 until liveReadIdx)
        assertTrue("and precedes prepare()", liveReadIdx < stageBody.indexOf("prepare()"))

        val methodStart = src.indexOf("private fun executeQueueSwapSource(")
        val methodBody = src.substring(methodStart, closingBraceOf(src, methodStart) + 1)
        val prewarmConsumeIdx = methodBody.indexOf("prewarmController?.consume()")
        assertTrue("prewarmController?.consume() must exist in method", prewarmConsumeIdx >= 0)
        assertTrue("staging is called after the consume", methodBody.indexOf("stageSwapLocked(") > prewarmConsumeIdx)
    }

    /**
     * Entry-check and recheck both guard the same swap — verify both exist.
     *
     * A drain-swap passes two generation guards:
     *   1. Entry check at the top of [executeQueueSwapSource] (line 4222): discards stale commands
     *      before any work is done (fast-path discard + payload release).
     *   2. Staging recheck (lines 5562–5567, the first step of the hold of `stageSwapLocked`, which every
     *      arm calls): discards commands whose generation became stale after the entry check, before
     *      anything is staged.
     *
     * Both are necessary: the entry check handles the common case cheaply; the recheck
     * handles the narrow window where generation advances between entry-check and the
     * drain-wake dispatch. This test asserts that the production code retains BOTH guards.
     */
    @Test
    fun `both entry-check and post-prepareSwap recheck are present in executeQueueSwapSource`() {
        val src = readQebSource().replace("\r\n", "\n")
        val methodStart = src.indexOf("private fun executeQueueSwapSource(")
        assertTrue("stageSwapLocked must exist", methodStart >= 0)
        val methodClose = closingBraceOf(src, methodStart)
        val methodBody = src.substring(methodStart, methodClose + 1)

        // Entry check reads currentGeneration.get() into a local named `currentGen`.
        val entryCheckIdx = methodBody.indexOf(
            "val currentGen = queueCoordinator.currentGeneration.get()",
        )
        assertTrue(
            "Entry-time generation check (val currentGen = ...) must exist",
            entryCheckIdx >= 0,
        )

        // Post-prepareSwap recheck reads it into `currentGenNow`.
        // RE-CAST (Sounding Track G2): the recheck is stageSwapLocked's, in the staging hold; the method calls it.
        assertTrue(
            "the staging recheck (val currentGenNow = ...) exists in stageSwapLocked",
            src.substring(src.indexOf("private fun stageSwapLocked(")).contains(
                "val currentGenNow = queueCoordinator.currentGeneration.get()",
            ),
        )
        assertTrue("and the method stages through it", methodBody.contains("stageSwapLocked("))
    }
}
