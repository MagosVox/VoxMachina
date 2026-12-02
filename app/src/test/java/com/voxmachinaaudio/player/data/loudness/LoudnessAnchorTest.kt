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

package com.voxmachinaaudio.player.data.loudness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure resolver tests for [LoudnessAnchor.resolve] — Rite of the Unbidden
 * Level, Gate 1. `memory/proposed/campaign_rite_of_the_unbidden_level.md`
 * §13 G1 anchor cascade, §16 churn-matrix cells at G1:
 *
 *  - strict-match hit
 *  - fileSize-only delta → tier-2 accept (+ reverifyPending signaled via
 *    [LoudnessAnchor.MatchTier.METADATA_RETAG])
 *  - title/artist retag (fingerprint changes) → orphan (no match)
 *  - duplicate anchors (two identical rips) → drop both
 *  - G1 Veritas [P1] fixup (Logis): all-null-discriminator false-STRICT-match
 *    regression guard, plus the lossy-cohort (mp3-shaped, null bitDepth)
 *    positive-match preservation this fixup must not break
 *
 * No Room dependency — [LoudnessAnchor] is a pure Kotlin object.
 */
class LoudnessAnchorTest {

    private fun stamp(
        fingerprint: String = "a song|an artist|180000",
        bitDepth: Int? = 16,
        sampleRate: Int? = 44100,
        mimeType: String? = "audio/flac",
        fileSize: Long? = 40_000_000L,
    ) = LoudnessAnchor.Stamp(fingerprint, bitDepth, sampleRate, mimeType, fileSize)

    private fun candidate(songId: Long, stamp: LoudnessAnchor.Stamp) =
        LoudnessAnchor.Candidate(songId, stamp)

    // =========================================================================
    // Strict-match hit (tier 1 — all five columns equal)
    // =========================================================================

    @Test
    fun `strict 5-of-5 match resolves to the single candidate at STRICT tier`() {
        val live = stamp()
        val candidates = listOf(candidate(songId = 42L, stamp = live))

        val result = LoudnessAnchor.resolve(live, candidates)

        assertEquals(
            LoudnessAnchor.MatchResult.Matched(songId = 42L, tier = LoudnessAnchor.MatchTier.STRICT),
            result,
        )
    }

    @Test
    fun `strict match ignores an unrelated candidate with a different fileSize`() {
        val live = stamp(fileSize = 40_000_000L)
        val candidates = listOf(
            candidate(songId = 1L, stamp = live),
            candidate(songId = 2L, stamp = live.copy(fileSize = 99_000_000L)),
        )

        val result = LoudnessAnchor.resolve(live, candidates)

        // Exactly one STRICT match (songId 1); songId 2 only matches at tier 2,
        // but tier 1 already resolved uniquely so tier 2 is never consulted.
        assertEquals(
            LoudnessAnchor.MatchResult.Matched(songId = 1L, tier = LoudnessAnchor.MatchTier.STRICT),
            result,
        )
    }

    // =========================================================================
    // fileSize-only delta -> tier-2 accept (metadata-only retag)
    // =========================================================================

    @Test
    fun `fileSize-only delta resolves at METADATA_RETAG tier — same content, tag-block churn`() {
        val stored = stamp(fileSize = 40_000_000L)
        val live = stored.copy(fileSize = 40_012_345L) // retagged: container grew

        val result = LoudnessAnchor.resolve(live, listOf(candidate(songId = 7L, stamp = stored)))

        assertEquals(
            LoudnessAnchor.MatchResult.Matched(songId = 7L, tier = LoudnessAnchor.MatchTier.METADATA_RETAG),
            result,
        )
    }

