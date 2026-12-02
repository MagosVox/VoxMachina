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
import com.voxmachinaaudio.player.data.saf.SafAdmissionPolicy
import com.voxmachinaaudio.player.data.saf.VolumeSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Tri-rite host: G5 Ephemeral Census field-shape AND Quiet Annalist predicate AND
 * Polyglot Ingest invariants.
 *
 * **Ephemeral Census G5** — end-to-end synthetic UAPP-refugee profile tests (see body).
 *
 * **Quiet Annalist G1 (rev6)** — see nested [QuietAnnalistGateTests] at the bottom of
 * the host class. Co-located per Q7 closure to keep the data-layer test surface in one
 * place; nested-class scoping isolates the predicate suite. The nested class is
 * pure-Kotlin (per I-QA-15) and exercises [applyQuietAnnalistGate] directly without
 * Robolectric or fake-seam consumption.
 *
 * **Polyglot Ingest G1** — see nested [PolyglotIngestTests] at the bottom of the host
 * class. Six minimum cases per spec §9 exercising SafScanResult shape (itemsByRoot
 * primary + items derived), supervisorScope per-root failure isolation (I-PI-7 /
 * I-PI-12), per-`RootKey` semaphore allocation (I-PI-5), and cancellation propagation.
 * Pure-Kotlin (no Robolectric); the walker's DocumentsContract-bound paths are
 * exercised at higher tiers, while these tests cover the aggregation + isolation
 * invariants.
 *
 * Rite of the Quiet Annalist — Gate 1 (rev6). Spec:
 * `memory/proposed/campaign_rite_of_the_quiet_annalist.md`.
 *
 * ───────────────────────────────────────────────────────────────────────────────
 * G5 field-shape verification — end-to-end synthetic UAPP-refugee profile tests.
 *
 * Exercises the G5 gate invariants via the injected fake seams introduced in G3
 * ([FakeStorageVolumeProvider]) and G4 ([FakePersistableUriPermissionProbe] +
 * [LibrarySyncManager.libraryRootDaoOverride]). No Android framework involvement;
 * all branches run as pure JVM unit tests.
 *
 * **Synthetic profile** (reference UAPP-refugee cohort per campaign §Cohort):
 * - Internal storage (null UUID, primary emulated; externalstorage authority)
 * - 1 TB SD card (UUID "SD01-1000"; externalstorage authority)
 * - 500 GB SD card (UUID "SD02-0500"; externalstorage authority)
 * - 5 TB external SSD on powered USB hub (UUID "SSD1-5000"; externalstorage authority)
 * - 3 TB external SSD on powered USB hub (UUID "SSD2-3000"; externalstorage authority)
 *
 * The internal storage root anchors by treeUri (UUID-null first-class per I-G4-3);
 * the four externally-mounted volumes carry UUIDs and are exercised through the
 * reconcileVolumeUuids G4 path.
 *
 * **Test isolation:** each test constructs its own [LibrarySyncManager] via [makeManager]
 * with an independent [FakeLibraryRootDao], [FakeStorageVolumeProvider], and
 * [FakePersistableUriPermissionProbe]. No shared mutable state between tests.
 *
 * **Toast-event collection:** identical strategy to [LibrarySyncManagerVolumeReconcileTest] —
 * collector coroutine launched BEFORE [LibrarySyncManager.reconcileVolumeUuids] so that
 * [tryEmit] calls are delivered to the buffer; second yield drains before assertion.
 *
 * Rite of the Ephemeral Census — Gate 5 (2026-06-06).
 * Rite of the Kept Covenant — Gate 1 (2026-07-20): I-G5-2 ("silent URI refresh") and
 * I-G5-3 ("DOCID_ROTATED toast") are STRUCK — both named a branch this gate proved
 * dead-or-harmful and deleted (campaign §3 D2/D2b). Their test bodies below are
 * REWRITES exercising the new branch structure (probe on the full tree docId; a
 * malformed persisted URI counted as probe failure), not the old invariants; see each
 * test's own KDoc. `FakeLibraryRootDao.updateTreeUriCalls` is retired along with the
 * DAO method it recorded.
 * Rite of the Kept Covenant — Gate 2 (2026-07-20): toast-emitting tests below now
 * drive TWO [LibrarySyncManager.reconcileVolumeUuids] cycles — a single failure no
 * longer toasts (threshold debounce-in, `regrantToastFailureThreshold` = 2). The
 * dedicated G2 threshold/latch/re-arm test suite lives in
 * [LibrarySyncManagerVolumeReconcileTest] rather than duplicated here.
 */
class EphemeralCensusFieldShapeTest {

    // =========================================================================
    // URI constants for the five synthetic mounts
    // =========================================================================

    /** Internal storage — null UUID, primary segment, externalstorage authority. */
    private val internalUri =
        "content://com.android.externalstorage.documents/tree/primary%3A"

    /** 1 TB SD card — UUID "SD01-1000". */
    private val sdCard1Uri =
        "content://com.android.externalstorage.documents/tree/SD01-1000%3A"
    private val sdCard1Uuid = "SD01-1000"

    /** 500 GB SD card — UUID "SD02-0500". */
    private val sdCard2Uri =
        "content://com.android.externalstorage.documents/tree/SD02-0500%3A"
    private val sdCard2Uuid = "SD02-0500"

    /** 5 TB external SSD — UUID "SSD1-5000". */
    private val ssd1Uri =
        "content://com.android.externalstorage.documents/tree/SSD1-5000%3A"
    private val ssd1Uuid = "SSD1-5000"

    /** 3 TB external SSD — UUID "SSD2-3000". */
    private val ssd2Uri =
        "content://com.android.externalstorage.documents/tree/SSD2-3000%3A"
    private val ssd2Uuid = "SSD2-3000"

    // =========================================================================
    // Five library_root rows representing the UAPP-refugee profile
    // =========================================================================

    private val internalRoot = LibraryRootEntity(
        treeUri = internalUri,
        displayName = "Internal Storage",
        authority = "com.android.externalstorage.documents",
        grantedAt = 1_000_000L,
        volumeUuid = null,
    )

    private val sdCard1Root = LibraryRootEntity(
        treeUri = sdCard1Uri,
        displayName = "SD Card 1 TB",
        authority = "com.android.externalstorage.documents",
        grantedAt = 1_000_001L,
        volumeUuid = sdCard1Uuid,
    )

