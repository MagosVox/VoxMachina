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

package com.voxmachinaaudio.player.ui.verse

import com.voxmachinaaudio.player.data.lyrics.LrcParser
import com.voxmachinaaudio.player.data.lyrics.LyricCarrier
import com.voxmachinaaudio.player.data.lyrics.LyricLine
import com.voxmachinaaudio.player.data.lyrics.Lyrics
import com.voxmachinaaudio.player.data.lyrics.MainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The verse band's pure model: composition table, legibility floor, active line, alpha
 * function, typography ratio, glyph identity, and the adversarial fixtures' own contract
 * (Rite of the Inscribed Verse, G1-S). Pure JVM.
 *
 * Attestations are per test, in the `TA1 / TA2 / TA3` order of `Doctrine/test_attestation_charter.md`.
 */
class VerseModelTest {

    // ── The section 4.5 composition table ───────────────────────────────────────────────────

    /**
     * TA1: enumerates all 48 combinations of (embeddedAwareCollapsed, carrier, isVerseShown,
     *   subLegible, alternatePresent) through `VerseComposition.resolve` and asserts, for every one,
     *   the table's rows as independent implications (never by re-stating the expression).
     * TA2: a lyricless track never flashes a control during its read; the controls never appear
     *   on a restored (non-collapsed) screen or in the embedded pane; the swap exists only
     *   inside a shown band with two sources; a squat window shows nothing.
     * TA3: campaign section 4.5 "Composition, stated ONCE" and INV-IV-4b (the composition rules;
     *   the immediate boolean, never `transportAlpha`). Does NOT attest: the host's pixels.
     */
    @Test
    fun compositionTable_everyCombination() {
        val bools = listOf(false, true)
        var seen = 0
        for (collapsed in bools) for (carrier in VerseCarrierState.entries) for (shown in bools)
            for (sub in bools) for (alt in bools) {
                seen++
                val c = VerseComposition.resolve(collapsed, carrier, shown, sub, alt)
                val tag = "collapsed=$collapsed carrier=$carrier shown=$shown sub=$sub alt=$alt"
                if (!collapsed) assertEquals("$tag: restored/embedded composes nothing", VerseComposition.NONE, c)
                if (carrier == VerseCarrierState.Absent) assertEquals("$tag: Absent composes nothing", VerseComposition.NONE, c)
                if (sub) assertEquals("$tag: sub-legible composes nothing", VerseComposition.NONE, c)
                if (carrier == VerseCarrierState.Undetermined && !shown) {
                    assertFalse("$tag: no control flash during a read in bare ambient", c.control)
                }
                if (collapsed && !sub && carrier == VerseCarrierState.Present) assertTrue("$tag: Present shows the control", c.control)
                if (collapsed && !sub && carrier == VerseCarrierState.Undetermined && shown) {
                    assertTrue("$tag: chrome holds through Undetermined while shown", c.control && c.band)
                }
                assertEquals("$tag: band iff control and shown", c.control && shown, c.band)
                if (c.swap) assertTrue("$tag: swap only in a band with an alternate", c.band && alt)
                if (c.band && alt) assertTrue("$tag: swap composes in a band with an alternate", c.swap)
                if (c.band) assertTrue("$tag: band implies control", c.control)
            }
        assertEquals(48, seen)
    }

    // ── The legibility floor, in rows ───────────────────────────────────────────────────────

