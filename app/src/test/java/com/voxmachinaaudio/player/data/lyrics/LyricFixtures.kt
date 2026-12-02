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

package com.voxmachinaaudio.player.data.lyrics

import com.voxmachinaaudio.player.audio.metadata.CueSheetParser

/**
 * Loader for the eleven byte-exact lyric fixtures under `app/src/test/resources/lyrics/`
 * (Rite of the Inscribed Verse, G-pre). The fixtures' README is the human oracle and is
 * never parsed; every expected value in a test is encoded in the test's own code.
 */
internal object LyricFixtures {

    /** The raw bytes of `lyrics/[name]` — BOMs, CRLF and code pages exactly as committed. */
    fun bytes(name: String): ByteArray =
        checkNotNull(LyricFixtures::class.java.getResourceAsStream("/lyrics/$name")) { "missing fixture $name" }
            .use { it.readBytes() }

    /**
     * [bytes] through [CueSheetParser.decodeBytes] — the `.cue` chain (BOM, strict UTF-8,
     * Windows-1252), NOT the sidecar's chain, which adds the bounded legacy-CJK sniff between
     * strict UTF-8 and Windows-1252 (PL-17 as amended, D15; see `SidecarLrcReader`). A fixture
     * in a legacy CJK code page would therefore need `SidecarLrcTest`, not this loader.
     */
    fun text(name: String): String = checkNotNull(CueSheetParser.decodeBytes(bytes(name))) { "undecodable $name" }
}

/** Reads production sources (paths relative to `src/main/java/com/voxmachinaaudio/player/`) for source-grep witnesses. */
internal object MainSource {
    private fun root(): java.io.File {
        val rel = "src/main/java/com/voxmachinaaudio/player"
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))) if (f.isDirectory) return f
            dir = dir.parentFile
        }
        error("production source root not found from user.dir")
    }

    fun read(relativePath: String): String = java.io.File(root(), relativePath).readText()

    /** Every production Kotlin file as (relative path, text). */
    fun all(): List<Pair<String, String>> = root().walkTopDown().filter { it.isFile && it.extension == "kt" }
        .map { it.relativeTo(root()).invariantSeparatorsPath to it.readText() }.toList()
}
