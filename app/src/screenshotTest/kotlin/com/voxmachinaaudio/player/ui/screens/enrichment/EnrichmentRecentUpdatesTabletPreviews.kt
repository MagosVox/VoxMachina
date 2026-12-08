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

package com.voxmachinaaudio.player.ui.screens.enrichment

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState

/**
 * Evidentiary renders proving F1 (Rite of the Trued Nave, tablet-landscape
 * fix pass) — [EnrichmentRecentUpdatesScreen] wraps in
 * [com.voxmachinaaudio.player.ui.layout.ReadingColumnHost], which caps
 * the reading column at 640dp on wide canvases. A populated
 * [EnrichmentEntity] history (6–8 rows, varied applied-field sets) makes the
 * cap dramatically visible against a 1280dp canvas — the list body sits in a
 * narrow reading column, never spanning the full tablet width — alongside a
 * phone-portrait render proving the same fixture is a no-op there (the
 * column already fits the narrower canvas).
 *
 * Sibling to [MetadataArtworkTabletPreviews]'s own tablet/frame pattern —
 * hand-built fixtures, no ViewModel, `VoxDimensions.from(widthDp, heightDp)`
 * via [LocalVoxDimensions].
 *
 * `./gradlew :app:updateDebugScreenshotTest --tests "*EnrichmentRecentUpdatesTablet*"`
 */

@PreviewTest
@Preview(
    name = "EnrichmentRecentUpdates — Tablet Landscape 1280×800 (populated)",
    widthDp = 1280, heightDp = 800,
)
@Composable
private fun EnrichmentRecentUpdatesTabletLandscape() = EnrichmentRecentUpdatesFixture(1280, 800)

@PreviewTest
@Preview(
    name = "EnrichmentRecentUpdates — Phone Portrait 411×914 (populated, no-op)",
    widthDp = 411, heightDp = 914,
)
@Composable
private fun EnrichmentRecentUpdatesPhonePortrait() = EnrichmentRecentUpdatesFixture(411, 914)

@Composable
private fun EnrichmentRecentUpdatesFixture(widthDp: Int, heightDp: Int) {
    val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
    val history = recentUpdatesHistoryFixture()
    val songDisplay = recentUpdatesSongDisplayFixture()
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                EnrichmentRecentUpdatesScreen(
                    history = history,
                    rowStates = emptyMap(),
                    songDisplayFor = { songId -> songDisplay[songId] },
                    onRevertWholeSong = {},
                    onRevertField = { _, _ -> },
                    retryableRevertSongIds = emptySet(),
                    onRetryRevert = {},
                    onBack = {},
                )
            }
        }
    }
}

/** Six songId → (title, artist) pairs matching [recentUpdatesHistoryFixture]. */
private fun recentUpdatesSongDisplayFixture(): Map<Long, Pair<String, String>> = mapOf(
    1L to ("Fireheart Reprise" to "Vox Ensemble"),
    2L to ("Quiet Harbor" to "Lantern & Coal"),
    3L to ("The Ember Sessions, Pt. II" to "Vox Ensemble"),
    4L to ("Driftwood (Reprise)" to "Lantern & Coal"),
    5L to ("A Longer Title That Wanders Toward the Margin of the Reading Column" to "The Halvorsen Consort"),
    6L to ("Midnight Frequency" to "Static Harbor"),
    7L to ("Salt & Cedar" to "The Halvorsen Consort"),
)

/**
 * Seven [EnrichmentEntity] rows, varied applied-field sets — enough to prove
 * the 640dp reading-column cap holds against a 1280dp canvas without the
 * list ever spanning full-bleed.
 */
private fun recentUpdatesHistoryFixture(): List<EnrichmentEntity> = listOf(
    baseEnrichmentEntity(songId = 1L, appliedFieldsJson = """{"genre":"Ambient","isrc":"USRC17607839"}"""),
    baseEnrichmentEntity(songId = 2L, appliedFieldsJson = """{"composer":"E. Halvorsen"}"""),
    baseEnrichmentEntity(songId = 3L, appliedFieldsJson = """{"album":"The Ember Sessions","album_artist":"Vox Ensemble","year":"2019"}"""),
    baseEnrichmentEntity(songId = 4L, appliedFieldsJson = """{"art":"embedded"}"""),
    baseEnrichmentEntity(songId = 5L, appliedFieldsJson = """{"genre":"Post-Rock","composer":"E. Halvorsen","isrc":"GBUM71029604","disc":"1","track":"7"}"""),
    baseEnrichmentEntity(songId = 6L, appliedFieldsJson = """{"artist":"Static Harbor","title":"Midnight Frequency"}"""),
    baseEnrichmentEntity(songId = 7L, appliedFieldsJson = """{"genre":"Folk"}"""),
)

private fun baseEnrichmentEntity(songId: Long, appliedFieldsJson: String): EnrichmentEntity = EnrichmentEntity(
    songId = songId,
    fingerprint = "title|artist|180000",
    bitDepth = 16,
    sampleRate = 44100,
    mimeType = "audio/flac",
    fileSize = 32_000_000L,
    backupTagBlob = null,
    backupCapturedAtMs = 1_700_000_000_000L,
    appliedFieldsJson = appliedFieldsJson,
    appliedProvenanceJson = null,
    appliedAtMs = 1_700_000_500_000L,
)
