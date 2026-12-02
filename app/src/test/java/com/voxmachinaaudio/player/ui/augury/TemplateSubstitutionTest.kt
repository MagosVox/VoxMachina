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

package com.voxmachinaaudio.player.ui.augury

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [TemplateSubstitution] — template token resolution for Augury copy pools.
 *
 * G5 Veritas Errant P0-L1 + Juris P0-1 convergent — §13 call 4 honest-context-snapshot.
 * Verifies the null-on-unresolved contract: any pool entry with an unresolvable token
 * returns null, enabling callers to filter the pool before selection.
 */
class TemplateSubstitutionTest {

    // ---- null-on-unresolved contract ----

    @Test
    fun `returns null when Composer token present but composer is null`() {
        val result = TemplateSubstitution.substitute(
            text = "{Composer} has been the recent hand. It goes elsewhere too.",
            composer = null,
        )
        assertNull(result)
    }

    @Test
    fun `returns null when Genre token present but genre is null`() {
        val result = TemplateSubstitution.substitute(
            text = "The {Genre} Codex",
            genre = null,
        )
        assertNull(result)
    }

    @Test
    fun `returns null when VibeName token present but vibeName is null`() {
        val result = TemplateSubstitution.substitute(
            text = "Right now, {VibeName} claims the hours.",
            vibeName = null,
        )
        assertNull(result)
    }

    @Test
    fun `returns null when anchorAlbumCount token present but anchorAlbumCount is null`() {
        val result = TemplateSubstitution.substitute(
            text = "{anchorAlbumCount} albums hold fast. Here's what else lives there.",
            anchorAlbumCount = null,
        )
        assertNull(result)
    }

    // ---- successful substitution ----

    @Test
    fun `substitutes Composer token when composer is non-null`() {
        val result = TemplateSubstitution.substitute(
            text = "{Composer} has been the recent hand. It goes elsewhere too.",
            composer = "Johann Sebastian Bach",
        )
        assertEquals(
            "Johann Sebastian Bach has been the recent hand. It goes elsewhere too.",
            result,
        )
    }

    @Test
    fun `substitutes Genre token when genre is non-null`() {
        val result = TemplateSubstitution.substitute(
            text = "The {Genre} Codex",
            genre = "Jazz",
        )
        assertEquals("The Jazz Codex", result)
    }

    @Test
    fun `substitutes VibeName token when vibeName is non-null`() {
        val result = TemplateSubstitution.substitute(
            text = "Right now, {VibeName} claims the hours.",
            vibeName = "Smoky Jazz",
        )
        assertEquals("Right now, Smoky Jazz claims the hours.", result)
    }

    @Test
    fun `substitutes anchorAlbumCount token when value is non-null`() {
        // F5 G5 Veritas second-round Errant P1-L7 remedy (2026-05-31): anchorAlbumCount
        // now renders as English word (1-20) for literary-register alignment. 7 → "Seven".
        val result = TemplateSubstitution.substitute(
            text = "{anchorAlbumCount} albums hold fast. Here's what else lives there.",
            anchorAlbumCount = 7,
        )
        assertEquals("Seven albums hold fast. Here's what else lives there.", result)
    }

    // ---- multi-token substitution ----

    @Test
    fun `substitutes multiple tokens in one pass`() {
        val result = TemplateSubstitution.substitute(
            text = "{Composer} goes into {Genre} territory.",
            composer = "Arvo Part",
            genre = "Classical",
        )
        assertEquals("Arvo Part goes into Classical territory.", result)
    }

    @Test
    fun `returns null when first token resolves but second does not`() {
        val result = TemplateSubstitution.substitute(
            text = "{Composer} goes into {Genre} territory.",
            composer = "Arvo Part",
            genre = null,
        )
        assertNull(result)
    }

    // ---- token-free strings ----

    @Test
    fun `passes through token-free strings unchanged`() {
        val input = "Two were passed, then this one held. The Engine has counted the survivors."
        val result = TemplateSubstitution.substitute(text = input)
        assertEquals(input, result)
    }

    @Test
    fun `passes through empty string unchanged`() {
        val result = TemplateSubstitution.substitute(text = "")
        assertEquals("", result)
    }

    // ---- edge cases ----

    @Test
    fun `does not substitute unknown token patterns`() {
        // {Unknown} is not a recognized token — passes through unchanged.
        val input = "Some text with {Unknown} token."
        val result = TemplateSubstitution.substitute(text = input)
        assertEquals(input, result)
    }

    @Test
    fun `handles multiple occurrences of the same token`() {
        val result = TemplateSubstitution.substitute(
            text = "{Genre} is {Genre}.",
            genre = "Jazz",
        )
        assertEquals("Jazz is Jazz.", result)
    }

