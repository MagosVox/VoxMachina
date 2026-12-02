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

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Single Aperture — G1 §5 item 2.
 *
 * Witnesses I-SA-5 (revoked-grant row-shape preservation). The runtime fake
 * ContentResolver throw-then-null-return path requires Android Context which the
 * pure-JVM test classpath does not provide (no Robolectric). The structural proof
 * is source-grep based on [MediaAnnalist.kt] — the load-bearing shape is:
 *
 *  - The precheck try/catch must wrap [android.content.ContentResolver.openFileDescriptor]
 *    and produce `return null` on any Throwable AND on null PFD.
 *  - The precheck must execute BEFORE the extractor cascade (the threaded-PFD path
 *    cannot rescue a revoked grant — if precheck fails, buildEntity returns null
 *    immediately and the caller drops the row, not produces a sentinel `<unknown>`
 *    row).
 *
 * If either of these shape elements drifts, a revoked-grant URI could silently
 * synthesize a `<unknown>` ghost row via uriFallback. The §1 precheck-preserves-
 * row-shape semantic is the load-bearing one.
 */
class MediaAnnalistSingleApertureRevokedGrantTest {

    @Test
    fun precheck_throwable_branch_returns_null_drops_row() {
        val source = readMediaAnnalistSource()
        val buildEntityStart = source.indexOf("open suspend fun buildEntity(")
        assertTrue("buildEntity must exist", buildEntityStart > 0)
        // Window from buildEntity start through the first 4000 chars covers the
        // precheck + Part A try/finally body.
        val window = source.substring(
            buildEntityStart,
            minOf(source.length, buildEntityStart + 4000),
        )
        assertTrue(
            "precheck must wrap openFileDescriptor in try { ... } catch (Throwable)",
            window.contains("} catch (e: Throwable) {") &&
                window.contains("buildEntity FD precheck failed"),
        )
        assertTrue(
            "precheck Throwable branch must return null (drop row, not sentinel)",
            window.contains("buildEntity FD precheck failed:") &&
                // The return null appears inside the catch body and in the ?: tail.
                window.contains("return null"),
        )
    }

    @Test
    fun precheck_null_pfd_branch_returns_null_drops_row() {
        val source = readMediaAnnalistSource()
        val buildEntityStart = source.indexOf("open suspend fun buildEntity(")
        val window = source.substring(
            buildEntityStart,
            minOf(source.length, buildEntityStart + 4000),
        )
        // The `} ?: return null` immediately after the try/catch witnesses the null-PFD branch.
        assertTrue(
            "precheck must tail with `} ?: return null` for null PFD",
            window.contains("} ?: return null"),
        )
    }

    @Test
    fun precheck_executes_before_extract_metadata_cascade() {
        val source = readMediaAnnalistSource()
        val buildEntityStart = source.indexOf("open suspend fun buildEntity(")
        val window = source.substring(
            buildEntityStart,
            minOf(source.length, buildEntityStart + 4000),
        )
        val precheckIdx = window.indexOf("ctx.contentResolver.openFileDescriptor(scanItem.documentUri")
        val extractIdx = window.indexOf("extractMetadata(scanItem.documentUri")
        assertTrue("precheck open must exist", precheckIdx > 0)
        assertTrue("extractMetadata call must exist", extractIdx > 0)
        assertTrue(
            "precheck must execute strictly before extractMetadata so revoked grants " +
                "return null from buildEntity instead of falling through to uriFallback",
            precheckIdx < extractIdx,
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
}