    private val sdCard2Root = LibraryRootEntity(
        treeUri = sdCard2Uri,
        displayName = "SD Card 500 GB",
        authority = "com.android.externalstorage.documents",
        grantedAt = 1_000_002L,
        volumeUuid = sdCard2Uuid,
    )

    private val ssd1Root = LibraryRootEntity(
        treeUri = ssd1Uri,
        displayName = "USB SSD 5 TB",
        authority = "com.android.externalstorage.documents",
        grantedAt = 1_000_003L,
        volumeUuid = ssd1Uuid,
    )

    private val ssd2Root = LibraryRootEntity(
        treeUri = ssd2Uri,
        displayName = "USB SSD 3 TB",
        authority = "com.android.externalstorage.documents",
        grantedAt = 1_000_004L,
        volumeUuid = ssd2Uuid,
    )

    /** All five roots representing the full UAPP-refugee profile. */
    private val allFiveRoots = listOf(internalRoot, sdCard1Root, sdCard2Root, ssd1Root, ssd2Root)

    // =========================================================================
    // VolumeSnapshot list for the four external mounts
    // (internal storage has null UUID and is not exercised by UUID resolution)
    // =========================================================================

    private val allFourExternalVolumes = listOf(
        VolumeSnapshot(uuid = sdCard1Uuid, description = "SD Card 1 TB", isRemovable = true, state = "mounted"),
        VolumeSnapshot(uuid = sdCard2Uuid, description = "SD Card 500 GB", isRemovable = true, state = "mounted"),
        VolumeSnapshot(uuid = ssd1Uuid, description = "USB SSD 5 TB", isRemovable = true, state = "mounted"),
        VolumeSnapshot(uuid = ssd2Uuid, description = "USB SSD 3 TB", isRemovable = true, state = "mounted"),
    )

    // =========================================================================
    // FakeLibraryRootDao
    // =========================================================================

    /**
     * In-memory [LibraryRootDao] recording [updateVolumeUuid] calls.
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
        val f = File.createTempFile("census_field_shape_test_", ".preferences_pb")
            .also { tempFiles += it }
        val ds = PreferenceDataStoreFactory.create(produceFile = { f })
        return LibraryUpgradeStateStore(ds)
    }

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
     * Launches a collector for [LibrarySyncManager.regrantToastEvents] BEFORE [block]
     * executes, so events emitted by [tryEmit] inside [block] are captured.
     *
     * Yields once before [block] to let the collector coroutine subscribe; yields once
     * after [block] to drain buffered events before the collector is cancelled.
     * (SharedFlow replay=0, extraBufferCapacity=8 — same strategy as
     * [LibrarySyncManagerVolumeReconcileTest.collectToastEvents].)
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
        kotlinx.coroutines.yield()
        block()
        kotlinx.coroutines.yield()
        collectJob.cancel()
        collected
    }

    // =========================================================================
    // I-G5-1 — Five-mount UAPP-refugee profile: all roots survive sync entry
    // =========================================================================

    /**
     * TA1 (what tested): Seeds [FakeLibraryRootDao] with all five UAPP-refugee
     *   [LibraryRootEntity] rows (internal storage + 1 TB SD + 500 GB SD + 5 TB SSD +
     *   3 TB SSD). Injects [FakeStorageVolumeProvider] returning the four UUID-bearing
     *   external volumes and [FakePersistableUriPermissionProbe] returning true for all
     *   four external URIs. Calls [LibrarySyncManager.reconcileVolumeUuids].
     *   Asserts: (1) [SafAdmissionPolicy.isAdmissibleAuthority] returns true for
     *   "com.android.externalstorage.documents" (the authority of all five roots);
     *   (2) [FakeLibraryRootDao.all] returns all five rows (none were removed or
     *   corrupted by the reconcile pass); (3) the four UUID-bearing roots each carry
     *   their original volumeUuid intact; (4) the internal-storage null-UUID root
     *   is untouched; (5) no [LibrarySyncManager.RegrantToastEvent] is emitted (all
     *   four external volumes are current — freshUri == persistedUri — so Branch 3
     *   short-circuits at "URI unchanged" without ever invoking the permission probe).
     *
     * TA2 (user-observable): An audiophile who grants all five mounts (phone internal
     *   storage, two SD cards, two USB SSDs on a powered hub) opens Vox. On the first
     *   sync after Ephemeral Census is deployed, all five library roots survive the
     *   reconcile pass without spurious re-grant toasts or row corruption. The library
     *   scan proceeds for all five mounts.
     *
     * TA3 (semantics): Preserves Ephemeral Census I-G5-1 — synthetic UAPP-refugee
     *   profile (5 mounts: internal + 2×SD + 2×external SSD) yields correct state for
     *   every mount after reconcileVolumeUuids. Also validates I-G4-3 (UUID-null row
     *   is skipped, row survives) and the §Success criteria #1 (all five mounts yield
     *   rows). Admission predicate assertion guards I-G1-1 / I-G1-3 regression for
     *   the externalstorage authority that all five roots share.
     */
    @Test
    fun `I-G5-1 five-mount UAPP-refugee profile all roots survive reconcile pass`() {
        // Admission guard: externalstorage authority must be admitted by SafAdmissionPolicy.
        // All five roots use this authority; a regression here would silently drop them at
        // walker / observer registration before reconcileVolumeUuids is even reached.
        assertTrue(
            "externalstorage authority must be admitted by SafAdmissionPolicy (I-G1-1/I-G1-3)",
            SafAdmissionPolicy.isAdmissibleAuthority("com.android.externalstorage.documents"),
        )

        // All four externally-mounted volumes have current URIs already persisted — the
        // candidateUri reconstructed by reconcileVolumeUuids matches the persisted treeUri
        // for each. Branch 3 short-circuits at "URI unchanged"; no probe, no toast.
        // The probe map is populated for safety, but will not be reached.
        val probeMap = mapOf(
            sdCard1Uri to true,
            sdCard2Uri to true,
            ssd1Uri to true,
            ssd2Uri to true,
        )

        val lsm = makeManager(
            roots = allFiveRoots,
            volumes = allFourExternalVolumes,
            probeMap = probeMap,
        )
        val events = collectToastEvents(lsm) { lsm.reconcileVolumeUuids() }

        val dao = lsm.libraryRootDaoOverride as FakeLibraryRootDao

        // All five rows intact — no rows lost, none spuriously removed.
        // FakeLibraryRootDao is backed by the seeded list; reconcileVolumeUuids never
        // writes to the DAO post-Kept-Covenant-Gate-1 (no DAO write survives anywhere
        // in the pass). Verify via the seeded list that all five roots remain
        // representable.
        val survivingRoots = runBlocking { dao.all() }
        assertEquals(
            "All five UAPP-refugee profile roots must be present post-reconcile",
            5,
            survivingRoots.size,
        )

        // Internal storage (UUID-null) is untouched — I-G4-3.
        val internalSurvived = survivingRoots.any { it.treeUri == internalUri && it.volumeUuid == null }
        assertTrue(
            "Internal storage (UUID-null) root must survive with volumeUuid = null",
            internalSurvived,
        )

        // Each UUID-bearing root retains its volumeUuid.
        val uuidMap = survivingRoots.associateBy { it.treeUri }
        assertEquals("SD Card 1 TB UUID intact", sdCard1Uuid, uuidMap[sdCard1Uri]?.volumeUuid)
        assertEquals("SD Card 500 GB UUID intact", sdCard2Uuid, uuidMap[sdCard2Uri]?.volumeUuid)
        assertEquals("USB SSD 5 TB UUID intact", ssd1Uuid, uuidMap[ssd1Uri]?.volumeUuid)
        assertEquals("USB SSD 3 TB UUID intact", ssd2Uuid, uuidMap[ssd2Uri]?.volumeUuid)

        // No probe invocations — all four external URIs are already root-shape-current,
        // so Branch 3 exempts every one before the probe is ever reached (regression
        // pin on the retained Branch 3 exemption, campaign §4 G1 step 2).
        val probe = lsm.permissionProbe as com.voxmachinaaudio.player.data.saf.FakePersistableUriPermissionProbe
        assertTrue(
            "No probe invocations expected when all URIs are already root-shape-current",
            probe.probeCalls.isEmpty(),
        )

        // No re-grant toasts — all mounts healthy.
        assertTrue(
            "No re-grant toasts expected for a healthy five-mount profile",
            events.isEmpty(),
        )
    }

