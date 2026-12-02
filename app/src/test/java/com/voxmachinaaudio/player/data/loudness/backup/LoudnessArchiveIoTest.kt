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

package com.voxmachinaaudio.player.data.loudness.backup

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Composition proof for [LoudnessArchiveIo] — Rite of the Unbidden Level,
 * Gate 6 ("The Carried Measure"). `memory/proposed/campaign_rite_of_the_unbidden_level.md`
 * §13 G6, §16 "G6 round-trip" churn-matrix cell.
 *
 * Real in-memory Room (same house pattern as [com.voxmachinaaudio.player.data.loudness.LoudnessAnchorChurnMatrixRobolectricTest] /
 * [com.voxmachinaaudio.player.data.db.BackfillWorkListQueryTest]) — this
 * suite runs the ASSEMBLED machinery: `collect` -> JSON encode -> GZIP ->
 * bytes -> GZIP decode -> JSON decode -> `commitRestore`, with
 * `commitRestore` itself calling the REAL [com.voxmachinaaudio.player.data.loudness.LoudnessAnchor.resolve]
 * cascade against a real `songs` table — never a mocked/stubbed resolver.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessArchiveIoTest {

    private lateinit var db: AppDatabase

    /** Arbitrary mid-set index used by the multi-chunk-boundary test to plant
     *  a live-precedence row somewhere inside the FIRST chunk, distinct from
     *  the last-row spot-check (guaranteed inside the SECOND chunk). */
    private val RESTORE_CHUNK_MIDPOINT_OFFSET = LoudnessArchiveIo.RESTORE_CHUNK_SIZE / 2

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

    private fun songEntity(
        id: Long,
        title: String = "A Song",
        artist: String = "An Artist",
        durationMs: Long = 180_000L,
        bitDepth: Int? = 16,
        sampleRate: Int? = 44_100,
        mimeType: String? = "audio/flac",
        fileSize: Long? = 40_000_000L,
        canonicalLocation: String = "loc/$id",
        fileName: String = "track$id.flac",
    ) = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = "Album",
        albumId = 1L,
        durationMs = durationMs,
        uri = "content://song/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        fileName = fileName,
        dateAdded = 0L,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        mimeType = mimeType,
        fileSize = fileSize,
    )

    private fun measurementRow(
        songId: Long,
        fingerprint: String = "a song|an artist|180000",
        bitDepth: Int? = 16,
        sampleRate: Int? = 44_100,
        mimeType: String? = "audio/flac",
        fileSize: Long? = 40_000_000L,
        integratedLufs: Double = -17.5,
        truePeakDbtp: Double = -0.8,
        provenance: LoudnessProvenance = LoudnessProvenance.SCANNED,
        lowBand: DoubleArray? = null,
        scanRate: Int? = if (lowBand != null) 44_100 else null,
    ) = LoudnessMeasurementEntity(
        songId = songId,
        fingerprint = fingerprint,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        mimeType = mimeType,
        fileSize = fileSize,
        integratedLufs = integratedLufs,
        truePeakDbtp = truePeakDbtp,
        measuredAtMs = 1_000L,
        provenance = provenance,
        lowBandLevelDb = lowBand?.get(0),
        lowCornerHz = lowBand?.get(1),
        lowPeakDbtp = lowBand?.get(2),
        sourceEnvelopePeakDbtp = lowBand?.get(3),
        shelfLowCross = lowBand?.get(4),
        shelfLowPower = lowBand?.get(5),
        shelfLoudnessCross = lowBand?.get(6),
        shelfLoudnessPower = lowBand?.get(7),
        shapingPeakDbtp = lowBand?.get(8),
        bandReferenceDb = lowBand?.getOrNull(9),
        shapingLoudnessCross = lowBand?.getOrNull(10),
        shapingShelfLoudnessCross = lowBand?.getOrNull(11),
        shapingLoudnessPower = lowBand?.getOrNull(12),
        upperPeakDbtp = lowBand?.getOrNull(13),
        upperLoudnessCross = lowBand?.getOrNull(14),
        upperShelfLoudnessCross = lowBand?.getOrNull(15),
        upperShapingLoudnessCross = lowBand?.getOrNull(16),
        upperLoudnessPower = lowBand?.getOrNull(17),
        scanSampleRateHz = scanRate,
    )

    // =========================================================================
    // (a) Backup -> restore round-trip on the SAME library — 100% match,
    //     no songId anywhere in the file bytes.
    // =========================================================================

    @Test
    fun `backup then restore on the same library recovers every measurement, no songId in the bytes`() = runBlocking {
        db.songDao().upsert(
            listOf(
                songEntity(id = 100L, title = "Song One", fileSize = 40_000_000L),
                songEntity(id = 200L, title = "Song Two", fileSize = 50_000_000L),
            ),
        )
        db.loudnessMeasurementDao().upsert(
            measurementRow(songId = 100L, fingerprint = "song one|an artist|180000", fileSize = 40_000_000L),
        )
        db.loudnessMeasurementDao().upsert(
            measurementRow(songId = 200L, fingerprint = "song two|an artist|180000", fileSize = 50_000_000L),
        )

        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)

        // The never-mirror law — assert directly against the on-disk bytes
        // (decompressed), not merely the in-memory archive object. The
        // stronger, collision-free form of this assertion: no "songId" KEY
        // exists anywhere in the serialized JSON at all (a bare substring
        // check against the numeric songId values themselves is unsound —
        // "100"/"200" collide with unrelated numeric fields like the
        // issuedSec epoch or fileSize bytes; the field NAME never existing
        // is the real guarantee LoudnessArchive.Row's shape provides).
        val plaintext = gunzipForTest(bytes).decodeToString()
        assertFalse("the archive JSON must never carry a songId field", plaintext.contains("songId"))

        // Wipe the store (simulating a fresh device / cleared cache) and restore.
        db.loudnessMeasurementDao().let { dao ->
            assertEquals(2, dao.count())
        }
        db.openHelper.writableDatabase.execSQL("DELETE FROM loudness_measurements")

        val preview = LoudnessArchiveIo.preview(bytes)
        val archive = (preview as LoudnessArchiveIo.ImportPreview.Ok).archive
        assertEquals(2, archive.rowCount)

        val result = LoudnessArchiveIo.commitRestore(db, archive)

        assertEquals(2, result.matched)
        assertEquals(0, result.skippedAmbiguous)
        assertEquals(0, result.matchedButSkippedAlreadyMeasured)

        val restored100 = db.loudnessMeasurementDao().findBySongId(100L)
        val restored200 = db.loudnessMeasurementDao().findBySongId(200L)
        assertEquals(-17.5, restored100!!.integratedLufs, 0.0)
        assertEquals(-17.5, restored200!!.integratedLufs, 0.0)
        assertEquals(LoudnessProvenance.RESTORED, restored100.provenance)
        assertEquals(LoudnessProvenance.RESTORED, restored200.provenance)
    }

    // =========================================================================
    // (b) Restore onto a re-keyed library (new songIds, same anchors) —
    //     full recovery via the cascade.
    // =========================================================================

    @Test
    fun `restore onto a re-keyed library recovers via the anchor cascade`() = runBlocking {
        // Export-time state: songId 100.
        db.songDao().upsert(listOf(songEntity(id = 100L, title = "Song One", fileSize = 40_000_000L)))
        db.loudnessMeasurementDao().upsert(
            measurementRow(songId = 100L, fingerprint = "song one|an artist|180000", fileSize = 40_000_000L),
        )
        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)

        // Simulate a library rebuild: old songId gone, same file re-keyed to
        // a brand new songId with an IDENTICAL anchor stamp.
        db.openHelper.writableDatabase.execSQL("DELETE FROM songs")
        db.openHelper.writableDatabase.execSQL("DELETE FROM loudness_measurements")
        db.songDao().upsert(listOf(songEntity(id = 999L, title = "Song One", fileSize = 40_000_000L)))

        val archive = (LoudnessArchiveIo.preview(bytes) as LoudnessArchiveIo.ImportPreview.Ok).archive
        val result = LoudnessArchiveIo.commitRestore(db, archive)

        assertEquals(1, result.matched)
        val restored = db.loudnessMeasurementDao().findBySongId(999L)
        assertEquals("The re-keyed songId must carry the restored measurement", -17.5, restored!!.integratedLufs, 0.0)
    }

    // =========================================================================
    // (c) Restore with ambiguity — drop, never wrong-gain.
    // =========================================================================

    @Test
    fun `restore where the archive carries two duplicate-anchor rows drops rather than guessing`() = runBlocking {
        // The ORIGINAL device measured two byte-identical rips (two distinct
        // songIds sharing the same fingerprint + full anchor — e.g. one file
        // on internal storage, one on an SD card) independently — exactly
        // the duplicate-anchor scenario LoudnessAnchorChurnMatrixRobolectricTest
        // exercises against the live DB cascade. Both measurements land in
        // the SAME archive under the SAME fingerprint.
        db.songDao().upsert(
            listOf(
                songEntity(id = 501L, title = "Song One", fileSize = 40_000_000L),
                songEntity(id = 502L, title = "Song One", fileSize = 40_000_000L),
            ),
        )
        db.loudnessMeasurementDao().upsert(
            measurementRow(
                songId = 501L,
                fingerprint = "song one|an artist|180000",
                fileSize = 40_000_000L,
                integratedLufs = -19.0,
            ),
        )
        db.loudnessMeasurementDao().upsert(
            measurementRow(
                songId = 502L,
                fingerprint = "song one|an artist|180000",
                fileSize = 40_000_000L,
                integratedLufs = -21.0,
            ),
        )
        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)
        val archive = (LoudnessArchiveIo.preview(bytes) as LoudnessArchiveIo.ImportPreview.Ok).archive
        assertEquals(2, archive.rowCount)

        // Wipe and restore onto a library where only ONE live song now
        // carries that exact fingerprint+anchor — the archive candidate set
        // for that fingerprint has TWO rows, so the resolver cannot tell
        // which one belongs to this live song. Never a best guess.
        db.openHelper.writableDatabase.execSQL("DELETE FROM loudness_measurements")

        val result = LoudnessArchiveIo.commitRestore(db, archive)

        assertEquals(0, result.matched)
        assertEquals(
            "Two archive candidates sharing one fingerprint must drop for EVERY live song " +
                "matching that fingerprint, never guess which archived row is theirs",
            2,
            result.skippedAmbiguous,
        )
        assertEquals(null, db.loudnessMeasurementDao().findBySongId(501L))
        assertEquals(null, db.loudnessMeasurementDao().findBySongId(502L))
    }

    // =========================================================================
    // (d) Live-row precedence — a SCANNED row is never overwritten by RESTORED.
    // =========================================================================

    @Test
    fun `a live SCANNED measurement is never overwritten by a restored row`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 100L, title = "Song One", fileSize = 40_000_000L)))
        db.loudnessMeasurementDao().upsert(
            measurementRow(
                songId = 100L,
                fingerprint = "song one|an artist|180000",
                fileSize = 40_000_000L,
                integratedLufs = -20.0,
            ),
        )
        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)

        // The device re-measures this same file itself (SCANNED), landing on
        // a DIFFERENT value than the archive carries.
        db.loudnessMeasurementDao().upsert(
            measurementRow(
                songId = 100L,
                fingerprint = "song one|an artist|180000",
                fileSize = 40_000_000L,
                integratedLufs = -16.0,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )

        val archive = (LoudnessArchiveIo.preview(bytes) as LoudnessArchiveIo.ImportPreview.Ok).archive
        val result = LoudnessArchiveIo.commitRestore(db, archive)

        assertEquals(0, result.matched)
        assertEquals(1, result.matchedButSkippedAlreadyMeasured)
        val row = db.loudnessMeasurementDao().findBySongId(100L)
        assertEquals(
            "The live device's own SCANNED measurement must survive untouched",
            -16.0,
            row!!.integratedLufs,
            0.0,
        )
        assertEquals(LoudnessProvenance.SCANNED, row.provenance)
    }

    @Test
    fun `a live RESTORED row (from an earlier restore) IS overwritten — gap-fill semantics`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 100L, title = "Song One", fileSize = 40_000_000L)))
        db.loudnessMeasurementDao().upsert(
            measurementRow(
                songId = 100L,
                fingerprint = "song one|an artist|180000",
                fileSize = 40_000_000L,
                integratedLufs = -20.0,
                provenance = LoudnessProvenance.RESTORED,
            ),
        )
        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)
        // Re-run restore against the same store — a RESTORED row is not
        // live-device-measured, so a re-import is free to fill it again.
        val archive = (LoudnessArchiveIo.preview(bytes) as LoudnessArchiveIo.ImportPreview.Ok).archive
        val result = LoudnessArchiveIo.commitRestore(db, archive)

        assertEquals(1, result.matched)
        assertEquals(0, result.matchedButSkippedAlreadyMeasured)
    }

    // =========================================================================
    // (d-3) The low-band scan scalars (Rite of the Tempered Foundation G1, execution doc §5.2; Veritas P1, Scrutator
    // + Juris). TA1: the eight scalars round-trip through the real codec (collect -> JSON -> GZIP -> preview ->
    // commitRestore), and a restore whose archive row carries none (a v1 archive, or a row exported unmeasured)
    // keeps the ones a live RESTORED row of the same audio already carries. TA2: a transposed or dropped field in
    // the export or restore mapping, or a plain REPLACE on the restore, would pass every schema-level test.
    // TA3: exact equality; the values pass through unchanged.
    // =========================================================================

    @Test
    fun `the low-band scalars round-trip through backup and restore`() = runBlocking {
        val scalars = doubleArrayOf(-4.25, 63.0, -9.5, -13.75, 0.75, 0.625, 0.375, 0.25, 2.5, -21.0, 0.02, 0.01, 0.005, -11.5, 0.5, -0.125, -0.0625, 0.4375)
        db.songDao().upsert(listOf(songEntity(id = 100L, title = "Song One")))
        db.loudnessMeasurementDao().upsert(
            measurementRow(songId = 100L, fingerprint = "song one|an artist|180000", lowBand = scalars),
        )
        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)
        db.openHelper.writableDatabase.execSQL("DELETE FROM loudness_measurements")

        val archive = (LoudnessArchiveIo.preview(bytes) as LoudnessArchiveIo.ImportPreview.Ok).archive
        assertEquals(1, LoudnessArchiveIo.commitRestore(db, archive).matched)

        val row = db.loudnessMeasurementDao().findBySongId(100L)!!
        assertEquals(-4.25, row.lowBandLevelDb!!, 0.0)
        assertEquals(63.0, row.lowCornerHz!!, 0.0)
        assertEquals(-9.5, row.lowPeakDbtp!!, 0.0)
        assertEquals(-13.75, row.sourceEnvelopePeakDbtp!!, 0.0)
        assertEquals(0.75, row.shelfLowCross!!, 0.0)
        assertEquals(0.625, row.shelfLowPower!!, 0.0)
        assertEquals(0.375, row.shelfLoudnessCross!!, 0.0)
        assertEquals(0.25, row.shelfLoudnessPower!!, 0.0)
        assertEquals(2.5, row.shapingPeakDbtp!!, 0.0)
        assertEquals(-21.0, row.bandReferenceDb!!, 0.0)
        assertEquals(0.005, row.shapingLoudnessPower!!, 0.0)
        assertEquals("the scan rate (tier 2's rate-term key) round-trips", 44_100, row.scanSampleRateHz)
        assertEquals("P_high round-trips (Coda G1)", -11.5, row.upperPeakDbtp!!, 0.0)
        assertEquals(0.5, row.upperLoudnessCross!!, 0.0)
        assertEquals(-0.125, row.upperShelfLoudnessCross!!, 0.0)
        assertEquals(-0.0625, row.upperShapingLoudnessCross!!, 0.0)
        assertEquals(0.4375, row.upperLoudnessPower!!, 0.0)
        assertFalse("a post-rite row restores measured", row.lacksLowBandScalars())
    }

    @Test
    fun `a restore carrying no scalars keeps the ones a live RESTORED row of the same audio has`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 100L, title = "Song One")))
        db.loudnessMeasurementDao().upsert(
            measurementRow(songId = 100L, fingerprint = "song one|an artist|180000", provenance = LoudnessProvenance.RESTORED),
        )
        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)
        db.loudnessMeasurementDao().upsert(
            measurementRow(
                songId = 100L,
                fingerprint = "song one|an artist|180000",
                provenance = LoudnessProvenance.RESTORED,
                lowBand = doubleArrayOf(-4.25, 63.0, -9.5, -13.75, 0.75, 0.625, 0.375, 0.25, 2.5, -21.0, 0.02, 0.01, 0.005, -11.5, 0.5, -0.125, -0.0625, 0.4375),
            ),
        )

        val archive = (LoudnessArchiveIo.preview(bytes) as LoudnessArchiveIo.ImportPreview.Ok).archive
        assertEquals(1, LoudnessArchiveIo.commitRestore(db, archive).matched)

        val row = db.loudnessMeasurementDao().findBySongId(100L)!!
        assertFalse("the restore must not NULL the live row's scalars", row.lacksLowBandScalars())
        assertEquals(-9.5, row.lowPeakDbtp!!, 0.0)
    }

    /**
     * TA1: a fully measured row (corner 63, `P_A` present, scan rate 44.1 kHz) is backed up; the archive's bytes are rewritten with the
     *   `scanSampleRateHz` key removed (an archive from before G3d round two, still format 2); the real codec restores it. The restored row
     *   has the scan rate NULL, every other scalar intact, `lacksLowBandScalars()` true, and the Backfill lane's SQL selects the song.
     * TA2: a listener who restores an older backup is measured once more, quietly, and tier 2 returns with its rate key.
     * TA3: the one shared predicate, Kotlin and SQL.
     */
    @Test
    fun `an archive without the scan rate restores a row that the low-band lane then selects for re-measure`() = runBlocking {
        val scalars = doubleArrayOf(-4.25, 63.0, -9.5, -13.75, 0.75, 0.625, 0.375, 0.25, 2.5, -21.0, 0.02, 0.01, 0.005, -11.5, 0.5, -0.125, -0.0625, 0.4375)
        db.songDao().upsert(listOf(songEntity(id = 100L, title = "Song One")))
        db.loudnessMeasurementDao().upsert(measurementRow(songId = 100L, fingerprint = "song one|an artist|180000", lowBand = scalars))
        val plaintext = gunzipForTest(LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)).decodeToString()
        assertTrue("the current archive carries the scan rate", "\"scanSampleRateHz\":44100" in plaintext)
        val old = plaintext.replace(Regex(",?\"scanSampleRateHz\":44100"), "")
        assertTrue("the rewrite removed exactly the scan rate key", old != plaintext && "scanSampleRateHz" !in old)
        db.openHelper.writableDatabase.execSQL("DELETE FROM loudness_measurements")

        val archive = (LoudnessArchiveIo.preview(gzipForTest(old.toByteArray(Charsets.UTF_8))) as LoudnessArchiveIo.ImportPreview.Ok).archive
        assertEquals(1, LoudnessArchiveIo.commitRestore(db, archive).matched)

        val row = db.loudnessMeasurementDao().findBySongId(100L)!!
        assertEquals("an old archive imports the scan rate as NULL", null, row.scanSampleRateHz)
        assertEquals("every other scalar is restored", -13.75, row.sourceEnvelopePeakDbtp!!, 0.0)
        assertTrue("the shared predicate marks it unmeasured", row.lacksLowBandScalars())
        assertEquals(listOf(100L), db.songDao().lowBandUnmeasuredCandidates().map { it.id })
    }

    /**
     * TA1 (what tested): a fully measured row (corner 63 Hz, `P_A` −13.75) is backed up, and the archive's bytes are rewritten so
     *   the `P_A` field carries its pre-G3d key `sourceBandPeakDbtp` (what an archive written by a branch build before the
     *   rename holds); the real codec restores it (preview -> commitRestore). The restored row has `P_A` NULL, every other
     *   scalar intact, [LoudnessMeasurementEntity.lacksLowBandScalars] true, and the Backfill lane's SQL
     *   (`SongDao.lowBandUnmeasuredCandidates`) selects the song.
     * TA2: a listener who restores an old backup is not left with the sub-octave withheld on those tracks for good: the
     *   Engine measures them once more, quietly, and tier 2 returns.
     * TA3: the one shared re-measure predicate `lowBandScalarsAbsent` (corner admissible AND `P_A` NULL), in Kotlin and in SQL;
     *   LoudnessArchive's v2-never-shipped rename note (no version bump, the old key is unknown and ignored).
     */
    @Test
    fun `an old-key archive restores a row that the low-band lane then selects for re-measure`() = runBlocking {
        val scalars = doubleArrayOf(-4.25, 63.0, -9.5, -13.75, 0.75, 0.625, 0.375, 0.25, 2.5, -21.0, 0.02, 0.01, 0.005, -11.5, 0.5, -0.125, -0.0625, 0.4375)
        db.songDao().upsert(listOf(songEntity(id = 100L, title = "Song One")))
        db.loudnessMeasurementDao().upsert(
            measurementRow(songId = 100L, fingerprint = "song one|an artist|180000", lowBand = scalars),
        )
        val current = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)
        val plaintext = gunzipForTest(current).decodeToString()
        assertTrue("the current archive carries the new key", "\"sourceEnvelopePeakDbtp\":-13.75" in plaintext)
        val old = plaintext.replace("\"sourceEnvelopePeakDbtp\"", "\"sourceBandPeakDbtp\"")
        assertTrue("the rewrite renamed exactly the P_A key", old != plaintext && "sourceEnvelopePeakDbtp" !in old)
        db.openHelper.writableDatabase.execSQL("DELETE FROM loudness_measurements")

        val archive = (LoudnessArchiveIo.preview(gzipForTest(old.toByteArray(Charsets.UTF_8))) as LoudnessArchiveIo.ImportPreview.Ok).archive
        assertEquals(1, LoudnessArchiveIo.commitRestore(db, archive).matched)

        val row = db.loudnessMeasurementDao().findBySongId(100L)!!
        assertEquals("every other scalar is restored", -9.5, row.lowPeakDbtp!!, 0.0)
        assertEquals(63.0, row.lowCornerHz!!, 0.0)
        assertEquals(2.5, row.shapingPeakDbtp!!, 0.0)
        assertEquals(0.005, row.shapingLoudnessPower!!, 0.0)
        assertEquals("the old key is unknown and imports as NULL", null, row.sourceEnvelopePeakDbtp)
        assertTrue("the shared predicate marks it unmeasured", row.lacksLowBandScalars())
        assertEquals("the Backfill lane selects it", listOf(100L), db.songDao().lowBandUnmeasuredCandidates().map { it.id })
    }

    /**
     * TA1 (what tested): a fully measured row (corner 63, rate 44.1 kHz, the five upper-band figures present) is backed up;
     *   the archive's bytes are rewritten with every `upper*` key removed (an archive made before the Basshead's Coda G1,
     *   still format 2); the real codec restores it (preview -> commitRestore). The restored row has all five upper figures
     *   NULL, every other scalar intact, `lacksLowBandScalars()` true, and the Backfill lane's SQL selects the song.
     * TA2: a listener who restores an older backup is measured once more, quietly, and the upper band joins the row; the
     *   restore neither refuses the old archive nor invents a figure.
     * TA3: the one shared predicate `lowBandScalarsAbsent` (Kotlin and SQL), and LoudnessArchive's no-hop rule for a
     *   still-unshipped v2 (a missing key is NULL, never an error); the archive format version stays 2.
     */
    @Test
    fun `a pre-rite archive imports the upper-band figures as NULL and the low-band lane then selects the row`() = runBlocking {
        assertEquals("the archive format does not hop for the Coda", 2, LoudnessArchive.CURRENT_FORMAT_VERSION)
        val scalars = doubleArrayOf(-4.25, 63.0, -9.5, -13.75, 0.75, 0.625, 0.375, 0.25, 2.5, -21.0, 0.02, 0.01, 0.005, -11.5, 0.5, -0.125, -0.0625, 0.4375)
        db.songDao().upsert(listOf(songEntity(id = 100L, title = "Song One")))
        db.loudnessMeasurementDao().upsert(measurementRow(songId = 100L, fingerprint = "song one|an artist|180000", lowBand = scalars))
        val plaintext = gunzipForTest(LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)).decodeToString()
        for (key in listOf("upperPeakDbtp", "upperLoudnessCross", "upperShelfLoudnessCross", "upperShapingLoudnessCross", "upperLoudnessPower")) {
            assertTrue("the current archive carries $key", "\"$key\":" in plaintext)
        }
        val old = plaintext.replace(Regex(",?\"upper[A-Za-z]+\":-?[0-9.]+"), "")
        assertTrue("the rewrite removed exactly the upper-band keys", old != plaintext && "\"upper" !in old)
        db.openHelper.writableDatabase.execSQL("DELETE FROM loudness_measurements")

        val archive = (LoudnessArchiveIo.preview(gzipForTest(old.toByteArray(Charsets.UTF_8))) as LoudnessArchiveIo.ImportPreview.Ok).archive
        assertEquals(1, LoudnessArchiveIo.commitRestore(db, archive).matched)

        val row = db.loudnessMeasurementDao().findBySongId(100L)!!
        assertEquals("every older scalar is restored", -9.5, row.lowPeakDbtp!!, 0.0)
        assertEquals(0.005, row.shapingLoudnessPower!!, 0.0)
        assertEquals(44_100, row.scanSampleRateHz)
        assertEquals(null, row.upperPeakDbtp)
        assertEquals(null, row.upperLoudnessCross)
        assertEquals(null, row.upperShelfLoudnessCross)
        assertEquals(null, row.upperShapingLoudnessCross)
        assertEquals(null, row.upperLoudnessPower)
        assertTrue("the shared predicate marks it unmeasured", row.lacksLowBandScalars())
        assertEquals("the Backfill lane selects it", listOf(100L), db.songDao().lowBandUnmeasuredCandidates().map { it.id })
    }

    /**
     * TA1 (what tested): a row scanned at 4 kHz (Nyquist below the 3 kHz corner: the scan writes no upper figure) round-trips
     *   through the real codec with the five NULL, and the restored row is MEASURED: `lacksLowBandScalars()` false, and the
     *   Backfill lane's SQL does not select it.
     * TA2: a low-rate file restored from a backup is not decoded again on every Backfill pass for a figure it can never have.
     * TA3: the shared predicate's low-rate exemption (campaign §13: such a row must not re-measure for ever), Kotlin and SQL.
     */
    @Test
    fun `a low-rate row round-trips with the upper-band figures NULL and stays measured`() = runBlocking {
        val scalars = doubleArrayOf(-4.25, 63.0, -9.5, -13.75, 0.75, 0.625, 0.375, 0.25, 2.5, -21.0, 0.02, 0.01, 0.005)
        db.songDao().upsert(listOf(songEntity(id = 100L, title = "Song One")))
        db.loudnessMeasurementDao().upsert(
            measurementRow(songId = 100L, fingerprint = "song one|an artist|180000", lowBand = scalars, scanRate = 4_000),
        )
        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)
        db.openHelper.writableDatabase.execSQL("DELETE FROM loudness_measurements")

        val archive = (LoudnessArchiveIo.preview(bytes) as LoudnessArchiveIo.ImportPreview.Ok).archive
        assertEquals(1, LoudnessArchiveIo.commitRestore(db, archive).matched)

        val row = db.loudnessMeasurementDao().findBySongId(100L)!!
        assertEquals(4_000, row.scanSampleRateHz)
        assertEquals(null, row.upperPeakDbtp)
        assertFalse("a low-rate row is measured without the upper band", row.lacksLowBandScalars())
        assertTrue("the Backfill lane does not select it", db.songDao().lowBandUnmeasuredCandidates().isEmpty())
    }

    // =========================================================================
    // (d-2) Lost-update race cure (five-seat Veritas convergent [P0],
    // Scrutator+Logis+Juris) — a SCANNED row that lands BETWEEN this
    // function's resolution/staging phase and its per-row write must still
    // win, never be clobbered by the staged RESTORED write. commitRestore is
    // single-threaded/sequential in this test (no real concurrent worker
    // thread exists in a Robolectric unit test), so this test exercises the
    // in-transaction re-check path DIRECTLY: it structures the scenario so
    // the precedence-defeating row appears in the live store AFTER
    // resolution/staging would have seen null, proving the guard that fires
    // is the write-time re-check inside commitRestore's own transaction —
    // not a stale decision carried over from an earlier read.
    // =========================================================================

    @Test
    fun `a SCANNED row written after staging but before the per-row write still wins`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 100L, title = "Song One", fileSize = 40_000_000L)))
        db.loudnessMeasurementDao().upsert(
            measurementRow(
                songId = 100L,
                fingerprint = "song one|an artist|180000",
                fileSize = 40_000_000L,
                integratedLufs = -20.0,
            ),
        )
        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)

        // Simulate "fresh device, nothing measured yet" — at the moment
        // commitRestore's Phase 1 (resolution/staging) would run, findBySongId
        // would see null for this songId (no precedence reason to skip).
        db.openHelper.writableDatabase.execSQL("DELETE FROM loudness_measurements")

        // A concurrent BackfillWorker/QueueDomainScanner pass genuinely
        // measures this exact file and writes SCANNED — landing in the
        // window a stale-snapshot implementation would have already missed
        // (staging read null, so a batched-write-from-staged-decision
        // implementation would silently REPLACE this row). The cure's
        // per-row re-check inside commitRestore's own transaction must see
        // THIS row, not the null Phase-1 saw, because the read happens at
        // write time, not at staging time.
        db.loudnessMeasurementDao().upsert(
            measurementRow(
                songId = 100L,
                fingerprint = "song one|an artist|180000",
                fileSize = 40_000_000L,
                integratedLufs = -14.0,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )

        val archive = (LoudnessArchiveIo.preview(bytes) as LoudnessArchiveIo.ImportPreview.Ok).archive
        val result = LoudnessArchiveIo.commitRestore(db, archive)

        assertEquals(
            "The concurrent SCANNED write must be honored even though it landed after " +
                "this run's own resolution/staging phase would have seen no row",
            0,
            result.matched,
        )
        assertEquals(1, result.matchedButSkippedAlreadyMeasured)
        val row = db.loudnessMeasurementDao().findBySongId(100L)
        assertEquals(
            "The concurrent scanner's SCANNED value must survive untouched — never clobbered",
            -14.0,
            row!!.integratedLufs,
            0.0,
        )
        assertEquals(LoudnessProvenance.SCANNED, row.provenance)
    }

    // =========================================================================
    // (f) Corrupted / truncated / wrong-version file — lawful refusal,
    //     never a crash, never a partial import.
    // =========================================================================

    @Test
    fun `garbage bytes are refused as Malformed, never thrown past preview()`() {
        val garbage = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val preview = LoudnessArchiveIo.preview(garbage)
        assertTrue(preview is LoudnessArchiveIo.ImportPreview.Malformed)
    }

    @Test
    fun `truncated gzip is refused as Malformed`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 100L)))
        db.loudnessMeasurementDao().upsert(measurementRow(songId = 100L))
        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)

        val truncated = bytes.copyOf(bytes.size / 2)
        val preview = LoudnessArchiveIo.preview(truncated)
        assertTrue(preview is LoudnessArchiveIo.ImportPreview.Malformed)
    }

    @Test
    fun `a formatVersion above CURRENT is refused as FormatTooNew`() {
        val futureArchive = LoudnessArchive(
            formatVersion = LoudnessArchive.CURRENT_FORMAT_VERSION + 1,
            issuedSec = 0L,
            targetLufs = -18.0,
            rowCount = 0,
            rows = emptyList(),
        )
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val plaintext = json.encodeToString(LoudnessArchive.serializer(), futureArchive).toByteArray(Charsets.UTF_8)
        val bytes = gzipForTest(plaintext)

        val preview = LoudnessArchiveIo.preview(bytes)
        assertTrue(preview is LoudnessArchiveIo.ImportPreview.FormatTooNew)
    }

    @Test
    fun `a rowCount that does not match the carried row list is refused as Malformed`() {
        // Logis [P2] fixup — a hand-edited or corrupted archive whose
        // self-describing header lies about its own row count must be
        // refused, not silently trusted.
        val mismatchedArchive = LoudnessArchive(
            formatVersion = LoudnessArchive.CURRENT_FORMAT_VERSION,
            issuedSec = 0L,
            targetLufs = -18.0,
            rowCount = 5, // declares 5 but carries 1 below
            rows = listOf(
                LoudnessArchive.Row(
                    fingerprint = "song|artist|180000",
                    bitDepth = 16,
                    sampleRate = 44_100,
                    mimeType = "audio/flac",
                    fileSize = 1_000L,
                    integratedLufs = -18.0,
                    truePeakDbtp = -1.0,
                    measuredAtMs = 0L,
                    provenance = "SCANNED",
                    reverifyPending = false,
                ),
            ),
        )
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val plaintext = json.encodeToString(LoudnessArchive.serializer(), mismatchedArchive).toByteArray(Charsets.UTF_8)
        val bytes = gzipForTest(plaintext)

        val preview = LoudnessArchiveIo.preview(bytes)
        assertTrue(
            "a rowCount/rows.size mismatch must be refused as Malformed, never silently trusted",
            preview is LoudnessArchiveIo.ImportPreview.Malformed,
        )
    }

    @Test
    fun `preview never mutates the database — parse fully before any write`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 100L)))
        db.loudnessMeasurementDao().upsert(measurementRow(songId = 100L))
        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)

        val countBefore = db.loudnessMeasurementDao().count()
        LoudnessArchiveIo.preview(bytes)
        val countAfter = db.loudnessMeasurementDao().count()

        assertEquals("preview() must never write to the database", countBefore, countAfter)
    }

    // =========================================================================
    // Remediation Wave 2 [P2] cure (item 10) — a METADATA_RETAG (tier-2,
    // all-but-fileSize) restore match must force reverifyPending = true on
    // write, per LoudnessAnchor's own tier-2 opportunistic-re-verify
    // contract — never merely carry over whatever the archive's own
    // exporting device happened to have flagged.
    // =========================================================================

    @Test
    fun `a METADATA_RETAG restore match forces reverifyPending true regardless of the archive row's own flag`() = runBlocking {
        // Export-time state: fileSize 40_000_000L, reverifyPending false (a
        // straightforward STRICT-tier row on the exporting device).
        db.songDao().upsert(listOf(songEntity(id = 100L, title = "Song One", fileSize = 40_000_000L)))
        db.loudnessMeasurementDao().upsert(
            measurementRow(songId = 100L, fingerprint = "song one|an artist|180000", fileSize = 40_000_000L),
        )
        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)

        // Restore-time library: same file, but a metadata-only retag changed
        // fileSize (tag-block churn) — a tier-2 (METADATA_RETAG) match, never
        // tier-1 (STRICT).
        db.openHelper.writableDatabase.execSQL("DELETE FROM loudness_measurements")
        db.openHelper.writableDatabase.execSQL("DELETE FROM songs")
        db.songDao().upsert(listOf(songEntity(id = 100L, title = "Song One", fileSize = 41_000_000L)))

        val archive = (LoudnessArchiveIo.preview(bytes) as LoudnessArchiveIo.ImportPreview.Ok).archive
        assertFalse("sanity: the archive's own carried flag is false", archive.rows.single().reverifyPending)

        val result = LoudnessArchiveIo.commitRestore(db, archive)

        assertEquals(1, result.matched)
        val restored = db.loudnessMeasurementDao().findBySongId(100L)
        assertTrue(
            "a METADATA_RETAG restore match must force reverifyPending = true, " +
                "per LoudnessAnchor's own tier-2 contract — never carry the archive's own flag verbatim",
            restored!!.reverifyPending,
        )
        assertEquals(
            "the tier-2 accept must also refresh the stored fileSize to the LIVE value",
            41_000_000L,
            restored.fileSize,
        )
    }

    @Test
    fun `a STRICT-tier restore match carries the archive row's reverifyPending flag verbatim`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 100L, title = "Song One", fileSize = 40_000_000L)))
        db.loudnessMeasurementDao().upsert(
            measurementRow(songId = 100L, fingerprint = "song one|an artist|180000", fileSize = 40_000_000L),
        )
        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)

        // Restore onto the SAME (unchanged) anchor — a STRICT (tier-1) match.
        db.openHelper.writableDatabase.execSQL("DELETE FROM loudness_measurements")
        val archive = (LoudnessArchiveIo.preview(bytes) as LoudnessArchiveIo.ImportPreview.Ok).archive

        val result = LoudnessArchiveIo.commitRestore(db, archive)

        assertEquals(1, result.matched)
        assertFalse(
            "a STRICT-tier match must carry the archive's own reverifyPending value unchanged, never force it true",
            db.loudnessMeasurementDao().findBySongId(100L)!!.reverifyPending,
        )
    }

    // =========================================================================
    // Remediation Wave 2 [P1] cure (item 3) — Phase 2 chunking (RESTORE_CHUNK_SIZE
    // rows per transaction) must not change the per-row outcome for a staged
    // set spanning MULTIPLE chunks — the chunk boundary is invisible to the
    // per-songId correctness the class KDoc describes.
    // =========================================================================

    @Test
    fun `restore correctness holds across a staged set spanning multiple chunk boundaries`() = runBlocking {
        val rowCount = LoudnessArchiveIo.RESTORE_CHUNK_SIZE + 5
        val songs = (1..rowCount).map { i ->
            songEntity(id = i.toLong(), title = "Song $i", fileSize = 40_000_000L + i)
        }
        db.songDao().upsert(songs)
        songs.forEach { song ->
            db.loudnessMeasurementDao().upsert(
                measurementRow(
                    songId = song.id,
                    fingerprint = "song ${song.id}|an artist|180000",
                    fileSize = song.fileSize,
                    integratedLufs = -17.5,
                ),
            )
        }
        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)

        db.openHelper.writableDatabase.execSQL("DELETE FROM loudness_measurements")
        // One song (mid-set) already carries a live SCANNED measurement —
        // must survive untouched regardless of which chunk it falls in.
        val protectedSongId = songs[RESTORE_CHUNK_MIDPOINT_OFFSET].id
        db.loudnessMeasurementDao().upsert(
            measurementRow(
                songId = protectedSongId,
                fingerprint = "song $protectedSongId|an artist|180000",
                fileSize = songs[RESTORE_CHUNK_MIDPOINT_OFFSET].fileSize,
                integratedLufs = -9.0,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )

        val archive = (LoudnessArchiveIo.preview(bytes) as LoudnessArchiveIo.ImportPreview.Ok).archive
        val result = LoudnessArchiveIo.commitRestore(db, archive)

        assertEquals(rowCount - 1, result.matched)
        assertEquals(1, result.matchedButSkippedAlreadyMeasured)
        assertEquals(0, result.skippedAmbiguous)
        assertEquals(-9.0, db.loudnessMeasurementDao().findBySongId(protectedSongId)!!.integratedLufs, 0.0)
        // Spot-check the last row (guaranteed to fall in the SECOND chunk)
        // restored correctly too.
        assertEquals(-17.5, db.loudnessMeasurementDao().findBySongId(rowCount.toLong())!!.integratedLufs, 0.0)
    }

    // ── Local GZIP helpers (mirrors LoudnessArchiveIo's private ones — kept
    // separate here since those are private to the production object). ────

    private fun gzipForTest(plaintext: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(out).use { it.write(plaintext) }
        return out.toByteArray()
    }

    private fun gunzipForTest(compressed: ByteArray): ByteArray =
        java.util.zip.GZIPInputStream(compressed.inputStream()).use { it.readBytes() }
}
