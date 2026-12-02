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

package com.voxmachinaaudio.player.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rite of the Kept Vow — Gate 1 fix-pass: Trigger B exception-path flag invariant.
 *
 * ### Context
 * Trigger B's coroutine body performs a suspend call ([stateStore.autoPlayOnConnect.first()])
 * **before** the `compareAndSet(false, true)` CAS claim on `recoveryInFlight`. If the
 * suspend call throws (e.g. [CancellationException] during scope teardown), the original
 * catch block executed `recoveryInFlight.set(false)` unconditionally — zeroing the flag
 * even when this coroutine never claimed it. A concurrent winner that successfully
 * completed the CAS would have its legitimate claim clobbered, re-opening the
 * double-`tryRecovery` race the CAS was designed to prevent.
 *
 * The fix (Gate 1 fix-pass Defect 1) adds a local `var casClaimed = false` that is set
 * to `true` only after the CAS succeeds. The catch block releases `recoveryInFlight` only
 * if `casClaimed == true`.
 *
 * ### JVM isolation rationale
 * Trigger B's actual coroutine body requires Android context ([PlaybackService],
 * [stateStore], [engine], [audioFocusAdapter]). Testing it end-to-end as a service
 * integration test would require Robolectric or instrumented hardware. Instead, these
 * tests extract and exercise the **flag-lifecycle state machine** in isolation — the
 * same approach used by [KeptVowTtlGenerationTest]. The replica faithfully mirrors
 * the pre-CAS-throw / post-CAS-throw branching logic introduced by the fix.
 *
 * ### TA1 — What these tests cover
 * The `casClaimed` local variable in Trigger B's coroutine ensures that a throw
 * arriving before the CAS does not release a flag this coroutine never claimed.
 * Three cases are tested:
 *  - Pre-CAS throw: `casClaimed == false` → catch must NOT release `recoveryInFlight`.
 *  - Post-CAS throw: `casClaimed == true` → catch MUST release `recoveryInFlight`.
 *  - Concurrent winner's claim is not clobbered by a pre-CAS thrower.
 *
 * ### TA2 — User-observable behavior protected
 * "When a scope-cancel exception occurs during Trigger B's autoplay preference read,
 * a concurrent recovery path (dispatcher, Trigger A) that already claimed
 * `recoveryInFlight` is not interrupted. The user's session recovery proceeds
 * unimpeded; no silent double-invocation of `tryRecovery` occurs."
 *
 * ### TA3 — Semantics preserved
 * `recoveryInFlight` is a one-bit mutual-exclusion flag managed via
 * `compareAndSet(false, true)`. Its release invariant is: **the coroutine that
 * claimed the flag (CAS returned true) is responsible for releasing it**. No other
 * coroutine may release a flag it did not claim. This test suite codifies that invariant.
 */
class KeptVowTriggerBExceptionTest {

    // ---- Standalone replica of Trigger B's casClaimed flag-lifecycle ----

    /**
     * Simulates the state machine introduced by the Defect 1 fix.
     *
     * [preCasThrow] controls whether the simulated pre-CAS suspend call throws.
     * [postCasThrow] controls whether a throw occurs after the CAS succeeds (during
     *   the simulated `engine.tryRecovery()` call — before the success branch).
     * [postDelegationThrow] controls whether a throw occurs after the success branch
     *   sets `casClaimed = false` (S5 fix — delegation to onSessionActiveChanged).
     *   Models a hypothetical post-success-but-pre-return throw.
     * Returns the final state of [recoveryInFlight] after the simulated coroutine body.
     */
    private fun simulateTriggerBCoroutine(
        recoveryInFlight: AtomicBoolean,
        preCasThrow: Boolean,
        postCasThrow: Boolean,
        postDelegationThrow: Boolean = false,
    ) {
        // Mirrors the fix: casClaimed tracks whether this coroutine owns the flag.
        var casClaimed = false
        try {
            // Simulated pre-CAS suspend: stateStore.autoPlayOnConnect.first()
            if (preCasThrow) throw RuntimeException("simulated pre-CAS exception")

            // Pre-CAS gate: simulate autoplay == true and hasRecoveryBookmark == true
            // so execution reaches the CAS.

            // CAS claim — mirrors PlaybackService Trigger B
            if (!recoveryInFlight.compareAndSet(false, true)) return
            casClaimed = true

            // Simulated post-CAS work (e.g. engine.tryRecovery())
            if (postCasThrow) throw RuntimeException("simulated post-CAS exception")

            // Simulated success branch: recovered == true.
            // The S5 fix sets casClaimed = false here, transferring ownership of the
            // flag's release to engine.onSessionActiveChanged's rising-edge callback.
            casClaimed = false

            // Hypothetical post-delegation throw (S5 protects against this).
            // In production this would model: a throw between casClaimed = false and
            // the coroutine body's natural exit (e.g. a future addition to the success
            // branch that throws). The catch must NOT release — delegation already
            // transferred ownership to the callback.
            if (postDelegationThrow) throw RuntimeException("simulated post-delegation exception")

        } catch (e: Exception) {
            // The fixed catch block: release only if this coroutine owns the claim.
            if (casClaimed) {
                recoveryInFlight.set(false)
            }
            // awaitingFocusRecovery and audioFocusAdapter.abandonFocus() omitted —
            // those are side-effects outside the flag-lifecycle invariant under test.
        }
    }