    @Test
    fun `fileSize-only delta with an unrelated bitDepth mismatch does not tier-2 match`() {
        val stored = stamp(fileSize = 40_000_000L, bitDepth = 16)
        val live = stored.copy(fileSize = 40_012_345L, bitDepth = 24) // more than fileSize changed

        val result = LoudnessAnchor.resolve(live, listOf(candidate(songId = 7L, stamp = stored)))

        assertEquals(LoudnessAnchor.MatchResult.Dropped, result)
    }

    // =========================================================================
    // Title/artist retag (fingerprint changes) -> orphan, no match at either tier
    // =========================================================================

    @Test
    fun `fingerprint change orphans the row — no candidate at either tier`() {
        val stored = stamp(fingerprint = "old title|old artist|180000")
        val live = stamp(fingerprint = "new title|new artist|180000")

        val result = LoudnessAnchor.resolve(live, listOf(candidate(songId = 3L, stamp = stored)))

        assertEquals(LoudnessAnchor.MatchResult.Dropped, result)
    }

    @Test
    fun `no candidates at all resolves to Dropped, not a crash`() {
        val result = LoudnessAnchor.resolve(stamp(), emptyList())
        assertEquals(LoudnessAnchor.MatchResult.Dropped, result)
    }

    // =========================================================================
    // Duplicate anchors (two identical rips) -> drop both — never re-merge a split
    // =========================================================================

    @Test
    fun `two identical stored rows both strict-matching the live anchor drops — ambiguous`() {
        val live = stamp()
        val candidates = listOf(
            candidate(songId = 10L, stamp = live),
            candidate(songId = 11L, stamp = live), // byte-identical rip, different songId
        )

        val result = LoudnessAnchor.resolve(live, candidates)

        assertEquals(
            "Direction of failure is law: ambiguity must drop, never guess a winner",
            LoudnessAnchor.MatchResult.Dropped,
            result,
        )
    }

    @Test
    fun `ambiguous strict tier does not fall back to tier 2 as a tie-breaker`() {
        val live = stamp()
        val candidates = listOf(
            candidate(songId = 10L, stamp = live),
            candidate(songId = 11L, stamp = live),
        )

        val result = LoudnessAnchor.resolve(live, candidates)

        assertTrue(
            "A strict-tier ambiguity must drop outright, not admit a looser-tier resolution",
            result is LoudnessAnchor.MatchResult.Dropped,
        )
    }

    @Test
    fun `two candidates matching only at tier 2 (ambiguous retags) drops both`() {
        val live = stamp(fileSize = 40_000_000L)
        val candidates = listOf(
            candidate(songId = 20L, stamp = live.copy(fileSize = 39_000_000L)),
            candidate(songId = 21L, stamp = live.copy(fileSize = 41_000_000L)),
        )

        val result = LoudnessAnchor.resolve(live, candidates)

        assertEquals(LoudnessAnchor.MatchResult.Dropped, result)
    }

    // =========================================================================
    // Null-discriminator guard (G1 Veritas [P1] fixup, Logis)
    // =========================================================================

    @Test
    fun `Logis counterexample — two all-null-discriminator stamps sharing a fingerprint must Drop, never Matched`() {
        // Exact counterexample from the G1 Veritas [P1] finding: colliding
        // fingerprint, every discriminator null on both sides. Prior to the
        // fixup, Stamp == Stamp structural equality treated null==null as
        // agreement on all four columns, producing a false STRICT match — the
        // campaign's one forbidden outcome (a wrong gain assigned from a
        // fingerprint-only "match").
        val allNullStamp = LoudnessAnchor.Stamp(
            fingerprint = "colliding title|colliding artist|180000",
            bitDepth = null,
            sampleRate = null,
            mimeType = null,
            fileSize = null,
        )
        val storedCandidate = candidate(songId = 55L, stamp = allNullStamp)

        val result = LoudnessAnchor.resolve(allNullStamp, listOf(storedCandidate))

        assertEquals(
            "An all-null-discriminator anchor must never Match at any tier — " +
                "null==null agreement is vacuous, not a real match signal",
            LoudnessAnchor.MatchResult.Dropped,
            result,
        )
    }

