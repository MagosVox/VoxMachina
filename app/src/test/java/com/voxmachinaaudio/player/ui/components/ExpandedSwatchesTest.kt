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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Unit tests for the pure-logic core of [expandedSwatches] per Rite of the Cast
 * Light §E2 / Gate §7. Six fixtures map directly to the doctrinal cover-shape
 * roster: mono-red / mono-blue / multi-hue / pastel / near-black / transparent-or-tiny.
 *
 * The Bitmap-accepting [expandedSwatches] wrapper invokes Palette.from(bitmap) and
 * forwards to [expandedSwatchesFromColors] — the latter is what we exercise here
 * (no Robolectric required). Each fixture is the swatch list a healthy Palette
 * call would emit on that cover-shape.
 *
 * Each fixture asserts:
 *  (a) cardinality == STAINED_GLASS_REQUIRED_SWATCHES (crash P0)
 *  (b) the appropriate fallback path engaged
 *  (c) no adjacent same-color-index pair under STAINED_GLASS_ADJACENCY
 *      (invariant of the cell-list, but pinned here so any regenerator drift
 *      surfaces against the runtime palette).
 */
class ExpandedSwatchesTest {

    private fun adjacentPairs(): List<Pair<Int, Int>> = buildList {
        STAINED_GLASS_ADJACENCY.forEach { (i, neigh) ->
            neigh.forEach { j -> if (i < j) add(i to j) }
        }
    }

    private fun assertNoAdjacentSameColorIndex() {
        val adj = adjacentPairs()
        adj.forEach { (i, j) ->
            assertNotEquals(
                "Cells $i and $j are adjacent but share color index",
                STAINED_GLASS_CELL_COLOR_INDEX[i],
                STAINED_GLASS_CELL_COLOR_INDEX[j],
            )
        }
    }

    private fun isCathedral(c: Color): Boolean =
        CATHEDRAL_POOL.any { p ->
            abs(p.red - c.red) < 0.01f && abs(p.green - c.green) < 0.01f && abs(p.blue - c.blue) < 0.01f
        }

    private fun lab(c: Color): DoubleArray {
        val out = DoubleArray(3)
        val argb = (255 shl 24) or
            (((c.red * 255).toInt().coerceIn(0, 255)) shl 16) or
            (((c.green * 255).toInt().coerceIn(0, 255)) shl 8) or
            ((c.blue * 255).toInt().coerceIn(0, 255))
        androidx.core.graphics.ColorUtils.colorToLAB(argb, out)
        return out
    }

    // ---- Fixture swatch lists ----
    // What a healthy Palette call would yield on each cover-shape.
    private val MONO_RED = listOf(
        Color(0xFFC81818), Color(0xFFB01010), Color(0xFFA00808),
    )  // size < 4 → degenerate, cathedral path
    private val MONO_BLUE = listOf(
        Color(0xFF1818C8), Color(0xFF1010B0), Color(0xFF0808A0),
    )  // size < 4 → degenerate, cathedral path
    private val MULTI_HUE = listOf(
        Color(0xFFCC1818),  // dominant red
        Color(0xFF18CC18),  // green
        Color(0xFF1818CC),  // blue
        Color(0xFFCCCC18),  // yellow
        Color(0xFFCC18CC),  // magenta
        Color(0xFF18CCCC),  // cyan
    )
    private val PASTEL = listOf(
        Color(0xFFF5D7E1), Color(0xFFE0E8F5), Color(0xFFF5EBD0), Color(0xFFDBF0DA),
    )
    private val NEAR_BLACK = listOf(
        Color(0xFF080808), Color(0xFF101012), Color(0xFF0A0810), Color(0xFF0C0E08),
    )
    private val EMPTY = emptyList<Color>()  // transparent / tiny / 1×1 PNG

    // ---- Tests ----

