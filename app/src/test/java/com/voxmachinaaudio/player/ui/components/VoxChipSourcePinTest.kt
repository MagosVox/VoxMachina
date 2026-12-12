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
 * Source pins for the chamfered chip, badge and mode-card frames. Only production sources under src/main are scanned
 * (comments stripped, so prose may name a symbol; tests are never read).
 *
 * - No file but VoxChip.kt and the debug harness (ui/verse/VerseHarness.kt) calls Material's FilterChip directly.
 * - VoxChip.kt frames the chip with CutCornerShape and no rounded shape.
 * - StatusBadge.kt uses no RoundedCornerShape and no drawRoundRect (its outline is drawn from the shape).
 * - ModeCard (ResamplerSubSection.kt) uses CutCornerShape and no RoundedCornerShape.
 */
class VoxChipSourcePinTest {

    private fun code(text: String): String =
        text.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\\n]*"), "")

    private fun main(rel: String): String = code(MainSource.read(rel))

    @Test
    fun `no production file calls FilterChip directly except VoxChip and the debug harness`() {
        val allowed = setOf("ui/components/VoxChip.kt", "ui/verse/VerseHarness.kt")
        val offenders = MainSource.all()
            .filter { (path, text) -> path !in allowed && code(text).contains("FilterChip(") }
            .map { it.first }
        assertTrue("direct FilterChip( call outside VoxChip.kt / VerseHarness.kt: $offenders", offenders.isEmpty())
    }

    @Test
    fun `VoxChip frames the chip with a cut corner and no rounded shape`() {
        val src = main("ui/components/VoxChip.kt")
        assertTrue("CutCornerShape(4.dp)", src.contains("CutCornerShape(4.dp)"))
        assertFalse("RoundedCornerShape", src.contains("RoundedCornerShape"))
        assertTrue("wraps FilterChip exactly once", Regex("FilterChip\\(").findAll(src).count() == 1)
    }

    @Test
    fun `VoxChip draws a disabled selected chip apart from a disabled unselected one`() {
        val src = main("ui/components/VoxChip.kt").replace(Regex("\\s+"), "")
        // disabled selected: warm outline 0.35 and container 0.04; disabled unselected: grey outline at 0.8, transparent.
        assertTrue("disabled-selected outline", src.contains("selected->WarmWhiteAccent.copy(alpha=0.35f)"))
        assertTrue("disabled-unselected outline", src.contains("ChipRestingOutline.copy(alpha=0.8f)"))
        assertTrue("disabled-selected container", src.contains("disabledSelectedContainerColor=WarmWhiteAccent.copy(alpha=0.04f)"))
        assertTrue("disabled-unselected container", src.contains("disabledContainerColor=Color.Transparent"))
    }

    @Test
    fun `the output settings section draws no rounded selector`() {
        val src = main("ui/screens/settings/SettingsOutputSection.kt")
        assertFalse("RoundedCornerShape in SettingsOutputSection", src.contains("RoundedCornerShape"))
        assertTrue("ReplayGain selectors are VoxChip", Regex("VoxChip\\(").findAll(src).count() >= 2)
    }

    @Test
    fun `StatusBadge is chamfered and its outline is drawn from the shape`() {
        val src = main("ui/components/StatusBadge.kt")
        assertTrue("CutCornerShape(3.dp)", src.contains("CutCornerShape(3.dp)"))
        assertFalse("RoundedCornerShape", src.contains("RoundedCornerShape"))
        assertFalse("drawRoundRect", src.contains("drawRoundRect"))
        assertTrue("drawOutline", src.contains("drawOutline"))
    }

    @Test
    fun `ModeCard region is chamfered with no rounded shape`() {
        val src = main("ui/screens/dsp/ResamplerSubSection.kt")
        val start = src.indexOf("fun ModeCard(")
        assertTrue("ModeCard found", start >= 0)
        val end = src.indexOf("\n}\n", start)
        assertTrue("ModeCard end found", end > start)
        val region = src.substring(start, end)
        assertTrue("CutCornerShape(4.dp)", region.contains("CutCornerShape(4.dp)"))
        assertFalse("RoundedCornerShape in ModeCard", region.contains("RoundedCornerShape"))
    }
}
