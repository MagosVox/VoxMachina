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

/**
 * Pure resolver for the three-witness identity store's read-time
 * re-resolution cascade. Modeled on
 * [com.voxmachinaaudio.player.data.loudness.LoudnessAnchor.resolve]'s
 * own shape: strictest-first tier
 * cascade, ambiguity-at-any-tier drops rather than falls back to a looser
 * tier, no Room dependency — testable standalone.
 *
 * **No Room/database dependency.** This object never reads or writes
 * anything — callers supply candidate rows for a
 * given server and receive a [MatchResult]; persistence and the DAO
 * candidate-fetch queries are the caller's responsibility
 * ([com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao.candidatesByMbid]/
 * `.candidatesByShadowTuple`; the locator/basename tier has no DAO fetch). [resolve]/[tierFor]/[healedTier] are pure/unit-level
 * only; no resolver cascade or witness write executes on the prewarm/gapless
 * critical path (this object structurally cannot
 * violate that, since it touches no thread or I/O of any kind).
 *
 * **Cascade order: MBID → shadow tuple → locator/basename.**
 * Ambiguity (`>1` candidate) at ANY tier drops the WHOLE resolution — a
 * tier's ambiguity is never resolved by falling back to a looser tier, which
 * would only ever admit MORE candidates, never fewer (mirrors
 * [com.voxmachinaaudio.player.data.loudness.LoudnessAnchor.resolve]'s
 * own "tier 1 ambiguity is never a tie-breaker for tier 2" rule verbatim).
 *
 * **Post-match corroboration.** A same-MBID or same-locator-basename
 * hit is confirmed ONLY if the candidate's shadow tuple corroborates the
 * live evidence's own tuple ([corroborates]) — a lone candidate whose
 * artist/title/duration DISAGREES with what was just observed is churn (a
 * silent-substitution signal, e.g. a server reissuing the same id for
 * different content), never a match. This is the failure the pure
 * ambiguity rule cannot see on its own, because one wrong candidate is not
 * an ambiguity — it is a lone, confidently-wrong answer.
 *
 * **Corroboration field set.**
 * [corroborates] ALSO checks
 * `album`/`trackNumber` when BOTH sides carry a non-null value for that
 * field — closing the near-duplicate hole a bare artist/title/duration
 * check leaves open: a remaster or a duplicate rip sharing the SAME
 * artist/title/duration as the only cached candidate (a genuinely
 * different recording) would corroborate fine on those three
 * fields alone and could heal a scrobble onto the WRONG track. Absence on
 * EITHER side of `album`/`trackNumber` stays non-blocking exactly like
 * the original three fields (a directory that never carries `album` for
 * some lane must not be permanently unable to corroborate) — this widens
 * the check's DISCRIMINATING POWER when evidence exists, it never adds a
 * new false-negative cost when evidence is absent.
 *
 * **Tier honesty / mutual healing.** [tierFor] computes the tier
 * IMPLIED by a fresh piece of evidence in isolation (used both at stamp time
 * and to decide whether a resolved match should promote an existing row's
 * tier); [healedTier] combines an existing row's tier with a freshly-implied
 * one WITHOUT EVER DEMOTING — a row that once carried an MBID keeps
 * [WitnessTier.MBID_ANCHORED] even if a later witness pass observed it with
 * less evidence (a partial catalog response, say); it is promoted to a
 * BETTER tier only when the fresh evidence genuinely supports one.
 */
internal object NetworkTrackWitnessResolver {

    /** The metadata shadow tuple — witness 2, re-derived from
     *  either a live directory observation or a stored candidate row for
     *  comparison. Field-for-field mirror of
     *  [com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity]'s
     *  own shadow-tuple columns. */
    data class ShadowTuple(
        val artist: String?,
        val album: String?,
        val title: String?,
        val trackNumber: Int?,
        val durationSec: Int?,
    )

    /** A freshly-observed track's witness evidence — what the caller is
     *  trying to resolve against the stored candidate set. */
    data class LiveEvidence(
        val mbid: String?,
        val shadow: ShadowTuple,
        val locatorBasename: String?,
    )

    /** A stored witness row's identity as seen by the resolver — just enough
     *  to match and to report which row won. */
    data class Candidate(
        val rowId: Long,
        val mbid: String?,
        val shadow: ShadowTuple,
        val locatorBasename: String?,
    )

