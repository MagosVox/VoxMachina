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

package com.voxmachinaaudio.player.ui.screens.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the True Badge: the convolver's status tag agrees with the switch.
 * The switch reads `checked = enabled && !isBitPerfect`; the tag must say CONVOLVING only then.
 * The cured fault: enabled while BIT_PERFECT is in force read CONVOLVING though the room was not heard.
 */
class ConvolverStatusWordTest {

    @Test
    fun enabled_and_not_bit_perfect_convolves() {
        assertEquals("CONVOLVING", convolverStatusWord(enabled = true, isBitPerfect = false))
    }

    @Test
    fun enabled_under_bit_perfect_is_disabled_the_cured_fault() {
        assertEquals("DISABLED", convolverStatusWord(enabled = true, isBitPerfect = true))
    }

    @Test
    fun not_enabled_and_not_bit_perfect_is_disabled() {
        assertEquals("DISABLED", convolverStatusWord(enabled = false, isBitPerfect = false))
    }

    @Test
    fun not_enabled_under_bit_perfect_is_disabled() {
        assertEquals("DISABLED", convolverStatusWord(enabled = false, isBitPerfect = true))
    }

    @Test
    fun status_badges_first_tag_reads_the_word_and_call_site_passes_bit_perfect() {
        val src = locateSource().readText()
        val badges = src.substringAfter("private fun StatusBadges(")
        assertTrue("StatusBadges must read convolverStatusWord(", badges.contains("convolverStatusWord("))
        assertTrue(
            "StatusBadges must be called with isBitPerfect",
            Regex("""StatusBadges\(\s*configuration\s*=\s*configuration,\s*loadedIr\s*=\s*ir,\s*isBitPerfect\s*=\s*isBitPerfect""")
                .containsMatchIn(src),
        )
    }

    private fun locateSource(): File {
        val rel = "src/main/java/com/voxmachinaaudio/player/ui/screens/dsp/ConvolverSubSection.kt"
        return listOf(File(rel), File("app/$rel")).firstOrNull { it.exists() }
            ?: error("ConvolverSubSection.kt not found from ${File(".").absolutePath}")
    }
}