    @Test
    fun `all-null-discriminator live stamp drops even against a fully-populated candidate`() {
        // The live side alone being all-null-discriminator must also refuse
        // to match — hasNonNullDiscriminatorAgreement requires equality on a
        // NON-null value on both sides, so a live null against a stored
        // non-null never counts as agreement either.
        val liveAllNull = LoudnessAnchor.Stamp(
            fingerprint = "song|artist|180000",
            bitDepth = null,
            sampleRate = null,
            mimeType = null,
            fileSize = null,
        )
        val storedPopulated = stamp(fingerprint = "song|artist|180000")

        val result = LoudnessAnchor.resolve(liveAllNull, listOf(candidate(songId = 56L, stamp = storedPopulated)))

        assertEquals(LoudnessAnchor.MatchResult.Dropped, result)
    }

    @Test
    fun `tier-1 requires fileSize non-null and equal — a null-vs-null fileSize never STRICT-matches`() {
        // Both sides otherwise fully agree (bitDepth/sampleRate/mimeType all
        // populated and equal) but fileSize is null on both sides. Tier 1
        // must refuse (fileSize's exclusion is what DEFINES tier 2 — a
        // "strict" tier tolerating null fileSize would be incoherent with
        // that definition) and tier 2 must accept instead (fileSize excluded
        // by definition there, and the other three DO have real agreement).
        val liveNullFileSize = stamp(fileSize = null)
        val storedNullFileSize = stamp(fileSize = null)

        val result = LoudnessAnchor.resolve(liveNullFileSize, listOf(candidate(songId = 57L, stamp = storedNullFileSize)))

        assertEquals(
            "fileSize null on both sides must fall through tier 1 to a tier-2 accept " +
                "(the other three discriminators genuinely agree) — never a tier-1 STRICT match",
            LoudnessAnchor.MatchResult.Matched(songId = 57L, tier = LoudnessAnchor.MatchTier.METADATA_RETAG),
            result,
        )
    }

    @Test
    fun `mp3-shaped stamp — null bitDepth, populated sampleRate and mimeType — still STRICT-matches (lossy-cohort preservation)`() {
        // CRITICAL cohort constraint: a lossy file (mp3, AAC, etc.) legitimately
        // carries a null bitDepth (no integer bit depth for a lossy codec).
        // The null-discriminator guard must not collaterally break this cohort —
        // ONE non-null-and-equal discriminator (sampleRate or mimeType here) is
        // sufficient; it never requires ALL three to be non-null.
        val mp3Stamp = LoudnessAnchor.Stamp(
            fingerprint = "mp3 song|mp3 artist|180000",
            bitDepth = null,
            sampleRate = 44100,
            mimeType = "audio/mpeg",
            fileSize = 5_500_000L,
        )

        val result = LoudnessAnchor.resolve(mp3Stamp, listOf(candidate(songId = 58L, stamp = mp3Stamp)))

        assertEquals(
            "A null bitDepth alone (lossy cohort) must not prevent a STRICT match when " +
                "sampleRate/mimeType/fileSize all genuinely agree",
            LoudnessAnchor.MatchResult.Matched(songId = 58L, tier = LoudnessAnchor.MatchTier.STRICT),
            result,
        )
    }

    @Test
    fun `mp3-shaped stamp still tier-2 matches on a fileSize-only retag delta`() {
        val storedMp3 = LoudnessAnchor.Stamp(
            fingerprint = "mp3 song|mp3 artist|180000",
            bitDepth = null,
            sampleRate = 44100,
            mimeType = "audio/mpeg",
            fileSize = 5_500_000L,
        )
        val liveMp3Retagged = storedMp3.copy(fileSize = 5_500_999L)

        val result = LoudnessAnchor.resolve(liveMp3Retagged, listOf(candidate(songId = 59L, stamp = storedMp3)))

        assertEquals(
            LoudnessAnchor.MatchResult.Matched(songId = 59L, tier = LoudnessAnchor.MatchTier.METADATA_RETAG),
            result,
        )
    }

