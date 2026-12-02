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

import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.ui.components.BarcodeSymbologyDispatch
import com.voxmachinaaudio.player.ui.components.PressingBarcodeGlyph
import com.voxmachinaaudio.player.ui.components.dispatchBarcodeSymbology
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Album-level provenance carrier, assembled by
 * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.albumChartaProvenance] by
 * reducing each of [com.voxmachinaaudio.player.data.db.AlbumChartaProvenanceRow]'s
 * columns across every track sharing an `albumId`, via [unanimousOrNull].
 *
 * Each field is `null` unless the album's tracks genuinely agree (per [unanimousOrNull]'s
 * lenient-agreement contract) — a `null` field means either no track carries the tag, or
 * tracks carry conflicting values; both render as truthful absence, never a
 * representative-track guess.
 *
 * Carries genre, style, country, producer, engineer, mixer and releaseDate (display-only). **`isrc` deliberately excluded** — it is
 * per-recording, never an album-level property; it never rides
 * this album-level carrier, only the per-track [com.voxmachinaaudio.player.data.db.ChartaProvenance].
 */
// Visibility: PUBLIC — it is a parameter type of the public [AlbumDetailScreen] composable
// (via its `albumChartaProvenanceProvider`), so Kotlin requires it be at least as visible
// (peer screens are public, and an androidTest constructs AlbumDetailScreen directly).
// The lean-window wall is a DAO-reachability property, not a Kotlin-visibility one, so
// this does not weaken it.
data class AlbumChartaProvenance(
    val albumMbid: String?,
    val albumMedia: String?,
    val albumVersion: String?,
    val albumCatalogNumber: String?,
    val recordLabel: String?,
    val albumBarcode: String?,
    val genre: String? = null,
    val style: String? = null,
    val country: String? = null,
    val producer: String? = null,
    val engineer: String? = null,
    val mixer: String? = null,
    val releaseDate: String? = null,
)

/**
 * The album-level "unanimous or absent" reducer: folds a per-track tag column into
 * an album-wide truthful-or-absent verdict.
 *
 * Applies the fracture rule (never fabricate a blank discriminator;
 * partial/inconsistent tagging is allowed to fracture) to the six
 * album-level-in-meaning-but-per-track-stored Charta fields. A field is album-wide truth
 * only when every track that bothered to tag it agrees; any genuine disagreement collapses
 * to `null` (truthful absence) rather than picking a track to speak for the album.
 *
 * **NOT the same posture as [com.voxmachinaaudio.player.data.AlbumFidelityClassifier.aggregate]
 * — do not conflate.** `aggregate` is a MAJORITY/FLOOR reducer: it tolerates a minority of
 * dissenting tracks and stamps the majority (or, on a tie, the floor) tier, because a
 * fidelity shelf-stamp is allowed to summarize an imperfect cohort. This reducer is
 * UNANIMOUS-OR-NULL: it asserts a fact ("this album's catalog number is X"), and a single
 * conflicting non-blank value falsifies that fact outright — there is no majority/floor
 * fallback, because a wrong catalog number displayed as fact is a lie the fidelity shelf's
 * summary framing never claims to avoid.
 *
 * **Reducer contract (pinned):**
 * 1. **Blank test = `isNullOrBlank`**, not `!= null` — a whitespace-only tag (`""`, `"  "`)
 *    reads as absent, matching the row-render guard ([AlbumChartaRows]) exactly, so a
 *    stray blank tag never becomes a phantom conflict that vetoes a row that should show.
 * 2. **Trim before equality** — compare `trim()`ed values.
 * 3. **Case-fold before equality** — `"CD"` and `"cd"` collapse, they do not fracture
 *    (house precedent: [com.voxmachinaaudio.player.data.db.SongDao.findFirstSongByNormalizedAlbum]'s
 *    `LOWER(TRIM(...))` idiom). The *displayed* value is the first non-blank value in its
 *    **original as-tagged casing, with surrounding whitespace trimmed** (internal whitespace
 *    is preserved — only leading/trailing padding a tagger's editor incidentally introduced
 *    is stripped) — only the comparison is case-folded, never the casing of the render.
 *
 * Collapses to that first non-blank as-tagged value (trimmed) iff all non-blank values agree
 * post-trim-post-casefold; returns `null` on any genuine conflict (two differing non-blank
 * values) or when every value is blank/absent.
 *
 * Pure Kotlin, zero Android dependency — JVM-unit-tested in `AlbumChartaReductionTest`.
 */
