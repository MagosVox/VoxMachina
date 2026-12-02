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

package com.voxmachinaaudio.player.data.identity

import com.voxmachinaaudio.player.data.db.WitnessTier
import com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver.Candidate
import com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver.LiveEvidence
import com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver.MatchResult
import com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver.MatchTier
import com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver.ShadowTuple
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit-torture for [NetworkTrackWitnessResolver] — Rite of the Abiding Name,
 * Gate B ("The Three Witnesses"). Pure/Room-free per the resolver's own class
 * KDoc (AN-9) — every case below is hand-built candidate data, no database.
 */
class NetworkTrackWitnessResolverTest {

    private val tuple = ShadowTuple(
        artist = "Boards of Canada",
        album = "Geogaddi",
        title = "Gyroscope",
        trackNumber = 5,
        durationSec = 300,
    )

    // ---- tier cascade ----

    @Test
    fun `tier 1 -- single MBID match with corroborating tuple resolves at MBID tier`() {
        val live = LiveEvidence(mbid = "mbid-1", shadow = tuple, locatorBasename = "05 gyroscope.flac")
        val candidates = listOf(Candidate(rowId = 1L, mbid = "mbid-1", shadow = tuple, locatorBasename = null))
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals(MatchResult.Matched(1L, MatchTier.MBID), result)
    }

    @Test
    fun `tier 2 -- no MBID evidence falls to shadow-tuple match`() {
        val live = LiveEvidence(mbid = null, shadow = tuple, locatorBasename = null)
        val candidates = listOf(Candidate(rowId = 2L, mbid = null, shadow = tuple, locatorBasename = null))
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals(MatchResult.Matched(2L, MatchTier.SHADOW_TUPLE), result)
    }

    @Test
    fun `tier 3 -- locator match against an all-null-tuple candidate cannot corroborate, drops`() {
        val bareTuple = ShadowTuple(artist = "Artist", album = null, title = "Title", trackNumber = null, durationSec = 200)
        val live = LiveEvidence(mbid = null, shadow = bareTuple, locatorBasename = "track.flac")
        val candidates = listOf(
            Candidate(rowId = 3L, mbid = null, shadow = ShadowTuple(null, null, null, null, null), locatorBasename = "track.flac"),
        )
        // Candidate's own tuple is all-null so it can't corroborate at tier 2's
        // shadowEquals (guarded), but the LIVE side's own non-null fields still
        // gate AN-8 at tier 3 against the candidate's (all-null) tuple -- this
        // must therefore drop, not match: a candidate with NO metadata at all
        // cannot corroborate a live observation that has some.
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals(MatchResult.Dropped, result)
    }

    @Test
    fun `tier 3 -- locator match WITH corroborating tuple resolves at LOCATOR tier`() {
        val live = LiveEvidence(mbid = null, shadow = tuple, locatorBasename = "05 gyroscope.flac")
        val candidates = listOf(
            Candidate(rowId = 4L, mbid = null, shadow = tuple.copy(album = null, trackNumber = null), locatorBasename = "05 gyroscope.flac"),
        )
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals(MatchResult.Matched(4L, MatchTier.LOCATOR), result)
    }

    // ---- ambiguity-drop (AN-2), never falls back to a looser tier ----

    @Test
    fun `MBID ambiguity drops -- does NOT fall back to shadow-tuple tier even if it would resolve`() {
        val live = LiveEvidence(mbid = "mbid-dup", shadow = tuple, locatorBasename = null)
        val candidates = listOf(
            Candidate(rowId = 5L, mbid = "mbid-dup", shadow = tuple, locatorBasename = null),
            Candidate(rowId = 6L, mbid = "mbid-dup", shadow = ShadowTuple(null, null, null, null, null), locatorBasename = null),
        )
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals(MatchResult.Dropped, result)
    }

    @Test
    fun `shadow-tuple ambiguity drops`() {
        val live = LiveEvidence(mbid = null, shadow = tuple, locatorBasename = null)
        val candidates = listOf(
            Candidate(rowId = 7L, mbid = null, shadow = tuple, locatorBasename = null),
            Candidate(rowId = 8L, mbid = null, shadow = tuple, locatorBasename = "other.flac"),
        )
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals(MatchResult.Dropped, result)
    }

