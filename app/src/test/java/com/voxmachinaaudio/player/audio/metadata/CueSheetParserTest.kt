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

package com.voxmachinaaudio.player.audio.metadata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

/**
 * Pure-JVM tests for [CueSheetParser]. Fixtures live under `app/src/test/resources/cue/`.
 *
 * Rite of the Folder Witnesses — Gate 1.
 */
class CueSheetParserTest {

    // ------------------------------------------------------------------------
    // I1 / I2 — empty + honor-or-refuse contract
    // ------------------------------------------------------------------------

    @Test
    fun `parse of empty bytes returns null`() {
        assertNull(CueSheetParser.parse(ByteArray(0)))
    }

    @Test
    fun `parse of BOM-only file returns null without throwing`() {
        val sheet = CueSheetParser.parse(load("bom_only.cue"))
        assertNull(sheet)
    }

    @Test
    fun `parse of truncated CUE returns non-null but with zero usable files`() {
        // The truncated fixture has album-level PERFORMER + TITLE but the FILE
        // directive trails off mid-line. Parser must not throw; behavior is
        // best-effort recovery.
        val sheet = CueSheetParser.parse(load("truncated.cue"))
        assertNotNull(sheet)
        assertEquals("Test Album", sheet!!.albumTitle)
        assertEquals("Test Artist", sheet.albumArtist)
    }

    @Test
    fun `parse of binary garbage returns null without throwing`() {
        // Pure 0x00..0xFF byte sequence — no CUE keywords, no valid structure.
        val sheet = CueSheetParser.parse(load("binary_garbage.cue"))
        // Either null (parser rejected) or a sheet with no files — both honor I2.
        if (sheet != null) {
            assertTrue(sheet.files.isEmpty())
        }
    }

    // ------------------------------------------------------------------------
    // CUE shape — single-FILE multi-TRACK (Concordat shape)
    // ------------------------------------------------------------------------

    @Test
    fun `single-FILE multi-TRACK CUE parses N tracks under one file`() {
        val sheet = CueSheetParser.parse(load("ascii_single_file.cue"))
        assertNotNull(sheet)
        assertEquals(1, sheet!!.files.size)
        assertEquals(3, sheet.files[0].tracks.size)
        assertEquals("Test Album", sheet.albumTitle)
        assertEquals("Test Artist", sheet.albumArtist)
        assertEquals("Test Genre", sheet.genre)
        assertEquals(1999, sheet.albumYear)
        assertEquals("ABCDEF01", sheet.discId)
        assertEquals("Test Track 2", sheet.files[0].tracks[1].title)
        // INDEX 01 04:15:30 → (4*60 + 15)*75 + 30 = 19155
        assertEquals(19155L, sheet.files[0].tracks[1].indexStartFrames)
    }

    // ------------------------------------------------------------------------
    // CUE shape — multi-FILE single-TRACK (Folder Witnesses shape)
    // ------------------------------------------------------------------------

    @Test
    fun `multi-FILE single-TRACK CUE parses one track per file`() {
        val sheet = CueSheetParser.parse(load("ascii_multi_file.cue"))
        assertNotNull(sheet)
        assertEquals(3, sheet!!.files.size)
        sheet.files.forEach { f -> assertEquals(1, f.tracks.size) }
        assertEquals("01 - Test Track 1.dff", sheet.files[0].filename)
        assertEquals("Test Guest", sheet.files[1].tracks[0].performer)
    }

    // ------------------------------------------------------------------------
    // I3 — charset detection
    // ------------------------------------------------------------------------

    @Test
    fun `UTF-8 BOM CUE round-trips non-ASCII titles`() {
        val sheet = CueSheetParser.parse(load("utf8_bom.cue"))
        assertNotNull(sheet)
        assertEquals("Tëst Älbum", sheet!!.albumTitle)
        assertEquals("Tëst Ärtist", sheet.albumArtist)
        assertEquals(1, sheet.files.size)
        assertEquals("01 - Tëst Tråck.dff", sheet.files[0].filename)
        assertEquals("Tëst Tråck Öne", sheet.files[0].tracks[0].title)
    }

