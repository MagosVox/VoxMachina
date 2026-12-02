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

import com.voxmachinaaudio.player.data.rediscovery.AuguryShelfSlugs
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Pure explanation resolution for the Augury detail screen.
 *
 * Extracted as a standalone function so it can be unit-tested on the JVM without any
 * ViewModel or DAO infrastructure.
 *
 * **30-day teaching period:**
 * For the first 30 days after [firstRenderDayKey], only explanation variant 0 is shown
 * (if it substitutes cleanly) or [RediscoveryAuguryCopy.Ceremonial.EXPLANATION_FALLBACK]
 * (if variant 0 has unresolvable tokens and [composer]/[genre]/[vibeName] are null).
 * Day 31+ enables dayKey-seeded rotation across the substitution-clean pool. If
 * [firstRenderDayKey] is null, defaults to variant 0 / fallback (conservative — teaching
 * period assumed active).
 *
 * **Substitution filter:**
 * Outside the teaching period, the pool is filtered to entries where
 * [TemplateSubstitution.substitute] succeeds (non-null result) BEFORE dayKey-seeded
 * selection. This prevents grammatical artifacts ("Today, — the cohort you return to")
 * on stale-schema-26 rows where context snapshot columns are null.
 *
 * If the filtered pool is empty (all entries have unresolvable tokens),
 * [RediscoveryAuguryCopy.Ceremonial.EXPLANATION_FALLBACK] is returned.
 *
 * No token-strip fallback exists: brace tokens are never stripped from a selected entry.
 *
 * **Per-surface salt:**
 * The `"explanation"` salt constant decorrelates explanation rotation from subtitle rotation
 * for the same (dayKey + slug) pair.
 *
 * @param slug Card slug from [AuguryShelfSlugs].
 * @param dayKey ISO-8601 date string of the materialization.
 * @param firstRenderDayKey First dayKey on which this slug rendered non-hidden; gates teaching period.
 * @param composer Resolved composer name for `{Composer}` substitution, or null if unavailable.
 * @param genre Resolved genre name for `{Genre}` substitution, or null if unavailable.
 * @param vibeName Resolved vibe title for `{VibeName}` substitution, or null if unavailable.
 * @param anchorAlbumCount Schema-27 token (`{anchorAlbumCount}`) for from_same_shelf, or null.
 * @param chunkLabel Schema-28 token (`{ChunkLabel}`) editorial chunk phrase, or null.
 * @param secondaryVibeName Schema-28 token (`{SecondaryVibeName}`) for the_antiphon, or null.
 * @param topFateCount Schema-28 token (`{TopFateCount}`) for the_fated, or null.
 * @param topAnchorDensity Schema-28 token (`{TopAnchorDensity}`) for from_same_shelf, or null.
 * @param composerPlays30d Schema-28 token (`{ComposerPlays30d}`) for by_the_same_hand, or null.
 * @param longestLapseDays Schema-28 token (`{LongestLapseDays}`) for lapsed_beloveds, or null.
 * @param genrePlays30d Schema-28 token (`{GenrePlays30d}`) for the_genre_codex, or null.
 * @return Resolved explanation string. Never contains raw brace tokens. Returns
 *   [RediscoveryAuguryCopy.Ceremonial.EXPLANATION_FALLBACK] when the pool is empty or all
 *   pool entries are unresolvable with the provided context.
 *   Returns empty string if the [slug] is unknown.
 *
 * **Tokens:** schema-27 + schema-28 tokens are threaded through this resolver, symmetric with the
 * subtitle path at [AuguryShelfViewModel.resolveSubtitle]; an explanation entry whose token belongs
 * to schema-27/28 would otherwise be silently `mapNotNull`-filtered out on day 31+. See
 * [RediscoveryAuguryCopyPoolInvariantTest] `every template token in every pool is in the known
 * vocabulary` for the closure check across pool authoring and substitution.
 */