    /**
     * TA1: `VerseLegibility.pitchDp` for delta 0 and +1, then `rows` and `isSubLegible` for each
     *   of the six measured zone cells (69.6 / 108 / 126 / 140 / 84 / 84dp at the pitch their
     *   bucket's `artistNameDeltaSp` gives), for SYNCED and UNSYNCED, and for forced squat zones.
     * TA2: on every one of the six cells the lyrics are offered (Compact-Short and the tablets
     *   at 3 rows by the Q11 R-2 ruling), and a squat window with fewer than 3 rows shows no
     *   control and no strip rather than a crushed one.
     * TA3: campaign section 4.6 (F8: stated in rows, never dp; SYNCED at least 3), Q11 R-2 (the 3-row
     *   strip composes), and the judgment that the predicate does not key on `deficitWarning`
     *   (Compact-Short is a Tier-3 deficit cell and is ruled in). Does NOT attest the zone
     *   heights themselves: those are witnessed by `NowPlayingCollapsedZoneBaselineTest`.
     */
    @Test
    fun legibilityFloor_sixCells() {
        assertEquals(22.0f, VerseLegibility.pitchDp(16f, 0), 1e-4f)
        assertEquals(23.375f, VerseLegibility.pitchDp(16f, 1), 1e-4f)

        data class Cell(val name: String, val zone: Float, val delta: Int, val rows: Int)
        val cells = listOf(
            Cell("Compact-Short", 69.6f, 0, 3),
            Cell("Compact", 108f, 0, 4),
            Cell("Regular", 126f, 0, 5),
            Cell("Large", 140f, 1, 5),
            Cell("Tablet 1024", 84f, 1, 3),
            Cell("Tablet 1280", 84f, 1, 3),
        )
        val synced = Lyrics.Synced(listOf(LyricLine(0, "a"), LyricLine(1, "b")), 0)
        val unsynced = Lyrics.Unsynced(listOf(LyricLine(null, "a")))
        for (c in cells) {
            val rows = VerseLegibility.rows(c.zone, VerseLegibility.pitchDp(16f, c.delta))
            assertEquals(c.name, c.rows, rows)
            assertFalse("${c.name} SYNCED composes", VerseLegibility.isSubLegible(rows, synced))
            assertFalse("${c.name} UNSYNCED composes (Q11 R-2)", VerseLegibility.isSubLegible(rows, unsynced))
            assertFalse("${c.name} unanswered read composes", VerseLegibility.isSubLegible(rows, null))
        }
        // Squat: 2 rows is withheld for both kinds.
        val squat = VerseLegibility.rows(50f, 22f)
        assertEquals(2, squat)
        assertTrue(VerseLegibility.isSubLegible(squat, synced))
        assertTrue(VerseLegibility.isSubLegible(squat, unsynced))
        assertTrue(VerseLegibility.isSubLegible(squat, null))
        // An exact multiple is not lost to float error.
        assertEquals(3, VerseLegibility.rows(66f, 22f))
        assertEquals(0, VerseLegibility.rows(66f, 0f))
    }

    // ── The active line ─────────────────────────────────────────────────────────────────────

    private fun timed(offset: Long, vararg stamps: Pair<Long, String>) =
        Lyrics.Synced(stamps.map { LyricLine(it.first, it.second) }, offset)

    /**
     * TA1: `VerseTimeline` over a synced text with a one-stamp original + translation pair:
     *   before the first stamp, at each stamp, between stamps, on the pair, past the end.
     * TA2: the line lit and centred is the line being sung; a pair is lit together and centred as
     *   one group; before the first lyric nothing is current.
     * TA3: campaign section 4.4 / section 2 (lines sharing one stamp are one event; pre-first-line
     *   state, Logis #14a/#14b as amended by the Errant). Does NOT attest the offset sign.
     */
    @Test
    fun timeline_activeGroups() {
        val t = VerseTimeline(timed(0, 1_000L to "a", 2_000L to "b", 2_000L to "b'", 5_000L to "c"))
        assertEquals(-1, t.activeFirst(0))
        assertEquals(-1, t.activeFirst(999))
        assertEquals(0, t.activeFirst(1_000))
        assertEquals(0, t.activeFirst(1_999))
        assertEquals(1, t.activeFirst(2_000))
        assertEquals(1, t.activeFirst(4_999))
        assertEquals(2, t.groupLast(1))
        assertEquals(0, t.groupLast(0))
        assertEquals(3, t.activeFirst(5_000))
        assertEquals(3, t.activeFirst(999_999))
        assertEquals(-1, t.groupLast(-1))
    }

