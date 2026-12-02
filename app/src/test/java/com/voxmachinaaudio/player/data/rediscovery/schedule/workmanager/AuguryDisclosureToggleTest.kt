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

package com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

/**
 * Unit tests for [RediscoveryPreferenceStore.toggleAuguryDisclosureExpanded] — the atomic
 * read-modify-write that remedies the Logis P1 toggle race (Crusade of the Rediscovery
 * Augury §16 Gate 6 fixup).
 *
 * **Pre-remedy failure mode:** [AuguryShelfViewModel.toggleDisclosure] read the current
 * value via `prefStore.auguryDisclosureExpanded.first()`, computed `!current`, and wrote
 * via `setAuguryDisclosureExpanded(!current)`. Two near-simultaneous taps both read the
 * pre-toggle value, both computed the same `!current`, both wrote it — net = one flip.
 *
 * **Post-remedy guarantee:** [RediscoveryPreferenceStore.toggleAuguryDisclosureExpanded]
 * wraps the read-modify-write inside a single `dataStore.edit { }` block. DataStore
 * serializes concurrent `edit` invocations on a single writer queue per its contract;
 * two concurrent invocations therefore observe distinct pre-states and net to two flips.
 *
 * **Harness discipline (Errant P1 remedy, G6 fixup 2026-05-31):**
 * The original concurrent test used [StandardTestDispatcher] under [runTest]'s virtual
 * time. Virtual-time dispatchers serialize coroutines deterministically, so the
 * read-then-write race window never actually appeared in the harness — the test would
 * have passed even against the broken pre-remedy `first()` + `set()` code. To prove the
 * remedy actually closes a race that the harness CAN expose, the concurrent tests below
 * use a multi-threaded [Dispatchers.Default] inside [runBlocking] and a pure ad-hoc
 * DataStore (no test dispatcher), exercising real OS-thread interleaving. The negative
 * control test reproduces the pre-remedy `first()` + `setX(!current)` pattern inline
 * against the same DataStore harness and asserts the WRONG final value, demonstrating
 * both that the harness exposes the race AND that the atomic `edit { }` is what makes
 * the positive test pass.
 *
 * Test infrastructure for the non-concurrent test mirrors
 * [com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStoreTest]:
 * pure-JVM [PreferenceDataStoreFactory.createWithPath] backed by a `.preferences_pb`
 * temp file, [StandardTestDispatcher] + [runTest].
 */
class AuguryDisclosureToggleTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    /**
     * Build an isolated [RediscoveryPreferenceStore] backed by a unique temp file.
     * File name carries a UUID to prevent cross-test bleed in parallel execution.
     */
    private fun makeStore(): Pair<RediscoveryPreferenceStore, CoroutineScope> {
        val file = tmp.newFile("augury_disclosure_${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(dispatcher)
        val dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { file.toOkioPath() },
        )
        return RediscoveryPreferenceStore(dataStore) to scope
    }

    /**
     * Build an isolated [androidx.datastore.core.DataStore] of [Preferences] running on a
     * real coroutine scope (NOT a test dispatcher) so concurrent edits exercise real
     * OS-thread interleaving rather than virtual-time serialization.
     *
     * Returns both the store and a [RediscoveryPreferenceStore] wrapper sharing the same
     * underlying file/state — the positive test uses the wrapper's
     * `toggleAuguryDisclosureExpanded`; the negative control test uses the raw store to
     * drive the pre-remedy non-atomic pattern inline.
     */
    private fun makeRealConcurrentStore(): Pair<
        androidx.datastore.core.DataStore<Preferences>,
        RediscoveryPreferenceStore,
    > {
        val file = tmp.newFile("augury_disclosure_real_${UUID.randomUUID()}.preferences_pb")
        // Long-lived scope dedicated to the DataStore actor — uses Default (multi-thread).
        val scope = CoroutineScope(Dispatchers.Default)
        val dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { file.toOkioPath() },
        )
        return dataStore to RediscoveryPreferenceStore(dataStore)
    }

    /**
     * Same key the production store uses (mirrors
     * `RediscoveryPreferenceStore.KEY_AUGURY_DISCLOSURE_EXPANDED`). Re-declared here
     * so the negative-control test can drive raw reads/writes against the underlying
     * DataStore without depending on test-visibility into private companion state.
     */
    private val keyAuguryDisclosureExpanded =
        booleanPreferencesKey("augury_disclosure_expanded")

    /**
     * **atomicToggle_flipsValue** — basic round-trip.
     *
     * Start false → toggle → reads true. Start true → toggle → reads false. Confirms the
     * inverse-write contract within a single `dataStore.edit` block.
     */
    @Test
    fun `atomic toggle flips value`() = runTest(dispatcher) {
        val (store, _) = makeStore()

        store.setAuguryDisclosureExpanded(false)
        store.toggleAuguryDisclosureExpanded()
        assertEquals(true, store.auguryDisclosureExpanded.first())

        store.toggleAuguryDisclosureExpanded()
        assertEquals(false, store.auguryDisclosureExpanded.first())
    }

    /**
     * **atomicToggle_underConcurrentDoubleInvocation_netsTwoFlips** — the race remedy proof.
     *
     * Harness: real [Dispatchers.Default] (multi-threaded) inside [runBlocking]. Two
     * concurrent `async` jobs both invoke the atomic `toggleAuguryDisclosureExpanded()`.
     * Assert the final value is `false` — two flips from a `false` seed must net to two
     * flips (false → true → false) under DataStore's `edit { }` writer-queue serialization.
     *
     * The negative-control test below proves this harness CAN expose the read-then-write
     * race against the pre-remedy pattern; this test then proves the atomic remedy closes
     * the race under the same exposure.
     */
    @Test
    fun `atomic toggle under concurrent double invocation nets two flips`() = runBlocking {
        val (_, store) = makeRealConcurrentStore()
        store.setAuguryDisclosureExpanded(false)

        // Fan out two concurrent edits on Dispatchers.Default — real OS-thread interleaving.
        val jobs = listOf(
            async(Dispatchers.Default) { store.toggleAuguryDisclosureExpanded() },
            async(Dispatchers.Default) { store.toggleAuguryDisclosureExpanded() },
        )
        jobs.awaitAll()

        assertEquals(
            "Two concurrent atomic toggles must net to two flips (false → true → false), " +
                "not collapse to one (false → true). DataStore.edit { } serializes the " +
                "writer queue; the second edit observes the first's post-state and inverts " +
                "it again.",
            false,
            store.auguryDisclosureExpanded.first(),
        )
    }

    /**
     * **negativeControl_preRemedyPatternCollapsesUnderRace** — proves the harness exposes
     * the race.
     *
     * Inlines the pre-remedy `first()` + `setX(!current)` pattern as two concurrent jobs
     * driven via [Dispatchers.Default] (real threads), with a deliberate yield between
     * read and write to widen the race window. Under the pre-remedy pattern both jobs
     * observe the pre-seed `false`, both compute `true`, both write `true` — the final
     * value collapses to `true` instead of the correct `false`.
     *
     * If this test ever flips to "two flips netted correctly" the harness has stopped
     * exposing the race and the positive concurrent test above silently loses its proof.
     * Sibling assertion failure would alert.
     *
     * Tolerance note: real-thread races are probabilistic. To make the failure mode
     * deterministic the read and write are separated by a [kotlinx.coroutines.yield] —
     * the second job's read fires while the first job's write is still suspended in
     * DataStore's edit pipeline. Empirically this collapses to the wrong answer on every
     * run; if a future JVM/dispatcher change ever defeats the widening, the test would
     * become flaky rather than silently passing.
     */
    @Test
    fun `negative control - pre-remedy non-atomic pattern collapses under same race harness`() = runBlocking {
        val (dataStore, _) = makeRealConcurrentStore()
        // Seed the key explicitly to false so both racers see the same pre-state.
        dataStore.edit { it[keyAuguryDisclosureExpanded] = false }

        // Inline the pre-remedy pattern: `first()` then `setX(!current)`. The two reads
        // race against each other; without the atomic `edit { }` enclosing both, both
        // racers observe `false` and both write `true`.
        suspend fun preRemedyToggle() {
            val current = dataStore.data.map { it[keyAuguryDisclosureExpanded] ?: false }.first()
            // Yield between read and write to widen the race window under Dispatchers.Default.
            kotlinx.coroutines.yield()
            dataStore.edit { it[keyAuguryDisclosureExpanded] = !current }
        }

        val jobs = listOf(
            async(Dispatchers.Default) { preRemedyToggle() },
            async(Dispatchers.Default) { preRemedyToggle() },
        )
        jobs.awaitAll()

        val finalValue = dataStore.data.map { it[keyAuguryDisclosureExpanded] ?: false }.first()
        assertEquals(
            "NEGATIVE CONTROL: the pre-remedy `first()` + `setX(!current)` pattern MUST " +
                "collapse two concurrent invocations to a single flip under real-thread " +
                "race exposure. If this asserts `false` the harness has stopped exposing " +
                "the race and the sibling positive test silently loses its proof. The " +
                "atomic `edit { }` in `toggleAuguryDisclosureExpanded` is what closes the " +
                "window — this test proves the window exists.",
            true,
            finalValue,
        )
    }

    /**
     * **atomicToggle_initialNullDefaultsToFalse** — fresh-store default contract.
     *
     * On a freshly-constructed store with no prior write, the underlying key is absent.
     * The toggle's `prefs[KEY] ?: false` default treats absence as `false` → toggle
     * writes `true`. Confirms the seed-from-default path used on first cold launch
     * after install (no Regent ratification has yet persisted a value).
     */
    @Test
    fun `atomic toggle with no prior write defaults to false then flips to true`() = runTest(dispatcher) {
        val (store, _) = makeStore()

        // Sanity-check: the read-side Flow returns false on absent key.
        assertEquals(false, store.auguryDisclosureExpanded.first())

        store.toggleAuguryDisclosureExpanded()
        assertTrue(
            "After a single toggle from the fresh-store default, the value must be true.",
            store.auguryDisclosureExpanded.first(),
        )
    }
}

// ---------------------------------------------------------------------------
// Helper — java.io.File → okio.Path conversion (mirrors LibraryUpgradeStateStoreTest)
// ---------------------------------------------------------------------------

/** Convert a [java.io.File] to an [okio.Path] for [PreferenceDataStoreFactory.createWithPath]. */
private fun java.io.File.toOkioPath(): okio.Path = absolutePath.toPath()