    // ---- Tests ----

    /**
     * TA1 / TA3: Pre-CAS throw must NOT release `recoveryInFlight`.
     *
     * Scenario: the flag is false (no prior claim). Trigger B's coroutine throws during
     * the pre-CAS suspend call. `casClaimed` is still false. The catch block must NOT
     * call `recoveryInFlight.set(false)` — the flag was already false and no one owns it.
     *
     * Asserts the flag remains false (unchanged from initial state).
     */
    @Test
    fun `pre-CAS throw leaves recoveryInFlight unchanged when flag was false`() {
        val recoveryInFlight = AtomicBoolean(false)

        simulateTriggerBCoroutine(
            recoveryInFlight = recoveryInFlight,
            preCasThrow = true,
            postCasThrow = false,
        )

        assertFalse(
            "TA1/TA3: recoveryInFlight must remain false after a pre-CAS throw. " +
                "This coroutine never claimed the flag; the catch block must not release it. " +
                "An unconditional set(false) here would clobber a concurrent winner's claim.",
            recoveryInFlight.get(),
        )
    }

    /**
     * TA1 / TA3: Pre-CAS throw must NOT clobber a concurrent winner's CAS claim.
     *
     * Scenario: a concurrent path has already claimed `recoveryInFlight` (flag == true).
     * Trigger B's coroutine throws before its own CAS attempt. The catch block must NOT
     * zero the flag — doing so would release the concurrent winner's claim prematurely,
     * allowing a second `tryRecovery` invocation on a parallel path.
     *
     * Asserts the flag remains true (the concurrent winner's claim is intact).
     */
    @Test
    fun `pre-CAS throw does not clobber concurrent winner's flag when flag was true`() {
        val recoveryInFlight = AtomicBoolean(true)  // concurrent winner already holds the flag

        simulateTriggerBCoroutine(
            recoveryInFlight = recoveryInFlight,
            preCasThrow = true,
            postCasThrow = false,
        )

        assertTrue(
            "TA1/TA3: recoveryInFlight must remain true when a concurrent winner holds it " +
                "and this coroutine throws before its own CAS. An unconditional set(false) " +
                "in the catch block would clobber the winner's claim and re-open the " +
                "double-tryRecovery race.",
            recoveryInFlight.get(),
        )
    }

    /**
     * TA1 / TA2: Post-CAS throw MUST release `recoveryInFlight`.
     *
     * Scenario: the CAS succeeds (flag transitions false → true, `casClaimed = true`).
     * A throw occurs during `engine.tryRecovery()`. This coroutine owns the flag and
     * must release it so subsequent reconnects are not locked out.
     *
     * Asserts the flag is false after the catch executes.
     */
    @Test
    fun `post-CAS throw releases recoveryInFlight because casClaimed is true`() {
        val recoveryInFlight = AtomicBoolean(false)

        simulateTriggerBCoroutine(
            recoveryInFlight = recoveryInFlight,
            preCasThrow = false,
            postCasThrow = true,
        )

        assertFalse(
            "TA1/TA2: recoveryInFlight must be released (set to false) after a post-CAS throw. " +
                "casClaimed == true means this coroutine owns the flag; failure to release " +
                "would leave recoveryInFlight stuck true, blocking all future recovery attempts " +
                "until service restart.",
            recoveryInFlight.get(),
        )
    }

