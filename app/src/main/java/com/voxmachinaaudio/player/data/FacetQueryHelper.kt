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

package com.voxmachinaaudio.player.data

import com.voxmachinaaudio.player.ui.components.DateAddedBucket
import com.voxmachinaaudio.player.ui.components.DurationBucket
import com.voxmachinaaudio.player.ui.components.FilterState
import com.voxmachinaaudio.player.ui.components.LossyLossless
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/**
 * Normalize a track MIME type for facet aggregation. All 8 entries in
 * [com.voxmachinaaudio.player.data.db.SongEntity.DSD_MIME_TYPES] collapse to the canonical
 * key "audio/dsd" so the Format facet surfaces a single "DSD" entry regardless of which DSF/DFF
 * MIME variants are populated in the library.
 *
 * The Format filter's fallback key: [com.voxmachinaaudio.player.data.db.formatKeyOf] returns
 * this for every row whose stored codec is not in its codec table (ALAC, FLAC, WMA Lossless;
 * TrueHD, MLP, AC-3, E-AC-3, DTS). The facet count and
 * match sites read [Song.formatKey], not this function.
 */
internal fun normalizeMimeForFacet(mime: String?): String? {
    if (mime == null) return null
    val lower = mime.lowercase()
    return if (lower in com.voxmachinaaudio.player.data.db.SongEntity.DSD_MIME_TYPES) "audio/dsd" else lower
}

/**
 * Per-option counts for the Sieve dialog facet sections.
 *
 * Each map's values are the track count for that option within the current draft filter set
 * minus that facet's own selections (standard storefront faceted-search semantic: seeing
 * "how many tracks would remain if I add THIS option to my current cross-facet selections").
 *
 * Empty map = all options have zero count (or facet has no distinct values in library).
 */
data class FacetCounts(
    val formats: Map<String, Int> = emptyMap(),
    val bitDepths: Map<Int, Int> = emptyMap(),
    val sampleRates: Map<Int, Int> = emptyMap(),
    val durationBuckets: Map<DurationBucket, Int> = emptyMap(),
    val decades: Map<Int, Int> = emptyMap(),
    val dateAddedBuckets: Map<DateAddedBucket, Int> = emptyMap(),
    val lossyLossless: Map<LossyLossless, Int> = emptyMap(),
)

/**
 * Live facet-count helper for the Sieve dialog.
 *
 * Accepts a [baseSet] flow (the `libraryFeed` — post-dedup-toggle, pre-search, pre-sort)
 * and a [draftFilterState] flow (the dialog's working draft). Exposes a [counts] flow
 * that emits fresh [FacetCounts] whenever either input changes, debounced at 150ms so that
 * rapid tickbox toggles do not trigger excessive recomputation on a 20k-track library.
 *
 * ## Count denominator semantic
 * For each facet F, the count for option V is:
 * ```
 *   |baseSet ∩ (draft minus F's own selections) ∩ song.F == V|
 * ```
 * This is the standard storefront faceted-search posture: counts in section F always reflect
 * the current cross-facet selections in other sections but NOT section F itself, so a user
 * can freely multi-select within a section without watching the other options zero out.
 *
 * ## Null-field handling
 * Options for facets where the underlying song field is null are counted only when the field
 * is non-null — honoring the honor-or-refuse posture (charter §I.1). Null-field tracks
 * contribute 0 to every option's count in that facet.
 *
 * ## Threading
 * Computation runs on [Dispatchers.Default] via [flowOn]. The [counts] flow emits on
 * Default; callers collecting in a Compose scope will receive emissions on the UI thread
 * after the normal Flow → State bridge (e.g., `stateIn` or `collectAsState`).
 *
 * ## Distinct-value cache
 * Distinct-value enumeration (e.g., "what bit depths exist?") is derived per emission of
 * [baseSet] — effectively cached per library-mutation event, reused across draft recomputes
 * in the same library snapshot. No separate materialized-view or Room query needed.
 */
