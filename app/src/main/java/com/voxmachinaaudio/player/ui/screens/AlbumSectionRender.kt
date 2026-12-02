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

import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.ui.components.formatFidelityValue

/**
 * Render-plan derivation for [AlbumDetailScreen]. Pure, Compose-free: turns a [SectionPlan] into the ordered list of [RenderSection]s
 * the LazyColumn walks, so the sections-outer/discs-inner shape and its key scheme are
 * JVM-testable off the Compose-harness-blocked boundary (same posture as [groupTracksByDisc]).
 *
 * ## Contract
 * - **[SectionPlan.Flat] → exactly one [RenderSection]**, `isSplit = false`, `headerKey = null`,
 *   `headerLabel = null` — no section header renders, and its disc-header keys reuse the
 *   legacy unnamespaced `"disc_header_$n"` form. This is the structural guarantee: a single-section plan walks the exact same disc-grouping/key/header code path
 *   [AlbumDetailScreen] always has, so its render output is identical to the unsplit
 *   render — there is no "flat" special-case to diverge, only the one path that always
 *   existed.
 * - **[SectionPlan.QualitySections] → one [RenderSection] per section**, `isSplit = true`,
 *   `headerKey = "section_header_$sectionIndex"`, `headerLabel = formatFidelityValue(value)`
 *   (the verbatim witnessed fidelity string — never a synthesized "Copy N" label).
 *   Each section's disc groups are namespaced: see [discHeaderKey].
 *
 * ## Key uniqueness
 * Section-header keys (`section_header_$i`) are disjoint from disc-header keys (`disc_..._...`
 * or `disc_header_...`) by prefix, and disc-header keys are namespaced by `sectionIndex` when
 * split, so no two disc headers across different sections can collide even when both sections
 * happen to hold the same disc number. Track keys remain the raw `Song.id` (unique across
 * sections by the exact-partition guarantee).
 *
 * ## Section-scoped playback
 * [tracks] is this section's own track list — the exact rows [discGroups] renders, in the
 * same disc→track order — and is the ONLY list the track-tap / play / shuffle dispatch
 * is ever built from. On the Flat section it equals the full album's flat list (there is only
 * one section, so "this section" and "the album" are the same set);
 * on a split section it is exactly that section's rows, never the interleaved multi-copy pile.
 * [headerLabel] doubles as the queue scope label override for this section (`null` on Flat,
 * so the caller falls back to the album name — see [AlbumDetailScreen]'s `onTrackTap` wiring).
 */
internal data class RenderSection(
    val sectionIndex: Int,
    val isSplit: Boolean,
    val headerKey: String?,
    val headerLabel: String?,
    val discGroups: List<DiscGroup>,
    val showDiscHeaders: Boolean,
    val tracks: List<Song>,
) {
    /**
     * The LazyColumn item key for this section's disc-header at [discNumber]. Namespaced
     * `"disc_${sectionIndex}_${discNumber}"` when the album is split (disjoint across
     * sections); the legacy unnamespaced `"disc_header_${discNumber}"` when Flat, so a
     * single-section album's keys — and therefore its LazyColumn item identity / scroll-state
     * retention — are unchanged from production.
     */
    fun discHeaderKey(discNumber: Int): String =
        if (isSplit) "disc_${sectionIndex}_${discNumber}" else "disc_header_$discNumber"
}

/**
 * Derives the sections-outer render plan for [tracks] given [plan]. See the file-level
 * KDoc for the Flat/QualitySections contracts and guarantees.
 */
internal fun renderSections(plan: SectionPlan, tracks: List<Song>): List<RenderSection> =
    when (plan) {
        SectionPlan.Flat -> {
            val discGroups = groupTracksByDisc(tracks)
            listOf(
                RenderSection(
                    sectionIndex = 0,
                    isSplit = false,
                    headerKey = null,
                    headerLabel = null,
                    discGroups = discGroups,
                    showDiscHeaders = hasMultipleDiscs(discGroups),
                    tracks = tracks,
                ),
            )
        }

        is SectionPlan.QualitySections -> plan.sections.mapIndexed { index, section ->
            val discGroups = groupTracksByDisc(section.tracks)
            RenderSection(
                sectionIndex = index,
                isSplit = true,
                headerKey = "section_header_$index",
                headerLabel = formatFidelityValue(section.value),
                discGroups = discGroups,
                showDiscHeaders = hasMultipleDiscs(discGroups),
                tracks = section.tracks,
            )
        }
    }

/**
 * `true` when the action→tracks hairline divider (`"tracks_divider"` item in
 * [AlbumDetailScreen]) must be suppressed, so no hairline doubles up against a header's own
 * leading hairline. Mirrors the pre-existing `!showDiscHeaders` predicate for the Flat case
 * (single section, its own `showDiscHeaders`) and extends it: when split, the first section
 * ALWAYS renders a header (quality label) whose hairline immediately follows the action row,
 * so the generic divider is suppressed unconditionally in that case too.
 */
internal fun suppressTracksDivider(sections: List<RenderSection>): Boolean {
    val first = sections.firstOrNull() ?: return false
    return first.isSplit || first.showDiscHeaders
}

/**
 * `true` when the album-level Play All / Shuffle All row must render. Album-level play/shuffle
 * is SUPPRESSED when the album is split (a single 'play everything' would queue every
 * copy; the listener picks a virtual album). `true` for a Flat plan's single non-split
 * section (unchanged behavior); `false` the instant any section is split, since
 * [renderSections] never mixes split and non-split sections in one plan (either exactly one
 * Flat section, or two-or-more `isSplit = true` sections — see [SectionPlan]).
 */
internal fun showAlbumLevelActions(sections: List<RenderSection>): Boolean =
    sections.none { it.isSplit }
