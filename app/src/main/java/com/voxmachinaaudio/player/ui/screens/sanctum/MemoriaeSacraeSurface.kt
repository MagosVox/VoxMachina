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

package com.voxmachinaaudio.player.ui.screens.sanctum

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.ui.components.AuramiteHalo
import com.voxmachinaaudio.player.ui.components.auramiteBorderArtwork
import com.voxmachinaaudio.player.ui.theme.Auramite
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.FirstBitPerfect
import com.voxmachinaaudio.player.ui.viewmodel.MemoriaeSacraeState

/**
 * The Memoriae Sacrae first-witnesses chamber — rendered inside the Sanctum page VII
 * after the reliquarium seal is joined and the chamber is unlocked.
 *
 * A vertically-scrolling Column on MatteBlack. Sections render in the following order:
 *
 *  - inscription: MEMORIAE SACRAE (spaced uppercase, DimWhite, not italic)
 *  - preface: four italic WarmWhiteAccent lines
 *  - origin: "The Sanctum has witnessed since {originDate}."
 *  - Of what reached the wire (cornerstone + first BP + codec lineages)
 *  - Of what carried it (first device + first DSD)
 *  - Of the Sanctum's own beginnings (first opening + first catalog)
 *  - coda: two italic WarmWhiteAccent closing lines
 *
 * All prose strings are **verbatim**.
 * Do NOT paraphrase, "improve", or re-punctuate; the exact wording of this
 * surface is fixed.
 *
 * Any optional row whose data is null is simply not composed — no placeholder, no
 * "unknown" substitute.
 *
 * @param state The pre-resolved [MemoriaeSacraeState]; only [MemoriaeSacraeState.Ready]
 *   renders the chamber body. [Loading] and [Empty] render nothing (caller is expected
 *   to handle them above this composable if needed).
 * @param modifier Standard Compose modifier; caller provides sizing context.
 */