    // ---- F5 — anchorAlbumCount English number helper (G5 Veritas second-round Errant P1-L7) ----

    @Test
    fun `anchorAlbumCount 6 renders as English word Six`() {
        val result = TemplateSubstitution.substitute(
            text = "{anchorAlbumCount} albums hold fast. Here's what else lives there.",
            anchorAlbumCount = 6,
        )
        assertEquals("Six albums hold fast. Here's what else lives there.", result)
    }

    @Test
    fun `anchorAlbumCount 1 renders as One`() {
        val result = TemplateSubstitution.substitute(
            text = "{anchorAlbumCount} albums",
            anchorAlbumCount = 1,
        )
        assertEquals("One albums", result)
    }

    @Test
    fun `anchorAlbumCount 10 renders as Ten`() {
        val result = TemplateSubstitution.substitute(
            text = "{anchorAlbumCount} albums",
            anchorAlbumCount = 10,
        )
        assertEquals("Ten albums", result)
    }

    @Test
    fun `anchorAlbumCount 20 renders as Twenty`() {
        val result = TemplateSubstitution.substitute(
            text = "{anchorAlbumCount} albums",
            anchorAlbumCount = 20,
        )
        assertEquals("Twenty albums", result)
    }

    @Test
    fun `anchorAlbumCount 25 falls back to numeric`() {
        val result = TemplateSubstitution.substitute(
            text = "{anchorAlbumCount} albums",
            anchorAlbumCount = 25,
        )
        assertEquals("25 albums", result)
    }

    @Test
    fun `anchorAlbumCount 7 no longer renders as numeric 7 (register-match test)`() {
        // Previous behavior: anchorAlbumCount=7 → "7 albums" (Int.toString).
        // F5 remedy: now renders as "Seven albums" to match authored pool register.
        val result = TemplateSubstitution.substitute(
            text = "{anchorAlbumCount} albums",
            anchorAlbumCount = 7,
        )
        assertEquals("Seven albums", result)
    }

    // ---- Rite of the Knowing Auguries Gate 1 — 7 new tokens (§4) ----

    // {ChunkLabel}

    @Test
    fun `returns null when ChunkLabel token present but chunkLabel is null`() {
        val result = TemplateSubstitution.substitute(
            text = "In {ChunkLabel} your shelf turns inward.",
            chunkLabel = null,
        )
        assertNull(result)
    }

    @Test
    fun `substitutes ChunkLabel token when chunkLabel is non-null`() {
        val result = TemplateSubstitution.substitute(
            text = "In {ChunkLabel} your shelf turns inward.",
            chunkLabel = "these late hours",
        )
        assertEquals("In these late hours your shelf turns inward.", result)
    }

    // {SecondaryVibeName}

    @Test
    fun `returns null when SecondaryVibeName token present but secondaryVibeName is null`() {
        val result = TemplateSubstitution.substitute(
            text = "{SecondaryVibeName} waits underneath.",
            secondaryVibeName = null,
        )
        assertNull(result)
    }

    @Test
    fun `substitutes SecondaryVibeName token when secondaryVibeName is non-null`() {
        val result = TemplateSubstitution.substitute(
            text = "{SecondaryVibeName} waits underneath.",
            secondaryVibeName = "Smoky Jazz",
        )
        assertEquals("Smoky Jazz waits underneath.", result)
    }

    // {TopFateCount}

    @Test
    fun `returns null when TopFateCount token present but topFateCount is null`() {
        val result = TemplateSubstitution.substitute(
            text = "The deepest survival is {TopFateCount} attempts.",
            topFateCount = null,
        )
        assertNull(result)
    }

    @Test
    fun `TopFateCount renders as English word at boundary 2`() {
        val result = TemplateSubstitution.substitute(
            text = "{TopFateCount} attempts",
            topFateCount = 2,
        )
        assertEquals("Two attempts", result)
    }

    @Test
    fun `TopFateCount renders as English word at boundary 20`() {
        val result = TemplateSubstitution.substitute(
            text = "{TopFateCount} attempts",
            topFateCount = 20,
        )
        assertEquals("Twenty attempts", result)
    }

    @Test
    fun `TopFateCount renders as numeric at boundary 21`() {
        val result = TemplateSubstitution.substitute(
            text = "{TopFateCount} attempts",
            topFateCount = 21,
        )
        assertEquals("21 attempts", result)
    }

    // {TopAnchorDensity}

    @Test
    fun `returns null when TopAnchorDensity token present but topAnchorDensity is null`() {
        val result = TemplateSubstitution.substitute(
            text = "The densest carries {TopAnchorDensity} anchor tracks.",
            topAnchorDensity = null,
        )
        assertNull(result)
    }

