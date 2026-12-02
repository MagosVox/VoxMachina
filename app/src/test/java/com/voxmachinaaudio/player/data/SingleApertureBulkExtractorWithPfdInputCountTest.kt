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
import org.junit.Test
import java.io.File

/**
 * Rite of the Single Aperture — G1 §5 item 4.
 *
 * Bulk per-extractor source-grep test witnessing I-SA-12 (per-extractor fixed-count
 * invariant) + I-SA-15 (block capture forbidden).
 *
 * Closes the rev1 Juris P1-Juris1 absorption: pre-rite only 3 of 10 extractors had
 * source-text count tests (AIFF, MP3, WAV). This test extends coverage to all 10.
 *
 *  - **Call-site count:** 8 extractors have exactly one `withPfdInput(` call site;
 *    Mp3Extractor has two (extract() + peekApeV2ForBpmAndKey() per C-I14 carve-out);
 *    WavpackExtractor post-rev5 has two (probe at :82 via Part E + readApeV2 at :328
 *    via Part C's helper-signature widen).
 *  - **No-capture lock (I-SA-15):** no `launch(`, `async(`, `CompletableFuture`, or
 *    `Channel(` token appears anywhere in the extractor source body. The current
 *    cohort is all-stateless byte-parsers; the lexical heuristic is conservative-and-
 *    sufficient TODAY. Future stateful extractors would slip past — see I-SA-15
 *    documented blind spot (campaign doc §5 item 4 Logis P2-NEW absorption).
 */
class SingleApertureBulkExtractorWithPfdInputCountTest {

    private data class Spec(val relPath: String, val expectedCallSites: Int)

    private val specs = listOf(
        Spec("audio/dsd/DsfExtractor.kt", 1),
        Spec("audio/dsd/DffExtractor.kt", 1),
        Spec("audio/wavpack/WavpackExtractor.kt", 2),
        Spec("audio/flac/FlacExtractor.kt", 1),
        Spec("audio/ogg/OggExtractor.kt", 1),
        Spec("audio/ogg/OpusExtractor.kt", 1),
        Spec("audio/mp3/Mp3Extractor.kt", 2),
        Spec("audio/wav/WavExtractor.kt", 1),
        Spec("audio/aiff/AiffExtractor.kt", 1),
        Spec("audio/mp4/Mp4Extractor.kt", 1),
    )

    @Test
    fun bulk_extractor_with_pfd_input_call_site_counts_match_invariant() {
        for (spec in specs) {
            val source = stripCommentsAndStrings(readExtractorSource(spec.relPath))
            val count = countOccurrences(source, "withPfdInput(")
            assertEquals(
                "${spec.relPath} must contain exactly ${spec.expectedCallSites} " +
                    "withPfdInput( call site(s) per I-SA-12. Found: $count",
                spec.expectedCallSites, count,
            )
        }
    }

    @Test
    fun bulk_extractor_no_block_capture_forbidden_tokens() {
        // I-SA-15 — borrowed FIS/Channel block parameters must not escape synchronous
        // block return. Lexical heuristic: no fan-out / future / channel construction
        // tokens anywhere in the extractor body. Strip comments/strings first (symmetry
        // with the I-SA-12 count test) so a forbidden token cited in KDoc as an
        // anti-pattern example cannot raise a false positive — only tokens in real code
        // are a capture risk.
        val forbidden = listOf("launch(", "async(", "CompletableFuture", "Channel(")
        for (spec in specs) {
            val source = stripCommentsAndStrings(readExtractorSource(spec.relPath))
            for (token in forbidden) {
                assertFalse(
                    "${spec.relPath} must not contain `$token` (I-SA-15 capture-forbidden)",
                    source.contains(token),
                )
            }
        }
    }

    private fun readExtractorSource(relPath: String): String {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val rel = "src/main/java/com/voxmachinaaudio/player/$relPath"
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, "app/$rel"), File(dir, rel))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("$relPath not found from CWD=$cwd")
    }

    /**
     * Remove comment and string-literal content so the call-site count witnesses only
     * real code. Without this, a withPfdInput mention in KDoc inline-code (e.g.
     * Mp3Extractor's I-CT-3 cursor-immunity note) inflates the count and falsely fails
     * I-SA-12. The state machine respects double-quote, triple-quote, and char literals
     * so a line- or block-comment opener appearing inside a string is not mistaken for a
     * comment — preserving the invariant's power to catch a genuine extra call site in
     * code.
     */
    private fun stripCommentsAndStrings(s: String): String {
        val out = StringBuilder(s.length)
        var i = 0
        val n = s.length
        while (i < n) {
            val c = s[i]
            val next = if (i + 1 < n) s[i + 1] else ' '
            when {
                c == '/' && next == '/' -> {
                    i += 2
                    while (i < n && s[i] != '\n') i++
                }
                c == '/' && next == '*' -> {
                    i += 2
                    while (i < n && !(s[i] == '*' && i + 1 < n && s[i + 1] == '/')) i++
                    i += 2
                }
                c == '"' && next == '"' && i + 2 < n && s[i + 2] == '"' -> {
                    i += 3
                    while (i < n && !(s[i] == '"' && i + 1 < n && s[i + 1] == '"' &&
                            i + 2 < n && s[i + 2] == '"')) i++
                    i += 3
                }
                c == '"' -> {
                    i++
                    while (i < n && s[i] != '"') {
                        if (s[i] == '\\') i++
                        i++
                    }
                    i++
                }
                c == '\'' -> {
                    i++
                    while (i < n && s[i] != '\'') {
                        if (s[i] == '\\') i++
                        i++
                    }
                    i++
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun countOccurrences(s: String, needle: String): Int {
        var count = 0
        var idx = 0
        while (true) {
            val next = s.indexOf(needle, idx)
            if (next < 0) break
            count++
            idx = next + needle.length
        }
        return count
    }
}
