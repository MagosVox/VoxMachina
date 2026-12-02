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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source pins for the app's own licence on the Licenses screen: the notice text, the two checked-in assets that
 * copy the root licence files, and the two asset paths the screen opens.
 */
class LicensesScreenOwnLicensePinsTest {

    private val screenRel = "src/main/java/com/voxmachinaaudio/player/ui/screens/LicensesScreen.kt"

    private val appDir: File = File(System.getProperty("user.dir") ?: ".").absoluteFile.let { cwd ->
        listOf(cwd, File(cwd, "app")).first { File(it, screenRel).isFile }
    }

    private fun read(file: File) = file.readText().replace("\r\n", "\n")

    private val screen = read(File(appDir, screenRel))

    private fun count(text: String, needle: String) = text.split(needle).size - 1

    @Test
    fun `the notice is the ten lines of the own-licence notice`() {
        val literal = screen.substringAfter("private val OWN_NOTICE = \"\"\"\n").substringBefore("\n\"\"\".trimIndent()")
        val expected = listOf(
            "Vox Machina",
            "Copyright (C) 2026 MagosVox",
            "",
            "Vox Machina was created by MagosVox.",
            "",
            "This program comes with ABSOLUTELY NO WARRANTY.",
            "",
            "This is free software. You may copy, modify and convey it under the GNU",
            "General Public License, version 3 only, with the additional terms and the",
            "additional permission that come with it.",
        )
        assertEquals(expected, literal.split("\n"))
    }

    @Test
    fun `each checked-in licence asset equals its root file`() {
        listOf("LICENSE", "ADDITIONAL-TERMS.md").forEach { name ->
            val root = File(appDir.parentFile, name)
            val asset = File(appDir, "src/main/assets/licenses/$name")
            assertTrue("$name is missing at the repository root", root.isFile)
            assertTrue("$name is missing from the licenses assets", asset.isFile)
            assertTrue("the $name asset differs from the root file", read(root) == read(asset))
        }
    }

    @Test
    fun `the screen opens each licence asset once, by its asset path`() {
        assertEquals(1, count(screen, "context.assets.open(\"licenses/LICENSE\")"))
        assertEquals(1, count(screen, "context.assets.open(\"licenses/ADDITIONAL-TERMS.md\")"))
        assertEquals(1, count(screen, "licenseText = ownLicense,"))
        assertEquals(1, count(screen, "licenseText = ownAdditionalTerms,"))
    }
}
