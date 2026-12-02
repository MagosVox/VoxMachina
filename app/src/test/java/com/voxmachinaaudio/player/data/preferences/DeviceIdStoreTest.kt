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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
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
 * Unit tests for [DeviceIdStore] — Native Tongues G2 Gate A, NT-I10.
 *
 * Uses [PreferenceDataStoreFactory.createWithPath] (pure JVM, no Android
 * Context required) injected via the internal secondary constructor — mirror
 * of [LibraryUpgradeStateStoreTest]. Each test gets an isolated DataStore
 * backed by a uniquely named `.preferences_pb` temp file.
 *
 * TA1: first read mints a value and persists it.
 * TA2: second read (same instance) returns the identical value — no re-mint.
 * TA3: a new store instance backed by the same file also returns the
 *      identical value — persistence survives process restart.
 * TA4: concurrent first-reads against the same store instance yield a single
 *      minted value across all callers — the token-eviction law (class KDoc)
 *      depends on there being exactly one DeviceId per install ever, even
 *      under a first-launch mint race.
 */
class DeviceIdStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    private fun makeStore(file: java.io.File? = null): Triple<DeviceIdStore, java.io.File, CoroutineScope> {
        val actualFile = file ?: tmp.newFile("device_id_${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(dispatcher)
        val dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { actualFile.toOkioPath() },
        )
        return Triple(DeviceIdStore(dataStore), actualFile, scope)
    }

    @Test
    fun `first read mints a non-blank UUID-shaped value and persists it`() = runTest(dispatcher) {
        val (store, _, _) = makeStore()
        val id = store.deviceId()
        assertTrue("minted DeviceId must not be blank", id.isNotBlank())
        // UUID.randomUUID().toString() shape: 8-4-4-4-12 hex groups.
        assertTrue(
            "minted DeviceId must be UUID-shaped, was: $id",
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$").matches(id),
        )
    }

    @Test
    fun `second read on the same instance returns the identical value -- no re-mint`() = runTest(dispatcher) {
        val (store, _, _) = makeStore()
        val first = store.deviceId()
        val second = store.deviceId()
        assertEquals(first, second)
    }

    @Test
    fun `value persists across a new store instance backed by the same file`() = runTest(dispatcher) {
        val (store1, file, scope1) = makeStore()
        val minted = store1.deviceId()

        // Cancel the first store's scope before opening a second DataStore on the same
        // file -- DataStore enforces singleton-per-path.
        scope1.cancel()

        val (store2, _, _) = makeStore(file)
        assertEquals(minted, store2.deviceId())
    }

    @Test
    fun `concurrent first-reads yield a single minted value`() = runTest(dispatcher) {
        val (store, _, _) = makeStore()

        val results = (1..25).map {
            async { store.deviceId() }
        }.awaitAll()

        val distinct = results.toSet()
        assertEquals(
            "every concurrent first-caller must observe the SAME minted DeviceId -- a " +
                "mint race would churn the DeviceId and, per the token-eviction law, evict " +
                "other legitimate clients' Jellyfin sessions on a shared account",
            1,
            distinct.size,
        )
    }
}

// ---------------------------------------------------------------------------
// Helper — java.io.File → okio.Path conversion (mirror LibraryUpgradeStateStoreTest.kt)
// ---------------------------------------------------------------------------

private fun java.io.File.toOkioPath(): okio.Path = absolutePath.toPath()
