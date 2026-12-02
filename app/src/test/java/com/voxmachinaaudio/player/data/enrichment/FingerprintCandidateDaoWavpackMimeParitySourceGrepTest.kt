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

package com.voxmachinaaudio.player.data.enrichment

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Fuller Witness, G1 remediation — Scrutator [P2] drift guard.
 *
 * [FingerprintCandidateDao]'s third fenced-format guard restates
 * [com.voxmachinaaudio.player.audio.dsd.WAVPACK_SNIFFABLE_MIMES]
 * (`audio/x-wavpack`, `audio/wavpack`) as an SQL string literal, because a
 * Room `@Query` cannot reference a Kotlin `Set` constant (the same posture
 * this DAO's own class KDoc documents for the DSD MIME/compressionType
 * literals). That restatement is a silent-drift risk: if a future developer
 * adds a WavPack MIME alias to [com.voxmachinaaudio.player.audio.dsd.WAVPACK_SNIFFABLE_MIMES]
 * (consumed by [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator.isWavpackCompressionTypeUnknown]
 * and [com.voxmachinaaudio.player.audio.dsd.DsdHeaderProbe]) without
 * updating this DAO's SQL mirror, the new alias would be admitted here,
 * decoded, then refused at the Path B choke point exactly as the G1
 * remediation itself proved — reopening the livelock that remediation closed.
 *
 * Source-grep, not a runtime/behavioral test — deliberately, mirroring the
 * codebase's existing source-grep idiom (e.g.
 * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdNoSubmitSourceGrepTest],
 * [com.voxmachinaaudio.player.data.CoalescedEnrichmentTier1ExclusionSourceGrepTest]).
 * A runtime test can only prove "the values I passed behave correctly," never
 * "the SQL literal set and the Kotlin set literal are the same set" — the
 * strongest available proof of that is textual: parse both literal sets out
 * of source and assert equality.
 */
class FingerprintCandidateDaoWavpackMimeParitySourceGrepTest {

    @Test
    fun sqlWavpackMimeLiteralSet_matches_WAVPACK_SNIFFABLE_MIMES_exactly() {
        val daoSource = readSourceFile(
            "src/main/java/com/voxmachinaaudio/player/data/enrichment/FingerprintCandidateDao.kt",
        )
        val dsdHeaderProbeSource = readSourceFile(
            "src/main/java/com/voxmachinaaudio/player/audio/dsd/DsdHeaderProbe.kt",
        )

        // The DAO's SQL is assembled from Kotlin `"..." + "..."` string-literal
        // concatenation across multiple lines. Read as raw source text, that
        // means the Kotlin-syntax `"`/`+` concatenation artifacts sit BETWEEN
        // "IN" and the opening SQL paren. The SQL literal set itself only ever
        // uses SINGLE quotes, so it is safe to strip every double-quote and
        // concatenation `+` out of the DAO source before matching — this
        // collapses the multi-line Kotlin string build back into one line
        // without touching the single-quoted SQL literals we're extracting.
        val flattenedDaoSource = daoSource
            .replace("\"", "")
            .replace(Regex("""\+\s*"""), " ")

        val sqlMimes = extractQuotedSetLiteral(
            flattenedDaoSource,
            // Rite of the Whole Fence: the admission list is also a `LOWER(songs.mimeType) IN (`;
            // the third guard's list is the one followed by `AND songs.compressionType IS NULL`.
            Regex("""LOWER\(songs\.mimeType\)\s+IN\s*\(\s*((?:'[^']*'\s*,?\s*)+)\)\s*AND\s+songs\.compressionType\s+IS\s+NULL"""),
        )
        val kotlinMimes = extractQuotedSetLiteral(
            dsdHeaderProbeSource,
            Regex("""WAVPACK_SNIFFABLE_MIMES\s*=\s*setOf\(\s*((?:"[^"]*"\s*,?\s*)+)\)"""),
        )

        assertTrue(
            "expected to find the SQL WavPack-MIME literal set in FingerprintCandidateDao.kt's " +
                "third fenced-format guard clause — extraction regex may need updating if the " +
                "SQL text was reshaped",
            sqlMimes.isNotEmpty(),
        )
        assertTrue(
            "expected to find WAVPACK_SNIFFABLE_MIMES's setOf(...) literal in DsdHeaderProbe.kt " +
                "— extraction regex may need updating if that declaration was reshaped",
            kotlinMimes.isNotEmpty(),
        )
        assertTrue(
            "DRIFT DETECTED: FingerprintCandidateDao.kt's SQL WavPack-MIME literal set " +
                "($sqlMimes) no longer matches audio/dsd/DsdHeaderProbe.kt's " +
                "WAVPACK_SNIFFABLE_MIMES ($kotlinMimes), consumed by " +
                "TagWriteBackOrchestrator.isWavpackCompressionTypeUnknown. The third fenced-" +
                "format guard's class KDoc requires this SQL mirror to stay in lockstep with " +
                "that Kotlin set — an un-mirrored alias reopens the Rite of the Fuller Witness " +
                "G1 livelock this guard was built to close.",
            sqlMimes == kotlinMimes,
        )
    }

    /** Extracts the quoted string literals inside the first regex match's capture group,
     *  as a set, case-normalized to lowercase for a fair Kotlin-vs-SQL comparison
     *  (the SQL side is deliberately compared post-`LOWER()`, matching the guard's
     *  own runtime case-fold behavior). */
    private fun extractQuotedSetLiteral(source: String, pattern: Regex): Set<String> {
        val match = pattern.find(source) ?: return emptySet()
        val body = match.groupValues[1]
        return Regex("""['"]([^'"]*)['"]""")
            .findAll(body)
            .map { it.groupValues[1].lowercase() }
            .toSet()
    }

    private fun readSourceFile(relativePath: String): String {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, "app/$relativePath"), File(dir, relativePath))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("$relativePath not found from CWD=$cwd")
    }
}
