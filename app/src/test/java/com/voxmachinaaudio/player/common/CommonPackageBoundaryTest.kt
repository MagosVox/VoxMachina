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

package com.voxmachinaaudio.player.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shared package is what both playback paths import, so it may import neither path's own.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
class CommonPackageBoundaryTest {

    /**
     * TA1: reads every source of the shared package, comments stripped, for a reference to the engine or audio packages,
     *   by import or written inline.
     * TA2: none directly; the Heretical path stays independent of the bit-perfect engine.
     * TA3: the Heretical path imports nothing of the engine or audio packages, directly or through this one.
     * Breaks caught: a moved file that still reaches back into the package it left.
     */
    @Test
    fun `the shared package names nothing of the engine or audio packages`() {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        var root: java.io.File? = null
        while (dir != null && root == null) {
            root = listOf("app/src/main", "src/main").map { java.io.File(dir, "$it/java/com/voxmachinaaudio/player/common") }
                .firstOrNull { it.isDirectory }
            dir = dir.parentFile
        }
        val files = root!!.walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue("fixture: the moved mix is here", files.any { it.name == "PassageMix.kt" })
        val comments = Regex("""/\*[\s\S]*?\*/|//[^\n]*""")
        val reach = Regex("""voxmachinaaudio\.player\.(engine|audio)\b""")
        assertEquals(emptyList<String>(), files.filter { reach.containsMatchIn(it.readText().replace(comments, "")) }.map { it.name })
    }
}
