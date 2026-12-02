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

package com.voxmachinaaudio.player.data.lyrics

import com.voxmachinaaudio.player.data.Id3WalkMode
import com.voxmachinaaudio.player.data.Id3v2FrameDecoder
import com.voxmachinaaudio.player.data.lyrics.Id3TestTags.ISO_8859_1
import com.voxmachinaaudio.player.data.lyrics.Id3TestTags.UTF16_BE
import com.voxmachinaaudio.player.data.lyrics.Id3TestTags.UTF16_BOM
import com.voxmachinaaudio.player.data.lyrics.Id3TestTags.UTF8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.lang.management.ManagementFactory

/**
 * The ID3v2 lyric arms of [Id3v2FrameDecoder] — `USLT`/`ULT` and `SYLT`/`SLT` — and the
 * play-time walk mode that skips picture bodies. Rite of the Inscribed Verse, G2 (b)/(d).
 * Pure JVM.
 */
class Id3v2LyricFramesTest {

    private fun lyrics(tag: ByteArray, mode: Id3WalkMode = Id3WalkMode.IDENTITY): List<LyricCandidate> =
        Id3v2FrameDecoder.decode(tag, mode)!!.lyricCandidates

    private fun uslt(text: String) = LyricCandidate(LyricCarrier.ID3_USLT, text)

    /**
     * TA1 (what tested): decodes `USLT` (v2.3 and v2.4) and `ULT` (v2.2) frames in ISO-8859-1,
     * UTF-16 with BOM and a non-empty descriptor, UTF-16BE, and UTF-8, and asserts each yields
     * one `ID3_USLT` candidate whose text is byte-for-byte the written text, newlines and
     * double spaces included; a UTF-16 text with no BOM of its own still decodes.
     *
     * TA2 (user-observable): lyrics embedded by any tagger show with their line breaks and
     * accents intact (they are not flattened to one line like a title would be).
     *
     * TA3 (semantics): preserves campaign §2 (USLT/ULT carrier, verbatim, never normalised, PL-2
     * lyrics ride a passthrough, not the identity-text witnesses) and ID3v2.3 §4.9 / v2.4 §4.8
     * frame layout.
     */
    @Test
    fun uslt_is_verbatim_across_versions_and_encodings() {
        val text = "Zeile eins\nZeile  zwei ü\n\nCoda"
        val v23 = Id3TestTags.tag(
            3,
            Id3TestTags.frame23("USLT", Id3TestTags.usltBody(ISO_8859_1, "line one\nline  two")) +
                Id3TestTags.frame23("USLT", Id3TestTags.usltBody(UTF16_BOM, text, descriptor = "d")),
        )
        assertEquals(listOf(uslt("line one\nline  two"), uslt(text)), lyrics(v23))

        val v24 = Id3TestTags.tag(
            4,
            Id3TestTags.frame24("USLT", Id3TestTags.usltBody(UTF8, "日本語\n二行目")) +
                Id3TestTags.frame24("USLT", Id3TestTags.usltBody(UTF16_BE, text)),
        )
        assertEquals(listOf(uslt("日本語\n二行目"), uslt(text)), lyrics(v24))

        val v22 = Id3TestTags.tag(2, Id3TestTags.frame22("ULT", Id3TestTags.usltBody(ISO_8859_1, "old\ntag")))
        assertEquals(listOf(uslt("old\ntag")), lyrics(v22))

        val noBom = Id3TestTags.tag(
            3, Id3TestTags.frame23("USLT", Id3TestTags.usltBody(UTF16_BOM, "plain", bomOnText = false)),
        )
        assertEquals(1, lyrics(noBom).size)
    }

    /**
     * TA1 (what tested): a `USLT` whose text is blank, one whose body is truncated before the
     * descriptor terminator, and a tag with no lyric frame each yield no candidate; two `USLT`
     * frames (different languages) yield two candidates in frame order.
     *
     * TA2 (user-observable): an empty lyric frame never produces an empty verse; a tag with
     * several lyric frames offers them in the order the file lists them.
     *
     * TA3 (semantics): preserves campaign §2 "an empty or whitespace-only text counts as
     * absent" and "frame order" for same-carrier candidates.
     */
    @Test
    fun uslt_blank_and_malformed_yield_nothing_and_frames_keep_order() {
        val blank = Id3TestTags.tag(3, Id3TestTags.frame23("USLT", Id3TestTags.usltBody(ISO_8859_1, " \n\t")))
        assertTrue(lyrics(blank).isEmpty())

        val truncated = Id3TestTags.tag(3, Id3TestTags.frame23("USLT", byteArrayOf(0, 'e'.code.toByte(), 'n'.code.toByte())))
        assertTrue(lyrics(truncated).isEmpty())

        val none = Id3TestTags.tag(3, Id3TestTags.frame23("TIT2", Id3TestTags.textBody("T")))
        assertTrue(lyrics(none).isEmpty())

        val two = Id3TestTags.tag(
            3,
            Id3TestTags.frame23("USLT", Id3TestTags.usltBody(ISO_8859_1, "first")) +
                Id3TestTags.frame23("USLT", Id3TestTags.usltBody(ISO_8859_1, "second")),
        )
        assertEquals(listOf(uslt("first"), uslt("second")), lyrics(two))
    }