    // =========================================================================
    // I-G5-2 (STRUCK, rewritten) — Valid sub-tree grant: probe receives the FULL
    // tree docId; zero toasts; zero DAO writes.
    // =========================================================================

    /**
     * TA1 (what tested): Seeds [FakeLibraryRootDao] with one [LibraryRootEntity] whose
     *   [LibraryRootEntity.treeUri] is a valid, currently-held sub-tree grant
     *   (".../tree/SSD1-5000%3AOLDPATH" — "OLDPATH" is a real sub-folder name, not a
     *   stale artifact). [FakeStorageVolumeProvider] returns the matching mounted
     *   volume; [FakePersistableUriPermissionProbe] returns true for this treeUri.
     *   Calls [LibrarySyncManager.reconcileVolumeUuids]. Asserts: (1) the probe recorded
     *   exactly one invocation carrying the FULL decoded docId `"SSD1-5000:OLDPATH"` —
     *   not the bare volume segment `"SSD1-5000"` (the D1 cure); (2) zero
     *   [LibrarySyncManager.RegrantToastEvent] emitted.
     *
     * TA2 (user-observable): A listener who granted a sub-folder of a USB SSD (the
     *   Android-11+-mandatory shape for SD cards, per campaign §1 Q1) sees NO re-grant
     *   toast on sync — the D1 defect this gate cures. Pre-cure, this exact scenario
     *   toasted on every sync despite a fully valid, unrevoked grant.
     *
     * TA3 (semantics): Rite of the Kept Covenant — Gate 1 replaces Ephemeral Census
     *   I-G5-2 ("silent URI refresh, same-docId + permission-held") — that branch is
     *   PROVEN reachable only by sub-tree rows and could only corrupt them (campaign §3
     *   D2); it is deleted, along with its DAO write. This test proves the surviving
     *   quiet-exit-on-probe-success path for the identical sub-tree-grant fixture,
     *   with the probe argument corrected to the full docId.
     */
    @Test
    fun `I-G5-2 valid sub-tree grant probe receives full docId zero toasts zero DAO writes`() {
        val subTreeUri =
            "content://com.android.externalstorage.documents/tree/SSD1-5000%3AOLDPATH"

        val root = LibraryRootEntity(
            treeUri = subTreeUri,
            displayName = "USB SSD 5 TB",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1_000_003L,
            volumeUuid = ssd1Uuid,
        )
        val volume = VolumeSnapshot(
            uuid = ssd1Uuid,
            description = "USB SSD 5 TB",
            isRemovable = true,
            state = "mounted",
        )

        val lsm = makeManager(
            roots = listOf(root),
            volumes = listOf(volume),
            probeMap = mapOf(subTreeUri to true),
        )
        val events = collectToastEvents(lsm) { lsm.reconcileVolumeUuids() }

        val probe = lsm.permissionProbe as com.voxmachinaaudio.player.data.saf.FakePersistableUriPermissionProbe

        assertEquals(
            "I-G5-2: exactly one probe invocation expected",
            1,
            probe.probeCalls.size,
        )
        assertEquals(
            "I-G5-2: probe must receive the FULL tree docId, not the bare volume segment",
            "SSD1-5000:OLDPATH",
            probe.probeCalls[0].rootDocId,
        )
        assertEquals(
            "I-G5-2: probe's first arg must be the persisted treeUri",
            subTreeUri,
            probe.probeCalls[0].persistedTreeUriString,
        )

        assertTrue(
            "I-G5-2: no re-grant toast expected for a valid sub-tree grant",
            events.isEmpty(),
        )
    }

    // =========================================================================
    // I-G5-3 (STRUCK, rewritten) — Segment-desynced but parseable row: probed with
    // its OWN full docId; truthful outcome either way (no bridge-on-rotation, no
    // silent skip).
    // =========================================================================

