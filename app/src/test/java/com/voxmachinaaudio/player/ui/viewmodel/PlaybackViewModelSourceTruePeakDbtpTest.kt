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

import com.voxmachinaaudio.player.data.loudness.AnchorCandidateRow
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.TempoRow
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * VM-boundary tests for [PlaybackViewModel.sourceTruePeakDbtp] — Tuning Studio Gate G1b
 * fix-pass (Logis P1). `StudioHonestyReadoutTest` already proves the pure
 * `null → "—"` formatting glue in [com.voxmachinaaudio.player.ui.screens.studio.formatEstimatedTruePeak];
 * nothing previously proved the layer BELOW it — the DAO-glue read this ViewModel method
 * performs — actually returns `null` (never throws, never fabricates) on every one of its
 * documented null paths: id<=0, DAO unbound, no-row lookup, and a DAO-thrown exception.
 *
 * Uses the new [PlaybackViewModel.bindLoudnessMeasurementDaoForTest] seam (mirrors
 * [PlaybackViewModel.bindSongDaoForTest]'s shape — [PlaybackViewModelAlbumChartaTest]'s own
 * `CountingSongDao` precedent, applied here to [LoudnessMeasurementDao]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelSourceTruePeakDbtpTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `id less than or equal to zero returns null WITHOUT invoking the DAO`() = runTest {
        val dao = CountingLoudnessMeasurementDao()
        val vm = PlaybackViewModel()
        vm.bindLoudnessMeasurementDaoForTest(dao)

        assertNull(vm.sourceTruePeakDbtp(0L))
        assertNull(vm.sourceTruePeakDbtp(-1L))

        assertTrue(
            "id<=0 must short-circuit BEFORE the DAO is ever called — never fabricate on an invalid id",
            dao.findBySongIdCalls.isEmpty(),
        )
    }

    @Test
    fun `an unbound loudness DAO returns null`() = runTest {
        val vm = PlaybackViewModel()
        // Deliberately NOT calling bindLoudnessMeasurementDaoForTest — the field stays
        // null (its default), the same as a fresh PlaybackViewModel that never completed
        // bindService.

        assertNull(vm.sourceTruePeakDbtp(7L))
    }

    @Test
    fun `no stored row for the id returns null — never fabricates a value`() = runTest {
        val dao = CountingLoudnessMeasurementDao(rowToReturn = null)
        val vm = PlaybackViewModel()
        vm.bindLoudnessMeasurementDaoForTest(dao)

        val result = vm.sourceTruePeakDbtp(42L)

        assertNull(result)
        assertEquals(listOf(42L), dao.findBySongIdCalls)
    }

    @Test
    fun `a stored row returns its truePeakDbtp column value directly`() = runTest {
        val dao = CountingLoudnessMeasurementDao(
            rowToReturn = sampleRow(songId = 99L, truePeakDbtp = -3.6),
        )
        val vm = PlaybackViewModel()
        vm.bindLoudnessMeasurementDaoForTest(dao)

        val result = vm.sourceTruePeakDbtp(99L)

        assertEquals(-3.6, result!!, 0.0001)
    }

    @Test
    fun `a DAO exception is swallowed to null, never propagated`() = runTest {
        val dao = CountingLoudnessMeasurementDao(throwOnFind = true)
        val vm = PlaybackViewModel()
        vm.bindLoudnessMeasurementDaoForTest(dao)

        val result = vm.sourceTruePeakDbtp(5L)

        assertNull(result)
    }

    private fun sampleRow(songId: Long, truePeakDbtp: Double): LoudnessMeasurementEntity =
        LoudnessMeasurementEntity(
            songId = songId,
            fingerprint = "fp",
            bitDepth = 16,
            sampleRate = 44100,
            mimeType = "audio/flac",
            fileSize = 1_000L,
            integratedLufs = -18.0,
            truePeakDbtp = truePeakDbtp,
            measuredAtMs = 0L,
            provenance = LoudnessProvenance.SCANNED,
        )

    /**
     * Minimal [LoudnessMeasurementDao] fake that records every [findBySongId] call and
     * returns/throws a caller-configured result — the spy this boundary test needs. Every
     * other member is an unreachable stub; [sourceTruePeakDbtp] only ever calls
     * [findBySongId].
     */
    private class CountingLoudnessMeasurementDao(
        private val rowToReturn: LoudnessMeasurementEntity? = null,
        private val throwOnFind: Boolean = false,
    ) : LoudnessMeasurementDao {

        val findBySongIdCalls = mutableListOf<Long>()

        override suspend fun findBySongId(songId: Long): LoudnessMeasurementEntity? {
            findBySongIdCalls.add(songId)
            if (throwOnFind) throw RuntimeException("simulated DAO failure")
            return rowToReturn
        }

        override fun observeBySongId(songId: Long): kotlinx.coroutines.flow.Flow<LoudnessMeasurementEntity?> = kotlinx.coroutines.flow.flowOf(rowToReturn)
        override suspend fun upsert(row: LoudnessMeasurementEntity) {}
        override suspend fun tempoRows(songIds: List<Long>): List<TempoRow> = emptyList()
        override suspend fun anchorCandidatesByFingerprint(fingerprint: String): List<AnchorCandidateRow> = emptyList()
        override suspend fun reKeyWithFileSizeRefresh(oldSongId: Long, newSongId: Long, newFileSize: Long?) {}
        override suspend fun reKeySongIdOnly(oldSongId: Long, newSongId: Long) {}
        override suspend fun deleteByIdsChunk(ids: List<Long>) {}
        override suspend fun count(): Int = 0
        override suspend fun countReverifyPending(): Int = 0
        override suspend fun allRowsPage(afterId: Long, limit: Int): List<LoudnessMeasurementEntity> = emptyList()
        override suspend fun allRowsForExport(): List<LoudnessMeasurementEntity> = emptyList()
        override suspend fun anchorRowsPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.loudness.AnchorCandidateRow> = emptyList()
    }
}