    /**
     * TA1 (what tested): decodes a format-2 (absolute milliseconds), content-type-1 `SYLT` in
     * v2.3 (Latin-1), v2.4 (UTF-8) and as v2.2 `SLT`; asserts one `ID3_SYLT` candidate whose
     * `preSplit` is the exact `(timeMs, text)` units in frame order and whose `text` is the
     * line-joined form (a newline inside a unit ends the line).
     *
     * TA2 (user-observable): a file's own synchronised lyrics (the only embedded carrier timed
     * by design) arrive with their times, ready to light line by line.
     *
     * TA3 (semantics): preserves campaign §2 SYLT row (timestamp format 2, content type 1) and
     * PL-28 (ID3v2.3 §4.10 / v2.4 §4.9 frame layout).
     */
    @Test
    fun sylt_format_two_carries_pre_split_units() {
        val units = listOf("Hel" to 0L, "lo\n" to 400L, "World" to 1_200L)
        val expectedUnits = listOf(0L to "Hel", 400L to "lo\n", 1_200L to "World")
        val expected = LyricCandidate(LyricCarrier.ID3_SYLT, "Hello\nWorld", expectedUnits)

        assertEquals(
            listOf(expected),
            lyrics(Id3TestTags.tag(3, Id3TestTags.frame23("SYLT", Id3TestTags.syltBody(ISO_8859_1, 2, 1, units)))),
        )
        assertEquals(
            listOf(expected),
            lyrics(Id3TestTags.tag(4, Id3TestTags.frame24("SYLT", Id3TestTags.syltBody(UTF8, 2, 1, units)))),
        )
        assertEquals(
            listOf(expected),
            lyrics(Id3TestTags.tag(2, Id3TestTags.frame22("SLT", Id3TestTags.syltBody(ISO_8859_1, 2, 1, units)))),
        )
    }

    /**
     * TA1 (what tested): POSE-5, the line-per-unit reading of `SyltLines.join`, through the real
     * decoder. (a) A format-2 `SYLT` of three units with no newline in any unit yields `text` of
     * three lines and `preSplit` of the exact units, and `LyricAssembly.classify` makes it Synced
     * with each line stamped with its own unit's time; a blank fourth unit is kept in `preSplit`
     * and dropped from the lines. (b) One newline-less unit yields one line, Unsynced (unchanged).
     * (c) Units of which SOME carry `\n` keep the syllable join exactly — a trailing newline and
     * a leading newline split, an unbroken unit concatenates, each line stamped with its first
     * unit's time. (d) A format-1 `SYLT` of the same three newline-less units yields three lines
     * in `text`, `preSplit == null`, and classifies Unsynced via the parser (Fork B). The DLI row
     * and the compressed row of this file carry the same two-unit, newline-less shape and read
     * as two lines (`Hel`/`lo`) — the rule reaches the decoder's `toText` through the one function.
     *
     * TA2 (user-observable): a tag written one line per unit (mutagen scripts, several Chinese
     * taggers) lights line by line in time with the music instead of showing the whole song as
     * one unbroken static run; spec-shaped syllable tags show exactly as before.
     *
     * TA3 (semantics): preserves the Regent's rule (seal fixup 2026-10-20, POSE-5: at least two
     * units and no `\n`/`\r` in any unit → line per unit; otherwise the ID3v2.3 §4.10 / v2.4 §4.9
     * syllable join), PL-16 (one join function behind `text` and the classifier) and Fork B /
     * D-GPRE (2) (a format-1 `SYLT` is shown static). Accepted cost, named: a syllable-split
     * tag with no newline anywhere (`["Hel", "lo"]`) now reads two lines (`Hel` / `lo`) — the
     * two flag rows of this file pin it.
     */
    @Test
    fun sylt_without_newlines_reads_one_line_per_unit() {
        val threeLines = listOf("first line" to 1_000L, "second line" to 2_500L, "third line" to 4_000L)
        fun candidate(format: Int, units: List<Pair<String, Long>>): LyricCandidate =
            lyrics(Id3TestTags.tag(3, Id3TestTags.frame23("SYLT", Id3TestTags.syltBody(ISO_8859_1, format, 1, units)))).single()

        // (a) three newline-less units: three lines, each at its own time, Synced.
        val a = candidate(2, threeLines)
        assertEquals(
            LyricCandidate(
                LyricCarrier.ID3_SYLT, "first line\nsecond line\nthird line",
                listOf(1_000L to "first line", 2_500L to "second line", 4_000L to "third line"),
            ),
            a,
        )
        val synced = LyricAssembly.classify(a) as Lyrics.Synced
        assertEquals(
            listOf(LyricLine(1_000L, "first line"), LyricLine(2_500L, "second line"), LyricLine(4_000L, "third line")),
            synced.lines,
        )
        assertEquals(0L, synced.offsetMs)
        val withBlank = candidate(2, threeLines + ("   " to 5_000L))
        assertEquals(4, withBlank.preSplit!!.size)
        assertEquals("first line\nsecond line\nthird line", withBlank.text)
        assertEquals(synced, LyricAssembly.classify(withBlank))

        // (b) one newline-less unit: one line, static — unchanged.
        val b = candidate(2, listOf("one line" to 700L))
        assertEquals(LyricCandidate(LyricCarrier.ID3_SYLT, "one line", listOf(700L to "one line")), b)
        assertTrue(LyricAssembly.classify(b) is Lyrics.Unsynced)

        // (c) some units carry a newline: the syllable join, pinned.
        val c = candidate(2, listOf("Line one\n" to 0L, "Line" to 1_000L, " two" to 1_500L, "\nLine three" to 2_000L))
        assertEquals("Line one\nLine two\nLine three", c.text)
        assertEquals(
            listOf(0L to "Line one", 1_000L to "Line two", 2_000L to "Line three"),
            (LyricAssembly.classify(c) as Lyrics.Synced).lines.map { it.timeMs to it.text },
        )

        // (d) format-1, three newline-less units: three lines, no preSplit, static (Fork B).
        val d = candidate(1, threeLines)
        assertNull(d.preSplit)
        assertEquals("first line\nsecond line\nthird line", d.text)
        val staticD = LyricAssembly.classify(d)!!
        assertTrue(staticD is Lyrics.Unsynced)
        assertEquals(listOf("first line", "second line", "third line"), staticD.lines.map { it.text })
    }