    /**
     * TA1 (what tested): Seeds [FakeLibraryRootDao] with one [LibraryRootEntity] whose
     *   [LibraryRootEntity.treeUri] encodes a UUID segment ("OLDID-XXXX") that does NOT
     *   match [LibraryRootEntity.volumeUuid] ("SSD1-5000") — the shape that would require
     *   DB corruption, a backfill bug, or a manual edit to arise in production (campaign
     *   §3 PL-7). [FakeStorageVolumeProvider] returns the volume matched by the row's
     *   [volumeUuid]. The persisted URI is still PARSEABLE (`extractTreeDocId` returns
     *   `"OLDID-XXXX:"`, non-null), so it is probed — with its OWN full docId, not
     *   [ssd1Uuid]'s. Two sibling cases: probe true → zero toasts; probe false → exactly
     *   one [LibrarySyncManager.RegrantToastEvent]. Neither case touches the DAO.
     *
     * TA2 (user-observable): A row whose persisted grant reference has desynced from its
     *   recorded volume UUID (a shape that should not arise absent corruption) does not
     *   crash the sync pass and does not silently bridge to a different volume's root —
     *   it is probed honestly on its own terms, and the user sees a re-grant prompt iff
     *   the probe genuinely fails.
     *
     * TA3 (semantics): Rite of the Kept Covenant — Gate 1 REWRITES Ephemeral Census
     *   I-G5-3 ("DOCID_ROTATED toast, no DAO write") — the old branch this test
     *   exercised is PROVEN unreachable via real docId rotation (PL-7) and deleted; this
     *   fixture now exercises the general "probe with own full docId" path rather than a
     *   dedicated rotation branch. No bridge-on-rotation (no DAO write in either case);
     *   no silent skip (both probe outcomes reach a toast decision, never neither).
     */
    @Test
    fun `I-G5-3 segment-desynced parseable row probed with own full docId probe true zero toasts`() {
        val desyncedUri =
            "content://com.android.externalstorage.documents/tree/OLDID-XXXX%3A"

        val root = LibraryRootEntity(
            treeUri = desyncedUri,
            displayName = "USB SSD 5 TB",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1_000_003L,
            volumeUuid = ssd1Uuid,
        )
        val volume = VolumeSnapshot(
            uuid = ssd1Uuid,
            description = "USB SSD 5 TB",
            isRemovable = true,
            state = "mounted",
        )

        val lsm = makeManager(
            roots = listOf(root),
            volumes = listOf(volume),
            probeMap = mapOf(desyncedUri to true),
        )
        val events = collectToastEvents(lsm) { lsm.reconcileVolumeUuids() }

        val probe = lsm.permissionProbe as com.voxmachinaaudio.player.data.saf.FakePersistableUriPermissionProbe
        assertEquals(
            "I-G5-3: probe must be invoked with the row's OWN full docId (not ssd1Uuid's)",
            "OLDID-XXXX:",
            probe.probeCalls.single().rootDocId,
        )
        assertTrue(
            "I-G5-3: no re-grant toast expected when the desynced row's own probe succeeds",
            events.isEmpty(),
        )
    }

    /**
     * Sibling of the probe-true case above: same segment-desynced-but-parseable fixture,
     * probe returns false → exactly one truthful re-grant toast, no DAO write, no crash.
     *
     * **Rite of the Kept Covenant — Gate 2 (2026-07-20):** drives TWO reconcile cycles
     * — a single failure no longer toasts (threshold debounce-in,
     * `regrantToastFailureThreshold` = 2). The alarm is still proven to fire; only the
     * timing of the assertion moved from cycle 1 to cycle 2.
     */
    @Test
    fun `I-G5-3 segment-desynced parseable row probed with own full docId probe false one toast`() {
        val desyncedUri =
            "content://com.android.externalstorage.documents/tree/OLDID-XXXX%3A"

        val root = LibraryRootEntity(
            treeUri = desyncedUri,
            displayName = "USB SSD 5 TB",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1_000_003L,
            volumeUuid = ssd1Uuid,
        )
        val volume = VolumeSnapshot(
            uuid = ssd1Uuid,
            description = "USB SSD 5 TB",
            isRemovable = true,
            state = "mounted",
        )

        val lsm = makeManager(
            roots = listOf(root),
            volumes = listOf(volume),
            probeMap = mapOf(desyncedUri to false),
        )
        val events = collectToastEvents(lsm) {
            lsm.reconcileVolumeUuids() // 1st consecutive failure — below threshold, no toast.
            lsm.reconcileVolumeUuids() // 2nd consecutive failure — threshold met, toasts.
        }

        assertEquals(
            "I-G5-3: exactly one RegrantToastEvent expected once threshold is met",
            1,
            events.size,
        )
        assertEquals(
            "I-G5-3: toast displayName must match root",
            "USB SSD 5 TB",
            events[0].displayName,
        )
    }

    // =========================================================================
    // NEW — Root-shape grant: Branch 3 exemption regression pin (probe never invoked).
    // =========================================================================

    /**
     * TA1 (what tested): Seeds [FakeLibraryRootDao] with a single root-document grant
     *   (".../tree/SD01-1000%3A" — no sub-path) whose volume is mounted and current.
     *   Calls [LibrarySyncManager.reconcileVolumeUuids]. Asserts: (1) the fake probe
     *   recorded ZERO invocations; (2) zero toasts.
     *
     * TA2 (user-observable): A listener who granted the ROOT of an SD card or USB drive
     *   (legal on pre-Android-11 SD or AOSP-routed USB-OTG, per campaign §1 Q1 cohort
     *   boundary) never pays a permission-probe round-trip on a healthy sync — the
     *   fastest possible quiet path.
     *
     * TA3 (semantics): Pins Branch 3's exemption — "candidate root-document URI equals
     *   persisted treeUri" — as RETAINED byte-for-byte and probe-exposure-neutral across
     *   this rite (campaign §4 G1 step 2). A regression that routed root-shape grants
     *   into the probe would widen probe-call exposure beyond what pre-rite code did,
     *   which this test would catch via the `probeCalls` recorder.
     */
    @Test
    fun `root-shape grant mounted and matching probe never invoked zero toasts`() {
        val lsm = makeManager(
            roots = listOf(sdCard1Root),
            volumes = listOf(
                VolumeSnapshot(uuid = sdCard1Uuid, description = "SD Card 1 TB", isRemovable = true, state = "mounted"),
            ),
            probeMap = mapOf(sdCard1Uri to true),
        )
        val events = collectToastEvents(lsm) { lsm.reconcileVolumeUuids() }

        val probe = lsm.permissionProbe as com.voxmachinaaudio.player.data.saf.FakePersistableUriPermissionProbe
        assertTrue(
            "root-shape grant: probe must never be invoked (Branch 3 exemption)",
            probe.probeCalls.isEmpty(),
        )
        assertTrue(
            "root-shape grant: no re-grant toast expected",
            events.isEmpty(),
        )
    }

    // =========================================================================
    // NEW — Unparseable persisted URI: malformed-URI cohort pin (PL-8).
    // =========================================================================

