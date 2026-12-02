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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The LRC grammar table and the structural classification rows — Rite of the Inscribed
 * Verse, G2 (a), campaign §2 (Logis #24) and INV-IV-3a. Pure JVM; no fixture files.
 *
 * Expected values are written out in code. The `[offset:]` sign (PL-29, RULED (b) 2026-10-19:
 * a positive tag is "sooner", the applied offset is `-tag`) is pinned by one named test,
 * [pl29_offset_sign_ruled_positive_is_sooner]; the sign-dependent assertions elsewhere are
 * commented "PL-29".
 */
class LrcParserGrammarTest {

    private fun synced(text: String): Lyrics.Synced = LrcParser.parse(text) as Lyrics.Synced

    private fun unsynced(text: String): Lyrics.Unsynced = LrcParser.parse(text) as Lyrics.Unsynced

    private fun times(l: Lyrics) = l.lines.map { it.timeMs }

    private fun texts(l: Lyrics) = l.lines.map { it.text }

    /**
     * TA1 (what tested): parses `[mm:ss]`, `[mm:ss.x]`, `[mm:ss.xx]`, `[mm:ss.xxx]` and the
     * colon-fraction `[mm:ss:xx]` stamps and asserts the millisecond value of each (`.5` and
     * `.50` are 500 ms, `.05` is 50 ms, `.123` is 123 ms, `:25` is 250 ms), and that minutes
     * above 59 and three-digit minutes are accepted.
     *
     * TA2 (user-observable): every common writer's timestamp style lights its line at the
     * moment the listener expects, not a tenth or a hundredth of a second off.
     *
     * TA3 (semantics): preserves campaign §2 grammar row "Time stamps" (fraction read as a
     * decimal fraction of a second; minutes any 1-5 digits).
     */
    @Test
    fun stamp_forms_resolve_to_exact_milliseconds() {
        val rows = listOf(
            "[00:01]" to 1_000L,
            "[00:01.5]" to 1_500L,
            "[00:01.50]" to 1_500L,
            "[00:01.05]" to 1_050L,
            "[00:01.123]" to 1_123L,
            "[00:01:25]" to 1_250L,
            "[61:05.00]" to 3_665_000L,
            "[100:00.00]" to 6_000_000L,
            "[0:07.00]" to 7_000L,
        )
        for ((stamp, expectedMs) in rows) {
            val parsed = synced("$stamp first\n[99:59.00] last")
            assertEquals(stamp, expectedMs, parsed.lines.first { it.text == "first" }.timeMs)
        }
    }

    /**
     * TA1 (what tested): feeds bracket groups the grammar does not read as stamps (a sixth
     * minute digit, seconds 60, four fraction digits, a bare number, a non-numeric group) at the
     * head of a line and asserts they stay literal text in a static result; a second stamped
     * line is absent so classification is Unsynced.
     *
     * TA2 (user-observable): text that merely looks like a stamp is shown as the words it is,
     * never silently swallowed.
     *
     * TA3 (semantics): preserves campaign §2 "A bracket group that is not a stamp is literal
     * text" and "nothing with words is ever dropped".
     */
    @Test
    fun bracket_groups_that_are_not_stamps_stay_text() {
        val literal = listOf(
            "[123456:00.00]a", "[00:60.00]a", "[00:01.1234]a", "[7]a", "[x:y]a", "[Chorus: x2]",
        )
        for (line in literal) {
            val parsed = unsynced(line)
            assertEquals(line, listOf(line), texts(parsed))
        }
    }

    /**
     * TA1 (what tested): a line with three leading stamps yields three lines of the same text
     * at the three written stamps, ordered by time; `<mm:ss.xx>` inline word tags are removed
     * wherever they stand and the words kept; a lone `<` that is not a word tag is kept.
     *
     * TA2 (user-observable): a repeated chorus lights each time it is sung; karaoke-style word
     * markers never appear as characters on screen.
     *
     * TA3 (semantics): preserves campaign §2 "Multi-stamp lines are one event per stamp" and
     * "Inline word tags are stripped ... words kept" (D-GPRE (1)).
     */
    @Test
    fun multi_stamp_lines_fan_out_and_word_tags_are_stripped() {
        val parsed = synced("[00:30.00][00:10.00][00:20.00]Chorus <00:10.50>line <3> here\n[00:40.00]End")
        assertEquals(listOf(10_000L, 20_000L, 30_000L, 40_000L), times(parsed))
        assertEquals(
            listOf("Chorus line <3> here", "Chorus line <3> here", "Chorus line <3> here", "End"),
            texts(parsed),
        )
    }

    /**
     * TA1 (what tested): ID tags `ar al ti au by length re tool ve la id offset` (any case) on
     * their own line produce no line; the last well-formed `[offset:]` wins; a malformed offset
     * (`abc`, empty, a decimal) is ignored; `[Chorus: x2]` (not on the list) is a text line.
     *
     * TA2 (user-observable): a file's header metadata is never read out as a lyric, a typo in an
     * offset never moves the whole song, and a stage direction like "Chorus: x2" stays visible.
     *
     * TA3 (semantics): preserves campaign §2 "ID tags ... are ignored, except offset" and
     * "the last well-formed tag wins; a malformed one is ignored".
     */
    @Test
    fun id_tags_are_metadata_and_offset_last_well_formed_wins() {
        val header = "[AR:A]\n[Al:B]\n[ti:T]\n[au:W]\n[by:M]\n[length:03:00]\n[re:E]\n[tool:X]\n[ve:1]\n[la:en]\n[id:7]\n"
        val parsed = synced(header + "[offset:100]\n[offset:abc]\n[offset:]\n[offset:1.5]\n[00:01.00]a\n[00:02.00]b")
        assertEquals(listOf("a", "b"), texts(parsed))
        assertEquals(-100L, parsed.offsetMs) // PL-29 (b): tag +100 -> applied -100; the sign row is below.

        val staged = unsynced("[Chorus: x2]")
        assertEquals(listOf("[Chorus: x2]"), texts(staged))
    }

    /**
     * TA1 (what tested): an unstamped non-blank line after a stamped line takes that line's
     * stamp (every stamp of a multi-stamp line); before any stamped line it joins the first
     * stamped line's time; a blank unstamped line in a timed text is dropped.
     *
     * TA2 (user-observable): a lyric that wraps onto a second physical line stays attached to
     * its moment; stray blank lines do not appear as empty lit rows.
     *
     * TA3 (semantics): preserves campaign §2 "Continuations" row.
     */
    @Test
    fun continuations_ride_the_preceding_stamp_and_blank_layout_is_dropped() {
        val after = synced("[00:01.00][00:05.00]one\ncontinued\n\n[00:03.00]two")
        assertEquals(listOf(1_000L, 1_000L, 3_000L, 5_000L, 5_000L), times(after))
        assertEquals(listOf("one", "continued", "two", "one", "continued"), texts(after))

        val before = synced("preamble words\n[00:02.00]first\n[00:04.00]second")
        assertEquals(listOf(2_000L, 2_000L, 4_000L), times(before))
        assertEquals(listOf("preamble words", "first", "second"), texts(before))
    }

    /**
     * TA1 (what tested): CRLF, LF and bare-CR terminators and a leading U+FEFF yield the same
     * two-line Synced result; line text is trimmed at both ends and otherwise verbatim (inner
     * double spaces survive).
     *
     * TA2 (user-observable): the same lyric saved by any editor reads identically.
     *
     * TA3 (semantics): preserves campaign §2 "Terminators" and "Text is trimmed at both ends;
     * otherwise verbatim".
     */
    @Test
    fun terminators_bom_and_trim() {
        val expected = listOf("a  b", "c")
        for (eol in listOf("\r\n", "\n", "\r")) {
            val parsed = synced("﻿[00:01.00]  a  b  ${eol}[00:02.00]c$eol")
            assertEquals(expected, texts(parsed))
            assertEquals(listOf(1_000L, 2_000L), times(parsed))
        }
    }

    /**
     * TA1 (what tested): STRUCTURAL ROWS. (1) A positive offset (lines SOONER) that clamps both
     * effective times to 0 leaves one distinct time, so the text is Unsynced although it carries two
     * different written stamps. (2) Two stamps that differ only in spelling (`.5` / `.50`)
     * are one distinct time: Unsynced. (3) One stamp repeated: Unsynced. (4) Two distinct
     * stamps: Synced. (5) A synced text with an `[offset:]` keeps the stamps as written and
     * carries the offset beside them.
     *
     * TA2 (user-observable): a track whose lyrics cannot move (all lines land on one instant)
     * is shown as a static column the listener scrolls, not as a frozen "synced" display that
     * never advances.
     *
     * TA3 (semantics): preserves campaign §2 classification "at least two distinct effective
     * times (`max(0, stamp + offsetMs)`)", INV-IV-3a (structural only) and the
     * `Lyrics.Synced` effective-time contract (offset never folded into lines). Sign-dependent:
     * row (1) holds under `shown = stamp - offset` (PL-29, RULED (b) 2026-10-19).
     */
    @Test
    fun structural_rows_distinct_effective_times_decide_synced() {
        val clamped = LrcParser.parse("[offset:+2000]\n[00:00.50]a\n[00:01.00]b")
        assertTrue(clamped is Lyrics.Unsynced)
        assertEquals(listOf("a", "b"), texts(clamped!!))

        assertTrue(LrcParser.parse("[00:01.5]a\n[00:01.50]b") is Lyrics.Unsynced)
        assertTrue(LrcParser.parse("[00:01.00]a\n[00:01.00]b\n[00:01.00]c") is Lyrics.Unsynced)

        val two = synced("[00:01.00]a\n[00:02.00]b")
        assertEquals(Lyrics.Synced(listOf(LyricLine(1_000L, "a"), LyricLine(2_000L, "b")), 0L), two)

        val shifted = synced("[offset:500]\n[00:01.00]a\n[00:02.00]b")
        assertEquals(listOf(1_000L, 2_000L), times(shifted))
        assertEquals(-500L, shifted.offsetMs) // PL-29 (b): tag 500 -> applied -500
    }

    /**
     * TA1 (what tested): a text whose stamped lines are all blank is Absent (`null`); a text
     * of one stamped blank line and one stamped word line is Synced (at least one non-empty
     * line suffices); an empty string and a tags-only text are Absent.
     *
     * TA2 (user-observable): a lyrics file of timestamps with no words shows nothing, and does
     * not displace the file's own embedded lyrics.
     *
     * TA3 (semantics): preserves campaign §2 "Absent iff no non-empty line" and the
     * `Lyrics` KDoc "at least one non-empty line".
     */
    @Test
    fun structural_rows_at_least_one_non_empty_line() {
        assertNull(LrcParser.parse("[00:01.00]\n[00:02.00]"))
        assertNull(LrcParser.parse(""))
        assertNull(LrcParser.parse("[ti:Only tags]\n[ar:Nobody]"))
        val partly = synced("[00:01.00]\n[00:02.00]words")
        assertEquals(listOf("", "words"), texts(partly))
    }

    /**
     * TA1 (what tested): equal effective times keep file order (stable sort), and out-of-order
     * stamps are sorted ascending while each line keeps its own written stamp.
     *
     * TA2 (user-observable): an original line and its translation sharing one stamp always
     * appear in the order the file wrote them; an out-of-order file still plays forward.
     *
     * TA3 (semantics): preserves the `Lyrics.Synced` KDoc "stably sorted ascending by
     * effective time" and "Lines sharing one effective time are one event".
     */
    @Test
    fun sort_is_stable_and_lines_keep_written_stamps() {
        val parsed = synced("[00:05.00]second\n[00:01.00]orig\n[00:01.00]translation\n[00:03.00]mid")
        assertEquals(listOf("orig", "translation", "mid", "second"), texts(parsed))
        assertEquals(listOf(1_000L, 1_000L, 3_000L, 5_000L), times(parsed))
    }

    /**
     * TA1 (what tested): reflects over `LrcParser`'s `parse` and asserts it takes exactly one
     * parameter, a `String`: there is no duration (or any numeric) input to classify against.
     *
     * TA2 (user-observable): a track's length never causes its lyrics to be withheld; a file
     * whose stamps overrun or underrun the track is still shown.
     *
     * TA3 (semantics): preserves Fork B and INV-IV-3a (the duration check struck by the Regent,
     * confirmed by name 2026-10-19): structural classification only.
     */
    @Test
    fun no_duration_input_exists() {
        val parseMethods = LrcParser::class.java.declaredMethods.filter { it.name == "parse" }
        assertEquals(1, parseMethods.size)
        assertEquals(listOf<Class<*>>(String::class.java), parseMethods.single().parameterTypes.toList())
    }

    /**
     * TA1 (what tested): THE ONE PL-29 ROW. `[offset:+250]` is carried as `-250` on
     * `Lyrics.Synced.offsetMs` (the APPLIED offset), and `[offset:-1500]` as `+1500`, i.e. the
     * ruled reading `shown = stamp - offset` (Q15 (b), 2026-10-19: a positive offset shows the
     * lines SOONER); and the effective time of a `[00:03.00]` line under `[offset:+250]` is
     * 2 750 ms (earlier than written), under `[offset:-1500]` is 4 500 ms (later). No other
     * assertion in the parser tests encodes the sign except those commented "PL-29" (the
     * adversarial fixture's `+1500` clamp and the clamp row in the structural test).
     *
     * TA2 (user-observable): a lyric file that declares "show these lines 250 ms sooner" is
     * corrected in the right direction: its lines light earlier, never later, and a line
     * pulled before the track begins lights at the start rather than never.
     *
     * TA3 (semantics): preserves campaign §2 / PL-29 as RULED (b) 2026-10-19 (the public
     * references split; the ruling is unwitnessed in the field, witness = D-OFFSET; see the
     * `LrcParser` KDoc); `Lyrics.Synced.offsetMs` stays "the applied offset" so
     * `effectiveTimeMs` is unchanged.
     */
    @Test
    fun pl29_offset_sign_ruled_positive_is_sooner() {
        val sooner = synced("[offset:+250]\n[00:03.00]a\n[00:04.00]b")
        assertEquals(-250L, sooner.offsetMs)
        assertEquals(2_750L, LrcParser.effectiveTimeMs(sooner.lines[0].timeMs!!, sooner.offsetMs))
        val later = synced("[offset:-1500]\n[00:03.00]a\n[00:04.00]b")
        assertEquals(1_500L, later.offsetMs)
        assertEquals(4_500L, LrcParser.effectiveTimeMs(later.lines[0].timeMs!!, later.offsetMs))
        assertEquals(-250L, LrcParser.appliedOffsetMs(250L))
        assertEquals(1_500L, LrcParser.appliedOffsetMs(-1_500L))
    }
}