    /**
     * TA1 (what tested): the `'\r'` clause of the line-per-unit guard. A single unit `A\rB`
     * joins by the syllable reading into two lines (`A`, `B`) at the one time; two units
     * `["A\rB", "C"]` — no `\n` anywhere, a bare CR in one — ALSO take the syllable join (two
     * lines `A`, `BC` at the first unit's time, the second unit concatenating as a syllable;
     * `text` is `A\nBC`), the new branch NOT taken because the CR counts as a newline.
     * (Dropping `|| '\r' in text` from the guard makes the two-unit case read `A\rB` / `C` and
     * this row fail.)
     *
     * TA2 (user-observable): a tagger that breaks lines with a bare carriage return gets its
     * line breaks honoured, never a literal CR inside a shown line.
     *
     * TA3 (semantics): preserves the Regent's rule as written (POSE-5: "no unit's text contains
     * `\n` or `\r`") and the syllable join's CR handling (G2 (b): "a newline may lead or
     * trail a unit", CR and CRLF read as newlines).
     */
    @Test
    fun sylt_bare_carriage_return_counts_as_a_newline_for_the_guard() {
        fun candidate(units: List<Pair<String, Long>>): LyricCandidate =
            lyrics(Id3TestTags.tag(3, Id3TestTags.frame23("SYLT", Id3TestTags.syltBody(ISO_8859_1, 2, 1, units)))).single()

        val single = candidate(listOf("A\rB" to 300L))
        assertEquals("A\nB", single.text)
        assertEquals(listOf(300L to "A", 300L to "B"), SyltLines.join(single.preSplit!!))

        val two = candidate(listOf("A\rB" to 300L, "C" to 900L))
        assertEquals("A\nBC", two.text)
        assertEquals(listOf(300L to "A", 300L to "BC"), SyltLines.join(two.preSplit!!))
    }

    /**
     * TA1 (what tested): a UTF-16 `SYLT` whose first unit carries a little-endian BOM and whose
     * later units omit it decodes every unit little-endian (the last BOM seen is remembered); a
     * BOM-per-unit writer decodes identically.
     *
     * TA2 (user-observable): synchronised lyrics from taggers that write the BOM once do not
     * turn into mojibake after the first syllable.
     *
     * TA3 (semantics): preserves ID3v2 UTF-16 string rules (BOM selects byte order) per
     * v2.3 §3.3 / v2.4 §4; writers differ, the decoder tolerates both.
     */
    @Test
    fun sylt_utf16_remembers_the_byte_order_of_the_last_bom() {
        val units = listOf("He" to 0L, "llo " to 100L, "Wörld" to 900L)
        val expected = listOf(0L to "He", 100L to "llo ", 900L to "Wörld")
        for (bomPerUnit in listOf(true, false)) {
            val tag = Id3TestTags.tag(
                3, Id3TestTags.frame23("SYLT", Id3TestTags.syltBody(UTF16_BOM, 2, 1, units, bomPerUnit)),
            )
            assertEquals("bomPerUnit=$bomPerUnit", expected, lyrics(tag).single().preSplit)
        }
    }

