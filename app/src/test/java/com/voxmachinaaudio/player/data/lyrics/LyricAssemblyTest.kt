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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Candidate ranking, classification and the [LyricRead] assembly — Rite of the Inscribed
 * Verse, G2 (f), campaign §2 (carrier order, D2 sidecar first) and §4.5.1 (the record).
 * Pure JVM.
 */
class LyricAssemblyTest {

    private val synced = "[00:01.00]one\n[00:02.00]two"
    private val plain = "just words\nmore words"

    private fun c(carrier: LyricCarrier, text: String, preSplit: List<Pair<Long, String>>? = null) =
        LyricCandidate(carrier, text, preSplit)

    /**
     * TA1 (what tested): ranks every `LyricCarrier` and asserts the full seven-carrier order
     * SIDECAR_LRC, ID3_SYLT, ID3_USLT, VORBIS_LYRICS, VORBIS_UNSYNCEDLYRICS, MP4_LYR,
     * APE_LYRICS with seven distinct ranks; then reads the production source and asserts the
     * `rank` function is an exhaustive `when` with no `else` branch.
     *
     * TA2 (user-observable): which lyric the listener sees first when a file carries several
     * is the deliberate order (a dropped-in `.lrc` first, then the file's synchronised lyrics,
     * then its plain ones), never an accident of which tag the scanner met first.
     *
     * TA3 (semantics): preserves campaign §2 carrier order and D-GPRE (3): a new `LyricCarrier`
     * must fail to compile until placed (no `else`).
     */
    @Test
    fun full_seven_carrier_order_and_exhaustive_when() {
        assertEquals(
            listOf(
                LyricCarrier.SIDECAR_LRC, LyricCarrier.ID3_SYLT, LyricCarrier.ID3_USLT,
                LyricCarrier.VORBIS_LYRICS, LyricCarrier.VORBIS_UNSYNCEDLYRICS,
                LyricCarrier.MP4_LYR, LyricCarrier.APE_LYRICS,
            ),
            LyricCarrier.entries.sortedBy { LyricAssembly.rank(it) }.also { assertEquals(7, it.size) },
        )
        assertEquals(7, LyricCarrier.entries.map { LyricAssembly.rank(it) }.toSet().size)

        val source = MainSource.read("data/lyrics/LyricAssembly.kt")
        val rankBody = source.substringAfter("fun rank(").substringBefore("fun classify(")
        assertTrue(rankBody.contains("when (carrier)"))
        assertFalse("rank must be exhaustive without else", rankBody.contains("else ->"))
    }

    /**
     * TA1 (what tested): assembles candidates supplied in reverse rank order and asserts the
     * sidecar is primary and the first-ranked EMBEDDED yielding carrier is the alternate (the
     * lower-ranked APE one is not); then assembles two candidates of the same carrier (two
     * `USLT` frames) and asserts frame order is kept (stable sort) and the second is NOT
     * offered as an alternate.
     *
     * TA2 (user-observable): a listener's `.lrc` is shown first and the file's own text is one
     * tap away; two lyric frames from one tag are not mistaken for two sources.
     *
     * TA3 (semantics): preserves D2 (sidecar first), campaign §2 stable-sort tie rule, and
     * §4.5.1 as amended by Q17 (ii)(a): the alternate is the first EMBEDDED source against a
     * sidecar primary.
     */
    @Test
    fun sidecar_before_embedded_and_same_carrier_ties_are_stable() {
        val read = LyricAssembly.assemble(
            listOf(
                c(LyricCarrier.APE_LYRICS, plain),
                c(LyricCarrier.ID3_USLT, plain),
                c(LyricCarrier.SIDECAR_LRC, synced),
            ),
        )!!
        assertEquals(LyricCarrier.SIDECAR_LRC, read.primaryCarrier)
        assertTrue(read.primary is Lyrics.Synced)
        assertEquals(LyricCarrier.ID3_USLT, read.alternateCarrier)
        assertTrue(read.alternate is Lyrics.Unsynced)

        val twins = LyricAssembly.assemble(
            listOf(
                c(LyricCarrier.ID3_USLT, "first frame"),
                c(LyricCarrier.ID3_USLT, "second frame"),
            ),
        )!!
        assertEquals(listOf("first frame"), twins.primary.lines.map { it.text })
        assertNull(twins.alternate)
        assertNull(twins.alternateCarrier)
    }