internal fun Iterable<String?>.unanimousOrNull(): String? {
    val nonBlank = filterNot { it.isNullOrBlank() }.map { it as String }
    if (nonBlank.isEmpty()) return null
    val first = nonBlank.first()
    val agree = nonBlank.all { it.trim().equals(first.trim(), ignoreCase = true) }
    return if (agree) first.trim() else null
}

/**
 * Pure thirteen-field assembly. Extracted from [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.albumChartaProvenance]
 * so the VM fan-out — which DAO column maps to which carrier field — is unit-testable
 * without constructing a `ViewModel` or a coroutine scope.
 *
 * Reduces each of [AlbumChartaProvenanceRow]'s thirteen columns independently via
 * [unanimousOrNull] across every [rows] entry (one per track sharing an `albumId`), and
 * assembles the thirteen-field [AlbumChartaProvenance] carrier (the original six —
 * `albumMbid`/`albumMedia`/`albumVersion`/`albumCatalogNumber`/`recordLabel`/`albumBarcode`
 * — plus the seven display-only fields — `genre`/`style`/`country`/`producer`/`engineer`/
 * `mixer`/`releaseDate`). The column→field mapping is positional and must not be silently
 * transposed — [AlbumChartaAssemblyTest] proves each of the original six fields lands in
 * its own carrier slot with a fixture where all six hold distinct unanimous values (the
 * field-swap guard).
 *
 * Pure Kotlin, zero Android/DB dependency — the VM delegate retains only the `albumId == 0L`
 * guard, the `songDao` bind-check, and the DAO call; this function owns the reduction.
 */
internal fun assembleAlbumChartaProvenance(
    rows: List<com.voxmachinaaudio.player.data.db.AlbumChartaProvenanceRow>,
): AlbumChartaProvenance = AlbumChartaProvenance(
    albumMbid = rows.map { it.albumMbid }.unanimousOrNull(),
    albumMedia = rows.map { it.albumMedia }.unanimousOrNull(),
    albumVersion = rows.map { it.albumVersion }.unanimousOrNull(),
    albumCatalogNumber = rows.map { it.albumCatalogNumber }.unanimousOrNull(),
    recordLabel = rows.map { it.recordLabel }.unanimousOrNull(),
    albumBarcode = rows.map { it.albumBarcode }.unanimousOrNull(),
    // Same reducer, same lenient-agreement contract as the six fields above — no isrc (excluded,
    // per-recording, see AlbumChartaProvenance's own KDoc).
    genre = rows.map { it.genre }.unanimousOrNull(),
    style = rows.map { it.style }.unanimousOrNull(),
    country = rows.map { it.country }.unanimousOrNull(),
    producer = rows.map { it.producer }.unanimousOrNull(),
    engineer = rows.map { it.engineer }.unanimousOrNull(),
    mixer = rows.map { it.mixer }.unanimousOrNull(),
    releaseDate = rows.map { it.releaseDate }.unanimousOrNull(),
)