    /**
     * TA1 (what tested): a format-1 (MPEG frames) `SYLT` yields an `ID3_SYLT` candidate with
     * `preSplit = null` and the line-joined text (so the classifier shows it static); a content
     * type other than 1 (0, 2, 3, 4, 5, 6), a timestamp format other than 1 or 2 (0, 3), and a
     * body with no entry each yield no candidate.
     *
     * TA2 (user-observable): synchronised data the Engine cannot read as milliseconds is shown
     * as plain words, not guessed at; chord charts, events and web links stored in a `SYLT` are
     * never displayed as a verse.
     *
     * TA3 (semantics): preserves campaign §2 SYLT refusals, D-GPRE (2) (format-1 static) and
     * Fork B / INV-IV-3a (unreadable timing is shown static, never refused; a non-lyric content
     * type is not verse).
     */
    @Test
    fun sylt_format_one_is_static_and_refusals_hold() {
        val units = listOf("frame" to 10L, "times\n" to 20L)
        val formatOne = lyrics(
            Id3TestTags.tag(3, Id3TestTags.frame23("SYLT", Id3TestTags.syltBody(ISO_8859_1, 1, 1, units))),
        ).single()
        assertEquals(LyricCarrier.ID3_SYLT, formatOne.carrier)
        assertNull(formatOne.preSplit)
        assertEquals("frametimes", formatOne.text)

        for (contentType in listOf(0, 2, 3, 4, 5, 6)) {
            val tag = Id3TestTags.tag(
                3, Id3TestTags.frame23("SYLT", Id3TestTags.syltBody(ISO_8859_1, 2, contentType, units)),
            )
            assertTrue("content type $contentType", lyrics(tag).isEmpty())
        }
        for (format in listOf(0, 3)) {
            val tag = Id3TestTags.tag(3, Id3TestTags.frame23("SYLT", Id3TestTags.syltBody(ISO_8859_1, format, 1, units)))
            assertTrue("timestamp format $format", lyrics(tag).isEmpty())
        }
        val empty = Id3TestTags.tag(3, Id3TestTags.frame23("SYLT", Id3TestTags.syltBody(ISO_8859_1, 2, 1, emptyList())))
        assertTrue(lyrics(empty).isEmpty())
    }

    /**
     * TA1 (what tested): a tag with `TIT2`, an `APIC` (front cover), a flat `TXXX:PRODUCER`, a
     * `USLT` and a trailing `TPE1` is decoded in IDENTITY and in LYRIC_READ mode, for a v2.3
     * tag, a v2.4 tag, and a v2.3 tag with the tag-level unsync flag set (the copy path): in
     * every case the title, producer, artist and lyric candidates are identical in both modes
     * (the frames AFTER the skipped picture still arrive: equal frame count walked),
     * IDENTITY reports the picture and LYRIC_READ none, and the two results are EQUAL once
     * IDENTITY's picture is nulled (INV-IV-2's comparison, field for field).
     *
     * TA2 (user-observable): reading the lyrics of the playing track never changes what the
     * library knows about the file (title, artwork witness) and always finds the same words.
     *
     * TA3 (semantics): preserves INV-IV-2 (scan identity untouched; the lyric mode is a
     * structural skip, not a capture flag) and campaign §4.3 (the walker's read mode); the
     * in-place walk and the copy walk share one `(body, start, end, base)` computation
     * (R-P2-6).
     */
    @Test
    fun lyric_read_mode_skips_pictures_and_changes_nothing_else() {
        val apicBody = byteArrayOf(0) + "image/jpeg".toByteArray() + byteArrayOf(0, 3, 0) + ByteArray(64) { 0x11 }
        val txxx = byteArrayOf(0) + "PRODUCER".toByteArray() + byteArrayOf(0) + "P. Name".toByteArray()
        data class Case(val label: String, val version: Int, val flags: Int)
        for (case in listOf(Case("v2.3", 3, 0), Case("v2.4", 4, 0), Case("v2.3 tag-level unsync", 3, 0x80))) {
            val frame: (String, ByteArray) -> ByteArray =
                if (case.version == 3) Id3TestTags::frame23 else { id, body -> Id3TestTags.frame24(id, body) }
            val tag = Id3TestTags.tag(
                case.version,
                frame("TIT2", Id3TestTags.textBody("Title")) + frame("APIC", apicBody) +
                    frame("TXXX", txxx) + frame("USLT", Id3TestTags.usltBody(ISO_8859_1, "words")) +
                    frame("TPE1", Id3TestTags.textBody("Artist")),
                flags = case.flags,
            )
            val identity = Id3v2FrameDecoder.decode(tag, Id3WalkMode.IDENTITY)!!
            val lyric = Id3v2FrameDecoder.decode(tag, Id3WalkMode.LYRIC_READ)!!
            assertNotNull("${case.label} identity picture", identity.picture)
            assertNull("${case.label} lyric-read picture", lyric.picture)
            assertEquals("${case.label} title", "Title", lyric.title)
            assertEquals("${case.label} frame after the picture", "Artist", lyric.artist)
            assertEquals("${case.label} producer", "P. Name", lyric.producer)
            assertEquals(identity.lyricCandidates, lyric.lyricCandidates)
            assertEquals(listOf(uslt("words")), lyric.lyricCandidates)
            assertEquals("${case.label} identity minus the picture", identity.copy(picture = null), lyric)
        }
    }