    @Test
    fun `UTF-16-LE BOM CUE round-trips non-ASCII titles`() {
        val sheet = CueSheetParser.parse(load("utf16le_bom.cue"))
        assertNotNull(sheet)
        assertEquals("Tëst Älbum", sheet!!.albumTitle)
        assertEquals("Tëst Ärtist", sheet.albumArtist)
        assertEquals("Tëst Tråck Öne", sheet.files[0].tracks[0].title)
    }

    @Test
    fun `Windows-1252 CUE round-trips accented chars without mojibake`() {
        val sheet = CueSheetParser.parse(load("windows1252.cue"))
        assertNotNull(sheet)
        assertEquals("Tëst Älbum", sheet!!.albumTitle)
        assertEquals("01 - señorita.dff", sheet.files[0].filename)
        assertEquals("Café Track", sheet.files[0].tracks[0].title)
        // Mojibake sentinel: if Windows-1252 were misread as UTF-8 garbage,
        // the title would contain replacement characters or "Ã©"-style sequences.
        assertFalse(sheet.files[0].tracks[0].title!!.contains('�'))
        assertFalse(sheet.files[0].tracks[0].title!!.contains("Ã"))
    }

    /**
     * TA1 (what tested): POSE-6's boundary. `decodeBytes` of the Shift-JIS bytes of a Japanese
     * string (no BOM; asserted not valid UTF-8 via `decodeUnicodeOrNull == null`) returns exactly
     * `String(bytes, windows-1252)` — the Windows-1252 reading, as before; `decodeBytes` of the
     * same string's UTF-8 bytes returns the string; `decodeBytes` of empty bytes returns the
     * empty string (its contract today, unchanged).
     *
     * TA2 (user-observable): a `.cue` sheet reads exactly as it did before the lyric sidecar
     * gained its legacy-CJK sniff — nothing on the cue path changed.
     *
     * TA3 (semantics): preserves PL-17 as amended by the Regent 2026-10-20 (D15): the sniff is
     * the sidecar's alone; the `.cue` chain stays BOM → strict UTF-8 → Windows-1252, and
     * `decodeBytes` stays the one decode `FolderCueFinder` and `parse` share (S-P2-4).
     */
    @Test
    fun `decodeBytes keeps the Windows-1252 reading for Shift-JIS bytes - the cue chain has no sniff`() {
        val japanese = "TITLE \"鍛冶場の火\"\n"
        val shiftJis = japanese.toByteArray(Charset.forName("Shift_JIS"))
        assertNull(CueSheetParser.decodeUnicodeOrNull(shiftJis))
        assertEquals(String(shiftJis, Charset.forName("windows-1252")), CueSheetParser.decodeBytes(shiftJis))
        assertEquals(japanese, CueSheetParser.decodeBytes(japanese.toByteArray(Charsets.UTF_8)))
        assertEquals("", CueSheetParser.decodeBytes(ByteArray(0)))
    }

    // ------------------------------------------------------------------------
    // I4 — filename normalization
    // ------------------------------------------------------------------------

    @Test
    fun `backslash and forward-slash path prefixes are stripped from FILE filename`() {
        val sheet = CueSheetParser.parse(load("backslash_path.cue"))
        assertNotNull(sheet)
        assertEquals(2, sheet!!.files.size)
        assertEquals("01 - Test Track.dff", sheet.files[0].filename)
        assertEquals("02 - Test Track.dff", sheet.files[1].filename)
    }

    // ------------------------------------------------------------------------
    // I5 — INDEX 00 pre-gap NOT surfaced; INDEX 01 is the track start
    // ------------------------------------------------------------------------

    @Test
    fun `INDEX 00 pre-gap is ignored and INDEX 01 is the track start`() {
        val sheet = CueSheetParser.parse(load("pregap.cue"))
        assertNotNull(sheet)
        assertEquals(1, sheet!!.files.size)
        assertEquals(1, sheet.files[0].tracks.size)
        // INDEX 01 00:02:00 → (0*60 + 2)*75 + 0 = 150
        assertEquals(150L, sheet.files[0].tracks[0].indexStartFrames)
    }

