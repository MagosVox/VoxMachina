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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Single Aperture — G1 §5 item 1.
 *
 * Witnesses I-SA-1 (single open per file on the per-format path — uniform across all 10
 * extractors). The runtime IPC-counting fake requires an Android Context + ContentResolver
 * which the pure-JVM test classpath does not provide (no Robolectric). The structural
 * proof is source-grep based on [MediaAnnalist.kt] — the load-bearing shape is:
 *
 *  1. `buildEntity` opens the PFD exactly once (precheck) under a try/finally.
 *  2. The PFD is threaded into `extractMetadata(uri, ..., pfd)`.
 *  3. The dispatch `when` threads `pfd` into every per-format extractor (FLAC + WavPack
 *     in particular per §5 item 1's two dispatch arms).
 *  4. The `finally` closes the PFD on every exit path (including OOM, Cancellation,
 *     and unexpected JVM error mid-extractor) — single close site, no leak.
 *
 * If any of the four shape elements drift, the witnesses to I-SA-1 break.
 */
class MediaAnnalistSingleApertureBuildEntityTest {

    @Test
    fun build_entity_opens_pfd_exactly_once_under_try_finally() {
        val source = readMediaAnnalistSource()
        val precheckOpens = countOccurrences(
            source,
            "ctx.contentResolver.openFileDescriptor(scanItem.documentUri",
        )
        assertEquals(
            "buildEntity must invoke openFileDescriptor(scanItem.documentUri, ...) " +
                "exactly once (precheck open). Found: $precheckOpens",
            1, precheckOpens,
        )
        // The single finally-close site must exist; matching the close call within the
        // buildEntity body (Part A try/finally extension).
        assertTrue(
            "buildEntity must close pfd in a finally block",
            source.contains("try { pfd.close() } catch (_: Throwable)"),
        )
    }

    @Test
    fun build_entity_threads_pfd_into_extract_metadata() {
        val source = readMediaAnnalistSource()
        assertTrue(
            "buildEntity must thread the precheck-opened pfd into extractMetadata(uri, ..., pfd)",
            source.contains(
                "extractMetadata(scanItem.documentUri, scanItem.displayName, mimeType, safLocator, pfd)"
            ),
        )
    }

    /**
     * TA1 (what tested): reads MediaAnnalist.kt's source and asserts (a) `extractMetadata(Uri)`
     * hands its precheck-opened `pfd` to the shared `dispatchByExtension` helper with the scan
     * context, and (b) the helper's FLAC arm forwards that `pfd` to `FlacExtractor.extract`.
     * (Re-pointed from the former inline `when` by Rite of the Inscribed Verse G2 (d).)
     *
     * TA2 (user-observable): library scans keep opening each file once (one descriptor shared
     * by the precheck and the extractor), so scans stay fast and do not multiply provider calls.
     *
     * TA3 (semantics): preserves I-SA-1 (Single Aperture: uniform PFD cascade) across the
     * dispatch consolidation ordered by campaign G2 (d).
     */
    @Test
    fun extract_metadata_uri_dispatch_threads_pfd_into_flac_arm() {
        val source = readMediaAnnalistSource()
        assertTrue(
            "extractMetadata(Uri) must thread pfd into dispatchByExtension(...)",
            source.contains("dispatchByExtension(ext, uri, displayName, mimeType, extractorCtx, safLocator, pfd)"),
        )
        assertTrue(
            "FLAC dispatch arm must thread pfd into FlacExtractor.extract(...)",
            source.contains("FlacExtractor.extract(uri, displayName, mimeType, ctx, safLocator, pfd)"),
        )
    }

    /**
     * TA1 (what tested): as above for the WavPack arm of the shared helper.
     *
     * TA2 (user-observable): WavPack scans share the one descriptor too (no second open per
     * file on the DSD-in-WavPack path).
     *
     * TA3 (semantics): preserves I-SA-1's uniform claim (the post-rev4 WavPack witness) across
     * the dispatch consolidation.
     */
    @Test
    fun extract_metadata_uri_dispatch_threads_pfd_into_wavpack_arm() {
        val source = readMediaAnnalistSource()
        assertTrue(
            "WavPack dispatch arm must thread pfd into WavpackExtractor.extract(...)",
            source.contains("WavpackExtractor.extract(uri, displayName, mimeType, ctx, safLocator, pfd)"),
        )
    }

    /**
     * TA1 (what tested): reads MediaAnnalist.kt's source and asserts the three non-scan callers
     * of the shared helper (`extractTagsOnly`, `extractPictureLocators`, `extractLyricCandidates`)
     * pass a null `safLocator` and a null `pfd`.
     *
     * TA2 (user-observable): enrichment and the lyric/picture readers never hold a scan
     * descriptor, so they cannot starve or extend the scan's file handle.
     *
     * TA3 (semantics): preserves D-SA-1 / the Patient Witness boundary (only `buildEntity`
     * originates a non-null pfd) now that four callers share one dispatch helper.
     */
    @Test
    fun non_scan_callers_of_the_dispatch_helper_pass_null_pfd() {
        val source = readMediaAnnalistSource()
        assertEquals(
            "extractTagsOnly and extractPictureLocators pass (null, null)",
            2,
            countOccurrences(source, "dispatchByExtension(ext, uri, displayName, mimeType, textOnlyCtx, null, null)"),
        )
        assertTrue(
            "extractLyricCandidates passes safLocator = null, pfd = null",
            source.contains("safLocator = null, pfd = null, forceTail = true"),
        )
    }

    private fun readMediaAnnalistSource(): String {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val rel = "src/main/java/com/voxmachinaaudio/player/data/MediaAnnalist.kt"
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, "app/$rel"), File(dir, rel))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("MediaAnnalist.kt not found from CWD=$cwd")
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