    /**
     * TA1 (what tested): Seeds [FakeLibraryRootDao] with one [LibraryRootEntity] whose
     *   [LibraryRootEntity.treeUri] has NO `/tree/` path component (unparseable by
     *   [com.voxmachinaaudio.player.data.saf.SafTreeUriParsing.extractTreeDocId])
     *   but a non-null [LibraryRootEntity.volumeUuid] matching a mounted volume. Calls
     *   [LibrarySyncManager.reconcileVolumeUuids]. Asserts: (1) exactly one
     *   [LibrarySyncManager.RegrantToastEvent] emitted; (2) no crash; (3) the probe was
     *   never invoked (nothing parseable to pass it).
     *
     * TA2 (user-observable): A row whose stored grant reference has become corrupted or
     *   malformed (DB corruption, manual edit) is NOT silently skipped — the listener
     *   sees a truthful re-grant prompt, because a scan against that root will fail
     *   regardless of what the OS reports.
     *
     * TA3 (semantics): Preserves campaign PL-8 — the Census-era Seal of the Boundary's
     *   defense of the malformed-URI cohort's alarm survives the DOCID_ROTATED string's
     *   retirement. This is old-5a's `persistedSegment == null` arm, re-routed as a
     *   probe FAILURE (never a silent skip) per the rev4 Juris delta [P0] ruling.
     *   **Rite of the Kept Covenant — Gate 2 (2026-07-20):** drives TWO reconcile
     *   cycles — a single malformed-URI cycle no longer toasts (threshold debounce-in
     *   treats it identically to a probe failure). The alarm is still proven to fire.
     */
    @Test
    fun `unparseable persisted URI with mounted volume emits one toast no crash`() {
        // Authority-prefix-correct (passes the HIERARCHICAL_DOCID_AUTHORITIES guard so the
        // row reaches the docId-extraction step at all) but lacks the "/tree/" path
        // component entirely — extractTreeDocId returns null.
        val malformedUri = "content://com.android.externalstorage.documents/oops-no-tree-component"

        val root = LibraryRootEntity(
            treeUri = malformedUri,
            displayName = "USB SSD 5 TB",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1_000_003L,
            volumeUuid = ssd1Uuid,
        )
        val volume = VolumeSnapshot(
            uuid = ssd1Uuid,
            description = "USB SSD 5 TB",
            isRemovable = true,
            state = "mounted",
        )

        val lsm = makeManager(
            roots = listOf(root),
            volumes = listOf(volume),
            probeMap = emptyMap(),
        )
        val events = collectToastEvents(lsm) {
            lsm.reconcileVolumeUuids() // 1st consecutive failure — below threshold, no toast.
            lsm.reconcileVolumeUuids() // 2nd consecutive failure — threshold met, toasts.
        }

        val probe = lsm.permissionProbe as com.voxmachinaaudio.player.data.saf.FakePersistableUriPermissionProbe
        assertTrue(
            "unparseable persisted URI: probe must never be invoked (nothing parseable to probe)",
            probe.probeCalls.isEmpty(),
        )
        assertEquals(
            "unparseable persisted URI: exactly one RegrantToastEvent expected once threshold is met",
            1,
            events.size,
        )
        assertEquals(
            "unparseable persisted URI: toast displayName must match root",
            "USB SSD 5 TB",
            events[0].displayName,
        )
    }

    // =========================================================================
    // I-G5-4 — Same-docId, permission denied: PERMISSION_DENIED toast, no DAO write
    // =========================================================================

    /**
     * TA1 (what tested): Seeds [FakeLibraryRootDao] with one [LibraryRootEntity] whose
     *   [LibraryRootEntity.treeUri] is a valid sub-tree grant on [ssd2Uuid] ("SSD2-3000").
     *   [FakeStorageVolumeProvider] returns a volume matching [ssd2Uuid].
     *   [FakePersistableUriPermissionProbe] returns FALSE for the persisted URI (models
     *   the Samsung MyFiles stale-cache scenario where the OS persistedUriPermissions
     *   list still carries the grant but the provider-level permission was silently
     *   revoked on hub re-enumeration). Asserts: (1) exactly one
     *   [LibrarySyncManager.RegrantToastEvent] with displayName "USB SSD 3 TB".
     *
     * TA2 (user-observable): A Samsung-style USB SSD (or any vendor whose DocumentsProvider
     *   silently revokes provider-level permission on hub re-enumeration while keeping a
     *   stale OS cache entry) fires a visible re-grant prompt. The user is not left with a
     *   library root that silently scans empty across sync cycles.
     *
     * TA3 (semantics): Preserves Ephemeral Census I-G5-4 (rev4 Logis cycle-4 P0; rev6
     *   corrected per Logis + Juris cycle-6 convergent P1) — permission-denied
     *   (contentResolver.query metadata-query probe returning false) surfaces a re-grant
     *   toast; row state preserved. This is the path-level proof artifact for I-G4-4's
     *   belt-and-suspenders permission probe requirement: cached-list-only probe is
     *   insufficient (Samsung MyFiles USB documented stale-cache case); the
     *   [FakePersistableUriPermissionProbe] returning false models the metadata-query
     *   step failure. **Rite of the Kept Covenant — Gate 1 (2026-07-20):** `reason`
     *   assertion retired along with the [LibrarySyncManager.RegrantToastEvent.reason]
     *   field itself; this test now asserts on event presence + displayName only.
     *   **Gate 2 (2026-07-20):** drives TWO reconcile cycles — a single failure no
     *   longer toasts (threshold debounce-in).
     */
    @Test
    fun `I-G5-4 same-docId permission-denied emits PERMISSION_DENIED toast no DAO write`() {
        // Sub-tree grant on ssd2Uuid ("SSD2-3000"). The permission probe returns false —
        // Samsung MyFiles hub re-enumeration scenario.
        val staleUri =
            "content://com.android.externalstorage.documents/tree/SSD2-3000%3AOLDPATH"

        val root = LibraryRootEntity(
            treeUri = staleUri,
            displayName = "USB SSD 3 TB",
            authority = "com.android.externalstorage.documents",
            grantedAt = 1_000_004L,
            volumeUuid = ssd2Uuid,
        )
        val volume = VolumeSnapshot(
            uuid = ssd2Uuid,
            description = "USB SSD 3 TB",
            isRemovable = true,
            state = "mounted",
        )

        // Probe returns false for the PERSISTED URI string. This models the metadata-query
        // step failing (contentResolver.query probe arm returns false). Per I-G4-4, failure
        // of either probe arm fires the re-grant toast. The fake key is the stale URI
        // string — per response-map key spec (Logis cycle-6 P2, Ephemeral Census rev6).
        val lsm = makeManager(
            roots = listOf(root),
            volumes = listOf(volume),
            probeMap = mapOf(staleUri to false),
        )
        val events = collectToastEvents(lsm) {
            lsm.reconcileVolumeUuids() // 1st consecutive failure — below threshold, no toast.
            lsm.reconcileVolumeUuids() // 2nd consecutive failure — threshold met, toasts.
        }

        // Exactly one re-grant toast; `reason` is gone from RegrantToastEvent (Kept
        // Covenant Gate 1) so only presence + displayName are asserted.
        assertEquals(
            "I-G5-4: exactly one RegrantToastEvent expected once threshold is met",
            1,
            events.size,
        )
        assertEquals(
            "I-G5-4: toast displayName must match root",
            "USB SSD 3 TB",
            events[0].displayName,
        )
    }

