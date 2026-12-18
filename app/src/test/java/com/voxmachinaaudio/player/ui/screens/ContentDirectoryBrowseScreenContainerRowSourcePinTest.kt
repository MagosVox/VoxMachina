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

/** A container row's title scrolls while its list rests, as a track row's title does; the pin reads the screen source. */
class ContentDirectoryBrowseScreenContainerRowSourcePinTest {

    private val src: String by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val f = File(dir, "app/src/main/java/com/voxmachinaaudio/player/ui/screens/ContentDirectoryBrowseScreen.kt")
            if (f.exists()) return@lazy f.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }.joinToString("\n")
            dir = dir.parentFile
        }
        error("ContentDirectoryBrowseScreen.kt not found")
    }

    @Test
    fun `the container row marquees its title only while the list rests`() {
        val row = src.substring(src.indexOf("private fun ContainerRow("))
        val body = row.substring(0, row.indexOf("\n}\n"))
        assertTrue(body.contains("marqueeActive: Boolean"))
        assertTrue(body.contains("if (marqueeActive) Modifier.basicMarquee(iterations = Int.MAX_VALUE) else Modifier"))
        assertTrue("the title stays on one line", body.contains("maxLines = 1"))
    }

    @Test
    fun `every container row is given the debounced marquee flag of the list`() {
        assertTrue(src.contains("val marqueeActive = rememberDebouncedMarqueeActive(listState)"))
        val calls = Regex("""ContainerRow\(""").findAll(src).count() - 1
        val flagged = Regex("""marqueeActive = marqueeActive""").findAll(src).count()
        assertTrue("every ContainerRow call passes the flag ($calls calls, $flagged flags)", flagged >= calls)
    }
}