/**
 * Lean, static album-provenance rows. Row idiom
 * mirrors [ChartaTagColumn]'s provenance block in `NowPlayingScreen.kt` (marquee,
 * `TextOverflow.Ellipsis`, `DimWhite` / `bodySmall`) minus `composer` (per-track, excluded
 * here) plus `albumMbid` (release-level MusicBrainz id).
 *
 * Each row renders iff its [AlbumChartaProvenance] field is non-blank (truthful
 * absence) — no row is fabricated when a field is `null` (either untagged album-wide, or a
 * genuine cross-track conflict; both read identically as absence, per [unanimousOrNull]).
 *
 * Order: Source Medium / Edition / Cat. No. / Label / Barcode /
 * MusicBrainz Release.
 *
 * Consumed by `AlbumChartaReveal` in `AlbumDetailScreen`, which composes it beneath
 * an album masthead inside the tile-confined reveal.
 *
 * `reduceMotion` mirrors the Now Playing Charta's marquee-yield discipline (registry.L3):
 * under reduce-motion, rows render with static `Ellipsis` only, no `basicMarquee`.
 */
@Composable
internal fun AlbumChartaRows(
    provenance: AlbumChartaProvenance?,
    reduceMotion: Boolean = false,
) {
    val marquee = Modifier
        .fillMaxWidth()
        .then(if (reduceMotion) Modifier else Modifier.basicMarquee(iterations = Int.MAX_VALUE))

    val albumMedia = provenance?.albumMedia
    if (!albumMedia.isNullOrBlank()) {
        Text(
            text = "Source Medium: $albumMedia (declared)",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = marquee,
        )
    }
    val albumVersion = provenance?.albumVersion
    if (!albumVersion.isNullOrBlank()) {
        Text(
            text = "Edition: $albumVersion",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = marquee,
        )
    }
    val albumCatalogNumber = provenance?.albumCatalogNumber
    if (!albumCatalogNumber.isNullOrBlank()) {
        Text(
            text = "Cat. No.: $albumCatalogNumber",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = marquee,
        )
    }
    val recordLabel = provenance?.recordLabel
    if (!recordLabel.isNullOrBlank()) {
        Text(
            text = "Label: $recordLabel",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = marquee,
        )
    }
    val albumBarcode = provenance?.albumBarcode
    if (!albumBarcode.isNullOrBlank()) {
        when (dispatchBarcodeSymbology(albumBarcode)) {
            is BarcodeSymbologyDispatch.Renderable -> {
                PressingBarcodeGlyph(rawBarcode = albumBarcode, modifier = Modifier.fillMaxWidth())
            }
            BarcodeSymbologyDispatch.Degrade -> {
                Text(
                    text = "Barcode: $albumBarcode",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = marquee,
                )
            }
        }
    }
    val albumMbid = provenance?.albumMbid
    if (!albumMbid.isNullOrBlank()) {
        Text(
            text = "MusicBrainz Release: $albumMbid",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = marquee,
        )
    }

    // Album-level tags ONLY — the seven fields below ride the
    // unanimousOrNull reducer (assembleAlbumChartaProvenance), so a value that varies
    // track-to-track is hidden automatically rather than picked from one representative
    // track. **No isrc** — it is per-recording, never an album property; it never rides
    // this carrier (see [AlbumChartaProvenance]'s own KDoc). Grouped per the same
    // tier idiom as DiscogsVerdictDetailScreen so the widened
    // Charta reads as two labeled sections, not a flat dump: RELEASE facts, then CREDITS.
    // Each row is its own non-blank-guarded, inline-literal-labeled Text — no generic
    // tag-list renderer.
    val hasReleaseTags = !provenance?.genre.isNullOrBlank() ||
        !provenance?.style.isNullOrBlank() ||
        !provenance?.country.isNullOrBlank() ||
        !provenance?.releaseDate.isNullOrBlank()
    if (hasReleaseTags) {
        AlbumChartaSectionLabel("Release")
    }
    val genre = provenance?.genre
    if (!genre.isNullOrBlank()) {
        Text(
            text = "Genre: $genre",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = marquee,
        )
    }
    val style = provenance?.style
    if (!style.isNullOrBlank()) {
        Text(
            text = "Style: $style",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = marquee,
        )
    }
    val country = provenance?.country
    if (!country.isNullOrBlank()) {
        Text(
            text = "Country: $country",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = marquee,
        )
    }
    val releaseDate = provenance?.releaseDate
    if (!releaseDate.isNullOrBlank()) {
        Text(
            text = "Released: $releaseDate",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = marquee,
        )
    }
    val hasCreditTags = !provenance?.producer.isNullOrBlank() ||
        !provenance?.engineer.isNullOrBlank() ||
        !provenance?.mixer.isNullOrBlank()
    if (hasCreditTags) {
        AlbumChartaSectionLabel("Credits")
    }
    val producer = provenance?.producer
    if (!producer.isNullOrBlank()) {
        Text(
            text = "Producer: $producer",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = marquee,
        )
    }
    val engineer = provenance?.engineer
    if (!engineer.isNullOrBlank()) {
        Text(
            text = "Engineer: $engineer",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = marquee,
        )
    }
    val mixer = provenance?.mixer
    if (!mixer.isNullOrBlank()) {
        Text(
            text = "Mixer: $mixer",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = marquee,
        )
    }
}