    /**
     * TA1: the same text with `offsetMs = +1500` and with a negative offset that clamps at 0:
     *   the active line is found on `max(0, timeMs + offsetMs)`, the offset applied once, here.
     * TA2: a `.lrc` whose author nudged the timing shows the nudged lines at the nudged moments;
     *   a negative shift past zero cannot make a line current before the song starts.
     * TA3: the effective-time contract of the shared type (`LrcParser.effectiveTimeMs`, G-pre
     *   Logis F1): the offset is never folded into the lines and never applied twice.
     */
    @Test
    fun timeline_appliesOffsetOnce() {
        val lines = arrayOf(1_000L to "a", 2_000L to "b")
        val later = VerseTimeline(timed(1_500, *lines)) // effective 2500, 3500
        assertEquals(-1, later.activeFirst(2_499))
        assertEquals(0, later.activeFirst(2_500))
        assertEquals(1, later.activeFirst(3_500))
        val earlier = VerseTimeline(timed(-1_500, *lines)) // effective max(0,-500)=0, 500
        assertEquals(0, earlier.activeFirst(0))
        assertEquals(1, earlier.activeFirst(500))
        assertEquals(LrcParser.effectiveTimeMs(1_000, -1_500), 0L)
    }

    // ── The alpha function ──────────────────────────────────────────────────────────────────

