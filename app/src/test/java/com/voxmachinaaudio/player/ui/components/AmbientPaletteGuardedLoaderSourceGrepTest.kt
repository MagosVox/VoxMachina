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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Walked Seam G1 P1-2 (CURE 2), WL-PIN-1
 * (`Doctrine/laws_compendium.md` §pins). Pins the guarded-loader cure on BOTH
 * album-art palette-extraction composables:
 * - [rememberAmbientPalette] ([AmbientBackground.kt]) — the twin;
 * - [rememberStainedGlassPalette] ([AmbientStyleStainedGlass.kt]) — the P1-2
 *   subject, which mirrored the twin's swap.
 *
 * **Why source-structural (WL-PIN-1 idiom, precedent:
 * [com.voxmachinaaudio.player.ui.screens.LevelVoiceSourceGrepTest]).**
 * The invariant is BOTH a presence and an absence: each composable must route
 * its Coil load through the app-wide guarded [coil3.SingletonImageLoader.get]
 * (so `VoxMachinaApplication.newImageLoader`'s SSRF-gated / art-auth / redacting call
 * factory applies to network art URIs) and must NOT construct a LOCAL,
 * unguarded [coil3.ImageLoader] via `ImageLoader.Builder`. Neither twin has a
 * JVM render harness (JVM Compose UI-test limits, see
 * `memory/reference_compose_ui_test_true_state.md`), and a local unguarded
 * loader would compile and load art identically at the unit-test tier while
 * silently riding OUTSIDE the egress wall — only reading the source goes RED
 * against that regression. The stained-glass request additionally moves its
 * memory-cache-DISABLED behaviour onto the per-request [coil3.request.ImageRequest.Builder]
 * (so the shared singleton is never mutated yet the palette probe stays
 * cache-disabled); that per-request policy is pinned too.
 *
 * Comment lines are stripped before every grep so a KDoc prose mention of any
 * target token cannot satisfy (or falsely trip) a pin.
 */
class AmbientPaletteGuardedLoaderSourceGrepTest {

    /** Blanks out lines whose trimmed text begins with `*` or `//` — mirrors
     *  [com.voxmachinaaudio.player.ui.screens.LevelVoiceSourceGrepTest.stripCommentLines]. */
    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
        }

    private fun readCode(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) {
                if (f.exists()) return stripCommentLines(f.readText())
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }

    /** Locates the `app/src/main/java` (or `src/main/java`) root by walking up
     *  from the working directory — mirrors
     *  [com.voxmachinaaudio.player.ui.screens.LevelVoiceSourceGrepTest.findMainJavaRoot],
     *  the same idiom the WL-PIN-1 whole-tree census clause uses everywhere. */
    private fun findMainJavaRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java"),
                File(dir, "src/main/java"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("app/src/main/java root not found")
    }

    private val ambientBackground: String
        get() = readCode("src/main/java/com/voxmachinaaudio/player/ui/components/AmbientBackground.kt")
    private val stainedGlass: String
        get() = readCode("src/main/java/com/voxmachinaaudio/player/ui/components/AmbientStyleStainedGlass.kt")

    @Test
    fun `rememberAmbientPalette routes through the guarded SingletonImageLoader`() {
        val src = ambientBackground
        assertTrue(
            "rememberAmbientPalette must load art via SingletonImageLoader.get(context) -- the " +
                "app-wide guarded loader (VoxMachinaApplication.newImageLoader)",
            src.contains("SingletonImageLoader.get(context)"),
        )
        assertFalse(
            "rememberAmbientPalette must NOT construct a local, unguarded ImageLoader.Builder -- " +
                "that would ride outside the SSRF/art-auth/redaction stack",
            src.contains("ImageLoader.Builder"),
        )
    }

    @Test
    fun `rememberStainedGlassPalette routes through the guarded SingletonImageLoader -- mirrors the twin`() {
        val src = stainedGlass
        assertTrue(
            "rememberStainedGlassPalette must load art via SingletonImageLoader.get(context) -- " +
                "the same guarded loader the twin rememberAmbientPalette uses",
            src.contains("SingletonImageLoader.get(context)"),
        )
        assertFalse(
            "rememberStainedGlassPalette must NOT construct a local, unguarded ImageLoader.Builder",
            src.contains("ImageLoader.Builder"),
        )
    }

    @Test
    fun `rememberStainedGlassPalette disables the memory cache on the per-request builder`() {
        val src = stainedGlass
        assertTrue(
            "the palette probe must set CachePolicy.DISABLED on its per-request ImageRequest.Builder " +
                "(memoryCachePolicy) so the shared guarded singleton is never mutated yet the probe " +
                "stays cache-disabled",
            src.contains("memoryCachePolicy(CachePolicy.DISABLED)"),
        )
    }

    /**
     * WL-PIN-1 clause (c) — the mandatory whole-tree census
     * (`Doctrine/laws_compendium.md` §pins). Walks every `.kt` under
     * `app/src/main/java`, comment-stripped, and asserts the unguarded-loader
     * pattern `ImageLoader.Builder(` appears at EXACTLY ONE sanctioned site —
     * `VoxMachinaApplication.newImageLoader`, the app-wide guarded factory that installs
     * the SSRF-gated / art-auth / redacting call factory onto the singleton —
     * and nowhere else. The two palette composables (and every other loader
     * consumer) must reach the loader via `SingletonImageLoader.get`, which
     * carries that guard; a NEW file that hand-rolls a local `ImageLoader.Builder`
     * would ride OUTSIDE the egress wall and fails THIS build, not just the
     * two named-site absence checks above (which cannot see a third file).
     * Mirrors [com.voxmachinaaudio.player.network.library.ServerPlaylistsSourceGrepTest]'s
     * own `walkTopDown` + comment-stripped occurrence-count idiom.
     */
    @Test
    fun `WL-PIN-1 clause c -- ImageLoader Builder is constructed only at the guarded VoxMachinaApplication factory whole-tree`() {
        val mainRoot = findMainJavaRoot()
        val kotlinFiles = mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(
            "source tree walk found no .kt files under app/src/main/java -- test harness is broken",
            kotlinFiles.isNotEmpty(),
        )

        val builderRegex = Regex("""ImageLoader\.Builder\(""")
        var count = 0
        val perFileCounts = mutableMapOf<String, Int>()
        for (file in kotlinFiles) {
            val occurrences = builderRegex.findAll(stripCommentLines(file.readText())).count()
            if (occurrences > 0) perFileCounts[file.relativeTo(mainRoot).path] = occurrences
            count += occurrences
        }
        assertEquals(
            "ImageLoader.Builder( must be constructed at exactly ONE sanctioned site " +
                "(VoxMachinaApplication.newImageLoader -- the app-wide guarded factory); every other loader " +
                "consumer must route through SingletonImageLoader.get. Found: $perFileCounts",
            1,
            count,
        )
        val sanctioned = perFileCounts.keys.singleOrNull()
        assertTrue(
            "the sole ImageLoader.Builder( site must be VoxMachinaApplication.kt -- found instead: $perFileCounts",
            sanctioned != null && sanctioned.endsWith("VoxMachinaApplication.kt"),
        )
    }
}
