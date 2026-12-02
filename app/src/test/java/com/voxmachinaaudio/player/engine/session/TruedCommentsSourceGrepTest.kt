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

package com.voxmachinaaudio.player.engine.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin of the Trued Comments coda --- Rite of the Reported Rate, G4: a clause
 * number the audio specification does not contain is cited nowhere under `app/src`.
 *
 * The pattern is assembled at run time from its parts, so this file never holds the retired
 * number itself and cannot trip its own scan. No comment may explain the retirement by quoting it.
 *
 * Campaign document: `memory/completed/campaign_rite_of_the_reported_rate.md` (the INV-RR ids in the
 * TA3 line are its section 6 invariants).
 */
class TruedCommentsSourceGrepTest {

    /**
     * TA1: walks every text file (kt, kts, java, xml, cpp, h, md, txt) under `app/src` -- main, test,
     *   androidTest and screenshotTest alike -- and asserts that none contains the retired clause
     *   number (parts 5, 1, 3 joined by escaped dots); also asserts the walk really visited the
     *   main sources and the tests, so an empty or misrooted walk cannot pass for a clean one.
     * TA2: a listener sees nothing the moment it breaks; the cost falls on the next person who
     *   corrects how the Engine asks a USB converter for a sample rate, who would be sent to a clause
     *   of the specification that does not exist and might trust a claim the specification never made.
     * TA3: INV-RR-4.1 (`memory/completed/campaign_rite_of_the_reported_rate.md:157`, zero hits under
     *   `app/src`; the re-cites are the G4 row, `:117`).
     */
    @Test
    fun `no source under app src cites the retired clause number`() {
        val root = findAppSrc() ?: throw IllegalStateException("app/src root not found")
        val retired = Regex(listOf("5", "1", "3").joinToString(Regex.escape(".")))
        val extensions = setOf("kt", "kts", "java", "xml", "cpp", "h", "md", "txt")
        val files = root.walkTopDown().filter { it.isFile && it.extension in extensions }.toList()
        val hits = files.filter { retired.containsMatchIn(it.readText()) }
            .map { it.relativeTo(root).path.replace(File.separatorChar, '/') }
        assertEquals("files citing the retired clause number", emptyList<String>(), hits)

        val relative = files.map { it.relativeTo(root).path.replace(File.separatorChar, '/') }
        assertTrue("the walk visited main sources", relative.any { it.startsWith("main/java/") && it.endsWith(".kt") })
        assertTrue("the walk visited tests", relative.any { it.startsWith("test/java/") && it.endsWith(".kt") })
    }

    private fun findAppSrc(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(File(dir, "app/src"), File(dir, "src"))) {
                if (File(candidate, "main/java").exists() && File(candidate, "test/java").exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