public fun resolveAuguryExplanation(
    slug: String,
    dayKey: String,
    firstRenderDayKey: String?,
    composer: String? = null,
    genre: String? = null,
    vibeName: String? = null,
    anchorAlbumCount: Int? = null,
    chunkLabel: String? = null,
    secondaryVibeName: String? = null,
    topFateCount: Int? = null,
    topAnchorDensity: Int? = null,
    composerPlays30d: Int? = null,
    longestLapseDays: Int? = null,
    genrePlays30d: Int? = null,
): String {
    val pool: List<String> = when (slug) {
        AuguryShelfSlugs.CHUNK_VIBE -> RediscoveryAuguryCopy.CardExplanations.chunkVibe
        AuguryShelfSlugs.THE_ANTIPHON -> RediscoveryAuguryCopy.CardExplanations.theAntiphon
        AuguryShelfSlugs.THE_FATED -> RediscoveryAuguryCopy.CardExplanations.theFated
        AuguryShelfSlugs.FROM_SAME_SHELF -> RediscoveryAuguryCopy.CardExplanations.fromSameShelf
        AuguryShelfSlugs.BY_THE_SAME_HAND -> RediscoveryAuguryCopy.CardExplanations.byTheSameHand
        AuguryShelfSlugs.LAPSED_BELOVEDS -> RediscoveryAuguryCopy.CardExplanations.lapsedBeloveds
        AuguryShelfSlugs.THE_FORGES_WAGER -> RediscoveryAuguryCopy.CardExplanations.theForgesWager
        AuguryShelfSlugs.THE_GENRE_CODEX -> RediscoveryAuguryCopy.CardExplanations.theGenreCodex
        else -> return ""
    }
    if (pool.isEmpty()) return RediscoveryAuguryCopy.Ceremonial.EXPLANATION_FALLBACK

    // Single variant for first 30 days after firstRenderDayKey.
    val isWithinTeachingPeriod = if (firstRenderDayKey == null) {
        true // conservative: assume teaching period active when firstRenderDayKey unknown
    } else {
        runCatching {
            val firstDate = LocalDate.parse(firstRenderDayKey)
            val currentDate = LocalDate.parse(dayKey)
            ChronoUnit.DAYS.between(firstDate, currentDate) < AUGURY_TEACHING_PERIOD_DAYS
        }.getOrDefault(true) // conservative on parse failure
    }

    if (isWithinTeachingPeriod) {
        // Teaching period: try variant 0. If it substitutes cleanly, return it.
        // If not (unresolvable tokens with null context), return ceremonial fallback.
        // All 11 tokens are passed.
        val variant0 = TemplateSubstitution.substitute(
            text = pool[0],
            composer = composer,
            genre = genre,
            vibeName = vibeName,
            anchorAlbumCount = anchorAlbumCount,
            chunkLabel = chunkLabel,
            secondaryVibeName = secondaryVibeName,
            topFateCount = topFateCount,
            topAnchorDensity = topAnchorDensity,
            composerPlays30d = composerPlays30d,
            longestLapseDays = longestLapseDays,
            genrePlays30d = genrePlays30d,
        )
        return variant0 ?: RediscoveryAuguryCopy.Ceremonial.EXPLANATION_FALLBACK
    }

    // Day 31+: filter pool to entries that substitute cleanly, then dayKey-seed select.
    // All 11 tokens are passed.
    val filteredPool = pool.mapNotNull { entry ->
        TemplateSubstitution.substitute(
            text = entry,
            composer = composer,
            genre = genre,
            vibeName = vibeName,
            anchorAlbumCount = anchorAlbumCount,
            chunkLabel = chunkLabel,
            secondaryVibeName = secondaryVibeName,
            topFateCount = topFateCount,
            topAnchorDensity = topAnchorDensity,
            composerPlays30d = composerPlays30d,
            longestLapseDays = longestLapseDays,
            genrePlays30d = genrePlays30d,
        )
    }
    if (filteredPool.isEmpty()) return RediscoveryAuguryCopy.Ceremonial.EXPLANATION_FALLBACK

    // Day 31+: rotate via dayKey-seeded selection; the "explanation" per-surface salt
    // decorrelates it from subtitle rotation.
    val idx = ((dayKey.hashCode() + slug.hashCode() + "explanation".hashCode()) and Int.MAX_VALUE) % filteredPool.size
    return filteredPool[idx]
}

/** Teaching period in days. Variant 0 only for first 30 days. */
public const val AUGURY_TEACHING_PERIOD_DAYS: Long = 30L
