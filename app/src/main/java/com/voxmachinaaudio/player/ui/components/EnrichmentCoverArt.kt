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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import java.io.File

/**
 * Fetched cover-art tile for the enrichment review.
 *
 * [locator] is `EnrichmentCandidate.artLocator` / `EnrichmentCandidateEntity.artLocator`,
 * which is a **LOCAL file path** in the app's
 * private `enrichment_art/` cache (the bytes were downloaded through the
 * pipeline's governed CAA path and sealed to disk by
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentArtCache]). So this
 * tile loads a `File` with **zero view-time network** — no `coil-network`
 * fetcher is involved (only remote `http(s)` models would need one; a local
 * `File` uses Coil's built-in file fetcher), and therefore no view-time egress
 * and no consent-at-view concern. A null/missing/failed file falls to the
 * [VinylGroovePlaceholder] groove, never an empty box; `loadFailed` is keyed on
 * [locator] so a recycled row never bleeds one song's failure onto the next.
 *
 * **Display-only.** The accept/reject consent gesture for the ART field lives on
 * the field-comparison row, not here.
 */
@Composable
fun EnrichmentCoverArt(
    locator: String?,
    modifier: Modifier = Modifier,
    cornerRadiusDp: Dp = 8.dp,
) {
    val file = remember(locator) {
        locator?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
    }
    var loadFailed by remember(locator) { mutableStateOf(false) }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadiusDp))
            .background(MatteBlack),
        contentAlignment = Alignment.Center,
    ) {
        if (file != null && !loadFailed) {
            AsyncImage(
                model = file,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                onError = { loadFailed = true },
            )
        } else {
            VinylGroovePlaceholder(
                modifier = Modifier.fillMaxSize(),
                cornerRadius = cornerRadiusDp.value,
                intensity = 0.40f,
            )
        }
    }
}

/**
 * The row's leading art tile
 * for the track's OWN CURRENT embedded artwork (`EnrichmentCandidate.
 * existingAlbumArtUri` / `ReviewQueueRow.Resolving.existingAlbumArtUri`,
 * ultimately `SongEntity.albumArtUri`), distinct from [EnrichmentCoverArt]
 * above — that one is scoped to the FETCHED-candidate art cache (a sealed
 * LOCAL file, [EnrichmentCoverArt]'s own KDoc), while [uri] here is
 * whatever content/file URI the library scan already resolved for the
 * song's embedded picture, same as any other art tile in the library.
 *
 * Mirrors `SongItem.kt`'s own `song.albumArtUri` loading pattern verbatim
 * (reuse of that PATTERN, not its literal 40dp size):
 * `AsyncImage` with an `onError`-driven placeholder fallback, `loadFailed`
 * keyed on [uri] so a recycled `LazyColumn` slot never bleeds one song's
 * load failure onto the next. `null`/failed load falls to
 * [VinylGroovePlaceholder] — reserved for a song that genuinely has no
 * embedded art, never for "nothing fetched yet."
 */
@Composable
fun EnrichmentCurrentArt(
    uri: String?,
    modifier: Modifier = Modifier,
    cornerRadiusDp: Dp = 8.dp,
) {
    var loadFailed by remember(uri) { mutableStateOf(false) }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadiusDp))
            .background(MatteBlack),
        contentAlignment = Alignment.Center,
    ) {
        if (uri != null && !loadFailed) {
            AsyncImage(
                model = uri,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                onError = { loadFailed = true },
            )
        } else {
            VinylGroovePlaceholder(
                modifier = Modifier.fillMaxSize(),
                cornerRadius = cornerRadiusDp.value,
                intensity = 0.40f,
            )
        }
    }
}
