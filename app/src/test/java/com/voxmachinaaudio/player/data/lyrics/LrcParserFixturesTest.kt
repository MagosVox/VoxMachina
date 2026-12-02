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
 * The eleven lyric fixtures, each asserted against the classification the fixtures' README
 * states — Rite of the Inscribed Verse, G2 (a). Expected values are encoded here, in code;
 * the README is the oracle and is never parsed.
 *
 * The `[offset:]` rows are PL-29-dependent (`shown = stamp - offset`, RULED (b) 2026-10-19);
 * the single sign decision is `LrcParser.appliedOffsetMs`.
 */
class LrcParserFixturesTest {

    private fun synced(name: String): Lyrics.Synced =
        LrcParser.parse(LyricFixtures.text(name)) as Lyrics.Synced

    private fun unsynced(name: String): Lyrics.Unsynced =
        LrcParser.parse(LyricFixtures.text(name)) as Lyrics.Unsynced

    private fun lines(vararg rows: Pair<Long, String>) = rows.map { LyricLine(it.first, it.second) }

    /**
     * TA1 (what tested): parses `synced_basic.lrc` and asserts a Synced result of exactly the
     * twelve README lines at their written stamps with offset 0; the `[ar:]`/`[ti:]`/`[al:]`/
     * `[length:]` ID tags and the blank line produce no line.
     *
     * TA2 (user-observable): a plain, well-formed `.lrc` beside a track lights its twelve
     * lines at their stamped moments, with no header text shown as a lyric.
     *
     * TA3 (semantics): preserves campaign §2 grammar and classification (ID tags ignored,
     * Synced iff at least two distinct effective times) and the `Lyrics.Synced` effective-time
     * contract (stamps as written, offset never folded in).
     */
    @Test
    fun synced_basic_is_twelve_lines_offset_zero() {
        val expected = lines(
            1_000L to "Cold brass hymn",
            5_500L to "Wires hum at dawn",
            10_000L to "The furnace keeps the hours no clock can",
            15_250L to "Steel heart beats",
            20_000L to "Every rivet on the long bridge remembers the hand that set it in place",
            26_000L to "Gears and embers",
            31_750L to "Sparks in the dark",
            37_000L to "Cogs turn in dark",
            42_000L to "Iron sings at dusk",
            48_500L to "Brass hands keep",
            55_000L to "Light on the rail",
            62_000L to "Cold brass hymn",
        )
        assertEquals(Lyrics.Synced(expected, 0L), synced("synced_basic.lrc"))
    }