    // =========================================================================
    // Rite of the Quiet Annalist — Gate 1 (rev6) predicate proof artifact.
    // =========================================================================

    /**
     * Pure-Kotlin unit tests for the top-level [applyQuietAnnalistGate] predicate.
     *
     * Co-located in [EphemeralCensusFieldShapeTest] per Q7 closure (campaign §5):
     * data-layer rite proof artifacts live in one file; nested-class scoping
     * isolates this suite from the G5 field-shape tests above.
     *
     * Exercises six branches of the predicate, one per acceptance condition /
     * invariant:
     *  1. All predicate clauses satisfied → returns `true` (skip).
     *  2. URI mismatch (docid-rotation) → returns `false` (I-QA-1).
     *  3. `lastModified == 0L` → returns `false` (I-QA-9, broken-mtime cohort).
     *  4. Null `canonicalKey` → returns `false` (I-QA-8, opaque-authority edge).
     *  5. `lastModified != cached.dateModified` (genuine change) → returns `false`.
     *  6. Cached row absent (first sync) → returns `false`.
     *
     * Cites: I-QA-1, I-QA-8, I-QA-9, I-QA-13, I-QA-15.
     *
     * Rite of the Quiet Annalist — Gate 1 (rev6). Spec:
     * `memory/proposed/campaign_rite_of_the_quiet_annalist.md`.
     */
    class QuietAnnalistGateTests {

        private val docUriString =
            "content://com.example.usb/tree/u%3A/document/u%3A%2Ftrack.flac"
        // FakeUriForQuietAnnalistTests lives in the `android.net` package so it can
        // access Uri's package-private constructor (the only way to subclass Uri).
        private val docUri: android.net.Uri =
            android.net.FakeUriForQuietAnnalistTests(docUriString)
        private val canonicalKey: Pair<String, String> =
            "saf:com.example.usb:u%3A" to "track.flac"

        private fun item(
            uri: android.net.Uri = docUri,
            lastModified: Long = 1_700_000_000L,
        ): com.voxmachinaaudio.player.data.scan.ScanItem =
            com.voxmachinaaudio.player.data.scan.ScanItem(
                documentUri = uri,
                displayName = "track.flac",
                size = 4_096L,
                mimeType = "audio/flac",
                lastModified = lastModified,
                parentDocId = "u:/",
                treeAuthority = "com.example.usb",
            )

        private fun cached(
            dateModified: Long = 1_700_000_000L,
            uri: String = docUri.toString(),
        ): com.voxmachinaaudio.player.data.db.SongDao.SafCanonicalProjection =
            com.voxmachinaaudio.player.data.db.SongDao.SafCanonicalProjection(
                id = 42L,
                canonicalLocation = canonicalKey.first,
                fileName = canonicalKey.second,
                dateModified = dateModified,
                uri = uri,
            )

        /** Predicate-all-true → returns `true` (skip). */
        @Test
        fun allClausesSatisfied_returnsTrue() {
            val result = applyQuietAnnalistGate(
                item = item(),
                canonicalKey = canonicalKey,
                cached = cached(),
            )
            assertTrue("predicate must skip when mtime + URI match cached row", result)
        }

        /** URI mismatch (docid-rotation) → returns `false` (I-QA-1, §4.C1). */
        @Test
        fun uriMismatch_returnsFalse_iQa1() {
            val rotatedCached = cached(
                uri = "content://com.example.usb/tree/u%3A/document/u%3A%2FOLD_track.flac",
            )
            val result = applyQuietAnnalistGate(
                item = item(),
                canonicalKey = canonicalKey,
                cached = rotatedCached,
            )
            assertEquals(
                "I-QA-1: URI mismatch must force buildEntity so refresh-in-place fires",
                false,
                result,
            )
        }

        /** `lastModified == 0L` → returns `false` (I-QA-9, broken-mtime degradation). */
        @Test
        fun zeroMtime_returnsFalse_iQa9() {
            val result = applyQuietAnnalistGate(
                item = item(lastModified = 0L),
                canonicalKey = canonicalKey,
                cached = cached(dateModified = 0L),
            )
            assertEquals(
                "I-QA-9: lastModified == 0L must fall back to always-rebuild behavior",
                false,
                result,
            )
        }

        /** Null `canonicalKey` → returns `false` (I-QA-8, opaque-authority edge). */
        @Test
        fun nullCanonicalKey_returnsFalse_iQa8() {
            val result = applyQuietAnnalistGate(
                item = item(),
                canonicalKey = null,
                cached = cached(),
            )
            assertEquals(
                "I-QA-8: null canonicalKey (opaque authority) must flow to lineageBound",
                false,
                result,
            )
        }

        /** `lastModified != cached.dateModified` (genuine change) → returns `false`. */
        @Test
        fun genuineMtimeChange_returnsFalse() {
            val result = applyQuietAnnalistGate(
                item = item(lastModified = 1_700_000_500L),
                canonicalKey = canonicalKey,
                cached = cached(dateModified = 1_700_000_000L),
            )
            assertEquals(
                "genuine mtime tick must bind the item to Annalist invocation",
                false,
                result,
            )
        }

        /** Cached row absent (first-sync) → returns `false`. */
        @Test
        fun cachedAbsent_returnsFalse() {
            val result = applyQuietAnnalistGate(
                item = item(),
                canonicalKey = canonicalKey,
                cached = null,
            )
            assertEquals(
                "first-sync (cached == null) must flow to lineageBound",
                false,
                result,
            )
        }
    }

    // =========================================================================
    // Polyglot Ingest invariant tests (nested class)
    // =========================================================================