    /**
     * TA1 (what tested): S-D-G2-7. Four hostile lyric frames, each placed between a good
     * `TIT2` and a good `TPE1` and decoded in the scan walk (IDENTITY) and the lyric walk: a
     * `USLT` whose descriptor has no terminator; a `SYLT` whose text unit has no terminator;
     * a `SYLT` whose second unit's 4-byte time runs past the frame end; and a frame whose
     * declared length runs past the tag. In every case the decode is non-null and the other
     * frames survive (title decoded; artist decoded wherever the walker can still reach it),
     * and no hostile lyric becomes a candidate except the good first unit of the
     * time-truncated `SYLT`.
     *
     * TA2 (user-observable): one corrupt lyric frame in a file never blanks its title, artist
     * or the rest of its tags in the library; the scan keeps working on hostile files.
     *
     * TA3 (semantics): preserves INV-IV-2 / the walker's "never throws, never nulls a tag set
     * for one bad frame" contract at the new arms (D-G2-7) and C-I8's fail-soft decoding.
     */
    @Test
    fun hostile_lyric_frames_never_cost_the_rest_of_the_tag() {
        val title = Id3TestTags.frame23("TIT2", Id3TestTags.textBody("T"))
        val artist = Id3TestTags.frame23("TPE1", Id3TestTags.textBody("A"))
        fun frameOf(id: String, body: ByteArray) = Id3TestTags.frame23(id, body)
        val lat = ISO_8859_1.toByte()
        val eng = "eng".toByteArray()

        val uslt = frameOf("USLT", byteArrayOf(lat) + eng + "desc without terminator".toByteArray())
        val syltNoTerminator = frameOf(
            "SYLT", byteArrayOf(lat) + eng + byteArrayOf(2, 1, 0) + "abc, never terminated".toByteArray(),
        )
        val goodUnit = "Hi".toByteArray() + byteArrayOf(0) + Id3TestTags.be4(100)
        val timeTruncated = "Yo".toByteArray() + byteArrayOf(0, 0, 0) // 2 of the 4 time bytes
        val syltPastEnd = frameOf(
            "SYLT", byteArrayOf(lat) + eng + byteArrayOf(2, 1, 0) + goodUnit + timeTruncated,
        )
        // A frame header claiming 16 MiB inside a tiny tag: the walker stops at it.
        val oversized = "USLT".toByteArray() + Id3TestTags.be4(0x00FFFFFF) + byteArrayOf(0, 0) + byteArrayOf(0, 0, 0)

        data class Row(val label: String, val hostile: ByteArray, val artistReachable: Boolean, val expected: List<LyricCandidate>)
        val rows = listOf(
            Row("USLT descriptor unterminated", uslt, true, emptyList()),
            Row("SYLT unit unterminated", syltNoTerminator, true, emptyList()),
            Row(
                "SYLT time past the frame end", syltPastEnd, true,
                listOf(LyricCandidate(LyricCarrier.ID3_SYLT, "Hi", listOf(100L to "Hi"))),
            ),
            Row("oversized declared length", oversized, false, emptyList()),
        )
        for (row in rows) {
            val tag = Id3TestTags.tag(3, title + row.hostile + artist)
            for (mode in Id3WalkMode.values()) {
                val label = "${row.label} / $mode"
                val tags = Id3v2FrameDecoder.decode(tag, mode)
                assertNotNull("$label: the tag set is not nulled", tags)
                assertEquals("$label: title", "T", tags!!.title)
                if (row.artistReachable) assertEquals("$label: artist", "A", tags.artist)
                assertEquals("$label: candidates", row.expected, tags.lyricCandidates)
            }
        }
    }