    /**
     * TA1 (what tested): parses `synced_adversarial.lrc` and asserts the applied offset -1500 (the
     * last of two `[offset:]` tags, `+1500` as written), eighteen lines stably ordered by effective time carrying their
     * stamps as written: the `[mm:ss:xx]` colon fraction (14 500), minutes above 59 (61:05 and
     * 62:00), one line stamped three times (three events), the untimed continuation riding the
     * preceding stamp, inline word tags stripped with the words kept, `[00:04.00]` twice, the
     * out-of-order 24 000 line sorted before 30 000, a blank stamped line kept as an empty
     * line, and the CJK and RTL lines intact; also that every effective time is non-negative
     * (`[00:00.80]` clamps to 0 under the fixture's last-wins `[offset:+1500]`, applied -1500).
     *
     * TA2 (user-observable): a hostile real-world `.lrc` (translations on one stamp, chorus
     * repeats, karaoke word tags, a skewed offset) still plays in order, loses no word, and
     * never lights a line before the track begins.
     *
     * TA3 (semantics): preserves campaign §2 (grammar rows, multi-stamp = one event per stamp,
     * continuations, "nothing with words is ever dropped", clamp `max(0, stamp + offset)`) and
     * the `Lyrics.Synced` effective-time contract. PL-29: the clamp claim holds only under
     * `shown = stamp - offset` (RULED (b)); the fixture's last offset is `+1500` for that reason.
     */
    @Test
    fun synced_adversarial_is_eighteen_stably_ordered_events_offset_minus_1500() {
        val long = "And when the last lamp on the gantry fails and the river runs black beneath the " +
            "sleepers, the engine does not grieve, it counts, and counting is the only prayer it " +
            "was ever taught to say aloud"
        assertEquals(192, long.length)
        val expected = lines(
            800L to "Cold brass hymn",
            4_000L to "The furnace keeps the hours no clock can",
            4_000L to "La fournaise garde les heures qu'aucune horloge ne peut garder",
            9_000L to "Every rivet on the long bridge remembers the hand that set it in place",
            9_000L to "this line has no stamp and continues the one above",
            14_500L to "Colon fraction stamp, still a stamp",
            18_000L to "Word tags are stripped, words kept",
            24_000L to "Out of order, stamped earlier than the line before it",
            30_000L to "A chorus line stamped three times",
            40_000L to "機械の歌は夜に響く",
            45_000L to "أغنية الآلة تتردد " +
                "في الليل",
            50_000L to long,
            58_000L to "",
            60_000L to "Cold brass hymn",
            70_000L to "A chorus line stamped three times",
            110_000L to "A chorus line stamped three times",
            3_665_000L to "Minutes past fifty-nine are still minutes",
            3_720_000L to "The furnace keeps the hours no clock can",
        )
        val parsed = synced("synced_adversarial.lrc")
        assertEquals(Lyrics.Synced(expected, -1_500L), parsed)
        assertTrue(parsed.lines.all { LrcParser.effectiveTimeMs(it.timeMs!!, parsed.offsetMs) >= 0L })
        assertEquals(0L, LrcParser.effectiveTimeMs(800L, parsed.offsetMs))
    }

    /**
     * TA1 (what tested): parses the BOM + CRLF fixture and the bare-CR fixture; asserts each is
     * Synced with exactly the three README lines (1 000 / 4 000 / 8 000) and no BOM character
     * or carriage return in any line text.
     *
     * TA2 (user-observable): a `.lrc` saved by Windows Notepad (BOM, CRLF) or by an old Mac
     * editor (CR only) plays as three clean lines, not one smeared line or a leading garbage
     * glyph.
     *
     * TA3 (semantics): preserves campaign §2 terminators row (CRLF, LF, bare CR; leading U+FEFF
     * dropped).
     */
    @Test
    fun bom_crlf_and_bare_cr_fixtures_are_three_clean_synced_lines() {
        val expected = lines(
            1_000L to "Cold brass hymn",
            4_000L to "Wires hum at dawn",
            8_000L to "Steel heart beats",
        )
        for (name in listOf("synced_crlf_bom.lrc", "synced_cr_only.lrc")) {
            val parsed = synced(name)
            assertEquals(name, Lyrics.Synced(expected, 0L), parsed)
            assertTrue(name, parsed.lines.none { '﻿' in it.text || '\r' in it.text })
        }
    }

    /**
     * TA1 (what tested): reads the cp1252 fixture's bytes through the sidecar charset chain and
     * parses; asserts Synced with the three README lines carrying the accented letters, the
     * oe ligature and the em dash (the bytes are invalid UTF-8, so the chain falls through to
     * Windows-1252).
     *
     * TA2 (user-observable): a French `.lrc` saved in the old Western code page shows its
     * accents, not replacement characters.
     *
     * TA3 (semantics): preserves the Windows-1252 floor of the charset chain (PL-17 as amended
     * by the Regent 2026-10-20, D15: the sidecar chain is BOM → strict UTF-8 → the bounded
     * legacy-CJK sniff → Windows-1252). `LyricFixtures.text` reads through
     * `CueSheetParser.decodeBytes`, the `.cue` chain (BOM → strict UTF-8 → Windows-1252), not
     * the sidecar's sniffed chain; the sniff's own witnesses are `LegacyCjkSniffTest` and
     * `SidecarLrcTest.legacy_cjk_sniff_through_the_reader`.
     */
    @Test
    fun windows1252_fixture_keeps_its_accents() {
        val expected = lines(
            1_000L to "Près du rail, la lumière",
            4_000L to "Cœur d'acier, voix d'été",
            8_000L to "Déjà l'aube — déjà",
        )
        assertEquals(Lyrics.Synced(expected, 0L), synced("synced_windows1252.lrc"))
    }

