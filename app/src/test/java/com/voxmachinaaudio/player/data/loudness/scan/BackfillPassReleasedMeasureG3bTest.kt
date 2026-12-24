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

package com.voxmachinaaudio.player.data.loudness.scan

import com.voxmachinaaudio.player.data.loudness.TempoDecodeTap
import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Released Measure G3b, part 3 (invariant I16) — the Backfill half: a DAO throw reaching the worker loop is
 * logged, uncharged and ends that TRACK only (the worker ends after 5 consecutive throws); CancellationException is never swallowed.
 * Real `BackfillPass.run` over a real in-memory Room store; the store faults are injected by interface delegation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillPassReleasedMeasureG3bTest {

    private lateinit var db: AppDatabase
    private val attempts = ConcurrentHashMap<Long, AtomicInteger>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun song(id: Long) = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "/storage/x/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = "audio/flac", fileSize = 40_000_000L,
    )

    private fun inputs() = ScanGovernor.ScanGovernorInputs(
        isCharging = true, batteryLevelPercent = 90, isPowerSaveMode = false, coreCount = 8, isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE, msSinceThermalRecovery = null, sessionActive = false,
        assayInFlight = false, isInteractive = false,
    )

    /** [measureThrows] throws that exception from `measure`; otherwise a fixed Result. */
    private fun decoderFactory(measureThrows: (Long) -> Throwable? = { null }): () -> LoudnessMeasurementDecoder = {
        object : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()) {
            override fun measure(
                uriString: String,
                displayName: String,
                requestMimeType: String?,
                producerPriority: Int,
                requestCompressionType: String?,
                durationMs: Long,
                onProgress: (Float) -> Unit,
                fingerprintTap: FingerprintDecodeTap?,
                tempoTap: TempoDecodeTap?,
            ): Result? {
                val songId = uriString.substringAfterLast("/").toLong()
                attempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet()
                measureThrows(songId)?.let { throw it }
                return Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
            }
        }
    }

    private fun faultingLoudnessDao(fault: (Long) -> Throwable?): LoudnessMeasurementDao {
        val real = db.loudnessMeasurementDao()
        return object : LoudnessMeasurementDao by real {
            override suspend fun findBySongId(songId: Long): LoudnessMeasurementEntity? {
                fault(songId)?.let { throw it }
                return real.findBySongId(songId)
            }
        }
    }

    private suspend fun runPass(
        loudnessDao: LoudnessMeasurementDao = db.loudnessMeasurementDao(),
        workerCount: Int = 2,
        factory: () -> LoudnessMeasurementDecoder = decoderFactory(),
    ) = BackfillPass.run(
        songDao = db.songDao(),
        loudnessDao = loudnessDao,
        failureDao = db.loudnessScanFailureDao(),
        broker = LoudnessDecodeBroker(),
        decoderFactory = factory,
        governorInputs = ::inputs,
        workerCount = workerCount,
    )

    private fun attemptsOf(id: Long) = attempts[id]?.get() ?: 0

    // TA1: song 1's cache-first DAO read throws (a poison row), songs 2..4 healthy; ONE worker. Asserts the same worker
    //      skips song 1 uncharged (no failure row, no measurement, no decode) and goes on to measure songs 2..4.
    // TA2: a poison row costs only itself.
    // TA3: I16 / L8 per-track isolation with L2 (nothing charged for a store fault).
    @Test
    fun `a single poison row is skipped uncharged and the same worker measures the following rows`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L), song(4L)))
        val dao = faultingLoudnessDao { if (it == 1L) IllegalStateException("store fault") else null }

        runPass(loudnessDao = dao, workerCount = 1)

        assertNull("a store fault is never charged", db.loudnessScanFailureDao().findBySongId(1L))
        assertNull("the faulted track holds no measurement", db.loudnessMeasurementDao().findBySongId(1L))
        assertEquals("the faulted track never reached a decode", 0, attemptsOf(1L))
        for (id in 2L..4L) {
            assertNotNull("the same worker measured song $id", db.loudnessMeasurementDao().findBySongId(id))
            assertNull(db.loudnessScanFailureDao().findBySongId(id))
        }
    }

    // TA1: a single worker, every cache-first read throws, 8 rows; asserts run returns normally, exactly 5 reads
    //      happened (MAX_CONSECUTIVE_STORE_THROWS), no ledger row and no decode.
    // TA3: L8: a dead store ends the worker rather than spinning through the whole list.
    @Test
    fun `a dead store ends the worker after exactly five consecutive reads`() = runBlocking {
        db.songDao().upsert((1L..8L).map { song(it) })
        val reads = AtomicInteger(0)
        val dao = faultingLoudnessDao { reads.incrementAndGet(); IllegalStateException("store down") }

        runPass(loudnessDao = dao, workerCount = 1)

        assertEquals("the worker ended at the fifth consecutive throw", 5, reads.get())
        for (id in 1L..8L) {
            assertNull(db.loudnessScanFailureDao().findBySongId(id))
            assertEquals(0, attemptsOf(id))
        }
    }

    // TA1: ten rows, one worker; the 1st..4th distinct tracks read throw, the 5th is good, the 6th..9th throw, the 10th
    //      is good. Asserts the worker is not ended (the good track reset the count): the 10th track is reached and
    //      both good tracks are measured.
    // TA3: the consecutive-throw count resets after any track that returns.
    @Test
    fun `four throws then a good track then four throws does not end the worker`() = runBlocking {
        db.songDao().upsert((1L..10L).map { song(it) })
        val ordinal = ConcurrentHashMap<Long, Int>()
        val dao = faultingLoudnessDao { id ->
            val n = ordinal.getOrPut(id) { ordinal.size + 1 }
            if (n in 1..4 || n in 6..9) IllegalStateException("store fault $n") else null
        }

        runPass(loudnessDao = dao, workerCount = 1)

        assertEquals("every track was reached", 10, ordinal.size)
        val good = ordinal.filterValues { it == 5 || it == 10 }.keys
        assertEquals(2, good.size)
        for (id in good) assertNotNull("good track $id measured", db.loudnessMeasurementDao().findBySongId(id))
        for (id in 1L..10L) assertNull(db.loudnessScanFailureDao().findBySongId(id))
    }

    // TA1: song 1's cache-first read throws CancellationException. Asserts nothing is charged for it and it is not
    //      decoded. (The rethrow itself is pinned in the source test below: a cancelled child of coroutineScope ends
    //      quietly, so the worker's end is indistinguishable here from the swallowed-exception path.)
    // TA3: I16 — cancellation is never a failure.
    @Test
    fun `a Backfill DAO read that throws CancellationException charges nothing`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val dao = faultingLoudnessDao { CancellationException("cooperative cancellation") }

        runPass(loudnessDao = dao, workerCount = 1)

        assertNull(db.loudnessScanFailureDao().findBySongId(1L))
        assertEquals(0, attemptsOf(1L))
    }

    // TA1: the decoder's measure throws CancellationException for song 1. Before G3b the decode catch took it as an
    //      Exception and charged a strike; now it rethrows. Asserts no ledger row for song 1.
    // TA3: I16 — the decode catch (measureOneBackfillTrack) never charges a cancellation.
    @Test
    fun `a decode that throws CancellationException charges nothing`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))

        runPass(workerCount = 1, factory = decoderFactory { if (it == 1L) CancellationException("cooperative cancellation") else null })

        assertEquals("the decode was attempted", 1, attemptsOf(1L))
        assertNull("a thrown CancellationException is never a strike", db.loudnessScanFailureDao().findBySongId(1L))
        assertNull(db.loudnessMeasurementDao().findBySongId(1L))
    }

    // Control: a decode that throws a plain Exception is still charged once (the existing path is undisturbed).
    @Test
    fun `a decode that throws a plain exception is still charged once`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))

        runPass(workerCount = 1, factory = decoderFactory { if (it == 1L) IllegalStateException("decoder blew up") else null })

        assertEquals(1, db.loudnessScanFailureDao().findBySongId(1L)?.failCount)
    }

    // TA1: source pin on BackfillWorker.kt (comments stripped): workerLoop's try around measureOneBackfillTrack has the
    //      CancellationException clause, rethrowing, ahead of the catch-all that returns; and the decode catch in
    //      measureOneBackfillTrack has the same clause ahead of its catch-all.
    // TA3: I16 — the rethrow cannot be witnessed behaviourally on the JVM (see the CancellationException test above).
    @Test
    fun `source pin - both Backfill catches rethrow CancellationException ahead of the catch-all`() {
        val src = readCode("src/main/java/com/voxmachinaaudio/player/data/loudness/scan/BackfillWorker.kt")
        val loop = src.substring(src.indexOf("val measured = try {"))
        val c1 = loop.indexOf("} catch (e: CancellationException) {")
        val c2 = loop.indexOf("} catch (e: Exception) {")
        assertTrue(c1 in 0 until c2)
        assertTrue(loop.substring(c1, c2).contains("throw e"))
        assertTrue("the store-fault catch ends the worker", loop.substring(c2, loop.indexOf("if (measured)")).contains("return"))

        val decode = src.substring(src.indexOf("BACKFILL decode threw") - 400, src.indexOf("BACKFILL decode threw"))
        assertTrue("decode catch rethrows cancellation first", decode.contains("catch (e: CancellationException)") && decode.contains("throw e"))
    }

    private fun readCode(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) {
                if (f.exists()) return f.readText().lineSequence()
                    .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") || it.trimStart().startsWith("/*") }
                    .joinToString("\n")
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }
}
