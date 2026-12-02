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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Rite of the Single Aperture — G1 §5 item 6.
 *
 * Witnesses I-SA-13 (`inline` modifier preserved on both overloads). Live evidence
 * of non-local return at Mp3Extractor.kt:263 (`peekApeV2ForBpmAndKey` uses
 * `return@withPfdInput null`); both overloads MUST be `inline` so blocks that use
 * non-local return continue to compile.
 */
class SingleApertureInlineLockTest {

    @Test
    fun both_with_pfd_input_overloads_carry_inline_fun_modifier() {
        val source = readExtractorContextSource()
        val inlineDecls = countOccurrences(
            source,
            "inline fun <R> ExtractorContext.withPfdInput(",
        )
        assertEquals(
            "ExtractorContext.kt must declare exactly two `inline fun <R> " +
                "ExtractorContext.withPfdInput(` overloads (legacy + Single Aperture). " +
                "Found: $inlineDecls",
            2, inlineDecls,
        )
    }

    private fun readExtractorContextSource(): String {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val rel = "src/main/java/com/voxmachinaaudio/player/data/extractors/ExtractorContext.kt"
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, "app/$rel"), File(dir, rel))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("ExtractorContext.kt not found from CWD=$cwd")
    }

    private fun countOccurrences(s: String, needle: String): Int {
        var count = 0
        var idx = 0
        while (true) {
            val next = s.indexOf(needle, idx)
            if (next < 0) break
            count++
            idx = next + needle.length
        }
        return count
    }
}