    /**
     * TA1 (what tested): a sidecar whose text yields nothing (whitespace only) is skipped and
     * the embedded candidates are consulted; a higher-ranked embedded candidate that yields
     * nothing is skipped in favour of the next; nothing yielding anywhere returns `null`.
     *
     * TA2 (user-observable): an empty `.lrc` (or an empty lyric frame) never blanks the verse
     * when the file does carry lyrics.
     *
     * TA3 (semantics): preserves campaign G2 (f) "a sidecar yielding nothing counts as absent
     * and the embedded candidates are consulted" and D17b.
     */
    @Test
    fun fallback_when_the_sidecar_or_a_higher_carrier_yields_nothing() {
        val fellBack = LyricAssembly.assemble(
            listOf(c(LyricCarrier.SIDECAR_LRC, "  \n\t\n"), c(LyricCarrier.VORBIS_LYRICS, synced)),
        )!!
        assertEquals(LyricCarrier.VORBIS_LYRICS, fellBack.primaryCarrier)
        assertNull(fellBack.alternate)

        val skippedBlank = LyricAssembly.assemble(
            listOf(c(LyricCarrier.ID3_SYLT, "[00:01.00]"), c(LyricCarrier.MP4_LYR, plain)),
        )!!
        assertEquals(LyricCarrier.MP4_LYR, skippedBlank.primaryCarrier)

        assertNull(LyricAssembly.assemble(listOf(c(LyricCarrier.SIDECAR_LRC, " "), c(LyricCarrier.ID3_USLT, ""))))
        assertNull(LyricAssembly.assemble(emptyList()))
    }

    /**
     * TA1 (what tested): D-GPRE (4) INVERTED by Q17 (i)(c). A `.lrc` and an embedded `USLT`
     * holding byte-identical text render identically, so the record carries NO alternate (and
     * no alternate carrier); the same holds when the embedded carrier is a `SYLT` whose joined
     * lines and times equal the `.lrc`'s, and when the written stamps differ but the EFFECTIVE
     * times agree (`[offset:+500]` with stamps 500 ms later than the tag's).
     *
     * TA2 (user-observable): when the listener's `.lrc` and the file's tag say the same thing
     * at the same moments, no swap control is offered, since it would swap to what is already
     * shown and there is no flawed one to find.
     *
     * TA3 (semantics): preserves Q17 (i)(c) render-identity (same kind, same non-blank
     * trimmed texts, same effective times `max(0, timeMs + offsetMs)`) and D-GPRE (4) closed.
     */
    @Test
    fun render_identical_embedded_is_no_alternate() {
        val sameText = LyricAssembly.assemble(
            listOf(c(LyricCarrier.SIDECAR_LRC, synced), c(LyricCarrier.ID3_USLT, synced)),
        )!!
        assertEquals(LyricCarrier.SIDECAR_LRC, sameText.primaryCarrier)
        assertNull(sameText.alternate)
        assertNull(sameText.alternateCarrier)

        val sylt = LyricAssembly.assemble(
            listOf(
                c(LyricCarrier.SIDECAR_LRC, synced),
                c(LyricCarrier.ID3_SYLT, "one\ntwo", listOf(1_000L to "one\n", 2_000L to "two")),
            ),
        )!!
        assertNull(sylt.alternate)

        val effectiveEqual = LyricAssembly.assemble(
            listOf(
                c(LyricCarrier.SIDECAR_LRC, "[offset:+500]\n[00:01.50]one\n[00:02.50]two"),
                c(LyricCarrier.ID3_USLT, "[00:01.00]one\n[00:02.00]two"),
            ),
        )!!
        assertNull(effectiveEqual.alternate)
    }

