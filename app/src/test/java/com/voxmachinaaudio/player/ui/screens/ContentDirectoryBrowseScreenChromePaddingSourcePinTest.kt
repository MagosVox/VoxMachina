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


package com.voxmachinaaudio.player.ui.screens

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The right padding of a gathered list follows the order the list is gathered in and its size, never
 * the transient gathering or re-sorting state, so the rows do not shift when a re-sort hides the
 * letter sidebar and scrollbar for a moment. A running re-sort is too brief to observe in a UI test,
 * so the derivation is pinned in the comment-stripped screen source.
 */
class ContentDirectoryBrowseScreenChromePaddingSourcePinTest {

    private val src: String by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val f = File(dir, "app/src/main/java/com/voxmachinaaudio/player/ui/screens/ContentDirectoryBrowseScreen.kt")
            if (f.exists()) return@lazy f.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }.joinToString("\n")
            dir = dir.parentFile
        }
        error("ContentDirectoryBrowseScreen.kt not found")
    }

    private fun definition(name: String): String {
        val start = src.indexOf("val $name =")
        assertTrue("$name not found", start >= 0)
        return src.substring(start, src.indexOf('\n', start))
    }

    @Test
    fun `the end padding does not depend on the gathering or re-sorting state`() {
        for (name in listOf("sidebarPadding", "scrollbarPadding")) {
            val line = definition(name)
            assertTrue(line, !line.contains("gathering") && !line.contains("sortingGathered"))
            assertTrue("keyed to the order of the list held, so a re-sort within one order class keeps it: $line", line.contains("heldOrdering?.order"))
        }
    }

    @Test
    fun `the overlays themselves hide while gathering or re-sorting`() {
        val line = definition("chromeOrder")
        assertTrue(line, line.contains("!gathering") && line.contains("!sortingGathered"))
    }

    @Test
    fun `the list's end padding is taken from those two flags`() {
        val at = src.indexOf("contentPadding = PaddingValues(")
        assertTrue(at >= 0)
        val window = src.substring(at, at + 260)
        assertTrue(window, window.contains("sidebarPadding -> 24.dp") && window.contains("scrollbarPadding -> 14.dp"))
    }
}
