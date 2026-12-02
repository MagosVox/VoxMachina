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

import com.voxmachinaaudio.player.data.db.LibraryRootDao
import com.voxmachinaaudio.player.data.db.LibraryRootEntity
import com.voxmachinaaudio.player.data.saf.FakeStorageVolumeProvider
import com.voxmachinaaudio.player.data.saf.VolumeSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * JVM unit tests for grant-time UUID resolution in
 * [PlaybackViewModel.onLibraryRootGranted].
 *
 * TA1 (what tested): Calls [PlaybackViewModel.onLibraryRootGranted] with various
 *   treeUri shapes (primary externalstorage, UUID-segment externalstorage with
 *   matching / non-matching [FakeStorageVolumeProvider], vendor authority with
 *   non-UUID segment) and verifies the [LibraryRootEntity.volumeUuid] field in the
 *   row passed to [LibraryRootDao.add]. Also covers the duplicate-row back-fill path
 *   (where [LibraryRootDao.add] returns -1L under [androidx.room.OnConflictStrategy.IGNORE])
 *   and the monotone discipline (existing UUID not overwritten by null on transient failure).
 *
 * TA2 (user-observable): After the Ephemeral Census G3 widening:
 *   - SD card and AOSP-USB-routed drives have their stable UUID stored at grant time,
 *     enabling mount-rotation auto-recovery across power cycles.
 *   - Primary emulated storage grants store null UUID (Android contract; correct, not missing).
 *   - Vendor-authority USB grants (Samsung MyFiles, Sony Files) store null UUID and
 *     anchor by treeUri — the user's drives scan and play without crashing.
 *   - Returning users who re-grant an already-persisted root have their UUID back-filled
 *     without losing any other persisted data.
 *
 * TA3 (semantics): Preserves gate invariants of the Rite of the Ephemeral Census — Gate 3:
 *   - I-G3-1: 3-arg signature of [PlaybackViewModel.onLibraryRootGranted] is unchanged;
 *     UUID resolution is internal.
 *   - I-G3-2: UUID write is monotone — null→UUID permitted; UUID→null forbidden (transient
 *     resolution failure leaves existing UUID intact); UUID_A→UUID_B not applicable at G3
 *     (G3 only writes at grant time; no cross-grant UUID mismatch case at this gate).
 *   - I-G3-3: Vendor-authority grants with no UUID-shaped rootDocId segment land with
 *     volumeUuid = null and never error.
 *
 * Test dispatcher strategy: same [UnconfinedTestDispatcher] instance passed to both
 * [Dispatchers.setMain] and [runTest] so [PlaybackViewModel.viewModelScope] and the
 * test scheduler share a single [kotlinx.coroutines.test.TestCoroutineScheduler].
 * The same instance is also injected as the IO dispatcher via the third parameter of
 * [PlaybackViewModel.bindLibraryRootDepsForTest] so the `viewModelScope.launch(grantIoDispatcher)`
 * body runs on the test scheduler. Without this injection [advanceUntilIdle] cannot
 * drain the coroutine deterministically — real IO threads execute across test boundaries,
 * causing non-deterministic pass/fail depending on test ordering.
 * [advanceUntilIdle] drains the viewModelScope launch before assertions.
 *
 * Rite of the Ephemeral Census — Gate 3 second-fixup (2026-06-06).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelLibraryRootGrantTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // =========================================================================
    // FakeLibraryRootDao — in-memory DAO tracking add() and updateVolumeUuid()
    // =========================================================================

    /**
     * Minimal [LibraryRootDao] fake. Stores the most recent [add] entity for
     * assertion and records [updateVolumeUuid] calls. [add] returns a positive
     * row-id by default (novel grant path); tests that exercise the back-fill
     * path configure [addReturnValue] to -1L.
     */
    private class FakeLibraryRootDao(
        var addReturnValue: Long = 1L,
    ) : LibraryRootDao {

        val addedEntities = mutableListOf<LibraryRootEntity>()
        data class UpdateUuidCall(val treeUri: String, val uuid: String)
        val updateVolumeUuidCalls = mutableListOf<UpdateUuidCall>()

        // ---- LibraryRootDao contract ----

        override fun observeAll(): Flow<List<LibraryRootEntity>> = emptyFlow()
        override suspend fun all(): List<LibraryRootEntity> = emptyList()
        override suspend fun add(entity: LibraryRootEntity): Long {
            addedEntities += entity
            return addReturnValue
        }
        override suspend fun remove(treeUri: String): Int = 0
        override suspend fun touchLastScan(treeUri: String, timestamp: Long) {}
        override suspend fun updateVolumeUuid(treeUri: String, uuid: String) {
            updateVolumeUuidCalls += UpdateUuidCall(treeUri, uuid)
        }
        // Rite of the Kept Covenant — Gate 1 (2026-07-20): the Gate-4 `updateTreeUri`
        // no-op stub is retired along with the DAO method itself (campaign §3 D2).
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun makeVm(): PlaybackViewModel = PlaybackViewModel()

    /** Externalstorage authority — primary segment treeUri. */
    private val primaryUri =
        "content://com.android.externalstorage.documents/tree/primary%3A"
    private val primaryAuthority = "com.android.externalstorage.documents"

    /** Externalstorage authority — UUID-segment treeUri for SD card or USB drive. */
    private fun uuidUri(uuid: String) =
        "content://com.android.externalstorage.documents/tree/$uuid%3A"

    /** Samsung MyFiles vendor authority treeUri (opaque rootDocId). */
    private val samsungUri =
        "content://com.sec.android.app.myfiles.FileProvider/tree/root%3A"
    private val samsungAuthority = "com.sec.android.app.myfiles.FileProvider"

    // =========================================================================
    // T1 — Primary externalstorage grant → volumeUuid = null
    // =========================================================================

    /**
     * TA1 (what tested): [PlaybackViewModel.onLibraryRootGranted] called with a
     *   primary externalstorage treeUri ("primary:" rootDocId segment). Asserts
     *   [LibraryRootDao.add] is called with volumeUuid = null (primary UUID is null
     *   by Android contract regardless of any StorageVolume match).
     * TA2 (user-observable): Internal storage and primary emulated storage grants are
     *   handled correctly — no UUID is stored, the grant scans normally on the treeUri.
     * TA3 (semantics): I-G3-3 — no UUID-shaped segment → volumeUuid stays null;
     *   UUID-null is first-class, not an error.
     */
    @Test
    fun `primary externalstorage grant stores null volumeUuid`() = runTest(testDispatcher) {
        val dao = FakeLibraryRootDao()
        val provider = FakeStorageVolumeProvider(
            listOf(
                VolumeSnapshot(uuid = null, description = "Internal", isRemovable = false, state = "mounted"),
            ),
        )
        val vm = makeVm()
        vm.bindLibraryRootDepsForTest(dao, provider, testDispatcher)

        vm.onLibraryRootGranted(primaryUri, "Internal Storage", primaryAuthority)
        advanceUntilIdle()

        assertEquals(1, dao.addedEntities.size)
        assertNull(
            "Primary externalstorage segment must yield null volumeUuid",
            dao.addedEntities[0].volumeUuid,
        )
    }

    // =========================================================================
    // T2 — UUID externalstorage grant with matching volume → volumeUuid populated
    // =========================================================================

    /**
     * TA1 (what tested): [PlaybackViewModel.onLibraryRootGranted] called with a
     *   UUID-segment treeUri ("1234-5678:" rootDocId) and a [FakeStorageVolumeProvider]
     *   containing a [VolumeSnapshot] with uuid = "1234-5678". Asserts
     *   [LibraryRootDao.add] is called with volumeUuid = "1234-5678".
     * TA2 (user-observable): SD card and AOSP-routed USB drives have their UUID stored
     *   at grant time, enabling automatic mount-rotation recovery on the next sync
     *   (G4) without user re-granting.
     * TA3 (semantics): I-G3-2 — null→UUID permitted; this is the primary write path.
     */
    @Test
    fun `UUID externalstorage grant with matching volume stores resolved UUID`() =
        runTest(testDispatcher) {
            val dao = FakeLibraryRootDao()
            val provider = FakeStorageVolumeProvider(
                listOf(
                    VolumeSnapshot(uuid = "1234-5678", description = "SD Card", isRemovable = true, state = "mounted"),
                ),
            )
            val vm = makeVm()
            vm.bindLibraryRootDepsForTest(dao, provider, testDispatcher)

            vm.onLibraryRootGranted(uuidUri("1234-5678"), "SD Card", primaryAuthority)
            advanceUntilIdle()

            assertEquals(1, dao.addedEntities.size)
            assertEquals(
                "UUID-segment grant with matching StorageVolume must store the UUID",
                "1234-5678",
                dao.addedEntities[0].volumeUuid,
            )
        }

    // =========================================================================
    // T3 — UUID externalstorage grant with NO matching volume → volumeUuid = null
    // =========================================================================

    /**
     * TA1 (what tested): [PlaybackViewModel.onLibraryRootGranted] called with a
     *   UUID-segment treeUri ("1234-5678:") but a [FakeStorageVolumeProvider] that
     *   returns no matching volume (the drive is unmounted or the provider is empty).
     *   Asserts [LibraryRootDao.add] is called with volumeUuid = null.
     * TA2 (user-observable): If a drive is unmounted between the picker selection and
     *   the DAO write (race window), the row is persisted with null UUID. G4 will
     *   back-fill UUID on the next sync when the drive remounts.
     * TA3 (semantics): I-G3-3 — transient resolution failure produces null UUID; null
     *   is first-class and the row is not discarded or errored.
     */
    @Test
    fun `UUID externalstorage grant with no matching volume stores null volumeUuid`() =
        runTest(testDispatcher) {
            val dao = FakeLibraryRootDao()
            // Provider has a different UUID — no match for "1234-5678".
            val provider = FakeStorageVolumeProvider(
                listOf(
                    VolumeSnapshot(uuid = "AAAA-BBBB", description = "Other Drive", isRemovable = true, state = "mounted"),
                ),
            )
            val vm = makeVm()
            vm.bindLibraryRootDepsForTest(dao, provider, testDispatcher)

            vm.onLibraryRootGranted(uuidUri("1234-5678"), "SD Card", primaryAuthority)
            advanceUntilIdle()

            assertEquals(1, dao.addedEntities.size)
            assertNull(
                "UUID-segment with no matching StorageVolume must store null volumeUuid",
                dao.addedEntities[0].volumeUuid,
            )
        }

    // =========================================================================
    // T4 — Vendor authority grant (Samsung MyFiles opaque rootDocId) → null UUID
    // =========================================================================

    /**
     * TA1 (what tested): [PlaybackViewModel.onLibraryRootGranted] called with a
     *   Samsung MyFiles vendor-authority treeUri whose rootDocId is "root:" (opaque
     *   non-UUID segment). Asserts [LibraryRootDao.add] is called with volumeUuid = null
     *   and no exception is thrown.
     * TA2 (user-observable): UAPP-refugee USB drives routed through Samsung MyFiles
     *   are granted and scanned — the user's library is indexed without crashing, even
     *   though no stable UUID is available for mount-rotation auto-recovery (manual
     *   re-grant is required after hub power cycle per Seam 3 doctrine).
     * TA3 (semantics): I-G3-3 — opaque vendor authority rootDocId has no UUID-shaped
     *   segment; volumeUuid stays null; no error; row anchors by treeUri.
     */
    @Test
    fun `vendor authority grant with opaque rootDocId stores null volumeUuid`() =
        runTest(testDispatcher) {
            val dao = FakeLibraryRootDao()
            // Provider has a UUID volume — but the rootDocId segment "root" won't match.
            val provider = FakeStorageVolumeProvider(
                listOf(
                    VolumeSnapshot(uuid = "1234-5678", description = "External SSD", isRemovable = true, state = "mounted"),
                ),
            )
            val vm = makeVm()
            vm.bindLibraryRootDepsForTest(dao, provider, testDispatcher)

            vm.onLibraryRootGranted(samsungUri, "External SSD", samsungAuthority)
            advanceUntilIdle()

            assertEquals(1, dao.addedEntities.size)
            assertNull(
                "Vendor-authority opaque rootDocId must yield null volumeUuid per I-G3-3",
                dao.addedEntities[0].volumeUuid,
            )
        }

    // =========================================================================
    // T5 — Duplicate add (existing row): updateVolumeUuid invoked
    // =========================================================================

    /**
     * TA1 (what tested): [FakeLibraryRootDao.add] configured to return -1L (duplicate
     *   suppressed by OnConflictStrategy.IGNORE). [FakeStorageVolumeProvider] returns a
     *   matching volume for the UUID segment. Asserts that [LibraryRootDao.updateVolumeUuid]
     *   is called exactly once with the correct UUID, and [LibraryRootDao.add] was still
     *   called once (the insert attempt happened).
     * TA2 (user-observable): Returning users who re-grant an already-persisted root (e.g.
     *   after a factory reset of the SD card's filesystem, before a UUID change) have
     *   their UUID back-filled without losing any other persisted data. Subsequent syncs
     *   can then attempt UUID-based mount-rotation auto-recovery (G4).
     * TA3 (semantics): Scrutator G2 P2 forward-flag: OnConflictStrategy.IGNORE silently
     *   drops the insert on a duplicate; [LibraryRootDao.updateVolumeUuid] is the
     *   dedicated back-fill path for this case. I-G3-2 monotone discipline.
     */
    @Test
    fun `re-grant on existing row invokes updateVolumeUuid with resolved UUID`() =
        runTest(testDispatcher) {
            val dao = FakeLibraryRootDao(addReturnValue = -1L)
            val provider = FakeStorageVolumeProvider(
                listOf(
                    VolumeSnapshot(uuid = "1234-5678", description = "SD Card", isRemovable = true, state = "mounted"),
                ),
            )
            val vm = makeVm()
            vm.bindLibraryRootDepsForTest(dao, provider, testDispatcher)

            vm.onLibraryRootGranted(uuidUri("1234-5678"), "SD Card", primaryAuthority)
            advanceUntilIdle()

            assertEquals("add() must be called once (insert attempt)", 1, dao.addedEntities.size)
            assertEquals("updateVolumeUuid must be invoked once on duplicate row", 1, dao.updateVolumeUuidCalls.size)
            assertEquals("back-filled UUID must match the resolved volume", "1234-5678", dao.updateVolumeUuidCalls[0].uuid)
            assertEquals("updateVolumeUuid must target the correct treeUri", uuidUri("1234-5678"), dao.updateVolumeUuidCalls[0].treeUri)
        }

    // =========================================================================
    // T6 — Monotone: existing UUID + re-grant resolves null → no updateVolumeUuid
    // =========================================================================

    /**
     * TA1 (what tested): [FakeLibraryRootDao.add] configured to return -1L (duplicate).
     *   [FakeStorageVolumeProvider] returns an empty list (volume unmounted — transient
     *   resolution failure → resolvedUuid = null). Asserts [LibraryRootDao.updateVolumeUuid]
     *   is NOT called (null-overwrite of a potential existing UUID is forbidden by monotone
     *   discipline).
     * TA2 (user-observable): If a user re-grants a root while the drive is temporarily
     *   unmounted (transient USB disconnect mid-grant), the previously-stored UUID is
     *   preserved. The drive remounts; the next sync (G4) re-resolves from the persisted
     *   UUID — no user intervention required.
     * TA3 (semantics): I-G3-2 monotone discipline — UUID→null is forbidden; transient
     *   resolution failure on a duplicate row must not call updateVolumeUuid.
     */
    @Test
    fun `monotone discipline - null resolution on duplicate row does not call updateVolumeUuid`() =
        runTest(testDispatcher) {
            val dao = FakeLibraryRootDao(addReturnValue = -1L)
            // Empty provider — no volume matches → resolvedUuid = null.
            val provider = FakeStorageVolumeProvider(emptyList())
            val vm = makeVm()
            vm.bindLibraryRootDepsForTest(dao, provider, testDispatcher)

            vm.onLibraryRootGranted(uuidUri("1234-5678"), "SD Card", primaryAuthority)
            advanceUntilIdle()

            assertEquals("add() must be called once", 1, dao.addedEntities.size)
            assertEquals(
                "updateVolumeUuid must NOT be called when resolvedUuid is null (monotone guard)",
                0,
                dao.updateVolumeUuidCalls.size,
            )
        }
}