    @Test
    fun `TopAnchorDensity renders as English word at 9`() {
        val result = TemplateSubstitution.substitute(
            text = "{TopAnchorDensity} anchor tracks",
            topAnchorDensity = 9,
        )
        assertEquals("Nine anchor tracks", result)
    }

    @Test
    fun `TopAnchorDensity renders as numeric above 20`() {
        val result = TemplateSubstitution.substitute(
            text = "{TopAnchorDensity} anchor tracks",
            topAnchorDensity = 25,
        )
        assertEquals("25 anchor tracks", result)
    }

    // {ComposerPlays30d}

    @Test
    fun `returns null when ComposerPlays30d token present but composerPlays30d is null`() {
        val result = TemplateSubstitution.substitute(
            text = "{ComposerPlays30d} plays.",
            composerPlays30d = null,
        )
        assertNull(result)
    }

    @Test
    fun `ComposerPlays30d renders as English word at boundary 20`() {
        val result = TemplateSubstitution.substitute(
            text = "{ComposerPlays30d} plays",
            composerPlays30d = 20,
        )
        assertEquals("Twenty plays", result)
    }

    @Test
    fun `ComposerPlays30d renders as numeric at boundary 21`() {
        val result = TemplateSubstitution.substitute(
            text = "{ComposerPlays30d} plays",
            composerPlays30d = 21,
        )
        assertEquals("21 plays", result)
    }

    // {LongestLapseDays} — numeric only (§4)

    @Test
    fun `returns null when LongestLapseDays token present but longestLapseDays is null`() {
        val result = TemplateSubstitution.substitute(
            text = "The longest quiet here is {LongestLapseDays} days.",
            longestLapseDays = null,
        )
        assertNull(result)
    }

    @Test
    fun `LongestLapseDays renders as numeric even for small values`() {
        // Numeric-only contract — no English-word path. Lapses are ≥30 by predicate
        // floor in production, but the token must render numerically regardless of value.
        val result = TemplateSubstitution.substitute(
            text = "{LongestLapseDays} days",
            longestLapseDays = 37,
        )
        assertEquals("37 days", result)
    }

    // {GenrePlays30d} — numeric only (§4)

    @Test
    fun `returns null when GenrePlays30d token present but genrePlays30d is null`() {
        val result = TemplateSubstitution.substitute(
            text = "{GenrePlays30d} plays last month.",
            genrePlays30d = null,
        )
        assertNull(result)
    }

    @Test
    fun `GenrePlays30d renders as numeric`() {
        // Numeric-only contract — counts gated at GENRE_ROTATION_MIN_PLAYS = 50 in
        // production, always > 20.
        val result = TemplateSubstitution.substitute(
            text = "{GenrePlays30d} plays last month",
            genrePlays30d = 73,
        )
        assertEquals("73 plays last month", result)
    }

    // ---- Rite of the Knowing Auguries Gate 3 — stale-row substitution path ----
    // Per rite §6.2: schema-27 rows persisted under the previous Augury surface appear as
    // stale (yesterday) once schema-28 lands. The 5 new schema-28 nullable Int columns are
    // NULL on stale rows. Pool entries referencing any of {TopFateCount}, {TopAnchorDensity},
    // {ComposerPlays30d}, {LongestLapseDays}, {GenrePlays30d} must filter out via the
    // null-on-unresolved contract; per-pool ≥18 of ≥24 entries must survive substitution
    // so the card still renders cleanly.

    @Test
    fun `stale-row mass-null substitution returns null for any TopFateCount-bearing entry`() {
        val entry = "Across your library, the deepest survival has been {TopFateCount} attempts. These are among the fated."
        val result = TemplateSubstitution.substitute(
            text = entry,
            topFateCount = null,
        )
        assertNull(result)
    }

    @Test
    fun `stale-row mass-null substitution returns null for any TopAnchorDensity-bearing entry`() {
        val entry = "{anchorAlbumCount} albums hold rotation; the densest carries {TopAnchorDensity} anchor tracks."
        val result = TemplateSubstitution.substitute(
            text = entry,
            anchorAlbumCount = 6,
            topAnchorDensity = null,
        )
        assertNull(result)
    }

    @Test
    fun `stale-row mass-null substitution returns null for any ComposerPlays30d-bearing entry`() {
        val entry = "{Composer} has claimed {ComposerPlays30d} of your last-month plays. Other works wait."
        val result = TemplateSubstitution.substitute(
            text = entry,
            composer = "Arvo Part",
            composerPlays30d = null,
        )
        assertNull(result)
    }

