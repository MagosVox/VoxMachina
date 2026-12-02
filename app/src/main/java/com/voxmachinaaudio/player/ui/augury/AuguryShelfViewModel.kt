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
import com.voxmachinaaudio.player.data.rediscovery.AuguryShelfSlugs
import com.voxmachinaaudio.player.data.rediscovery.Chunk
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryShelfRegistry
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
import com.voxmachinaaudio.player.data.rediscovery.schedule.MaterializationResult
import com.voxmachinaaudio.player.data.rediscovery.schedule.RediscoveryMaterializationReader
import com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryPreferenceStore
import com.voxmachinaaudio.player.data.rediscovery.threshold.AuguryThresholdGate
import com.voxmachinaaudio.player.data.rediscovery.threshold.AuguryUnlockAnnouncer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * ViewModel for the Augury shelf section of the SMART tab.
 *
 * Subscribes to the whole-track count and the materialization reader to derive the
 * [AuguryShelfState] exposed to [com.voxmachinaaudio.player.ui.screens.PlaylistListScreen].
 * Drives the threshold gate, unlock announcement, subtitle resolution, and
 * continuous-affordance detection.
 *
 * **State machine:**
 *  - Initial: [AuguryShelfState.Loading]
 *  - Count < 100: [AuguryShelfState.SubThreshold] — footer only, no cards
 *  - Count ≥ 100: [AuguryShelfState.Shelves] — cards in priority order, hidden cards excluded
 *
 * **Continuous affordance:** fires when ALL tracks in the materialized
 * set share the same (bitDepth, sampleRate). 100% uniform only — not ≥ 80%.
 *
 * **30-day teaching period:** [AuguryCardRenderState.firstRenderDayKey] carries
 * the first render dayKey per card. The detail screen uses this to gate whether explanation
 * variant 0 is locked or rotation is active (day 31+ enables rotation).
 *
 * **Vibe title resolution:** chunk_vibe and the_antiphon titles are
 * resolved from [ShelfMaterializationEntity.matchedVibeSlug] via
 * [RediscoveryAuguryCopy.VibeCatalog.titleForSlug]. If no vibe was matched (null slug),
 * the card is hidden (honest-absence). The slug comes from the schema-27 honest-context-snapshot column.
 *
 * **Stale materialization:** stale cards are included with [AuguryCardRenderState.isStale]
 * = true. The UI renders a subtle indicator but does not block interaction.
 *
 * **localHour chunk attribution:**
 * Chunk attribution rides localHour from the row's startTs, per Sanctum entity contract —
 * interval-spanning rows attribute to start hour. The current chunk used to select the chunk
 * argument for CHUNK_TRANSITION shelf reads is determined from [LocalTime.now] at the ViewModel
 * call site (not at the materialization time). This is intentional: the reader is loading
 * the materialization result for the current chunk context.
 *
 * @param thresholdGate Provides [AuguryThresholdGate.countWholeTracks] Flow and [AuguryThresholdGate.isUnlocked].
 * @param announcer Detects the unlock crossing and emits [AuguryUnlockAnnouncer.announcementSignal].
 * @param materializationReader Reads shelf materializations per [AuguryShelfSlugs.ACTIVE_SLUGS].
 * @param songDao Read-only access for continuous-affordance detection per song.
 */
