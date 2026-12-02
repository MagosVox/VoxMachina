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

package com.voxmachinaaudio.player.data.loudness.scan

import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao
import java.util.Locale

/**
 * Live-wiring assembler for [BackfillOrderingCascade]'s tier-1/tier-2
 * promotion inputs.
 *
 * **This class feeds the cascade's tier-1/tier-2 machinery real inputs.**
 * Without this wiring, `BackfillPass.run`
 * always falls through to [BackfillOrderingCascade.Tier.CHEAPEST_FIRST] for
 * every non-DSD candidate (that tier's own documented degenerate case, "every
 * candidate falls through... a lawful, fully-functional degenerate case, not
 * a stub"), and the upgrader-cohort
 * convergence advantage (Sanctum-primed) is
 * structurally unsatisfiable no matter how correct the cascade's own tier
 * logic is.
 *
 * **Side-effect-free composition, DAO reads only — no writes, no caching.**
 * Every call re-derives from the CURRENT `sanctum_events` + `songs` state
 * (derive-don't-latch discipline, extended to this input-assembly
 * layer as well as the cascade itself and the candidate-list derivation
 * above it — no persisted "already promoted" marker exists here either).
 *
 * **Bounded fan-out, not unbounded.** [assemblePlayedNeighborhood] resolves
 * siblings for only the [recentPlayLimit] most-recently-played DISTINCT
 * songIds (default: a small constant — the ordering window only matters ~72 h,
 * so the cascade is simple; resolving every play in Sanctum history would be wasted work
 * for a signal that only needs to cover the most recent handful of listening
 * sessions). [assembleSanctumHotSet] similarly bounds
 * [SanctumEventDao.topSongs]'s own `limit` parameter.
 */
internal object BackfillOrderingInputAssembler {

    /** Bound on how many of the most-recently-played distinct songIds
     *  contribute neighbor promotion — the ~72h ordering window
     *  (class KDoc). A handful of recent sessions is
     *  enough to promote same-day album/artist/folder cohorts; resolving
     *  Sanctum's entire play history here would not improve the ~72h ordering
     *  signal and would cost real DAO round-trips on every BACKFILL pass. */
    const val DEFAULT_RECENT_PLAY_LIMIT: Int = 20

    /** Bound on [SanctumEventDao.topSongs]'s own limit for the hot-set tier —
     *  a generous cohort (immediately effective for the upgrading
     *  cohort carrying months of listening history at opt-in) without unbounded
     *  cost on a large listening history. */
    const val DEFAULT_HOT_SET_LIMIT: Int = 500

    /**
     * Resolve tier-1 played-neighborhood promotion inputs from live
     * [SanctumEventDao]/[SongDao] state.
     *
     * For each of the [recentPlayLimit] most-recently-played distinct
     * songIds ([SanctumEventDao.recentlyPlayedSongIds]), resolves its
     * album/artist/folder siblings via [SongDao.songIdsByAlbum] /
     * [SongDao.songIdsByNormalizedArtist] / [SongDao.songIdsByCanonicalLocation]
     * — the exact three DAO calls [BackfillOrderingCascade.PlayedNeighborhoodInputs]'s
     * own KDoc names as its expected caller-side resolution. A recently-played
     * songId that no longer exists in the live library (deleted/moved since
     * its play) is silently skipped — [SongDao.findSongById] returning null
     * is not an error here, it is the expected shape of a library that has
     * changed since the play was recorded.
     *
     * **Artist-fold parity: the artist string is pre-folded by THIS caller** via
     * `trim().lowercase(Locale.ROOT)`, matching the ASCII-only SQLite `LOWER(TRIM(...))` on the
     * [SongDao.songIdsByNormalizedArtist] column side.
     *
     * **DELIBERATE divergence from `foldKey`:** `MusicRepository.foldKey` widened to ALSO NFD-strip combining diacritics
     * (via `foldForIdentity`). This site does NOT follow it — SQLite `LOWER` cannot strip
     * diacritics, so a Kotlin-side diacritic fold here would DESYNC from the SQL column
     * comparison and silently return no artist siblings for accented names. Staying on the
     * plain `trim().lowercase(ROOT)` shape keeps intra-tier parity with the SQL. The cost — a
     * diacritic sibling not surfaced as a played neighbor — is a minor ordering-hint gap (the
     * same class already accepted for non-ASCII case), declared out of scope. See [SongDao.songIdsByNormalizedArtist] KDoc.
     */
    suspend fun assemblePlayedNeighborhood(
        songDao: SongDao,
        sanctumEventDao: SanctumEventDao,
        recentPlayLimit: Int = DEFAULT_RECENT_PLAY_LIMIT,
    ): BackfillOrderingCascade.PlayedNeighborhoodInputs {
        val recentSongIds = sanctumEventDao.recentlyPlayedSongIds(recentPlayLimit)

        val albumSiblings = mutableListOf<Long>()
        val artistSiblings = mutableListOf<Long>()
        val folderSiblings = mutableListOf<Long>()

        for (songId in recentSongIds) {
            val song = songDao.findSongById(songId) ?: continue

            if (song.albumId != 0L) {
                albumSiblings += songDao.songIdsByAlbum(song.albumId)
            }
            val normalizedArtist = song.artist.trim().lowercase(Locale.ROOT)
            if (normalizedArtist.isNotEmpty()) {
                artistSiblings += songDao.songIdsByNormalizedArtist(normalizedArtist)
            }
            if (song.canonicalLocation.isNotEmpty()) {
                folderSiblings += songDao.songIdsByCanonicalLocation(song.canonicalLocation)
            }
        }

        return BackfillOrderingCascade.PlayedNeighborhoodInputs(
            albumSiblingSongIds = albumSiblings,
            artistSiblingSongIds = artistSiblings,
            folderSiblingSongIds = folderSiblings,
        )
    }

    /**
     * Resolve tier-2 Sanctum hot-set promotion inputs — [SanctumEventDao.topSongs]
     * verbatim, already ordered by play count descending (the exact shape
     * [BackfillOrderingCascade.SanctumHotSetInputs]'s own KDoc expects: "the
     * caller is expected to have already sorted by whatever Sanctum recency/
     * popularity signal it chose").
     *
     * Empty for a fresh install with no listening history — the cascade's own
     * documented degenerate case (KDoc there), not a defect of this
     * assembler.
     */
    suspend fun assembleSanctumHotSet(
        sanctumEventDao: SanctumEventDao,
        hotSetLimit: Int = DEFAULT_HOT_SET_LIMIT,
    ): BackfillOrderingCascade.SanctumHotSetInputs {
        val topSongs = sanctumEventDao.topSongs(hotSetLimit)
        return BackfillOrderingCascade.SanctumHotSetInputs(
            orderedSongIds = topSongs.map { it.id },
        )
    }
}