    /**
     * TA1: `VerseAlpha.alpha(index, first, last, floor, mode, compact)`, the function the band
     *   itself calls with its animated floor: for tracking, paused, static and pre-first-line,
     *   symmetric and Compact-asymmetric, at distances 0 to 3 and beyond on both sides, against the
     *   `VerseTuning` start values (read from the object, so G1-T moves the test with the constants),
     *   plus a mid-tween floor (0.2) that sits between the two modes' floors.
     * TA2: the line being sung is full, its neighbours step down in logical lines, far lines vanish
     *   while tracking but stay legible while paused, mid-fade lines follow the animated floor, and
     *   on a 320dp phone the emphasis leans toward the upcoming line; an unsynced text is uniformly legible.
     * TA3: campaign section 2 and section 4.6 (`alpha = max(floor, falloff(|i - active|))`,
     *   asymmetric falloff on Compact, F16); section 4.7 "Now survives a scroll-away" (paused floor);
     *   Reductor P1-2 / Logis F7 (the shipped rule is the tested one).
     */
    @Test
    fun alpha_functionTable() {
        val a = VerseAlpha
        val track = VerseAlpha.floor(VerseAlphaMode.TRACKING)
        val paused = VerseAlpha.floor(VerseAlphaMode.PAUSED)
        // Tracking, symmetric, active group [4,5].
        assertEquals(1f, a.alpha(4, 4, 5, track, VerseAlphaMode.TRACKING, false), 0f)
        assertEquals(1f, a.alpha(5, 4, 5, track, VerseAlphaMode.TRACKING, false), 0f)
        assertEquals(VerseTuning.FALLOFF_NEXT[1], a.alpha(6, 4, 5, track, VerseAlphaMode.TRACKING, false), 0f)
        assertEquals(VerseTuning.FALLOFF_NEXT[2], a.alpha(7, 4, 5, track, VerseAlphaMode.TRACKING, false), 0f)
        assertEquals(0f, a.alpha(8, 4, 5, track, VerseAlphaMode.TRACKING, false), 0f)
        assertEquals(VerseTuning.FALLOFF_PREVIOUS[1], a.alpha(3, 4, 5, track, VerseAlphaMode.TRACKING, false), 0f)
        assertEquals(VerseTuning.FALLOFF_PREVIOUS[2], a.alpha(2, 4, 5, track, VerseAlphaMode.TRACKING, false), 0f)
        assertEquals(0f, a.alpha(40, 4, 5, track, VerseAlphaMode.TRACKING, false), 0f)
        // Paused: the floor holds far lines legible; the active group keeps full emphasis.
        assertEquals(VerseTuning.PAUSED_FLOOR_ALPHA, a.alpha(40, 4, 5, paused, VerseAlphaMode.PAUSED, false), 0f)
        assertEquals(1f, a.alpha(4, 4, 5, paused, VerseAlphaMode.PAUSED, false), 0f)
        // Mid-tween: an animated floor between the two modes lifts only the lines whose falloff is below it.
        assertEquals(0.2f, a.alpha(40, 4, 5, 0.2f, VerseAlphaMode.PAUSED, false), 0f)
        assertEquals(VerseTuning.FALLOFF_NEXT[1], a.alpha(6, 4, 5, 0.2f, VerseAlphaMode.PAUSED, false), 0f)
        // Compact asymmetric: previous weaker, next stronger, at every distance the lists cover.
        assertEquals(VerseTuning.FALLOFF_PREVIOUS_COMPACT[1], a.alpha(3, 4, 5, track, VerseAlphaMode.TRACKING, true), 0f)
        assertEquals(0f, a.alpha(2, 4, 5, track, VerseAlphaMode.TRACKING, true), 0f) // previous distance 2: past the list
        assertEquals(VerseTuning.FALLOFF_NEXT_COMPACT[1], a.alpha(6, 4, 5, track, VerseAlphaMode.TRACKING, true), 0f)
        assertEquals(VerseTuning.FALLOFF_NEXT_COMPACT[2], a.alpha(7, 4, 5, track, VerseAlphaMode.TRACKING, true), 0f) // next distance 2
        assertEquals(0f, a.alpha(8, 4, 5, track, VerseAlphaMode.TRACKING, true), 0f) // next distance 3: past the list
        assertTrue(a.alpha(6, 4, 5, track, VerseAlphaMode.TRACKING, true) > a.alpha(3, 4, 5, track, VerseAlphaMode.TRACKING, true))
        // Pre-first line: no line is current; line 0 carries the near-line step, never 1.0.
        assertEquals(VerseTuning.FALLOFF_NEXT[1], a.alpha(0, -1, -1, track, VerseAlphaMode.TRACKING, false), 0f)
        assertTrue(a.alpha(0, -1, -1, paused, VerseAlphaMode.PAUSED, false) < 1f)
        // Static (UNSYNCED): uniform, whatever floor is passed.
        assertEquals(VerseTuning.UNSYNCED_ALPHA, a.alpha(0, -1, -1, track, VerseAlphaMode.STATIC, false), 0f)
        assertEquals(VerseTuning.UNSYNCED_ALPHA, a.alpha(39, -1, -1, 0.2f, VerseAlphaMode.STATIC, true), 0f)
    }