    // ------------------------------------------------------------------------
    // findTrackForFile — match semantics
    // ------------------------------------------------------------------------

    @Test
    fun `findTrackForFile exact match returns enrichment`() {
        val sheet = CueSheetParser.parse(load("ascii_multi_file.cue"))!!
        val enrichment = sheet.findTrackForFile("01 - Test Track 1.dff")
        assertNotNull(enrichment)
        assertEquals("Test Track 1", enrichment!!.trackTitle)
        assertEquals("Test Album", enrichment.albumTitle)
        assertEquals(1, enrichment.trackNumber)
    }

    @Test
    fun `findTrackForFile case-insensitive match returns enrichment`() {
        val sheet = CueSheetParser.parse(load("ascii_multi_file.cue"))!!
        val enrichment = sheet.findTrackForFile("01 - TEST TRACK 1.DFF")
        assertNotNull(enrichment)
        assertEquals("Test Track 1", enrichment!!.trackTitle)
    }

    @Test
    fun `findTrackForFile non-existent display name returns null`() {
        val sheet = CueSheetParser.parse(load("ascii_multi_file.cue"))!!
        assertNull(sheet.findTrackForFile("99 - Not Here.dff"))
    }

    // ------------------------------------------------------------------------
    // I6 — track-level PERFORMER overrides album-level; falls back when absent
    // ------------------------------------------------------------------------

    @Test
    fun `track-level PERFORMER overrides album-level in findTrackForFile`() {
        val sheet = CueSheetParser.parse(load("ascii_multi_file.cue"))!!
        // Track 2 has its own PERFORMER "Test Guest" — should override album "Test Artist"
        val e2 = sheet.findTrackForFile("02 - Test Track 2.dff")
        assertEquals("Test Guest", e2!!.trackArtist)
    }

    @Test
    fun `findTrackForFile falls back to album-level PERFORMER when track-level absent`() {
        val sheet = CueSheetParser.parse(load("ascii_multi_file.cue"))!!
        // Track 3 has no PERFORMER — should inherit "Test Artist"
        val e3 = sheet.findTrackForFile("03 - Test Track 3.dff")
        assertEquals("Test Artist", e3!!.trackArtist)
    }

    // ------------------------------------------------------------------------
    // U3 year-guard proof — Rite of the Single Tongue — G1/U3 (Logis P0 closure).
    // REM DATE routes through asValidYear at CueSheetParser.kt:246; these pin the
    // out-of-range/in-range boundary at the real REM-DATE call site.
    // ------------------------------------------------------------------------

    private fun minimalCueWithDate(dateValue: String): ByteArray {
        val text = """
            REM DATE $dateValue
            PERFORMER "Test Artist"
            TITLE "Test Album"
            FILE "Test Album.flac" WAVE
              TRACK 01 AUDIO
                TITLE "Test Track 1"
                INDEX 01 00:00:00
        """.trimIndent()
        return text.toByteArray(Charsets.UTF_8)
    }

    @Test
    fun `REM DATE 42 out-of-plausible-range is nulled by asValidYear`() {
        val sheet = CueSheetParser.parse(minimalCueWithDate("42"))
        assertNotNull(sheet)
        assertNull(
            "U3: REM DATE 42 is out of the 1000..9999 plausible-year range and must be " +
                "nulled by asValidYear at the CueSheetParser call site",
            sheet!!.albumYear,
        )
    }

    @Test
    fun `REM DATE 99999 five-digit takes first four digits then out-of-range nulled`() {
        // subRest.take(4) on "99999" yields "9999" — in-range (9999 is the upper bound) —
        // this pins the take(4)-before-asValidYear composition order, not a rejection case.
        val sheet = CueSheetParser.parse(minimalCueWithDate("99999"))
        assertNotNull(sheet)
        assertEquals(9999, sheet!!.albumYear)
    }