    @Test
    fun `locator ambiguity drops`() {
        val live = LiveEvidence(mbid = null, shadow = tuple, locatorBasename = "shared.flac")
        val candidates = listOf(
            Candidate(rowId = 9L, mbid = null, shadow = tuple.copy(album = "Different Album"), locatorBasename = "shared.flac"),
            Candidate(rowId = 10L, mbid = null, shadow = tuple.copy(trackNumber = 99), locatorBasename = "shared.flac"),
        )
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals(MatchResult.Dropped, result)
    }

    // ---- AN-8 lone-divergent-candidate (silent substitution) ----

    @Test
    fun `AN-8 -- lone same-MBID candidate with DIVERGENT tuple is dropped, not matched`() {
        val live = LiveEvidence(mbid = "mbid-1", shadow = tuple, locatorBasename = null)
        val divergent = tuple.copy(artist = "A Completely Different Artist", title = "A Different Title")
        val candidates = listOf(Candidate(rowId = 11L, mbid = "mbid-1", shadow = divergent, locatorBasename = null))
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals(MatchResult.Dropped, result)
    }

    @Test
    fun `AN-8 -- lone same-locator candidate with DIVERGENT tuple is dropped, not matched`() {
        val live = LiveEvidence(mbid = null, shadow = tuple, locatorBasename = "reused-name.flac")
        val divergent = tuple.copy(artist = "Someone Else", title = "Something Else", durationSec = 999)
        val candidates = listOf(Candidate(rowId = 12L, mbid = null, shadow = divergent, locatorBasename = "reused-name.flac"))
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals(MatchResult.Dropped, result)
    }

    @Test
    fun `AN-8 -- live evidence with no metadata at all cannot corroborate, even a genuinely same MBID drops`() {
        val live = LiveEvidence(mbid = "mbid-1", shadow = ShadowTuple(null, null, null, null, null), locatorBasename = null)
        val candidates = listOf(Candidate(rowId = 13L, mbid = "mbid-1", shadow = tuple, locatorBasename = null))
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals(MatchResult.Dropped, result)
    }

    // ---- mutual healing / tier promotion (AN-4) ----

    @Test
    fun `tierFor -- MBID present always yields MBID_ANCHORED regardless of tuple completeness`() {
        assertEquals(
            WitnessTier.MBID_ANCHORED,
            NetworkTrackWitnessResolver.tierFor(mbid = "mbid-1", shadow = ShadowTuple(null, null, null, null, null)),
        )
    }

    @Test
    fun `tierFor -- no MBID, complete tuple (artist+title+duration) yields SERVER_METADATA`() {
        assertEquals(WitnessTier.SERVER_METADATA, NetworkTrackWitnessResolver.tierFor(mbid = null, shadow = tuple))
    }

    @Test
    fun `tierFor -- no MBID, incomplete tuple yields LOCATOR_ONLY`() {
        val incomplete = ShadowTuple(artist = "Artist", album = null, title = null, trackNumber = null, durationSec = null)
        assertEquals(WitnessTier.LOCATOR_ONLY, NetworkTrackWitnessResolver.tierFor(mbid = null, shadow = incomplete))
    }

    @Test
    fun `healedTier -- promotes LOCATOR_ONLY to MBID_ANCHORED on freshly-witnessed MBID evidence`() {
        assertEquals(
            WitnessTier.MBID_ANCHORED,
            NetworkTrackWitnessResolver.healedTier(existing = WitnessTier.LOCATOR_ONLY, freshlyImplied = WitnessTier.MBID_ANCHORED),
        )
    }

    @Test
    fun `healedTier -- NEVER demotes an existing MBID_ANCHORED row to a weaker freshly-implied tier`() {
        assertEquals(
            WitnessTier.MBID_ANCHORED,
            NetworkTrackWitnessResolver.healedTier(existing = WitnessTier.MBID_ANCHORED, freshlyImplied = WitnessTier.LOCATOR_ONLY),
        )
    }

