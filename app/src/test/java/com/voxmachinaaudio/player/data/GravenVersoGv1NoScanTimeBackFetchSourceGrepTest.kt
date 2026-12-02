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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * GV-1 "ride enrichment entirely" source-grep witness — Rite of the Graven
 * Verso, Gate B. `memory/proposed/campaign_rite_of_the_graven_verso.md` §4
 * GV-1: "Acquisition happens ONLY at enrichment accept when the ART field is
 * requested and a `releaseMbid` is in hand. No background sweep, no scan-time
 * write, no live display fetch." §15 Gate B pins, item 7 (Magos Juris [P1]):
 * a library scan / Force Rescan path must trigger NO Cover Art Archive
 * back-cover fetch — acquisition happens ONLY at enrichment accept.
 *
 * **Source-grep, not a runtime/behavioral test — deliberately, mirroring the
 * codebase's existing idiom** (e.g.
 * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdNoSubmitSourceGrepTest],
 * [CoalescedEnrichmentTier1ExclusionSourceGrepTest]). The invariant holds by
 * construction today — [com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient.fetchBackCoverLocator]
 * has a single production call site
 * ([com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel]'s
 * accept-time back leg) — but "holds by construction" is only a durable
 * guarantee if a regression test locks it. A runtime MockWebServer test could
 * only prove "the scan I drove didn't fetch," never "no scan/rescan path
 * anywhere could" — this file proves the stronger, permanent claim: the scan
 * engine's own source ([LibrarySyncManager] and its whole `data/` package)
 * never references the back-cover fetch capability at all, and that
 * capability has EXACTLY one call site engine-wide.
 */
class GravenVersoGv1NoScanTimeBackFetchSourceGrepTest {

    @Test
    fun librarySyncManager_source_never_references_CoverArtArchiveClient_or_the_back_cover_fetch() {
        val source = stripKotlinComments(readSource("data/LibrarySyncManager.kt"))
        assertFalse(
            "GV-1: LibrarySyncManager (the scan / Force Rescan engine) must never " +
                "reference CoverArtArchiveClient — back-cover acquisition happens ONLY " +
                "at enrichment accept, never at scan time",
            source.contains("CoverArtArchiveClient"),
        )
        assertFalse(
            "GV-1: LibrarySyncManager must never call fetchBackCoverLocator",
            source.contains("fetchBackCoverLocator"),
        )
    }

    @Test
    fun artResolvePort_source_never_references_CoverArtArchiveClient_or_the_back_cover_fetch() {
        // ArtResolvePort.resolveArtAfterWrite() is the re-arm/re-resolve leg
        // TagWriteBackOrchestrator fires on every landed write (GV-7: display
        // reads the file, never the network) — it must stay a pure re-read of
        // scan-resolved DB state, never itself reach the network.
        val source = stripKotlinComments(readSource("data/enrichment/writeback/ArtResolvePort.kt"))
        assertFalse(
            "GV-1/GV-7: ArtResolvePort's re-arm leg must never reference CoverArtArchiveClient",
            source.contains("CoverArtArchiveClient"),
        )
        assertFalse(
            "GV-1/GV-7: ArtResolvePort must never call fetchBackCoverLocator",
            source.contains("fetchBackCoverLocator"),
        )
    }

    @Test
    fun fetchBackCoverLocator_has_exactly_one_production_call_site_engine_wide() {
        // GV-1's positive half: the capability exists, and lives EXACTLY
        // where the campaign says it must (EnrichmentReviewViewModel's own
        // accept-time back leg) -- not merely absent from the scan engine,
        // but singly and correctly sourced.
        val mainRoot = findMainSourceRoot()
        val callSites = mainRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                val code = stripKotlinComments(file.readText())
                // Match a CALL, not the `suspend fun fetchBackCoverLocator(...)`
                // declaration itself inside CoverArtArchiveClient.kt -- a naive
                // `[.\s]fetchBackCoverLocator\(` also matches "fun
                // fetchBackCoverLocator(" (preceded by whitespace), so any match
                // whose immediately-preceding non-comment text is `fun ` is
                // explicitly excluded (the declaration, not a call).
                Regex("""[.\s]fetchBackCoverLocator\(""").findAll(code)
                    .filterNot { code.substring(0, it.range.first).trimEnd().endsWith("fun") }
                    .map { file.path }
            }
            .toList()

        assertEquals(
            "GV-1: fetchBackCoverLocator must have EXACTLY one production call site " +
                "engine-wide (found: $callSites) -- more than one is a background-sweep/" +
                "scan-time-write regression per GV-1's own 'ride enrichment entirely' ruling",
            1,
            callSites.size,
        )
        assertTrue(
            "GV-1: the sole call site must be EnrichmentReviewViewModel's own accept-time " +
                "back leg (found: $callSites)",
            callSites.single().replace('\\', '/').endsWith(
                "ui/viewmodel/EnrichmentReviewViewModel.kt",
            ),
        )
    }

    private fun readSource(relativePath: String): String =
        File(findMainSourceRoot(), relativePath).let {
            require(it.exists()) { "$relativePath not found under ${findMainSourceRoot()}" }
            it.readText()
        }

    private fun findMainSourceRoot(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val rel = "src/main/java/com/voxmachinaaudio/player"
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, "app/$rel"), File(dir, rel))
            for (f in candidates) {
                if (f.exists() && f.isDirectory) return f
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("$rel package not found from CWD=$cwd")
    }

    /** Blanks line comments and block comments (KDoc included) in ONE left-to-right pass that consumes strings (raw triple-quoted included)
     *  and char literals whole, so a comment opener inside one opens nothing, and a line comment is never read for a block opener. */
    private fun stripKotlinComments(source: String): String =
        Regex("""\x22{3}[\s\S]*?\x22{3}|\x22[^\x22\\\n]*+(?:\\.[^\x22\\\n]*+)*+\x22|'(?:\\u[0-9a-fA-F]{4}|\\.|[^'\\\n])'|//[^\n]*|/\*[\s\S]*?\*/""")
            .replace(source) { if (it.value.startsWith("/")) "" else it.value }
}
