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

package com.voxmachinaaudio.player.doctrine

import java.io.File

/**
 * The shared source-tree reader of the Rite of the Shaped Bit's census and pin tests (Gate 2-A).
 * Idiom: [com.voxmachinaaudio.player.audio.dsd.DsdHeaderProbeCallerCensusSourceGrepTest] (the
 * whole-tree walk over `app/src/main/java` with comment-only lines blanked), lifted into one place so
 * the payload census, the render-consumer census, the lit-table pin (the Gate 2-A dark pin, re-keyed at Gate 3), the no-headroom-applier pin and the
 * native-constant census cannot disagree about what "code" is.
 */
internal object ShapedBitSources {

    private const val PKG = "com/voxmachinaaudio/player"

    /** `app/src/main/java`, whichever directory the test runner starts in. */
    val mainRoot: File by lazy {
        listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory }
            ?: throw AssertionError("app/src/main/java not found from ${File(".").absolutePath}")
    }

    /** `app/src/main/cpp`, the native sources the modulator's constants are pinned against. */
    val cppRoot: File by lazy {
        listOf(File("src/main/cpp"), File("app/src/main/cpp")).firstOrNull { it.isDirectory }
            ?: throw AssertionError("app/src/main/cpp not found from ${File(".").absolutePath}")
    }

    /** Raw text of a main Kotlin source, [relative] to `com/voxmachinaaudio/player/`. */
    fun source(relative: String): String = File(mainRoot, "$PKG/$relative").readText()

    /** Raw text of a native source, [name] relative to `app/src/main/cpp`. */
    fun native(name: String): String = File(cppRoot, name).readText()

    /** Blanks comment-only lines (line comments, KDoc body and opener lines) so prose never counts as code. */
    fun code(text: String): String = text.lines().joinToString("\n") { line ->
        val t = line.trimStart()
        if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) "" else line
    }

    /** Every main Kotlin file. */
    fun allMainKotlin(): List<File> =
        mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    /** [file]'s path relative to `com/voxmachinaaudio/player/`, forward slashes. */
    fun relativeOf(file: File): String =
        file.relativeTo(mainRoot).path.replace('\\', '/').removePrefix("$PKG/")

    /** Whole-tree census: relative path to the count of [regex] matches in code (comments blanked), non-zero entries only. */
    fun census(regex: Regex): Map<String, Int> =
        allMainKotlin().associate { relativeOf(it) to regex.findAll(code(it.readText())).count() }
            .filterValues { it > 0 }
}
