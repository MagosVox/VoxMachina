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

import com.voxmachinaaudio.player.data.lyrics.MainSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pins for the shared switch, fader and hairline slider draw, and for the true minus in signed dB figures. Only
 * production sources under src/main are scanned (comments stripped, so prose may name a symbol; tests are never read).
 *
 * - No file but VoxSwitch.kt and the debug harness (ui/verse/VerseHarness.kt) calls Material's Switch directly.
 * - No file but VoxFader.kt and the debug harness calls Material's Slider directly.
 * - The old per-call-site switch palette (VoxSwitchColors) is gone and nothing calls voxSwitchColors.
 * - HairlineSlider.kt draws for BandControls.kt, EqDialogs.kt and NowPlayingScreen.kt.
 * - The decibel formatters in ui/util/DecibelFormat.kt swap the hyphen minus for U+2212 under Locale.ROOT.
 * - The seek bar takes the cover's colours from rememberCoverThreadColours and passes them as coverColours.
 */
class VoxSwitchFaderSourcePinTest {

    private fun code(text: String): String =
        text.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\\n]*"), "")

    private fun main(rel: String): String = code(MainSource.read(rel))

    /** A bare call token: not preceded by an identifier character or a dot, so VoxSwitch( and toggleSwitch( do not match. */
    private fun bareCall(name: String) = Regex("(?<![A-Za-z0-9_.])" + name + "\\s*\\(")

    @Test
    fun `no production file calls Switch directly except VoxSwitch and the debug harness`() {
        val allowed = setOf("ui/components/VoxSwitch.kt", "ui/verse/VerseHarness.kt")
        val offenders = MainSource.all()
            .filter { (path, text) -> path !in allowed && bareCall("Switch").containsMatchIn(code(text)) }
            .map { it.first }
        assertTrue("direct Switch( call outside VoxSwitch.kt / VerseHarness.kt: $offenders", offenders.isEmpty())
    }

    @Test
    fun `no production file calls Slider directly except VoxFader and the debug harness`() {
        val allowed = setOf("ui/components/VoxFader.kt", "ui/verse/VerseHarness.kt")
        val offenders = MainSource.all()
            .filter { (path, text) -> path !in allowed && bareCall("Slider").containsMatchIn(code(text)) }
            .map { it.first }
        assertTrue("direct Slider( call outside VoxFader.kt / VerseHarness.kt: $offenders", offenders.isEmpty())
    }

    @Test
    fun `the bare-call matcher separates Switch and Slider from their wrappers and helpers`() {
        val sw = bareCall("Switch")
        assertTrue(sw.containsMatchIn("    Switch(checked = x)"))
        assertTrue(sw.containsMatchIn("{ Switch (checked = x) }"))
        assertFalse(sw.containsMatchIn("VoxSwitch(checked = x)"))
        assertFalse(sw.containsMatchIn("toggleSwitch(x)"))
        assertFalse(sw.containsMatchIn("SwitchDefaults.colors()"))
        val sl = bareCall("Slider")
        assertTrue(sl.containsMatchIn("    Slider(value = v)"))
        assertFalse(sl.containsMatchIn("VoxFader(value = v)"))
        assertFalse(sl.containsMatchIn("SliderDefaults.colors()"))
        assertFalse(sl.containsMatchIn("setTemperedSlider(1)"))
    }

    @Test
    fun `the old switch palette file is gone and nothing calls it`() {
        val root = MainSource.all().map { it.first }
        assertFalse("VoxSwitchColors.kt still present", root.any { it.endsWith("VoxSwitchColors.kt") })
        val offenders = MainSource.all().filter { (_, text) -> code(text).contains("voxSwitchColors") }.map { it.first }
        assertTrue("voxSwitchColors still referenced: $offenders", offenders.isEmpty())
    }

    @Test
    fun `the hairline slider draw is called from the band controls, the EQ dialogs and the player`() {
        assertTrue(main("ui/components/HairlineSlider.kt").contains("fun DrawScope.drawHairlineSlider("))
        for (rel in listOf("ui/screens/eq/BandControls.kt", "ui/screens/eq/EqDialogs.kt", "ui/screens/NowPlayingScreen.kt")) {
            assertTrue("$rel does not call drawHairlineSlider(", main(rel).contains("drawHairlineSlider("))
        }
    }

    @Test
    fun `the decibel formatters swap the hyphen minus for a true minus under a fixed locale`() {
        val src = main("ui/util/DecibelFormat.kt")
        assertTrue("formatDb present", src.contains("fun formatDb("))
        assertTrue("formatSignedDb present", src.contains("fun formatSignedDb("))
        assertTrue("the minus constant is U+2212", Regex("MINUS_SIGN\\s*=\\s*'\\\\u2212'").containsMatchIn(src))
        assertTrue("formatDb replaces the hyphen with it", Regex("replace\\('-', MINUS_SIGN\\)").containsMatchIn(src))
        assertTrue("formatDb is locale-fixed", src.contains("Locale.ROOT"))
        assertTrue("formatSignedDb goes through formatDb", Regex("fun formatSignedDb\\(db: Double\\)[^}]*formatDb\\(").containsMatchIn(src))
        val eq = main("ui/screens/eq/EqFormatUtils.kt")
        assertTrue("formatGain present", eq.contains("fun formatGain("))
        assertTrue("formatGain goes through formatDb", eq.substringAfter("fun formatGain(").substringBefore("}").contains("formatDb("))
    }

    @Test
    fun `the hairline slider draw takes one dimmed flag and the fader draws a mark at every step`() {
        val sig = main("ui/components/HairlineSlider.kt").replace(Regex("\\s+"), " ")
        assertTrue("dimmed parameter", Regex("fun DrawScope\\.drawHairlineSlider\\([^)]*dimmed: Boolean = false").containsMatchIn(sig))
        for (gone in listOf("dimWhenDisabled", "showCentreMark")) {
            assertFalse("$gone parameter still present", Regex("fun DrawScope\\.drawHairlineSlider\\([^)]*$gone").containsMatchIn(sig))
        }
        assertFalse("step-mark spacing guard", main("ui/components/VoxFader.kt").contains("StepMarkMinSpacing"))
    }

    @Test
    fun `the seek bar takes the cover colours and in Luminous blends to the thread light`() {
        val src = main("ui/screens/NowPlayingScreen.kt")
        val body = src.substringAfter("private fun ElegantSlider(")
        val canvas = body.substringAfter("Canvas(modifier = Modifier.fillMaxSize())").substringBefore("drawHairlineSlider(")
        assertTrue("coverColours is optional", Regex("coverColours: IntArray\\? = null").containsMatchIn(body))
        assertTrue("threadLight is optional", Regex("threadLight: LuminousLight\\? = null").containsMatchIn(body))
        assertTrue("no light draws the cover colour", Regex("if \\(threadLight == null\\) \\{\\s*cover\\s*\\}").containsMatchIn(canvas))
        assertTrue("the thread colour is read from the light inside the canvas", canvas.contains("threadLight.colours.mix("))
        assertTrue("the cover colour blends to the lifted thread colour", canvas.contains("lerpColor(cover, lit, threadBlend()"))
        assertTrue("the fill colour is handed to the draw", body.substringAfter("drawHairlineSlider(").take(200).contains("color = fillColor"))
        val call = src.substringAfter("ElegantSlider(positionMs = positionMs").substringBefore("threadBlend = {")
        assertTrue("the call site reads the cover colours", src.contains("val seekCoverColours = rememberCoverThreadColours("))
        assertTrue("the call site passes coverColours", call.contains("coverColours = seekCoverColours"))
        assertTrue("the call site passes luminousLight", call.contains("threadLight = luminousLight"))
    }
}