    /**
     * TA1 (what tested): L-P2-1. A v2.4 `USLT` and a v2.4 `SYLT` whose format flags carry the
     * data length indicator (`0x01`; a 4-byte synchsafe length leads the body) decode to the
     * written text (`AÿB`; the `SYLT` units), not the text preceded by the length bytes read
     * as an encoding and a language; a grouping byte (`0x40`) before the indicator is also
     * skipped; the same tag's `TIT2` is unchanged; a compressed lyric frame in the SCAN walk
     * (IDENTITY) and an encrypted one in any walk yield no candidate (never a guess; the
     * LYRIC_READ inflate is `compressed_and_flagged_lyric_frames_follow_the_ruled_layouts`); a
     * `USLT` without the flag decodes exactly as before.
     *
     * TA2 (user-observable): lyrics written by taggers that set the length indicator show
     * their own words, not a few stray characters ahead of them.
     *
     * TA3 (semantics): preserves ID3v2.4 structure §4.1.2 (format flags and their prefix
     * bytes) for the lyric arms only; the shared walker's behaviour for every other frame is
     * untouched (D-G2-8 is a separate rite; INV-IV-2).
     */
    @Test
    fun v24_data_length_indicator_is_stripped_from_lyric_frames_only() {
        val text = "A\u00FFB"
        val usltBody = Id3TestTags.usltBody(ISO_8859_1, text)
        val dli = Id3TestTags.synchsafe4(usltBody.size)
        val title = Id3TestTags.frame24("TIT2", Id3TestTags.textBody("Title"))

        fun lyricsOf(vararg frames: ByteArray): List<LyricCandidate> {
            val tags = Id3v2FrameDecoder.decode(Id3TestTags.tag(4, title + frames.reduce { a, b -> a + b }))!!
            assertEquals("Title", tags.title)
            return tags.lyricCandidates
        }

        assertEquals(listOf(uslt(text)), lyricsOf(Id3TestTags.frame24("USLT", dli + usltBody, formatFlags = 0x01)))
        assertEquals(listOf(uslt(text)), lyricsOf(Id3TestTags.frame24("USLT", usltBody)))
        assertEquals(
            "grouping byte then indicator",
            listOf(uslt(text)),
            lyricsOf(Id3TestTags.frame24("USLT", byteArrayOf(7) + dli + usltBody, formatFlags = 0x41)),
        )

        val units = listOf("Hel" to 0L, "lo" to 400L)
        val syltBody = Id3TestTags.syltBody(ISO_8859_1, 2, 1, units)
        // Two newline-less units read one line per unit (POSE-5, `sylt_without_newlines_reads_one_line_per_unit`).
        val syltExpected = LyricCandidate(LyricCarrier.ID3_SYLT, "Hel\nlo", listOf(0L to "Hel", 400L to "lo"))
        assertEquals(
            listOf(syltExpected),
            lyricsOf(Id3TestTags.frame24("SYLT", Id3TestTags.synchsafe4(syltBody.size) + syltBody, formatFlags = 0x01)),
        )

        assertTrue("compressed, scan walk", lyricsOf(Id3TestTags.frame24("USLT", dli + usltBody, formatFlags = 0x09)).isEmpty())
        assertTrue("encrypted", lyricsOf(Id3TestTags.frame24("USLT", usltBody, formatFlags = 0x04)).isEmpty())
        assertTrue("prefix longer than the body", lyricsOf(Id3TestTags.frame24("USLT", byteArrayOf(0, 0), formatFlags = 0x01)).isEmpty())
    }

