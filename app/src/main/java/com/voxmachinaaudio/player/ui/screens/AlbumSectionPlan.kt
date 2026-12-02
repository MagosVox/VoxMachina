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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.data.AlbumFidelityClassifier
import com.voxmachinaaudio.player.data.FidelityValue
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.normalizedDiscNumber
import java.util.Locale

/**
 * Detection + partition result for [sectionPlan].
 *
 * [Flat] is the default, fail-closed state: today's single interleaved track list.
 * [QualitySections] is asserted only when [sectionPlan] arithmetically proves N complete,
 * identically tagged copies of one tracklist separating cleanly by witnessed fidelity.
 */
internal sealed interface SectionPlan {
    /** No split — render the flat track list exactly as today. */
    object Flat : SectionPlan

    /** N quality-labeled virtual-album sections, presentation-ordered (see [sectionPlan]). */
    data class QualitySections(val sections: List<QualitySection>) : SectionPlan
}

/** One quality-labeled section: the classified fidelity [value] and its (sorted) [tracks]. */
internal data class QualitySection(val value: FidelityValue, val tracks: List<Song>)

/**
 * Per-track partition key: a track's position within one physical "copy" of an album's
 * tracklist. Two tracks across two copies share a slot iff they occupy the same disc,
 * carry the same track number, and (case-folded) title/artist — the exact-cover unit
 * [sectionPlan]'s gate counts against.
 */
private data class SlotKey(val disc: Int, val track: Int, val title: String, val artist: String)

/**
 * Detects whether [tracks] — one album's full track list — is N complete, identically
 * tagged copies of the same tracklist that separate cleanly by witnessed source fidelity,
 * and if so partitions them into [SectionPlan.QualitySections]. Pure, Compose-free,
 * Android-free: reads [Song] and [AlbumFidelityClassifier] only.
 *
 * ## Contract
 * 1. **Slot key.** Every row's slot key is
 *    `(normalizedDiscNumber(discNumber), trackNumber, fold(title), fold(artist))` where
 *    `fold` is the compare-time case-fold idiom (`trim().lowercase(Locale.ROOT)`; trim is
 *    already upstream law at ingest — folded again here defensively, no shared helper
 *    exists to reuse). A row with `trackNumber == null` has
 *    no valid slot key — the whole album declines to [SectionPlan.Flat] immediately.
 * 2. **Gate.** Fires iff every slot key occurs exactly N times, for a single N ≥ 2. Mixed
 *    counts, or N = 1, decline to [SectionPlan.Flat].
 * 3. **Classify.** Every row is classified via [AlbumFidelityClassifier.classifyTrack]. If
 *    any row classifies `null` (unwitnessed), the album declines to [SectionPlan.Flat] —
 *    an unwitnessed row cannot prove which copy it belongs to.
 * 4. **Partition.** Rows are grouped by classified [FidelityValue]. The partition fires
 *    iff there are exactly N distinct values and each value-group is an exact cover — every
 *    slot key appears in it exactly once. Any other shape declines to [SectionPlan.Flat].
 *
 * ## Invariants
 * - **Exact partition:** the result is [SectionPlan.Flat] OR an exact partition of [tracks] — union of
 *   all section tracks equals [tracks] as a multiset, sections are pairwise disjoint, and
 *   every section is non-empty. There is no third state.
 * - **Non-Flat gate:** a non-`Flat` result exists ONLY IF every row classified non-null AND every
 *   slot key occurred exactly N times (one N ≥ 2) AND the classified values exact-cover the
 *   slots N-fold.
 *
 * ## Section ordering
 * Sections are ordered deterministically for stable presentation ONLY — this is a display
 * convenience, not a fidelity-rank claim: [FidelityValue.Lossless] sections first (ascending
 * by bit depth then sample rate), then [FidelityValue.Dsd] (ascending by rate), then
 * [FidelityValue.Lossy] (lexicographic by MIME type). Within a section, tracks are sorted by
 * the existing disc → track order (`normalizedDiscNumber` → `trackNumber` → title). The title
 * tie-break uses ordinal compare, not the upstream `Collator` in `MusicRepository.tracksByAlbum`
 * — immaterial post-partition (exact cover guarantees at most one track per slot per section).
 */
internal fun sectionPlan(tracks: List<Song>): SectionPlan {
    if (tracks.isEmpty()) return SectionPlan.Flat

    val slotKeys = tracks.map { song ->
        val trackNumber = song.trackNumber ?: return SectionPlan.Flat
        SlotKey(
            disc = normalizedDiscNumber(song.discNumber),
            track = trackNumber,
            title = song.title.trim().lowercase(Locale.ROOT),
            artist = song.artist.trim().lowercase(Locale.ROOT),
        )
    }

    val slotCounts = slotKeys.groupingBy { it }.eachCount()
    val distinctCounts = slotCounts.values.toSet()
    if (distinctCounts.size != 1) return SectionPlan.Flat
    val n = distinctCounts.single()
    if (n < 2) return SectionPlan.Flat

    val classifiedValues = tracks.map { AlbumFidelityClassifier.classifyTrack(it)?.value }
    if (classifiedValues.any { it == null }) return SectionPlan.Flat

    data class Row(val song: Song, val slotKey: SlotKey, val value: FidelityValue)

    val rows = tracks.indices.map { i -> Row(tracks[i], slotKeys[i], classifiedValues[i]!!) }
    val byValue = rows.groupBy { it.value }
    if (byValue.size != n) return SectionPlan.Flat

    val allSlotKeys = slotCounts.keys
    for (group in byValue.values) {
        val groupSlotKeys = group.map { it.slotKey }
        if (groupSlotKeys.size != allSlotKeys.size) return SectionPlan.Flat
        if (groupSlotKeys.toSet() != allSlotKeys) return SectionPlan.Flat
    }

    val sections = byValue.map { (value, group) ->
        val sortedTracks = group
            .map { it.song }
            .sortedWith(
                compareBy(
                    { normalizedDiscNumber(it.discNumber) },
                    { it.trackNumber },
                    { it.title },
                ),
            )
        QualitySection(value, sortedTracks)
    }.sortedWith(SECTION_ORDER_COMPARATOR)

    return SectionPlan.QualitySections(sections)
}

private val SECTION_ORDER_COMPARATOR = Comparator<QualitySection> { a, b ->
    val rankCompare = sectionRank(a.value).compareTo(sectionRank(b.value))
    if (rankCompare != 0) {
        rankCompare
    } else when {
        a.value is FidelityValue.Lossless && b.value is FidelityValue.Lossless ->
            compareValuesBy(a.value, b.value, { it.bitDepth }, { it.sampleRateHz })

        a.value is FidelityValue.Dsd && b.value is FidelityValue.Dsd ->
            a.value.rateHz.compareTo(b.value.rateHz)

        a.value is FidelityValue.Lossy && b.value is FidelityValue.Lossy ->
            a.value.mimeType.compareTo(b.value.mimeType)

        else -> 0 // Defense-in-depth: mixed subtypes shouldn't occur (distinct FidelityValue keys).
    }
}

private fun sectionRank(value: FidelityValue): Int = when (value) {
    is FidelityValue.Lossless -> 0
    is FidelityValue.Dsd -> 1
    is FidelityValue.Lossy -> 2
}