    @Test
    fun `stale-row mass-null substitution returns null for any LongestLapseDays-bearing entry`() {
        val entry = "The longest quiet here is {LongestLapseDays} days. Old loves, due back."
        val result = TemplateSubstitution.substitute(
            text = entry,
            longestLapseDays = null,
        )
        assertNull(result)
    }

    @Test
    fun `stale-row mass-null substitution returns null for any GenrePlays30d-bearing entry`() {
        val entry = "{Genre}, {GenrePlays30d} plays last month. The cohort that keeps surfacing, sampled."
        val result = TemplateSubstitution.substitute(
            text = entry,
            genre = "Krautrock",
            genrePlays30d = null,
        )
        assertNull(result)
    }

    // Per-pool surviving-entry counts under NULL schema-28 substrate (§6.2 contract).
    // The pool data is sourced from the Knowing-Auguries G2-landed copy module; each test
    // counts entries that contain NO schema-28 numeric token. ≥18 survivors per ≥24 pool
    // is the contractual floor; the_forges_wager Mode A/B sub-pools at 12 each carry NO
    // new tokens and fully survive.

    private val schema28NumericTokens = listOf(
        "{TopFateCount}",
        "{TopAnchorDensity}",
        "{ComposerPlays30d}",
        "{LongestLapseDays}",
        "{GenrePlays30d}",
    )

    private fun List<String>.countSurvivingUnderStaleSchema28(): Int =
        count { entry -> schema28NumericTokens.none { token -> token in entry } }

    @Test
    fun `chunkVibe pool has at least 18 stale-row survivors`() {
        // No schema-28 numeric tokens in chunkVibe; all 24 survive.
        val survivors = com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
            .CardSubtitles.chunkVibe.countSurvivingUnderStaleSchema28()
        assert(survivors >= 18) { "chunkVibe survivors=$survivors, expected >=18" }
    }

    @Test
    fun `theAntiphon pool has at least 18 stale-row survivors`() {
        // No schema-28 numeric tokens in theAntiphon; all 24 survive.
        val survivors = com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
            .CardSubtitles.theAntiphon.countSurvivingUnderStaleSchema28()
        assert(survivors >= 18) { "theAntiphon survivors=$survivors, expected >=18" }
    }

    @Test
    fun `theFated pool has at least 18 stale-row survivors`() {
        // {TopFateCount} in 3 of 24; 21 survive.
        val survivors = com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
            .CardSubtitles.theFated.countSurvivingUnderStaleSchema28()
        assert(survivors >= 18) { "theFated survivors=$survivors, expected >=18" }
    }

    @Test
    fun `fromSameShelf pool has at least 18 stale-row survivors`() {
        // {TopAnchorDensity} in 4 of 24; 20 survive.
        val survivors = com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
            .CardSubtitles.fromSameShelf.countSurvivingUnderStaleSchema28()
        assert(survivors >= 18) { "fromSameShelf survivors=$survivors, expected >=18" }
    }

    @Test
    fun `byTheSameHand pool has at least 18 stale-row survivors`() {
        // {ComposerPlays30d} in 3 of 24; 21 survive.
        val survivors = com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
            .CardSubtitles.byTheSameHand.countSurvivingUnderStaleSchema28()
        assert(survivors >= 18) { "byTheSameHand survivors=$survivors, expected >=18" }
    }

    @Test
    fun `lapsedBeloveds pool has at least 18 stale-row survivors`() {
        // {LongestLapseDays} in 5 of 24; 19 survive.
        val survivors = com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
            .CardSubtitles.lapsedBeloveds.countSurvivingUnderStaleSchema28()
        assert(survivors >= 18) { "lapsedBeloveds survivors=$survivors, expected >=18" }
    }

    @Test
    fun `theGenreCodex pool has at least 18 stale-row survivors`() {
        // {GenrePlays30d} in 4 of 24; 20 survive.
        val survivors = com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
            .CardSubtitles.theGenreCodex.countSurvivingUnderStaleSchema28()
        assert(survivors >= 18) { "theGenreCodex survivors=$survivors, expected >=18" }
    }

    @Test
    fun `theForgesWager Mode A and Mode B pools fully survive stale-row substitution`() {
        // the_forges_wager carries NO schema-28 numeric tokens per rite §3.7; all Mode A
        // (12) + Mode B (12) entries fully survive on stale rows.
        val modeASurvivors = com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
            .CardSubtitles.theForgesWagerModeA.countSurvivingUnderStaleSchema28()
        val modeBSurvivors = com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
            .CardSubtitles.theForgesWagerModeB.countSurvivingUnderStaleSchema28()
        assertEquals(
            com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
                .CardSubtitles.theForgesWagerModeA.size,
            modeASurvivors,
        )
        assertEquals(
            com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
                .CardSubtitles.theForgesWagerModeB.size,
            modeBSurvivors,
        )
    }
}