    /**
     * TA1: `VerseAlpha.edgeZones(top, height, viewport, fade)`, the per-pixel edge zones the band masks on a line
     *   outside the active group, in the line's own coordinates (a 20px line, a 100px window, a 10px depth):
     *   a line wholly inside, flush at the top, flush at the bottom or between, has NO zone (its pixels do not
     *   move); one 4px past the top has one top zone 4px deep (the cut, less than the depth), from its 4th to its
     *   8th pixel, 0 at the edge (4) and 1 at 8; one 15px past the top has the full 10px depth, from 15 to 20
     *   (clamped to the line), 0 at 15 and 1 at 25; mirrored past the bottom (4px past: from 12 to 16, 0 at 16,
     *   1 at 12; 15px past: from 0 to 5, 0 at 5, 1 at -5); a line taller than the window cut 10px at each edge has
     *   both zones; one wholly outside, a zero-height line and a zero depth have none; the zone deepens with the
     *   cut and never past the depth. `VerseTuning.EDGE_FADE_DP` is positive (the one knob).
     * TA2: a lyric line sliding out at the strip's edge fades, pixel by pixel, over a zone that opens as it
     *   leaves (no pop at the crossing) instead of standing as a hard-cut sliver; every line standing whole
     *   inside the strip, even flush at its edge, is drawn exactly as before.
     * TA3: T1 (G4-T, the edge fade re-shaped per pixel: "rows wholly inside pixel-identical" means VISUAL rows; a
     *   cut line still reads as cut, never gone; one constant, no second knob);
     *   `feedback_any_content_cutoff_is_no_go`. Does NOT attest the band's read of the layout nor the `DstIn`
     *   draw (the host compose rows do).
     */
    @Test
    fun edgeZones_functionTable() {
        assertTrue("one knob, a positive depth", VerseTuning.EDGE_FADE_DP > 0f)
        val z = VerseAlpha::edgeZones
        assertEquals(emptyList<VerseAlpha.EdgeZone>(), z(0f, 20f, 100f, 10f))
        assertEquals(emptyList<VerseAlpha.EdgeZone>(), z(80f, 20f, 100f, 10f))
        assertEquals(emptyList<VerseAlpha.EdgeZone>(), z(37f, 20f, 100f, 10f))
        assertEquals(listOf(VerseAlpha.EdgeZone(4f, 8f, zeroY = 4f, fullY = 8f)), z(-4f, 20f, 100f, 10f))
        assertEquals(listOf(VerseAlpha.EdgeZone(15f, 20f, zeroY = 15f, fullY = 25f)), z(-15f, 20f, 100f, 10f))
        assertEquals(listOf(VerseAlpha.EdgeZone(12f, 16f, zeroY = 16f, fullY = 12f)), z(84f, 20f, 100f, 10f))
        assertEquals(listOf(VerseAlpha.EdgeZone(0f, 5f, zeroY = 5f, fullY = -5f)), z(95f, 20f, 100f, 10f))
        assertEquals(
            listOf(VerseAlpha.EdgeZone(10f, 20f, zeroY = 10f, fullY = 20f), VerseAlpha.EdgeZone(100f, 110f, zeroY = 110f, fullY = 100f)),
            z(-10f, 120f, 100f, 10f),
        )
        assertEquals(emptyList<VerseAlpha.EdgeZone>(), z(-20f, 20f, 100f, 10f))
        assertEquals(emptyList<VerseAlpha.EdgeZone>(), z(100f, 20f, 100f, 10f))
        assertEquals(emptyList<VerseAlpha.EdgeZone>(), z(-10f, 0f, 100f, 10f))
        assertEquals(emptyList<VerseAlpha.EdgeZone>(), z(-10f, 20f, 100f, 0f))
        val shallow = z(-2f, 20f, 100f, 10f).single()
        val deeper = z(-6f, 20f, 100f, 10f).single()
        val full = z(-30f, 40f, 100f, 10f).single()
        assertTrue("the zone deepens with the cut", deeper.to - deeper.from > shallow.to - shallow.from)
        assertEquals("and never past the depth", 10f, full.to - full.from, 0f)
    }

    /**
     * TA1: `VerseLegibility.isSubLegible(rows, lyrics, forcedFloor)` with the harness's forced floors (4, 5, 6) for the
     *   six cells' row counts (3, 4, 5, 5, 3, 3) and both kinds of text, then with no forced floor.
     * TA2: on the harness the Regent can raise the floor and SEE the withheld path (no control, no strip) on any cell;
     *   with the floor back on the table every ruled cell composes.
     * TA3: campaign section 13.3 #14 and #17 (the withholding clause), made renderable by the harness's min-rows
     *   override; the real floors (3 / 3) are untouched. Does NOT attest the host's rendering of the withheld state
     *   (the compose test does).
     */
    @Test
    fun legibilityFloor_forcedFloorWithholds() {
        val synced = Lyrics.Synced(listOf(LyricLine(0, "a"), LyricLine(1, "b")), 0)
        val unsynced = Lyrics.Unsynced(listOf(LyricLine(null, "a")))
        for (rows in listOf(3, 4, 5)) for (lyrics in listOf(synced, unsynced, null)) {
            for (floor in listOf(4, 5, 6)) {
                assertEquals("rows=$rows floor=$floor", rows < floor, VerseLegibility.isSubLegible(rows, lyrics, floor))
            }
            assertFalse("rows=$rows: the table composes", VerseLegibility.isSubLegible(rows, lyrics, null))
        }
        assertTrue(VerseLegibility.isSubLegible(2, synced, null))
    }