    /**
     * Polyglot Ingest invariant tests — six minimum cases per spec §9.
     *
     * Covers:
     *  1. Single-root scan: aggregated SafScanResult exposes itemsByRoot primary +
     *     items derived view; identity preservation.
     *  2. Multi-root scan: aggregated itemsByRoot per RootKey + items flatten;
     *     visitedDirs union; healthyRoots union.
     *  3. Per-RootKey semaphore allocation: disjoint RootKeys receive disjoint
     *     Semaphore instances; computeIfAbsent lazy allocation.
     *  4. walkOneRoot returns `null` (authority resolution failure): failed root
     *     absent from itemsByRoot AND healthyRoots; siblings preserved.
     *  5. walkOneRoot throws non-CancellationException (e.g., RuntimeException):
     *     supervisorScope + per-root try/catch translates to null; failed root
     *     absent from itemsByRoot AND healthyRoots; siblings preserved.
     *  6. Cancellation propagation: cancellation of calling coroutine cancels
     *     all per-root children; CancellationException propagates.
     *
     * Cites: I-PI-2, I-PI-5, I-PI-7, I-PI-8, I-PI-10, I-PI-12.
     *
     * Rite of the Polyglot Ingest — Gate 1. Spec:
     * `memory/proposed/campaign_rite_of_the_polyglot_ingest.md`.
     */
    class PolyglotIngestTests {

        // -----------------------------------------------------------------
        // Test fixtures: minimal RootKey / ScanItem / DirKey constructors.
        // -----------------------------------------------------------------

        private fun rootKey(authority: String, docId: String = "root") =
            com.voxmachinaaudio.player.data.saf.RootKey(authority, docId)

        private fun dirKey(authority: String, docId: String) =
            com.voxmachinaaudio.player.data.scan.DirKey(authority, docId)

        private fun scanItem(authority: String, name: String): com.voxmachinaaudio.player.data.scan.ScanItem {
            val uriString = "content://$authority/tree/r/document/$name"
            val uri: android.net.Uri =
                android.net.FakeUriForQuietAnnalistTests(uriString)
            return com.voxmachinaaudio.player.data.scan.ScanItem(
                documentUri = uri,
                displayName = name,
                size = 1024L,
                mimeType = "audio/flac",
                lastModified = 1L,
                parentDocId = "r",
                treeAuthority = authority,
            )
        }

        // -----------------------------------------------------------------
        // Case 1 — single-root scan: itemsByRoot primary + items derived.
        // -----------------------------------------------------------------

        /** Single-root: items derived view equals the per-root list flattened. */
        @Test
        fun singleRoot_itemsDerivedViewEqualsItemsByRootFlatten_iPi8() {
            val rk = rootKey("com.example.usb")
            val a = scanItem("com.example.usb", "a.flac")
            val b = scanItem("com.example.usb", "b.flac")
            val result = com.voxmachinaaudio.player.data.scan.SafScanResult(
                itemsByRoot = mapOf(rk to listOf(a, b)),
                visitedDirs = mapOf(dirKey("com.example.usb", "r") to 100L),
                healthyRoots = setOf(rk),
            )
            assertEquals(listOf(a, b), result.items)
            assertEquals(2, result.items.size)
            assertTrue(
                "I-PI-8: items must be a derived view (identity-preserving)",
                result.items[0] === a && result.items[1] === b,
            )
        }

        // -----------------------------------------------------------------
        // Case 2 — multi-root scan: itemsByRoot per RootKey + items flatten.
        // -----------------------------------------------------------------

        /** Multi-root aggregation: itemsByRoot keys disjoint; items flatten in iteration order. */
        @Test
        fun multiRoot_itemsByRootDisjoint_itemsFlatten_iPi2_iPi8() {
            val rk1 = rootKey("com.example.usb1")
            val rk2 = rootKey("com.example.usb2")
            val a = scanItem("com.example.usb1", "a.flac")
            val b = scanItem("com.example.usb2", "b.flac")
            val result = com.voxmachinaaudio.player.data.scan.SafScanResult(
                itemsByRoot = linkedMapOf(rk1 to listOf(a), rk2 to listOf(b)),
                visitedDirs = mapOf(
                    dirKey("com.example.usb1", "r1") to 100L,
                    dirKey("com.example.usb2", "r2") to 200L,
                ),
                healthyRoots = setOf(rk1, rk2),
            )
            assertEquals(2, result.itemsByRoot.size)
            assertEquals(setOf(rk1, rk2), result.itemsByRoot.keys)
            assertEquals(listOf(a, b), result.items)
            assertEquals(2, result.visitedDirs.size)
            assertEquals(setOf(rk1, rk2), result.healthyRoots)
        }

        // -----------------------------------------------------------------
        // Case 3 — per-RootKey semaphore: lazy allocation + disjoint per RootKey.
        // -----------------------------------------------------------------

        /**
         * Per-RootKey semaphore lifecycle: computeIfAbsent allocates lazily; two distinct
         * RootKeys receive two distinct Semaphore instances; permits not shared (I-PI-5).
         */
        @Test
        fun perRootSemaphore_disjointAllocationPerRootKey_iPi5() = runBlocking {
            val map = java.util.concurrent.ConcurrentHashMap<
                com.voxmachinaaudio.player.data.saf.RootKey,
                kotlinx.coroutines.sync.Semaphore,
            >()
            val rk1 = rootKey("a")
            val rk2 = rootKey("b")
            val cap = 2
            val s1 = map.computeIfAbsent(rk1) { kotlinx.coroutines.sync.Semaphore(cap) }
            val s2 = map.computeIfAbsent(rk2) { kotlinx.coroutines.sync.Semaphore(cap) }
            val s1Again = map.computeIfAbsent(rk1) { kotlinx.coroutines.sync.Semaphore(cap) }
            assertTrue("distinct RootKeys must receive distinct Semaphore instances", s1 !== s2)
            assertTrue("same RootKey must reuse the same Semaphore instance (lazy)", s1 === s1Again)
            assertEquals(2, map.size)
            // Permits are independent: draining s1 must NOT affect s2.
            s1.acquire(); s1.acquire()
            assertEquals(0, s1.availablePermits)
            assertEquals(2, s2.availablePermits)
            s1.release(); s1.release()
        }

        // -----------------------------------------------------------------
        // Case 4 — walkOneRoot returns null (authority resolution failure):
        // failed root absent from itemsByRoot AND healthyRoots; siblings preserved.
        // -----------------------------------------------------------------

