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

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pins every `ambient/...` asset path the app opens, and every texture file name its shader headers
 * describe, to a file that exists under `app/src/main/assets`. A texture renamed or re-encoded under a
 * different extension without its loader and header following fails here instead of at first render.
 */
class AmbientAssetPathPinTest {

    private val moduleRoot: File by lazy {
        listOf(File("app"), File("."), File(".."))
            .firstOrNull { File(it, "src/main/assets").isDirectory }
            ?: error("app module root not found from ${File(".").absolutePath}")
    }

    private val assetsRoot get() = File(moduleRoot, "src/main/assets")

    private fun mainSources(): List<File> =
        File(moduleRoot, "src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    /** Full-path literals `"ambient/<dir>/<file>.<ext>"` in main Kotlin (assets.open calls and *_ASSET_PATH constants). */
    private fun ambientPathLiterals(): Set<String> {
        val literal = Regex(""""(ambient/[A-Za-z0-9_./-]+\.[A-Za-z0-9]+)"""")
        return mainSources().flatMap { f -> literal.findAll(f.readText()).map { it.groupValues[1] }.toList() }.toSet()
    }

    @Test
    fun `every ambient asset path literal names an existing asset`() {
        val paths = ambientPathLiterals()
        assertTrue("expected ambient asset path literals in main sources", paths.size >= 11)
        val missing = paths.filterNot { File(assetsRoot, it).isFile }
        assertTrue("asset paths with no file under src/main/assets: $missing", missing.isEmpty())
    }

    @Test
    fun `every ambient texture named in a shader header exists`() {
        val texturesOnDisk = File(assetsRoot, "ambient").walkTopDown().filter { it.isFile }.map { it.name }.toSet()
        val named = Regex("""\b([a-z][a-z0-9_]*\.(?:png|webp))\b""")
        val shaders = File(assetsRoot, "shaders").listFiles { f -> f.extension == "agsl" }!!.toList()
        assertTrue("expected shader files", shaders.isNotEmpty())
        val missing = shaders.flatMap { s ->
            s.readLines().filter { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }
                .flatMap { line -> named.findAll(line).map { it.groupValues[1] }.toList() }
                .filterNot { it in texturesOnDisk }.map { "${s.name}: $it" }
        }
        assertTrue("shader header names with no matching file under assets/ambient: $missing", missing.isEmpty())
    }
}
