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

import androidx.compose.ui.graphics.Color
import com.voxmachinaaudio.player.ui.theme.Auramite
import com.voxmachinaaudio.player.ui.theme.AuramiteDim
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Byte-identity attestation for the [Modifier.auramiteBorderArtwork] primitive-widening
 * overload (Rite of the Witnessed Pressing, WP-I8 — Regent ruling Option 1).
 *
 * The zero-arg [Modifier.auramiteBorderArtwork] delegates to the alpha-widened overload at
 * `alpha = 1f`. This test proves the load-bearing claim underneath that delegation: at
 * `alpha = 1f`, multiplying every sweep-gradient color stop's alpha by `1f` is a proven
 * no-op — i.e. the pre-overload literal alpha stops and the post-overload
 * `literalAlpha * 1f` stops resolve to `Color`-equal values, for all eight stops.
 *
 * [androidx.compose.ui.graphics.Color] is a plain value type (packed-float wrapper, no
 * Android framework dependency) — directly comparable on the JVM without Robolectric.
 * `Brush.sweepGradient` itself is not introspectable for its internal color-stop list, so
 * this test targets the actual multiply arithmetic (`literalAlpha * a`) rather than the
 * opaque `Brush` instance — the same computation [Modifier.auramiteBorderArtwork] performs
 * per-stop, extracted verbatim from `VoxDialogBorder.kt`.
 *
 * A parallel `alpha = 0f` case is included as a sanity check that the multiply is NOT
 * a no-op in general — proving `alpha = 1f`'s no-op status is a property of `1f`
 * specifically, not of the multiply always being inert.
 */
class AuramiteBorderArtworkByteIdentityTest {

    /** The eight literal per-stop (color, alpha) pairs from `auramiteBorderArtwork`'s
     *  pre-overload body, verbatim from `VoxDialogBorder.kt`. */
    private val literalStops: List<Pair<Color, Float>> = listOf(
        Auramite to 0.85f,
        AuramiteDim to 0.35f,
        Auramite to 0.15f,
        AuramiteDim to 0.30f,
        Auramite to 0.10f,
        AuramiteDim to 0.25f,
        Auramite to 0.50f,
        Auramite to 0.85f,
    )

    /** Mirrors the overload's per-stop computation: `color.copy(alpha = literalAlpha * a)`
     *  where `a = alpha.coerceIn(0f, 1f)`. */
    private fun multipliedStops(alpha: Float): List<Color> {
        val a = alpha.coerceIn(0f, 1f)
        return literalStops.map { (color, literalAlpha) -> color.copy(alpha = literalAlpha * a) }
    }

    @Test
    fun `alpha=1f multiply is a byte-identical no-op for every stop`() {
        val expected = literalStops.map { (color, literalAlpha) -> color.copy(alpha = literalAlpha) }
        val actual = multipliedStops(1f)

        assertEquals(
            "WP-I8 byte-identity attestation: at alpha=1f every sweep-gradient stop's " +
                "multiplied alpha must equal the pre-overload literal alpha exactly — the " +
                "zero-arg auramiteBorderArtwork() delegate depends on this no-op to keep " +
                "its ~3 pre-existing call sites (CantorObscuraPanel, AlbumDetailScreen, " +
                "MemoriaeSacraeSurface) byte-unchanged.",
            expected,
            actual,
        )
    }

    @Test
    fun `alpha=0f multiply is NOT a no-op — proves the multiply is genuinely alpha-driven`() {
        val expected = literalStops.map { (color, literalAlpha) -> color.copy(alpha = literalAlpha) }
        val actual = multipliedStops(0f)

        org.junit.Assert.assertNotEquals(
            "Sanity control: alpha=0f must differ from the literal stops (all alphas zeroed) " +
                "— otherwise the alpha=1f no-op result above would be vacuous (multiply always inert).",
            expected,
            actual,
        )
        for (c in actual) {
            assertEquals(0f, c.alpha, 0f)
        }
    }

    @Test
    fun `alpha is coerced into zero-to-one before multiplying — out-of-range inputs cannot over- or under-shoot`() {
        val overOne = multipliedStops(2.5f)
        val atOne = multipliedStops(1f)
        assertEquals(
            "alpha > 1f must coerce to 1f before multiplying (same stops as alpha=1f)",
            atOne,
            overOne,
        )

        val belowZero = multipliedStops(-1f)
        val atZero = multipliedStops(0f)
        assertEquals(
            "alpha < 0f must coerce to 0f before multiplying (same stops as alpha=0f)",
            atZero,
            belowZero,
        )
    }
}
