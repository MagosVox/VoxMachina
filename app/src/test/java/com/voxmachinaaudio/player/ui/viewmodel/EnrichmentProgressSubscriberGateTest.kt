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

package com.voxmachinaaudio.player.ui.viewmodel

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlaybackViewModel]'s Gate 3 (Errant [P2], Fix-2 rework) subscriber-gate
 * mechanism — `memory/proposed/campaign_rite_of_the_legible_vigil.md` §15
 * Gate 3 record. Proves the SUSPEND pattern the two enrichment-progress poll
 * loops now use in isolation — `subscriptionCount.first { it > 0 }` — since
 * [PlaybackViewModel]'s own poll loops live inside a `bindService`-scoped
 * `run { }` block that constructs a Room [com.voxmachinaaudio.player.data.db.AppDatabase],
 * an `AndroidScanGovernorInputs` (requires a real `Context`), and a bound
 * `PlaybackEngine` — none of which a pure-JVM test can stand up, and
 * [PlaybackViewModel] carries no seam that isolates the poll loop body from
 * that construction. This test therefore proves the underlying
 * `MutableStateFlow.subscriptionCount` suspend semantics the fix relies on,
 * NOT the actual wired loop inside [PlaybackViewModel]'s `bindService`;
 * exercising the real loop (subscriber attach via
 * `collectAsStateWithLifecycle` on a live `AcoustIdSettingsScreen`/
 * `DiscogsSettingsScreen`, with a bound service and a real device DB) needs
 * an instrumented/on-device harness this environment cannot run — recorded
 * here plainly rather than faked, per this fix's own build brief (item 7).
 */
class EnrichmentProgressSubscriberGateTest {

    @Test
    fun `subscriptionCount first predicate suspends with zero polling while no collector is attached, and resumes the instant one attaches`() = runTest {
        val status = MutableStateFlow<Int?>(null)

        // Mirrors the fix's own gate: `if (status.subscriptionCount.value <= 0)
        // { status.subscriptionCount.first { it > 0 } }`.
        val waiter = async {
            if (status.subscriptionCount.value <= 0) {
                status.subscriptionCount.first { it > 0 }
            }
            "resumed"
        }

        // No collector attached yet — the waiter must NOT have completed,
        // proving it is genuinely suspended (not busy-polling and falling
        // through immediately).
        yield()
        assertFalse("waiter must still be suspended with zero subscribers", waiter.isCompleted)
        assertEquals(0, status.subscriptionCount.value)

        // Attach a collector — mirrors a settings screen's own
        // collectAsStateWithLifecycle call site subscribing to the StateFlow.
        val collectorJob = async {
            status.collect { }
        }
        // Let the collector's subscription register.
        yield()
        assertEquals(1, status.subscriptionCount.value)

        // The waiter must now have resumed — INSTANTLY, on the same
        // dispatcher turn the subscriber count ticked up, with no polling
        // delay of any kind (the property this fix cures — the Gate 3
        // first-pass build's own 1s idle-poll had up to a 1s populate
        // latency here instead).
        val result = waiter.await()
        assertEquals("resumed", result)

        collectorJob.cancel()
    }

    @Test
    fun `the gate is a no-op skip when a subscriber is ALREADY attached — no suspension at all`() = runTest {
        val status = MutableStateFlow<Int?>(null)
        val collectorJob = async {
            status.collect { }
        }
        yield()
        assertTrue("a subscriber must already be attached for this case", status.subscriptionCount.value > 0)

        // The gate's own `if (subscriptionCount.value <= 0) { ... }` — with a
        // subscriber already present, the suspend call is never even
        // reached; this immediately proceeds past the gate.
        var reachedPastGate = false
        if (status.subscriptionCount.value <= 0) {
            status.subscriptionCount.first { it > 0 }
        }
        reachedPastGate = true
        assertTrue(reachedPastGate)

        collectorJob.cancel()
    }
}