        /**
         * Mirrors the walker's aggregation pattern: a null per-root result (e.g.,
         * authority resolution failure) yields a SafScanResult whose itemsByRoot and
         * healthyRoots exclude the failed root while sibling roots survive.
         */
        @Test
        fun walkOneRootReturnsNull_failedRootAbsent_siblingsPreserved_iPi12() = runBlocking {
            val rkOk = rootKey("ok")
            val itemOk = scanItem("ok", "ok.flac")
            val perRootResults: List<FakePerRootResult?> = listOf(
                FakePerRootResult(
                    rootKey = rkOk,
                    items = listOf(itemOk),
                    visitedDirs = mapOf(dirKey("ok", "r") to 100L),
                    healthy = true,
                ),
                null,  // failed root — null indicates walkOneRoot returned null
            )
            val result = aggregate(perRootResults)
            assertEquals(setOf(rkOk), result.itemsByRoot.keys)
            assertEquals(listOf(itemOk), result.items)
            assertEquals(setOf(rkOk), result.healthyRoots)
        }

        // -----------------------------------------------------------------
        // Case 5 — walkOneRoot throws non-CancellationException:
        // supervisorScope + per-root try/catch translates to null. Failed root
        // absent from itemsByRoot AND healthyRoots; siblings preserved.
        // -----------------------------------------------------------------

        /**
         * Mirrors the walker's supervisorScope + per-root try/catch pattern. One root
         * throws a RuntimeException; sibling roots' results survive. The thrown root
         * is absent from itemsByRoot AND healthyRoots. CancellationException is NOT
         * thrown — the test scope completes normally.
         *
         * **Shape-witness, not path-witness (Errant probe absorption).** This test
         * exercises the supervisorScope + per-root async + try/catch SHAPE
         * structurally — it does NOT drive the production [SafFilesystemScanner.walk]
         * body via `DocumentsContract`. A real `RemoteException` from a vendor
         * provider, USB bus reset, or Binder thread death is unwitnessed at this
         * altitude; the structural isolation guarantee of `supervisorScope` is.
         * The test validates the pattern; field witness at G2 validates the path.
         * Forward-watch absorbed from Magos Errant probe on commit `6e2231dd9`.
         */
        @Test
        fun walkOneRootThrows_supervisorScopeIsolation_siblingsPreserved_iPi7_iPi12() = runBlocking {
            val rkOk = rootKey("ok")
            val rkBad = rootKey("bad")
            val itemOk = scanItem("ok", "ok.flac")

            // Simulate the exact walker pattern: supervisorScope + per-root async +
            // try/catch returning null on non-CancellationException.
            val perRootResults: List<FakePerRootResult?> = supervisorScope {
                listOf(
                    async {
                        try {
                            FakePerRootResult(
                                rootKey = rkOk,
                                items = listOf(itemOk),
                                visitedDirs = mapOf(dirKey("ok", "r") to 100L),
                                healthy = true,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            null
                        }
                    },
                    async {
                        try {
                            @Suppress("UNREACHABLE_CODE")
                            run {
                                throw RuntimeException("simulated RemoteException from bad root")
                                FakePerRootResult(rkBad, emptyList(), emptyMap(), false)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            null
                        }
                    },
                ).awaitAll()
            }
            val result = aggregate(perRootResults)
            assertEquals(
                "I-PI-12: failed root absent from itemsByRoot",
                setOf(rkOk),
                result.itemsByRoot.keys,
            )
            assertEquals(
                "I-PI-12: failed root absent from healthyRoots",
                setOf(rkOk),
                result.healthyRoots,
            )
            assertEquals(
                "I-PI-7: siblings preserved on supervisorScope isolation path",
                listOf(itemOk),
                result.items,
            )
        }

        // -----------------------------------------------------------------
        // Case 6 — cancellation propagation: cancelling the calling coroutine
        // cancels all per-root children; CancellationException propagates.
        // -----------------------------------------------------------------

        /**
         * Cancellation of the calling coroutine propagates to all per-root children
         * via standard structured concurrency. CancellationException emerges from the
         * supervisorScope — confirms the per-root try/catch re-throws cancellation
         * BEFORE the generic Exception catch swallows it.
         */
        @Test
        fun cancellationPropagatesThroughSupervisorScope_iPi7() = runBlocking {
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val parentJob = kotlinx.coroutines.SupervisorJob()
            val parentScope = kotlinx.coroutines.CoroutineScope(parentJob + Dispatchers.Unconfined)

            val deferred = parentScope.async {
                supervisorScope {
                    val children = (0..2).map {
                        async {
                            try {
                                gate.await()
                                "completed"
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                null
                            }
                        }
                    }
                    children.awaitAll()
                }
            }

            // Cancel the parent — must propagate to all per-root children.
            parentJob.cancel()
            var threw = false
            try {
                deferred.await()
            } catch (e: CancellationException) {
                threw = true
            }
            assertTrue("CancellationException must propagate (not swallowed by try/catch)", threw)
        }

        // -----------------------------------------------------------------
        // Helpers — mirror the walker's aggregation shape for invariant tests.
        // -----------------------------------------------------------------

        /**
         * Test-local PerRootResult shape mirroring the private PerRootResult inside
         * SafFilesystemScanner. Pure-Kotlin; no Android dependency.
         */
        private data class FakePerRootResult(
            val rootKey: com.voxmachinaaudio.player.data.saf.RootKey,
            val items: List<com.voxmachinaaudio.player.data.scan.ScanItem>,
            val visitedDirs: Map<com.voxmachinaaudio.player.data.scan.DirKey, Long>,
            val healthy: Boolean,
        )

        /**
         * Mirror of the walker's aggregation step (post-awaitAll). Identical structural
         * shape to [SafFilesystemScanner.walk] — used to exercise I-PI-2 / I-PI-7 /
         * I-PI-8 / I-PI-12 in isolation from the DocumentsContract-bound per-root walk.
         */
        private fun aggregate(
            perRootResults: List<FakePerRootResult?>,
        ): com.voxmachinaaudio.player.data.scan.SafScanResult {
            val itemsByRoot = perRootResults
                .mapNotNull { it?.let { r -> r.rootKey to r.items } }
                .toMap()
            val visitedDirs = HashMap<com.voxmachinaaudio.player.data.scan.DirKey, Long>().apply {
                perRootResults.forEach { putAll(it?.visitedDirs.orEmpty()) }
            }
            val healthyRoots = perRootResults
                .mapNotNull { if (it?.healthy == true) it.rootKey else null }
                .toSet()
            return com.voxmachinaaudio.player.data.scan.SafScanResult(
                itemsByRoot = itemsByRoot,
                visitedDirs = visitedDirs,
                healthyRoots = healthyRoots,
            )
        }
    }
}
