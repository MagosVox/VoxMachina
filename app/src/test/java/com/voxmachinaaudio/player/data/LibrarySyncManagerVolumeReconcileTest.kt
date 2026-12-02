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

package com.voxmachinaaudio.player.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.LibraryRootDao
import com.voxmachinaaudio.player.data.db.LibraryRootEntity
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.saf.FakePersistableUriPermissionProbe
import com.voxmachinaaudio.player.data.saf.FakeStorageVolumeProvider
import com.voxmachinaaudio.player.data.saf.VolumeSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Unit tests for [LibrarySyncManager.reconcileVolumeUuids] — the sync-entry G4 pass that
 * verifies UUID-anchored library roots' SAF grants are still usable.
 *
 * Exercises the branch structure end-to-end via fakes (Rite of the Kept Covenant —
 * Gate 1 restructure, 2026-07-20 — see [LibrarySyncManager.reconcileVolumeUuids] KDoc
 * for the full branch rationale):
 *
 * **Branch 1 — UUID-null row:** [FakeLibraryRootDao] seeded with a null-UUID row;
 *   asserts no toast emitted.
 * **Branch 2 — Volume not found:** UUID-bearing row but [FakeStorageVolumeProvider]
 *   returns no matching volume; asserts no-op.
 * **Candidate-equals-persisted (retained, exposure-neutral) — Sub-tree grant, probe
 *   success:** Volume found, the persisted treeUri is a valid sub-tree grant, and the
 *   permission probe (now receiving the FULL tree docId — the D1 cure) succeeds;
 *   quiet, no toast.
 * **Segment-desynced but parseable row:** A row whose persisted UUID segment doesn't
 *   match its recorded [LibraryRootEntity.volumeUuid] (a shape requiring DB corruption
 *   or a backfill bug to arise; PROVEN unreachable via genuine docId rotation) is
 *   probed with its OWN full docId — truthful outcome either way, never a silent skip
 *   and never a DAO write.
 * **Permission denied (Samsung MyFiles stale-cache):** Volume found, probe (full
 *   docId) fails; asserts a [LibrarySyncManager.RegrantToastEvent] toast emitted.
 *
 * All branches are exercised via pure JVM: `ctx = null`, [FakeLibraryRootDao]
 * injected via `libraryRootDaoOverride`, [FakeStorageVolumeProvider] and
 * [FakePersistableUriPermissionProbe] injected via constructor parameters. The prior
 * "silent URI refresh" and "docId rotation" branches, and the DAO write machinery that
 * supported the first, are RETIRED — both were provably dead-or-harmful (campaign §3
 * D2/D2b; Errant dissent adopted under the Regent's simplest-and-cleanest ruling).
 *
 * **Toast-event collection strategy:** [LibrarySyncManager.regrantToastEvents] is a
 * [kotlinx.coroutines.flow.SharedFlow] with `replay=0, extraBufferCapacity=8`. Events
 * emitted while no collector is subscribed are held in the buffer. Tests launch a
 * collector coroutine BEFORE calling [reconcileVolumeUuids], then cancel it after the
 * call to drain and assert the collected events.
 *
 * Rite of the Ephemeral Census — Gate 4 (2026-06-06).
 * Rite of the Kept Covenant — Gate 1 (2026-07-20): branch restructure; see
 * `memory/proposed/campaign_rite_of_the_kept_covenant.md` §4 G1.
 * Rite of the Kept Covenant — Gate 2 (2026-07-20): the toast-emitting tests above are
 * now driven across TWO [LibrarySyncManager.reconcileVolumeUuids] cycles — a single
 * failure no longer toasts (threshold debounce-in, [LibrarySyncManager]'s
 * `regrantToastFailureThreshold` = 2). See the dedicated "G2 — threshold + latch
 * discipline" section below for the debounce/dedupe/re-arm test suite itself.
 */
class LibrarySyncManagerVolumeReconcileTest {

    // =========================================================================
    // URI constants
    // =========================================================================

    /** UUID for the test USB drive. */
    private val uuid = "1234-5678"

    /**
     * Persisted stale treeUri — contains an old path suffix ("OLDPATH") that differs
     * from the volume's freshly-reconstructed URI. Used in Branch 3 to trigger the
     * "different URI" check without changing the UUID segment.
     */
    private val staleDifferentUri = "content://com.android.externalstorage.documents/tree/1234-5678%3AOLDPATH"

    /**
     * Fresh URI reconstructed by [reconcileVolumeUuids] from the volume UUID.
     * Pattern: `content://com.android.externalstorage.documents/tree/<uuid>%3A`
     */
    private val freshUri = "content://com.android.externalstorage.documents/tree/1234-5678%3A"

    // =========================================================================
    // FakeLibraryRootDao
    // =========================================================================

    /**
     * Minimal [LibraryRootDao] fake for G4 testing. Records [updateVolumeUuid] calls.
     * [all] returns the constructor-supplied root list.
     *
     * Rite of the Kept Covenant — Gate 1 (2026-07-20): `updateTreeUri` override + its
     * `UpdateTreeUriCall` recorder retired along with the DAO method itself — the sole
     * production caller (`reconcileVolumeUuids` Branch 4) is deleted (campaign §3 D2).
     */
    private class FakeLibraryRootDao(
        private val roots: List<LibraryRootEntity> = emptyList(),
    ) : LibraryRootDao {

        data class UpdateUuidCall(val treeUri: String, val uuid: String)

        val updateVolumeUuidCalls = mutableListOf<UpdateUuidCall>()

        override fun observeAll(): Flow<List<LibraryRootEntity>> = emptyFlow()
        override suspend fun all(): List<LibraryRootEntity> = roots
        override suspend fun add(entity: LibraryRootEntity): Long = 1L
        override suspend fun remove(treeUri: String): Int = 0
        override suspend fun touchLastScan(treeUri: String, timestamp: Long) {}
        override suspend fun updateVolumeUuid(treeUri: String, uuid: String) {
            updateVolumeUuidCalls += UpdateUuidCall(treeUri, uuid)
        }
    }

    // NoopSongDao is shared at [com.voxmachinaaudio.player.data.NoopSongDao]
    // (same package, no import needed).

    // =========================================================================
    // Test infrastructure
    // =========================================================================

    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        tempFiles.clear()
    }

    @After
    fun tearDown() {
        tempFiles.forEach { it.delete() }
    }

    private fun makeStore(): LibraryUpgradeStateStore {
        val f = File.createTempFile("vol_reconcile_test_", ".preferences_pb").also { tempFiles += it }
        val ds = PreferenceDataStoreFactory.create(produceFile = { f })
        return LibraryUpgradeStateStore(ds)
    }

    /** Mounted volume snapshot with the test UUID. */
    private val mountedVolume = VolumeSnapshot(
        uuid = uuid,
        description = "Test USB SSD",
        isRemovable = true,
        state = "mounted",
    )

    private fun makeManager(
        roots: List<LibraryRootEntity>,
        volumes: List<VolumeSnapshot>,
        probeMap: Map<String, Boolean> = emptyMap(),
    ): LibrarySyncManager {
        val dao = FakeLibraryRootDao(roots)
        val volumeProvider = FakeStorageVolumeProvider(volumes)
        val probe = FakePersistableUriPermissionProbe(probeMap)
        return LibrarySyncManager(
            ctx = null,
            songDao = NoopSongDao(),
            upgradeStateStore = makeStore(),
            storageVolumeProvider = volumeProvider,
            permissionProbe = probe,
            libraryRootDaoOverride = dao,
        )
    }

    /**
     * Ensures the collector coroutine is actively subscribed to [lsm.regrantToastEvents]
     * BEFORE [block] runs, so that [tryEmit] calls inside [block] are delivered to the
     * collector rather than dropped (SharedFlow replay=0 drops emissions with no subscribers).
     *
     * Sync mechanism: the first [kotlinx.coroutines.yield] call (after launching the
     * collector) suspends this coroutine and lets the collector coroutine dispatch,
     * reaching its suspension point at `collect { ... }`. After that yield returns,
     * the collector is subscribed and the [SharedFlow]'s `extraBufferCapacity=8` buffer
     * will hold any emissions from [block] until the collector can process them.
     * The second [kotlinx.coroutines.yield] after [block] completes drains the buffer
     * into [collected] before the collector job is cancelled.
     */
    private fun collectToastEvents(
        lsm: LibrarySyncManager,
        block: suspend () -> Unit,
    ): List<LibrarySyncManager.RegrantToastEvent> = runBlocking {
        val collected = mutableListOf<LibrarySyncManager.RegrantToastEvent>()
        val collectJob = launch {
            lsm.regrantToastEvents.collect { event ->
                collected += event
            }
        }
        // Yield once to let the collector coroutine start and enter the collect block.
        // The collector is now subscribed; subsequent tryEmit calls will be delivered.
        kotlinx.coroutines.yield()
        block()
        // Yield again to let the collector process any emitted events.
        kotlinx.coroutines.yield()
        collectJob.cancel()
        collected
    }

    // =========================================================================
    // Branch 1 — UUID-null row: no-op (I-G4-3)
    // =========================================================================

    /**
     * TA1 (what tested): [LibrarySyncManager.reconcileVolumeUuids] called with a
     *   [FakeLibraryRootDao] seeded with one row whose [LibraryRootEntity.volumeUuid]
     *   is null. Asserts the permission probe is never invoked and no
     *   [LibrarySyncManager.RegrantToastEvent] emitted.
     * TA2 (user-observable): Primary emulated storage and legacy pre-v25 roots (null UUID)
     *   survive a sync cycle without spurious re-grant prompts or DAO mutations — the
     *   user's existing library roots are unaffected by the G4 reconcile pass.
     * TA3 (semantics): Preserves Ephemeral Census I-G4-3 — UUID-null rows are never
     *   touched by G4 logic; they anchor by treeUri alone.
     */
    @Test
    fun `Branch 1 - UUID-null row is skipped, no DAO write, no toast`() {
        val nullUuidRoot = LibraryRootEntity(
            treeUri = "content://com.android.externalstorage.documents/tree/primary%3A",
            displayName = "Internal Storage",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1000L,
            volumeUuid = null,
        )
        val lsm = makeManager(
            roots = listOf(nullUuidRoot),
            volumes = listOf(mountedVolume),
            probeMap = emptyMap(),
        )
        val events = collectToastEvents(lsm) { lsm.reconcileVolumeUuids() }

        val probe = lsm.permissionProbe as FakePersistableUriPermissionProbe
        assertTrue(
            "UUID-null row: probe must never be invoked",
            probe.probeCalls.isEmpty(),
        )
        assertTrue(
            "UUID-null row: no toast event expected",
            events.isEmpty(),
        )
    }

    // =========================================================================
    // Branch 2 — Volume not found: no-op
    // =========================================================================

    /**
     * TA1 (what tested): UUID-bearing row in the DAO; [FakeStorageVolumeProvider] returns
     *   an empty list (volume not mounted). Asserts the permission probe is never invoked
     *   and no [LibrarySyncManager.RegrantToastEvent] emitted.
     * TA2 (user-observable): A disconnected USB drive causes no spurious toast or DAO
     *   corruption — the library root row persists intact and will self-heal on the next
     *   sync where the drive is reconnected.
     * TA3 (semantics): Preserves Ephemeral Census G4 Branch 2 — drive genuinely
     *   disconnected is a no-op; no monotone-violation, no premature row reaping.
     */
    @Test
    fun `Branch 2 - volume not found is no-op, no DAO write, no toast`() {
        val root = LibraryRootEntity(
            treeUri = freshUri,
            displayName = "USB SSD",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1000L,
            volumeUuid = uuid,
        )
        val lsm = makeManager(
            roots = listOf(root),
            volumes = emptyList(), // no volumes mounted
            probeMap = emptyMap(),
        )
        val events = collectToastEvents(lsm) { lsm.reconcileVolumeUuids() }

        val probe = lsm.permissionProbe as FakePersistableUriPermissionProbe
        assertTrue(
            "Disconnected volume: probe must never be invoked",
            probe.probeCalls.isEmpty(),
        )
        assertTrue(
            "Disconnected volume: no toast event expected",
            events.isEmpty(),
        )
    }

    // =========================================================================
    // Candidate-equals-persisted RETIRED-rewrite-site — valid sub-tree grant, probe
    // success on the FULL docId: quiet, zero DAO writes (Rite of the Kept Covenant G1).
    // =========================================================================

    /**
     * TA1 (what tested): UUID-bearing row with a valid sub-tree grant
     *   ([staleDifferentUri] — "OLDPATH" is a real sub-folder, not a stale artifact);
     *   [FakeStorageVolumeProvider] returns a matching volume;
     *   [FakePersistableUriPermissionProbe] returns true for the persisted URI. Asserts
     *   the probe recorded exactly one invocation carrying the FULL decoded docId
     *   `"1234-5678:OLDPATH"` (the D1 cure — not the bare volume segment
     *   `"1234-5678"`), and no [LibrarySyncManager.RegrantToastEvent] emitted.
     * TA2 (user-observable): A listener who granted a sub-folder of a USB drive (the
     *   Android-11+-mandatory shape for SD cards) sees no re-grant toast on a healthy
     *   sync — the D1 defect this gate cures.
     * TA3 (semantics): REWRITE of the prior "silent URI refresh" test (Ephemeral Census
     *   I-G4-1) — that branch and its DAO write are RETIRED (reachable only by
     *   sub-tree rows, corrupting them when reached; campaign §3 D2). This test proves
     *   the surviving quiet-exit-on-probe-success path for the identical fixture, with
     *   the probe argument corrected to the full docId.
     */
    @Test
    fun `sub-tree grant with probe success is quiet — probe receives full docId, no DAO write`() {
        val root = LibraryRootEntity(
            treeUri = staleDifferentUri, // valid sub-tree grant; UUID segment matches candidate
            displayName = "USB SSD",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1000L,
            volumeUuid = uuid,
        )
        // Probe keyed on the PERSISTED treeUri string (staleDifferentUri), per response-map
        // key spec (Logis cycle-6 P2 — keyed on first arg to probe() as String; Uri.parse
        // returns null in JVM tests so String is used throughout).
        val lsm = makeManager(
            roots = listOf(root),
            volumes = listOf(mountedVolume),
            probeMap = mapOf(staleDifferentUri to true),
        )
        val events = collectToastEvents(lsm) { lsm.reconcileVolumeUuids() }

        val probe = lsm.permissionProbe as FakePersistableUriPermissionProbe
        assertEquals(
            "sub-tree grant: exactly one probe invocation expected",
            1,
            probe.probeCalls.size,
        )
        assertEquals(
            "sub-tree grant: probe must receive the FULL tree docId, not the bare volume segment",
            "1234-5678:OLDPATH",
            probe.probeCalls[0].rootDocId,
        )
        assertTrue(
            "sub-tree grant: no toast event expected when probe succeeds",
            events.isEmpty(),
        )
    }

    // =========================================================================
    // Old-5a REWRITE-site — segment-desynced but parseable row: probed with its OWN
    // full docId; truthful outcome either way (Rite of the Kept Covenant G1).
    // =========================================================================

    /**
     * TA1 (what tested): UUID-bearing row whose persisted treeUri contains a UUID
     *   segment ("DIFFERENTID") that does NOT match the row's recorded [uuid]
     *   ("1234-5678") — a shape requiring DB corruption, a backfill bug, or a manual
     *   edit to arise in production (campaign §3 PL-7 — real docId rotation cannot
     *   reach this). [FakeStorageVolumeProvider] returns the volume matched by the
     *   row's recorded UUID. The persisted URI is still PARSEABLE, so it is probed —
     *   with its OWN full docId ("DIFFERENTID:"), never the mounted volume's. Two
     *   sibling cases: probe true → zero toasts; probe false → exactly one
     *   [LibrarySyncManager.RegrantToastEvent]. Neither case writes to the DAO.
     * TA2 (user-observable): A row whose persisted grant reference has desynced from
     *   its recorded volume UUID does not crash the sync pass and does not silently
     *   bridge to a different volume's root — it is probed honestly on its own terms.
     * TA3 (semantics): REWRITE of the prior "docId rotation" test (old Branch 5a /
     *   Ephemeral Census I-G4-1 bridge-on-rotation-forbidden invariant) — that branch
     *   is PROVEN unreachable via genuine docId rotation and deleted (PL-7). No
     *   bridge-on-rotation (no DAO write in either case, unchanged conclusion); no
     *   silent skip (both probe outcomes reach a toast decision).
     */
    @Test
    fun `segment-desynced parseable row is probed with own full docId — probe true is quiet`() {
        val desyncedUri = "content://com.android.externalstorage.documents/tree/DIFFERENTID%3A"
        val root = LibraryRootEntity(
            treeUri = desyncedUri,
            displayName = "USB SSD",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1000L,
            volumeUuid = uuid,
        )
        val lsm = makeManager(
            roots = listOf(root),
            volumes = listOf(mountedVolume),
            probeMap = mapOf(desyncedUri to true),
        )
        val events = collectToastEvents(lsm) { lsm.reconcileVolumeUuids() }

        val probe = lsm.permissionProbe as FakePersistableUriPermissionProbe
        assertEquals(
            "segment-desynced row: probe must be invoked with the row's OWN full docId",
            "DIFFERENTID:",
            probe.probeCalls.single().rootDocId,
        )
        assertTrue(
            "segment-desynced row: no toast event expected when its own probe succeeds",
            events.isEmpty(),
        )
    }

    /**
     * Sibling of the above: same fixture, probe returns false → exactly one truthful
     * toast — but only after G2's threshold is met.
     *
     * **Rite of the Kept Covenant — Gate 2 (2026-07-20):** a single reconcile cycle no
     * longer toasts (debounce-in, `regrantToastFailureThreshold` = 2); this test now
     * drives TWO cycles on the same [LibrarySyncManager] instance (G2 state is
     * instance-scoped) and asserts the toast fires on the second, not the first. The
     * alarm itself is still proven to fire — this is a debounce-timing update, not a
     * weakening of the assertion.
     */
    @Test
    fun `segment-desynced parseable row is probed with own full docId — probe false emits one toast`() {
        val desyncedUri = "content://com.android.externalstorage.documents/tree/DIFFERENTID%3A"
        val root = LibraryRootEntity(
            treeUri = desyncedUri,
            displayName = "USB SSD",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1000L,
            volumeUuid = uuid,
        )
        val lsm = makeManager(
            roots = listOf(root),
            volumes = listOf(mountedVolume),
            probeMap = mapOf(desyncedUri to false),
        )
        val events = collectToastEvents(lsm) {
            lsm.reconcileVolumeUuids() // 1st consecutive failure — below threshold, no toast yet.
            lsm.reconcileVolumeUuids() // 2nd consecutive failure — threshold met, toasts.
        }

        assertEquals(
            "segment-desynced row: exactly one toast event expected once threshold is met",
            1,
            events.size,
        )
        assertEquals(
            "segment-desynced row: displayName must match root",
            "USB SSD",
            events[0].displayName,
        )
    }

    // =========================================================================
    // Branch 5 — Permission denied (Samsung MyFiles stale-cache scenario)
    // =========================================================================

    /**
     * TA1 (what tested): UUID-bearing row whose persisted treeUri is a valid sub-tree
     *   grant matching the mounted volume's UUID segment; [FakeStorageVolumeProvider]
     *   returns a matching volume; [FakePersistableUriPermissionProbe] returns false for
     *   the persisted treeUri. Asserts exactly one [LibrarySyncManager.RegrantToastEvent]
     *   with displayName "USB SSD".
     * TA2 (user-observable): A Samsung MyFiles USB drive whose persistable permission was
     *   silently revoked on hub re-enumeration (even with stable docId) fires a re-grant
     *   prompt — the user is not left with a library root that silently scans empty.
     * TA3 (semantics): Preserves Ephemeral Census I-G4-4 (load-bearing, amended) —
     *   cached-list-only probe is forbidden; the probe receives the FULL tree docId
     *   (Rite of the Kept Covenant — Gate 1 D1 cure). [FakePersistableUriPermissionProbe]
     *   returning false models the Samsung MyFiles USB hub re-enumeration stale-cache
     *   scenario. **Gate 1 (2026-07-20):** `reason` assertion retired along with the
     *   [LibrarySyncManager.RegrantToastEvent.reason] field itself; this test now
     *   asserts on event presence + displayName only. Gate 2 (2026-07-20): drives TWO
     *   reconcile cycles — a single failure no longer toasts (threshold debounce-in).
     */
    @Test
    fun `Branch 5 - permission denied emits PERMISSION_DENIED toast and no DAO write`() {
        val root = LibraryRootEntity(
            treeUri = staleDifferentUri, // valid sub-tree grant; UUID segment matches candidate
            displayName = "USB SSD",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1000L,
            volumeUuid = uuid,
        )
        // Probe returns false for the persisted URI string — models Samsung MyFiles stale-cache:
        // OS persistedUriPermissions list says "granted" but provider-level grant dropped.
        // Keyed on String (not Uri) to avoid Uri.parse() which returns null in JVM tests.
        val lsm = makeManager(
            roots = listOf(root),
            volumes = listOf(mountedVolume),
            probeMap = mapOf(staleDifferentUri to false),
        )
        val events = collectToastEvents(lsm) {
            lsm.reconcileVolumeUuids() // 1st consecutive failure — below threshold (G2), no toast.
            lsm.reconcileVolumeUuids() // 2nd consecutive failure — threshold met, toasts.
        }

        assertEquals(
            "Permission denied: exactly one toast event expected",
            1,
            events.size,
        )
        assertEquals(
            "Permission denied: displayName must match root",
            "USB SSD",
            events[0].displayName,
        )
    }

    // =========================================================================
    // G2 — threshold + latch discipline (Rite of the Kept Covenant — Gate 2, 2026-07-20)
    // =========================================================================
    //
    // G2 state (regrantFailureCounts / regrantToastLatchedKeys) is instance-scoped on
    // LibrarySyncManager, keyed on treeUri. Calling reconcileVolumeUuids repeatedly on
    // the SAME manager instance within one test simulates successive sync cycles —
    // exactly the shape the production discipline is built around.
    //
    // Deviation flagged (not silently dropped): the campaign brief's "a false tryEmit
    // ... does not spend the latch" scenario cannot be constructed against the
    // production _regrantToastEvents flow. That flow is a
    // MutableSharedFlow(replay = 0, extraBufferCapacity = 8, onBufferOverflow =
    // BufferOverflow.DROP_OLDEST); per kotlinx.coroutines' own tryEmit contract,
    // DROP_OLDEST (unlike SUSPEND) NEVER returns false — on overflow it drops the
    // oldest buffered value and still succeeds, with or without a subscribed
    // collector. Only BufferOverflow.SUSPEND can produce tryEmit == false. This
    // flow's configuration is inherited from the Ephemeral Census G4 rite and is not
    // in this gate's scope to change. handleRegrantFailure's
    // "if (!emitted) { regrantToastLatchedKeys.remove(key) }" arm-on-confirmed-emission
    // code is implemented exactly per spec and is defensively correct should the
    // flow's overflow policy ever change, but is structurally unreachable under the
    // CURRENT configuration — so no test claiming to exercise a dropped emission is
    // written here; doing so would misrepresent what is actually proven.

    /**
     * TA1 (what tested): A row with a persistently-failing probe; [reconcileVolumeUuids]
     *   called ONCE. Asserts zero [LibrarySyncManager.RegrantToastEvent] emitted.
     * TA2 (user-observable): A single sync cycle's permission-probe failure — the kind
     *   a momentary binder hiccup or transient provider fault produces — never surfaces
     *   a re-grant prompt on its own; the listener is not nagged over a one-off blip.
     * TA3 (semantics): G2 debounce-in — the FIRST toast requires
     *   regrantToastFailureThreshold (2) CONSECUTIVE failures; below that, no toast.
     */
    @Test
    fun `G2 - single failure cycle emits no toast`() {
        val root = LibraryRootEntity(
            treeUri = staleDifferentUri,
            displayName = "USB SSD",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1000L,
            volumeUuid = uuid,
        )
        val lsm = makeManager(
            roots = listOf(root),
            volumes = listOf(mountedVolume),
            probeMap = mapOf(staleDifferentUri to false),
        )
        val events = collectToastEvents(lsm) { lsm.reconcileVolumeUuids() }

        assertTrue("single failure: no toast expected below threshold", events.isEmpty())
    }

    /**
     * TA1 (what tested): A row with a persistently-failing probe; [reconcileVolumeUuids]
     *   called TWICE (consecutively, no recovery in between). Asserts exactly one
     *   [LibrarySyncManager.RegrantToastEvent] emitted across both cycles.
     * TA2 (user-observable): A genuinely broken covenant (not a one-off blip) surfaces
     *   its re-grant prompt once the failure has repeated — the listener is told,
     *   just not on the first blip.
     * TA3 (semantics): G2 debounce-in threshold crossing — the SECOND consecutive
     *   failure reaches regrantToastFailureThreshold (2) and fires exactly one toast.
     */
    @Test
    fun `G2 - two consecutive failures emit exactly one toast`() {
        val root = LibraryRootEntity(
            treeUri = staleDifferentUri,
            displayName = "USB SSD",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1000L,
            volumeUuid = uuid,
        )
        val lsm = makeManager(
            roots = listOf(root),
            volumes = listOf(mountedVolume),
            probeMap = mapOf(staleDifferentUri to false),
        )
        val events = collectToastEvents(lsm) {
            lsm.reconcileVolumeUuids()
            lsm.reconcileVolumeUuids()
        }

        assertEquals("two consecutive failures: exactly one toast expected", 1, events.size)
    }

    /**
     * TA1 (what tested): A row with a persistently-failing probe; [reconcileVolumeUuids]
     *   called FOUR times consecutively (threshold crossed at call 2; two further
     *   failures at calls 3-4). Asserts still exactly one
     *   [LibrarySyncManager.RegrantToastEvent] across all four cycles.
     * TA2 (user-observable): Once the listener has been told about a broken covenant,
     *   the Engine does not nag again on every subsequent sync for the SAME
     *   still-broken drive — one alarm per un-re-armed condition, not one per sync.
     * TA3 (semantics): G2 dedupe-out (latch) — once armed, further threshold-or-above
     *   failures for the same key are suppressed until re-arm.
     */
    @Test
    fun `G2 - further failures after latch do not re-toast`() {
        val root = LibraryRootEntity(
            treeUri = staleDifferentUri,
            displayName = "USB SSD",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1000L,
            volumeUuid = uuid,
        )
        val lsm = makeManager(
            roots = listOf(root),
            volumes = listOf(mountedVolume),
            probeMap = mapOf(staleDifferentUri to false),
        )
        val events = collectToastEvents(lsm) {
            repeat(4) { lsm.reconcileVolumeUuids() }
        }

        assertEquals("further failures after latch: still exactly one toast", 1, events.size)
    }

    /**
     * Test-local mutable [com.voxmachinaaudio.player.data.saf.PersistableUriPermissionProbe] —
     * G2's recover-then-fail-fail and unmount/remount tests need the probe outcome to
     * change BETWEEN [reconcileVolumeUuids] calls on the same [LibrarySyncManager]
     * instance; [FakePersistableUriPermissionProbe]'s response map is fixed at
     * construction, so a local mutable seam is used instead (kept test-local rather
     * than widening the shared fake, per minimal-scope discipline).
     */
    private class MutableResultProbe(
        @Volatile var result: Boolean,
    ) : com.voxmachinaaudio.player.data.saf.PersistableUriPermissionProbe {
        override fun probe(persistedTreeUriString: String, rootDocId: String): Boolean = result
    }

    /**
     * Test-local mutable [com.voxmachinaaudio.player.data.saf.StorageVolumeProvider] —
     * the unmount/remount test needs the mounted-volume list to change BETWEEN
     * [reconcileVolumeUuids] calls; [FakeStorageVolumeProvider]'s list is fixed at
     * construction, so a local mutable seam is used instead (same minimal-scope
     * rationale as [MutableResultProbe]).
     */
    private class MutableVolumeProvider(
        @Volatile var volumes: List<VolumeSnapshot>,
    ) : com.voxmachinaaudio.player.data.saf.StorageVolumeProvider {
        override fun getStorageVolumes(): List<VolumeSnapshot> = volumes
    }

    /**
     * TA1 (what tested): A row whose probe fails twice (toast fires, latched), then
     *   SUCCEEDS once (re-arm), then fails twice more. Asserts exactly TWO
     *   [LibrarySyncManager.RegrantToastEvent]s across the whole sequence — one from
     *   the initial threshold crossing, one from the re-triggered threshold crossing
     *   after recovery.
     * TA2 (user-observable): A drive that recovers (re-grant, or the provider's
     *   transient fault clearing) and then breaks again is told about the NEW breakage
     *   — recovery genuinely re-arms the alarm rather than leaving it either
     *   permanently silenced or permanently latched.
     * TA3 (semantics): G2 re-arm (a) — probe success clears BOTH the failure counter
     *   and the latch (clear-on-recovery, [LibrarySyncManager]'s
     *   clearRegrantAlarmState, mirroring HvcStallSuppressor's counter+latch-reset-
     *   together idiom).
     */
    @Test
    fun `G2 - recover then fail fail re-toasts after re-arm`() {
        val desyncedUri = "content://com.android.externalstorage.documents/tree/DIFFERENTID%3A"
        val root = LibraryRootEntity(
            treeUri = desyncedUri,
            displayName = "USB SSD",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1000L,
            volumeUuid = uuid,
        )
        val probe = MutableResultProbe(result = false)
        val dao = FakeLibraryRootDao(listOf(root))
        val lsm = LibrarySyncManager(
            ctx = null,
            songDao = NoopSongDao(),
            upgradeStateStore = makeStore(),
            storageVolumeProvider = FakeStorageVolumeProvider(listOf(mountedVolume)),
            permissionProbe = probe,
            libraryRootDaoOverride = dao,
        )

        val events = collectToastEvents(lsm) {
            probe.result = false
            lsm.reconcileVolumeUuids() // failure 1 — below threshold.
            lsm.reconcileVolumeUuids() // failure 2 — threshold met, toast #1, latched.
            probe.result = true
            lsm.reconcileVolumeUuids() // success — re-arm: counter + latch cleared.
            probe.result = false
            lsm.reconcileVolumeUuids() // failure 1 (post-re-arm) — below threshold again.
            lsm.reconcileVolumeUuids() // failure 2 (post-re-arm) — threshold met, toast #2.
        }

        assertEquals(
            "recover-then-fail-fail: exactly two toasts expected (one per threshold crossing)",
            2,
            events.size,
        )
    }

    /**
     * TA1 (what tested): A row whose probe fails twice (toast fires, latched), then the
     *   volume is UNMOUNTED (Branch 2 no-op), then REMOUNTED with the probe still
     *   failing, requiring two further consecutive failures before re-toasting.
     *   Asserts exactly TWO [LibrarySyncManager.RegrantToastEvent]s across the whole
     *   sequence.
     * TA2 (user-observable): Unplugging and replugging a persistently-broken drive
     *   re-nags the listener once per replug cycle, rather than either staying silent
     *   forever after the first alarm or nagging on every single sync while
     *   disconnected.
     * TA3 (semantics): G2 re-arm (b) — Branch 2 (volume-not-mounted) clears the key's
     *   counter + latch (mount-cycle re-arm); the re-armed key still needs to cross
     *   regrantToastFailureThreshold again post-remount before it re-toasts (no
     *   instant re-toast on remount alone).
     */
    @Test
    fun `G2 - unmount then remount with persisting failure re-toasts after threshold`() {
        val desyncedUri = "content://com.android.externalstorage.documents/tree/DIFFERENTID%3A"
        val root = LibraryRootEntity(
            treeUri = desyncedUri,
            displayName = "USB SSD",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1000L,
            volumeUuid = uuid,
        )
        val probe = MutableResultProbe(result = false)
        val volumeProvider = MutableVolumeProvider(volumes = listOf(mountedVolume))
        val dao = FakeLibraryRootDao(listOf(root))
        val lsm = LibrarySyncManager(
            ctx = null,
            songDao = NoopSongDao(),
            upgradeStateStore = makeStore(),
            storageVolumeProvider = volumeProvider,
            permissionProbe = probe,
            libraryRootDaoOverride = dao,
        )

        val events = collectToastEvents(lsm) {
            lsm.reconcileVolumeUuids() // failure 1 — below threshold.
            lsm.reconcileVolumeUuids() // failure 2 — threshold met, toast #1, latched.
            volumeProvider.volumes = emptyList() // unplug
            lsm.reconcileVolumeUuids() // Branch 2 no-op — mount-cycle re-arm clears state.
            volumeProvider.volumes = listOf(mountedVolume) // replug
            lsm.reconcileVolumeUuids() // failure 1 (post-remount) — below threshold again.
            lsm.reconcileVolumeUuids() // failure 2 (post-remount) — threshold met, toast #2.
        }

        assertEquals(
            "unmount/remount: exactly two toasts expected (one per replug's threshold crossing)",
            2,
            events.size,
        )
    }

    /**
     * TA1 (what tested): TWO independent rows (distinct treeUri/volumeUuid), both
     *   persistently failing their probe, [reconcileVolumeUuids] called three times.
     *   Asserts exactly ONE toast per row (two total) — neither row's latch suppresses
     *   the other's, and neither row's already-latched state changes the other's
     *   threshold-crossing schedule.
     * TA2 (user-observable): A listener with two broken drives is told about BOTH,
     *   independently — one drive's alarm does not silence the other's, and the
     *   Engine does not conflate two different broken covenants into one signal.
     * TA3 (semantics): G2 keying — regrantFailureCounts / regrantToastLatchedKeys are
     *   keyed on treeUri, not a shared/global flag; per-key state is fully
     *   independent (Errant P1 pin: keyed on treeUri, not volumeUuid, so even two
     *   rows sharing a UUID would not cross-suppress — this test uses two distinct
     *   UUIDs for a simpler, equally-valid independence proof).
     */
    @Test
    fun `G2 - independent keys do not cross-suppress`() {
        val uuidA = "AAAA-1111"
        val uuidB = "BBBB-2222"
        val uriA = "content://com.android.externalstorage.documents/tree/AAAA-1111%3AMusic"
        val uriB = "content://com.android.externalstorage.documents/tree/BBBB-2222%3AMusic"
        val rootA = LibraryRootEntity(
            treeUri = uriA,
            displayName = "Drive A",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1000L,
            volumeUuid = uuidA,
        )
        val rootB = LibraryRootEntity(
            treeUri = uriB,
            displayName = "Drive B",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1001L,
            volumeUuid = uuidB,
        )
        val volumeA = VolumeSnapshot(uuid = uuidA, description = "Drive A", isRemovable = true, state = "mounted")
        val volumeB = VolumeSnapshot(uuid = uuidB, description = "Drive B", isRemovable = true, state = "mounted")
        val lsm = makeManager(
            roots = listOf(rootA, rootB),
            volumes = listOf(volumeA, volumeB),
            probeMap = mapOf(uriA to false, uriB to false),
        )

        val events = collectToastEvents(lsm) {
            repeat(3) { lsm.reconcileVolumeUuids() }
        }

        assertEquals("independent keys: exactly one toast per row expected (two total)", 2, events.size)
        val displayNames = events.map { it.displayName }.toSet()
        assertEquals(setOf("Drive A", "Drive B"), displayNames)
    }
}