/**
 * In-list section label — mirrors [com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsVerdictDetailScreen]'s
 * `FieldSectionLabel` visual idiom exactly (uppercase caption, `labelSmall`,
 * `WarmWhiteAccent` at 0.7 alpha, semi-bold, 1sp tracking, `top = voxDims.spacerSm`) —
 * deliberately NOT a full [com.voxmachinaaudio.player.ui.components.VoxScreenHeader]; a
 * private sibling rather than a shared import because the two composables live in different
 * screen modules with no existing shared "section label" component (reuse
 * the concept, not a cross-module import).
 */
@Composable
private fun AlbumChartaSectionLabel(title: String) {
    val voxDims = LocalVoxDimensions.current
    Text(
        text = title.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        color = WarmWhiteAccent.copy(alpha = 0.7f),
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp,
        modifier = Modifier.fillMaxWidth().padding(top = voxDims.spacerSm, bottom = voxDims.spacerXxs),
    )
}


private val PREVIEW_FULLY_POPULATED = AlbumChartaProvenance(
    albumMbid = "f4c8b8f0-1a2b-4c3d-9e8f-1234567890ab",
    albumMedia = "Vinyl",
    albumVersion = "Deluxe Edition",
    albumCatalogNumber = "CAT-00123",
    recordLabel = "Fictional Records",
    albumBarcode = "012345678905",
    // Album-level tags only, no isrc (the type has no isrc slot at all — a structural,
    // not just render-time, proof of exclusion).
    genre = "Progressive Rock",
    style = "Symphonic Rock",
    country = "UK",
    producer = "Bob Ezrin",
    engineer = "James Guthrie",
    mixer = "James Guthrie",
    releaseDate = "1975-09-12",
)

@Preview(name = "Album Charta rows — fully populated", showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun AlbumChartaRowsFullyPopulatedPreview() {
    VoxMachinaSecundusTheme {
        AlbumChartaRows(provenance = PREVIEW_FULLY_POPULATED)
    }
}

@Preview(name = "Album Charta rows — all absent", showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun AlbumChartaRowsAllAbsentPreview() {
    VoxMachinaSecundusTheme {
        AlbumChartaRows(provenance = null)
    }
}

@Preview(name = "Album Charta rows — partial", showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun AlbumChartaRowsPartialPreview() {
    VoxMachinaSecundusTheme {
        AlbumChartaRows(
            provenance = AlbumChartaProvenance(
                albumMbid = null,
                albumMedia = "CD",
                albumVersion = null,
                albumCatalogNumber = null,
                recordLabel = "Another Label",
                albumBarcode = null,
                genre = "Ambient",
                style = null,
                country = null,
                producer = null,
                engineer = null,
                mixer = null,
                releaseDate = null,
            ),
        )
    }
}

