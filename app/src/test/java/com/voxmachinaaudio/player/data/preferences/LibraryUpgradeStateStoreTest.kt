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

package com.voxmachinaaudio.player.data.preferences

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

/**
 * Unit tests for [LibraryUpgradeStateStore].
 *
 * Uses [PreferenceDataStoreFactory.createWithPath] (pure JVM, no Android Context required)
 * injected via the internal secondary constructor. Each test gets an isolated DataStore
 * backed by a uniquely named `.preferences_pb` temp file — mandatory extension for
 * [PreferenceDataStoreFactory] (throws otherwise).
 *
 * TA1 (all tests): [LibraryUpgradeStateStore.nicheTagSchemaVersion] and
 *     [LibraryUpgradeStateStore.setNicheTagSchemaVersion] persistence contract.
 * TA2 (all tests): The schema-version sentinel correctly gates the one-shot niche-tag
 *     re-extraction pass — if the store is corrupt or the value is wrong, the pass either
 *     re-runs (safe re-extraction) or is skipped (no silent data loss).
 * TA3 (all tests): DataStore read/write semantics via [PreferenceDataStoreFactory] on JVM;
 *     per-test file isolation prevents cross-test bleed; instance restart confirms on-disk
 *     persistence across JVM restarts.
 *
 * Rite of Niche Fidelity — Gate 2.
 */
class LibraryUpgradeStateStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Dispatcher shared across all tests. StandardTestDispatcher is eager-execution-free. */
    private val dispatcher = StandardTestDispatcher()

    /**
     * Create an isolated [LibraryUpgradeStateStore] backed by a unique temp file.
     * File name includes UUID to prevent cross-test bleed if tests run in parallel.
     * Returns a triple of (store, file, scope) — the scope must be cancelled before
     * creating a second store backed by the same file (DataStore enforces singleton-per-path).
     */
    private fun makeStore(file: java.io.File? = null): Triple<LibraryUpgradeStateStore, java.io.File, CoroutineScope> {
        val actualFile = file ?: tmp.newFile("upgrade_state_${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(dispatcher)
        val dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { actualFile.toOkioPath() },
        )
        return Triple(LibraryUpgradeStateStore(dataStore), actualFile, scope)
    }

    // -------------------------------------------------------------------------
    // Default value
    // -------------------------------------------------------------------------

    /**
     * TA1: Default value is 0 when the store has never been written.
     * TA2: On first launch after schema upgrade, the sentinel reads 0, triggering the
     *      one-shot re-extraction pass.
     * TA3: DataStore `?.data.first()[key] ?: 0` default when key is absent.
     */
    @Test
    fun `default niche tag schema version is zero`() = runTest(dispatcher) {
        val (store, _, _) = makeStore()
        assertEquals(0, store.nicheTagSchemaVersion())
    }

    // -------------------------------------------------------------------------
    // Write then read
    // -------------------------------------------------------------------------

    /**
     * TA1: After writing version 1, [nicheTagSchemaVersion] returns 1.
     * TA2: After the one-shot pass completes, the sentinel is persisted so the pass
     *      is not repeated on the next app launch.
     * TA3: DataStore `edit { it[KEY] = v }` followed by `data.first()[KEY]` round-trips correctly.
     */
    @Test
    fun `write version 1 then read returns 1`() = runTest(dispatcher) {
        val (store, _, _) = makeStore()
        store.setNicheTagSchemaVersion(1)
        assertEquals(1, store.nicheTagSchemaVersion())
    }

    // -------------------------------------------------------------------------
    // Persistence across instance restart
    // -------------------------------------------------------------------------

    /**
     * TA1: After writing version 1 and constructing a new store instance backed by the
     *      same file, [nicheTagSchemaVersion] still returns 1.
     * TA2: The sentinel survives process restarts — the one-shot pass does not re-run on
     *      every launch after the first successful completion.
     * TA3: [PreferenceDataStoreFactory] writes to the `.preferences_pb` file on disk;
     *      a new instance reading the same path sees the persisted value.
     */
    @Test
    fun `version 1 persists across new store instance backed by same file`() = runTest(dispatcher) {
        val (store1, file, scope1) = makeStore()
        store1.setNicheTagSchemaVersion(1)

        // Cancel the first store's coroutine scope before opening a second on the same file.
        // DataStore enforces singleton-per-path: two active DataStores on the same file throw ISE.
        scope1.cancel()

        // Create a new store instance pointing at the same file — simulates process restart.
        val (store2, _, _) = makeStore(file)
        assertEquals(1, store2.nicheTagSchemaVersion())
    }

    // -------------------------------------------------------------------------
    // Overwrite
    // -------------------------------------------------------------------------

    /**
     * TA1: Writing version 2 after version 1 returns 2 on the next read.
     * TA2: Future sentinel bumps (Pass C, Pass D, etc.) correctly overwrite the old value —
     *      the pass does not re-run after a version bump.
     * TA3: DataStore `edit` is monotonically overwriting; no value stacks.
     */
    @Test
    fun `overwrite version 1 with version 2 reads back 2`() = runTest(dispatcher) {
        val (store, _, _) = makeStore()
        store.setNicheTagSchemaVersion(1)
        store.setNicheTagSchemaVersion(2)
        assertEquals(2, store.nicheTagSchemaVersion())
    }
}

// ---------------------------------------------------------------------------
// Helper — java.io.File → okio.Path conversion
// ---------------------------------------------------------------------------

/** Convert a [java.io.File] to an [okio.Path] for [PreferenceDataStoreFactory.createWithPath]. */
private fun java.io.File.toOkioPath(): okio.Path = absolutePath.toPath()