@Composable
internal fun MemoriaeSacraeSurface(
    state: MemoriaeSacraeState,
    modifier: Modifier = Modifier,
) {
    if (state !is MemoriaeSacraeState.Ready) return

    val voxDims = LocalVoxDimensions.current
    val haloDims = voxDims.auramiteHaloDimensions
    // The halo outer Box is sized to haloSize * 1.6 so the radial draw (which expands
    // ~1.6× beyond the art frame) has room to breathe without being clipped.
    val haloBoxSize = haloDims.haloSize * 1.6f

    Column(
        modifier = modifier
            .background(MatteBlack)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerLg),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {

        // Verbatim. Spaced uppercase, DimWhite, NOT italic, thin weight.
        Text(
            text = "MEMORIAE SACRAE",
            color = DimWhite,
            style = MaterialTheme.typography.labelLarge.copy(
                letterSpacing = 4.sp,
                textAlign = TextAlign.Center,
            ),
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(voxDims.spacerLg))

        // Four lines. Italic, WarmWhiteAccent. Verbatim.
        PrefaceLine("What follows is a record of beginnings.")
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        PrefaceLine("Each work, each hand, each crossing — once, and only once.")
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        PrefaceLine("The Sanctum has not forgotten them.")
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        PrefaceLine("Nor will it.")

        Spacer(modifier = Modifier.height(voxDims.spacerLg))

        // Verbatim. Italic, centered, single line.
        Text(
            // VERBATIM. Do NOT edit.
            text = "The Sanctum has witnessed since ${state.originDate}.",
            color = WarmWhiteAccent,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontStyle = FontStyle.Italic,
                textAlign = TextAlign.Center,
            ),
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(voxDims.spacerLg))
        HairlineDivider()
        Spacer(modifier = Modifier.height(voxDims.spacerLg))

        SectionOpener("Of what reached the wire.")

        Spacer(modifier = Modifier.height(voxDims.spacerMd))

        // Cornerstone relic (optional)
        state.cornerstone?.let { relic ->
            if (relic.art != null) {
                // Art present: centered Box with halo behind + bordered art on top.
                // BoxWithConstraints clamps the halo box to the available (already
                // horizontally-padded) content width so the radial gradient never
                // overflows / clips on narrow buckets — the haloSize*1.6 box otherwise
                // exceeds the padded column on every screen class.
                BoxWithConstraints(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    val effectiveHaloBox = minOf(haloBoxSize, maxWidth)
                    // Art never exceeds the clamped halo box (and is < width on every
                    // standard bucket); the halo extends around it within its own bounds.
                    val effectiveArt = minOf(haloDims.haloSize, effectiveHaloBox)
                    Box(
                        contentAlignment = Alignment.Center,
                    ) {
                        // Halo — behind, lower Z; bounded to the clamped box so it cannot
                        // bleed beyond its local area (surface-register constraint).
                        AuramiteHalo(
                            modifier = Modifier.size(effectiveHaloBox),
                        )
                        // Relic art framed with auramite border.
                        Image(
                            bitmap = relic.art,
                            contentDescription = null,
                            modifier = Modifier
                                .size(effectiveArt)
                                .auramiteBorderArtwork(),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(voxDims.spacerSm))
            }
            // Cornerstone inscription — always rendered if cornerstone is non-null.
            // Verbatim. DimWhite, body style.
            // Artist-optional form.
            BodyLine(
                // VERBATIM (artist-optional form).
                cornerstoneSentence(relic.title, relic.artist, relic.crossedDate)
            )
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
        }

        // First bit-perfect whole track (optional)
        state.firstBitPerfect?.let { bp ->
            // VERBATIM (artist-optional form).
            BodyLine(firstBitPerfectSentence(bp.title, bp.artist, bp.date))
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
        }

        // Codec lineages — one line per codec, chronological order.
        state.codecLineages.forEach { (displayName, date) ->
            // VERBATIM template. Do NOT edit.
            BodyLine("The first $displayName crossed on $date.")
            Spacer(modifier = Modifier.height(voxDims.spacerXs))
        }

        if (state.firstDeviceDate != null || state.firstDsdDate != null) {
            Spacer(modifier = Modifier.height(voxDims.spacerMd))
            HairlineDivider()
            Spacer(modifier = Modifier.height(voxDims.spacerLg))
        }

        if (state.firstDeviceDate != null || state.firstDsdDate != null) {
            SectionOpener("Of what carried it.")
            Spacer(modifier = Modifier.height(voxDims.spacerMd))
        }

        // First device (both date and name must be non-null together)
        if (state.firstDeviceDate != null && state.firstDeviceName != null) {
            // VERBATIM. Do NOT edit.
            BodyLine("The wire first sang on ${state.firstDeviceDate}, when '${state.firstDeviceName}' was bound.")
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
        }

        // First DSD route (optional)
        state.firstDsdDate?.let { date ->
            // VERBATIM. Do NOT edit.
            BodyLine("DSD first found passage on $date.")
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
        }

        if (state.firstSanctumOpeningDate != null || state.firstCatalogDate != null) {
            Spacer(modifier = Modifier.height(voxDims.spacerMd))
            HairlineDivider()
            Spacer(modifier = Modifier.height(voxDims.spacerLg))
        }

        if (state.firstSanctumOpeningDate != null || state.firstCatalogDate != null) {
            SectionOpener("Of the Sanctum's own beginnings.")
            Spacer(modifier = Modifier.height(voxDims.spacerMd))
        }

        // First Sanctum opening (optional)
        state.firstSanctumOpeningDate?.let { date ->
            // VERBATIM. Do NOT edit.
            BodyLine("The Sanctum was first opened on $date.")
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
        }

        // First catalog scan (both date and count must be non-null together)
        if (state.firstCatalogDate != null && state.firstCatalogCount != null) {
            // VERBATIM. Do NOT edit.
            BodyLine("The catalog was first counted on ${state.firstCatalogDate}: ${state.firstCatalogCount} works.")
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
        }

        // First Augury row: deliberately omitted.

        Spacer(modifier = Modifier.height(voxDims.spacerLg))
        HairlineDivider()
        Spacer(modifier = Modifier.height(voxDims.spacerLg))

        // Two italic WarmWhiteAccent closing lines. Centered, lower vertical.
        PrefaceLine("These are the first of all.")
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        PrefaceLine("The rest is repetition, deepening.")

        // Bottom breathing room.
        Spacer(modifier = Modifier.height(voxDims.spacerLg))
    }
}

/**
 * Builds the cornerstone sentence with artist-optional form.
 *
 * - With artist: `The first work to find passage entire was '{title}' by {artist}. It crossed on {date}.`
 * - Without artist (null/blank): `The first work to find passage entire was '{title}.' It crossed on {date}.`
 *
 * Note period placement: without artist the period falls inside the closing quote; with artist
 * the period follows the artist name after the closing quote. Verbatim wording; the
 * `'{title}' by {artist}` construction + the period asymmetry are
 * intentional. `internal` for the path-proof unit test
 * (MemoriaeSacraeSentenceTest); not an API surface.
 */
internal fun cornerstoneSentence(title: String, artist: String?, date: String): String =
    if (artist.isNullOrBlank()) {
        // VERBATIM (no-artist form). Do NOT edit.
        "The first work to find passage entire was '$title.' It crossed on $date."
    } else {
        // VERBATIM (with-artist form). Do NOT edit.
        "The first work to find passage entire was '$title' by $artist. It crossed on $date."
    }

/**
 * Builds the first-bit-perfect sentence with artist-optional form.
 *
 * - With artist: `The first work to pass unbroken — bit for bit, source to wire — was '{title}' by {artist}. Date: {date}.`
 * - Without artist (null/blank): `The first work to pass unbroken — bit for bit, source to wire — was '{title}.' Date: {date}.`
 *
 * Note period placement: same asymmetry as [cornerstoneSentence]. Verbatim wording.
 * `internal` for the path-proof unit test.
 */
internal fun firstBitPerfectSentence(title: String, artist: String?, date: String): String =
    if (artist.isNullOrBlank()) {
        // VERBATIM (no-artist form). Do NOT edit.
        "The first work to pass unbroken — bit for bit, source to wire — was '$title.' Date: $date."
    } else {
        // VERBATIM (with-artist form). Do NOT edit.
        "The first work to pass unbroken — bit for bit, source to wire — was '$title' by $artist. Date: $date."
    }

/**
 * Italic WarmWhiteAccent preface / coda line — shared by the preface and the coda.
 */
@Composable
private fun PrefaceLine(text: String) {
    Text(
        text = text,
        color = WarmWhiteAccent,
        style = MaterialTheme.typography.bodyMedium.copy(
            fontStyle = FontStyle.Italic,
            textAlign = TextAlign.Center,
        ),
        textAlign = TextAlign.Center,
    )
}

/**
 * Section opener — italic WarmWhiteAccent, centered. Used for "Of what reached the wire." etc.
 */
@Composable
private fun SectionOpener(text: String) {
    Text(
        text = text,
        color = WarmWhiteAccent,
        style = MaterialTheme.typography.bodyMedium.copy(
            fontStyle = FontStyle.Italic,
            textAlign = TextAlign.Center,
        ),
        textAlign = TextAlign.Center,
    )
}

/**
 * Body text line — DimWhite, body style, centered. Used for witness sentences.
 */
@Composable
private fun BodyLine(text: String) {
    Text(
        text = text,
        color = DimWhite,
        style = MaterialTheme.typography.bodyMedium.copy(
            textAlign = TextAlign.Center,
        ),
        textAlign = TextAlign.Center,
    )
}

/**
 * Thin Auramite horizontal hairline divider separating sections.
 */
@Composable
private fun HairlineDivider() {
    HorizontalDivider(
        modifier = Modifier.fillMaxWidth(0.6f),
        thickness = 1.dp,
        color = Auramite.copy(alpha = 0.25f),
    )
}
