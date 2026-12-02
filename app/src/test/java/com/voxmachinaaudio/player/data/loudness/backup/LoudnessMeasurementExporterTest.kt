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
 * Format + derivation proof for [LoudnessMeasurementExporter] — Rite of the
 * Unbidden Level, Gate 6 ("The Carried Measure").
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §13 G6, §16
 * "export format Mp3tag-import parity; derived RG fields equal
 * −18 − LUFS with classic-convention formatting."
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessMeasurementExporterTest {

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

    private fun songEntity(
        id: Long,
        canonicalLocation: String = "storage/emulated/0/Music",
        fileName: String = "track$id.flac",
    ) = SongEntity(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 180_000L,
        uri = "content://song/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        fileName = fileName,
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        mimeType = "audio/flac",
        fileSize = 40_000_000L,
    )

    // =========================================================================
    // Derivation values (side-effect-free function, no DB needed)
    // =========================================================================

    @Test
    fun `REPLAYGAIN_TRACK_GAIN is target minus measured LUFS`() {
        // Target is -18.0 (ratified §12.1). A track measured at -20 LUFS is
        // 2 dB quieter than target, so it needs +2 dB gain.
        assertEquals(2.0, LoudnessMeasurementExporter.deriveTrackGainDb(-20.0), 0.0001)
        // A track measured at -18 LUFS (already at target) needs 0 dB.
        assertEquals(0.0, LoudnessMeasurementExporter.deriveTrackGainDb(-18.0), 0.0001)
        // A track measured at -16 LUFS (louder than target) needs -2 dB.
        assertEquals(-2.0, LoudnessMeasurementExporter.deriveTrackGainDb(-16.0), 0.0001)
    }

    @Test
    fun `REPLAYGAIN_TRACK_PEAK is the linear amplitude ratio of the true-peak dBTP`() {
        // 0 dBTP -> full scale -> linear 1.0.
        assertEquals(1.0, LoudnessMeasurementExporter.deriveTrackPeakLinear(0.0), 0.0001)
        // -6.0206 dBTP -> linear 0.5 (classic half-amplitude reference point).
        assertEquals(0.5, LoudnessMeasurementExporter.deriveTrackPeakLinear(-6.0206), 0.001)
        // -1.0 dBTP -> linear ~0.891251.
        assertEquals(0.891251, LoudnessMeasurementExporter.deriveTrackPeakLinear(-1.0), 0.0001)
    }

    /**
     * TA1 (what tested): Calls deriveTrackPeakLinear with true peaks above
     *   0 dBTP (+0.0826, the fs/4 45° sine's Annex 2 figure; +1.9982, the
     *   full-scale square's — both from LoudnessAccumulatorTest) and asserts
     *   the linear ratios 1.00956 and 1.258665, each above 1.0; then renders
     *   one row with +1.9982 dBTP and asserts the raw column reads "2.00"
     *   and REPLAYGAIN_TRACK_PEAK reads "1.258665".
     * TA2 (user-observable): An exported tag file carries a peak above 1.0
     *   for a master that truly overs, so another player honouring
     *   REPLAYGAIN_TRACK_PEAK refuses the boost too, instead of reading a
     *   sample-peak 0.707 and granting it.
     * TA3 (semantics): Preserves I-TB-5 (Rite of the True Boundary §7): the
     *   export field keeps its meaning, 10^(dBTP/20), and only its value
     *   becomes true; a true peak above full scale is written, never
     *   clamped to 1.0.
     */
    @Test
    fun `REPLAYGAIN_TRACK_PEAK exceeds 1_0 for a true peak above 0 dBTP`() {
        assertEquals(1.00956, LoudnessMeasurementExporter.deriveTrackPeakLinear(0.0826), 0.0001)
        assertEquals(1.258665, LoudnessMeasurementExporter.deriveTrackPeakLinear(1.9982), 0.00001)
        assertTrue(LoudnessMeasurementExporter.deriveTrackPeakLinear(0.0826) > 1.0)

        val csv = LoudnessMeasurementExporter.renderCsv(
            listOf(
                LoudnessMeasurementExporter.Row(
                    path = "storage/emulated/0/Music/square.flac",
                    integratedLufs = -10.0,
                    truePeakDbtp = 1.9982,
                ),
            ),
        )
        val fields = csv.lines()[1].split(";")
        assertEquals("2.00", fields[2])
        assertEquals("1.258665", fields[4])
    }

    // =========================================================================
    // CSV rendering format
    // =========================================================================

    @Test
    fun `renderCsv emits a semicolon-delimited header naming Mp3tag placeholder tokens`() {
        val csv = LoudnessMeasurementExporter.renderCsv(emptyList())
        val headerLine = csv.lines().first()

        assertEquals(
            "%_filename%;INTEGRATED_LUFS;TRUE_PEAK_DBTP;REPLAYGAIN_TRACK_GAIN;REPLAYGAIN_TRACK_PEAK",
            headerLine,
        )
    }

    @Test
    fun `renderCsv never emits album-gain columns`() {
        val csv = LoudnessMeasurementExporter.renderCsv(emptyList())
        assertFalse(csv.contains("ALBUM"))
    }

    @Test
    fun `renderCsv formats one row with raw truth and derived classic-convention fields`() {
        val rows = listOf(
            LoudnessMeasurementExporter.Row(
                path = "storage/emulated/0/Music/track1.flac",
                integratedLufs = -20.0,
                truePeakDbtp = -1.0,
            ),
        )
        val csv = LoudnessMeasurementExporter.renderCsv(rows)
        val dataLine = csv.lines()[1]
        val fields = dataLine.split(";")

        assertEquals("storage/emulated/0/Music/track1.flac", fields[0])
        assertEquals("-20.00", fields[1])
        assertEquals("-1.00", fields[2])
        assertEquals("+2.00 dB", fields[3])
        assertEquals("0.891251", fields[4])
    }

    @Test
    fun `a path containing a semicolon is quoted RFC4180-style`() {
        val rows = listOf(
            LoudnessMeasurementExporter.Row(
                path = "storage/weird;path/track.flac",
                integratedLufs = -18.0,
                truePeakDbtp = -3.0,
            ),
        )
        val csv = LoudnessMeasurementExporter.renderCsv(rows)
        val dataLine = csv.lines()[1]

        assertTrue(dataLine.startsWith("\"storage/weird;path/track.flac\";"))
    }

    @Test
    fun `a path containing a double quote is quoted with the embedded quote doubled`() {
        // Logis [P2] test-completeness fixup — RFC 4180 escapes an embedded
        // quote by doubling it (" -> ""), inside an outer quoted field.
        val rows = listOf(
            LoudnessMeasurementExporter.Row(
                path = "storage/say \"hello\"/track.flac",
                integratedLufs = -18.0,
                truePeakDbtp = -3.0,
            ),
        )
        val csv = LoudnessMeasurementExporter.renderCsv(rows)
        val dataLine = csv.lines()[1]

        assertTrue(
            "embedded quotes must be doubled and the whole field wrapped in quotes",
            dataLine.startsWith("\"storage/say \"\"hello\"\"/track.flac\";"),
        )
    }

    @Test
    fun `a path containing an embedded newline is quoted so the row stays on one CSV record`() {
        // Logis [P2] test-completeness fixup — a bare embedded newline would
        // otherwise split one logical row across two lines when read back
        // with csv.lines(); RFC 4180 requires quoting whenever the field
        // contains a newline.
        val rows = listOf(
            LoudnessMeasurementExporter.Row(
                path = "storage/weird\npath/track.flac",
                integratedLufs = -18.0,
                truePeakDbtp = -3.0,
            ),
        )
        val csv = LoudnessMeasurementExporter.renderCsv(rows)

        // The header is line 0; everything from line 1 onward is the
        // (quoted, newline-preserving) single data row plus its trailing
        // empty split-artifact from the final '\n' renderCsv appends.
        val header = csv.lines().first()
        assertEquals(
            "%_filename%;INTEGRATED_LUFS;TRUE_PEAK_DBTP;REPLAYGAIN_TRACK_GAIN;REPLAYGAIN_TRACK_PEAK",
            header,
        )
        assertTrue(
            "the path field must be quoted because it contains an embedded newline",
            csv.contains("\"storage/weird\npath/track.flac\";"),
        )
    }

    @Test
    fun `a path containing a bare carriage return with no accompanying line feed is quoted`() {
        // Remediation Wave 2 [P2] cure (item 11) — the prior check tested
        // only '\n'; a lone '\r' (no '\n') left unquoted would split a row
        // mid-field for any RFC 4180 line-based reader (Mp3tag included)
        // that treats a bare CR as a row terminator.
        val rows = listOf(
            LoudnessMeasurementExporter.Row(
                path = "storage/weird\rpath/track.flac",
                integratedLufs = -18.0,
                truePeakDbtp = -3.0,
            ),
        )
        val csv = LoudnessMeasurementExporter.renderCsv(rows)

        assertTrue(
            "the path field must be quoted because it contains a bare carriage return",
            csv.contains("\"storage/weird\rpath/track.flac\";"),
        )
    }

    // =========================================================================
    // Collection — only measured songs are exportable; path-keyed via
    // canonicalLocation/fileName.
    // =========================================================================

    @Test
    fun `collectRows only includes measured songs, path-keyed and sorted`() = runBlocking {
        db.songDao().upsert(
            listOf(
                songEntity(id = 1L, canonicalLocation = "music/b", fileName = "second.flac"),
                songEntity(id = 2L, canonicalLocation = "music/a", fileName = "first.flac"),
                songEntity(id = 3L, canonicalLocation = "music/c", fileName = "unmeasured.flac"),
            ),
        )
        db.loudnessMeasurementDao().upsert(
            LoudnessMeasurementEntity(
                songId = 1L,
                fingerprint = "fp1",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1L,
                integratedLufs = -19.0,
                truePeakDbtp = -1.0,
                measuredAtMs = 0L,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )
        db.loudnessMeasurementDao().upsert(
            LoudnessMeasurementEntity(
                songId = 2L,
                fingerprint = "fp2",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1L,
                integratedLufs = -21.0,
                truePeakDbtp = -2.0,
                measuredAtMs = 0L,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )
        // songId 3 has no measurement row — must be excluded.

        val rows = LoudnessMeasurementExporter.collectRows(db)

        assertEquals(2, rows.size)
        // Sorted by path — "music/a/first.flac" before "music/b/second.flac".
        assertEquals("music/a/first.flac", rows[0].path)
        assertEquals(-21.0, rows[0].integratedLufs, 0.0)
        assertEquals("music/b/second.flac", rows[1].path)
        assertEquals(-19.0, rows[1].integratedLufs, 0.0)
    }

    @Test
    fun `a measurement row with no matching live song is never exported`() = runBlocking {
        // Logis [P2] test-completeness fixup — the reverse orphan direction
        // from the existing "unmeasured song excluded" test: a stored
        // loudness_measurements row whose songId no longer names any live
        // `songs` row (e.g. the library was rescanned/rebuilt and the
        // measurement row hasn't been remapped/orphan-swept yet) must never
        // surface in the export — collectRows joins FROM the live songs
        // table, so an orphaned measurement with no live counterpart is
        // structurally excluded, never a stale/dangling CSV row.
        db.songDao().upsert(listOf(songEntity(id = 1L, canonicalLocation = "music/a", fileName = "first.flac")))
        db.loudnessMeasurementDao().upsert(
            LoudnessMeasurementEntity(
                songId = 1L,
                fingerprint = "fp1",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1L,
                integratedLufs = -19.0,
                truePeakDbtp = -1.0,
                measuredAtMs = 0L,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )
        // An orphaned measurement row — songId 999 names no live song at all.
        db.loudnessMeasurementDao().upsert(
            LoudnessMeasurementEntity(
                songId = 999L,
                fingerprint = "fp-orphan",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1L,
                integratedLufs = -30.0,
                truePeakDbtp = -5.0,
                measuredAtMs = 0L,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )

        val rows = LoudnessMeasurementExporter.collectRows(db)

        assertEquals(
            "an orphaned measurement row (no live song) must never appear in the export",
            1,
            rows.size,
        )
        assertEquals("music/a/first.flac", rows.single().path)
    }
}