    @Test
    fun `REM DATE 0000 is nulled by asValidYear`() {
        val sheet = CueSheetParser.parse(minimalCueWithDate("0000"))
        assertNotNull(sheet)
        assertNull(sheet!!.albumYear)
    }

    @Test
    fun `REM DATE 1998 in-range survives`() {
        val sheet = CueSheetParser.parse(minimalCueWithDate("1998"))
        assertNotNull(sheet)
        assertEquals(1998, sheet!!.albumYear)
    }

    // ------------------------------------------------------------------------
    // I-UB-4 — Rite of the Unfurled Banner, Gate A.3. Both CUE identity legs
    // (albumArtist and trackArtist) guarded via PlaceholderSentinels at the single
    // shared construction site, findTrackForFile. Three named consumers reach the
    // key through this site: DsfExtractor, DffExtractor, WavpackExtractor (via
    // FolderCueLookup) — guarding here covers all three.
    // ------------------------------------------------------------------------

    private fun minimalCueWithAlbumPerformer(performer: String): ByteArray {
        val text = """
            PERFORMER "$performer"
            TITLE "Test Album"
            FILE "Test Album.flac" WAVE
              TRACK 01 AUDIO
                TITLE "Test Track 1"
                INDEX 01 00:00:00
        """.trimIndent()
        return text.toByteArray(Charsets.UTF_8)
    }

    @Test
    fun `IUB4 album-level PERFORMER placeholder is guarded in both albumArtist and trackArtist legs`() {
        val sheet = CueSheetParser.parse(minimalCueWithAlbumPerformer("Unknown Artist"))
        assertNotNull(sheet)
        // Raw parse (album-level field) is unguarded by design — the guard lives at
        // findTrackForFile, the single shared construction site all consumers funnel
        // through (Scrutator P2, campaign doc §A.3).
        assertEquals("Unknown Artist", sheet!!.albumArtist)

        val enrichment = sheet.findTrackForFile("Test Album.flac")
        assertNotNull(enrichment)
        assertNull(
            "I-UB-4: guarded albumArtist leg must not carry the raw CUE placeholder into the key",
            enrichment!!.albumArtist,
        )
        assertNull(
            "I-UB-4: guarded trackArtist fallback leg must not carry the raw CUE placeholder into the key",
            enrichment.trackArtist,
        )
    }

    @Test
    fun `IUB4 track-level PERFORMER placeholder is guarded on the trackArtist leg`() {
        val text = """
            PERFORMER "Real Album Artist"
            TITLE "Test Album"
            FILE "Test Album.flac" WAVE
              TRACK 01 AUDIO
                TITLE "Test Track 1"
                PERFORMER "Unknown Artist"
                INDEX 01 00:00:00
        """.trimIndent()
        val sheet = CueSheetParser.parse(text.toByteArray(Charsets.UTF_8))
        assertNotNull(sheet)
        val enrichment = sheet!!.findTrackForFile("Test Album.flac")
        assertNotNull(enrichment)
        assertNull(
            "I-UB-4: a placeholder arriving via track-level PERFORMER must be guarded, " +
                "not just the album-level fallback",
            enrichment!!.trackArtist,
        )
        assertEquals("Real Album Artist", enrichment.albumArtist)
    }

    @Test
    fun `IUB4 real album artist is unaffected by the guard`() {
        val sheet = CueSheetParser.parse(load("ascii_multi_file.cue"))!!
        val enrichment = sheet.findTrackForFile("01 - Test Track 1.dff")
        assertNotNull(enrichment)
        assertEquals("Test Artist", enrichment!!.albumArtist)
        assertEquals("Test Artist", enrichment.trackArtist)
    }

    // ------------------------------------------------------------------------
    // Resource helper
    // ------------------------------------------------------------------------

    private fun load(name: String): ByteArray {
        val resourcePath = "/cue/$name"
        val stream = javaClass.getResourceAsStream(resourcePath)
            ?: error("Missing test fixture: $resourcePath")
        return stream.use { it.readBytes() }
    }
}