    enum class MatchTier {
        MBID,
        SHADOW_TUPLE,
        LOCATOR,
    }

    /** Outcome of resolving one [LiveEvidence] against a set of stored
     *  [Candidate]s for the same server. */
    sealed class MatchResult {
        /** Exactly one candidate matched at [tier], corroborated where
         *  applicable. [rowId] is the STORED row's id — the caller re-anchors
         *  whatever session-local `nativeId` it is holding onto this row. */
        data class Matched(val rowId: Long, val tier: MatchTier) : MatchResult()

        /** Zero, ambiguous (`>1`), or corroboration-failed candidates at
         *  every tier tried — drop. The caller's only lawful action is
         *  "leave unresolved / re-witness later," never a best-guess pick. */
        object Dropped : MatchResult()
    }

    /**
     * Resolve [live] against [candidates] (stored rows the caller has
     * already narrowed to the same `serverId` — this function does not
     * itself filter by server).
     *
     * **Tier 1 — MBID.** Skipped entirely if [LiveEvidence.mbid] is null (no
     * evidence to cascade on at this tier). `>1` same-MBID candidate ⇒
     * [MatchResult.Dropped]. Exactly one ⇒ [corroborates] gates the
     * match; corroboration failure ⇒ [MatchResult.Dropped], NOT a
     * fall-through to tier 2 (a same-id-different-content candidate is a
     * positive signal of churn, not absence of evidence).
     *
     * **Tier 2 — shadow tuple.** Consulted only when tier 1 found zero
     * candidates (found-but-ambiguous or found-but-uncorroborated both
     * already returned above). Requires [shadowEquals] (full-tuple equality
     * plus the null-discriminator guard) — corroboration is built into the
     * match criterion itself at this tier, no separate [corroborates] check.
     *
     * **Tier 3 — locator basename.** Consulted only when tier 2 found zero.
     * Same corroboration gate as tier 1.
     *
     * Falls through to [MatchResult.Dropped] if no tier ever finds exactly
     * one corroborated candidate.
     */
    fun resolve(live: LiveEvidence, candidates: List<Candidate>): MatchResult {
        if (live.mbid != null) {
            val mbidMatches = candidates.filter { it.mbid != null && it.mbid == live.mbid }
            if (mbidMatches.size > 1) return MatchResult.Dropped
            if (mbidMatches.size == 1) {
                val candidate = mbidMatches[0]
                return if (corroborates(live.shadow, candidate.shadow)) {
                    MatchResult.Matched(candidate.rowId, MatchTier.MBID)
                } else {
                    MatchResult.Dropped
                }
            }
        }

        val tupleMatches = candidates.filter { shadowEquals(it.shadow, live.shadow) }
        if (tupleMatches.size > 1) return MatchResult.Dropped
        if (tupleMatches.size == 1) {
            return MatchResult.Matched(tupleMatches[0].rowId, MatchTier.SHADOW_TUPLE)
        }

        if (live.locatorBasename != null) {
            val locatorMatches = candidates.filter {
                it.locatorBasename != null && it.locatorBasename == live.locatorBasename
            }
            if (locatorMatches.size > 1) return MatchResult.Dropped
            if (locatorMatches.size == 1) {
                val candidate = locatorMatches[0]
                return if (corroborates(live.shadow, candidate.shadow)) {
                    MatchResult.Matched(candidate.rowId, MatchTier.LOCATOR)
                } else {
                    MatchResult.Dropped
                }
            }
        }

        return MatchResult.Dropped
    }