    /**
     * TA1 (what tested): L-P2-C / J-P2-F, the ruled flag layouts (ID3v2.3.0 §3.3.1 `%ijk00000`;
     * ID3v2.4 structure §4.1.2 `%0h00kmnp` — cited in `lyricFrameBody`'s KDoc after being
     * fetched). In LYRIC_READ: a v2.3 compressed `USLT` (decompressed-size word, then zlib)
     * yields its text; a v2.3 compressed + grouped frame (size, THEN group byte) yields it; a v2.3
     * grouped frame yields it; a v2.4 compressed + data-length-indicator frame yields it, also
     * with a grouping byte (group, THEN indicator); a v2.4 compressed `SYLT` yields its units.
     * Encrypted frames (v2.3 `0x40`, v2.4 `0x04`) yield nothing in either mode. In IDENTITY (the
     * scan) every compressed lyric frame yields nothing — the scan never inflates what it
     * discards — while the grouped v2.3 frame, needing no inflate, still reads; the tag's
     * other frames (`TIT2`, `TPE1`) are identical in both modes.
     *
     * TA2 (user-observable): lyrics from taggers that compress their frames (rare, but legal)
     * show their own words when the track plays, and the library scan is no slower for them.
     *
     * TA3 (semantics): preserves the ruled inflate (compressed -> INFLATED, never refused;
     * encrypted -> nothing; gated on LYRIC_READ so the scan is untouched, INV-IV-2) and the
     * verified layouts: additions follow the header in flag order (v2.3: decompressed size,
     * encryption method, group id; v2.4: group id, encryption method, data length indicator).
     */
    @Test
    fun compressed_and_flagged_lyric_frames_follow_the_ruled_layouts() {
        val text = "Compressed\nverse é"
        val usltBody = Id3TestTags.usltBody(ISO_8859_1, text)
        val packed = Id3TestTags.zlib(usltBody)
        val sizeBe = Id3TestTags.be4(usltBody.size)
        val sizeSynchsafe = Id3TestTags.synchsafe4(usltBody.size)
        val expected = listOf(uslt(text))

        fun tagOf(version: Int, frame: ByteArray): ByteArray {
            val (tit, tpe) = if (version == 3) {
                Id3TestTags.frame23("TIT2", Id3TestTags.textBody("Title")) to Id3TestTags.frame23("TPE1", Id3TestTags.textBody("Artist"))
            } else {
                Id3TestTags.frame24("TIT2", Id3TestTags.textBody("Title")) to Id3TestTags.frame24("TPE1", Id3TestTags.textBody("Artist"))
            }
            return Id3TestTags.tag(version, tit + frame + tpe)
        }

        fun check(label: String, version: Int, frame: ByteArray, inLyricRead: List<LyricCandidate>, inIdentity: List<LyricCandidate>) {
            val tag = tagOf(version, frame)
            val read = Id3v2FrameDecoder.decode(tag, Id3WalkMode.LYRIC_READ)!!
            val scan = Id3v2FrameDecoder.decode(tag, Id3WalkMode.IDENTITY)!!
            assertEquals("$label: LYRIC_READ", inLyricRead, read.lyricCandidates)
            assertEquals("$label: IDENTITY", inIdentity, scan.lyricCandidates)
            for (t in listOf(read, scan)) {
                assertEquals("$label: title", "Title", t.title)
                assertEquals("$label: artist", "Artist", t.artist)
            }
        }

        check("v2.3 compressed", 3, Id3TestTags.frame23("USLT", sizeBe + packed, 0x80), expected, emptyList())
        check("v2.3 compressed + grouped", 3, Id3TestTags.frame23("USLT", sizeBe + byteArrayOf(9) + packed, 0xA0), expected, emptyList())
        check("v2.3 grouped", 3, Id3TestTags.frame23("USLT", byteArrayOf(9) + usltBody, 0x20), expected, expected)
        check("v2.3 encrypted", 3, Id3TestTags.frame23("USLT", byteArrayOf(1) + usltBody, 0x40), emptyList(), emptyList())
        check("v2.4 compressed + indicator", 4, Id3TestTags.frame24("USLT", sizeSynchsafe + packed, 0x09), expected, emptyList())
        check(
            "v2.4 compressed + grouped + indicator", 4,
            Id3TestTags.frame24("USLT", byteArrayOf(9) + sizeSynchsafe + packed, 0x49), expected, emptyList(),
        )
        check("v2.4 encrypted", 4, Id3TestTags.frame24("USLT", byteArrayOf(1) + usltBody, 0x04), emptyList(), emptyList())

        val syltBody = Id3TestTags.syltBody(ISO_8859_1, 2, 1, listOf("Hel" to 0L, "lo" to 400L))
        check(
            "v2.4 compressed SYLT", 4,
            Id3TestTags.frame24("SYLT", Id3TestTags.synchsafe4(syltBody.size) + Id3TestTags.zlib(syltBody), 0x09),
            // Two newline-less units read one line per unit (POSE-5).
            listOf(LyricCandidate(LyricCarrier.ID3_SYLT, "Hel\nlo", listOf(0L to "Hel", 400L to "lo"))), emptyList(),
        )
    }