    /**
     * TA3: When the CAS fails (flag already true), neither a throw nor normal exit
     * should alter the flag — the coroutine returns early at the CAS guard.
     *
     * Scenario: flag already true (another path owns it). The CAS returns false →
     * coroutine returns immediately. Flag must still be true.
     */
    @Test
    fun `CAS failure causes early return without touching the flag`() {
        val recoveryInFlight = AtomicBoolean(true)  // already claimed

        // Simulate a call where CAS fails — post-CAS code is never reached.
        simulateTriggerBCoroutine(
            recoveryInFlight = recoveryInFlight,
            preCasThrow = false,
            postCasThrow = false,
        )

        assertTrue(
            "TA3: when CAS fails (flag already true), the coroutine returns early and " +
                "must not modify the flag. The flag must remain true (original owner intact).",
            recoveryInFlight.get(),
        )
    }

    /**
     * TA1 / TA2: Post-delegation throw must NOT cause catch to re-release `recoveryInFlight`.
     *
     * Scenario (S5 fix protection): the CAS succeeded, `engine.tryRecovery()` returned true,
     * the success branch set `casClaimed = false` (delegating release ownership to
     * `engine.onSessionActiveChanged`'s rising-edge callback). A throw then arrives — e.g.
     * a hypothetical future addition to the success branch that throws after delegation.
     * The catch must observe `casClaimed == false` and SKIP the release; otherwise it
     * would double-clear the flag and could clobber a fresh CAS claim that won the flag
     * in the brief window between this catch and the callback firing.
     *
     * This closes Logis post-sub-fix-pass [P1]: the prior simulator did not model the
     * S5 success-then-throw path, leaving the S5 fix without runtime-path coverage.
     */
    @Test
    fun `post-delegation throw leaves flag for callback to clear`() {
        val recoveryInFlight = AtomicBoolean(false)

        simulateTriggerBCoroutine(
            recoveryInFlight = recoveryInFlight,
            preCasThrow = false,
            postCasThrow = false,
            postDelegationThrow = true,
        )

        assertTrue(
            "TA1/TA2: After casClaimed = false (delegation to onSessionActiveChanged " +
                "callback), a throw must NOT cause catch to release recoveryInFlight. " +
                "The flag must remain true — the callback owns the release. A premature " +
                "release here would double-clear and could clobber a concurrent fresh " +
                "CAS claim that won the flag in the window between catch and callback.",
            recoveryInFlight.get(),
        )
    }

    /**
     * TA3: Source-text coupling — assert that the structural literals this replica mirrors
     * still exist in production [PlaybackService.kt].
     *
     * This replica's flag-lifecycle state machine is meaningless if the production
     * `casClaimed` pattern has been rewritten without updating this test suite.
     * If either literal disappears, this test fails loudly, signalling that the
     * replica's structural assumptions no longer match production.
     *
     * Mirrors the source-scanning approach used by [KeptVowSoleMutatorTest].
     */
    @Test
    fun `production PlaybackService contains casClaimed structural literals`() {
        val projectRoot = File(System.getProperty("user.dir") ?: ".").parentFile ?: File(".")
        val serviceFile = File(
            projectRoot,
            "app/src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt",
        )
        assertTrue(
            "PlaybackService.kt must exist at the expected path for source-text coupling scan",
            serviceFile.isFile,
        )

        val sourceText = serviceFile.readText()

        assertTrue(
            "TA3: Production PlaybackService.kt must contain literal `var casClaimed = false`. " +
                "If this literal is absent, the casClaimed flag-lifecycle pattern has been " +
                "rewritten and this replica's structural assumptions no longer match production. " +
                "Update this test suite to reflect the new production structure.",
            sourceText.contains("var casClaimed = false"),
        )

        assertTrue(
            "TA3: Production PlaybackService.kt must contain literal `if (casClaimed) {`. " +
                "If this literal is absent, the catch-block CAS-ownership guard has been " +
                "rewritten and this replica's structural assumptions no longer match production. " +
                "Update this test suite to reflect the new production structure.",
            sourceText.contains("if (casClaimed) {"),
        )
    }
}