public class AuguryShelfViewModel(
    private val thresholdGate: AuguryThresholdGate,
    private val announcer: AuguryUnlockAnnouncer,
    private val materializationReader: RediscoveryMaterializationReader,
    private val songDao: SongDao,
    private val prefStore: RediscoveryPreferenceStore,
) : ViewModel() {

    private val _shelfState = MutableStateFlow<AuguryShelfState>(AuguryShelfState.Loading)

    /**
     * Current augury shelf state for the SMART tab UI.
     *
     * Collected by [PlaylistListScreen] to render the appropriate sub-section:
     * nothing extra (Loading), [SubThresholdFooter] (SubThreshold), or Augury cards (Shelves).
     */
    public val shelfState: StateFlow<AuguryShelfState> = _shelfState.asStateFlow()

    /**
     * One-shot unlock announcement signal.
     *
     * The UI collects this Flow and shows a Toast with
     * [RediscoveryAuguryCopy.Ceremonial.UNLOCK_TOAST] text.
     */
    public val announcementSignal: Flow<Unit> = announcer.announcementSignal

    /**
     * Persisted expanded/collapsed state of the Auguries disclosure card.
     *
     * **Structural Pattern A guarantee:**
     * the nullable `Boolean?` is threaded END-TO-END from this StateFlow through
     * [com.voxmachinaaudio.player.ui.screens.PlaylistListScreen] to
     * [com.voxmachinaaudio.player.ui.augury.components.AuguryDisclosureCard], where
     * the non-null state itself is the COMPOSITION GATE for the `AnimatedVisibility`
     * block. Frame 0 (cold launch, DataStore not yet emitted) the value is `null`: the
     * row shell renders (glyph + title + subtitle, chevron at 0°, no pulse), but the
     * `AnimatedVisibility` block is NOT YET COMPOSED. When the Flow transitions
     * `null → true`, `AnimatedVisibility` enters its FIRST composition with
     * `visible = true` — per Compose's default initial-state behavior, the enter
     * transition does not run on first composition with `visible` already true, so the
     * expanded body materializes without animation. When `null → false`, the block
     * composes with `visible = false` (collapsed, no animation). This eliminates the
     * 280ms expand-flash that the prior `?: false` coercion at the call site produced
     * by re-emitting Frame 0 collapsed → Frame N expanded under DataStore latency.
     *
     * Backed by [RediscoveryPreferenceStore.auguryDisclosureExpanded] — last-gesture-wins.
     */
    public val disclosureExpanded: StateFlow<Boolean?> =
        prefStore.auguryDisclosureExpanded.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = null,
        )

    /**
     * Atomically toggle the disclosure card's expanded state. Delegates to
     * [RediscoveryPreferenceStore.toggleAuguryDisclosureExpanded] whose `dataStore.edit`
     * block serializes concurrent edits per DataStore contract. Two near-simultaneous
     * taps net to two flips, not one. Used by the Playlists tab tap handler.
     */
    public suspend fun toggleDisclosure() {
        prefStore.toggleAuguryDisclosureExpanded()
    }

    init {
        thresholdGate.countWholeTracks()
            .onEach { count -> onCountUpdate(count) }
            .catch { /* non-fatal — stale state persists; UI still renders last known state */ }
            .launchIn(viewModelScope)
    }

    private suspend fun onCountUpdate(count: Int) {
        // AuguryDebugConfig.FORCE_UNLOCK bypasses the threshold gate for forge-local
        // visual review. PRODUCTION value: false. Verify before commit.
        if (!AuguryDebugConfig.FORCE_UNLOCK && !thresholdGate.isUnlocked(count)) {
            _shelfState.value = AuguryShelfState.SubThreshold(count)
            return
        }

        // Threshold met (or forced) — load materializations and build card states
        val today = LocalDate.now(ZoneId.systemDefault())
        var cards = buildCardStates(today)
        if (AuguryDebugConfig.INJECT_STUB_CARDS && cards.isEmpty()) {
            cards = buildStubAuguryCards()
        }
        _shelfState.value = AuguryShelfState.Shelves(cards)

        // Unlock toast fires on the first non-empty Shelves emission. The one-shot
        // preference guard inside the announcer prevents re-fire.
        // The first card's slug is passed so the Sanctum co-write can record which augury
        // was present at unlock time.
        if (cards.isNotEmpty()) {
            announcer.checkAndAnnounce(augurySlug = cards.first().slug)
        }
    }

    private suspend fun buildCardStates(today: LocalDate): List<AuguryCardRenderState> {
        // Determine the current chunk from device-local time using the chunk boundaries.
        // hourToChunk logic mirrored from RollupProvider.hourToChunk.
        val localHour = LocalTime.now(ZoneId.systemDefault()).hour
        val currentChunk: Chunk = hourToChunk(localHour)

        // Build slug → chunk pairs for all 8 active shelves from the registry's
        // declared Refresh cadence. CHUNK_TRANSITION cards carry the chunk name; DAILY
        // cards carry the empty sentinel.
        //
        // RediscoveryShelfRegistryTest asserts slugRefreshMap matches each rule's
        // own `refresh = ...` declaration, so a 9th card's omission from this list is
        // caught at test time rather than discovered at runtime.
        val slugChunkPairs: List<Pair<String, String>> =
            RediscoveryShelfRegistry.slugChunkPairsForChunk(currentChunk)

        val results = materializationReader.readAllMaterializations(today, slugChunkPairs)
        val currentDayKey = today.toString()

        return results.mapNotNull { result ->
            when (result) {
                is MaterializationResult.Absent -> null

                is MaterializationResult.Fresh -> {
                    if (result.hidden || result.songIds.isEmpty()) null
                    else buildCardState(
                        slug = result.slug,
                        dayKey = result.dayKey,
                        chunk = result.chunk,
                        songIds = result.songIds,
                        isStale = false,
                        firstRenderDayKey = result.firstRenderDayKey,
                        wagerModeBySongId = result.wagerModeBySongId,
                        currentDayKey = currentDayKey,
                        matchedVibeSlug = result.matchedVibeSlug,
                        composerForTitle = result.composerForTitle,
                        genreForTitle = result.genreForTitle,
                        anchorAlbumCount = result.anchorAlbumCount,
                        topFateCount = result.topFateCount,
                        topAnchorDensity = result.topAnchorDensity,
                        composerPlays30d = result.composerPlays30d,
                        longestLapseDays = result.longestLapseDays,
                        genrePlays30d = result.genrePlays30d,
                    )
                }

                is MaterializationResult.Stale -> {
                    if (result.songIds.isEmpty()) null
                    else buildCardState(
                        slug = result.slug,
                        dayKey = result.staleDayKey,
                        chunk = result.chunk,
                        songIds = result.songIds,
                        isStale = true,
                    // firstRenderDayKey is propagated through Stale: left null it would be
                    // fragile under any future shortening of the teaching gate.
                        firstRenderDayKey = result.firstRenderDayKey,
                        wagerModeBySongId = result.wagerModeBySongId,
                        currentDayKey = currentDayKey,
                        matchedVibeSlug = result.matchedVibeSlug,
                        composerForTitle = result.composerForTitle,
                        genreForTitle = result.genreForTitle,
                        anchorAlbumCount = result.anchorAlbumCount,
                        topFateCount = result.topFateCount,
                        topAnchorDensity = result.topAnchorDensity,
                        composerPlays30d = result.composerPlays30d,
                        longestLapseDays = result.longestLapseDays,
                        genrePlays30d = result.genrePlays30d,
                    )
                }
            }
        }
    }

    private suspend fun buildCardState(
        slug: String,
        dayKey: String,
        chunk: String,
        songIds: List<Long>,
        isStale: Boolean,
        firstRenderDayKey: String?,
        wagerModeBySongId: Map<String, String>?,
        currentDayKey: String,
        matchedVibeSlug: String?,
        composerForTitle: String?,
        genreForTitle: String?,
        anchorAlbumCount: Int?,
        topFateCount: Int?,
        topAnchorDensity: Int?,
        composerPlays30d: Int?,
        longestLapseDays: Int?,
        genrePlays30d: Int?,
    ): AuguryCardRenderState? {
        // Resolve title — may return null for cards whose substitution context is absent.
        val title = resolveTitle(
            slug = slug,
            matchedVibeSlug = matchedVibeSlug,
            composerForTitle = composerForTitle,
            genreForTitle = genreForTitle,
        ) ?: return null  // hide card if title cannot be resolved (honest-absence)

        // Path A substrate guard:
        // For the_antiphon, matchedVibeSlug IS the SECONDARY vibe (per RediscoveryChunkMaterialize.kt:203
        // writing vibeMatch.secondaryVibe). Aliasing matchedVibeSlug → {VibeName} for the_antiphon
        // would silently surface the secondary vibe under the primary-vibe token name — cross-pool
        // semantic drift if a pool author ever wrote {VibeName} into a theAntiphon pool entry.
        // The substrate STATES the semantic explicitly: {VibeName} resolves to the matched vibe for
        // chunk_vibe ONLY; the_antiphon's matchedVibeSlug surfaces under {SecondaryVibeName}, never
        // under {VibeName}. Other slugs surface null and entries with these tokens filter cleanly.
        val resolvedVibeTitle = matchedVibeSlug?.let {
            RediscoveryAuguryCopy.VibeCatalog.titleForSlug(it)
        }
        val vibeName = if (slug == AuguryShelfSlugs.THE_ANTIPHON) null else resolvedVibeTitle
        val secondaryVibeName = if (slug == AuguryShelfSlugs.THE_ANTIPHON) resolvedVibeTitle else null
        // {ChunkLabel} resolves from the row's chunk via the editorial lookup table.
        // DAILY rows carry chunk = "" (CHUNK_SENTINEL_DAILY); chunkLabelFor returns null →
        // {ChunkLabel}-bearing entries filter out per TemplateSubstitution null-on-unresolved
        // contract.
        val chunkLabel = RediscoveryAuguryCopy.Ceremonial.chunkLabelFor(chunk)

        // Resolve subtitle — filter pool by substitution, select from survivors.
        // Returns null only if pool is empty or all entries fail substitution.
        val subtitle = resolveSubtitle(
            slug = slug,
            dayKey = dayKey,
            wagerModeBySongId = wagerModeBySongId,
            vibeName = vibeName,
            composer = composerForTitle,
            genre = genreForTitle,
            anchorAlbumCount = anchorAlbumCount,
            chunkLabel = chunkLabel,
            secondaryVibeName = secondaryVibeName,
            topFateCount = topFateCount,
            topAnchorDensity = topAnchorDensity,
            composerPlays30d = composerPlays30d,
            longestLapseDays = longestLapseDays,
            genrePlays30d = genrePlays30d,
        ) ?: return null  // hide card if subtitle pool is exhausted after substitution filter

        // Resolve explanation with 30-day teaching period and substitution applied.
        // All 11 tokens are passed, mirroring resolveSubtitle's call shape above: forwarding only
        // composer/genre/vibeName would silently filter every explanation entry whose token
        // belongs to schema-27/28.
        val explanation = resolveExplanationWithSubstitution(
            slug = slug,
            dayKey = dayKey,
            firstRenderDayKey = firstRenderDayKey,
            vibeName = vibeName,
            composer = composerForTitle,
            genre = genreForTitle,
            anchorAlbumCount = anchorAlbumCount,
            chunkLabel = chunkLabel,
            secondaryVibeName = secondaryVibeName,
            topFateCount = topFateCount,
            topAnchorDensity = topAnchorDensity,
            composerPlays30d = composerPlays30d,
            longestLapseDays = longestLapseDays,
            genrePlays30d = genrePlays30d,
        )

        val continuousAffordance = detectContinuousAffordance(songIds)

        return AuguryCardRenderState(
            slug = slug,
            dayKey = dayKey,
            firstRenderDayKey = firstRenderDayKey,
            title = title,
            subtitle = subtitle,
            explanation = explanation,
            closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
            trackCount = songIds.size,
            songIds = songIds,
            continuousAffordance = continuousAffordance,
            isStale = isStale,
            wagerModeBySongId = wagerModeBySongId,
            topFateCount = topFateCount,
            topAnchorDensity = topAnchorDensity,
            composerPlays30d = composerPlays30d,
            longestLapseDays = longestLapseDays,
            genrePlays30d = genrePlays30d,
        )
    }

    /**
     * Resolves the display title for a card slug.
     *
     * Returns null if substitution is required but the substitution context is null —
     * caller must hide the card in that case (honest-absence).
     *
     * Template tokens are fully resolved from the materialization row snapshots;
     * no raw `{Composer}`/`{Genre}` tokens reach the UI.
     *
     * Resolution rules:
     *  - chunk_vibe: [RediscoveryAuguryCopy.VibeCatalog.titleForSlug] returns strict null
     *    for unrecognized slugs. Card hides
     *    cleanly when slug is not in [RediscoveryAuguryCopy.VibeCatalog.titlesBySlug].
     *  - the_genre_codex null-genre branch: uses
     *    [RediscoveryAuguryCopy.Ceremonial.THE_GENRE_CODEX_FALLBACK_TITLE] ("The Genre Codex")
     */
    private fun resolveTitle(
        slug: String,
        matchedVibeSlug: String?,
        composerForTitle: String?,
        genreForTitle: String?,
    ): String? = resolveAuguryCardTitle(
        slug = slug,
        matchedVibeSlug = matchedVibeSlug,
        composerForTitle = composerForTitle,
        genreForTitle = genreForTitle,
    )

    /**
     * Resolves the dayKey-seeded subtitle for a card.
     *
     * Template substitution: the pool is first filtered
     * to entries where [TemplateSubstitution.substitute] succeeds (non-null result). Selection
     * is then dayKey-seeded from the filtered pool. Returns null if the filtered pool is empty.
     *
     * Per-surface salt decorrelates subtitle rotation from explanation rotation.
     * The Forge's Wager uses Mode A or Mode B sub-pool.
     */
    private fun resolveSubtitle(
        slug: String,
        dayKey: String,
        wagerModeBySongId: Map<String, String>?,
        vibeName: String?,
        composer: String?,
        genre: String?,
        anchorAlbumCount: Int?,
        chunkLabel: String?,
        secondaryVibeName: String?,
        topFateCount: Int?,
        topAnchorDensity: Int?,
        composerPlays30d: Int?,
        longestLapseDays: Int?,
        genrePlays30d: Int?,
    ): String? {
        val rawPool: List<String> = when (slug) {
            AuguryShelfSlugs.CHUNK_VIBE -> RediscoveryAuguryCopy.CardSubtitles.chunkVibe
            AuguryShelfSlugs.THE_ANTIPHON -> RediscoveryAuguryCopy.CardSubtitles.theAntiphon
            AuguryShelfSlugs.THE_FATED -> RediscoveryAuguryCopy.CardSubtitles.theFated
            AuguryShelfSlugs.FROM_SAME_SHELF -> RediscoveryAuguryCopy.CardSubtitles.fromSameShelf
            AuguryShelfSlugs.BY_THE_SAME_HAND -> RediscoveryAuguryCopy.CardSubtitles.byTheSameHand
            AuguryShelfSlugs.LAPSED_BELOVEDS -> RediscoveryAuguryCopy.CardSubtitles.lapsedBeloveds
            AuguryShelfSlugs.THE_FORGES_WAGER -> {
                // Wager uses Mode A or Mode B sub-pool based on dominant mode.
                val dominantMode = wagerModeBySongId?.values
                    ?.groupingBy { it }
                    ?.eachCount()
                    ?.maxByOrNull { it.value }
                    ?.key
                if (dominantMode == "A") RediscoveryAuguryCopy.CardSubtitles.theForgesWagerModeA
                else RediscoveryAuguryCopy.CardSubtitles.theForgesWagerModeB
            }
            AuguryShelfSlugs.THE_GENRE_CODEX -> RediscoveryAuguryCopy.CardSubtitles.theGenreCodex
            else -> return null
        }
        if (rawPool.isEmpty()) return null

        // Filter pool to entries that can be fully substituted.
        val filteredPool = rawPool.mapNotNull { entry ->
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
        if (filteredPool.isEmpty()) return null

        // Per-surface salt: decorrelates subtitle from explanation rotation.
        val idx = ((dayKey.hashCode() + slug.hashCode() + "subtitle".hashCode()) and Int.MAX_VALUE) % filteredPool.size
        return filteredPool[idx]
    }

    /**
     * Resolves explanation text with substitution and teaching-period logic applied.
     *
     * Delegates to [resolveAuguryExplanation] which owns the full resolution contract:
     * teaching-period gate → variant-0-or-fallback within period → filter-then-select outside.
     *
     * No token-strip fallback exists: [resolveAuguryExplanation] returns
     * [RediscoveryAuguryCopy.Ceremonial.EXPLANATION_FALLBACK] when all pool entries are
     * unresolvable with the provided context — no grammatical artifacts survive.
     */
    private fun resolveExplanationWithSubstitution(
        slug: String,
        dayKey: String,
        firstRenderDayKey: String?,
        vibeName: String?,
        composer: String?,
        genre: String?,
        anchorAlbumCount: Int?,
        chunkLabel: String?,
        secondaryVibeName: String?,
        topFateCount: Int?,
        topAnchorDensity: Int?,
        composerPlays30d: Int?,
        longestLapseDays: Int?,
        genrePlays30d: Int?,
    ): String {
        return resolveAuguryExplanation(
            slug = slug,
            dayKey = dayKey,
            firstRenderDayKey = firstRenderDayKey,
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

    /**
     * Detects whether all songs in [songIds] share a 100% uniform (bitDepth, sampleRate)
     * spec. Returns true only when ALL songs have non-null matching specs.
     *
     * **Honest-absence:** unknown spec (null bitDepth/sampleRate) prevents the affordance.
     * Missing songs (not found in DB) also prevent it.
     */
    private suspend fun detectContinuousAffordance(songIds: List<Long>): Boolean {
        if (songIds.isEmpty()) return false
        val songs = songIds.mapNotNull { id -> songDao.findSongById(id) }
        if (songs.size != songIds.size) return false

        val referenceBitDepth = songs.first().bitDepth ?: return false
        val referenceSampleRate = songs.first().sampleRate ?: return false

        return songs.all { song ->
            song.bitDepth == referenceBitDepth && song.sampleRate == referenceSampleRate
        }
    }

    /**
     * Maps device-local hour to the containing [Chunk].
     *
     * Mirrors [com.voxmachinaaudio.player.data.rediscovery.rollups.RollupProvider.hourToChunk]
     * — kept in sync with that implementation. DAWN 5–9, MORNING 9–12, DAY 12–18,
     * EVENING 18–21, LATE 21–05 (else branch covers 0–4).
     *
     * **localHour chunk attribution:** chunk attribution
     * rides localHour from the row's startTs; interval-spanning rows attribute to start hour.
     */
    private fun hourToChunk(hour: Int): Chunk = when (hour) {
        in 5..8 -> Chunk.DAWN
        in 9..11 -> Chunk.MORNING
        in 12..17 -> Chunk.DAY
        in 18..20 -> Chunk.EVENING
        else -> Chunk.LATE
    }

}
