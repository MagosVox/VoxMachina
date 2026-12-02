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

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.rediscovery.AuguryShelfSlugs
import com.voxmachinaaudio.player.data.rediscovery.Chunk
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
import com.voxmachinaaudio.player.data.rediscovery.schedule.MaterializationResult
import com.voxmachinaaudio.player.data.rediscovery.schedule.RediscoveryMaterializationReader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * ViewModel for the Augury detail screen.
 *
 * Loads the full track list for a card's materialized set, resolves the explanation
 * per the 30-day teaching period rule, and exposes [AuguryDetailState].
 *
 * **30-day teaching period:**
 * For the first 30 days after the slug's [firstRenderDayKey], only explanation variant 0
 * is shown. Day 31+ enables dayKey-seeded rotation across all variants.
 * If [firstRenderDayKey] is null (stale materialization with no firstRenderDayKey propagated),
 * the VM defaults to showing variant 0 (conservative ��� teaching period active).
 *
 * **Explanation pool per-surface salt:**
 * The `"explanation"` salt constant decorrelates the explanation rotation from the subtitle
 * rotation for the same (dayKey + slug) pair.
 *
 * @param songDao Read-only DAO for loading [SongEntity] rows by ID.
 * @param materializationReader Reader for resolving songIds when the card state carries an empty list
 *   (stub navigation path where songIds are not passed through nav args). May be null if not needed.
 */