    // ── Glyph identity ──────────────────────────────────────────────────────────────────────

    /**
     * TA1: reads the production source of `VerseToggle` (`ui/verse/VerseControls.kt`, comment lines
     *   dropped) and asserts that it draws `imageVector = Icons.Outlined.Lyrics` and names no
     *   chevron-family vector (`KeyboardArrow*`, `KeyboardDoubleArrow*`, `ExpandMore`, `ExpandLess`,
     *   `ArrowDropUp`, `ArrowDropDown`, `ArrowUpward`, `ArrowDownward`, `ChevronLeft`, `ChevronRight`,
     *   `UnfoldLess`, `UnfoldMore`).
     * TA2: the verse control can never be mistaken for the collapse chevron that sits above it
     *   (`KeyboardArrowDown` rotated 180 degrees; `KeyboardArrowUp` at 0 degrees is pixel-identical
     *   and forbidden): the one glyph the control draws is the lyric shape the Regent chose on the
     *   harness (Q12, 2026-10-20), and no chevron vector is reachable from the file. A source
     *   witness is sufficient because the glyph is named directly at its one call (the candidate
     *   enum and mapping are deleted, so there is no indirection to drift through).
     * TA3: fails if the toggle's icon is changed to any chevron-family vector, or is no longer the
     *   outlined lyric glyph. Campaign section 4.5 Glyph clause (F7: chevron identity stated in
     *   pixels). Does NOT attest the rendered pixels (the Regent ruled them on the harness).
     */
    @Test
    fun productionGlyph_isTheOutlinedLyric_neverAChevron() {
        val code = MainSource.read("ui/verse/VerseControls.kt").replace("\r\n", "\n")
            .lines().filter { !it.trim().startsWith("*") && !it.trim().startsWith("/*") && !it.trim().startsWith("//") }
            .joinToString("\n")
        assertTrue("VerseToggle draws the outlined lyric glyph", code.contains("imageVector = Icons.Outlined.Lyrics"))
        assertFalse(
            "no chevron-family vector is named in the control file",
            Regex(
                """KeyboardArrow|KeyboardDoubleArrow|ExpandMore|ExpandLess|ArrowDropUp|ArrowDropDown|ArrowUpward|ArrowDownward|""" +
                    """ChevronLeft|ChevronRight|UnfoldLess|UnfoldMore""",
            ).containsMatchIn(code),
        )
    }

    // ── Names ───────────────────────────────────────────────────────────────────────────────

    /**
     * TA1: `VerseSourceNames.of` for the sidecar and every embedded carrier.
     * TA2: the swap's readout names the two places a lyric came from in at most four characters.
     * TA3: section 4.5.1 (nouns bounded to four characters; "LRC"/"Tag" candidates, Linguistica rules at Veritas).
     */
    @Test
    fun sourceNames_boundedToFourCharacters() {
        assertEquals("LRC", VerseSourceNames.of(LyricCarrier.SIDECAR_LRC))
        for (c in LyricCarrier.entries.filter { it != LyricCarrier.SIDECAR_LRC }) {
            assertEquals("Tag", VerseSourceNames.of(c))
        }
        assertEquals("Tag", VerseSourceNames.of(null))
        assertTrue(VerseSourceNames.SIDECAR.length <= 4 && VerseSourceNames.EMBEDDED.length <= 4)
    }

