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

package com.voxmachinaaudio.player.engine.tempered

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source pins on how the fourth term's size is made (Basshead's Coda G2, the Concillium cure wave).
 *
 * TA1: scans the production sources (comments removed, as the repo's other source pins do) and asserts (a) `Tempered(` is constructed only inside `data/loudness/TemperedResolution.kt`, so no caller can
 *   build a resolution whose `upperGain` bypasses the law; (b) no `.copy(` in `app/src/main` sets `upperGain` (a `copy` on a `Tempered` is the other way to set it past the law).
 * TA2: the upper-band raise the listener hears, and the figure the readout states for it, are always the resolver's: nothing in the engine, the service or the lane can raise the treble by a size the law did not give.
 * TA3: campaign doc §2 L1/L2 (the size is a function of the lift's modelled loudness alone, the clamp only reduces), §7 I5, I7 (displayed = applied).
 */
class TemperedUpperGainSourcePinTest {

    private val sourceRel = "src/main/java/com/voxmachinaaudio/player"

    private fun mainRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(File(dir, "app/$sourceRel"), File(dir, sourceRel))) if (candidate.isDirectory) return candidate
            dir = dir.parentFile
        }
        error("source root not found")
    }

    private fun stripComments(text: String): String = text.replace("\r\n", "\n")
        .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("//[^\n]*"), "")

    private fun sources(): Map<String, String> {
        val root = mainRoot()
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.associate { it.relativeTo(root).path.replace('\\', '/') to stripComments(it.readText()) }
    }

    @Test
    fun `Tempered is constructed only inside TemperedResolution kt`() {
        val construct = Regex("(?<![A-Za-z0-9_])Tempered\\(")
        val files = sources()
        assertTrue("the resolver file exists", files.containsKey("data/loudness/TemperedResolution.kt"))
        assertTrue("the resolver constructs it", construct.containsMatchIn(files.getValue("data/loudness/TemperedResolution.kt")))
        val offenders = files.filter { (name, text) -> name != "data/loudness/TemperedResolution.kt" && construct.containsMatchIn(text) }.keys
        assertTrue("Tempered( is constructed outside TemperedResolution.kt in: $offenders", offenders.isEmpty())
    }

    @Test
    fun `no copy in production sets upperGain`() {
        val copyWithGain = Regex("\\.copy\\([^)]{0,600}upperGain", RegexOption.DOT_MATCHES_ALL)
        val offenders = sources().filter { (_, text) -> copyWithGain.containsMatchIn(text) }.keys
        assertTrue("a .copy( that sets upperGain occurs in: $offenders", offenders.isEmpty())
    }
}