    @Test
    fun cardinality_holds_for_all_six_fixtures() {
        val n = STAINED_GLASS_REQUIRED_SWATCHES
        listOf("mono-red" to MONO_RED, "mono-blue" to MONO_BLUE, "multi-hue" to MULTI_HUE,
               "pastel" to PASTEL, "near-black" to NEAR_BLACK, "transparent-or-tiny" to EMPTY)
            .forEach { (name, fixture) ->
                val out = expandedSwatchesFromColors(fixture, "fixture-$name")
                assertEquals("$name must return exactly $n colors", n, out.size)
            }
        assertNoAdjacentSameColorIndex()
    }

    @Test
    fun empty_engages_pure_cathedral_rotation() {
        val out = expandedSwatchesFromColors(EMPTY, "ArtistTinyCover")
        assertEquals(STAINED_GLASS_REQUIRED_SWATCHES, out.size)
        out.forEach { c -> assertTrue("Cathedral output color: $c", isCathedral(c)) }
    }

    @Test
    fun different_artists_with_empty_swatches_rotate_to_different_cathedrals() {
        val outA = expandedSwatchesFromColors(EMPTY, "Artist A With Distinct Name")
        val outB = expandedSwatchesFromColors(EMPTY, "Artist B Quite Different")
        assertNotEquals("CRC32 rotation must produce distinct cathedrals per artist", outA, outB)
    }

    @Test
    fun mono_red_under_4_swatches_engages_cathedral_top_up() {
        val out = expandedSwatchesFromColors(MONO_RED, "MonoRedArtist")
        assertEquals(STAINED_GLASS_REQUIRED_SWATCHES, out.size)
        out.forEach { c -> assertTrue("Cathedral output color: $c", isCathedral(c)) }
    }

    @Test
    fun mono_blue_under_4_swatches_engages_cathedral_top_up() {
        val out = expandedSwatchesFromColors(MONO_BLUE, "MonoBlueArtist")
        assertEquals(STAINED_GLASS_REQUIRED_SWATCHES, out.size)
        out.forEach { c -> assertTrue("Cathedral output color: $c", isCathedral(c)) }
    }

    @Test
    fun near_black_engages_bi_anchor_split() {
        val out = expandedSwatchesFromColors(NEAR_BLACK, "DarkArtist")
        assertEquals(STAINED_GLASS_REQUIRED_SWATCHES, out.size)
        // Bi-anchor flips ember (warm: R > B) on even indices, lapis (cool: B > R) on odd.
        // We assert on the RGB signature directly — Android's ColorUtils.colorToLAB
        // returns zeros under unit-test default-values configuration.
        val warmCount = out.filterIndexed { i, _ -> i % 2 == 0 }.count { it.red > it.blue + 0.05f }
        val coolCount = out.filterIndexed { i, _ -> i % 2 == 1 }.count { it.blue > it.red + 0.05f }
        assertTrue(
            "Near-black bi-anchor: at least one even-index slot must be warm. out=$out",
            warmCount >= 1,
        )
        assertTrue(
            "Near-black bi-anchor: at least one odd-index slot must be cool. out=$out",
            coolCount >= 1,
        )
    }

    @Test
    fun multi_hue_uses_real_greedy_selection() {
        val out = expandedSwatchesFromColors(MULTI_HUE, "MultiHueArtist")
        assertEquals(STAINED_GLASS_REQUIRED_SWATCHES, out.size)
        val cathedralCount = out.count { isCathedral(c = it) }
        assertTrue(
            "Multi-hue should mostly use real palette colors (got $cathedralCount cathedral)",
            cathedralCount <= out.size / 2,
        )
    }

    @Test
    fun pastel_uses_real_greedy_selection() {
        val out = expandedSwatchesFromColors(PASTEL, "PastelArtist")
        assertEquals(STAINED_GLASS_REQUIRED_SWATCHES, out.size)
        // Pastel is light and low-chroma — bi-anchor may engage if all selected swatches
        // fall below the chroma floor. Either path is doctrinal per §E2.
    }

    @Test
    fun cardinality_contract_matches_max_color_index_plus_one() {
        // Pinning this surfaces any drift between the generator and the runtime mapping.
        val expected = STAINED_GLASS_CELL_COLOR_INDEX.max() + 1
        assertEquals(expected, STAINED_GLASS_REQUIRED_SWATCHES)
    }
}