    /**
     * TA1 (what tested): the same words are two sources when they do not RENDER identically.
     * (1) A synced `.lrc` against a synced embedded text with the same words at different
     * effective times keeps the alternate. (2) A synced `.lrc` against a static tag with the
     * same words keeps it (kind differs). (3) A static `.lrc` against a synced tag keeps it.
     * (4) A reformatted text (extra word) keeps it; no near-equality heuristic.
     *
     * TA2 (user-observable): a badly timed `.lrc` never hides the correctly timed tag (the
     * commonest flaw is timing), and a synced file is never collapsed into its plain twin.
     *
     * TA3 (semantics): preserves Q17 (i)(c): kind and effective times are part of
     * render-identity, and a near-equal text is two sources.
     */
    @Test
    fun differing_timing_kind_or_words_keep_the_alternate() {
        val mistimed = LyricAssembly.assemble(
            listOf(c(LyricCarrier.SIDECAR_LRC, synced), c(LyricCarrier.ID3_USLT, "[00:01.40]one\n[00:02.40]two")),
        )!!
        assertEquals(LyricCarrier.ID3_USLT, mistimed.alternateCarrier)
        assertTrue(mistimed.alternate is Lyrics.Synced)

        val againstStatic = LyricAssembly.assemble(
            listOf(c(LyricCarrier.SIDECAR_LRC, synced), c(LyricCarrier.ID3_USLT, "one\ntwo")),
        )!!
        assertEquals(LyricCarrier.ID3_USLT, againstStatic.alternateCarrier)
        assertTrue(againstStatic.alternate is Lyrics.Unsynced)

        val staticAgainstSynced = LyricAssembly.assemble(
            listOf(c(LyricCarrier.SIDECAR_LRC, "one\ntwo"), c(LyricCarrier.VORBIS_LYRICS, synced)),
        )!!
        assertEquals(LyricCarrier.VORBIS_LYRICS, staticAgainstSynced.alternateCarrier)

        val reformatted = LyricAssembly.assemble(
            listOf(c(LyricCarrier.SIDECAR_LRC, "one\ntwo"), c(LyricCarrier.ID3_USLT, "one\ntwo!")),
        )!!
        assertEquals(LyricCarrier.ID3_USLT, reformatted.alternateCarrier)
    }

    /**
     * TA1 (what tested): blank-only differences are ignored. A static `.lrc` with blank stanza
     * and trailing lines against a tag of the same non-blank lines (padded with spaces), and a
     * synced pair that differs only by a blank stamped line, each yield no alternate.
     *
     * TA2 (user-observable): a stray empty line or trailing space in one source never causes a
     * pointless swap control.
     *
     * TA3 (semantics): preserves Q17 (i)(c) "blank-only differences never keep a swap".
     */
    @Test
    fun blank_only_differences_do_not_keep_an_alternate() {
        val staticPair = LyricAssembly.assemble(
            listOf(c(LyricCarrier.SIDECAR_LRC, "a\n\nb\n\n"), c(LyricCarrier.ID3_USLT, "a\n  b  ")),
        )!!
        assertNull(staticPair.alternate)

        val syncedPair = LyricAssembly.assemble(
            listOf(
                c(LyricCarrier.SIDECAR_LRC, "[00:01.00]a\n[00:01.50]\n[00:02.00]b"),
                c(LyricCarrier.ID3_USLT, "[00:01.00]a\n[00:02.00]b"),
            ),
        )!!
        assertNull(syncedPair.alternate)
    }