    // ── The fixtures' own contract ──────────────────────────────────────────────────────────

    /**
     * TA1: walks every `VerseFixtures` text: a Synced text has a stamp on every line, is sorted by
     *   effective time, has at least two distinct effective times and one non-blank line; an
     *   Unsynced text has no stamp; then pins the adversarial set (15/40/70 characters, a tall
     *   line, one CJK, one RTL, a one-stamp original + translation pair, a blank gap, forty
     *   unsynced lines) and that each alternate differs from its primary.
     * TA2: the Regent sees what the campaign promised: the adversarial lines the checklist
     *   names, in a text the real parser would have classified the same way.
     * TA3: the `Lyrics` contract of the shared type (G-pre; INV-IV-3a, at least 2 distinct stamps) and
     *   campaign section 5 / section 13.3 #2 (the adversarial fixture). Does NOT attest the parser (G2's).
     */
    @Test
    fun fixtures_honourTheLyricsContract_andTheAdversarialSet() {
        assertEquals(15, VerseFixtures.LINE_15.length)
        assertEquals(40, VerseFixtures.LINE_40.length)
        assertEquals(70, VerseFixtures.LINE_70.length)
        assertTrue(VerseFixtures.LINE_TALL.length > 300)
        assertTrue(VerseFixtures.LINE_CJK.any { Character.UnicodeScript.of(it.code) in setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA) })
        assertTrue(VerseFixtures.LINE_RTL.any { Character.getDirectionality(it) == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC })

