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

/**
 * Pure anchor match cascade for the loudness store's read-time remap.
 *
 * No Room dependency — testable standalone. The match law:
 *
 * - **Tier 1 — strict 5/5 anchor match**: `fingerprint`, `bitDepth`,
 *   `sampleRate`, `mimeType`, `fileSize` all equal → same file, [MatchTier.STRICT].
 * - **Tier 2 — all match except `fileSize`**: a metadata-only retag (tag-block
 *   churn changes container size; the audio stream itself is untouched) →
 *   accept as the same content, refresh the stored `fileSize`, flag
 *   `reverifyPending = true` on the accepted row. [MatchTier.METADATA_RETAG].
 * - **Ambiguity at either tier** (more than one distinct candidate row
 *   matches): DROP. A dropped match merely re-measures later (idempotent) —
 *   direction of failure is law, per the Sanctum Stable-Anchor
 *   Recovery precedent ("never re-merge a listener split," `SanctumViewModel.kt`
 *   `matchCount != 1` gate): "never a wrong
 *   assignment, only redundant re-work."
 *
 * **Null-discriminator guard.** A naive
 * `Stamp == Stamp` structural-equality check degrades silently when
 * `bitDepth`/`sampleRate`/`mimeType`/`fileSize` are ALL null on both sides:
 * Kotlin data-class equality treats `null == null` as true per column, so two
 * files sharing only a colliding [Stamp.fingerprint] (the fingerprint's own
 * dedup-collision-by-design) would structurally
 * "match" on an anchor that is, in truth, fingerprint-only — a false STRICT
 * match, and the one forbidden outcome: a wrong gain. The match
 * law below closes this:
 *
 * - **Null-null agreement never counts as a discriminator match on its own.**
 *   At least one of `bitDepth`/`sampleRate`/`mimeType` must be **non-null and
 *   equal** on both sides for either tier to fire at all — see
 *   [hasNonNullDiscriminatorAgreement].
 * - **Tier 1 (STRICT) additionally requires `fileSize` non-null and equal on
 *   both sides.** `fileSize`'s exclusion from the comparison is what DEFINES
 *   tier 2 ("a metadata-only retag... changes container size"); a
 *   "strict" tier that tolerates a null-vs-null (or missing) `fileSize` is
 *   incoherent with that definition — it would silently do tier 2's job under
 *   tier 1's stricter label.
 * - **Tier 2 (fileSize excluded by definition) requires the same
 *   non-null-discriminator-agreement guard** — a null-only fingerprint
 *   collision must never accept at tier 2 either.
 * - **All-null-discriminator stamps (bitDepth/sampleRate/mimeType/fileSize all
 *   null on the live side, or on every candidate) can never match at any
 *   tier** — [resolve] returns [MatchResult.Dropped], the correct failure
 *   direction (idempotent re-measure, never a guessed assignment).
 * - **Lossy-cohort preservation (CRITICAL constraint).** A lossy file (mp3,
 *   AAC, etc.) legitimately carries a null `bitDepth` — there is no integer
 *   bit depth for a lossy codec. Such a file MUST remain matchable via
 *   `sampleRate`/`mimeType`/`fileSize` alone; the guard above only requires
 *   ONE non-null-and-equal discriminator among the three, never all three,
 *   so an mp3-shaped stamp (null `bitDepth`, populated `sampleRate` +
 *   `mimeType`) matches normally. See `mp3-shaped stamp` cases in
 *   [LoudnessAnchorTest].
 *
 * Mirrors the read-time-remap / drop-on-ambiguity shape of the Sanctum
 * Refrain's `resolveSongRefrainGroups` (`SanctumViewModel.kt:2384`,
 * `matchCount != 1 → continue`), adapted to the loudness store's coarser
 * per-file (not per-fingerprint-group) candidate set — see
 * `Doctrine/architecture.md` §"Sanctum Identity Persistence — Stable-Anchor
 * Recovery" for the general pattern this specializes.
 *
 * **What this resolver does NOT do:** it does not read or write the database.
 * Callers (the DAO-backed bulk-remap transaction) supply the
 * candidate rows for a given anchor and receive a [MatchResult]; persistence
 * is the caller's responsibility.
 */
internal object LoudnessAnchor {

    /** The five-column stamp captured at write time, and re-derived from the
     *  live `songs` row at read time for comparison. Field-for-field mirror
     *  of [LoudnessMeasurementEntity]'s anchor columns. */
    data class Stamp(
        val fingerprint: String,
        val bitDepth: Int?,
        val sampleRate: Int?,
        val mimeType: String?,
        val fileSize: Long?,
    )

