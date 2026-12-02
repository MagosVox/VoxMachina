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

package com.voxmachinaaudio.player.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source pin for the home-screen widget's share of the font-scale pin — Rite of the Raised
 * Throne, Gate 1 reopen, campaign §14 (Regent ruling 2026-09-29); Geometric Canon Amendment V;
 * `registry.L8`.
 *
 * ## TA1 (what is tested)
 * The three Lesser Witness widget layouts (`res/layout/widget_lesser_witness*.xml`) declare
 * every `android:textSize` in **dp**, never `sp`. The widget inflates as `RemoteViews` in the
 * LAUNCHER's process, beyond the reach of `MainActivity`'s `Configuration.fontScale` pin, so
 * dp — the one unit the OS "Font size" setting cannot scale — is the widget's pin. The test is
 * a source scan (the JVM cannot inflate the launcher's views); it also guards its own vacuity
 * by requiring each text-bearing layout to declare a known count of text sizes.
 *
 * ## TA2 (user-observable behaviour protected)
 * A listener who raises the OS "Font size" sees the widget's title, artist, badge and aphorism
 * at their design size, exactly as the Engine's own screens. Font size stays the way it is.
 *
 * ## TA3 (semantics preserved)
 * - Geometric Canon Amendment V — the ruling is unscoped; no Engine text surface follows the
 *   OS font scale, in-process or out.
 * - `registry.L8` — the pin's two roots (Activity context, widget layouts) are both named there.
 * - `test_attestation_charter.md` TA1/TA2/TA3 declared per test.
 */
class LesserWitnessWidgetTextSizePinTest {

    private val layoutDir: File = listOf("src/main/res/layout", "app/src/main/res/layout")
        .map(::File).first { it.isDirectory }

    /** Layout → the number of `android:textSize` declarations it is known to carry. */
    private val textBearingLayouts = mapOf(
        "widget_lesser_witness.xml" to 4,
        "widget_lesser_witness_slab.xml" to 4,
        "widget_lesser_witness_tall.xml" to 4,
    )

    private val textSizeAttr = Regex("""android:textSize="([^"]+)"""")

    @Test
    fun everyWidgetTextSizeIsDeclaredInDpNeverSp() {
        textBearingLayouts.forEach { (name, expectedCount) ->
            val src = File(layoutDir, name).readText()
            val sizes = textSizeAttr.findAll(src).map { it.groupValues[1] }.toList()
            assertEquals("$name must declare exactly $expectedCount text sizes (vacuity guard)", expectedCount, sizes.size)
            sizes.forEach { size ->
                assertTrue("$name: text size '$size' must be in dp (the OS font scale cannot reach dp)", size.endsWith("dp"))
                assertTrue("$name: text size '$size' must not be in sp", !size.endsWith("sp"))
            }
        }
    }

    @Test
    fun theStripLayoutCarriesNoTextAtAll() {
        val src = File(layoutDir, "widget_lesser_witness_strip.xml").readText()
        assertEquals("the strip bucket is transport-only; a text size here would need the dp pin too", 0, textSizeAttr.findAll(src).count())
    }

    @Test
    fun everySpUsageSuppressionIsDeliberate_oneMarkerPerTextSize() {
        textBearingLayouts.forEach { (name, expectedCount) ->
            val src = File(layoutDir, name).readText()
            assertEquals(
                "$name: each dp text size carries its tools:ignore=\"SpUsage\" marker",
                expectedCount,
                // Attribute occurrences only — the layout's header comment names the marker in prose.
                Regex("""^\s*tools:ignore="SpUsage"""", RegexOption.MULTILINE).findAll(src).count(),
            )
        }
    }
}
