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

package com.voxmachinaaudio.player.data.sanctum

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Confined Witness (G3) — deterministic race regression test.
 *
 * Reproduces the pre-G1 race mechanism on a single-thread coroutine
 * dispatcher mirroring production's `Dispatchers.IO.limitedParallelism(1)`:
 *
 *  1. An open interval for `axis="fidelity"` exists in the writer's
 *     per-axis open-intervals map.
 *  2. Coroutine A calls `advanceAxis("fidelity", "NEW")` — must emit ONE
 *     close-row for the prior "OLD" interval.
 *  3. During A's suspending `dao.insert(...)`, coroutine B (representing
 *     `onPausedChanged` / `onSessionCompleted`) snapshots the open-intervals
 *     map and emits its own close-rows.
 *
 * Pre-G1 ordering (emit-then-remove): B's snapshot contains "fidelity"
 * because A removed it AFTER `dao.insert` suspended; B emits a second
 * close-row. Two rows per pair, differing only by `endTs` — this was the
 * field-witnessed signature on the on-device Sanctum DB query (5 pairs
 * summing to 74.85min ≈ the 1.25h "Unwitnessed" gap that motivated
 * rev6.7.6 + Confined Witness).
 *
 * Post-G1 ordering (remove-then-suspend-insert): B's snapshot does NOT
 * contain "fidelity" because A removed it BEFORE `dao.insert` suspended;
 * B emits no row. Exactly one close-row per pair.
 *
 * The test materialises the SAME advance/close shape locally (the writer's
 * private `WriterState.openIntervals` + `closeAllOpenAxisIntervals` + the
 * `advanceAxis` close-row branch). The test directly verifies the doctrinal
 * property of the fix — `feedback_audit_scope_includes_test_sources` treats
 * test code as doctrinal. The KDoc divergence note on
 * `SanctumPropertyTestHarness.advanceAxis` (added in G3a) declares the
 * harness's intentional pre-G1 ordering for the synchronous property
 * harness; this test verifies the post-G1 ordering for the suspending
 * production path.
 *
 * Per `feedback_no_async_integration_tests_for_diagnostic_ui` — this is NOT
 * an async StateFlow integration test; it is a deterministic coroutine-
 * ordering test with explicit suspend gating via [CompletableDeferred].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SanctumWriterRaceTest {

    /** Lightweight stand-in for one row the writer would have inserted. */
    private data class FakeCloseRow(
        val axis: String,
        val startTs: Long,
        val endTs: Long,
        val value: String,
    )

    /** Mirror of [com.voxmachinaaudio.player.data.sanctum.SanctumWriter]'s
     *  private `OpenInterval`. */
    private data class OpenInterval(val value: String, val startTs: Long)

    /**
     * Fake DAO whose `insert` suspends via [CompletableDeferred] until
     * the test explicitly releases it, modelling Room's `@Insert suspend`
     * yielding the writer's single-thread dispatcher mid-call.
     *
     * **`firstInsertEntered` barrier (load-bearing for deterministic
     * race-mechanism reproduction).** The test runs on two dispatchers
     * concurrently — `runBlocking`'s own event loop drives the test
     * coroutine; `scope.async { ... }` queues A and B onto a SEPARATE
     * `Dispatchers.IO.limitedParallelism(1)`. `yield()` on the test
     * coroutine only relinquishes the runBlocking loop; it does NOT
     * guarantee A has reached its suspend point on the other dispatcher.
     * Without this barrier the test was timing-dependent: B could be
     * queued and scheduled before A actually entered `insert`, causing
     * A's resume to run BEFORE B's snapshot — which then captured the
     * post-resume state (new interval at startTs=105) rather than the
     * pre-suspend state (original interval at startTs=100). The
     * filter `startTs == 100L` then matched only A's row, hiding the
     * race. `firstInsertEntered` completes the moment A's `insert`
     * enters the gate — the test awaits it before queuing B, making
     * B's snapshot deterministically capture the still-open interval.
     */
    private class GatedFakeDao {
        val rows = mutableListOf<FakeCloseRow>()
        val insertGate = CompletableDeferred<Unit>()
        val firstInsertEntered = CompletableDeferred<Unit>()
        // Block only the FIRST insert; subsequent inserts (from coroutine B)
        // must not block — they must complete promptly to expose the race.
        private var firstSeen = false

        suspend fun insert(row: FakeCloseRow) {
            if (!firstSeen) {
                firstSeen = true
                firstInsertEntered.complete(Unit)
                insertGate.await()
            }
            rows += row
        }
    }

    // ── Production-shape closers (post-G1 ordering) ─────────────────────────

    /**
     * Mirrors post-G1 `SanctumWriter.advanceAxis` close branch verbatim:
     * **remove FIRST, then suspending insert.** Local `current` reference
     * carries the close-row columns past the remove.
     */
    private suspend fun advanceAxisFixed(
        axis: String,
        newValue: String?,
        now: Long,
        openIntervals: MutableMap<String, OpenInterval>,
        dao: GatedFakeDao,
    ) {
        val current = openIntervals[axis]
        if (current?.value == newValue) return
        if (current != null) {
            // Rite of the Confined Witness G1: remove BEFORE suspend.
            openIntervals.remove(axis)
            if (now > current.startTs) {
                dao.insert(
                    FakeCloseRow(
                        axis = axis,
                        startTs = current.startTs,
                        endTs = now,
                        value = current.value,
                    )
                )
            }
        }
        if (newValue != null) {
            openIntervals[axis] = OpenInterval(value = newValue, startTs = now)
        }
    }

    /**
     * Mirrors pre-G1 `SanctumWriter.advanceAxis` close branch verbatim:
     * **suspending insert FIRST, then remove.** Used to demonstrate the
     * test would fail on the pre-fix code (sanity check on the test
     * itself).
     */
    private suspend fun advanceAxisDefective(
        axis: String,
        newValue: String?,
        now: Long,
        openIntervals: MutableMap<String, OpenInterval>,
        dao: GatedFakeDao,
    ) {
        val current = openIntervals[axis]
        if (current?.value == newValue) return
        if (current != null) {
            if (now > current.startTs) {
                dao.insert(
                    FakeCloseRow(
                        axis = axis,
                        startTs = current.startTs,
                        endTs = now,
                        value = current.value,
                    )
                )
            }
            // Pre-G1 ordering: remove AFTER suspend. THE BUG.
            openIntervals.remove(axis)
        }
        if (newValue != null) {
            openIntervals[axis] = OpenInterval(value = newValue, startTs = now)
        }
    }

    /**
     * Mirrors `SanctumWriter.WriterState.closeAllOpenAxisIntervals`:
     * snapshot the map, clear it, emit close-rows. This is the racing
     * observer the G1 reorder defends against.
     */
    private suspend fun closeAllOpenAxisIntervals(
        now: Long,
        openIntervals: MutableMap<String, OpenInterval>,
        dao: GatedFakeDao,
    ) {
        if (openIntervals.isEmpty()) return
        val snapshot = openIntervals.toMap()
        openIntervals.clear()
        for ((axis, oi) in snapshot) {
            if (now <= oi.startTs) continue
            dao.insert(
                FakeCloseRow(
                    axis = axis,
                    startTs = oi.startTs,
                    endTs = now,
                    value = oi.value,
                )
            )
        }
    }

    // ── Tests ──────────────────────────────────────────────────────────────

    @Test
    fun `post-G1 ordering emits exactly one close-row under racing observer`() = runBlocking {
        // Single-thread dispatcher mirrors SanctumWriter's
        // Dispatchers.IO.limitedParallelism(1) confinement.
        val dispatcher = Dispatchers.IO.limitedParallelism(1)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val dao = GatedFakeDao()
        val openIntervals: MutableMap<String, OpenInterval> = mutableMapOf(
            "fidelity" to OpenInterval(value = "OLD", startTs = 100L)
        )

        try {
            // Coroutine A: advanceAxis("fidelity", "NEW") — suspends inside
            // dao.insert on the gate. Under post-G1 (advanceAxisFixed),
            // A removes "fidelity" from openIntervals BEFORE suspending.
            val a = scope.async {
                advanceAxisFixed(
                    axis = "fidelity",
                    newValue = "NEW",
                    now = 105L,
                    openIntervals = openIntervals,
                    dao = dao,
                )
            }
            // Deterministic barrier: wait until A is parked on the gate.
            // See `GatedFakeDao.firstInsertEntered` KDoc — without this,
            // cross-dispatcher timing makes B's snapshot non-deterministic.
            dao.firstInsertEntered.await()

            // Coroutine B: closeAllOpenAxisIntervals — the racing observer.
            // Under post-G1, A already removed "fidelity"; B's snapshot is
            // empty for fidelity and emits no row. Await B's completion
            // BEFORE releasing A so B's behavior is fully observed.
            val b = scope.async {
                closeAllOpenAxisIntervals(
                    now = 110L,
                    openIntervals = openIntervals,
                    dao = dao,
                )
            }
            b.await()

            // Release A's suspended insert — it commits row_A.
            dao.insertGate.complete(Unit)
            a.await()
        } finally {
            scope.cancel()
        }

        val fidelityRows = dao.rows.filter { it.axis == "fidelity" && it.startTs == 100L }
        assertEquals(
            "Post-G1 ordering must emit EXACTLY ONE close-row for the closed (axis=fidelity, startTs=100) interval",
            1,
            fidelityRows.size,
        )
        // The single surviving close-row must be A's — endTs=105 (the
        // canonical close at the value-change moment). B's would have been
        // endTs=110 if the race had fired.
        assertEquals(105L, fidelityRows.single().endTs)
    }

    @Test
    fun `pre-G1 ordering would emit two close-rows under racing observer (race-mechanism sanity)`() = runBlocking {
        // Same harness, but advanceAxisDefective inverts the ordering —
        // this is the pre-G1 code path. Asserts that the race mechanism
        // we are claiming to fix IS in fact reproducible under the defective
        // ordering — without this sanity check, the post-G1 test's
        // exactly-one-row assertion could pass for the wrong reason
        // (e.g., the racing observer never fires).
        val dispatcher = Dispatchers.IO.limitedParallelism(1)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val dao = GatedFakeDao()
        val openIntervals: MutableMap<String, OpenInterval> = mutableMapOf(
            "fidelity" to OpenInterval(value = "OLD", startTs = 100L)
        )

        try {
            val a = scope.async {
                advanceAxisDefective(
                    axis = "fidelity",
                    newValue = "NEW",
                    now = 105L,
                    openIntervals = openIntervals,
                    dao = dao,
                )
            }
            // Same deterministic barrier as the post-G1 test — wait until
            // A is parked on the gate (which, under advanceAxisDefective,
            // means A has NOT yet removed "fidelity" from openIntervals
            // because remove runs after the suspending insert).
            dao.firstInsertEntered.await()
            val b = scope.async {
                closeAllOpenAxisIntervals(
                    now = 110L,
                    openIntervals = openIntervals,
                    dao = dao,
                )
            }
            b.await()
            dao.insertGate.complete(Unit)
            a.await()
        } finally {
            scope.cancel()
        }

        val fidelityRows = dao.rows.filter { it.axis == "fidelity" && it.startTs == 100L }
        assertEquals(
            "Pre-G1 ordering must emit TWO close-rows — the field-witnessed duplicate-pair signature",
            2,
            fidelityRows.size,
        )
        // The two rows share startTs (same open interval) but differ on
        // endTs (each coroutine captured its own `now`) — the exact
        // signature observed in the on-device DB query that motivated
        // this rite.
        val endTimes = fidelityRows.map { it.endTs }.toSet()
        assertTrue(
            "Pre-G1 duplicate-pair signature: same startTs, different endTs",
            endTimes == setOf(105L, 110L),
        )
    }
}