    @Test
    fun `mp3-shaped stamp with only mimeType populated (null sampleRate) still matches via that single discriminator`() {
        // Sufficiency of a SINGLE non-null-and-equal discriminator, not just
        // the two-of-three case above — mimeType alone carries the match.
        val stampMimeOnly = LoudnessAnchor.Stamp(
            fingerprint = "obscure song|obscure artist|180000",
            bitDepth = null,
            sampleRate = null,
            mimeType = "audio/mpeg",
            fileSize = 1_000_000L,
        )

        val result = LoudnessAnchor.resolve(stampMimeOnly, listOf(candidate(songId = 60L, stamp = stampMimeOnly)))

        assertEquals(
            LoudnessAnchor.MatchResult.Matched(songId = 60L, tier = LoudnessAnchor.MatchTier.STRICT),
            result,
        )
    }

    // =========================================================================
    // Carried from G1 (Rite of the Unbidden Level, campaign §13 G1 "Carried"
    // note): fileSize populated-and-equal with all-three-discriminators
    // null-null, on (a) both sides and (b) one side. Both must Drop — a
    // populated, agreeing fileSize ALONE is never sufficient for either tier;
    // [LoudnessAnchor.hasNonNullDiscriminatorAgreement] requires agreement on
    // bitDepth/sampleRate/mimeType specifically, and fileSize is not among
    // those three by design (it is the tier-1/tier-2 discriminating column,
    // never itself a discriminator-agreement source). Proven equivalent by
    // trace at G1 time; landed here literally per the Regent's carried
    // obligation rather than left as a trace-only argument.
    // =========================================================================

    @Test
    fun `carried G1(a) — fileSize populated-and-equal but all three discriminators null on BOTH sides still Drops`() {
        val allNullExceptFileSize = LoudnessAnchor.Stamp(
            fingerprint = "colliding title|colliding artist|180000",
            bitDepth = null,
            sampleRate = null,
            mimeType = null,
            fileSize = 40_000_000L,
        )
        val storedCandidate = candidate(songId = 61L, stamp = allNullExceptFileSize)

        val result = LoudnessAnchor.resolve(allNullExceptFileSize, listOf(storedCandidate))

        assertEquals(
            "A populated, agreeing fileSize alone (all three discriminators null on " +
                "both sides) must never satisfy hasNonNullDiscriminatorAgreement — " +
                "fileSize is not one of the three discriminator columns, and a " +
                "fingerprint+fileSize-only 'match' is exactly the collision the null- " +
                "discriminator guard exists to refuse",
            LoudnessAnchor.MatchResult.Dropped,
            result,
        )
    }

    @Test
    fun `carried G1(b) — fileSize populated-and-equal but all three discriminators null on ONE side still Drops`() {
        val liveAllNullExceptFileSize = LoudnessAnchor.Stamp(
            fingerprint = "song|artist|180000",
            bitDepth = null,
            sampleRate = null,
            mimeType = null,
            fileSize = 40_000_000L,
        )
        // Stored side carries fully populated discriminators — but they do
        // not equal the live side's nulls, and the live side's own nulls can
        // never independently establish agreement either way.
        val storedPopulated = stamp(fileSize = 40_000_000L)

        val result = LoudnessAnchor.resolve(
            liveAllNullExceptFileSize,
            listOf(candidate(songId = 62L, stamp = storedPopulated)),
        )

        assertEquals(
            "One side's all-null discriminators (even with the other side fully " +
                "populated) can never establish hasNonNullDiscriminatorAgreement — " +
                "agreement requires a NON-null value equal on BOTH sides",
            LoudnessAnchor.MatchResult.Dropped,
            result,
        )
    }
}
