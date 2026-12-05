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
import com.voxmachinaaudio.player.ui.screens.AmbientCategory
import com.voxmachinaaudio.player.ui.screens.categoryOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The scrim floor of [ambientScrimFloor]: fixed at 1 for the filmed styles, a linear fade for the rest; and the
 * source wiring that makes the host scrim, the luminous veil and its call site all take that one floor.
 */
class AmbientScrimFloorTest {

    private val filmed = setOf(
        AmbientStyle.GLASS_VIGIL,
        AmbientStyle.VESPER_SMOKE,
        AmbientStyle.SINGULARITY,
        AmbientStyle.NOOSPHERICA,
        AmbientStyle.AETHERIC_MOTES,
        AmbientStyle.LIGHTFALL,
    )

    @Test
    fun filmedStylesKeepFloorOfOneAtEveryExtension() {
        for (style in filmed) {
            for (extension in listOf(0f, 0.5f, 1f)) {
                assertEquals("$style at $extension", 1f, ambientScrimFloor(style, extension), 0f)
            }
        }
    }

    @Test
    fun filmedSetMatchesTheCinematicCategory() {
        val cinematic = AmbientStyle.entries.filter { categoryOf(it) == AmbientCategory.CINEMATIC }.toSet()
        assertEquals(filmed, cinematic)
    }

    @Test
    fun otherStylesFadeLinearlyFromOneToZero() {
        val others = AmbientStyle.entries.filter { it !in filmed }
        for (style in others) {
            assertEquals("$style at 0", 1f, ambientScrimFloor(style, 0f), 1e-6f)
            assertEquals("$style at 0.5", 0.5f, ambientScrimFloor(style, 0.5f), 1e-6f)
            assertEquals("$style at 1", 0f, ambientScrimFloor(style, 1f), 1e-6f)
        }
    }

    private fun String.lf() = replace("\r\n", "\n")

    private fun String.squash() = replace(Regex("""\s+"""), " ").trim()

    private val literalFade = Regex("""lerp\(\s*1(\.0+)?f\s*,\s*0(\.0+)?f\s*,\s*(bottomExtension|scrimExtension)\s*\)""")

    @Test
    fun hostScrimAndVeilTakeTheFloorFromTheOneFunction() {
        val host = MainSource.read("ui/components/AmbientBackground.kt").lf()
        val start = host.indexOf("internal fun ambientScrimFloor(")
        assertTrue("ambientScrimFloor must exist", start >= 0)
        val end = host.indexOf("\n}\n", start)
        assertTrue("ambientScrimFloor must close", end > start)
        val outside = host.removeRange(start, end + 3)
        assertTrue(
            "the host scrim's floor must come from ambientScrimFloor(style, bottomExtension)",
            Regex("""val\s+scrimFloor\s*=\s*ambientScrimFloor\(\s*style\s*,\s*bottomExtension\s*\)""").containsMatchIn(outside),
        )
        assertTrue(
            "the host scrim's last stop must use scrimFloor",
            Regex("""1\.0f\s+to\s+MatteBlack\.copy\(\s*alpha\s*=\s*scrimFloor\s*\)""").containsMatchIn(outside),
        )
        assertFalse("no literal fade may stand outside ambientScrimFloor", literalFade.containsMatchIn(outside))

        val veil = MainSource.read("ui/components/LuminousEffects.kt").lf()
        assertTrue("the veil must take a scrimFloor parameter", Regex("""scrimFloor\s*:\s*Float""").containsMatchIn(veil))
        assertTrue(
            "the veil's last stop must use scrimFloor",
            Regex("""1\.0f\s+to\s+MatteBlack\.copy\(\s*alpha\s*=\s*scrimFloor\s*\)""").containsMatchIn(veil),
        )
        assertFalse("the veil must not fade its last stop by a literal", literalFade.containsMatchIn(veil))
    }

    @Test
    fun theLitBackgroundCallPassesTheStyleFloor() {
        val screen = MainSource.read("ui/screens/NowPlayingScreen.kt").lf()
        val call = screen.indexOf("LuminousLitBackground(")
        assertTrue("the LuminousLitBackground call must exist", call >= 0)
        val args = screen.substring(call, screen.indexOf(')', screen.indexOf("scrimInsetPx", call)) + 1).squash()
        assertTrue(
            "the call must pass scrimFloor = ambientScrimFloor(displayedAmbientStyle, 1f - transportAlpha): $args",
            args.contains("scrimFloor = ambientScrimFloor(displayedAmbientStyle, 1f - transportAlpha)"),
        )
    }
}
