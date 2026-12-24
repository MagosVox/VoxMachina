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
 */

package com.voxmachinaaudio.player.data.loudness

import com.voxmachinaaudio.player.audio.assay.TempoGrid
import androidx.room.Room
import com.voxmachinaaudio.player.audio.assay.AssayResult
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.dedup.computeFingerprint
import com.voxmachinaaudio.player.data.loudness.backup.LoudnessArchiveIo
import com.voxmachinaaudio.player.data.loudness.scan.AssayHarvest
import kotlinx.coroutines.runBlocking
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

/** The two writers that cannot measure tempo, the assay harvest and the archive restore, against stored tempo. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TempoPreservedByWritersTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    private val song = SongEntity(
        id = 1L, title = "Song", artist = "Artist", album = "Album", albumId = 1L, durationMs = 180_000L,
        uri = "content://song/1", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "loc/1", fileName = "t.flac", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100,
        mimeType = "audio/flac", fileSize = 40_000_000L,
    )

    private fun stored(provenance: LoudnessProvenance, lowBand: Boolean, tempo: TempoGrid) = LoudnessMeasurementEntity(
        songId = 1L, fingerprint = computeFingerprint(song), bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac",
        fileSize = 40_000_000L, integratedLufs = -20.0, truePeakDbtp = -2.0, measuredAtMs = 1_000L,
        provenance = provenance,
        lowPeakDbtp = if (lowBand) -9.0 else null,
        shapingPeakDbtp = if (lowBand) 2.5 else null,
        upperPeakDbtp = if (lowBand) -12.0 else null,
        tempoGrid = tempo,
    )

    private suspend fun tempo() = db.loudnessMeasurementDao().findBySongId(1L)!!.tempoGrid

    private val harvest = AssayResult(sealed = true, integratedLoudnessLufs = -18.0, truePeakDbtp = -1.0)

    /**
     * TA1: a stored row with tempo (with a beat and without, with and without low-band scalars), then
     *   `AssayHarvest.harvest` for the same song; then for a song whose MIME type changed.
     * TA2: opening a song's assay never makes the app decode it again for tempo; a replaced file drops the old beat.
     * TA3: local contract: the tempo preserve rule, independent of the low-band state.
     */
    @Test
    fun `the assay harvest keeps tempo for the same audio and drops it for different audio`() = runBlocking {
        db.songDao().upsert(listOf(song))
        for (lowBand in listOf(true, false)) for (grid in listOf(foundTempo, noTempo)) {
            db.loudnessMeasurementDao().upsert(stored(LoudnessProvenance.SCANNED, lowBand, grid))
            assertTrue(AssayHarvest.harvest(db.loudnessMeasurementDao(), song, harvest))
            assertEquals("low=$lowBand", grid, tempo())
        }
        db.loudnessMeasurementDao().upsert(stored(LoudnessProvenance.SCANNED, false, foundTempo))
        assertTrue(AssayHarvest.harvest(db.loudnessMeasurementDao(), song.copy(mimeType = "audio/wav"), harvest))
        assertNull(tempo())
    }

    /**
     * TA1: exports a RESTORED row, replaces it with one carrying tempo (with and without low-band scalars) and
     *   restores the archive; then again after the file's MIME type changed. Also asserts the archive restores no
     *   tempo onto an empty store.
     * TA2: restoring a loudness backup never erases the beat positions already found for the same songs.
     * TA3: local contract: the archive format does not carry the tempo column; the restore preserves them.
     */
    @Test
    fun `the archive restore keeps tempo for the same audio and never carries it`() = runBlocking {
        db.songDao().upsert(listOf(song))
        db.loudnessMeasurementDao().upsert(stored(LoudnessProvenance.RESTORED, true, foundTempo))
        val bytes = LoudnessArchiveIo.collectAndCompress(db, issuedSec = 1_700_000_000L)
        val archive = (LoudnessArchiveIo.preview(bytes) as LoudnessArchiveIo.ImportPreview.Ok).archive

        for (lowBand in listOf(true, false)) for (grid in listOf(foundTempo, noTempo)) {
            db.loudnessMeasurementDao().upsert(stored(LoudnessProvenance.RESTORED, lowBand, grid))
            assertEquals(1, LoudnessArchiveIo.commitRestore(db, archive).matched)
            assertEquals("low=$lowBand", grid, tempo())
        }

        db.openHelper.writableDatabase.execSQL("DELETE FROM loudness_measurements")
        assertEquals(1, LoudnessArchiveIo.commitRestore(db, archive).matched)
        assertNull(tempo())

        db.loudnessMeasurementDao().upsert(stored(LoudnessProvenance.RESTORED, false, foundTempo).copy(mimeType = "audio/wav"))
        assertEquals(1, LoudnessArchiveIo.commitRestore(db, archive).matched)
        assertNull("the replaced row described other audio", tempo())
    }
}
