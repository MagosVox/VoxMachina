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

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.work.OneTimeWorkRequest
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.UsbSpeedClass
import com.voxmachinaaudio.player.audio.diagnostics.DacCapabilities
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.diagnostics.IdentityKey
import com.voxmachinaaudio.player.audio.witness.WitnessWorker
import com.voxmachinaaudio.player.persistence.WitnessStore
import com.voxmachinaaudio.player.persistence.WitnessedModelsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

/**
 * JVM unit tests for the [executeWitnessCommit] core logic.
 *
 * Tests exercise the full commit sequence without constructing an
 * [AndroidViewModel] — uses injectable [WitnessedModelsStore] (backed
 * by [PreferenceDataStoreFactory.createWithPath]) and fake [WorkEnqueuer].
 *
 * **Invariants tested:**
 * - TA1: DataStore write failure → no enqueue, no flourish.
 * - TA2: Successful sequence → set updated, unique work enqueued with
 *   correct name, flourish emitted once.
 * - TA3: Re-tap (two rapid commits) → two enqueue calls (KEEP policy
 *   de-duplication is WorkManager's responsibility); set has exactly one entry.
 * - TA4: Scope cancellation of a sibling coroutine does NOT cancel the
 *   commit coroutine (viewModelScope independence).
 * - TA8: Enqueue failure → set contains identity key (NOT rolled back),
 *   no flourish emitted.
 *
 * Rite of the Witnessing — G2 Tests 1–4, 8.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WitnessCommitLogicTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun java.io.File.toOkioPath(): okio.Path = absolutePath.toPath()

    private fun makeStore(scope: CoroutineScope): WitnessedModelsStore {
        val file = tmp.newFile("witnessed_${UUID.randomUUID()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.createWithPath(
            scope = scope,
            produceFile = { file.toOkioPath() },
        )
        return WitnessedModelsStore(dataStore = ds, scope = scope)
    }

    private fun flourishSink() = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Minimal DeviceDiagnostics for witness tests. */
    private fun testDevice(
        name: String = "Test DAC",
        vid: Int = 0x2972,
        pid: Int = 0x0047,
        dacCapabilities: DacCapabilities? = null,
    ): DeviceDiagnostics = DeviceDiagnostics(
        vendorId = vid,
        productId = pid,
        deviceName = name,
        audioSpecVersion = 0x0200,
        altSettingCount = 1,
        chosenAltSetting = 1,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS,
        clockRangeQuerySucceeded = true,
        setCurSucceeded = true,
        discoveredSampleRates = setOf(44_100, 96_000),
        scanLog = emptyList(),
        dacCapabilities = dacCapabilities,
    )

    // -------------------------------------------------------------------------
    // Test 1 — DataStore write failure path
    // -------------------------------------------------------------------------

    /**
     * TA1: When the DataStore write throws, the enqueuer is NOT called and
     * no flourish is emitted.
     *
     * Simulated by a throwing [WitnessedModelsStore] fake that overrides
     * [WitnessedModelsStore.markWitnessed] to throw [IOException].
     */
    @Test
    fun `Test 1 - DataStore write failure stops enqueue and flourish`() = runTest(dispatcher) {
        val enqueueLog = mutableListOf<String>()
        val fakeEnqueuer = WorkEnqueuer { name, _ -> enqueueLog.add(name) }

        val throwingStore = ThrowingWitnessStore()
        val flourish = flourishSink()

        val received = mutableListOf<Unit>()
        val collectJob = launch { flourish.collect { received.add(it) } }

        executeWitnessCommit(testDevice(), throwingStore, fakeEnqueuer, flourish)

        advanceUntilIdle()
        collectJob.cancel()

        assertTrue("No enqueue on DataStore failure", enqueueLog.isEmpty())
        assertTrue("No flourish on DataStore failure", received.isEmpty())
    }

    // -------------------------------------------------------------------------
    // Test 2 — Successful witness sequence
    // -------------------------------------------------------------------------

    /**
     * TA2: Successful path → set updated with identity key, enqueueUnique called
     * with name "witness:{key}" + correct request, flourish emitted once.
     */
    @Test
    fun `Test 2 - Successful witness sequence updates set enqueues and emits flourish`() =
        runTest(dispatcher) {
            val scope = CoroutineScope(dispatcher)
            val store = makeStore(scope)
            val enqueueLog = mutableListOf<Pair<String, OneTimeWorkRequest>>()
            val fakeEnqueuer = WorkEnqueuer { name, req -> enqueueLog.add(name to req) }
            val flourish = flourishSink()

            val received = mutableListOf<Unit>()
            val collectJob = launch { flourish.collect { received.add(it) } }

            val device = testDevice(name = "Topping E50", vid = 0x2972, pid = 0x0047)
            val expectedKey = IdentityKey.of(device)

            executeWitnessCommit(device, store, fakeEnqueuer, flourish)
            advanceUntilIdle()
            collectJob.cancel()

            // Set updated — use isWitnessed (authoritative direct DataStore read) rather
            // than witnessedModels.value which requires an active subscriber to emit.
            val isWitnessed = store.isWitnessed(expectedKey)
            assertTrue(
                "Set should contain identity key after successful commit",
                isWitnessed,
            )

            // WorkManager enqueue called with correct unique name
            assertEquals("One enqueue call expected", 1, enqueueLog.size)
            assertEquals(
                "Unique work name must be 'witness:${expectedKey}'",
                "witness:$expectedKey",
                enqueueLog[0].first,
            )

            // Flourish emitted once
            assertEquals("Flourish emitted exactly once", 1, received.size)
            scope.cancel()
        }

    // -------------------------------------------------------------------------
    // Test 3 — Re-tap during async window
    // -------------------------------------------------------------------------

    /**
     * TA3: Two rapid [executeWitnessCommit] calls with same device. Both
     * complete successfully. The set contains exactly one entry for the
     * identity key. Two [WorkEnqueuer.enqueueUnique] calls are made (the
     * KEEP de-duplication is WorkManager's responsibility, not the ViewModel's).
     */
    @Test
    fun `Test 3 - Re-tap same device produces single set entry and two enqueue calls`() =
        runTest(dispatcher) {
            val scope = CoroutineScope(dispatcher)
            val store = makeStore(scope)
            val enqueueLog = mutableListOf<String>()
            val fakeEnqueuer = WorkEnqueuer { name, _ -> enqueueLog.add(name) }
            val flourish = flourishSink()
            val device = testDevice()
            val expectedKey = IdentityKey.of(device)

            executeWitnessCommit(device, store, fakeEnqueuer, flourish)
            executeWitnessCommit(device, store, fakeEnqueuer, flourish)
            advanceUntilIdle()

            // Set has exactly one entry (DataStore set is idempotent — adding same key twice is a no-op)
            val witnessed = store.witnessedModels.first { it != null }!!
            assertEquals("Set should contain exactly one entry for the device", 1, witnessed.size)
            assertTrue("Entry should be the device's identity key", witnessed.contains(expectedKey))

            // Both taps enqueued (KEEP policy honoring is WorkManager's job)
            assertEquals("Both taps should attempt enqueue", 2, enqueueLog.size)
            assertTrue("Both enqueue calls use correct name", enqueueLog.all { it == "witness:$expectedKey" })
            scope.cancel()
        }

    // -------------------------------------------------------------------------
    // Test 4 — Scope cancellation of sibling does not cancel commit coroutine
    // -------------------------------------------------------------------------

    /**
     * TA4: Cancelling a sibling coroutine in the same scope does NOT cancel
     * an in-flight commit coroutine. The commit completes, the set is updated.
     *
     * Simulates the key invariant: viewModelScope is activity-scoped; a UI
     * composable scope cancelling (e.g., Settings screen dismissed) does NOT
     * propagate into the commit coroutine.
     */
    @Test
    fun `Test 4 - Sibling coroutine cancellation does not abort commit`() =
        runTest(dispatcher) {
            val scope = CoroutineScope(dispatcher)
            val store = makeStore(scope)
            val enqueueLog = mutableListOf<String>()
            val fakeEnqueuer = WorkEnqueuer { name, _ -> enqueueLog.add(name) }
            val flourish = flourishSink()
            val device = testDevice()
            val expectedKey = IdentityKey.of(device)

            // Launch a sibling coroutine in the same scope and cancel it immediately.
            val sibling = scope.launch {
                // Simulates a UI coroutine tied to the Settings screen composable scope.
                kotlinx.coroutines.delay(Long.MAX_VALUE)
            }
            sibling.cancel()

            // Now launch the commit in the same scope.
            val commitJob = scope.launch {
                executeWitnessCommit(device, store, fakeEnqueuer, flourish)
            }
            commitJob.join()
            advanceUntilIdle()

            val witnessed = store.witnessedModels.first { it != null }!!
            assertTrue(
                "Commit must complete even when sibling coroutine is cancelled",
                witnessed.contains(expectedKey),
            )
            assertEquals("Enqueue must be called after commit completes", 1, enqueueLog.size)
            scope.cancel()
        }

    // -------------------------------------------------------------------------
    // Test 9 — A device whose only alts are sync NONE still commits a profile list
    // -------------------------------------------------------------------------

    /**
     * A DAC whose every alt carries [SyncType.NONE] (e.g. a UAC1 full-speed
     * Bluetooth dongle with no declared sync) is not skipped: the enqueued
     * payload carries its alts with `"sync":"none"`.
     */
    @Test
    fun `Test 9 - NONE-sync only device enqueues a non-empty profile list`() =
        runTest(dispatcher) {
            val scope = CoroutineScope(dispatcher)
            val store = makeStore(scope)
            val enqueueLog = mutableListOf<Pair<String, OneTimeWorkRequest>>()
            val fakeEnqueuer = WorkEnqueuer { name, req -> enqueueLog.add(name to req) }
            val flourish = flourishSink()

            val noneAlts = (1..2).map { alt ->
                DescriptorProfile(
                    interfaceNumber = 4,
                    alternateSetting = alt,
                    endpointAddress = 0x01,
                    feedbackEndpointAddress = 0,
                    syncType = SyncType.NONE,
                    channelCount = 2,
                    subslotSize = 2,
                    bitResolution = 16,
                    maxPacketSize = 192,
                    sampleRates = setOf(44_100, 48_000),
                    usbSpeedClass = UsbSpeedClass.FULL,
                    isUac1 = true,
                )
            }
            val device = testDevice(
                dacCapabilities = DacCapabilities(
                    dsdProfile = DsdCapabilityScanner.DacDsdProfile(),
                    descriptorProfiles = noneAlts,
                ),
            )

            executeWitnessCommit(device, store, fakeEnqueuer, flourish)
            advanceUntilIdle()

            assertEquals("One enqueue call expected", 1, enqueueLog.size)
            val json = enqueueLog[0].second.workSpec.input.getString(WitnessWorker.KEY_PROFILES_JSON)
            assertTrue("Profile list must be non-empty, was $json", json != null && json != "[]")
            assertEquals("Both NONE alts transmitted", 2, json!!.split("{\"alt\":").size - 1)
            assertTrue("Payload carries sync none: $json", json.contains("\"sync\":\"none\""))
            scope.cancel()
        }

    // -------------------------------------------------------------------------
    // Test 8 — Enqueue failure swallow (Regent ruling C)
    // -------------------------------------------------------------------------

    /**
     * TA8: When [WorkEnqueuer.enqueueUnique] throws, the DataStore write is
     * NOT rolled back — identity key is in the set — no flourish is emitted.
     * This is the sixth named approximation source (phantom local entry).
     */
    @Test
    fun `Test 8 - Enqueue failure swallowed, set NOT rolled back, no flourish`() =
        runTest(dispatcher) {
            val scope = CoroutineScope(dispatcher)
            val store = makeStore(scope)
            val throwingEnqueuer = WorkEnqueuer { _, _ ->
                throw IllegalStateException("WorkManager harness uninitialized (test)")
            }
            val flourish = flourishSink()

            val received = mutableListOf<Unit>()
            val collectJob = launch { flourish.collect { received.add(it) } }

            val device = testDevice()
            val expectedKey = IdentityKey.of(device)

            executeWitnessCommit(device, store, throwingEnqueuer, flourish)
            advanceUntilIdle()
            collectJob.cancel()

            // (a) Set CONTAINS the identity key — DataStore was NOT rolled back.
            val witnessed = store.witnessedModels.first { it != null }!!
            assertTrue(
                "Set must contain identity key even when enqueue fails (no rollback)",
                witnessed.contains(expectedKey),
            )

            // (b) No flourish emitted.
            assertTrue(
                "No flourish should be emitted when enqueue fails",
                received.isEmpty(),
            )
            // (c) The WARN log is emitted — observable via logcat in production;
            //     we can't capture android.util.Log in JVM tests without Robolectric,
            //     but the code path is covered by this test execution.
            scope.cancel()
        }
}

// =============================================================================
// Test helpers
// =============================================================================

/**
 * A [WitnessStore] fake that throws [java.io.IOException] on [markWitnessed].
 * Used to simulate DataStore failure in Test 1.
 *
 * Implements [WitnessStore] directly — avoids subclassing the final
 * [WitnessedModelsStore] class.
 */
private class ThrowingWitnessStore : WitnessStore {
    override val witnessedModels = kotlinx.coroutines.flow.MutableStateFlow<Set<String>?>(emptySet())
    override suspend fun isWitnessed(key: String): Boolean = false
    override suspend fun markWitnessed(key: String) {
        throw java.io.IOException("DataStore write failure (simulated)")
    }
}