    @Test
    fun `healedTier -- unchanged tier stays unchanged when freshly-implied evidence matches`() {
        assertEquals(
            WitnessTier.SERVER_METADATA,
            NetworkTrackWitnessResolver.healedTier(existing = WitnessTier.SERVER_METADATA, freshlyImplied = WitnessTier.SERVER_METADATA),
        )
    }

    // ---- null-discriminator guard (vacuous all-null agreement never matches) ----

    @Test
    fun `two all-null-tuple candidates never vacuously match each other at shadow-tuple tier`() {
        val emptyTuple = ShadowTuple(null, null, null, null, null)
        val live = LiveEvidence(mbid = null, shadow = emptyTuple, locatorBasename = null)
        val candidates = listOf(Candidate(rowId = 14L, mbid = null, shadow = emptyTuple, locatorBasename = null))
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals(MatchResult.Dropped, result)
    }

    @Test
    fun `zero candidates at every tier drops honestly`() {
        val live = LiveEvidence(mbid = "mbid-none", shadow = tuple, locatorBasename = "nowhere.flac")
        val result = NetworkTrackWitnessResolver.resolve(live, emptyList())
        assertEquals(MatchResult.Dropped, result)
    }

    // ---- W-C6 -- corroboration widening (Gate C Veritas, Noosphericus P1-2) ----

    @Test
    fun `W-C6 -- MBID tier -- a near-duplicate candidate differing only in ALBUM fails corroboration, drops`() {
        // Same MBID, same artist/title/duration -- pre-W-C6 this alone
        // corroborated. A genuinely different recording (a remaster/duplicate
        // rip on a DIFFERENT album) sharing the same catalog MBID is exactly
        // the near-duplicate hole this cure closes.
        val live = LiveEvidence(mbid = "mbid-1", shadow = tuple, locatorBasename = null)
        val nearDuplicate = tuple.copy(album = "Geogaddi (Remaster)")
        val candidates = listOf(Candidate(rowId = 15L, mbid = "mbid-1", shadow = nearDuplicate, locatorBasename = null))
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals("a same-MBID near-duplicate on a DIFFERENT album must never corroborate", MatchResult.Dropped, result)
    }

    @Test
    fun `W-C6 -- MBID tier -- a near-duplicate candidate differing only in TRACK NUMBER fails corroboration, drops`() {
        val live = LiveEvidence(mbid = "mbid-1", shadow = tuple, locatorBasename = null)
        val nearDuplicate = tuple.copy(trackNumber = 12)
        val candidates = listOf(Candidate(rowId = 16L, mbid = "mbid-1", shadow = nearDuplicate, locatorBasename = null))
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals(MatchResult.Dropped, result)
    }

    @Test
    fun `W-C6 -- locator tier -- a reused-basename candidate differing only in ALBUM fails corroboration, drops`() {
        val live = LiveEvidence(mbid = null, shadow = tuple, locatorBasename = "05 gyroscope.flac")
        val nearDuplicate = tuple.copy(album = "A Different Compilation")
        val candidates = listOf(Candidate(rowId = 17L, mbid = null, shadow = nearDuplicate, locatorBasename = "05 gyroscope.flac"))
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals(MatchResult.Dropped, result)
    }

    @Test
    fun `W-C6 -- absence on either side of album trackNumber stays non-blocking -- corroboration still succeeds`() {
        // The widening must never cost a false-negative when the evidence is
        // simply ABSENT (a directory that never populates album/trackNumber)
        // -- only a genuine present-on-both-sides DISAGREEMENT fails.
        val liveNoAlbum = tuple.copy(album = null, trackNumber = null)
        val live = LiveEvidence(mbid = "mbid-1", shadow = liveNoAlbum, locatorBasename = null)
        val candidates = listOf(Candidate(rowId = 18L, mbid = "mbid-1", shadow = tuple, locatorBasename = null))
        val result = NetworkTrackWitnessResolver.resolve(live, candidates)
        assertEquals(MatchResult.Matched(18L, MatchTier.MBID), result)
    }
}
