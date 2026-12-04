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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * # SingularityRenderPurityTest (JVM)
 *
 * G1-T11 (lint-rule grep portion): assert the Singularity composable source contains
 * NO occurrences of the forbidden render-effect tokens. The runtime layer-tree
 * inspection portion of T11 lives in androidTest.
 *
 * G1-T13: attributions folder existence — `attributions/singularity/PROVENANCE.txt`
 * must exist alongside this test's working tree.
 *
 * Rite of the Singularity Ambient (2026-05-19, rev4 §I9).
 */
class SingularityRenderPurityTest {

    /**
     * Resolve the source file path. JVM tests run with cwd = `<repo-root>/app` under
     * Gradle, so the file sits at `src/main/java/.../AmbientStyleSingularity.kt`. We
     * also handle the alternate cwd (repo root) for IDE-driven runs.
     */
    private fun singularitySource(): File {
        val candidates = listOf(
            File("src/main/java/com/voxmachinaaudio/player/ui/components/AmbientStyleSingularity.kt"),
            File("app/src/main/java/com/voxmachinaaudio/player/ui/components/AmbientStyleSingularity.kt"),
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("AmbientStyleSingularity.kt not found; cwd=${File(".").absolutePath}")
    }

    @Test
    fun source_file_contains_no_render_effect_tokens() {
        val src = singularitySource().readText()
        val forbidden = listOf(
            "RuntimeShader",
            "RenderEffect",
            "GLES20", "GLES30", "GLES31", "GLES32",
            "Vulkan",
            "OnFrameAvailable",
        )
        forbidden.forEach { token ->
            // The KDoc names these tokens to *forbid* them; permit doc mentions inside
            // KDoc/comments by trimming all `//` and `*` line content first.
            val codeOnly = src.lineSequence()
                .filterNot { it.trimStart().startsWith("//") }
                .filterNot { it.trimStart().startsWith("*") }
                .filterNot { it.trimStart().startsWith("/*") }
                .joinToString("\n")
            assertFalse(
                "AmbientStyleSingularity.kt code (non-comment) must not contain forbidden token '$token' per I9",
                codeOnly.contains(token),
            )
        }
    }

    @Test
    fun attributions_folder_exists_with_provenance_txt() {
        // G1-T13: per I14, attributions/singularity/PROVENANCE.txt must exist.
        // Resolve relative to either repo-root or app/.
        val candidates = listOf(
            File("attributions/singularity"),
            File("../attributions/singularity"),
        )
        val dir = candidates.firstOrNull { it.exists() && it.isDirectory }
        assertNotNull("attributions/singularity folder must exist (I14)", dir)

        val provenance = File(dir, "PROVENANCE.txt")
        assertTrue("PROVENANCE.txt must exist (I14)", provenance.exists())

        val text = provenance.readText()
        assertTrue("PROVENANCE.txt must record SHA-256 of shipped asset",
            text.contains("SHA-256", ignoreCase = true))
        assertTrue("PROVENANCE.txt must record uploader 'u_l0oiolyzfi'",
            text.contains("u_l0oiolyzfi"))
    }

    @Test
    fun provenance_records_sha256_of_shipped_asset() {
        val asset = listOf(
            File("src/main/assets/ambient/singularity/singularity_compound.mp4"),
            File("app/src/main/assets/ambient/singularity/singularity_compound.mp4"),
        ).first { it.exists() }
        val provenance = listOf(
            File("attributions/singularity/PROVENANCE.txt"),
            File("../attributions/singularity/PROVENANCE.txt"),
        ).first { it.exists() }

        val digest = java.security.MessageDigest.getInstance("SHA-256")
        asset.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }

        assertTrue("PROVENANCE.txt must contain the SHA-256 of the shipped asset ($sha256)",
            provenance.readText().contains(sha256))
    }

    @Test
    fun shipped_asset_exists_at_expected_path() {
        // Supports G1-T10's host-side prerequisite (the androidTest assertion that
        // `context.assets.open(…)` succeeds requires the file to actually be present
        // in the source tree at build time).
        val candidates = listOf(
            File("src/main/assets/ambient/singularity/singularity_compound.mp4"),
            File("app/src/main/assets/ambient/singularity/singularity_compound.mp4"),
        )
        val asset = candidates.firstOrNull { it.exists() }
        assertNotNull("Shipped singularity_compound.mp4 must exist under app/src/main/assets/ambient/singularity/ (I15)",
            asset)
        assertTrue("Shipped asset must be non-empty", (asset?.length() ?: 0L) > 0L)
    }

    @Test
    fun category_routes_singularity_to_cinematic() {
        // G1-T4 (partial — category routing): the categoryOf() helper at
        // NowPlayingScreen.kt declares an explicit branch for SINGULARITY → CINEMATIC.
        // Originally recategorised SINGULARITY → THREE_D in rev4.2 (2026-05-19);
        // Rite of the Glass Vigil (2026-05-20) then renamed THREE_D → MATERIAL (for
        // the AGSL BRDF cohort) and introduced CINEMATIC as the sibling video-baked
        // category, moving SINGULARITY there alongside the new GLASS_VIGIL. Video-
        // baked entries are exempt from the AGSL-only Sealed Archeotech sub-doctrine
        // (no minSdk=33 floor, no archeotech-grey). We verify by source-level grep
        // (categoryOf is internal to NowPlayingScreen.kt, not callable cross-module
        // from this JVM test without dragging in Compose).
        val candidates = listOf(
            File("src/main/java/com/voxmachinaaudio/player/ui/screens/NowPlayingScreen.kt"),
            File("app/src/main/java/com/voxmachinaaudio/player/ui/screens/NowPlayingScreen.kt"),
        )
        val nps = candidates.firstOrNull { it.exists() }
            ?: error("NowPlayingScreen.kt not found from cwd=${File(".").absolutePath}")
        val src = nps.readText()
        assertTrue(
            "categoryOf must contain explicit SINGULARITY → CINEMATIC branch (Folded Stable contract + Glass Vigil category split 2026-05-20)",
            src.contains(Regex("""AmbientStyle\.SINGULARITY\s*->\s*AmbientCategory\.CINEMATIC""")),
        )
    }
}