        for (f in VerseFixtures.ALL) {
            for (lyrics in listOfNotNull(f.read.primary, f.read.alternate)) {
                assertTrue("${f.id}: a non-blank line", lyrics.lines.any { it.text.isNotBlank() })
                when (lyrics) {
                    is Lyrics.Synced -> {
                        assertTrue("${f.id}: every line stamped", lyrics.lines.all { it.timeMs != null })
                        val eff = lyrics.lines.map { LrcParser.effectiveTimeMs(it.timeMs!!, lyrics.offsetMs) }
                        assertEquals("${f.id}: sorted", eff.sorted(), eff)
                        assertTrue("${f.id}: at least 2 distinct stamps", eff.toSet().size >= 2)
                    }
                    is Lyrics.Unsynced -> assertTrue("${f.id}: no stamps", lyrics.lines.all { it.timeMs == null })
                }
            }
            assertTrue("${f.id}: clock covers the parked position", f.parkedPositionMs < f.durationMs)
            val alt = f.read.alternate
            if (alt != null) {
                assertNotEquals("${f.id}: the alternate differs from the primary", f.read.primary.lines.map { it.text }, alt.lines.map { it.text })
                assertEquals(LyricCarrier.SIDECAR_LRC, f.read.primaryCarrier)
                assertTrue(f.read.alternateCarrier != null)
            } else {
                assertNull(f.read.alternateCarrier)
            }
        }
        val adv = VerseFixtures.SYNCED_ADVERSARIAL.lines.map { it.text }
        for (needle in listOf(VerseFixtures.LINE_15, VerseFixtures.LINE_40, VerseFixtures.LINE_70, VerseFixtures.LINE_TALL, VerseFixtures.LINE_CJK, VerseFixtures.LINE_RTL)) {
            assertTrue("adversarial set carries: ${needle.take(12)}", needle in adv)
        }
        val pair = VerseFixtures.SYNCED_ADVERSARIAL.lines.filter { it.text == VerseFixtures.LINE_ORIGINAL || it.text == VerseFixtures.LINE_TRANSLATION }
        assertEquals(2, pair.size)
        assertEquals("original + translation share one stamp", 1, pair.map { it.timeMs }.toSet().size)
        assertTrue("a blank gap line", VerseFixtures.SYNCED_ADVERSARIAL.lines.any { it.text.isBlank() })
        assertEquals(40, VerseFixtures.UNSYNCED_LONG.lines.size)
        assertTrue("the tall-group fixture has one event of three lines",
            VerseFixtures.SYNCED_TALL_GROUP.lines.count { it.timeMs == 6_000L } == 3)
    }

    // ── Structural gates (release safety) ───────────────────────────────────────────────────

    /**
     * TA1: reads the production sources: `VerseDebugConfig.HARNESS` must be exactly
     *   `BuildConfig.DEBUG && false` as committed; `VerseHarnessFrame` must be referenced from
     *   `MainActivity.kt` once and nowhere else outside `ui/verse/`; `MainActivity.kt` must pass a
     *   `verse =` argument at exactly one `NowPlayingScreen` call (the standalone one, not the embedded pane's).
     *   The `VerseFeed` interface body must name no harness-only member (substrate, reduce-motion
     *   override, forced floor, scrim preset, glyph scale, geometry and machine sinks), and `NowPlayingScreen.kt` must name no `VerseSubstrate`.
     * TA2: a release build, and a debug build as committed, show the listener nothing of the
     *   harness: the preview venue is never reachable by anyone but the Regent with the flag
     *   flipped locally.
     * TA3: the house debug-gate pattern (`AuguryDebugConfig`: `BuildConfig.DEBUG && <flag>`, `val`
     *   not `const val`), campaign section 10 (no verse in the embedded pane) and G1-S (g) ("no
     *   production reachability"). Source-grep witnesses only; they do not run the app.
     */
    @Test
    fun harness_isStructurallyGated_andNeverCommittedOn() {
        val config = MainSource.read("ui/verse/VerseDebugConfig.kt")
        assertTrue("HARNESS must be committed false", Regex("""val HARNESS: Boolean = BuildConfig\.DEBUG && false\b""").containsMatchIn(config))
        assertFalse("must be a val, not const val", config.contains("const val HARNESS"))

        val outside = MainSource.all().filter { (path, _) -> !path.startsWith("ui/verse/") }
        val referrers = outside.filter { (_, text) -> text.contains("VerseHarnessFrame") }.map { it.first }
        assertEquals(listOf("MainActivity.kt"), referrers)
        assertTrue("HARNESS flag read only inside ui/verse", outside.none { (_, text) -> text.contains("VerseDebugConfig") })

        // The production seam: VerseFeed carries no harness-only member (they travel in VerseHarnessOptions).
        val model = MainSource.read("ui/verse/VerseModel.kt").replace("\r\n", "\n")
        val feedBody = model.substringAfter("interface VerseFeed {").substringBefore("\n}\n")
        for (harnessOnly in listOf("substrate", "reduceMotionOverride", "minRowsOverride", "onGeometry", "onMachine", "scrimPreset", "glyphScale", "edgeFadeOff")) {
            assertFalse("VerseFeed must not carry $harnessOnly", Regex("""\b$harnessOnly\b""").containsMatchIn(feedBody.lines().filter { !it.trim().startsWith("*") && !it.trim().startsWith("/*") }.joinToString("\n")))
        }
        val screen = MainSource.read("ui/screens/NowPlayingScreen.kt")
        assertFalse("NowPlayingScreen names no harness type", screen.contains("VerseSubstrate.") || screen.contains("import com.voxmachinaaudio.player.ui.verse.VerseSubstrate\n"))

        val main = MainSource.read("MainActivity.kt")
        assertEquals("exactly one verse = argument in MainActivity", 1, Regex("""\bverse = """).findAll(main).count())
        val embeddedCall = Regex("""NowPlayingScreen\(\s*viewModel = playbackVm,\s*embedded = true,([\s\S]{0,400})""").find(main)
        assertNotNull("the embedded call site is found", embeddedCall)
        assertFalse("the embedded pane gets no verse", embeddedCall!!.groupValues[1].contains("verse ="))
    }
}
