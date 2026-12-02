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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of the Gilded Lineage Phase 2 — Attestation (closure pass): T-I3 coverage.
 *
 * Spec T-I3 mandates: scan-walker discovers file with no MS-seed, file has empty witnesses
 * → persisted entity has `title=stem`, `artist="<unknown>"`, `album="<unknown>"`.
 *
 * The full [MediaAnnalist.buildEntity] requires Android [android.content.Context] for the
 * `contentResolver.openFileDescriptor` call path, so its FS-walker blank-guard cannot run
 * pure-JVM. The closure pass extracted the `?:` cascade into pure-Kotlin
 * [applyBuildEntityBlankGuard] so this test surface can reach the contract directly.
 *
 * Byte-identity contract: empty-string is non-null and survives unchanged (the cascade uses
 * `?:`, not `takeUnless { isBlank() } ?: …` — matching the pre-extraction behavior verbatim
 * per T-I1 / T-I7).
 */
class MediaAnnalistBuildEntityBlankGuardTest {

    private fun meta(
        title: String? = null,
        artist: String? = null,
        album: String? = null,
    ) = TrackMetadata(
        title = title,
        artist = artist,
        album = album,
        durationMs = 0L,
        mimeType = "audio/flac",
        bitDepth = null,
        sampleRate = null,
    )

    @Test
    fun t_i3_null_meta_title_yields_stem() {
        val (title, _, _) = applyBuildEntityBlankGuard(meta(title = null), "track-stem")
        assertEquals("track-stem", title)
    }

    @Test
    fun t_i3_null_meta_artist_yields_unknown() {
        val (_, artist, _) = applyBuildEntityBlankGuard(meta(artist = null), "track-stem")
        assertEquals("<unknown>", artist)
    }

    @Test
    fun t_i3_null_meta_album_yields_unknown() {
        val (_, _, album) = applyBuildEntityBlankGuard(meta(album = null), "track-stem")
        assertEquals("<unknown>", album)
    }

    @Test
    fun t_i3_non_null_meta_title_preserved() {
        val (title, _, _) = applyBuildEntityBlankGuard(meta(title = "Real Title"), "track-stem")
        assertEquals("Real Title", title)
    }

    @Test
    fun t_i3_non_null_meta_artist_preserved() {
        val (_, artist, _) = applyBuildEntityBlankGuard(meta(artist = "Real Artist"), "track-stem")
        assertEquals("Real Artist", artist)
    }

    @Test
    fun t_i3_non_null_meta_album_preserved() {
        val (_, _, album) = applyBuildEntityBlankGuard(meta(album = "Real Album"), "track-stem")
        assertEquals("Real Album", album)
    }

    /**
     * Byte-identity discipline: empty-string is non-null and survives verbatim. The
     * `applyBuildEntityBlankGuard` cascade uses `?:`, not blank-guarding — matching the
     * pre-extraction `meta.title ?: stem` semantics at MediaAnnalist:533-535. If this
     * behavior ever changes, both the helper AND its KDoc must be updated together.
     */
    @Test
    fun t_i3_empty_string_meta_title_survives_as_empty() {
        val (title, artist, album) = applyBuildEntityBlankGuard(
            meta(title = "", artist = "", album = ""),
            "track-stem",
        )
        assertEquals("", title)
        assertEquals("", artist)
        assertEquals("", album)
    }
}
