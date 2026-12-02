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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **TA1** — Acceptance grep: zero direct callers of
 * `playlistRepository?.addSongs` or `playlistRepository.addSongs` exist
 * outside `addSongsToPlaylistWithDedupePrompt`,
 * `createPlaylistAndAddSongsWithDedupePrompt`, the deprecated
 * `addSongsToPlaylist` / `createPlaylistAndAddSongs` ViewModel paths
 * those gated functions invoke, and `PlaylistRepository.importPlaylist`
 * (the declared M3U exception).
 *
 * **TA2** — Structural enforcement: no future code path can silently
 * bypass the add-time dedup prompt. The Listener is always either
 * prompted or — per the M3U import declared exception — sees imported
 * duplicates only via the per-playlist Clean Up Duplicates flow. There
 * is no third silent-add path.
 *
 * **TA3** — Structural-coverage invariant. `library.L1` (a) requires
 * explicit consent on persistence; the only way to enforce that
 * structurally is to prevent direct `addSongs` callers from existing
 * in the codebase outside the gated entry points.
 *
 * Rite of Collation — Gate 3 (scope item 7 acceptance).
 */
class AddSongsAcceptanceGrepTest {

    private val projectRoot: File by lazy {
        File(System.getProperty("user.dir") ?: ".").parentFile ?: File(".")
    }

    @Test
    fun `zero direct callers of playlistRepository addSongs outside the gated functions and importPlaylist`() {
        val mainSrc = File(projectRoot, "app/src/main/java")
        assertTrue("main source root must exist", mainSrc.isDirectory)

        val pattern = Regex("""(playlistRepository\?\.addSongs|playlistRepository\.addSongs|repo\.addSongs)\(""")
        val violations = mutableListOf<String>()

        mainSrc.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .forEach { file ->
                file.readLines().forEachIndexed { idx, line ->
                    if (pattern.containsMatchIn(line)) {
                        // Grep zone — every matched line must be inside one of the authorized contexts.
                        // We look at the surrounding ~30 lines to identify the enclosing function name.
                        val context = enclosingFunctionName(file, idx)
                        val lawful = context in AUTHORIZED_FUNCTIONS
                        if (!lawful) {
                            violations += "${file.relativeTo(projectRoot)}:${idx + 1} (in $context): ${line.trim()}"
                        }
                    }
                }
            }

        assertEquals(
            "All addSongs direct callers must be inside AUTHORIZED_FUNCTIONS. Violations:\n" +
                violations.joinToString("\n"),
            emptyList<String>(),
            violations,
        )
    }

    /**
     * Walk backwards from [lineIdx] to find the enclosing `fun X(...)`
     * declaration name. Cheap heuristic — sufficient for the grep gate.
     */
    private fun enclosingFunctionName(file: File, lineIdx: Int): String {
        val lines = file.readLines()
        for (i in lineIdx downTo 0) {
            val m = Regex("""\bfun\s+(\w+)\s*\(""").find(lines[i])
            if (m != null) return m.groupValues[1]
        }
        return "<unknown>"
    }

    companion object {
        /**
         * Authorized direct callers of `playlistRepository?.addSongs` /
         * `repo.addSongs`. Every match outside this set is a violation.
         */
        private val AUTHORIZED_FUNCTIONS = setOf(
            // The deprecated ViewModel back-ends — kept for AddAllAnyway path.
            "addSongsToPlaylist",
            "createPlaylistAndAddSongs",
            // The Gate 3 gated entry points.
            "addSongsToPlaylistWithDedupePrompt",
            "createPlaylistAndAddSongsWithDedupePrompt",
            // M3U import (declared exception per v8 doc).
            "importPlaylist",
        )
    }
}
