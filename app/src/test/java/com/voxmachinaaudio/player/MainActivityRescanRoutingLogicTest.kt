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

package com.voxmachinaaudio.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * TA1 (what tested, Fixup 1 F3 retrue — Veritas pass 1, Juris P1/Scrutator):
 * exercises a LOCAL COPY of `MainActivity`'s `onRescan` tap-routing decision
 * ([onRescanRouting] below, a verbatim re-declaration of the lambda body,
 * `if (!isRunning) wake() else rescan()` followed unconditionally by
 * `probeLiveness()`), NOT `MainActivity`'s own lambda. `MainActivity` itself
 * is not unit-testable (an Activity, driven by NavHost route arguments and
 * `VoxMachinaApplication`'s application context) — house idiom, the sibling pattern
 * `StreamingLibraryContentLogicTest` already uses for UI-adjacent derivation
 * logic with no JVM seam of its own. **This test pins the routing SHAPE (the
 * decision table below), not the production wiring** — reverting
 * `MainActivity.kt`'s actual `onRescan` lambda to an unconditional `rescan()`
 * would leave every assertion here green, since nothing in this file reads
 * `MainActivity.kt`. The production wiring is witnessed by a direct read of
 * `MainActivity.kt`'s `onRescan` lambda (Scrutator's axis, gate-close) and,
 * end-to-end, by the emulator — not by this mirror. A mutation run against
 * THIS file's own [onRescanRouting] copy proves the mirror is internally
 * self-consistent; it proves nothing about whether `MainActivity.kt`'s real
 * lambda still matches it.
 *
 * TA2 (user-observable): a Scan tap with no discovery loop running must
 * trigger a retry (`wake()`), never a silent `rescan()` against a torn-down
 * socket; `probeLiveness()` must still fire on every tap so the source row
 * re-checks liveness regardless of which branch the tap took. This test
 * proves the DECISION TABLE that behavior depends on; it does not, by
 * itself, prove `MainActivity` still consults that table — see TA1.
 *
 * TA3 (semantics): pins I10 (a not-running tap routes to `wake()`, not
 * `rescan()`) and I10b (`probeLiveness()` fires on both branches) as a
 * decision-table invariant, disclosed as SHAPE-only per TA1 — the
 * production-wiring half of I10/I10b's discharge rests on Scrutator's direct
 * read of `MainActivity.kt`, not on this file.
 */
class MainActivityRescanRoutingLogicTest {

    /**
     * Reproduces `MainActivity`'s `onRescan` lambda body exactly:
     * `if (!discoveryManager.isRunning) browseSession.wake() else
     * discoveryManager.rescan()`, followed unconditionally by
     * `sourceCoordinator.probeLiveness()`. See the class TA1 above — this
     * copy is what is under test, not `MainActivity.kt` itself.
     */
    private fun onRescanRouting(
        isRunning: Boolean,
        wake: () -> Unit,
        rescan: () -> Unit,
        probeLiveness: () -> Unit,
    ) {
        if (!isRunning) {
            wake()
        } else {
            rescan()
        }
        probeLiveness()
    }

    @Test
    fun `I10 - not running routes to wake - probeLiveness still fires`() {
        var wakeCalls = 0
        var rescanCalls = 0
        var probeCalls = 0
        onRescanRouting(
            isRunning = false,
            wake = { wakeCalls++ },
            rescan = { rescanCalls++ },
            probeLiveness = { probeCalls++ },
        )
        assertEquals("a not-running tap must call wake(), never rescan()", 1, wakeCalls)
        assertEquals("rescan() must not fire on the not-running branch", 0, rescanCalls)
        assertEquals("I10b: the liveness probe fires on the wake() branch too", 1, probeCalls)
    }

    @Test
    fun `running routes to rescan - probeLiveness still fires`() {
        var wakeCalls = 0
        var rescanCalls = 0
        var probeCalls = 0
        onRescanRouting(
            isRunning = true,
            wake = { wakeCalls++ },
            rescan = { rescanCalls++ },
            probeLiveness = { probeCalls++ },
        )
        assertEquals("a running tap must call rescan(), never wake()", 1, rescanCalls)
        assertEquals("wake() must not fire on the running branch", 0, wakeCalls)
        assertEquals("I10b: the liveness probe fires on the rescan() branch too", 1, probeCalls)
    }
}