    /**
     * TA1 (what tested): the inflate bound is on ACTUAL output, and the declared size is a
     * hint. (1) A bomb declaring 10 bytes (v2.3) whose zlib stream inflates to 2 MiB yields
     * nothing; (2) a bomb declaring 0x7FFFFFFF (v2.3) and one with a v2.4 indicator of the
     * synchsafe maximum yield nothing and allocate no declared-size buffer; (3) an honest
     * frame whose declared size is a lie in EITHER direction (huge or tiny) but whose real
     * output is small still reads; (4) the boundary: an inflated body of exactly 1 MiB reads,
     * one byte more yields nothing (never a truncated text); (5) a corrupt stream and a
     * truncated stream yield nothing. In every case the tag's `TIT2` survives.
     *
     * TA2 (user-observable): a hostile file cannot make the lyric lookup hang or exhaust
     * memory, and a mislabelled size never costs a legitimate verse.
     *
     * TA3 (semantics): preserves the ruling "the data-length indicator a hint not an authority,
     * bounded on actual output at 1 MiB — over the cap the frame yields nothing, never a
     * truncated text" and "inflate gated on LYRIC_READ" (INV-IV-2).
     */
    @Test
    fun the_inflate_is_bounded_on_actual_output_and_the_declared_size_is_a_hint() {
        fun v23(body: ByteArray) = Id3TestTags.tag(
            3,
            Id3TestTags.frame23("TIT2", Id3TestTags.textBody("Title")) + Id3TestTags.frame23("USLT", body, 0x80),
        )
        fun read(tag: ByteArray): Pair<String?, List<LyricCandidate>> =
            Id3v2FrameDecoder.decode(tag, Id3WalkMode.LYRIC_READ)!!.let { it.title to it.lyricCandidates }

        val cap = 1024 * 1024
        val bombBody = Id3TestTags.usltBody(ISO_8859_1, "a".repeat(2 * cap))
        val bomb = Id3TestTags.zlib(bombBody)
        assertTrue("the bomb really is tiny on disk", bomb.size < 8 * 1024)

        assertEquals("declared small, actual 2 MiB", "Title" to emptyList<LyricCandidate>(), read(v23(Id3TestTags.be4(10) + bomb)))
        assertEquals("declared huge, actual 2 MiB", "Title" to emptyList<LyricCandidate>(), read(v23(Id3TestTags.be4(0x7FFFFFFF) + bomb)))
        val v24 = Id3TestTags.tag(
            4,
            Id3TestTags.frame24("TIT2", Id3TestTags.textBody("Title")) +
                Id3TestTags.frame24("USLT", Id3TestTags.synchsafe4(0x0FFFFFFF) + bomb, 0x09),
        )
        assertEquals("v2.4 indicator at the maximum", "Title" to emptyList<LyricCandidate>(), read(v24))

        val honestBody = Id3TestTags.usltBody(ISO_8859_1, "small and true")
        val honest = Id3TestTags.zlib(honestBody)
        val small = listOf(uslt("small and true"))
        assertEquals("declared huge, actual small", "Title" to small, read(v23(Id3TestTags.be4(0x7FFFFFFF) + honest)))
        assertEquals("declared tiny, actual small", "Title" to small, read(v23(Id3TestTags.be4(1) + honest)))

        // usltBody = encoding(1) + language(3) + empty descriptor terminator(1) + text.
        val atCap = Id3TestTags.usltBody(ISO_8859_1, "b".repeat(cap - 5))
        assertEquals(cap, atCap.size)
        val over = Id3TestTags.usltBody(ISO_8859_1, "b".repeat(cap - 4))
        assertEquals(cap + 1, over.size)
        assertEquals("exactly the cap reads", 1, read(v23(Id3TestTags.be4(cap) + Id3TestTags.zlib(atCap))).second.size)
        assertEquals("one byte over yields nothing", emptyList<LyricCandidate>(), read(v23(Id3TestTags.be4(cap + 1) + Id3TestTags.zlib(over))).second)

        assertEquals("corrupt stream", emptyList<LyricCandidate>(), read(v23(Id3TestTags.be4(20) + ByteArray(40) { 0x5A })).second)
        assertEquals(
            "truncated stream", emptyList<LyricCandidate>(),
            read(v23(Id3TestTags.be4(honestBody.size) + honest.copyOfRange(0, honest.size - 6))).second,
        )
    }

    /**
     * TA1 (what tested): builds a tag with a 4 MiB `APIC` frame and a `USLT`; measures bytes
     * allocated on the current thread by `decode` in IDENTITY and in LYRIC_READ mode (after a
     * warm-up pass); asserts IDENTITY allocates at least the picture's size (it copies the
     * body) and LYRIC_READ allocates under one eighth of it while returning the same lyric.
     *
     * TA2 (user-observable): changing tracks does not re-copy a multi-megabyte cover for every
     * lyric lookup (no memory spike, no hitch on skipping through an album with large art).
     *
     * TA3 (semantics): preserves campaign §4.3 "the play-time reader must not materialise
     * picture payloads ... a structural skip in the walker's read mode, pinned with a large-APIC
     * fixture and an allocation assertion" (Archmagos 2026-10-19). The caller's own read of the
     * tag chunk into memory is outside this walker and outside this assertion.
     */
    @Test
    fun lyric_read_does_not_materialise_a_large_picture() {
        val mx = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        assumeTrue("thread allocation counters unavailable", mx != null && mx.isThreadAllocatedMemorySupported)
        mx!!.isThreadAllocatedMemoryEnabled = true

        val pictureBytes = 4 * 1024 * 1024
        val apicBody = byteArrayOf(0) + "image/jpeg".toByteArray() + byteArrayOf(0, 3, 0) + ByteArray(pictureBytes) { 0x22 }
        val tag = Id3TestTags.tag(
            3,
            Id3TestTags.frame23("APIC", apicBody) + Id3TestTags.frame23("USLT", Id3TestTags.usltBody(ISO_8859_1, "words")),
        )

        fun allocated(mode: Id3WalkMode): Long {
            val id = Thread.currentThread().id
            val before = mx.getThreadAllocatedBytes(id)
            val tags = Id3v2FrameDecoder.decode(tag, mode)
            val after = mx.getThreadAllocatedBytes(id)
            assertEquals(listOf(uslt("words")), tags!!.lyricCandidates)
            return after - before
        }

        allocated(Id3WalkMode.IDENTITY)
        allocated(Id3WalkMode.LYRIC_READ)
        val identity = allocated(Id3WalkMode.IDENTITY)
        val lyric = allocated(Id3WalkMode.LYRIC_READ)

        assertTrue("identity allocated $identity, expected >= $pictureBytes", identity >= pictureBytes)
        assertTrue("lyric-read allocated $lyric, expected < ${pictureBytes / 8}", lyric < pictureBytes / 8)
    }
}