    /** A stored measurement row's identity as seen by the resolver — just
     *  enough to match and to report which row won. */
    data class Candidate(
        val songId: Long,
        val stamp: Stamp,
    )

    enum class MatchTier {
        /** All five anchor columns matched. */
        STRICT,
        /** All matched except [Stamp.fileSize] — accept-as-same-content. */
        METADATA_RETAG,
    }

    /** Outcome of resolving one live anchor against a set of stored
     *  candidates for the same live `songId` (or the same fingerprint —
     *  see [resolve] for the caller's candidate-selection contract). */
    sealed class MatchResult {
        /** Exactly one candidate matched at [tier]. [songId] is the STORED
         *  row's songId (which may differ from the live song's songId across
         *  a re-key — the caller remaps to the live id, not this one). */
        data class Matched(val songId: Long, val tier: MatchTier) : MatchResult()

        /** Zero or more-than-one candidate matched (ambiguous) — drop. Carries
         *  no further detail; the caller's only lawful action is "orphan /
         *  re-measure later," never a best-guess pick. */
        object Dropped : MatchResult()
    }

    /**
     * True if at least one of `bitDepth`/`sampleRate`/`mimeType` is non-null
     * AND equal between [a] and [b]. This is the null-discriminator guard
     * (class KDoc): a stamp pair that agrees ONLY because every discriminator
     * is null on both sides must never satisfy this — that agreement is
     * vacuous, not a real match signal. A single genuinely-populated-and-equal
     * discriminator is sufficient (the lossy-cohort preservation requirement:
     * an mp3-shaped stamp with null `bitDepth` still matches via `sampleRate`
     * or `mimeType` alone).
     */
    private fun hasNonNullDiscriminatorAgreement(a: Stamp, b: Stamp): Boolean =
        (a.bitDepth != null && a.bitDepth == b.bitDepth) ||
            (a.sampleRate != null && a.sampleRate == b.sampleRate) ||
            (a.mimeType != null && a.mimeType == b.mimeType)

    /**
     * Resolve [live] (the anchor stamp derived from the current `songs` row)
     * against [candidates] (stored measurement rows sharing [live]'s
     * fingerprint — the caller is expected to have already narrowed
     * candidates to the fingerprint, e.g. via an indexed DAO query; this
     * function does not itself filter by fingerprint).
     *
     * **Ambiguity is evaluated per tier independently, tier 1 first:** if
     * more than one candidate strict-matches, the whole resolution drops
     * (tier 2 is not consulted as a tie-breaker — a strict-tier ambiguity is
     * never resolved by falling back to a looser tier, which would only
     * admit MORE candidates, never fewer). If exactly zero strict matches
     * exist, tier 2 (all-but-fileSize) is evaluated the same way: exactly one
     * candidate → accept; anything else → drop.
     *
     * **Null-discriminator guard applied at both tiers** (class KDoc): tier 1
     * additionally requires `fileSize` non-null and equal (fileSize's
     * exclusion is what DEFINES tier 2, so a "strict" tier without it is
     * incoherent); both tiers require
     * [hasNonNullDiscriminatorAgreement] to hold, so an all-null-discriminator
     * stamp — matching a candidate on fingerprint alone — can never match at
     * either tier and instead falls through to [MatchResult.Dropped].
     */
    fun resolve(live: Stamp, candidates: List<Candidate>): MatchResult {
        val strictMatches = candidates.filter { candidate ->
            candidate.stamp.fingerprint == live.fingerprint &&
                candidate.stamp.fileSize != null &&
                candidate.stamp.fileSize == live.fileSize &&
                candidate.stamp.bitDepth == live.bitDepth &&
                candidate.stamp.sampleRate == live.sampleRate &&
                candidate.stamp.mimeType == live.mimeType &&
                hasNonNullDiscriminatorAgreement(candidate.stamp, live)
        }
        if (strictMatches.size == 1) {
            return MatchResult.Matched(strictMatches[0].songId, MatchTier.STRICT)
        }
        if (strictMatches.size > 1) {
            return MatchResult.Dropped
        }

        val retagMatches = candidates.filter { candidate ->
            candidate.stamp.fingerprint == live.fingerprint &&
                candidate.stamp.bitDepth == live.bitDepth &&
                candidate.stamp.sampleRate == live.sampleRate &&
                candidate.stamp.mimeType == live.mimeType &&
                hasNonNullDiscriminatorAgreement(candidate.stamp, live)
            // fileSize deliberately excluded from this comparison (tier 2).
        }
        if (retagMatches.size == 1) {
            return MatchResult.Matched(retagMatches[0].songId, MatchTier.METADATA_RETAG)
        }

        // Zero or ambiguous (>1) tier-2 matches — drop either way.
        return MatchResult.Dropped
    }
}
