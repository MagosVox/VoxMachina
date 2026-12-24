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

import androidx.room.Room
import androidx.work.ListenableWorker
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Composition integration test for [BackfillPass.run] — Rite of the Unbidden
 * Level, Gate 3 Veritas fixup batch (Scrutator + Logis [P0] convergent, "the
 * machinery must RUN — the G2 law"). `memory/proposed/
 * campaign_rite_of_the_unbidden_level.md` §6.2, §6.6, §13 G3, INV-1, INV-12,
 * INV-13, INV-14, INV-17.
 *
 * **Exercises the REAL entrypoint end to end** — mirrors
 * [QueueDomainScannerCompositionTest]'s own precedent exactly: work-list
 * derivation ([com.voxmachinaaudio.player.data.db.SongDao.backfillCandidates],
 * a real in-memory Room database) -> WavPack-DSD Kotlin-side post-filter ->
 * ordering ([BackfillOrderingCascade.order]) -> governor recheck loop
 * ([ScanGovernor.decide]) -> single-flight claim/release try-finally
 * ([LoudnessDecodeBroker.tryClaimForScan]/[LoudnessDecodeBroker.releaseScanClaim],
 * a REAL broker instance) -> decode (a controllable fake, see
 * [scriptedDecoderFactory] — the SAME "override measure+cancel together"
 * seam [LoudnessMeasurementDecoder]'s KDoc documents) -> commit-time anchor
 * revalidation -> a REAL
 * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.upsert]
 * with [LoudnessProvenance.SCANNED] asserted at the Room boundary, OR
 * [com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureDao]
 * writes on the failure/park/clear branches.
 *
 * **The only substituted piece is [LoudnessMeasurementDecoder]'s decode
 * BODY** — every other link ([BackfillPass], [LoudnessDecodeBroker],
 * [ScanGovernor], `SongDao`, `LoudnessMeasurementDao`,
 * `LoudnessScanFailureDao`, [BackfillOrderingCascade]) is the real
 * production class, wired exactly as [BackfillWorker.doWork] wires it in
 * production.
 *
 * **No [androidx.work.CoroutineWorker] instance is constructed anywhere in
 * this suite** — [BackfillPass] is deliberately a plain top-level `object`
 * (see its KDoc: "Scrutator + Logis [P0] convergent fixup") precisely so
 * this composition test can drive it without WorkManager test
 * infrastructure this codebase does not depend on (no Mockito, no MockK, no
 * `androidx.work:work-testing` — house precedent:
 * [com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryDailyPrecomputeWorkerTest]'s
 * own documented constraint).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillWorkerCompositionTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        // Pairs @Before's Dispatchers.setMain() — an unpaired setMain leaks the
        // UnconfinedTestDispatcher as the global Main delegate into whichever
        // test class runs next (see QueueDomainScannerTest for the full writeup).
        Dispatchers.resetMain()
    }

    private fun song(
        id: Long,
        title: String = "Title $id",
        mimeType: String? = "audio/flac",
        compressionType: String? = null,
    ): SongEntity = SongEntity(
        id = id,
        title = title,
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/storage/x/$id",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        dateModified = 0L,
        mimeType = mimeType,
        fileSize = 40_000_000L,
        compressionType = compressionType,
    )

    private fun admittedInputs(): ScanGovernor.ScanGovernorInputs = ScanGovernor.ScanGovernorInputs(
        isCharging = true,
        batteryLevelPercent = 90,
        isPowerSaveMode = false,
        coreCount = 8,
        isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE,
        msSinceThermalRecovery = null,
        sessionActive = false,
        assayInFlight = false,
        isInteractive = false,
    )

    private data class DecodeScript(
        val succeeds: Boolean = true,
        val resultLufs: Double = -18.0,
        val resultTruePeak: Double = -1.0,
    )

    /** Mirrors [QueueDomainScannerCompositionTest.scriptedDecoderFactory]'s
     *  shape exactly — a controllable [LoudnessMeasurementDecoder] test
     *  double, keyed by songId (recovered from `measure()`'s own `uriString`
     *  per this suite's `content://stub/$id` convention). */
    private fun scriptedDecoderFactory(
        scriptFor: (Long) -> DecodeScript,
        onDecodeAttempt: ((songId: Long) -> Unit)? = null,
    ): () -> LoudnessMeasurementDecoder = {
        object : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()) {
            override fun measure(
                uriString: String,
                displayName: String,
                requestMimeType: String?,
                producerPriority: Int,
                requestCompressionType: String?,
                durationMs: Long,
                onProgress: (Float) -> Unit,
                fingerprintTap: com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap?,
                tempoTap: com.voxmachinaaudio.player.data.loudness.TempoDecodeTap?,
            ): Result? {
                val songId = uriString.substringAfterLast("/").toLong()
                onDecodeAttempt?.invoke(songId)
                val script = scriptFor(songId)
                return if (script.succeeds) {
                    Result(integratedLufs = script.resultLufs, truePeakDbtp = script.resultTruePeak, lowBand = FAKE_LOW_BAND)
                } else {
                    null
                }
            }
        }
    }

    // =========================================================================
    // (a) full happy-path: derive -> order -> claim -> decode -> commit ->
    // upsert(SCANNED) — asserted at the real Room boundary.
    // =========================================================================

    @Test
    fun `run measures every unmeasured candidate and upserts SCANNED`() = runBlocking {
        val songIds = (1L..5L).toList()
        for (id in songIds) db.songDao().upsert(listOf(song(id)))

        val result = BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(scriptFor = { DecodeScript(succeeds = true) }),
            governorInputs = ::admittedInputs,
            workerCount = 2,
        )

        assertTrue(result is ListenableWorker.Result.Success)
        for (id in songIds) {
            val row = db.loudnessMeasurementDao().findBySongId(id)
            assertTrue("songId=$id must have a stored row", row != null)
            assertEquals(LoudnessProvenance.SCANNED, row!!.provenance)
        }
    }

    /** A stored measurement; [measuredAtMs] defaults to the true-peak cutoff
     *  itself (a post-cure row — carriesSamplePeak is strictly `<`). */
    private fun measurement(
        songId: Long,
        measuredAtMs: Long = LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS,
        truePeakDbtp: Double = -2.0,
        lowBand: com.voxmachinaaudio.player.audio.assay.LowBandScanSeries.LowBandScalars? = STORED_LOW_BAND,
    ) = LoudnessMeasurementEntity(
        songId = songId,
        fingerprint = "f",
        bitDepth = 16,
        sampleRate = 44_100,
        mimeType = "audio/flac",
        fileSize = 1_000L,
        integratedLufs = -20.0,
        truePeakDbtp = truePeakDbtp,
        measuredAtMs = measuredAtMs,
        provenance = LoudnessProvenance.SCANNED,
        // A current row carries the Tempered Foundation's low-band scan scalars (schema v41); without them it is
        // stale (LoudnessMeasurementEntity.lacksLowBandScalars) and re-measured once.
        lowBandLevelDb = lowBand?.lowBandLevelDb,
        lowCornerHz = lowBand?.cornerHz,
        lowPeakDbtp = lowBand?.lowPeakDbtp,
        sourceEnvelopePeakDbtp = lowBand?.sourceEnvelopePeakDbtp,
        scanSampleRateHz = lowBand?.scanSampleRateHz,
        shelfLowCross = lowBand?.shelfLowCross,
        shelfLowPower = lowBand?.shelfLowPower,
        shelfLoudnessCross = lowBand?.shelfLoudnessCross,
        shelfLoudnessPower = lowBand?.shelfLoudnessPower,
        emptyBand40Db = lowBand?.emptyBand40Db,
        emptyBand50Db = lowBand?.emptyBand50Db,
        emptyBand63Db = lowBand?.emptyBand63Db,
        emptyBand80Db = lowBand?.emptyBand80Db,
        synthBand40Db = lowBand?.synthBand40Db,
        synthBand50Db = lowBand?.synthBand50Db,
        synthBand63Db = lowBand?.synthBand63Db,
        synthBand80Db = lowBand?.synthBand80Db,
        shapingPeakDbtp = lowBand?.shapingPeakDbtp,
        bandReferenceDb = lowBand?.bandReferenceDb,
        shapingLoudnessCross = lowBand?.shapingLoudnessCross,
        shapingShelfLoudnessCross = lowBand?.shapingShelfLoudnessCross,
        shapingLoudnessPower = lowBand?.shapingLoudnessPower,
        upperPeakDbtp = lowBand?.upperPeakDbtp,
        upperLoudnessCross = lowBand?.upperLoudnessCross,
        upperShelfLoudnessCross = lowBand?.upperShelfLoudnessCross,
        upperShapingLoudnessCross = lowBand?.upperShapingLoudnessCross,
        upperLoudnessPower = lowBand?.upperLoudnessPower,
    )

    /**
     * TA1 (what tested): Inserts two songs, one with a measurement row dated
     *   at the true-peak cutoff (a post-cure row), runs BackfillPass.run with
     *   a decode-counting fake decoder and asserts the measured song is
     *   decoded zero times, the unmeasured one once, and the stored row is
     *   unchanged. (Setup moved from measuredAtMs = 0L at the Rite of the
     *   True Boundary G1 — a 0L row is now a stale sample-peak row and IS
     *   re-decoded; see the stale-lane tests below.)
     * TA2 (user-observable): A track already measured by the cured meter is
     *   never decoded again in the background; no battery spent, no
     *   normalization figure disturbed.
     * TA3 (semantics): Preserves §6.3's cache-first skip (Rite of the
     *   Unbidden Level) for every row that does not carry a sample peak.
     */
    @Test
    fun `a cache-hit (already measured) candidate is never re-decoded`() = runBlocking {
        val songIds = listOf(1L, 2L)
        for (id in songIds) db.songDao().upsert(listOf(song(id)))
        db.loudnessMeasurementDao().upsert(measurement(songId = 1L))

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true) },
                onDecodeAttempt = { songId -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = ::admittedInputs,
            workerCount = 1,
        )

        // songId=1 was already measured — never decoded.
        assertEquals(0, decodeAttempts[1L]?.get() ?: 0)
        // songId=2 was unmeasured — decoded exactly once.
        assertEquals(1, decodeAttempts[2L]?.get() ?: 0)
        // Cache-hit row untouched (still the original stamped value).
        assertEquals(-20.0, db.loudnessMeasurementDao().findBySongId(1L)!!.integratedLufs, 0.0)
    }

    // =========================================================================
    // (a′) stale-measurement lane — Rite of the True Boundary, G1: a row
    // measured before TRUE_PEAK_CUTOFF_MS carries a sample peak and is
    // re-measured through the same pass, overwritten in place.
    // =========================================================================

    /**
     * TA1 (what tested): Inserts one song with a measurement row dated 0L
     *   (pre-cutoff, truePeakDbtp −3.01) and runs BackfillPass.run with a
     *   fake decoder scripted to return −18 LUFS / +0.08 dBTP; asserts the
     *   song was decoded exactly once, and the row afterwards exists with
     *   truePeakDbtp +0.08, integratedLufs −18, measuredAtMs ≥ the cutoff
     *   and provenance SCANNED — the same primary key, overwritten.
     * TA2 (user-observable): A track measured before the cure gets its true
     *   peak corrected in the background, and its normalization figure is
     *   never blank in the meantime — the old row stands until the new one
     *   replaces it.
     * TA3 (semantics): Preserves §6 G1 (Rite of the True Boundary): the
     *   stale lane re-measures and overwrites IN PLACE, never
     *   delete-then-measure; and the re-measured row leaves the lane
     *   (standing predicate, INV-14).
     */
    @Test
    fun `a stale sample-peak row is re-measured and overwritten in place`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.loudnessMeasurementDao().upsert(measurement(songId = 1L, measuredAtMs = 0L, truePeakDbtp = -3.01))

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true, resultLufs = -18.0, resultTruePeak = 0.08) },
                onDecodeAttempt = { songId -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = ::admittedInputs,
            workerCount = 1,
        )

        assertEquals(1, decodeAttempts[1L]?.get() ?: 0)
        val row = db.loudnessMeasurementDao().findBySongId(1L)
        assertTrue("the row must still exist after the re-measure", row != null)
        assertEquals(0.08, row!!.truePeakDbtp, 0.0)
        assertEquals(-18.0, row.integratedLufs, 0.0)
        assertTrue("re-measured row must leave the stale lane", row.measuredAtMs >= LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS)
        assertEquals(LoudnessProvenance.SCANNED, row.provenance)
        assertTrue(db.songDao().staleTruePeakCandidates(LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS).isEmpty())
    }

    /**
     * TA1 (what tested): a current row without the low-band scan scalars (a pre-v41 row) is decoded exactly once
     *   by BackfillPass.run, overwritten in place with the decoder's scalars, and leaves the low-band lane; a second
     *   pass decodes nothing.
     * TA2 (user-observable): every track measured before the Tempered Foundation is measured once more, silently,
     *   and its normalization figure stands meanwhile.
     * TA3 (semantics): execution doc §5.2 ("re-measure: a NULL predicate beside needsRemeasure and a sibling
     *   candidate query. It runs once"), and the writer wiring: the four columns come from the decoder's result.
     */
    @Test
    fun `a row without the low-band scalars is re-measured once and gains them`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.loudnessMeasurementDao().upsert(
            measurement(songId = 1L, measuredAtMs = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS, lowBand = null),
        )
        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        repeat(2) {
            BackfillPass.run(
                songDao = db.songDao(),
                loudnessDao = db.loudnessMeasurementDao(),
                failureDao = db.loudnessScanFailureDao(),
                broker = LoudnessDecodeBroker(),
                decoderFactory = scriptedDecoderFactory(
                    scriptFor = { DecodeScript(succeeds = true, resultLufs = -18.0, resultTruePeak = -1.0) },
                    onDecodeAttempt = { songId -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
                ),
                governorInputs = ::admittedInputs,
                workerCount = 1,
            )
        }
        assertEquals("measured once across two passes", 1, decodeAttempts[1L]?.get() ?: 0)
        val row = db.loudnessMeasurementDao().findBySongId(1L)!!
        assertEquals(FAKE_LOW_BAND.lowPeakDbtp, row.lowPeakDbtp!!, 0.0)
        assertEquals(FAKE_LOW_BAND.lowBandLevelDb!!, row.lowBandLevelDb!!, 0.0)
        assertEquals(FAKE_LOW_BAND.cornerHz!!, row.lowCornerHz!!, 0.0)
        assertEquals(FAKE_LOW_BAND.sourceEnvelopePeakDbtp!!, row.sourceEnvelopePeakDbtp!!, 0.0)
        assertEquals(FAKE_LOW_BAND.shelfLowCross!!, row.shelfLowCross!!, 0.0)
        assertEquals(FAKE_LOW_BAND.shelfLowPower!!, row.shelfLowPower!!, 0.0)
        assertEquals(FAKE_LOW_BAND.shelfLoudnessCross!!, row.shelfLoudnessCross!!, 0.0)
        assertEquals(FAKE_LOW_BAND.shelfLoudnessPower!!, row.shelfLoudnessPower!!, 0.0)
        assertEquals(FAKE_LOW_BAND.emptyBand40Db!!, row.emptyBand40Db!!, 0.0)
        assertEquals(FAKE_LOW_BAND.synthBand40Db!!, row.synthBand40Db!!, 0.0)
        assertEquals(FAKE_LOW_BAND.shapingPeakDbtp, row.shapingPeakDbtp!!, 0.0)
        assertEquals(FAKE_LOW_BAND.bandReferenceDb!!, row.bandReferenceDb!!, 0.0)
        assertEquals(FAKE_LOW_BAND.shapingLoudnessCross!!, row.shapingLoudnessCross!!, 0.0)
        assertEquals(FAKE_LOW_BAND.shapingShelfLoudnessCross!!, row.shapingShelfLoudnessCross!!, 0.0)
        assertEquals(FAKE_LOW_BAND.shapingLoudnessPower!!, row.shapingLoudnessPower!!, 0.0)
        assertEquals(FAKE_LOW_BAND.upperPeakDbtp!!, row.upperPeakDbtp!!, 0.0)
        assertEquals(FAKE_LOW_BAND.upperLoudnessCross!!, row.upperLoudnessCross!!, 0.0)
        assertEquals(FAKE_LOW_BAND.upperShelfLoudnessCross!!, row.upperShelfLoudnessCross!!, 0.0)
        assertEquals(FAKE_LOW_BAND.upperShapingLoudnessCross!!, row.upperShapingLoudnessCross!!, 0.0)
        assertEquals(FAKE_LOW_BAND.upperLoudnessPower!!, row.upperLoudnessPower!!, 0.0)
        assertTrue(db.songDao().lowBandUnmeasuredCandidates().isEmpty())
    }

    /**
     * TA1 (what tested): Inserts one song with a pre-cutoff measurement row
     *   and runs BackfillPass.run with a fake decoder scripted to fail
     *   (return null); asserts the song was decoded once, the row is
     *   unchanged field for field (−20 LUFS, −3.01 dBTP, measuredAtMs 0L),
     *   and one unparked loudness_scan_failures row (failCount 1) was written.
     * TA2 (user-observable): A track whose re-measure fails keeps playing
     *   with the normalization it had; it never loses its figure because the
     *   sweep could not improve it, and an unreadable file is not decoded
     *   again on every pass (bounded below).
     * TA3 (semantics): §6 G1's rule (Rite of the True Boundary) that a failed
     *   re-measure keeps the old row, with the Regent's ruling of 2026-11-11
     *   (Rite of the Tempered Foundation, "Bound the retries"): it enters
     *   INV-17's retry ledger like a first measure.
     */
    @Test
    fun `a failed re-measure keeps the stale row and enters the retry ledger`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val before = measurement(songId = 1L, measuredAtMs = 0L, truePeakDbtp = -3.01)
        db.loudnessMeasurementDao().upsert(before)

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = false) },
                onDecodeAttempt = { songId -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = ::admittedInputs,
            workerCount = 1,
        )

        assertEquals(1, decodeAttempts[1L]?.get() ?: 0)
        val row = db.loudnessMeasurementDao().findBySongId(1L)
        assertTrue("the old row must survive a failed re-measure", row != null)
        // Whole-entity equality: every column, not three of them — a failed
        // re-measure that touched fingerprint, provenance or any anchor
        // column would fail here (TA1 above lists "field for field").
        assertEquals("a failed re-measure must leave the row byte-identical", before, row)
        val failure = db.loudnessScanFailureDao().findBySongId(1L)
        assertEquals("a failed re-measure records one failure", 1, failure?.failCount)
        assertEquals(false, failure?.parked)
    }

    /**
     * TA1 (what tested): a current row without the low-band scalars whose song already holds
     *   FAILURE_PARK_THRESHOLD − 1 failures, last failed long ago; one pass with a failing decoder. Asserts one
     *   decode, the row unchanged, the ledger parked at the threshold, the song gone from the low-band lane, and
     *   countParked 0 (a measured track is not "unreadable").
     * TA2 (user-observable): an unreadable file is tried a bounded number of times in the background and then
     *   left alone, keeping its normalization; the coverage bar neither drops it nor overstates itself.
     * TA3 (semantics): the Regent's ruling of 2026-11-11 ("Bound the retries"); INV-17's park and the
     *   work lists' parked exclusion; the coverage witness's denominator (INV-7).
     */
    @Test
    fun `a re-measure that keeps failing parks, leaves the low-band lane and is not counted unreadable`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val before = measurement(songId = 1L, measuredAtMs = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS, lowBand = null)
        db.loudnessMeasurementDao().upsert(before)
        assertTrue(before.lacksLowBandScalars())
        db.loudnessScanFailureDao().upsert(
            LoudnessScanFailureEntity(
                songId = 1L,
                failCount = LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD - 1,
                lastFailedAtMs = 0L,
                parked = false,
            ),
        )

        val decodeAttempts = AtomicInteger(0)
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = false) },
                onDecodeAttempt = { decodeAttempts.incrementAndGet() },
            ),
            governorInputs = ::admittedInputs,
            workerCount = 1,
        )

        assertEquals(1, decodeAttempts.get())
        assertEquals(before, db.loudnessMeasurementDao().findBySongId(1L))
        assertEquals(true, db.loudnessScanFailureDao().findBySongId(1L)?.parked)
        assertTrue(db.songDao().lowBandUnmeasuredCandidates().isEmpty())
        assertEquals(0, db.loudnessScanFailureDao().countParked())
    }

    /**
     * TA1 (what tested): Inserts song 1 with a pre-cutoff measurement row
     *   and song 2 unmeasured, runs BackfillPass.run with workerCount = 1
     *   and a decode-order-recording fake decoder, and asserts the decode
     *   order is [2, 1].
     * TA2 (user-observable): A track with no normalization at all is
     *   measured before a track whose figure is merely stale, so the
     *   listener meets a missing figure before a wrong ceiling.
     * TA3 (semantics): Preserves §6 G1's ordering (Rite of the True
     *   Boundary): unmeasured rows first, then stale rows, each through
     *   the existing BackfillOrderingCascade.
     */
    @Test
    fun `unmeasured candidates are measured before stale ones`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.loudnessMeasurementDao().upsert(measurement(songId = 1L, measuredAtMs = 0L))

        val decodeOrder = java.util.concurrent.CopyOnWriteArrayList<Long>()
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true) },
                onDecodeAttempt = { songId -> decodeOrder.add(songId) },
            ),
            governorInputs = ::admittedInputs,
            workerCount = 1,
        )

        assertEquals(listOf(2L, 1L), decodeOrder.toList())
    }

    // =========================================================================
    // (a″) Testificator coda on G1 — the worker's own cache-first line, and
    // the order proven in both id directions.
    // =========================================================================

    /**
     * TA1 (what tested): Inserts song 1 (stale row, dated 0L) and song 2
     *   (unmeasured) — the REVERSE of the sibling test's id assignment —
     *   runs BackfillPass.run with workerCount = 1 and a decode-order fake,
     *   and asserts the order is [1, 2]; the sibling asserts [2, 1] with the
     *   stale row on id 1, this one puts the stale row on id 2 and the
     *   unmeasured on id 1 and asserts [1, 2].
     * TA2 (user-observable): Whichever way the library's ids happen to fall,
     *   a track with no normalization is measured before a track whose
     *   figure is merely stale.
     * TA3 (semantics): Preserves §6 G1's ordering (Rite of the True
     *   Boundary): the cascade tie-breaks by song id, so a merged sort would
     *   yield the same id-ascending order in BOTH tests; only the
     *   unmeasured-then-stale concatenation passes both.
     */
    @Test
    fun `unmeasured-before-stale holds when the stale row has the higher id`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.loudnessMeasurementDao().upsert(measurement(songId = 2L, measuredAtMs = 0L))

        val decodeOrder = java.util.concurrent.CopyOnWriteArrayList<Long>()
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true) },
                onDecodeAttempt = { songId -> decodeOrder.add(songId) },
            ),
            governorInputs = ::admittedInputs,
            workerCount = 1,
        )

        assertEquals(listOf(1L, 2L), decodeOrder.toList())
    }

    /**
     * TA1 (what tested): Inserts songs 1 and 2, both unmeasured in the real
     *   store (so both enter backfillCandidates), and runs BackfillPass.run
     *   with the loudness DAO wrapped so that findBySongId(1) answers with a
     *   post-cutoff row (measuredAtMs = TRUE_PEAK_CUTOFF_MS) — the race in
     *   which another writer measures the song after the work list was
     *   derived and before the worker reaches it. Asserts song 1 is decoded
     *   zero times, no row for it is ever written, and song 2 (visited
     *   after song 1 by the single worker, the liveness sentinel) is decoded
     *   once.
     * TA2 (user-observable): A track measured by the cured meter while the
     *   background pass was queued is not decoded a second time.
     * TA3 (semantics): Preserves §6.3 cache-first (Rite of the Unbidden
     *   Level) as narrowed by §6 G1 (Rite of the True Boundary) at the
     *   worker's OWN line, `existing != null && !carriesSamplePeak()`: the
     *   work-list queries already exclude fresh rows, so only this wrapped
     *   race reaches that line — deleting it makes song 1 decode and this
     *   test fail, which the plain cache-hit test above cannot do.
     */
    @Test
    fun `a row that became fresh after the work list was derived is skipped by the worker's own check`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        val real = db.loudnessMeasurementDao()
        val raced = measurement(songId = 1L)
        val racing = object : com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao by real {
            override suspend fun findBySongId(songId: Long): LoudnessMeasurementEntity? =
                if (songId == 1L) raced else real.findBySongId(songId)
        }

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = racing,
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true) },
                onDecodeAttempt = { songId -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = ::admittedInputs,
            workerCount = 1,
        )

        assertEquals("the sentinel (song 2) must have been decoded once", 1, decodeAttempts[2L]?.get() ?: 0)
        assertEquals("a row fresh at the worker's check must never reach the decoder", 0, decodeAttempts[1L]?.get() ?: 0)
        assertNull("nothing may be written for the skipped song", real.findBySongId(1L))
    }

    // =========================================================================
    // (b) governor recheck loop honors admission-loss (ABANDON contract).
    // =========================================================================

    @Test
    fun `a governor halt abandons the pass — tracks past the halt boundary are never measured`() = runBlocking {
        val songIds = (1L..10L).toList()
        for (id in songIds) db.songDao().upsert(listOf(song(id)))

        val haltingInputs = admittedInputs().copy(thermalStatus = ScanGovernor.ThermalStatus.CRITICAL)

        val result = BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(scriptFor = { DecodeScript(succeeds = true) }),
            governorInputs = { haltingInputs },
            workerCount = 1,
        )

        assertTrue(result is ListenableWorker.Result.Success)
        for (id in songIds) {
            assertNull("songId=$id must not be measured — governor halted immediately", db.loudnessMeasurementDao().findBySongId(id))
        }
    }

    // =========================================================================
    // (c) decode failure records a failure, does not park below threshold,
    // parks at the threshold, and clears on a subsequent success.
    // =========================================================================

    @Test
    fun `a decode failure records to the ledger without parking below threshold`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))

        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(scriptFor = { DecodeScript(succeeds = false) }),
            governorInputs = ::admittedInputs,
            workerCount = 1,
        )

        val failureRow = db.loudnessScanFailureDao().findBySongId(1L)
        assertTrue("a decode failure must record a failure-ledger row", failureRow != null)
        assertEquals(1, failureRow!!.failCount)
        assertEquals(false, failureRow.parked)
        assertNull("no measurement row on failure", db.loudnessMeasurementDao().findBySongId(1L))
    }

    @Test
    fun `repeated decode failures across passes park at the threshold and are excluded thereafter`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val broker = LoudnessDecodeBroker()
        val failingDecoder = scriptedDecoderFactory(scriptFor = { DecodeScript(succeeds = false) })

        // Run FAILURE_PARK_THRESHOLD passes, each recording one failure. The
        // backoff window is force-bypassed between passes by backdating
        // lastFailedAtMs — this test targets the PARK THRESHOLD specifically;
        // backoff TIMING is covered independently by LoudnessRetryBackoffTest.
        repeat(LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD) {
            val existing = db.loudnessScanFailureDao().findBySongId(1L)
            if (existing != null) {
                db.loudnessScanFailureDao().upsert(existing.copy(lastFailedAtMs = 0L))
            }
            BackfillPass.run(
                songDao = db.songDao(),
                loudnessDao = db.loudnessMeasurementDao(),
                failureDao = db.loudnessScanFailureDao(),
                broker = broker,
                decoderFactory = failingDecoder,
                governorInputs = ::admittedInputs,
                workerCount = 1,
            )
        }

        val failureRow = db.loudnessScanFailureDao().findBySongId(1L)
        assertTrue(failureRow != null)
        assertEquals(LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD, failureRow!!.failCount)
        assertTrue("row must be parked at the threshold", failureRow.parked)

        // Parked — excluded from a fresh work-list derivation.
        val candidates = db.songDao().backfillCandidates()
        assertTrue("a parked song must not appear in a subsequent work list", candidates.none { it.id == 1L })
    }

    @Test
    fun `a successful measurement after a prior failure clears the failure ledger entirely`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.loudnessScanFailureDao().upsert(
            LoudnessScanFailureEntity(songId = 1L, failCount = 1, lastFailedAtMs = 0L, parked = false),
        )

        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(scriptFor = { DecodeScript(succeeds = true) }),
            governorInputs = ::admittedInputs,
            workerCount = 1,
        )

        assertNull("a successful measurement must clear the prior failure row", db.loudnessScanFailureDao().findBySongId(1L))
        assertTrue(db.loudnessMeasurementDao().findBySongId(1L) != null)
    }

    // =========================================================================
    // (d) DSD candidates (Gate 4, Warmaster ruling) are INCLUDED as BACKFILL
    // candidates — a reversal of the Gate 3 exclusion this section originally
    // covered. Both cohorts (mime-keyed + WavPack-DSD compressionType-keyed)
    // reach the decoder for real, and both sort last per
    // BackfillOrderingCascade.Tier.DSD_LAST.
    // =========================================================================

    // TA1: a WavPack-DSD song and a FLAC song, the governor admitting (charging, no session, screen off); asserts each
    //      is decoded once and both measurements are stored.
    // TA2: WavPack-DSD files in a library are measured by the background pass, not left without a level.
    // TA3: Unbidden Level G4 (DSD is a BACKFILL candidate, the WavPack-DSD post-filter keeps it); Rite of the Common
    //      Measure L1.
    @Test
    fun `a WavPack-DSD candidate reaches the decoder and is measured`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, mimeType = "audio/x-wavpack", compressionType = "WVDSD"),
                song(2L, mimeType = "audio/flac"),
            ),
        )

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true) },
                onDecodeAttempt = { songId -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = ::admittedInputs,
            workerCount = 1,
        )

        assertEquals("WavPack-DSD (songId=1) must reach the decoder", 1, decodeAttempts[1L]?.get() ?: 0)
        assertEquals("the non-DSD sibling (songId=2) is decoded exactly as before", 1, decodeAttempts[2L]?.get() ?: 0)
        assertTrue(db.loudnessMeasurementDao().findBySongId(1L) != null)
        assertTrue(db.loudnessMeasurementDao().findBySongId(2L) != null)
    }

    // TA1: a .dsf song and a FLAC song, the governor admitting; asserts the .dsf song is decoded once and its
    //      measurement stored.
    // TA2: DSF/DFF files in a library are measured by the background pass, not left without a level.
    // TA3: Unbidden Level G4 (mime-keyed DSD is a BACKFILL candidate); Rite of the Common Measure L1.
    @Test
    fun `a mime-keyed DSD candidate reaches the decoder and is measured`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, mimeType = "audio/dsf", compressionType = null),
                song(2L, mimeType = "audio/flac"),
            ),
        )

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true) },
                onDecodeAttempt = { songId -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = ::admittedInputs,
            workerCount = 1,
        )

        assertEquals("mime-keyed DSD (songId=1) must reach the decoder", 1, decodeAttempts[1L]?.get() ?: 0)
        assertTrue(db.loudnessMeasurementDao().findBySongId(1L) != null)
    }

    @Test
    fun `both DSD cohorts are ordered after non-DSD candidates (DSD_LAST) — decode-order proof through the real pass`() = runBlocking {
        // Insert DSD candidates FIRST (id order 1, 2) and non-DSD candidates
        // AFTER (id order 3, 4) — if ordering were merely insertion/id order,
        // this would decode 1,2,3,4. DSD_LAST requires 3,4 (or their
        // cheapest-first-internal order) to decode BEFORE 1,2.
        db.songDao().upsert(
            listOf(
                song(1L, mimeType = "audio/dsf"),
                song(2L, mimeType = "audio/x-wavpack", compressionType = "WVDSD"),
                song(3L, mimeType = "audio/flac"),
                song(4L, mimeType = "audio/flac"),
            ),
        )

        val decodeOrder = java.util.Collections.synchronizedList(mutableListOf<Long>())
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true) },
                onDecodeAttempt = { songId -> decodeOrder.add(songId) },
            ),
            governorInputs = ::admittedInputs,
            workerCount = 1, // single worker — decode order is deterministic
        )

        assertEquals(4, decodeOrder.size)
        val dsdPositions = decodeOrder.withIndex().filter { it.value == 1L || it.value == 2L }.map { it.index }
        val nonDsdPositions = decodeOrder.withIndex().filter { it.value == 3L || it.value == 4L }.map { it.index }
        assertTrue(
            "every non-DSD decode must occur before every DSD decode: order was $decodeOrder",
            nonDsdPositions.maxOrNull()!! < dsdPositions.minOrNull()!!,
        )
    }

    // =========================================================================
    // (d2) DSD has no special case (Rite of the Common Measure): a DSD
    // candidate is measured under the general ScanGovernor.decide verdict
    // alone, exactly as a PCM candidate, and a governor halt stops it as it
    // stops a PCM candidate.
    // =========================================================================

    /** Counts decodes per songId into [into]. */
    private fun countingFactory(into: ConcurrentHashMap<Long, AtomicInteger>) = scriptedDecoderFactory(
        scriptFor = { DecodeScript(succeeds = true) },
        onDecodeAttempt = { songId -> into.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
    )

    /** A .dsf song (base + 1), a WavPack-DSD song (base + 2) and a FLAC song (base + 3); returns their ids. */
    private suspend fun upsertBothDsdCohortsAndPcm(base: Long = 0L): List<Long> {
        db.songDao().upsert(
            listOf(
                song(base + 1L, mimeType = "audio/dsf"),
                song(base + 2L, mimeType = "audio/x-wavpack", compressionType = "WVDSD"),
                song(base + 3L, mimeType = "audio/flac"),
            ),
        )
        return listOf(base + 1L, base + 2L, base + 3L)
    }

    // TA1: a .dsf, a WavPack-DSD and a FLAC song under three governor halts at the first check (not charging with
    //      High-Speed off; a SEVERE thermal reading with High-Speed off; a SEVERE thermal reading with High-Speed on);
    //      asserts the pass returns Success, no song is decoded and no measurement is stored, in each case.
    // TA2: a phone off the charger in a Normal pass, or too hot in any pass, does not decode a DSD file, exactly as it
    //      does not decode a PCM file.
    // TA3: Rite of the Common Measure L1 and L5 ("a governor halt still stops it"); ScanGovernor.decide's NOT_CHARGING
    //      and THERMAL_CEILING halts (§9.3: High-Speed never lifts the thermal ceiling); campaign §6.1 uniform ABANDON.
    @Test
    fun `a governor halt stops a DSD candidate exactly as it stops a PCM one`() = runBlocking {
        upsertBothDsdCohortsAndPcm()
        val cases = listOf(
            Triple("not charging, High-Speed off", false, admittedInputs().copy(isCharging = false)),
            Triple("thermal ceiling, High-Speed off", false, admittedInputs().copy(thermalStatus = ScanGovernor.ThermalStatus.SEVERE)),
            Triple("thermal ceiling, High-Speed on", true, admittedInputs().copy(thermalStatus = ScanGovernor.ThermalStatus.SEVERE)),
        )
        for ((name, fullSpeed, inputs) in cases) {
            val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
            val result = BackfillPass.run(
                songDao = db.songDao(),
                loudnessDao = db.loudnessMeasurementDao(),
                failureDao = db.loudnessScanFailureDao(),
                broker = LoudnessDecodeBroker(),
                decoderFactory = countingFactory(decodeAttempts),
                governorInputs = { inputs },
                fullSpeed = fullSpeed,
                workerCount = 1,
            )
            assertTrue("$name: Success", result is ListenableWorker.Result.Success)
            assertTrue("$name: nothing decoded, was $decodeAttempts", decodeAttempts.isEmpty())
            for (id in 1L..3L) assertNull("$name: songId=$id has no measurement", db.loudnessMeasurementDao().findBySongId(id))
        }
    }

    // TA1: a .dsf, a WavPack-DSD and a FLAC song, charging, a playback session active; asserts every song is decoded
    //      once and every measurement is stored.
    // TA2: with music playing on the charger, DSD files are measured alongside PCM files instead of waiting for the
    //      music to stop.
    // TA3: Rite of the Common Measure L1 and L5 ("a DSD candidate decodes with a session active"); ScanGovernor.decide
    //      does not halt BACKFILL on a session (its class KDoc).
    @Test
    fun `a DSD candidate is decoded and measured while a playback session is active`() = runBlocking {
        upsertBothDsdCohortsAndPcm()

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = countingFactory(decodeAttempts),
            governorInputs = { admittedInputs().copy(sessionActive = true) },
            workerCount = 1,
        )

        for (id in 1L..3L) {
            assertEquals("songId=$id decodes once while a session is active", 1, decodeAttempts[id]?.get() ?: 0)
            assertTrue("songId=$id is measured", db.loudnessMeasurementDao().findBySongId(id) != null)
        }
    }

    // TA1: a .dsf, a WavPack-DSD and a FLAC song, charging, no session, the screen on; asserts every song is decoded
    //      once and every measurement is stored.
    // TA2: a listener using the phone on the charger still sees the DSD tracks measured; the screen being on does not
    //      hold them back.
    // TA3: Rite of the Common Measure L1 and L5 ("with the screen on"); §3 (the G5 ruling (ii) as a term of DSD
    //      admission is struck; isInteractive stays for the governor's worker widening only).
    @Test
    fun `a DSD candidate is decoded and measured while the screen is on`() = runBlocking {
        upsertBothDsdCohortsAndPcm()

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = countingFactory(decodeAttempts),
            governorInputs = { admittedInputs().copy(isInteractive = true) },
            workerCount = 1,
        )

        for (id in 1L..3L) {
            assertEquals("songId=$id decodes once with the screen on", 1, decodeAttempts[id]?.get() ?: 0)
            assertTrue("songId=$id is measured", db.loudnessMeasurementDao().findBySongId(id) != null)
        }
    }

    // TA1: one .dsf song; pass 1 not charging with High-Speed off (a NOT_CHARGING halt), pass 2 admitted, on the same
    //      broker; asserts no decode and no failure row after pass 1, then one decode and a stored measurement after pass 2.
    // TA2: a DSD track held back by the phone being off the charger is not counted as unreadable; it is measured once the
    //      phone is charging again.
    // TA3: INV-14 (each pass re-derives its work; a halt is never a park or a failure); Rite of the Common Measure L1.
    @Test
    fun `a DSD candidate held by a governor halt is not a failure and is measured on the next admitted pass`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, mimeType = "audio/dsf")))
        val broker = LoudnessDecodeBroker()
        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        val decoder = scriptedDecoderFactory(
            scriptFor = { DecodeScript(succeeds = true) },
            onDecodeAttempt = { songId -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
        )

        // Pass 1 — the governor halts (not charging, High-Speed off).
        BackfillPass.run(
            songDao = db.songDao(), loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(), broker = broker, decoderFactory = decoder,
            governorInputs = { admittedInputs().copy(isCharging = false) }, workerCount = 1,
        )
        assertEquals(0, decodeAttempts[1L]?.get() ?: 0)
        assertNull("a DSD candidate held by a halt must not be recorded as a failure", db.loudnessScanFailureDao().findBySongId(1L))

        // Pass 2 — the governor admits.
        BackfillPass.run(
            songDao = db.songDao(), loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(), broker = broker, decoderFactory = decoder,
            governorInputs = ::admittedInputs, workerCount = 1,
        )
        assertEquals(1, decodeAttempts[1L]?.get() ?: 0)
        assertTrue(db.loudnessMeasurementDao().findBySongId(1L) != null)
    }

    // =========================================================================
    // (d3) §9.3 full-speed — real reach through BackfillPass.run: lifts
    // NOT_CHARGING for every candidate, DSD included (Rite of the Common
    // Measure); never lifts the thermal ceiling (d2).
    // =========================================================================

    @Test
    fun `fullSpeed=true reaches the real decode path — a non-charging non-DSD candidate is measured`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, mimeType = "audio/flac")))

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        val result = BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true) },
                onDecodeAttempt = { songId -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = { admittedInputs().copy(isCharging = false) },
            fullSpeed = true,
            workerCount = 1,
        )

        assertTrue(result is ListenableWorker.Result.Success)
        assertEquals("fullSpeed must lift the NOT_CHARGING gate for a non-DSD candidate", 1, decodeAttempts[1L]?.get() ?: 0)
        assertTrue(db.loudnessMeasurementDao().findBySongId(1L) != null)
    }

    @Test
    fun `fullSpeed=false (the default) still halts a non-charging pass — full-speed reach is opt-in only`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, mimeType = "audio/flac")))

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true) },
                onDecodeAttempt = { songId -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = { admittedInputs().copy(isCharging = false) },
            // fullSpeed omitted — defaults to false.
            workerCount = 1,
        )

        assertEquals(0, decodeAttempts[1L]?.get() ?: 0)
    }

    // TA1: a .dsf, a WavPack-DSD and a FLAC song under High-Speed in two states: (a) charging with a session active;
    //      (b) off the charger, a session active and the screen on, battery 90 % (above the floor); each state with its
    //      own three songs; asserts each pass decodes exactly its own songs, once each, and stores every measurement.
    // TA2: with High-Speed Measurement on, DSD tracks are measured during playback, with the screen on and on battery,
    //      as PCM tracks already are, so the count reaches the library's DSD tracks.
    // TA3: Rite of the Common Measure L1 and L5 ("off the charger under High-Speed"); §3 (the Unbidden Level G4 ruling
    //      that DSD needs the idle-charging window even under §9.3 full-speed is struck).
    @Test
    fun `fullSpeed=true measures a DSD candidate during playback, with the screen on and off the charger`() = runBlocking {
        val states = listOf(
            "charging, session active" to admittedInputs().copy(sessionActive = true),
            "on battery, session active, screen on" to
                admittedInputs().copy(isCharging = false, sessionActive = true, isInteractive = true, batteryLevelPercent = 90),
        )
        for ((index, state) in states.withIndex()) {
            val (name, inputs) = state
            // Each state gets its own songs; the earlier state's songs are already measured and are no longer candidates.
            val ids = upsertBothDsdCohortsAndPcm(base = index * 10L)

            val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
            val result = BackfillPass.run(
                songDao = db.songDao(),
                loudnessDao = db.loudnessMeasurementDao(),
                failureDao = db.loudnessScanFailureDao(),
                broker = LoudnessDecodeBroker(),
                decoderFactory = countingFactory(decodeAttempts),
                governorInputs = { inputs },
                fullSpeed = true,
                workerCount = 1,
            )

            assertTrue("$name: Success", result is ListenableWorker.Result.Success)
            assertEquals("$name: only this state's songs are decoded", ids.toSet(), decodeAttempts.keys)
            for (id in ids) {
                assertEquals("$name: songId=$id decodes once under High-Speed", 1, decodeAttempts[id]?.get() ?: 0)
                assertTrue("$name: songId=$id is measured", db.loudnessMeasurementDao().findBySongId(id) != null)
            }
        }
    }

    // =========================================================================
    // (f) Remediation Wave 1 [P0] — a fresh AndroidScanGovernorInputs shell
    // (the REAL production shape BackfillWorker.doWork constructs, one per
    // doWork run) must admit a cold device's first-ever poll rather than
    // synthesizing a false THERMAL_CEILING halt. This exercises the FULL
    // chain — real shell -> ScanGovernor.decide -> BackfillPass.run -> real
    // decode/upsert — not just the governor's plain-JVM decision table.
    // =========================================================================

    @Test
    fun `a cold-device real AndroidScanGovernorInputs shell admits the first BACKFILL pass ever`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))

        val context = RuntimeEnvironment.getApplication()
        val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        org.robolectric.Shadows.shadowOf(powerManager).setCurrentThermalStatus(android.os.PowerManager.THERMAL_STATUS_NONE)

        // BACKFILL requires isCharging (ScanGovernor.decide's own class-specific
        // gate) — stamp a charging sticky ACTION_BATTERY_CHANGED intent so
        // AndroidScanGovernorInputs.readIsCharging()'s real sticky-intent read
        // (the same production idiom, not a fake) resolves true. Robolectric
        // does not synthesize a default battery sticky intent on its own.
        context.sendStickyBroadcast(
            android.content.Intent(android.content.Intent.ACTION_BATTERY_CHANGED).apply {
                putExtra(android.os.BatteryManager.EXTRA_STATUS, android.os.BatteryManager.BATTERY_STATUS_CHARGING)
                putExtra(android.os.BatteryManager.EXTRA_LEVEL, 80)
                putExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
            },
        )

        // A fresh shell per pass — the EXACT BackfillWorker.doWork shape
        // (that class's own doWork: "val governorShell = AndroidScanGovernorInputs(applicationContext)"),
        // never reused across passes, so this is the precise cold-start
        // scenario the CLAVE VERDICTS (1) finding describes.
        val governorShell = AndroidScanGovernorInputs(context)

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        val result = BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true) },
                onDecodeAttempt = { songId -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = { governorShell.snapshot(sessionActive = false, assayInFlight = false) },
            workerCount = 1,
        )

        assertTrue(result is ListenableWorker.Result.Success)
        assertEquals(
            "a cold device's very first BACKFILL pass must actually reach the decoder " +
                "(the production-inert defect: a fresh shell's first poll previously " +
                "synthesized a THERMAL_CEILING halt on a device that was never hot)",
            1,
            decodeAttempts[1L]?.get() ?: 0,
        )
        assertTrue(db.loudnessMeasurementDao().findBySongId(1L) != null)
    }

    // =========================================================================
    // (e) multi-worker convergence — no double-serve, work-stealing cursor.
    // =========================================================================

    @Test
    fun `multiple workers converge on the full work list with no double-serve`() = runBlocking {
        val songIds = (1L..20L).toList()
        for (id in songIds) db.songDao().upsert(listOf(song(id)))

        val decodesPerSong = ConcurrentHashMap<Long, AtomicInteger>()
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true) },
                onDecodeAttempt = { songId ->
                    decodesPerSong.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet()
                    Thread.sleep(2L)
                },
            ),
            governorInputs = ::admittedInputs,
            workerCount = 4,
        )

        for (id in songIds) {
            assertEquals("songId=$id must be decoded exactly once (no double-serve)", 1, decodesPerSong[id]?.get() ?: 0)
            assertTrue(db.loudnessMeasurementDao().findBySongId(id) != null)
        }
    }

    // =========================================================================
    // (g) Remediation Wave 1 [P1] — onPassComplete reports workRemaining
    // correctly, the signal BackfillWorker.doWork's self-rechain decision
    // consumes (BackfillReChainDecision.shouldReChainAfterPass).
    // =========================================================================

    @Test
    fun `onPassComplete reports workRemaining=false and processedCount=5 when the full ordered list is exhausted`() = runBlocking {
        val songIds = (1L..5L).toList()
        for (id in songIds) db.songDao().upsert(listOf(song(id)))

        var reportedWorkRemaining: Boolean? = null
        var reportedProcessedCount: Int? = null
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(scriptFor = { DecodeScript(succeeds = true) }),
            governorInputs = ::admittedInputs,
            workerCount = 2,
            onPassComplete = { remaining, processed ->
                reportedWorkRemaining = remaining
                reportedProcessedCount = processed
            },
        )

        assertEquals(
            "onPassComplete must be invoked exactly once with workRemaining=false " +
                "when every candidate in the ordered list was measured",
            false,
            reportedWorkRemaining,
        )
        assertEquals(
            "processedCount must report the exact count of tracks measured",
            5,
            reportedProcessedCount,
        )
    }

    @Test
    fun `onPassComplete reports workRemaining=true and processedCount=0 when a governor halt abandons the pass at the first check`() = runBlocking {
        val songIds = (1L..10L).toList()
        for (id in songIds) db.songDao().upsert(listOf(song(id)))

        val haltingInputs = admittedInputs().copy(thermalStatus = ScanGovernor.ThermalStatus.CRITICAL)

        var reportedWorkRemaining: Boolean? = null
        var reportedProcessedCount: Int? = null
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(scriptFor = { DecodeScript(succeeds = true) }),
            governorInputs = { haltingInputs },
            workerCount = 1,
            onPassComplete = { remaining, processed ->
                reportedWorkRemaining = remaining
                reportedProcessedCount = processed
            },
        )

        assertEquals(
            "onPassComplete must report workRemaining=true when the governor halts " +
                "before any candidate is claimed — this is the signal both " +
                "BackfillReChainDecision.shouldReChainAfterPass (with progress, or a bound end: a " +
                "continuation) and BackfillRetryDecision.shouldRetry (without progress, " +
                "on a heat or examination halt: WorkManager's own retry) consume",
            true,
            reportedWorkRemaining,
        )
        assertEquals(
            "processedCount=0 is the wake-storm guard's own input — a governor halt at " +
                "the very first check must report zero progress, never a nonzero count",
            0,
            reportedProcessedCount,
        )
    }

    // =========================================================================
    // (h) Authoritative disable (Regent field-caught: "the stop needs to be
    // a stop") — acquisitionEnabled=false must no-op the ENTIRE pass, closing
    // the raced-continuation leak: a pass that starts after the listener
    // disabled the toggle must never reach the decoder or the store, no
    // matter what WorkManager cancellation timing did or did not achieve.
    // =========================================================================

    @Test
    fun `acquisitionEnabled=false no-ops the entire pass — zero decodes, zero writes, workRemaining=false processedCount=0`() = runBlocking {
        val songIds = (1L..5L).toList()
        for (id in songIds) db.songDao().upsert(listOf(song(id)))

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        var reportedWorkRemaining: Boolean? = null
        var reportedProcessedCount: Int? = null

        val result = BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true) },
                onDecodeAttempt = { songId -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = ::admittedInputs,
            acquisitionEnabled = false,
            workerCount = 2,
            onPassComplete = { remaining, processed ->
                reportedWorkRemaining = remaining
                reportedProcessedCount = processed
            },
        )

        assertTrue(result is ListenableWorker.Result.Success)
        assertEquals(
            "a disabled pass must never reach the decoder for any candidate",
            0,
            decodeAttempts.values.sumOf { it.get() },
        )
        for (id in songIds) {
            assertNull(
                "a disabled pass must never write a measurement row — songId=$id",
                db.loudnessMeasurementDao().findBySongId(id),
            )
        }
        assertEquals(
            "a disabled pass must report workRemaining=false so BackfillWorker.doWork never self-rechains",
            false,
            reportedWorkRemaining,
        )
        assertEquals(
            "a disabled pass must report processedCount=0",
            0,
            reportedProcessedCount,
        )
    }

    @Test
    fun `onPassComplete default parameter is a no-op — every pre-existing call site remains source-compatible`() = runBlocking {
        // No onPassComplete supplied at all — must not throw, mirrors every
        // OTHER test in this suite that predates this parameter's addition.
        db.songDao().upsert(listOf(song(1L)))
        val result = BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(scriptFor = { DecodeScript(succeeds = true) }),
            governorInputs = ::admittedInputs,
            workerCount = 1,
        )
        assertTrue(result is ListenableWorker.Result.Success)
    }

    // =========================================================================
    // DSD decimator stale lane - Rite of the Unfolded Descent, F-UD-M: the cache-first guard must be told
    // which songs are DSD (the Antecessor's trap), or a stored DSD figure from the old decimator is skipped forever.
    // =========================================================================

    /**
     * TA1 (what tested): Inserts a DSD song (mime audio/dsf) whose measurement row is dated at TRUE_PEAK_CUTOFF_MS (after the true-peak cure, BEFORE the DSD cutoff), a FLAC song with the identical row, and a DSD
     *   song whose row is dated at DSD_DECIMATOR_CUTOFF_MS; runs BackfillPass.run with a decode-counting fake decoder scripted to return -18 LUFS / +0.5 dBTP; asserts the stale DSD song is decoded exactly once (NOT
     *   skipped by the cache-first guard) and its row is overwritten in place (-18 LUFS, +0.5 dBTP, stamp advanced, SCANNED), while the FLAC song and the current DSD song are decoded zero times and unchanged.
     * TA2 (user-observable): After the DSD decimator is replaced, an already-measured DSD track gets its loudness figure re-measured through the new decimator in the background, its old figure standing until the new
     *   one lands; PCM tracks and already-current DSD tracks cost no battery.
     * TA3 (semantics): F-UD-M (G2-A: both cache-first sites learn which songs are DSD; BackfillWorker:690); the stale lane re-measures IN PLACE (Rite of the True Boundary G1); INV-14.
     */
    @Test
    fun `a stale DSD row is re-measured in place and a PCM or current DSD row is not decoded`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, mimeType = "audio/dsf"), song(2L), song(3L, mimeType = "audio/dsf")))
        db.loudnessMeasurementDao().upsert(measurement(songId = 1L, measuredAtMs = LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS, truePeakDbtp = -2.0))
        db.loudnessMeasurementDao().upsert(measurement(songId = 2L, measuredAtMs = LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS, truePeakDbtp = -2.0))
        db.loudnessMeasurementDao().upsert(measurement(songId = 3L, measuredAtMs = LoudnessMeasurementEntity.DSD_DECIMATOR_CUTOFF_MS, truePeakDbtp = -2.0))

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true, resultLufs = -18.0, resultTruePeak = 0.5) },
                onDecodeAttempt = { songId -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = ::admittedInputs,
            workerCount = 1,
        )

        assertEquals("the stale DSD song is decoded exactly once", 1, decodeAttempts[1L]?.get() ?: 0)
        assertEquals("a PCM song with a current-for-PCM row is not decoded", 0, decodeAttempts[2L]?.get() ?: 0)
        assertEquals("a DSD song measured at the DSD cutoff is not decoded", 0, decodeAttempts[3L]?.get() ?: 0)
        val row = db.loudnessMeasurementDao().findBySongId(1L)!!
        assertEquals(0.5, row.truePeakDbtp, 0.0)
        assertEquals(-18.0, row.integratedLufs, 0.0)
        assertTrue("the row's stamp advanced", row.measuredAtMs > LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS)
        assertEquals(LoudnessProvenance.SCANNED, row.provenance)
        assertEquals(-2.0, db.loudnessMeasurementDao().findBySongId(2L)!!.truePeakDbtp, 0.0)
        assertEquals(-2.0, db.loudnessMeasurementDao().findBySongId(3L)!!.truePeakDbtp, 0.0)
    }

    /**
     * TA1 (what tested): Inserts a DSD song whose row is dated 0L (stale by BOTH cutoffs, so it appears in both stale queries) and runs BackfillPass.run with a decode-counting fake; asserts it is decoded exactly once.
     * TA2 (user-observable): A very old DSD figure is re-measured once, not twice, so the background work does not double its battery cost.
     * TA3 (semantics): F-UD-M (BackfillWorker unions the True Boundary and DSD stale lists with distinctBy id).
     */
    @Test
    fun `a DSD row stale by both cutoffs is decoded exactly once`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, mimeType = "audio/dsf")))
        db.loudnessMeasurementDao().upsert(measurement(songId = 1L, measuredAtMs = 0L, truePeakDbtp = -3.01))
        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        BackfillPass.run(
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                scriptFor = { DecodeScript(succeeds = true) },
                onDecodeAttempt = { songId -> decodeAttempts.getOrPut(songId) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = ::admittedInputs,
            workerCount = 1,
        )
        assertEquals(1, decodeAttempts[1L]?.get() ?: 0)
    }

    private companion object LowBand {
        /** What the fake decoder reports, distinct from what a stored current row carries. */
        val FAKE_LOW_BAND = com.voxmachinaaudio.player.audio.assay.LowBandScanSeries.LowBandScalars(lowBandLevelDb = -4.5, cornerHz = 50.0, lowPeakDbtp = -7.25, sourceEnvelopePeakDbtp = -14.0, scanSampleRateHz = 44_100, shelfLowCross = 0.75, shelfLowPower = 0.625, shelfLoudnessCross = 0.375, shelfLoudnessPower = 0.25, emptyBand40Db = -9.0, emptyBand50Db = -2.0, emptyBand63Db = 1.0, emptyBand80Db = 0.5, synthBand40Db = -15.0, shapingPeakDbtp = 2.5, bandReferenceDb = -21.0, shapingLoudnessCross = 0.02, shapingShelfLoudnessCross = 0.01, shapingLoudnessPower = 0.005, upperPeakDbtp = -12.0, upperLoudnessCross = 0.25, upperShelfLoudnessCross = -0.0625, upperShapingLoudnessCross = -0.03125, upperLoudnessPower = 0.25)
        val STORED_LOW_BAND = com.voxmachinaaudio.player.audio.assay.LowBandScanSeries.LowBandScalars(lowBandLevelDb = -6.0, cornerHz = 50.0, lowPeakDbtp = -9.0, sourceEnvelopePeakDbtp = -14.0, scanSampleRateHz = 44_100, shelfLowCross = 0.5, shelfLowPower = 0.4375, shelfLoudnessCross = 0.125, shelfLoudnessPower = 0.0625, emptyBand40Db = -12.0, emptyBand50Db = -3.0, emptyBand63Db = 0.0, emptyBand80Db = 0.25, synthBand40Db = -14.0, shapingPeakDbtp = 1.5, bandReferenceDb = -23.0, shapingLoudnessCross = 0.01, shapingShelfLoudnessCross = 0.005, shapingLoudnessPower = 0.0025, upperPeakDbtp = -13.0, upperLoudnessCross = 0.125, upperShelfLoudnessCross = -0.03125, upperShapingLoudnessCross = -0.015625, upperLoudnessPower = 0.125)
    }
}