    /**
     * TA1 (what tested): with an EMBEDDED primary `alternate` is `null` however many other
     * carriers the tag holds (SYLT + USLT + APE); and with a sidecar primary only the FIRST
     * embedded candidate is compared: when it renders identically there is no alternate even
     * though a lower-ranked embedded text differs (D-ALT-EMB).
     *
     * TA2 (user-observable): a file with several lyric tags and no `.lrc` shows its ranked
     * text with no swap control, and the control never shows two names that both read "Tag".
     *
     * TA3 (semantics): preserves Q17 (ii)(a) and the D-ALT-EMB docket (within-embedded
     * multiples unreachable by design).
     */
    @Test
    fun embedded_primary_has_no_alternate_and_only_the_first_embedded_is_compared() {
        val embeddedOnly = LyricAssembly.assemble(
            listOf(
                c(LyricCarrier.APE_LYRICS, "ape words"),
                c(LyricCarrier.ID3_USLT, plain),
                c(LyricCarrier.ID3_SYLT, "one\ntwo", listOf(1_000L to "one\n", 2_000L to "two")),
            ),
        )!!
        assertEquals(LyricCarrier.ID3_SYLT, embeddedOnly.primaryCarrier)
        assertNull(embeddedOnly.alternate)
        assertNull(embeddedOnly.alternateCarrier)

        val firstEmbeddedIdentical = LyricAssembly.assemble(
            listOf(
                c(LyricCarrier.SIDECAR_LRC, synced),
                c(LyricCarrier.ID3_USLT, synced),
                c(LyricCarrier.APE_LYRICS, "something else entirely"),
            ),
        )!!
        assertNull(firstEmbeddedIdentical.alternate)
    }

    /**
     * TA1 (what tested): classifies SYLT candidates. A format-2 candidate (`preSplit` set)
     * with two distinct times is Synced at offset 0 with its units joined into lines; one
     * whose units share a single time is Unsynced; a format-1 candidate (`preSplit = null`,
     * frame-count times, text joined by newlines) is Unsynced via the parser; a `preSplit` that
     * joins to no text is absent; a SYLT text that happens to contain LRC stamps is NOT parsed
     * as LRC when `preSplit` is present.
     *
     * TA2 (user-observable): a file's own timed lyrics move with the music; a format whose
     * times are not milliseconds is shown static rather than guessed.
     *
     * TA3 (semantics): preserves campaign §2 SYLT rows, D-GPRE (2) (format-1 SYLT static) and
     * Fork B / INV-IV-3a.
     */
    @Test
    fun sylt_classification_rows() {
        val units = listOf(0L to "Hel", 400L to "lo\n", 1_200L to "World")
        val synced = LyricAssembly.classify(c(LyricCarrier.ID3_SYLT, "Hello\nWorld", units)) as Lyrics.Synced
        assertEquals(listOf(LyricLine(0L, "Hello"), LyricLine(1_200L, "World")), synced.lines)
        assertEquals(0L, synced.offsetMs)

        val oneInstant = LyricAssembly.classify(c(LyricCarrier.ID3_SYLT, "a\nb", listOf(500L to "a\n", 500L to "b")))
        assertTrue(oneInstant is Lyrics.Unsynced)

        val formatOne = LyricAssembly.classify(c(LyricCarrier.ID3_SYLT, "frame times\nnot ms"))
        assertEquals(listOf("frame times", "not ms"), formatOne!!.lines.map { it.text })
        assertTrue(formatOne is Lyrics.Unsynced)

        assertNull(LyricAssembly.classify(c(LyricCarrier.ID3_SYLT, "", listOf(0L to "\n", 1L to " "))))

        val literal = LyricAssembly.classify(
            c(LyricCarrier.ID3_SYLT, "[00:01.00]x", listOf(0L to "[00:01.00]x\n", 5L to "y")),
        )!!
        assertEquals(listOf("[00:01.00]x", "y"), literal.lines.map { it.text })
    }
}
