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

import androidx.compose.animation.core.EaseInOutSine
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.TweenSpec
import com.voxmachinaaudio.player.data.lyrics.MainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Luminous Immersion, G3 -- the shared breath of the settings Witness glyph and the entry chevron
 * (R2; invariant P9): the hoisted spec carries the glyph's values UNCHANGED, and both users read it.
 *
 * The spec object is plain Compose animation data (no composition needed), so its values are asserted by running
 * code. That the two composables USE it is a structural pin (they cannot be composed in this source set).
 */
class WitnessBreathSpecTest {

    private fun String.lf() = replace("\r\n", "\n")

    private fun String.noComments(): String =
        lines().filter { !it.trim().startsWith("//") && !it.trim().startsWith("*") && !it.trim().startsWith("/*") }.joinToString("\n")

    /**
     * TA1 (what tested): `WitnessBreath` holds the constants 900 ms, alpha 0.55 to 1.0, scale 1.0 to 1.25; its
     *   `spec` is an infinite-repeatable of a `TweenSpec` of 900 ms with `EaseInOutSine` and `RepeatMode.Reverse`
     *   (a 1.8 s period). The values are the ones the glyph carried before the hoist (the glyph's KDoc and the
     *   Witnessing G2 spec: 0.55 floor, 1.25 lift, EaseInOutSine, 900 ms reversed).
     * TA2 (user-observable): the entry chevron and the data-submission glyph breathe at the same rate, depth and
     *   lift; the glyph looks as it did before the chevron existed.
     * TA3 (semantics): P9 / R2 ("glows as the settings glyph does"; the glyph's values unchanged). NOT covered:
     *   the rendered animation (infinite animations are cancelled by the Compose test rule and run only on a
     *   device).
     */
    @Test
    fun theSharedSpecCarriesTheGlyphsValues() {
        assertEquals(900, WitnessBreath.HALF_PERIOD_MS)
        assertEquals(0.55f, WitnessBreath.ALPHA_MIN, 0f)
        assertEquals(1.0f, WitnessBreath.ALPHA_MAX, 0f)
        assertEquals(1.0f, WitnessBreath.SCALE_MIN, 0f)
        assertEquals(1.25f, WitnessBreath.SCALE_MAX, 0f)
        val spec = WitnessBreath.spec
        assertEquals(RepeatMode.Reverse, spec.repeatMode)
        val tween = spec.animation as TweenSpec<Float>
        assertEquals(900, tween.durationMillis)
        assertEquals(0, tween.delay)
        assertSame(EaseInOutSine, tween.easing)
    }

    /**
     * TA1 (what tested): (structural) `rememberWitnessBreath` builds BOTH floats on one `rememberInfiniteTransition`
     *   from the shared constants and the one `WitnessBreath.spec` (co-phased); `WitnessGlyph`
     *   (`SettingsOutputSection.kt`) and `LuminousChevron` (`LuminousChrome.kt`) each call `rememberWitnessBreath(`,
     *   and neither declares its own `infiniteRepeatable`, `EaseInOutSine`, `RepeatMode`, `0.55f` or `1.25f`;
     *   the chevron reads the values inside its `graphicsLayer` lambda (no recomposition per frame).
     * TA2 (user-observable): see the first test; one definition of the breath, so the two can never drift apart.
     * TA3 (semantics): P9 / R2. NOT covered: composition (no Compose test dependency in this source set).
     */
    @Test
    fun bothUsersReadTheSharedSpec_andNeitherKeepsACopy() {
        val breath = MainSource.read("ui/components/WitnessBreath.kt").lf()
        val remember = breath.substringAfter("internal fun rememberWitnessBreath(")
        assertEquals("one transition", 1, Regex("""rememberInfiniteTransition\(""").findAll(remember).count())
        assertEquals("both floats use the one spec", 2, Regex("""animationSpec = WitnessBreath\.spec""").findAll(remember).count())
        assertTrue(remember.contains("initialValue = WitnessBreath.ALPHA_MIN") && remember.contains("targetValue = WitnessBreath.ALPHA_MAX"))
        assertTrue(remember.contains("initialValue = WitnessBreath.SCALE_MIN") && remember.contains("targetValue = WitnessBreath.SCALE_MAX"))

        val glyphFile = MainSource.read("ui/screens/settings/SettingsOutputSection.kt").lf()
        val glyph = glyphFile.substringAfter("internal fun WitnessGlyph(").substringBefore("internal fun WitnessFlourish(").noComments()
        val chevron = MainSource.read("ui/components/LuminousChrome.kt").lf()
            .substringAfter("internal fun LuminousChevron(").substringBefore("private val TOUCH_FLOOR").noComments()
        for ((name, text) in listOf("WitnessGlyph" to glyph, "LuminousChevron" to chevron)) {
            assertTrue("$name calls the shared breath", text.contains("rememberWitnessBreath("))
            for (own in listOf("infiniteRepeatable", "EaseInOutSine", "RepeatMode", "0.55f", "1.25f", "rememberInfiniteTransition")) {
                assertFalse("$name keeps no copy ($own)", text.contains(own))
            }
        }
        assertEquals("the chevron reads the values in its graphicsLayer", 3, Regex("""breath\.(alpha|scale)\.value""").findAll(chevron).count())
        assertTrue(chevron.contains(".graphicsLayer {"))
        assertFalse("no by-delegated read that would recompose per frame", chevron.contains("by breath"))
    }
}