class FacetQueryHelper(
    private val baseSet: Flow<List<Song>>,
    private val draftFilterState: Flow<FilterState>,
) {
    @OptIn(FlowPreview::class)
    val counts: Flow<FacetCounts> =
        combine(baseSet, draftFilterState) { base, draft -> base to draft }
            .debounce(150L)
            .map { (base, draft) -> computeCounts(base, draft) }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

    private fun computeCounts(base: List<Song>, draft: FilterState): FacetCounts {
        val nowEpochSec = System.currentTimeMillis() / 1000L

        // ── For each facet F, build a "cross-facet" filter that is the draft with F cleared.
        // Apply that cross-facet filter to the base set; then count by F-option.

        val baseNoFormat = applyFilterExcept(base, draft, excludeFormat = true, nowEpochSec = nowEpochSec)
        val formatCounts: Map<String, Int> = baseNoFormat
            .mapNotNull { it.formatKey }
            .groupingBy { it }
            .eachCount()

        val baseNoLL = applyFilterExcept(base, draft, excludeLossyLossless = true, nowEpochSec = nowEpochSec)
        val llCounts: Map<LossyLossless, Int> = baseNoLL
            .groupingBy { classifyLossyLossless(it) }
            .eachCount()

        val baseNoBitDepth = applyFilterExcept(base, draft, excludeBitDepth = true, nowEpochSec = nowEpochSec)
        val bitDepthCounts: Map<Int, Int> = baseNoBitDepth
            .filter { it.bitDepth != null }
            .groupingBy { it.bitDepth!! }
            .eachCount()

        val baseNoSampleRate = applyFilterExcept(base, draft, excludeSampleRate = true, nowEpochSec = nowEpochSec)
        val sampleRateCounts: Map<Int, Int> = baseNoSampleRate
            .filter { it.sampleRate != null }
            .groupingBy { it.sampleRate!! }
            .eachCount()

        val baseNoDuration = applyFilterExcept(base, draft, excludeDuration = true, nowEpochSec = nowEpochSec)
        val durationCounts: Map<DurationBucket, Int> = baseNoDuration
            .groupingBy { classifyDurationBucket(it.durationMs) }
            .eachCount()

        val baseNoDecade = applyFilterExcept(base, draft, excludeDecade = true, nowEpochSec = nowEpochSec)
        val decadeCounts: Map<Int, Int> = baseNoDecade
            .filter { it.releaseYear != null }
            .groupingBy { (it.releaseYear!! / 10) * 10 }
            .eachCount()

        val baseNoDateAdded = applyFilterExcept(base, draft, excludeDateAdded = true, nowEpochSec = nowEpochSec)
        val dateAddedCounts: Map<DateAddedBucket, Int> = baseNoDateAdded
            .groupingBy { classifyDateAddedBucket(it.dateAdded, nowEpochSec) }
            .eachCount()

        return FacetCounts(
            formats = formatCounts,
            lossyLossless = llCounts,
            bitDepths = bitDepthCounts,
            sampleRates = sampleRateCounts,
            durationBuckets = durationCounts,
            decades = decadeCounts,
            dateAddedBuckets = dateAddedCounts,
        )
    }

    /**
     * Apply the [draft] filter to [songs] with one facet excluded. This is the cross-facet
     * denominator for counting that facet's options.
     *
     * Each `exclude*` flag corresponds to one facet. Exactly one flag should be true per call.
     */
    private fun applyFilterExcept(
        songs: List<Song>,
        draft: FilterState,
        excludeFormat: Boolean = false,
        excludeLossyLossless: Boolean = false,
        excludeBitDepth: Boolean = false,
        excludeSampleRate: Boolean = false,
        excludeDuration: Boolean = false,
        excludeDecade: Boolean = false,
        excludeDateAdded: Boolean = false,
        nowEpochSec: Long,
    ): List<Song> {
        val effective = draft.copy(
            formats = if (excludeFormat) emptySet() else draft.formats,
            lossyLossless = if (excludeLossyLossless) emptySet() else draft.lossyLossless,
            bitDepths = if (excludeBitDepth) emptySet() else draft.bitDepths,
            sampleRates = if (excludeSampleRate) emptySet() else draft.sampleRates,
            durationBuckets = if (excludeDuration) emptySet() else draft.durationBuckets,
            decades = if (excludeDecade) emptySet() else draft.decades,
            dateAddedBuckets = if (excludeDateAdded) emptySet() else draft.dateAddedBuckets,
        )
        if (effective.isEmpty()) return songs
        return songs.filter { song ->
            (effective.formats.isEmpty() || song.formatKey?.let { it in effective.formats } == true) &&
            (effective.lossyLossless.isEmpty() || classifyLossyLossless(song) in effective.lossyLossless) &&
            (effective.bitDepths.isEmpty() || (song.bitDepth != null && song.bitDepth in effective.bitDepths)) &&
            (effective.sampleRates.isEmpty() || (song.sampleRate != null && song.sampleRate in effective.sampleRates)) &&
            (effective.durationBuckets.isEmpty() || classifyDurationBucket(song.durationMs) in effective.durationBuckets) &&
            (effective.decades.isEmpty() || (song.releaseYear != null && (song.releaseYear / 10) * 10 in effective.decades)) &&
            (effective.dateAddedBuckets.isEmpty() || classifyDateAddedBucket(song.dateAdded, nowEpochSec) in effective.dateAddedBuckets)
        }
    }
}