    /**
     * TA1 (what tested): parses `unsynced_long.txt` and `unsynced_short.txt`; asserts Unsynced
     * (never Synced), forty and four lines, every line untimed, first and last lines as written.
     *
     * TA2 (user-observable): plain-text lyrics (no stamps) are offered as a static column the
     * listener scrolls by hand, in file order, with no invented timing.
     *
     * TA3 (semantics): preserves campaign §2 classification (Unsynced otherwise) and the
     * "estimated pacing for unsynced text is forbidden" rule (§1, a fabricated timing witness).
     */
    @Test
    fun plain_text_fixtures_are_unsynced_and_untimed() {
        val long = unsynced("unsynced_long.txt")
        assertEquals(40, long.lines.size)
        assertEquals(LyricLine(null, "Cold brass hymn (1)"), long.lines.first())
        assertEquals(LyricLine(null, "Cogs turn in dark (5)"), long.lines.last())
        assertTrue(long.lines.all { it.timeMs == null })

        val short = unsynced("unsynced_short.txt")
        assertEquals(
            listOf("Cold brass hymn", "Wires hum at dawn", "Steel heart beats", "Gears and embers"),
            short.lines.map { it.text },
        )
        assertTrue(short.lines.all { it.timeMs == null })
    }

    /**
     * TA1 (what tested): parses the three static `.lrc` fixtures: a lone `[00:00.00]` header
     * line over four lines (the blank header line is trimmed, four lines remain); one stamp
     * repeated on three lines (three lines, Unsynced); unreadable stamps (`[ab:cd.ef]`, `[99]`,
     * `[--:--.--]`, `[]`) shown as literal text, four lines, never refused.
     *
     * TA2 (user-observable): a lyrics file whose timing is broken or fake is still read to the
     * listener as static words; the Engine withholds no file's words on account of their timing.
     *
     * TA3 (semantics): preserves campaign §2 classification and Fork B / INV-IV-3a (structural
     * only: one distinct stamp is not a sync; unreadable timing is shown static, never refused);
     * pins the README's deferred grammar decision: leading and trailing blank lines trimmed.
     */
    @Test
    fun one_stamp_and_unreadable_stamps_are_static_never_refused() {
        assertEquals(
            listOf(
                "Cold brass hymn", "Wires hum at dawn",
                "The furnace keeps the hours no clock can", "Steel heart beats",
            ),
            unsynced("unsynced_header_only.lrc").lines.map { it.text },
        )
        assertEquals(
            listOf("Cold brass hymn", "Wires hum at dawn", "Steel heart beats"),
            unsynced("unsynced_single_stamp_repeated.lrc").lines.map { it.text },
        )
        val bad = unsynced("unsynced_bad_stamps.lrc")
        assertEquals(
            listOf(
                "[ab:cd.ef]Cold brass hymn", "[99]Wires hum at dawn",
                "[--:--.--]Steel heart beats", "[]Gears and embers",
            ),
            bad.lines.map { it.text },
        )
        assertTrue(bad.lines.all { it.timeMs == null })
    }

    /**
     * TA1 (what tested): parses `empty_whitespace.lrc` (spaces, a blank line, a tab, spaces) and
     * asserts `null`.
     *
     * TA2 (user-observable): an empty or whitespace-only `.lrc` shows nothing and does not mask
     * the file's own embedded lyrics (the reader treats it as absent and consults them).
     *
     * TA3 (semantics): preserves campaign §2 "Absent iff no non-empty line" and D17b.
     */
    @Test
    fun whitespace_only_fixture_is_absent() {
        assertNull(LrcParser.parse(LyricFixtures.text("empty_whitespace.lrc")))
    }
}
