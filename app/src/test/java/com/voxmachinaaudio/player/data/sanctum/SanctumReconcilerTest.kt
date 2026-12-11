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

import com.voxmachinaaudio.player.data.db.LogicalSongDao
import com.voxmachinaaudio.player.data.db.LogicalSongEntity
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.SongForGrouping
import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity
import com.voxmachinaaudio.player.data.db.SongSplitOverrideEntity
import com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumLossLedgerDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumLossLedgerEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumReconcilerMemoDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumReconcilerMemoEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumSongWitnessDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumSongWitnessEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Quiet Forge — Gate 3.
 *
 * Unit tests for [SanctumReconciler]. All assertions run against fake
 * in-memory DAO implementations and a controllable [MutableStateFlow].
 * No Room; no real [com.voxmachinaaudio.player.data.LibrarySyncManager].
 *
 * **Per [[feedback-no-async-integration-tests-for-diagnostic-ui]]:** tests
 * (a)–(d) invoke [SanctumReconciler.runReconcile] directly (a suspending
 * function, driven via `runBlocking`) rather than exercising the full
 * `start()` → `scanGeneration.collect` path. Test (e) covers the `.drop(1)`
 * subscription discipline using `runTest` + [UnconfinedTestDispatcher].
 *
 * Coverage map:
 *  - (a) Fingerprint disappears → memo row inserted.
 *  - (b) Fingerprint stays missing across N scans → consecutiveMissingScans increments N times.
 *  - (c) Fingerprint reappears → memo row deleted.
 *  - (d) Fingerprint disappears, reappears, disappears again → counter resets (NOT cumulative).
 *  - (e) scanGeneration observation triggers reconciler exactly once per increment AND does
 *        NOT fire on subscription (regression guard against missing `.drop(1)`).
 *  - (f)–(k) Rite of the Memento Mori (Gate 1) graduation: predicate arms (f/g),
 *        both-met graduation + memo clear (h), Open-Hand nulls (h′), already-graduated
 *        exclusion (i), transaction-seam use (j), monotonic re-loss (k).
 *  - (l) Orphaned-memo sweep — a memo outliving its witness row across a restore is
 *        deleted, not leaked (Logis P1 remediation).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SanctumReconcilerTest {

    // ── Fake DAO implementations ────────────────────────────────────────────

    private class FakeSongWitnessDao : SanctumSongWitnessDao {

        val rows: MutableMap<String, SanctumSongWitnessEntity> = mutableMapOf()

        /**
         * Seed bare fingerprints — title defaults to the fingerprint string,
         * artist null. Sufficient for the memo-counter tests (a)–(e), which never
         * read title/artist. Graduation tests use [seedRow] for real title/artist.
         */
        fun seed(vararg fps: String) {
            fps.forEach { fp ->
                rows[fp] = SanctumSongWitnessEntity(
                    fingerprint = fp,
                    title = fp,
                    artist = null,
                    lastWitnessTs = 0L,
                    lastWitnessedSongId = 0L,
                )
            }
        }

        fun seedRow(row: SanctumSongWitnessEntity) {
            rows[row.fingerprint] = row
        }

        override suspend fun upsertByFingerprint(row: SanctumSongWitnessEntity) {
            rows[row.fingerprint] = row
        }

        override suspend fun getByFingerprint(fp: String): SanctumSongWitnessEntity? = rows[fp]

        override suspend fun getByLastWitnessedSongId(songId: Long): SanctumSongWitnessEntity? =
            rows.values.filter { it.lastWitnessedSongId == songId }.maxByOrNull { it.lastWitnessTs }

        override suspend fun fingerprintsPage(afterFingerprint: String, limit: Int): List<String> = emptyList()
        override suspend fun rowsPage(afterFingerprint: String, limit: Int): List<SanctumSongWitnessEntity> = emptyList()
        override suspend fun selectAllFingerprints(): List<String> = rows.keys.toList()

        override suspend fun selectAll(): List<SanctumSongWitnessEntity> = rows.values.toList()

        override suspend fun deleteAll() {
            rows.clear()
        }

        override suspend fun insertAll(rows: List<SanctumSongWitnessEntity>) {
            rows.forEach { this.rows[it.fingerprint] = it }
        }
    }

    /**
     * Fake loss ledger. [insert] honors the production `OnConflictStrategy.IGNORE`
     * semantics — a fingerprint already present keeps its ORIGINAL row (monotonic;
     * earliest wins).
     */
    private class FakeLossLedgerDao : SanctumLossLedgerDao {
        val rows: MutableMap<String, SanctumLossLedgerEntity> = mutableMapOf()

        override suspend fun insert(row: SanctumLossLedgerEntity) {
            if (row.fingerprint !in rows) rows[row.fingerprint] = row
        }

        override suspend fun selectAllFingerprints(): List<String> = rows.keys.toList()

        override suspend fun selectAll(): List<SanctumLossLedgerEntity> =
            rows.values.sortedBy { it.detectedTs }

        override suspend fun insertAll(rows: List<SanctumLossLedgerEntity>) {
            // IGNORE-on-conflict: an already-present fingerprint keeps its original row.
            rows.forEach { if (it.fingerprint !in this.rows) this.rows[it.fingerprint] = it }
        }

        // Gate 2/3 reactive reads — unused by the reconciler; static snapshots suffice.
        override fun observeAll(): kotlinx.coroutines.flow.Flow<List<SanctumLossLedgerEntity>> =
            kotlinx.coroutines.flow.flowOf(rows.values.sortedBy { it.detectedTs })

        override fun firstLossGraduatedFlow(): kotlinx.coroutines.flow.Flow<Boolean> =
            kotlinx.coroutines.flow.flowOf(rows.isNotEmpty())
    }

    private class FakeMemoDao : SanctumReconcilerMemoDao {
        val rows: MutableMap<String, SanctumReconcilerMemoEntity> = mutableMapOf()

        override suspend fun getByFingerprint(fp: String): SanctumReconcilerMemoEntity? =
            rows[fp]

        override suspend fun insert(row: SanctumReconcilerMemoEntity) {
            require(row.fingerprint !in rows) {
                "FakeMemoDao: duplicate insert for '${row.fingerprint}' — reconciler logic error"
            }
            rows[row.fingerprint] = row
        }

        override suspend fun update(row: SanctumReconcilerMemoEntity) {
            rows[row.fingerprint] = row
        }

        override suspend fun deleteByFingerprint(fp: String) {
            rows.remove(fp)
        }

        override suspend fun selectAllFingerprints(): List<String> = rows.keys.toList()
    }

    private class FakeLogicalSongDao(
        private var currentFps: MutableSet<String> = mutableSetOf(),
    ) : LogicalSongDao {

        fun setCurrent(vararg fps: String) {
            currentFps = fps.toMutableSet()
        }

        override suspend fun fingerprintsPage(afterFingerprint: String, limit: Int): List<String> = emptyList()
        override suspend fun membershipsPage(afterId: Long, limit: Int): List<SongLogicalMembershipEntity> = emptyList()
        override suspend fun selectAllFingerprints(): List<String> = currentFps.toList()

        override suspend fun fingerprintForLogicalSongId(logicalSongId: Long): String? = null

        // ── Stubs for unused LogicalSongDao surface ──────────────────────────

        override fun allMembershipsFlow() = flowOf(emptyList<SongLogicalMembershipEntity>())
        override fun membershipCountFlow() = flowOf(0)
        override fun allUserDedupOverridesFlow() = flowOf(emptyList<UserDedupOverrideEntity>())
        override fun allSplitOverridesFlow() = flowOf(emptyList<SongSplitOverrideEntity>())
        override fun pendingSplitsCountFlow() = flowOf(0)
        override suspend fun membershipForSong(songId: Long): SongLogicalMembershipEntity? = null
        override suspend fun orphanLogicalSongs(): List<LogicalSongEntity> = emptyList()
        override suspend fun allSplitOverrides(): List<SongSplitOverrideEntity> = emptyList()
        override suspend fun allUserDedupOverrides(): List<UserDedupOverrideEntity> = emptyList()
        override suspend fun userDedupOverride(fingerprint: String): UserDedupOverrideEntity? = null
        override suspend fun insertSplitOverride(entity: SongSplitOverrideEntity) {}
        override suspend fun insertUserDedupOverride(entity: UserDedupOverrideEntity) {}
        override suspend fun insertLogicalSong(entity: LogicalSongEntity): Long = 0L
        override suspend fun insertMembership(entity: SongLogicalMembershipEntity) {}
        override suspend fun deleteAllMemberships() {}
        override suspend fun deleteAllLogicalSongs() {}
        override suspend fun deleteAllUserDedupOverrides() {}
        override suspend fun deleteSplitOverride(songId: Long) {}
        override suspend fun deleteAllSplitOverrides() {}
        override suspend fun allSongsForGrouping(): List<SongForGrouping> = emptyList()
        override suspend fun rebuildMemberships(onProgress: ((Int, Int) -> Unit)?) {}
    }

    // ── Test fixture builder ─────────────────────────────────────────────────

    private data class Fixture(
        val reconciler: SanctumReconciler,
        val witnessDao: FakeSongWitnessDao,
        val memoDao: FakeMemoDao,
        val logicalDao: FakeLogicalSongDao,
        val ledgerDao: FakeLossLedgerDao,
        val scanFlow: MutableStateFlow<Long>,
    )

    private fun fixture(
        witnessedFps: Set<String> = emptySet(),
        currentFps: Set<String> = emptySet(),
        memoSeed: Map<String, SanctumReconcilerMemoEntity> = emptyMap(),
        ledgerSeed: Set<String> = emptySet(),
        witnessRows: List<SanctumSongWitnessEntity> = emptyList(),
        firstHeldTs: Long? = null,
        clock: () -> Long = { 1_000L },
    ): Fixture {
        val witnessDao = FakeSongWitnessDao().also { d ->
            witnessedFps.forEach { d.seed(it) }
            witnessRows.forEach { d.seedRow(it) }
        }
        val memoDao = FakeMemoDao().also { d -> memoSeed.forEach { (fp, e) -> d.rows[fp] = e } }
        val logicalDao = FakeLogicalSongDao(currentFps.toMutableSet())
        val ledgerDao = FakeLossLedgerDao().also { d ->
            ledgerSeed.forEach { fp ->
                d.rows[fp] = SanctumLossLedgerEntity(fp, fp, null, null, 0L)
            }
        }
        val scanFlow = MutableStateFlow(0L)

        val reconciler = SanctumReconciler(
            scanGeneration = scanFlow,
            songWitnessDao = witnessDao,
            reconcilerMemoDao = memoDao,
            logicalSongDao = logicalDao,
            lossLedgerDao = ledgerDao,
            // Pass-through: the memo-counter tests (a)–(e) do not exercise
            // graduation atomicity; the graduation tests that care construct the
            // reconciler directly with a counting wrapper.
            graduationTransaction = { block -> block() },
            firstHeldTsResolver = { firstHeldTs },
            clock = clock,
        )
        return Fixture(reconciler, witnessDao, memoDao, logicalDao, ledgerDao, scanFlow)
    }

    // ── Tests (a)–(d) — direct runReconcile() via runBlocking ───────────────

    /**
     * (a) A fingerprint that has been witnessed but is absent from the current
     * library must produce a new memo row on the first reconcile pass, with
     * `consecutiveMissingScans = 1` and `firstMissingTs = lastScanTs = now`.
     */
    @Test
    fun `(a) witnessed fingerprint absent from library inserts memo row`() = runBlocking {
        val f = fixture(
            witnessedFps = setOf("fp_alpha"),
            currentFps = emptySet(),
            clock = { 5_000L },
        )

        f.reconciler.runReconcile()

        val row = f.memoDao.rows["fp_alpha"]
        assertNotNull("Memo row must exist for the missing fingerprint", row)
        assertEquals("fp_alpha", row!!.fingerprint)
        assertEquals(1L, row.consecutiveMissingScans)
        assertEquals(5_000L, row.firstMissingTs)
        assertEquals(5_000L, row.lastScanTs)
    }

    /**
     * (b) A fingerprint absent across N consecutive reconcile passes must
     * accumulate `consecutiveMissingScans = N`, with `firstMissingTs`
     * preserved from the first pass and `lastScanTs` updated per pass.
     */
    @Test
    fun `(b) fingerprint absent across N scans increments consecutiveMissingScans to N`() =
        runBlocking {
            var tick = 0L
            val f = fixture(
                witnessedFps = setOf("fp_beta"),
                currentFps = emptySet(),
                clock = { tick },
            )

            repeat(5) { i ->
                tick = (i + 1) * 1_000L
                f.reconciler.runReconcile()
            }

            val row = f.memoDao.rows["fp_beta"]
            assertNotNull(row)
            assertEquals(
                "consecutiveMissingScans must equal the number of reconcile passes",
                5L,
                row!!.consecutiveMissingScans,
            )
            assertEquals(
                "firstMissingTs must remain at the first-pass timestamp",
                1_000L,
                row.firstMissingTs,
            )
            assertEquals(
                "lastScanTs must reflect the most recent pass",
                5_000L,
                row.lastScanTs,
            )
        }

    /**
     * (c) A fingerprint that reappears in the current library must have its
     * memo row deleted on the next reconcile pass.
     */
    @Test
    fun `(c) fingerprint reappears in library deletes memo row`() = runBlocking {
        val existingMemo = SanctumReconcilerMemoEntity(
            fingerprint = "fp_gamma",
            firstMissingTs = 1_000L,
            consecutiveMissingScans = 3L,
            lastScanTs = 3_000L,
        )
        val f = fixture(
            witnessedFps = setOf("fp_gamma"),
            currentFps = setOf("fp_gamma"),   // reappeared — now present
            memoSeed = mapOf("fp_gamma" to existingMemo),
        )

        f.reconciler.runReconcile()

        assertNull(
            "Memo row must be deleted when the fingerprint reappears in the library",
            f.memoDao.rows["fp_gamma"],
        )
    }

    /**
     * (d) Fingerprint disappears → reappears → disappears again.
     * The counter must reset to 1 on the second disappearance — NOT be
     * cumulative across the appearance gap (the memo row was deleted on
     * reappearance; the subsequent disappearance is a fresh first-absence).
     */
    @Test
    fun `(d) counter resets after fingerprint reappears then disappears again`() = runBlocking {
        var tick = 0L
        val logicalDao = FakeLogicalSongDao()
        val witnessDao = FakeSongWitnessDao().also { it.seed("fp_delta") }
        val memoDao = FakeMemoDao()
        val ledgerDao = FakeLossLedgerDao()
        val scanFlow = MutableStateFlow(0L)

        val reconciler = SanctumReconciler(
            scanGeneration = scanFlow,
            songWitnessDao = witnessDao,
            reconcilerMemoDao = memoDao,
            logicalSongDao = logicalDao,
            lossLedgerDao = ledgerDao,
            graduationTransaction = { block -> block() },
            clock = { tick },
        )

        // Phase 1: missing for 3 passes
        logicalDao.setCurrent()           // absent
        repeat(3) { i ->
            tick = (i + 1) * 1_000L
            reconciler.runReconcile()
        }
        assertEquals(3L, memoDao.rows["fp_delta"]!!.consecutiveMissingScans)

        // Phase 2: reappears — memo row deleted
        tick = 4_000L
        logicalDao.setCurrent("fp_delta") // present again
        reconciler.runReconcile()
        assertNull("Memo row must be deleted on reappearance", memoDao.rows["fp_delta"])

        // Phase 3: disappears again — fresh counter, NOT continued from 3
        tick = 5_000L
        logicalDao.setCurrent()           // absent again
        reconciler.runReconcile()

        val row = memoDao.rows["fp_delta"]
        assertNotNull("Memo row must be re-inserted after second disappearance", row)
        assertEquals(
            "Counter must reset to 1 — NOT cumulative across the appearance gap",
            1L,
            row!!.consecutiveMissingScans,
        )
        assertEquals(
            "firstMissingTs must reflect the second disappearance timestamp",
            5_000L,
            row.firstMissingTs,
        )
    }

    // ── Test (e) — .drop(1) subscription discipline ─────────────────────────

    /**
     * (e) `scanGeneration` observation fires exactly once per increment AND
     * does NOT fire on subscription (regression guard against missing `.drop(1)`).
     *
     * Uses [runTest] + [UnconfinedTestDispatcher] to advance coroutine
     * machinery deterministically. Subclasses [SanctumReconciler] with an
     * overriding `runReconcile` that counts invocations; the real reconcile
     * algorithm is not exercised here (that is covered by tests (a)–(d)).
     */
    @Test
    fun `(e) scanGeneration does not fire on subscription and fires once per increment`() =
        runTest(UnconfinedTestDispatcher()) {
            val scanFlow = MutableStateFlow(0L)
            var reconcileCallCount = 0

            val reconciler = object : SanctumReconciler(
                scanGeneration = scanFlow,
                songWitnessDao = FakeSongWitnessDao(),
                reconcilerMemoDao = FakeMemoDao(),
                logicalSongDao = FakeLogicalSongDao(),
                lossLedgerDao = FakeLossLedgerDao(),
                graduationTransaction = { block -> block() },
                // `backgroundScope` is the designated runTest scope for coroutines that
                // run indefinitely (e.g., infinite Flow collectors). Unlike `this` (the
                // TestScope), backgroundScope coroutines are automatically cancelled when
                // the test body completes — avoiding UncompletedCoroutinesError.
                reconcilerScope = backgroundScope,
            ) {
                override suspend fun runReconcile() {
                    reconcileCallCount++
                }
            }

            reconciler.start()
            advanceUntilIdle()

            assertEquals(
                "Subscription alone must NOT trigger runReconcile (.drop(1) regression guard)",
                0,
                reconcileCallCount,
            )

            scanFlow.value = 1L
            advanceUntilIdle()

            assertEquals(
                "First scanGeneration increment must trigger exactly one runReconcile call",
                1,
                reconcileCallCount,
            )

            scanFlow.value = 2L
            advanceUntilIdle()

            assertEquals(
                "Second scanGeneration increment must trigger exactly one additional call",
                2,
                reconcileCallCount,
            )
        }

    // ── Rite of the Memento Mori (Gate 1) — graduation predicate ─────────────

    private val thirtyDaysMs: Long = SanctumReconciler.LOSS_GRADUATION_MIN_ELAPSED_MS

    private fun memo(
        fp: String,
        firstMissingTs: Long,
        consecutiveMissingScans: Long,
        lastScanTs: Long = firstMissingTs,
    ) = SanctumReconcilerMemoEntity(fp, firstMissingTs, consecutiveMissingScans, lastScanTs)

    /**
     * (f) The scan-count arm alone is insufficient. A fingerprint absent long
     * enough (elapsed ≥ 30d) but for FEWER than N consecutive scans must NOT
     * graduate — the memo simply increments.
     */
    @Test
    fun `(f) elapsed met but scans below N does not graduate`() = runBlocking {
        val f = fixture(
            witnessedFps = setOf("fp_f"),
            currentFps = emptySet(),
            memoSeed = mapOf("fp_f" to memo("fp_f", firstMissingTs = 0L, consecutiveMissingScans = 1L)),
            clock = { thirtyDaysMs + 5_000L },   // well past 30 days
        )

        f.reconciler.runReconcile()

        assertTrue(
            "No loss must graduate while consecutiveMissingScans < N (=3)",
            f.ledgerDao.rows.isEmpty(),
        )
        assertEquals(
            "Memo counter must have incremented to 2 (still below the N threshold)",
            2L,
            f.memoDao.rows["fp_f"]!!.consecutiveMissingScans,
        )
    }

    /**
     * (g) The elapsed arm alone is insufficient. A fingerprint absent for ≥ N
     * scans but for LESS than 30 days must NOT graduate.
     */
    @Test
    fun `(g) scans met but elapsed below M does not graduate`() = runBlocking {
        val f = fixture(
            witnessedFps = setOf("fp_g"),
            currentFps = emptySet(),
            memoSeed = mapOf("fp_g" to memo("fp_g", firstMissingTs = 0L, consecutiveMissingScans = 2L)),
            clock = { 1_000L },   // 1 second elapsed — far below 30 days
        )

        f.reconciler.runReconcile()

        assertTrue(
            "No loss must graduate while elapsed < 30 days",
            f.ledgerDao.rows.isEmpty(),
        )
        assertEquals(
            "Memo counter must have incremented to 3 (elapsed still below the M threshold)",
            3L,
            f.memoDao.rows["fp_g"]!!.consecutiveMissingScans,
        )
    }

    /**
     * (h) Both arms met → the loss graduates: a ledger row is written with
     * title/artist joined from the witness row, firstHeldTs from the resolver,
     * and detectedTs = now; the memo row is cleared.
     */
    @Test
    fun `(h) scans and elapsed both met graduates the loss and clears the memo`() = runBlocking {
        val witnessRow = SanctumSongWitnessEntity(
            fingerprint = "fp_h",
            title = "Real Title",
            artist = "Real Artist",
            lastWitnessTs = 500L,
            lastWitnessedSongId = 42L,
        )
        val f = fixture(
            currentFps = emptySet(),
            memoSeed = mapOf("fp_h" to memo("fp_h", firstMissingTs = 0L, consecutiveMissingScans = 2L)),
            witnessRows = listOf(witnessRow),
            firstHeldTs = 12_345L,
            clock = { thirtyDaysMs },   // exactly the threshold — elapsed == 30 days
        )

        f.reconciler.runReconcile()

        val row = f.ledgerDao.rows["fp_h"]
        assertNotNull("A ledger row must be written when both predicate arms are met", row)
        assertEquals("Real Title", row!!.title)
        assertEquals("Real Artist", row.artist)
        assertEquals("firstHeldTs must come from the resolver", 12_345L, row.firstHeldTs)
        assertEquals("detectedTs must be the graduation instant (now)", thirtyDaysMs, row.detectedTs)
        assertNull(
            "The memo row must be cleared on graduation",
            f.memoDao.rows["fp_h"],
        )
    }

    /**
     * (h′) Open Hand: when artist/firstHeld are unavailable, the ledger row carries
     * nulls rather than fabricated values, and the loss still graduates.
     */
    @Test
    fun `(h prime) graduation honors Open Hand nulls for artist and firstHeld`() = runBlocking {
        val witnessRow = SanctumSongWitnessEntity(
            fingerprint = "fp_hp",
            title = "Untitled Grief",
            artist = null,
            lastWitnessTs = 0L,
            lastWitnessedSongId = 7L,
        )
        val f = fixture(
            memoSeed = mapOf("fp_hp" to memo("fp_hp", firstMissingTs = 0L, consecutiveMissingScans = 3L)),
            witnessRows = listOf(witnessRow),
            firstHeldTs = null,   // resolver has no first-held row
            clock = { thirtyDaysMs + 1L },
        )

        f.reconciler.runReconcile()

        val row = f.ledgerDao.rows["fp_hp"]
        assertNotNull(row)
        assertEquals("Untitled Grief", row!!.title)
        assertNull("artist stays null — no synthesis", row.artist)
        assertNull("firstHeldTs stays null — no synthesis", row.firstHeldTs)
    }

    /**
     * (i) An already-graduated fingerprint is excluded from the missing-watch set:
     * no new memo accrues for it, and no second ledger row is written — the ledger
     * is monotonic (one continuous absence → one row).
     */
    @Test
    fun `(i) already-graduated fingerprint is not re-watched`() = runBlocking {
        val f = fixture(
            witnessedFps = setOf("fp_i"),
            currentFps = emptySet(),
            ledgerSeed = setOf("fp_i"),
            clock = { thirtyDaysMs + 10_000L },
        )

        f.reconciler.runReconcile()

        assertNull(
            "No memo must accrue for a fingerprint already in the loss ledger",
            f.memoDao.rows["fp_i"],
        )
        assertEquals(
            "The ledger must still hold exactly the one pre-existing row (no duplicate)",
            1,
            f.ledgerDao.rows.size,
        )
    }

    /**
     * (j) The graduation write-pair runs INSIDE the injected transaction — a
     * regression guard that the atomic seam is used, not bypassed (preflight §ι).
     * Constructs the reconciler directly with a counting transaction wrapper.
     */
    @Test
    fun `(j) graduation write-pair runs inside the transaction seam`() = runBlocking {
        val witnessDao = FakeSongWitnessDao().also {
            it.seedRow(
                SanctumSongWitnessEntity("fp_j", "T", "A", lastWitnessTs = 0L, lastWitnessedSongId = 1L),
            )
        }
        val memoDao = FakeMemoDao().also {
            it.rows["fp_j"] = memo("fp_j", firstMissingTs = 0L, consecutiveMissingScans = 3L)
        }
        val ledgerDao = FakeLossLedgerDao()
        var txInvocations = 0
        var rowInsertedBeforeTxReturned = false

        val reconciler = SanctumReconciler(
            scanGeneration = MutableStateFlow(0L),
            songWitnessDao = witnessDao,
            reconcilerMemoDao = memoDao,
            logicalSongDao = FakeLogicalSongDao(),
            lossLedgerDao = ledgerDao,
            graduationTransaction = { block ->
                txInvocations++
                block()
                // Both effects must be visible by the time the transaction body returns.
                rowInsertedBeforeTxReturned =
                    ledgerDao.rows.containsKey("fp_j") && !memoDao.rows.containsKey("fp_j")
            },
            firstHeldTsResolver = { null },
            clock = { thirtyDaysMs + 1L },
        )

        reconciler.runReconcile()

        assertEquals("Graduation must invoke the transaction seam exactly once", 1, txInvocations)
        assertTrue(
            "Both the ledger insert and the memo clear must complete within the transaction body",
            rowInsertedBeforeTxReturned,
        )
    }

    /**
     * (k) Doctrine — "what came back is no longer the same thing." After a loss
     * graduates, a re-added-then-lost-again song does NOT write a second row: the
     * graduated fingerprint stays excluded from the watch set across the
     * reappearance and the second disappearance.
     */
    @Test
    fun `(k) re-loss after graduation does not write a second ledger row`() = runBlocking {
        var tick = thirtyDaysMs
        val witnessDao = FakeSongWitnessDao().also {
            it.seedRow(
                SanctumSongWitnessEntity("fp_k", "T", "A", lastWitnessTs = 0L, lastWitnessedSongId = 1L),
            )
        }
        val memoDao = FakeMemoDao().also {
            it.rows["fp_k"] = memo("fp_k", firstMissingTs = 0L, consecutiveMissingScans = 3L)
        }
        val ledgerDao = FakeLossLedgerDao()
        val logicalDao = FakeLogicalSongDao()

        val reconciler = SanctumReconciler(
            scanGeneration = MutableStateFlow(0L),
            songWitnessDao = witnessDao,
            reconcilerMemoDao = memoDao,
            logicalSongDao = logicalDao,
            lossLedgerDao = ledgerDao,
            graduationTransaction = { block -> block() },
            firstHeldTsResolver = { null },
            clock = { tick },
        )

        // Phase 1: absent → graduates.
        logicalDao.setCurrent()
        reconciler.runReconcile()
        assertEquals("One loss recorded", 1, ledgerDao.rows.size)
        val detectedTs = ledgerDao.rows["fp_k"]!!.detectedTs

        // Phase 2: the song is re-added (reappears in the library).
        tick = thirtyDaysMs + 1_000L
        logicalDao.setCurrent("fp_k")
        reconciler.runReconcile()
        assertNull("No memo while present", memoDao.rows["fp_k"])

        // Phase 3: lost again, long enough to satisfy the window afresh.
        tick = thirtyDaysMs * 3
        logicalDao.setCurrent()
        repeat(4) { reconciler.runReconcile() }

        assertEquals(
            "A re-loss must NOT append a second row — the ledger is monotonic",
            1,
            ledgerDao.rows.size,
        )
        assertEquals(
            "The original loss row must be untouched (earliest detectedTs preserved)",
            detectedTs,
            ledgerDao.rows["fp_k"]!!.detectedTs,
        )
        assertNull(
            "A graduated-then-reappeared-then-lost fingerprint must not re-accrue a memo",
            memoDao.rows["fp_k"],
        )
    }

    /**
     * (l) Orphaned-memo sweep (Logis P1 remediation). A memo row can outlive its
     * witness row when `SanctumArchiveIo.commitRestore` wholesale-replaces the
     * witness table on an older-`.vox-annal` restore, leaving a fingerprint in
     * neither the witnessed set nor the current library. Such a memo can never
     * graduate (no witness row to name the loss); the reconcile pass must delete it
     * rather than leak an inert counter row forever. A memo still backed by a
     * witness row (a live loss-watch) must be untouched by the sweep.
     */
    @Test
    fun `(l) orphaned memo with no witness and not current is swept`() = runBlocking {
        val liveMemo = memo("fp_live", firstMissingTs = 0L, consecutiveMissingScans = 1L)
        val orphanMemo = memo("fp_orphan", firstMissingTs = 0L, consecutiveMissingScans = 2L)
        val f = fixture(
            witnessedFps = setOf("fp_live"),   // fp_orphan is NOT witnessed (witness table replaced)
            currentFps = emptySet(),           // neither is currently present
            memoSeed = mapOf("fp_live" to liveMemo, "fp_orphan" to orphanMemo),
            clock = { 1_000L },                // far below the 30-day window: no graduation
        )

        f.reconciler.runReconcile()

        assertNull(
            "An orphaned memo (fingerprint neither witnessed nor current) must be swept",
            f.memoDao.rows["fp_orphan"],
        )
        assertNotNull(
            "A memo still backed by a witness row (live loss-watch) must survive the sweep",
            f.memoDao.rows["fp_live"],
        )
        assertTrue(
            "The sweep must not fabricate a ledger row for the orphan",
            f.ledgerDao.rows.isEmpty(),
        )
    }
}