public class AuguryDetailViewModel(
    private val songDao: SongDao,
    private val materializationReader: RediscoveryMaterializationReader? = null,
) : ViewModel() {

    private val _detailState = MutableStateFlow<AuguryDetailState>(AuguryDetailState.Loading)

    /** Current detail state — collected by [AuguryDetailScreen]. */
    public val detailState: StateFlow<AuguryDetailState> = _detailState.asStateFlow()

    /**
     * Load the detail state for [cardState].
     *
     * Must be called after the composable receives the [AuguryCardRenderState] for the tapped card.
     * Reads the pre-substituted title and explanation from [cardState] directly — both are resolved
     * by [AuguryShelfViewModel.buildCardStates] before emission.
     *
     * Title propagation: the detail screen uses
     * [AuguryCardRenderState.title] (pre-substituted by the shelf ViewModel) rather than
     * re-resolving from slug. No vibe/composer/genre context re-query needed.
     *
     * Save-fork wiring: the forked title is computed as
     * `"${cardState.title} · ${cardState.dayKey}"`. The composable
     * receives [AuguryDetailState.Ready.forkedPlaylistTitle] for the Save action.
     */
    public fun load(cardState: AuguryCardRenderState) {
        viewModelScope.launch {
            val today = LocalDate.now(ZoneId.systemDefault())
            val isChunkCard = cardState.slug == AuguryShelfSlugs.CHUNK_VIBE ||
                cardState.slug == AuguryShelfSlugs.THE_ANTIPHON
            val chunkArg = if (isChunkCard) {
                hourToChunk(LocalTime.now(ZoneId.systemDefault()).hour).name
            } else {
                ""
            }

            // Read the materialization row directly so the detail surface owns its title
            // resolution (no trust in the nav-arg stub). Falls back to whatever cardState
            // carried when no materialization exists (e.g. debug stub-cards path).
            val matResult = materializationReader?.readMaterialization(cardState.slug, today, chunkArg)
            val titleInputs = when (matResult) {
                is MaterializationResult.Fresh -> MaterializationTitleInputs(
                    songIds = matResult.songIds,
                    matchedVibeSlug = matResult.matchedVibeSlug,
                    composerForTitle = matResult.composerForTitle,
                    genreForTitle = matResult.genreForTitle,
                    firstRenderDayKey = matResult.firstRenderDayKey,
                    anchorAlbumCount = matResult.anchorAlbumCount,
                    topFateCount = matResult.topFateCount,
                    topAnchorDensity = matResult.topAnchorDensity,
                    composerPlays30d = matResult.composerPlays30d,
                    longestLapseDays = matResult.longestLapseDays,
                    genrePlays30d = matResult.genrePlays30d,
                )
                is MaterializationResult.Stale -> MaterializationTitleInputs(
                    songIds = matResult.songIds,
                    matchedVibeSlug = matResult.matchedVibeSlug,
                    composerForTitle = matResult.composerForTitle,
                    genreForTitle = matResult.genreForTitle,
                    // firstRenderDayKey is propagated through Stale: a stale row is at most 1 day old, well inside
                    // the 30-day teaching gate, but this stays correct under any future shortening of the
                    // teaching window.
                    firstRenderDayKey = matResult.firstRenderDayKey,
                    anchorAlbumCount = matResult.anchorAlbumCount,
                    topFateCount = matResult.topFateCount,
                    topAnchorDensity = matResult.topAnchorDensity,
                    composerPlays30d = matResult.composerPlays30d,
                    longestLapseDays = matResult.longestLapseDays,
                    genrePlays30d = matResult.genrePlays30d,
                )
                is MaterializationResult.Absent, null -> MaterializationTitleInputs(
                    songIds = cardState.songIds,
                    matchedVibeSlug = null,
                    composerForTitle = null,
                    genreForTitle = null,
                    firstRenderDayKey = cardState.firstRenderDayKey,
                    anchorAlbumCount = null,
                    topFateCount = cardState.topFateCount,
                    topAnchorDensity = cardState.topAnchorDensity,
                    composerPlays30d = cardState.composerPlays30d,
                    longestLapseDays = cardState.longestLapseDays,
                    genrePlays30d = cardState.genrePlays30d,
                )
            }
            val resolvedSongIds = titleInputs.songIds
            val matchedVibeSlug = titleInputs.matchedVibeSlug
            val composerForTitle = titleInputs.composerForTitle
            val genreForTitle = titleInputs.genreForTitle

            // Resolve title with the same logic the shelf VM uses (shared AuguryTitleResolver).
            //
            // The resolver returns a STATIC fallback for by_the_same_hand / the_genre_codex even when the
            // materialization carried no composer/genre (e.g. debug stub cards, Absent materialization), and
            // returns null only for chunk_vibe with no matched vibe slug. That static fallback (e.g. "By the
            // Same Hand") would shadow the shelf VM's interpolated title ("By the Same Hand: Ralph Vaughan
            // Williams"), since the Elvis fallback to cardState.title only fires on null.
            //
            // So the precedence is inverted: when the materialization carried no interpolation
            // context, the shelf VM's pre-interpolated cardState.title is authoritative.
            // Only consult the resolver when we have real materialization context to feed
            // it (matchedVibeSlug / composerForTitle / genreForTitle), in which case the
            // resolver and the shelf VM agree by construction.
            val hasMaterializationContext =
                matchedVibeSlug != null || composerForTitle != null || genreForTitle != null
            val resolvedTitle = if (hasMaterializationContext) {
                resolveAuguryCardTitle(
                    slug = cardState.slug,
                    matchedVibeSlug = matchedVibeSlug,
                    composerForTitle = composerForTitle,
                    genreForTitle = genreForTitle,
                ) ?: cardState.title
            } else {
                cardState.title
            }

            val songs = resolvedSongIds.mapNotNull { id -> songDao.findSongById(id) }

            // Explanation fallback:
            // The detail nav route only carries slug/dayKey/title — explanation is NOT
            // threaded across the nav boundary (MainActivity reconstructs cardState
            // with explanation = ""). When cardState.explanation is blank (debug stub
            // nav, deep-link, or any future caller that lacks the full shelf state),
            // we re-resolve through [resolveAuguryExplanation] with the SAME substitution
            // discipline as the shelf VM — token-aware filter-then-select; never raw
            // brace tokens to UI. A `.replace()` chain on Variant 0 only would ignore the
            // dayKey rotation post-teaching-period and would license literal `{Composer}` / `{Genre}` /
            // `{VibeName}` leaks to UI when context was absent — both violations of the honest-context-snapshot rule.
            val resolvedExplanation = if (cardState.explanation.isNotBlank()) {
                cardState.explanation
            } else {
                resolveExplanationFallback(
                    slug = cardState.slug,
                    dayKey = cardState.dayKey,
                    firstRenderDayKey = titleInputs.firstRenderDayKey,
                    matchedVibeSlug = matchedVibeSlug,
                    composerForTitle = composerForTitle,
                    genreForTitle = genreForTitle,
                    chunkArg = chunkArg,
                    anchorAlbumCount = titleInputs.anchorAlbumCount,
                    topFateCount = titleInputs.topFateCount,
                    topAnchorDensity = titleInputs.topAnchorDensity,
                    composerPlays30d = titleInputs.composerPlays30d,
                    longestLapseDays = titleInputs.longestLapseDays,
                    genrePlays30d = titleInputs.genrePlays30d,
                )
            }

            // Save-fork title: "{cardTitle} · {YYYY-MM-DD}".
            val forkedTitle = "$resolvedTitle · ${cardState.dayKey}"

            _detailState.value = AuguryDetailState.Ready(
                title = resolvedTitle,
                explanation = resolvedExplanation,
                trackCount = songs.size,
                songs = songs,
                slug = cardState.slug,
                dayKey = cardState.dayKey,
                songIds = resolvedSongIds,
                forkedPlaylistTitle = forkedTitle,
            )
        }
    }

    /**
     * Slug-keyed explanation fallback used when [AuguryCardRenderState.explanation] arrives
     * blank at the detail screen (debug-stub nav, deep-link, MainActivity reconstruction
     * without the full shelf state).
     *
     * Routes through the canonical [resolveAuguryExplanation] with the same 11-token substitution
     * discipline as the shelf VM. A Variant-0-only `.replace()` chain with title-parsed heuristics
     * for missing context would ignore the post-teaching dayKey rotation and license literal brace
     * tokens to UI when context was absent — both violations of the honest-context-snapshot doctrine.
     *
     * Path A substrate guard mirrors [AuguryShelfViewModel.buildCardState]:
     *  - For `the_antiphon`: `matchedVibeSlug` IS the SECONDARY vibe, so it surfaces under
     *    `secondaryVibeName` and `vibeName` is null.
     *  - For all other slugs: the resolved vibe title surfaces under `vibeName` and
     *    `secondaryVibeName` is null.
     *
     * `chunkLabel` derives from the detail load's [chunkArg] via
     * [RediscoveryAuguryCopy.Ceremonial.chunkLabelFor]; non-chunk cards pass the empty-string
     * sentinel which yields `null` and filters `{ChunkLabel}`-bearing entries cleanly.
     */
    private fun resolveExplanationFallback(
        slug: String,
        dayKey: String,
        firstRenderDayKey: String?,
        matchedVibeSlug: String?,
        composerForTitle: String?,
        genreForTitle: String?,
        chunkArg: String,
        anchorAlbumCount: Int?,
        topFateCount: Int?,
        topAnchorDensity: Int?,
        composerPlays30d: Int?,
        longestLapseDays: Int?,
        genrePlays30d: Int?,
    ): String {
        // Path A substrate guard — mirrors AuguryShelfViewModel.buildCardState L282-292.
        val resolvedVibeTitle = matchedVibeSlug?.let {
            RediscoveryAuguryCopy.VibeCatalog.titleForSlug(it)
        }
        val vibeName = if (slug == AuguryShelfSlugs.THE_ANTIPHON) null else resolvedVibeTitle
        val secondaryVibeName = if (slug == AuguryShelfSlugs.THE_ANTIPHON) resolvedVibeTitle else null
        val chunkLabel = RediscoveryAuguryCopy.Ceremonial.chunkLabelFor(chunkArg)

        return resolveAuguryExplanation(
            slug = slug,
            dayKey = dayKey,
            firstRenderDayKey = firstRenderDayKey,
            composer = composerForTitle,
            genre = genreForTitle,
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

    /**
     * Named carrier for the four inputs the title resolver consumes when reading a
     * materialization row at detail-screen load time (a named carrier, not a positional `Quadruple<A, B, C, D>`, per Kotlin >3-arity convention).
     */
    private data class MaterializationTitleInputs(
        val songIds: List<Long>,
        val matchedVibeSlug: String?,
        val composerForTitle: String?,
        val genreForTitle: String?,
        // Explanation fallback routes through resolveAuguryExplanation, so the carrier struct propagates the
        // full schema-27 + schema-28 token context plus firstRenderDayKey (teaching gate).
        val firstRenderDayKey: String?,
        val anchorAlbumCount: Int?,
        val topFateCount: Int?,
        val topAnchorDensity: Int?,
        val composerPlays30d: Int?,
        val longestLapseDays: Int?,
        val genrePlays30d: Int?,
    )

    /**
     * Maps device-local hour to the containing [Chunk].
     * Mirrors [com.voxmachinaaudio.player.data.rediscovery.rollups.RollupProvider.hourToChunk].
     */
    private fun hourToChunk(hour: Int): Chunk = when (hour) {
        in 5..8 -> Chunk.DAWN
        in 9..11 -> Chunk.MORNING
        in 12..17 -> Chunk.DAY
        in 18..20 -> Chunk.EVENING
        else -> Chunk.LATE
    }

    public companion object {
        /** Teaching period in days. Variant 0 only for first 30 days. */
        public const val TEACHING_PERIOD_DAYS: Long = AUGURY_TEACHING_PERIOD_DAYS
    }
}

/**
 * State for the Augury detail screen.
 */
public sealed interface AuguryDetailState {

    /** Initial loading state. */
    public data object Loading : AuguryDetailState

    /**
     * Data is ready to render.
     *
     * @param title Resolved card title — pre-substituted, from [AuguryCardRenderState.title].
     * @param explanation Resolved explanation prose — pre-substituted, from [AuguryCardRenderState.explanation].
     * @param trackCount Count of tracks in the materialized set.
     * @param songs Loaded [SongEntity] rows for the materialized set, in order.
     * @param slug Card slug — used by the composable for Play/Shuffle callbacks.
     * @param dayKey The dayKey of this materialization — used for Save-as-manual date-stamp.
     * @param songIds Raw song IDs — for Play/Shuffle/Save callbacks that need the ordered list.
      * @param forkedPlaylistTitle Pre-computed Save-fork title: "{title} · {dayKey}".
     */
    public data class Ready(
        val title: String,
        val explanation: String,
        val trackCount: Int,
        val songs: List<SongEntity>,
        val slug: String,
        val dayKey: String,
        val songIds: List<Long>,
        val forkedPlaylistTitle: String,
    ) : AuguryDetailState
}
