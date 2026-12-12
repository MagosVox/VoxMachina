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

package com.voxmachinaaudio.player.ui.screens.eq

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import com.voxmachinaaudio.player.ui.theme.VoxTypography
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The widest signed dB figures fit their fixed cells on one line.
 *
 * TA1: each case lays the widest figure out at the app's typography with tabular numerals, on one line with no
 *   wrapping, and asserts its width is within the cell's width: the 64 dp gain cells (bodyMedium, "\u221212.0 dB" and
 *   "+12.0 dB"), the 64 dp balance cell (bodySmall, "\u221224.0 dB"), and the 56 dp band cells at their own styles.
 *   TA2: the cell widths are written here from the layout contract, not read from the code under test. NOT covered:
 *   a font that fails to load under Robolectric falls back to a system face, so the widths are those of whichever
 *   face the test run resolved; the glyph-level fit on a device is a look-build check.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FigureCellWidthTest {

    @get:Rule
    val rule = createComposeRule()

    private val minus = "\u2212"

    private class Case(val label: String, val text: String, val style: TextStyle, val cellDp: Float)

    private fun measure(cases: List<Case>): List<Pair<Case, Float>> {
        val out = mutableListOf<Pair<Case, Float>>()
        rule.setContent {
            val measurer = rememberTextMeasurer()
            val density = LocalDensity.current
            for (c in cases) {
                val r = measurer.measure(c.text, c.style, softWrap = false, maxLines = 1)
                check(r.lineCount == 1) { "${c.label} lays out on one line" }
                out += c to with(density) { r.size.width.toDp().value }
            }
        }
        rule.waitForIdle()
        return out
    }

    @Test
    fun widestFiguresFitTheirFixedCells() {
        val t = VoxTypography
        val tnum = { s: TextStyle -> s.copy(fontFeatureSettings = "tnum") }
        val results = measure(
            listOf(
                Case("gain cell -12.0 dB", "${minus}12.0 dB", tnum(t.bodyMedium), 64f),
                Case("gain cell +12.0 dB", "+12.0 dB", tnum(t.bodyMedium), 64f),
                Case("balance cell -24.0 dB", "${minus}24.0 dB", tnum(t.bodySmall), 64f),
                Case("band header gain -12.0", "${minus}12.0", tnum(t.bodyMedium), 56f),
                Case("band header gain -12.0 dB bodySmall", "${minus}12.0 dB", tnum(t.bodySmall), 50f),
                Case("band header gain -12.0 dB labelSmall", "${minus}12.0 dB", tnum(t.labelSmall), 56f),
                Case("system face -12.0 dB", "${minus}12.0 dB", tnum(t.bodyMedium).copy(fontFamily = FontFamily.Default), 999f),
            ),
        )
        println("FigureCellWidthTest widths: " + results.joinToString { (c, w) -> "${c.label}=$w/${c.cellDp}" })
        assertEquals(7, results.size)
        val outfit = results.first { it.first.label == "gain cell -12.0 dB" }.second
        val system = results.first { it.first.label == "system face -12.0 dB" }.second
        println("FigureCellWidthTest outfit=$outfit system=$system")
        assertTrue("the Outfit face did not load (it measures like the system face)", outfit != system)
        for ((c, w) in results) {
            assertTrue("${c.label}: measured $w dp is not positive", w > 0f)
            assertTrue("${c.label}: \"${c.text}\" needs $w dp, the cell is ${c.cellDp} dp", w <= c.cellDp)
        }
    }
}
