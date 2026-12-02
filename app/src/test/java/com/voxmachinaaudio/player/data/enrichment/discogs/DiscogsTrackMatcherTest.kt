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

package com.voxmachinaaudio.player.data.enrichment.discogs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [DiscogsTrackMatcher] — Rite of the Concordant Ledger, Gate 2 (Regent
 * Ruling "A. TRACK-LEVEL matcher + fields"), the FIDELITY GUARDRAIL's own
 * enforcement point: "write track#/disc#/title/artist ONLY on a confident
 * match... low-confidence -> leave empty." `memory/proposed/
 * campaign_rite_of_the_concordant_ledger.md` §6 G2.
 */
class DiscogsTrackMatcherTest {

    private val tracklist = listOf(
        DiscogsTrackEntry(position = "1", title = "Intro", artists = listOf("Boards Of Canada")),
        DiscogsTrackEntry(position = "2", title = "Music Is Math", artists = listOf("Boards Of Canada")),
        DiscogsTrackEntry(position = "3", title = "Beware The Friendly Stranger", artists = emptyList()),
    )

    @Test
    fun `exact title match resolves confidently, independent of track number`() {
        val matched = DiscogsTrackMatcher.match(
            songTitle = "Music Is Math",
            songExistingTrackNumber = null,
            songExistingDiscNumber = null,
            tracklist = tracklist,
        )
        assertEquals(DiscogsTrackMatcher.MatchBasis.TITLE_EXACT, matched?.basis)
        assertEquals("Music Is Math", matched?.entry?.title)
        assertEquals(2, matched?.parsedPosition?.trackNumber)
    }

    @Test
    fun `title match is case and punctuation insensitive via shared normalize`() {
        val matched = DiscogsTrackMatcher.match(
            songTitle = "music is math!!",
            songExistingTrackNumber = null,
            songExistingDiscNumber = null,
            tracklist = tracklist,
        )
        assertEquals("Music Is Math", matched?.entry?.title)
    }

    @Test
    fun `unambiguous position match resolves confidently when title does not match`() {
        val matched = DiscogsTrackMatcher.match(
            songTitle = "Some Other Title Entirely",
            songExistingTrackNumber = 3,
            songExistingDiscNumber = null,
            tracklist = tracklist,
        )
        assertEquals(DiscogsTrackMatcher.MatchBasis.POSITION_UNAMBIGUOUS, matched?.basis)
        assertEquals("Beware The Friendly Stranger", matched?.entry?.title)
    }

    @Test
    fun `position match requires disc agreement when the song's own disc number is known`() {
        val multiDisc = listOf(
            DiscogsTrackEntry(position = "1-3", title = "Disc One Track Three", artists = emptyList()),
            DiscogsTrackEntry(position = "2-3", title = "Disc Two Track Three", artists = emptyList()),
        )
        val matched = DiscogsTrackMatcher.match(
            songTitle = "Unrelated",
            songExistingTrackNumber = 3,
            songExistingDiscNumber = 2,
            tracklist = multiDisc,
        )
        assertEquals("Disc Two Track Three", matched?.entry?.title)
    }

    @Test
    fun `duplicate title across the tracklist is ambiguous — refused, no confident match`() {
        val duplicateTitles = listOf(
            DiscogsTrackEntry(position = "1", title = "Intro", artists = emptyList()),
            DiscogsTrackEntry(position = "9", title = "Intro", artists = emptyList()),
        )
        val matched = DiscogsTrackMatcher.match(
            songTitle = "Intro",
            songExistingTrackNumber = null,
            songExistingDiscNumber = null,
            tracklist = duplicateTitles,
        )
        assertNull("two rows share the same normalized title — ambiguous, must refuse rather than guess", matched)
    }

    @Test
    fun `no title match and no known track number yields no confident match`() {
        val matched = DiscogsTrackMatcher.match(
            songTitle = "Totally Unrelated Title",
            songExistingTrackNumber = null,
            songExistingDiscNumber = null,
            tracklist = tracklist,
        )
        assertNull(matched)
    }

    @Test
    fun `unparseable position never contributes a position-based match`() {
        val subtrackOnly = listOf(
            DiscogsTrackEntry(position = "3.1", title = "Some Subtrack", artists = emptyList()),
        )
        val matched = DiscogsTrackMatcher.match(
            songTitle = "Unrelated",
            songExistingTrackNumber = 3,
            songExistingDiscNumber = null,
            tracklist = subtrackOnly,
        )
        assertNull("a subtrack position (3.1) must never satisfy a track-number-3 position match", matched)
    }

    @Test
    fun `title-exact and position signals disagreeing on DIFFERENT rows is ambiguous — refused`() {
        val conflicting = listOf(
            DiscogsTrackEntry(position = "1", title = "My Song Title", artists = emptyList()),
            DiscogsTrackEntry(position = "5", title = "A Different Track", artists = emptyList()),
        )
        val matched = DiscogsTrackMatcher.match(
            songTitle = "My Song Title",
            songExistingTrackNumber = 5,
            songExistingDiscNumber = null,
            tracklist = conflicting,
        )
        assertNull(
            "title-exact points at row 1, position-unambiguous points at row 5 — disagreement, must refuse",
            matched,
        )
    }

    @Test
    fun `empty tracklist yields no match`() {
        assertNull(DiscogsTrackMatcher.match("Anything", 1, null, emptyList()))
    }
}
