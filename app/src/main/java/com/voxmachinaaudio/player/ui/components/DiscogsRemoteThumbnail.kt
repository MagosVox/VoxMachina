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

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.enrichment.network.DiscogsImageFetcher
import com.voxmachinaaudio.player.ui.theme.MatteBlack

/**
 * **Transient Discogs art preview** — the display-only Discogs thumbnail tile.
 *
 * **Adapts [EnrichmentCoverArt]'s own loading-state grammar** — a [Box] with [MatteBlack] background + clipped corners,
 * falling back to [VinylGroovePlaceholder] on a null/failed fetch. **Named
 * delta:** [EnrichmentCoverArt] loads a LOCAL, already-cached file via Coil's
 * `AsyncImage`; this composable instead fetches TRANSIENT bytes through the
 * governed [DiscogsImageFetcher] (allowlisted host, rate-limited, Content-Type
 * fail-closed — that class's own KDoc) and decodes them to an in-memory
 * `Bitmap` for THIS composition only — no Coil network leg, no disk cache,
 * nothing written to [com.voxmachinaaudio.player.data.enrichment.EnrichmentArtCache].
 * The fetch re-runs from scratch every time [imageUrl] changes or this
 * composable re-enters composition — "fetched on demand, held for the view
 * only", never a persisted cache.
 *
 * `null` [imageUrl] (an honest Discogs absence) renders the placeholder
 * immediately, no fetch attempted.
 *
 * **Consent gate on the Discogs image egress — [egressConsentEnabled] is a REQUIRED gate, not
 * an afterthought default.** Path V is default-DENY; a listener who revokes
 * Discogs egress consent AFTER candidates were already fetched must NOT
 * still trigger live `i.discogs.com` GETs merely by opening the review —
 * this composable checks [egressConsentEnabled] BEFORE ever calling
 * [DiscogsImageFetcher.fetchImageBytes], mirroring how the search/resource
 * legs ([com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchPass])
 * are themselves consent-gated. `false` renders the placeholder immediately,
 * exactly like a null [imageUrl] — no network call of any kind. Deliberately
 * NO default value (unlike [imageUrl]/[modifier]/[cornerRadiusDp]) — a
 * caller must explicitly thread the live consent value through, so a future
 * call site can never silently regress to "unconditionally fetch" by
 * omission.
 */
@Composable
fun DiscogsRemoteThumbnail(
    imageUrl: String?,
    egressConsentEnabled: Boolean,
    modifier: Modifier = Modifier,
    cornerRadiusDp: Dp = 8.dp,
) {
    val bitmap by produceState<android.graphics.Bitmap?>(initialValue = null, imageUrl, egressConsentEnabled) {
        value = null
        if (imageUrl != null && egressConsentEnabled) {
            val bytes = DiscogsImageFetcher.shared.fetchImageBytes(imageUrl)
            value = bytes?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }
        }
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadiusDp))
            .background(MatteBlack),
        contentAlignment = Alignment.Center,
    ) {
        val b = bitmap
        if (b != null) {
            Image(
                painter = BitmapPainter(b.asImageBitmap()),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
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
