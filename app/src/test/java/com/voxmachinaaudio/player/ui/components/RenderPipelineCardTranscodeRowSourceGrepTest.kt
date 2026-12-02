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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Rite of the Walked Seam G7 (NT-I6, "The Whole Witness").
 *
 * [RenderPipelineCard] has no Robolectric/Compose render harness (JVM Compose UI-test limits,
 * `memory/reference_compose_ui_test_true_state.md`), so the row-placement and gating contract
 * for the network transcode-witness peek row cannot be exercised by an instrumented test at
 * this tier. This pin reads the source directly (mirrors
 * [com.voxmachinaaudio.player.ui.components.AmbientPaletteGuardedLoaderSourceGrepTest]'s
 * idiom) and asserts the structural invariants the campaign brief ruled:
 *  - the row's content is derived via [com.voxmachinaaudio.player.ui.diagnostics.TranscodeRowDerivation]
 *    (pure-mapper coverage lives in [com.voxmachinaaudio.player.ui.diagnostics.TranscodeRowDerivationTest]);
 *  - the row lives inside the SOURCE → DECODE stage (not a new stage, not the verdict foot);
 *  - `networkTranscodingVerdict` is a genuinely new, separately-threaded parameter on both
 *    [PipelineCard] and [RenderPipelineCard] (not silently aliased to an existing one).
 *
 * INSTRUMENTED-COVERAGE GAP (for the Veritas to docket): no test in this repo renders
 * RenderPipelineCard and asserts the row's actual on-screen color/label for Clean vs.
 * Unverifiable, nor that the row is absent for a null verdict via live composition. This pin
 * plus [com.voxmachinaaudio.player.ui.diagnostics.TranscodeRowDerivationTest] cover the
 * mapping and gate logic; they do not exercise the Compose render path itself.
 */
class RenderPipelineCardTranscodeRowSourceGrepTest {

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

    private val src: String
        get() = readCode("src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt")

    @Test
    fun `RenderPipelineCard derives the transcode row via the pure TranscodeRowDerivation mapper`() {
        assertTrue(
            "the row's content must be computed by TranscodeRowDerivation.derive, not hand-rolled " +
                "inline logic -- keeps the two-state mapping unit-testable without Compose",
            src.contains("TranscodeRowDerivation.derive(networkTranscodingVerdict)"),
        )
    }

    @Test
    fun `RenderPipelineCard SOURCE to DECODE stage function body contains the transcode row -- not a new stage`() {
        val stageStart = src.indexOf("PipelineStage(\"SOURCE → DECODE\")")
        assertTrue("SOURCE → DECODE stage not found in RenderPipelineCard.kt", stageStart >= 0)
        // Bound the search window to the SOURCE → DECODE stage's own function-literal body,
        // ending at the next stage's declaration in source order (pcmRender is declared as
        // code, not comment, right after SOURCE → DECODE closes and before CHANNEL CONFORM;
        // comment-only markers are stripped by stripCommentLines, so this bound must be code).
        val nextStage = src.indexOf("val pcmRender = render as? RenderTruth.PcmRender", stageStart)
        assertTrue("pcmRender declaration marker not found after SOURCE → DECODE", nextStage > stageStart)
        val stageBody = src.substring(stageStart, nextStage)
        assertTrue(
            "the transcode row derivation call must live inside the SOURCE → DECODE stage body, " +
                "not as a new sibling stage or at the verdict foot",
            stageBody.contains("TranscodeRowDerivation.derive(networkTranscodingVerdict)"),
        )
    }

    @Test
    fun `RenderPipelineCard signature declares a dedicated networkTranscodingVerdict parameter`() {
        val fnStart = src.indexOf("fun RenderPipelineCard(")
        assertTrue("RenderPipelineCard signature not found", fnStart >= 0)
        // Bound at the first line of code in the function body (comment-only markers are
        // stripped by stripCommentLines, so this bound must be code, not the KDoc/comment
        // preceding it).
        val bodyStart = src.indexOf(
            "if (source == null && render == null && onDismiss == null) return",
            fnStart,
        )
        assertTrue("could not bound RenderPipelineCard's parameter list", bodyStart > fnStart)
        val signature = src.substring(fnStart, bodyStart)
        assertTrue(
            "networkTranscodingVerdict must be its own parameter (not aliased to eq or another " +
                "existing param) on RenderPipelineCard",
            signature.contains("networkTranscodingVerdict: com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict?"),
        )
    }

    @Test
    fun `PipelineCard dispatcher forwards networkTranscodingVerdict to RenderPipelineCard unchanged`() {
        val dispatchStart = src.indexOf("is PlaybackDiagnostics -> RenderPipelineCard(")
        assertTrue("PipelineCard's PlaybackDiagnostics dispatch arm not found", dispatchStart >= 0)
        val dispatchEnd = src.indexOf(")", src.indexOf("onDismiss = onDismiss", dispatchStart))
        val dispatchArm = src.substring(dispatchStart, dispatchEnd)
        assertTrue(
            "the dispatcher must forward networkTranscodingVerdict = networkTranscodingVerdict " +
                "(same pass-through contract as eq)",
            dispatchArm.contains("networkTranscodingVerdict = networkTranscodingVerdict"),
        )
    }

    @Test
    fun `transcode row value strings are the Regent-ruled verbatim copy, not a paraphrase`() {
        val derivationSrc = readCode(
            "src/main/java/com/voxmachinaaudio/player/ui/diagnostics/TranscodeRowDerivation.kt",
        )
        assertTrue(derivationSrc.contains("\"Verified — no transcode evidence\""))
        assertTrue(derivationSrc.contains("\"Could not verify\""))
        // Guard against an "honest"-family word creeping into new authored copy in this file
        // (banned per the campaign brief; faith/pure/truth/clean/faithful remain permitted).
        assertFalse(derivationSrc.lowercase().contains("honest"))
    }
}
