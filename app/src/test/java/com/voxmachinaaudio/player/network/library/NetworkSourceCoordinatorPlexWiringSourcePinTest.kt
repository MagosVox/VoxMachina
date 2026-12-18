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

package com.voxmachinaaudio.player.network.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The coordinator builds each Plex source with the store its Folders check records in and the scope the
 * check runs in. Without them the check never runs and Folders stays greyed, whatever else passes.
 */
class NetworkSourceCoordinatorPlexWiringSourcePinTest {

    private fun mainRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            listOf(File(dir, "app/src/main/java"), File(dir, "src/main/java")).firstOrNull { it.exists() }?.let { return it }
            dir = dir.parentFile
        }
        throw IllegalStateException("app/src/main/java root not found")
    }

    @Test
    fun `the coordinator builds the Plex source with its dossier store and its probe scope`() {
        val file = File(mainRoot(), "com/voxmachinaaudio/player/network/library/NetworkSourceCoordinator.kt")
        assertTrue(file.exists())
        val src = file.readLines().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }.joinToString("\n")
        val starts = Regex("""PlexLibrarySource\(""").findAll(src).map { it.range.first }.toList()
        assertEquals("one construction site of the Plex source", 1, starts.size)
        val body = src.substring(starts.single(), minOf(src.length, starts.single() + 700))
        assertTrue("dossierDao is passed: $body", Regex("""dossierDao\s*=\s*dossierDao""").containsMatchIn(body))
        assertTrue("probeScope is passed: $body", Regex("""probeScope\s*=\s*sourceScope""").containsMatchIn(body))
    }
}
