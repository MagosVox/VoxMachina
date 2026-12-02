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

package com.voxmachinaaudio.player.ui.viewmodel

import androidx.compose.ui.graphics.ImageBitmap

/**
 * State model for the Memoriae Sacrae first-witnesses chamber (Sanctum page VII unlocked).
 *
 * All display data is pre-formatted: dates are already long-formatted strings,
 * codec rows are already mapped and sorted, titles are already resolved. The
 * composable layer does zero formatting — it reads pre-resolved display fields only.
 */
public sealed interface MemoriaeSacraeState {

    /** Initial state before the first reducer pass completes. */
    public data object Loading : MemoriaeSacraeState

    /**
     * The Sanctum event log is empty — nothing has been witnessed yet.
     * The surface should show nothing (or a quiet placeholder if the UI demands
     * a non-blank state while waiting for the unlock condition to be relevant).
     */
    public data object Empty : MemoriaeSacraeState

    /**
     * The Memoriae Sacrae chamber is ready to display its first-witness record.
     *
     * Every field that could be null is explicitly nullable; the composable
     * omits any section whose data is null (no row is manufactured).
     *
     * @param originDate        Long-formatted date of the earliest event in the log.
     *                          Used in: "The Sanctum has witnessed since {originDate}."
     * @param cornerstone       First track heard whole, or null if no whole-track row exists
     *                          or the song title could not be resolved.
     * @param firstBitPerfect   First bit-perfect whole-track record (title, optional artist,
     *                          date), or null if no BP whole-track row exists or the song
     *                          title could not be resolved (live lookup; not a relic).
     * @param codecLineages     Codec crossings in chronological order: list of
     *                          (displayName, longDate). Empty list if no codec rows exist.
     * @param firstDeviceDate   Long-formatted date the first DAC was ever bound, or null.
     * @param firstDeviceName   Most-recent display name of the first-ever-bound DAC, or null.
     *                          Both `firstDeviceDate` and `firstDeviceName` are either
     *                          both non-null or both null.
     * @param firstDsdDate      Long-formatted date of the first DSD route event, or null.
     * @param firstSanctumOpeningDate  Long-formatted date the Sanctum was first opened, or null.
     * @param firstCatalogDate  Long-formatted date the catalog was first counted, or null.
     * @param firstCatalogCount Track count at first catalog scan, or null. Both
     *                          `firstCatalogDate` and `firstCatalogCount` are either
     *                          both non-null or both null.
     */
    public data class Ready(
        val originDate: String,
        val cornerstone: CornerstoneRelic?,
        val firstBitPerfect: FirstBitPerfect?,
        val codecLineages: List<Pair<String, String>>,
        val firstDeviceDate: String?,
        val firstDeviceName: String?,
        val firstDsdDate: String?,
        val firstSanctumOpeningDate: String?,
        val firstCatalogDate: String?,
        val firstCatalogCount: Long?,
    ) : MemoriaeSacraeState
}

/**
 * The first bit-perfect whole-track record for the Memoriae Sacrae chamber.
 *
 * Resolved via live `songDao.findSongById` lookup (this is not a relic; the BP row
 * does not carry a durable snapshot). Artist is optional — null if the track carries
 * no artist metadata or if the song row was pruned from the library before the reducer ran.
 *
 * @param title  Display title of the track (required for display; null title suppresses
 *               the row entirely).
 * @param artist Display artist, or null (artist is optional in the sentence).
 * @param date   Long-formatted date of the first BP whole-track event.
 */
public data class FirstBitPerfect(
    val title: String,
    val artist: String?,
    val date: String,
)

/**
 * The cornerstone relic — the listener's TRUE first track ever heard whole.
 *
 * **Name resolution (no relic-name column — durable names live in `sanctum_song_witness`,
 * NOT here).** The reducer resolves title/artist by, in order: (1) the LIVE library
 * (`songDao.findSongById(trueFirstSongId)`) while the song still exists; (2) the durable
 * `sanctum_song_witness` table (`getByLastWitnessedSongId`) when the song has been deleted —
 * the witness survives `songs`-row deletion and is reconciled to the true first by the
 * `SanctumWriter` cornerstone reconciler. If neither yields a non-blank title, the cornerstone
 * is suppressed entirely (a blank '' inscription would be a lie). Title and artist
 * are drawn from the SAME source (no live-title / witness-artist mix).
 *
 * The relic table carries only the ART, not the name.
 *
 * @param title       Display title of the track (non-blank — the reducer suppresses the
 *                    cornerstone rather than emit a blank).
 * @param artist      Display artist, or null (artist is optional in the sentence).
 *                    Sourced from the same place as [title] (live, else witness).
 * @param crossedDate Long-formatted date the track crossed (the true-first event's startTs).
 * @param art         Decoded thumbnail bitmap from `sanctum_relic_art.thumbnailBlob`, used
 *                    ONLY when the relic has been reconciled to the true first (coherence
 *                    guard `relic.songId == trueFirstSongId`); else null. Null art →
 *                    text-only cornerstone (no halo frame). Declared asymmetry.
 */
public data class CornerstoneRelic(
    val title: String,
    val artist: String?,
    val crossedDate: String,
    val art: ImageBitmap?,
)
