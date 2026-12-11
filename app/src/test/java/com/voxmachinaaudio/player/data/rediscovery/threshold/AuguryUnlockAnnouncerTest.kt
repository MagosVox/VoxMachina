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

package com.voxmachinaaudio.player.data.rediscovery.threshold

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.sanctum.FateScanPageRow
import com.voxmachinaaudio.player.data.db.sanctum.SongHourPageRow
import com.voxmachinaaudio.player.data.db.sanctum.SongTimestampPageRow
import com.voxmachinaaudio.player.data.db.sanctum.ValueTimestampPageRow
import com.voxmachinaaudio.player.data.db.sanctum.BucketDurationRow
import com.voxmachinaaudio.player.data.db.sanctum.FateScanRow
import com.voxmachinaaudio.player.data.db.sanctum.AlbumRefrainRow
import com.voxmachinaaudio.player.data.db.sanctum.FidelityRow
import com.voxmachinaaudio.player.data.db.sanctum.IdCountRow
import com.voxmachinaaudio.player.data.db.sanctum.KeyTimestampRow
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity
import com.voxmachinaaudio.player.data.db.sanctum.SessionRow
import com.voxmachinaaudio.player.data.db.sanctum.SongCountPair
import com.voxmachinaaudio.player.data.db.sanctum.SongFingerprintCandidateRow
import com.voxmachinaaudio.player.data.db.sanctum.SongFingerprintCountRow
import com.voxmachinaaudio.player.data.db.sanctum.SongHourPair
import com.voxmachinaaudio.player.data.db.sanctum.SongTimestampPair
import com.voxmachinaaudio.player.data.db.sanctum.StringCountRow
import com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryPreferenceStore
import com.voxmachinaaudio.player.data.sanctum.AUGURY_UNLOCK_PRECISE_BIT
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

/**
 * Unit tests for [AuguryUnlockAnnouncer] — covers the precise co-write path, the
 * install-time fixup path, and the one-shot sentinel discipline.
 *
 * Rite of the Quiet Forge — Gate 4.
 *
 * **Harness approach:** fake DAO captures [SanctumEventEntity] rows in a mutable list;
 * [RediscoveryPreferenceStore] backed by an in-memory DataStore (temp file, UUID-named
 * to prevent cross-test bleed). No Room, no instrumentation — per
 * [[feedback-no-async-integration-tests-for-diagnostic-ui]].
 *
 * **Bit-discrimination tests (d):** two concrete read-time assertions per Logis
 * rev5→rev6 preflight P2 — "correctly distinguishes" wording is insufficient; the
 * test must express the bit-AND explicitly:
 *  - precise row: `intValue!! and AUGURY_UNLOCK_PRECISE_BIT == AUGURY_UNLOCK_PRECISE_BIT`
 *  - approximate row: `intValue!! and AUGURY_UNLOCK_PRECISE_BIT == 0L`
 */
class AuguryUnlockAnnouncerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    // ── harness helpers ──

    /**
     * Minimal fake [SanctumEventDao]. Only [insert] and [countAuguryUnlockRows] are
     * used by [AuguryUnlockAnnouncer]; all other methods are stubs that throw if called
     * unexpectedly. The [rows] list is append-only for test inspection.
     */
    private class FakeSanctumEventDao : SanctumEventDao {
        val rows = mutableListOf<SanctumEventEntity>()

        override suspend fun insert(row: SanctumEventEntity) {
            rows += row
        }

        override suspend fun countAuguryUnlockRows(): Int =
            rows.count { it.axis == "augury_unlock" }

        // ── stubs — throw on unexpected invocation ──

        // Rite of the Reaching Hand — Gate 4 (Memoriae Sacrae firsts). Stubbed; this test does not exercise it.
        override suspend fun earliestEventTs(): Long? = error("not used")
        override suspend fun firstWholeTrackRow(): com.voxmachinaaudio.player.data.db.sanctum.TsSongRow? = error("not used")
        override suspend fun firstBitPerfectWholeTrackRow(): com.voxmachinaaudio.player.data.db.sanctum.TsSongRow? = error("not used")
        override suspend fun firstCrossingPerCodec(): List<com.voxmachinaaudio.player.data.db.sanctum.CodecFirstRow> = error("not used")
        override suspend fun firstDsdRouteTs(): Long? = error("not used")
        override suspend fun firstSanctumOpeningTs(): Long? = error("not used")
        override suspend fun firstCatalogScanRow(): com.voxmachinaaudio.player.data.db.sanctum.TsIntRow? = error("not used")

        // Rite of the Memento Mori — Gate 1 ("held since" resolution). Stubbed; this test does not exercise it.
        override suspend fun firstHeldTsForFingerprint(fingerprint: String): Long? = error("not used")

        override suspend fun selectCanonicalDeviceKeyByName(productName: String): String? = error("not used")
        // Rite of the Wayward Laurels — new reducer surface (G2 catalog). Stubbed; this test does not exercise it.
        override suspend fun sumHereticalListeningMsAll(): Long = error("not used")
        override suspend fun countHereticalWholeTracksAll(): Long = error("not used")
        override suspend fun sumPenitentListeningMsAll(): Long = error("not used")
        override suspend fun sumPenitentListeningMsByValue(value: String): Long = error("not used")
        override suspend fun countPenitentWholeTracksAll(): Long = error("not used")
        override suspend fun countPenitentWholeTracksByValue(value: String): Long = error("not used")
        override suspend fun distinctPenitentGrantStates(): List<String> = error("not used")
        override suspend fun firstHereticalSessionStartTs(): Long? = error("not used")
        override suspend fun firstHereticalCompletionTs(): Long? = error("not used")
        override suspend fun firstPenitentSessionStartTs(): Long? = error("not used")
        override suspend fun firstPenitentGrantTs(): Long? = error("not used")
        override suspend fun firstPenitentStrictTs(): Long? = error("not used")
        override suspend fun firstPenitentDeniedTs(): Long? = error("not used")
        override suspend fun firstPenitentRepackTs(): Long? = error("not used")
        override suspend fun countDistinctPenitentDeviceKeys(): Long = error("not used")
        override suspend fun existsPenitentShiftDeviceKey(): Boolean = error("not used")
        override suspend fun firstHereticalSessionStartTsForDeviceKey(deviceKey: String): Long? = error("not used")
        override suspend fun sumPenitentListeningMsForDeviceKey(deviceKey: String): Long = error("not used")
        override suspend fun sumPenitentListeningMsForDeviceKeyAndValue(deviceKey: String, value: String): Long = error("not used")
        override suspend fun countPenitentWholeTracksForDeviceKey(deviceKey: String): Long = error("not used")
        override suspend fun countPenitentWholeTracksForDeviceKeyAndValue(deviceKey: String, value: String): Long = error("not used")
        override suspend fun firstPenitentSessionStartTsForDeviceKey(deviceKey: String): Long? = error("not used")
        override suspend fun firstPenitentGrantTsForDeviceKey(deviceKey: String): Long? = error("not used")
        override suspend fun firstPenitentStrictTsForDeviceKey(deviceKey: String): Long? = error("not used")
        override suspend fun countPenitentGrantedSessionsForDeviceKey(deviceKey: String): Long = error("not used")
        override suspend fun penitentSessionsForDeviceKey(deviceKey: String): List<com.voxmachinaaudio.player.data.db.sanctum.ValueTimestampRow> = error("not used")
        override suspend fun sumHereticalListeningMsForDeviceKey(deviceKey: String): Long = error("not used")
        override suspend fun countHereticalWholeTracksForDeviceKey(deviceKey: String): Long = error("not used")
        override suspend fun insertAll(rows: List<SanctumEventEntity>) = error("not used")
        override fun observeChangeTicker(): Flow<Long> = error("not used")
        override suspend fun maxIntValueForAxis(axis: String): Long? = error("not used")
        override suspend fun selectSessionsPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.sanctum.SessionPageRow> = error("not used")
        override suspend fun selectFidelityPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.sanctum.FidelityPageRow> = error("not used")
        override suspend fun selectAllSessions(): List<SessionRow> = error("not used")
        override suspend fun selectRecentSessions(limit: Int): List<SessionRow> = error("not used")
        override suspend fun selectAllFidelityRows(): List<FidelityRow> = error("not used")
        override suspend fun sumDurationWhereFidelityEq(fidelity: String): Long = error("not used")
        override suspend fun sumDurationTemperedHand(): Long = error("not used")
        override suspend fun sumDurationNativeDsd(): Long = error("not used")
        override suspend fun sumDurationPulseDensity(): Long = error("not used")
        // Rite of the Shaped Bit, Gate 2-A: the DAO gained the modulated-DSD duration sum.
        override suspend fun sumDurationModulatedDsd(): Long = error("not used")
        override suspend fun countDistinctAudibleDays(): Int = error("not used")
        override suspend fun sumDurationDawnHours(): Long = error("not used")
        override suspend fun sumDurationWitchingHours(): Long = error("not used")
        override suspend fun countDistinctDeviceKey(): Int = error("not used")
        override suspend fun sumDurationHighResTruth(): Long = error("not used")
        override suspend fun countUiGesture(value: String): Int = error("not used")
        override suspend fun sumDurationTailored(): Long = error("not used")
        override suspend fun countConvolverWholeTracks(): Int = error("not used")
        override suspend fun countFaults(): Int = error("not used")
        override suspend fun maxLibraryScanTotal(): Long? = error("not used")
        override suspend fun firstTenTapsTs(): Long? = error("not used")
        override suspend fun topSongs(limit: Int): List<IdCountRow> = error("not used")
        override suspend fun recentlyPlayedSongIds(limit: Int): List<Long> = error("not used")
        override suspend fun topAlbums(limit: Int): List<AlbumRefrainRow> = error("not used")
        override suspend fun allAlbumGroups(): List<AlbumRefrainRow> = error("not used")
        override suspend fun albumGroupsPage(afterId: Long, limit: Int): List<AlbumRefrainRow> = error("not used")
        override suspend fun songFingerprintGroupsPage(afterFingerprint: String, limit: Int): List<SongFingerprintCountRow> = error("not used")
        override suspend fun songFingerprintRecencyCandidatesPage(afterFingerprint: String, limit: Int): List<SongFingerprintCandidateRow> = error("not used")
        override suspend fun wholeTrackCountsAllTimeUnionPage(afterId: Long, limit: Int): List<SongCountPair> = error("not used")
        override suspend fun wholeTrackCountsSinceUnionPage(sinceTs: Long, afterId: Long, limit: Int): List<SongCountPair> = error("not used")
        override suspend fun wholeTrackTimestampsPage(sinceTs: Long, afterId: Long, limit: Int): List<SongTimestampPageRow> = error("not used")
        override suspend fun sessionEventsForFateScanPage(sinceTs: Long, afterId: Long, limit: Int): List<FateScanPageRow> = error("not used")
        override suspend fun chunkSignatureSourcePage(sinceTs: Long, afterId: Long, limit: Int): List<SongHourPageRow> = error("not used")
        override suspend fun penitentSessionsPage(deviceKey: String, afterId: Long, limit: Int): List<ValueTimestampPageRow> = error("not used")
        override suspend fun allSongFingerprintGroups(): List<SongFingerprintCountRow> = error("not used")
        override suspend fun songFingerprintRecencyCandidates(): List<SongFingerprintCandidateRow> = error("not used")
        override suspend fun topArtists(limit: Int): List<StringCountRow> = error("not used")
        override suspend fun durationHistogramByAxis(axis: String): List<BucketDurationRow> = error("not used")
        override suspend fun countSessionStarts(): Int = error("not used")
        override suspend fun mostRecentDeviceNameFor(deviceKey: String): String? = error("not used")
        override suspend fun sumAllFidelityDurationMs(): Long = error("not used")
        override suspend fun countWholeTrackSessions(): Long = error("not used")
        override suspend fun latestLibraryScanIntValueForAxis(axis: String): Long? = error("not used")
        override suspend fun distinctDeviceKeys(): List<String> = error("not used")
        override suspend fun firstObservedTsForDeviceKey(deviceKey: String): Long? = error("not used")
        override suspend fun lastObservedTsForDeviceKey(deviceKey: String): Long? = error("not used")
        override suspend fun sumNativeDsdDurationForDeviceKey(deviceKey: String): Long = error("not used")
        override suspend fun sumModulatedDsdDurationForDeviceKey(deviceKey: String): Long = error("not used")
        override suspend fun sumDsdDurationForDeviceKey(deviceKey: String): Long = error("not used")
        override suspend fun sumHiResDurationForDeviceKey(deviceKey: String): Long = error("not used")
        override suspend fun bindCountForDeviceKey(deviceKey: String): Long = error("not used")
        override suspend fun firstEverBoundDeviceKey(): String? = error("not used")
        override suspend fun sumFidelityDurationForDeviceKey(deviceKey: String): Long = error("not used")
        override suspend fun sumBitPerfectDurationForDeviceKey(deviceKey: String): Long = error("not used")
        override suspend fun countFaultsForDeviceKey(deviceKey: String): Long = error("not used")
        override suspend fun codecHistogramForDeviceKey(deviceKey: String): List<BucketDurationRow> = error("not used")
        override suspend fun sumDurationTwilightHours(): Long = error("not used")
        override suspend fun peakSingleDayAudibleMs(): Long = error("not used")
        override suspend fun peakSingleSongPlays(): Long = error("not used")
        override suspend fun selectAllConferralKeysForAxis(axis: String): List<String> = error("not used")
        override suspend fun selectAllConferralsForAxis(axis: String): List<KeyTimestampRow> = error("not used")
        override suspend fun lastWholeTrackTsForSong(songId: Long): Long? = error("not used")
        override suspend fun wholeTrackTimestampsSince(sinceTs: Long): List<SongTimestampPair> = error("not used")
        override suspend fun sessionEventsForFateScan(sinceTs: Long): List<FateScanRow> = error("not used")
        override suspend fun chunkSignatureSourceSince(sinceTs: Long): List<SongHourPair> = error("not used")
        override suspend fun findOverlappingAxisRowVictims(): List<Long> = error("not used")
        override suspend fun deduplicateOverlappingAxisRows() = error("not used")
        override suspend fun sessionStartDisplayStampForSong(songId: Long): List<com.voxmachinaaudio.player.data.db.sanctum.SessionStartDisplayRow> = error("not used")
        // Rite of the Other Account — Gate A1 stubs
        override fun codexXxviiReadFlow(): Flow<Boolean> = error("not used")
        override fun hereticalCompletionsCount(): Flow<Long> = error("not used")
        override suspend fun distinctAudibleDayKeysDescUnion(): List<String> = error("not used")
        override suspend fun sumAllAudibleDurationMsUnion(): Long = error("not used")
        override suspend fun sumDurationDawnHoursUnion(): Long = error("not used")
        override suspend fun sumDurationWitchingHoursUnion(): Long = error("not used")
        override suspend fun sumDurationTwilightHoursUnion(): Long = error("not used")
        // Rite of the Reconciled Audible — Gate A stub (per-axis duration sum)
        override suspend fun sumDurationMsByAxis(axis: String): Long = error("not used")
        override suspend fun peakSingleDayAudibleMsUnion(): Long = error("not used")
        override suspend fun peakSingleSongPlaysUnion(): Long = error("not used")
        // Rite of the Other Account — Gate A1 P1-2 stubs (augury union queries)
        override suspend fun wholeTrackCountsAllTimeUnion(): List<SongCountPair> = error("not used")
        override suspend fun wholeTrackCountsSinceUnion(sinceTs: Long): List<SongCountPair> = error("not used")
        // Rite of the Other Account — Gate A2 stub (one-shot existence predicate)
        override suspend fun existsForAxisValue(axis: String, value: String): Boolean = error("not used")
        // Rite of the Faithful Annal — carried-fact Flow for the Auguries Vouchsafed gate
        override fun auguryUnlockedFlow(): Flow<Boolean> = error("not used")
        // Rite of the Reconciled Vigil — Gate A stub (wayward whole-track aggregate)
        override suspend fun countWaywardWholeTracksAllTime(): Long = error("not used")
        // Rite of the Reaching Hand — Gate 3 stub (reliquarium trace-completion sentinel Flow)
        override fun reliquariumUnlockedFlow(): Flow<Boolean> = error("not used")
        // Rite of the Reaching Hand — debug re-arm affordance stub (DEBUG-TEST-ONLY delete)
        override suspend fun debugDeleteReliquariumSentinel() = error("not used")
    }

    /** Build an isolated [RediscoveryPreferenceStore] backed by a unique temp file. */
    private fun makePreferenceStore(): RediscoveryPreferenceStore {
        val file = tmp.newFile("augury_prefs_${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(dispatcher)
        val dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { file.absolutePath.toPath() },
        )
        return RediscoveryPreferenceStore(dataStore)
    }

    /** Build an announcer with a fresh fake DAO and fresh preference store. */
    private fun makeAnnouncer(
        dao: FakeSanctumEventDao = FakeSanctumEventDao(),
        prefs: RediscoveryPreferenceStore = makePreferenceStore(),
    ): Triple<AuguryUnlockAnnouncer, FakeSanctumEventDao, RediscoveryPreferenceStore> {
        val announcer = AuguryUnlockAnnouncer(
            preferenceStore = prefs,
            sanctumEventDao = dao,
        )
        return Triple(announcer, dao, prefs)
    }

    // ── (a) precise path writes a row with intValue bit 0 set ──

    /**
     * **(a) Precise path** — [AuguryUnlockAnnouncer.checkAndAnnounce] inserts a
     * `sanctum_events` row with `axis='augury_unlock'` and `intValue & AUGURY_UNLOCK_PRECISE_BIT
     * == AUGURY_UNLOCK_PRECISE_BIT` on the first (false → true) transition.
     *
     * Also verifies the `value` field carries the passed slug, and that the preference
     * is set after the call.
     */
    @Test
    fun `checkAndAnnounce - precise path writes row with AUGURY_UNLOCK_PRECISE_BIT set`() =
        runTest(dispatcher) {
            val (announcer, dao, prefs) = makeAnnouncer()

            announcer.checkAndAnnounce(augurySlug = "chunk_vibe")

            // One row inserted
            assertEquals(1, dao.rows.size)
            val row = dao.rows.single()
            assertEquals("augury_unlock", row.axis)
            assertEquals("chunk_vibe", row.value)

            // Bit-discrimination assertion (d) — precise row
            val intValue = row.intValue!!
            assertTrue(
                "Precise row must have bit 0 set: intValue=$intValue, " +
                    "AUGURY_UNLOCK_PRECISE_BIT=$AUGURY_UNLOCK_PRECISE_BIT",
                intValue and AUGURY_UNLOCK_PRECISE_BIT == AUGURY_UNLOCK_PRECISE_BIT,
            )

            // Preference flipped to true
            assertTrue(prefs.auguryUnlockAnnounced.first())
        }

    /**
     * **(a) Precise path — default slug** — calling [AuguryUnlockAnnouncer.checkAndAnnounce]
     * without a slug uses the "unknown" default. Verifies the contract compiles and
     * the row is still written with the precise bit.
     */
    @Test
    fun `checkAndAnnounce - default slug writes precise row`() = runTest(dispatcher) {
        val (announcer, dao, _) = makeAnnouncer()
        announcer.checkAndAnnounce()

        assertEquals(1, dao.rows.size)
        val row = dao.rows.single()
        assertEquals("unknown", row.value)
        assertTrue(
            row.intValue!! and AUGURY_UNLOCK_PRECISE_BIT == AUGURY_UNLOCK_PRECISE_BIT,
        )
    }

    /**
     * **(a) No re-fire** — calling [AuguryUnlockAnnouncer.checkAndAnnounce] a second time
     * when the preference is already true is a no-op (no second row inserted).
     */
    @Test
    fun `checkAndAnnounce - already announced does not insert a second row`() =
        runTest(dispatcher) {
            val (announcer, dao, _) = makeAnnouncer()

            announcer.checkAndAnnounce(augurySlug = "chunk_vibe")
            announcer.checkAndAnnounce(augurySlug = "the_fated") // second call after flag set

            // Only one row ever inserted
            assertEquals(
                "Re-fire after already announced must not insert a second augury_unlock row",
                1,
                dao.rows.size,
            )
        }

    // ── (b) install-fixup writes approximate row on first-launch-after-bump ──

    /**
     * **(b) Install fixup** — [AuguryUnlockAnnouncer.maybeRunInstallFixup] writes ONE
     * approximate row (bit 0 clear) when `auguryUnlockAnnounced == true` AND no
     * `augury_unlock` row exists.
     *
     * Bit-discrimination assertion (d) — approximate row:
     *  `intValue!! and AUGURY_UNLOCK_PRECISE_BIT == 0L`
     */
    @Test
    fun `maybeRunInstallFixup - writes approximate row when augury was announced but no Sanctum row exists`() =
        runTest(dispatcher) {
            val dao = FakeSanctumEventDao()
            val prefs = makePreferenceStore()
            // Simulate device where augury was already announced pre-QF
            prefs.setAuguryUnlockAnnounced()

            val (announcer, _, _) = makeAnnouncer(dao = dao, prefs = prefs)
            announcer.maybeRunInstallFixup()

            assertEquals(1, dao.rows.size)
            val row = dao.rows.single()
            assertEquals("augury_unlock", row.axis)
            assertEquals("approximate", row.value)

            // Bit-discrimination assertion (d) — approximate row
            val intValue = row.intValue!!
            assertTrue(
                "Approximate row must have bit 0 CLEAR: intValue=$intValue",
                intValue and AUGURY_UNLOCK_PRECISE_BIT == 0L,
            )

            // Sentinel persisted
            assertTrue(prefs.auguryFixupCompleted.first())
        }

    // ── (c) install-fixup does not re-fire on subsequent launches ──

    /**
     * **(c) Fixup sentinel** — once [RediscoveryPreferenceStore.auguryFixupCompleted]
     * is true, subsequent calls to [AuguryUnlockAnnouncer.maybeRunInstallFixup] are
     * no-ops. No second row is inserted.
     */
    @Test
    fun `maybeRunInstallFixup - does not re-fire after sentinel is set`() =
        runTest(dispatcher) {
            val dao = FakeSanctumEventDao()
            val prefs = makePreferenceStore()
            prefs.setAuguryUnlockAnnounced()

            val (announcer, _, _) = makeAnnouncer(dao = dao, prefs = prefs)
            announcer.maybeRunInstallFixup() // first call — writes row + sentinel
            announcer.maybeRunInstallFixup() // second call — must be a no-op

            assertEquals(
                "Second maybeRunInstallFixup after sentinel is set must not insert a second row",
                1,
                dao.rows.size,
            )
        }

    /**
     * **(c) Fixup sentinel — augury never unlocked** — if `auguryUnlockAnnounced` is
     * false, no fixup row is written, but the sentinel is still persisted to skip
     * re-evaluation on future launches.
     */
    @Test
    fun `maybeRunInstallFixup - no row if augury never unlocked but sentinel is set`() =
        runTest(dispatcher) {
            val dao = FakeSanctumEventDao()
            val prefs = makePreferenceStore()
            // auguryUnlockAnnounced remains false (default)

            val (announcer, _, _) = makeAnnouncer(dao = dao, prefs = prefs)
            announcer.maybeRunInstallFixup()

            // No row — nothing to fix up
            assertTrue(
                "No augury_unlock row should be written when augury was never unlocked",
                dao.rows.isEmpty(),
            )
            // Sentinel persisted so we don't re-check on every launch
            assertTrue(prefs.auguryFixupCompleted.first())
        }

    /**
     * **(c) Fixup idempotent when precise row already exists** — if [checkAndAnnounce]
     * already ran (precise row present), the fixup must detect the existing row and
     * not write a second approximate row.
     */
    @Test
    fun `maybeRunInstallFixup - no duplicate row if precise row already written by checkAndAnnounce`() =
        runTest(dispatcher) {
            val dao = FakeSanctumEventDao()
            val prefs = makePreferenceStore()

            // Precise path fires first (normal unlock flow)
            val (announcer, _, _) = makeAnnouncer(dao = dao, prefs = prefs)
            announcer.checkAndAnnounce(augurySlug = "chunk_vibe")

            // Fixup then runs (e.g. the init block also fires on first-launch-after-QF-bump)
            announcer.maybeRunInstallFixup()

            // Still only one row — the precise row; no approximate added
            assertEquals(
                "Fixup must not insert a second row when a precise row already exists",
                1,
                dao.rows.size,
            )
            assertEquals(AUGURY_UNLOCK_PRECISE_BIT, dao.rows.single().intValue)
        }

    // ── (d) explicit bit-discrimination constant contract ──

    /**
     * **(d) Constant value** — `AUGURY_UNLOCK_PRECISE_BIT` must be `1L` per the rite doc.
     * This is a compile-time-readable invariant, but the explicit assertion gives a
     * meaningful failure message if the constant is ever changed without updating the
     * KDoc collision warning.
     */
    @Test
    fun `AUGURY_UNLOCK_PRECISE_BIT constant is 1L`() {
        assertEquals(
            "AUGURY_UNLOCK_PRECISE_BIT must be 1L per Rite of the Quiet Forge G4 KDoc; " +
                "if changed, update collision-warning KDoc and any SQL literals",
            1L,
            AUGURY_UNLOCK_PRECISE_BIT,
        )
    }

    /**
     * **(d) Read-time discrimination — precise row** — concrete bit-AND asserts that
     * a precise row's intValue satisfies the discrimination predicate.
     * `assertTrue(precise_row.intValue!! and AUGURY_UNLOCK_PRECISE_BIT == AUGURY_UNLOCK_PRECISE_BIT)`
     */
    @Test
    fun `read-time discrimination - precise row satisfies bit-AND check`() =
        runTest(dispatcher) {
            val dao = FakeSanctumEventDao()
            val prefs = makePreferenceStore()
            val (announcer, _, _) = makeAnnouncer(dao = dao, prefs = prefs)
            announcer.checkAndAnnounce(augurySlug = "chunk_vibe")

            val preciseRow = dao.rows.single { it.axis == "augury_unlock" }
            assertTrue(
                "precise_row.intValue!! and AUGURY_UNLOCK_PRECISE_BIT must == AUGURY_UNLOCK_PRECISE_BIT",
                preciseRow.intValue!! and AUGURY_UNLOCK_PRECISE_BIT == AUGURY_UNLOCK_PRECISE_BIT,
            )
        }

    /**
     * **(d) Read-time discrimination — approximate row** — concrete bit-AND asserts that
     * an approximate (fixup) row's intValue satisfies the discrimination predicate.
     * `assertTrue(approx_row.intValue!! and AUGURY_UNLOCK_PRECISE_BIT == 0L)`
     */
    @Test
    fun `read-time discrimination - approximate row satisfies bit-AND check`() =
        runTest(dispatcher) {
            val dao = FakeSanctumEventDao()
            val prefs = makePreferenceStore()
            prefs.setAuguryUnlockAnnounced()

            val (announcer, _, _) = makeAnnouncer(dao = dao, prefs = prefs)
            announcer.maybeRunInstallFixup()

            val approxRow = dao.rows.single { it.axis == "augury_unlock" }
            assertTrue(
                "approx_row.intValue!! and AUGURY_UNLOCK_PRECISE_BIT must == 0L",
                approxRow.intValue!! and AUGURY_UNLOCK_PRECISE_BIT == 0L,
            )
        }

    /**
     * **(d) Bilateral discrimination** — exercises both rows in the same test to
     * confirm the two paths produce discriminable intValue states. Uses a fresh DAO
     * seeded with one precise row and one approximate row (simulating what the DB
     * would hold after a hypothetical dual-path scenario, though in production only
     * one row is ever written per device).
     */
    @Test
    fun `read-time discrimination - precise and approximate rows are mutually distinguishable`() {
        // Construct the two rows manually — mirrors what checkAndAnnounce and
        // maybeRunInstallFixup produce.
        val preciseRow = SanctumEventEntity(
            startTs = 1_000L,
            endTs = 1_000L,
            dayKey = "2026-06-05",
            axis = "augury_unlock",
            value = "chunk_vibe",
            intValue = AUGURY_UNLOCK_PRECISE_BIT,
            localHour = 10,
        )
        val approxRow = SanctumEventEntity(
            startTs = 2_000L,
            endTs = 2_000L,
            dayKey = "2026-06-05",
            axis = "augury_unlock",
            value = "approximate",
            intValue = 0L,
            localHour = 10,
        )

        // Precise row — bit set
        assertTrue(
            "precise_row.intValue!! and AUGURY_UNLOCK_PRECISE_BIT == AUGURY_UNLOCK_PRECISE_BIT",
            preciseRow.intValue!! and AUGURY_UNLOCK_PRECISE_BIT == AUGURY_UNLOCK_PRECISE_BIT,
        )
        // Approximate row — bit clear
        assertTrue(
            "approx_row.intValue!! and AUGURY_UNLOCK_PRECISE_BIT == 0L",
            approxRow.intValue!! and AUGURY_UNLOCK_PRECISE_BIT == 0L,
        )
    }
}
