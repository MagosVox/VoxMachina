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

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.allowHardware
import com.voxmachinaaudio.player.data.db.VersoCarrier
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * The Pressing Sheet reveal's back-cover tile — renders the current track's embedded
 * back cover, read from the scan-resolved cache file, never the network.
 *
 * **Placement:** inline in `NowPlayingScreen.ChartaReveal`'s
 * `verticalScroll` Column, AFTER `MeasuredSourceProvenanceRow`, BEFORE `AssayLoadingProgress`.
 *
 * **Wrong-album guard.** [carrier] is an async `produceState` carrier — the same
 * asynchrony class as [com.voxmachinaaudio.player.data.db.ChartaProvenance]'s
 * `chartaProvenance` carrier — that can lag one or more frames behind [currentSongId]
 * across a rapid track-skip. [resolveVersoDisplayPath] compares `carrier.id ==
 * currentSongId` synchronously at render time — mirrors
 * [com.voxmachinaaudio.player.ui.screens.prunedChartaProvenance]'s exact id-guard
 * shape — so a stale carrier from a just-skipped track never renders beside the new
 * track's title.
 *
 * **Literal absence.** Every absence cause — carrier not yet resolved, wrong-album
 * guard rejection, never-embedded, or a blank/empty path — collapses to the SAME nothing
 * via [resolveVersoDisplayPath]'s single `null` return: no node, no reserved space, no
 * marker. The leading [Spacer] lives ONLY in this node-emitting function body (never
 * executed on the early-return path) — the reveal looks exactly as it does when there is no back cover.
 *
 * **Sizing.** The `NowPlayingScreen.ChartaReveal` call site already wraps the
 * ENTIRE reveal panel (this composable's own container) in
 * `Modifier.fillMaxWidth(resolved.artworkFraction).aspectRatio(1f)` (at the `ChartaReveal(...)` call site).
 * Every row inside that panel's `verticalScroll` Column — including this
 * one — therefore composes inside a parent ALREADY sized to the front-art tile's exact
 * square footprint. Re-applying `artworkFraction` a second time here would compound it
 * (fraction × fraction of the true width); [VersoImage] instead fills 100% of its
 * already-correctly-fractioned ancestor via a bare `.fillMaxWidth().aspectRatio(1f)` —
 * the SAME non-compounding shape every sibling row (`ChartaTagColumn`,
 * `MeasuredSourceProvenanceRow`) already uses for its own horizontal extent. The one
 * residual gap versus the raw front-art square is the reveal Column's own `spacerMd`
 * horizontal content margin — shared by every sibling row, not a defect unique to this
 * one. `ContentScale.Fit` — a back cover is content (tracklist, liner,
 * credits), never cropped; non-square backs letterbox against the reveal's own
 * MatteBlack scrim field (no added background here — a nested background would band at
 * the letterbox edges).
 *
 * **Display-only.** [carrier] is the dedicated [VersoCarrier] DAO projection —
 * never [com.voxmachinaaudio.player.data.Song] widened with back-art fields.
 *
 * @param carrier The current track's back-art carrier, or null (not yet resolved / DAO
 *   unavailable / track absent — honest absence, no node).
 * @param currentSongId The currently-DISPLAYED song's id — the wrong-album guard input.
 */
@Composable
fun VersoPanel(
    carrier: VersoCarrier?,
    currentSongId: Long?,
    modifier: Modifier = Modifier,
) {
    val path = resolveVersoDisplayPath(carrier, currentSongId) ?: return

    val voxDims = LocalVoxDimensions.current
    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    val context = LocalContext.current
    val request = remember(path) {
        // allowHardware(false) — the crash-avoidance convention every other file-path Coil load
        // in this screen follows (NowPlayingScreen.kt's artworkRequest/artworkUri builders).
        ImageRequest.Builder(context).data(path).allowHardware(false).build()
    }
    VersoImage(painter = rememberAsyncImagePainter(model = request), modifier = modifier)
}

/**
 * GV-6/GV-11 — the single collapse point for every back-art absence cause. Extracted pure
 * (no Compose) so the guard is unit-testable without the Compose harness, mirroring
 * [com.voxmachinaaudio.player.ui.screens.prunedChartaProvenance].
 *
 * Returns the displayable file path ONLY when:
 *  - [carrier] is non-null AND [currentSongId] is non-null AND `carrier.id == currentSongId`
 *    (GV-11 — a stale carrier from a just-skipped track never renders); AND
 *  - [VersoCarrier.embeddedArtPathBack] is non-null and non-blank (GV-6 — never-embedded,
 *    decode-fail, and offset/validation-fail all already collapsed to null upstream in
 *    [com.voxmachinaaudio.player.data.LibrarySyncManager]'s back-slot resolvers;
 *    the blank check here is defense-in-depth, not a second decision).
 *
 * Every other combination — null carrier, id mismatch, null/blank path — returns `null`,
 * the ONE absence value [VersoPanel] treats identically (no node, no reserved space).
 */
internal fun resolveVersoDisplayPath(carrier: VersoCarrier?, currentSongId: Long?): String? {
    if (carrier == null || currentSongId == null || carrier.id != currentSongId) return null
    return carrier.embeddedArtPathBack?.takeIf { it.isNotBlank() }
}

/**
 * The display leaf — sizing lives HERE (not at the caller), so both [VersoPanel]'s
 * Coil-backed production path and a golden preview's canvas-drawn fixture bitmap share
 * the exact same sizing/letterbox modifier chain.
 *
 * **Bare `fillMaxWidth()`, deliberately — see the sizing KDoc on [VersoPanel] above.**
 * [VersoImage]'s node is always composed inside a parent already sized to the front-tile
 * fraction (the `ChartaReveal(...)` call site's own `.fillMaxWidth(resolved.artworkFraction)
 * .aspectRatio(1f)` container in production; the mirrored fixture container in
 * `VersoPanelPreviews`). Re-applying `artworkFraction` here would compound it to f² — this
 * leaf fills 100% of the space its caller already fractioned.
 */
@Composable
internal fun VersoImage(painter: Painter, modifier: Modifier = Modifier) {
    Image(
        painter = painter,
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f),
    )
}
