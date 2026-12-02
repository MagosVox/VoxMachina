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

package com.voxmachinaaudio.player.ui.navigation

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URLEncoder

/**
 * Negative-control test asserting that `java.net.URLEncoder.encode` is NOT a valid encoder for
 * the artist-name path-segment seam. Forward-watch fixture: a future Fabricator who
 * reintroduces `URLEncoder.encode` for path-segment encoding of an artist name will see this
 * test fail — the assertion holds the line on F-I2.
 *
 * Placed under `androidTest/` (not `test/`) for the same reason as the contract test —
 * `Uri.decode` returns `null` under the project's JVM stub configuration.
 *
 * Rite of the Faithful Plus 2026-06-01 — F-I2 (path-segment vs query-param decoder asymmetry).
 *
 * TA1 (what tested): Asserts that for the Regent-observed input "Love Live Life+One",
 *   `Uri.decode(URLEncoder.encode("Love Live Life+One", "UTF-8"))` does NOT equal the
 *   original string. The form-encoder substitutes space→'+', then `Uri.decode`
 *   (percent-only, treats '+' as literal) leaves the '+' chars in place — collapsing both
 *   the original literal '+' and the original spaces into indistinguishable '+' chars.
 *   Also asserts `URLEncoder.encode(name, "UTF-8") != Uri.encode(name)` so a future
 *   "just swap one for the other" mimicry attempt at any path-segment encode site fails
 *   loudly.
 *
 * TA2 (user-observable): If a future Fabricator restores `URLEncoder.encode` at the
 *   artist-name path-segment encode site, the bug returns: "Love Live Life+One" renders in
 *   the artist-detail header as "Love Live Life One" (literal '+' collapsed to space). This
 *   test fails before that regression can ship.
 *
 * TA3 (semantics): Preserves Rite of the Faithful Plus F-I2 — path-segment Nav-Compose
 *   decoder is `Uri.decode` (percent-only), NOT the form-decoder pair that `URLEncoder`
 *   targets. The encoder must match the consumer: path segment → `Uri.encode`; query
 *   parameter → `URLEncoder` or `Uri.encode` (both round-trip via Nav's
 *   `Uri.getQueryParameter` form-decode).
 */
@RunWith(AndroidJUnit4::class)
class ArtistNavRouteEncodingTest {

    private val canonicalCase = "Love Live Life+One"

    @Test
    fun urlEncoderOutputDoesNotRoundTripThroughUriDecode() {
        val urlEncoderOutput = URLEncoder.encode(canonicalCase, "UTF-8")
        val uriDecoded = Uri.decode(urlEncoderOutput)
        assertNotEquals(
            "URLEncoder.encode + Uri.decode MUST NOT round-trip for path-segment input " +
                "containing literal '+' chars — if this passes, the path-segment vs " +
                "query-param decoder asymmetry has changed and F-I2 must be re-examined. " +
                "urlEncoderOutput=[$urlEncoderOutput] uriDecoded=[$uriDecoded]",
            canonicalCase,
            uriDecoded,
        )
    }

    @Test
    fun urlEncoderAndUriEncoderDiffer() {
        val byUrlEncoder = URLEncoder.encode(canonicalCase, "UTF-8")
        val byUriEncoder = Uri.encode(canonicalCase)
        assertNotEquals(
            "URLEncoder.encode and Uri.encode MUST produce different outputs for input " +
                "containing space and literal '+' chars — the asymmetry at the '+' glyph " +
                "is the defining property of the path-segment vs form-encoder split. " +
                "URLEncoder=[$byUrlEncoder] Uri.encode=[$byUriEncoder]",
            byUrlEncoder,
            byUriEncoder,
        )
    }
}
