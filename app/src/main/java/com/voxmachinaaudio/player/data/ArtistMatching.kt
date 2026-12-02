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

import com.voxmachinaaudio.player.common.foldForIdentity

/**
 * Pure function for artist-string equality at all five boundary sites.
 *
 * **Contract:** both operands are compared through the shared [foldForIdentity] — `trim()`
 * (Unicode whitespace, locale-independent) + `lowercase(Locale.ROOT)` + NFD-strip of
 * combining diacritics. So `"Tiësto"` matches `"Tiesto"` as well as
 * `" radiohead"`/`"Radiohead"`. This is the SAME fold [MusicRepository]'s
 * `foldKey`/aggregation uses — the two MUST stay identical: the artist-tab groups on
 * `foldKey`, and these predicates filter the resulting cohort's tracks. If the fold here
 * were narrower (case-only), a diacritic-merged artist row would open a detail view /
 * "play all" that silently drops the unaccented tracks.
 *
 * **Why this exists:** `MediaAnnalist.kt` at lines 600/754/978/1263/1847/1882 does NOT
 * normalize whitespace at ingest, while `LibrarySyncManager.kt:5934` does. A niche-ingest track
 * tagged `" Radiohead"` (leading whitespace) must match a MediaStore-ingest track tagged
 * `"Radiohead"` — and must also match `"radiohead"` (case variant). Without both `.trim()` AND
 * case-folding, the five boundary sites in [MusicRepository], [MainActivity], and
 * [LibraryScreen] fragment a single artist's cohort across Library artist-tab, context-menu
 * "play all", ArtistDetail track listing, and Cantor artist-mode album list.
 *
 * **Consumed by these predicate call sites:**
 * - [MusicRepository.albumsByArtist] / [MusicRepository.albumsByAlbumArtist] — song-level filters
 * - `MainActivity.kt` — `ArtistDetailScreen` track-list filter
 * - `LibraryScreen.kt` — artist context-menu "play all" filter
 * - `NowPlayingScreen.artistLookup` — Cantor artist-mode source
 * - `CantorObscuraPanel.kt` — discography-list filter
 *
 * The aggregation site [MusicRepository.artists] `groupBy` routes through
 * [MusicRepository.foldKey] → [foldForIdentity] — the SAME fold this predicate uses, so
 * aggregation and filter agree on case AND diacritics. The resulting `ArtistSummary.name`
 * carries the **most-frequent exemplar** lifted from the RAW cohort members — NOT the folded
 * key — so consumers receive a case- and accent-preserved display string even though the
 * aggregation key is folded. See [MusicRepository.artists] KDoc for full doctrine.
 *
 * **Turkish dotless-ı consistency note:** the fold uses `Locale.ROOT`, so `"ı"` (U+0131) and
 * ASCII `"I"` are DISTINCT identities — same as the aggregation `foldKey` treats them. A
 * case-insensitive `equals` would fold `ı`↔`I` (Java locale-independent case mapping),
 * over-matching where the aggregation splits them; routing both through `foldForIdentity`
 * keeps aggregation and comparator consistent, at the cost that `"Iris"`/`"ıris"` do not
 * match — the `Locale.ROOT` convention, consistent with the standing deprioritization of
 * Turkish-locale edge cases.
 *
 * @param songArtist The `Song.artist` value to test.
 * @param queryArtist The artist name being matched against (e.g., from an [ArtistSummary] or
 *   the currently-playing [Song]).
 * @return `true` when both strings are equal after the identity fold (trim + case-fold +
 *   diacritic-strip); `false` otherwise.
 */
internal fun matchesArtist(songArtist: String, queryArtist: String): Boolean =
    songArtist.foldForIdentity() == queryArtist.foldForIdentity()
