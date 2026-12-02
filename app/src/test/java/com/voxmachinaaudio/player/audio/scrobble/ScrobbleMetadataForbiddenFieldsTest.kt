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

package com.voxmachinaaudio.player.audio.scrobble

import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * D2 trip-wire test for [ScrobbleMetadata] — Rite of the Wider Witness.
 *
 * [ScrobbleMetadata] is a consumer-bound carrier for scrobble submission payloads
 * (Last.fm + ListenBrainz). Per the D2 KDoc, the carrier holds ONLY identity-resolution
 * fields. The five Wider Witness axes (`genre`, `composer`, `compilation`, `bpm`,
 * `initialKey`) are forbidden — scrobble services do their own catalog enrichment
 * server-side.
 *
 * **Test pattern:** `toString()`-parse on a `ScrobbleMetadata(...)` instance. Kotlin
 * data class default `toString()` lists every property; if any forbidden field name
 * ever appears, this test fails. Mirrors [com.voxmachinaaudio.player.data.SongDomainExclusionTest].
 */
class ScrobbleMetadataForbiddenFieldsTest {

    @Test
    fun scrobbleMetadata_toString_does_not_carry_any_of_the_five_wider_witness_fields() {
        val sm = ScrobbleMetadata(
            artist = "Artist",
            trackTitle = "Title",
            album = "Album",
            albumArtist = "Album Artist",
            durationMs = 240_000L,
            trackNumber = 3,
            mbid = null,
        )
        val rendered = sm.toString()
        val forbidden = listOf("genre=", "composer=", "compilation=", "bpm=", "initialKey=")
        for (token in forbidden) {
            assertFalse(
                "D2 violation: ScrobbleMetadata.toString() carries forbidden Wider Witness " +
                    "field '$token' — see Rite of the Wider Witness D2 / ScrobbleMetadata KDoc",
                rendered.contains(token),
            )
        }
    }
}