    /**
     * Post-match corroboration gate. Checks every NON-NULL field on
     * [live] against the SAME field on [candidate] — a live field that is
     * null contributes no check (absence of evidence is not disagreement);
     * a live field that is non-null and DIFFERS from the candidate's value
     * fails corroboration immediately. At least one field must actually have
     * been checked (both-sides-null on every field is vacuous agreement,
     * never a genuine corroboration signal — the same null-discriminator
     * guard [com.voxmachinaaudio.player.data.loudness.LoudnessAnchor]
     * applies to its own tier comparisons, specialized to this tuple).
     *
     * **`album`/`trackNumber` are AND-gated, asymmetrically from
     * `artist`/`title`/`durationSec` above.** Those three check on LIVE-side
     * non-null alone (candidate-side null still disagrees, since a live
     * non-null value has nothing to agree WITH). `album`/`trackNumber`
     * check ONLY when BOTH `live` and `candidate` carry a non-null value —
     * deliberately weaker on absence than the original three fields, by
     * design: many directories never populate `album`/`trackNumber` on a
     * search-result-shaped response, and this field pair exists purely to
     * ADD discriminating power when both sides genuinely have it (the
     * near-duplicate/remaster case), never to add a new false-negative cost
     * on a lane that never carries the field at all.
     */
    private fun corroborates(live: ShadowTuple, candidate: ShadowTuple): Boolean {
        var checkedAny = false
        if (live.artist != null) {
            checkedAny = true
            if (live.artist != candidate.artist) return false
        }
        if (live.title != null) {
            checkedAny = true
            if (live.title != candidate.title) return false
        }
        if (live.durationSec != null) {
            checkedAny = true
            if (live.durationSec != candidate.durationSec) return false
        }
        if (live.album != null && candidate.album != null) {
            checkedAny = true
            if (live.album != candidate.album) return false
        }
        if (live.trackNumber != null && candidate.trackNumber != null) {
            checkedAny = true
            if (live.trackNumber != candidate.trackNumber) return false
        }
        return checkedAny
    }

    /** Tier-2 match criterion — full shadow-tuple equality, guarded against
     *  an all-null-tuple pair vacuously "matching" each other. */
    private fun shadowEquals(a: ShadowTuple, b: ShadowTuple): Boolean =
        a.artist == b.artist &&
            a.album == b.album &&
            a.title == b.title &&
            a.trackNumber == b.trackNumber &&
            a.durationSec == b.durationSec &&
            hasNonNullTupleSignal(a)

    private fun hasNonNullTupleSignal(tuple: ShadowTuple): Boolean =
        tuple.artist != null || tuple.title != null || tuple.durationSec != null

    /**
     * The [WitnessTier] a single piece of evidence implies IN ISOLATION —
     * MBID present ⇒ [WitnessTier.MBID_ANCHORED]; else a "complete" shadow
     * tuple (artist, title, and duration all non-null — album/trackNumber
     * are not required, mirroring the lossy-cohort-preservation spirit of
     * [com.voxmachinaaudio.player.data.loudness.LoudnessAnchor]'s own
     * null-discriminator guard: a directory that never carries album/track#
     * for some lane must not be permanently floored to [WitnessTier.LOCATOR_ONLY])
     * ⇒ [WitnessTier.SERVER_METADATA]; else ⇒ [WitnessTier.LOCATOR_ONLY].
     * Used both at stamp time (a fresh row's initial tier) and by
     * [healedTier] (deciding whether a resolved match should promote an
     * existing row).
     */
    fun tierFor(mbid: String?, shadow: ShadowTuple): WitnessTier = when {
        mbid != null -> WitnessTier.MBID_ANCHORED
        shadow.artist != null && shadow.title != null && shadow.durationSec != null -> WitnessTier.SERVER_METADATA
        else -> WitnessTier.LOCATOR_ONLY
    }

    /**
     * Mutual-healing tier combinator — NEVER demotes. Returns whichever
     * of [existing]/[freshlyImplied] ranks BETTER ([WitnessTier.MBID_ANCHORED]
     * is best); a row that once earned a higher tier keeps it even when a
     * later pass's own isolated evidence would imply something worse (a
     * partial catalog response, a search-result row missing fields a full
     * album browse populated). Promotion happens only when [freshlyImplied]
     * is genuinely better than [existing] — never silent, always because
     * SOME witness call actually supplied the stronger evidence.
     */
    fun healedTier(existing: WitnessTier, freshlyImplied: WitnessTier): WitnessTier =
        if (rank(freshlyImplied) < rank(existing)) freshlyImplied else existing

    private fun rank(tier: WitnessTier): Int = when (tier) {
        WitnessTier.MBID_ANCHORED -> 0
        WitnessTier.SERVER_METADATA -> 1
        WitnessTier.LOCATOR_ONLY -> 2
    }
}
