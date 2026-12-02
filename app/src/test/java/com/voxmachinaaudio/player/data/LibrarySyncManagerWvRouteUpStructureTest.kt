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
 * P2-6 structural witness — WavPack `.wv` route-up to Tier 3 (Annalist) in
 * `partitionCapableForTier2`.
 *
 * ## Problem
 * A WavPack-DSD `.wv` file on the capable MediaStore Tier 1 direct path persisted
 * `compressionType=null`, so `isDsd=false` in the library chip. The Annalist path
 * correctly sets `compressionType="WVDSD"` (via `WavpackExtractor`), giving `isDsd=true`.
 * The two tiers disagreed on DSD classification depending on which ingest path the file
 * entered.
 *
 * ## Fix
 * `partitionCapableForTier2` now includes a `.wv` check (`isWvExt`) alongside the existing
 * `.dsf` / `.dff` guards, routing ALL `.wv` files to Tier 3 (routeUp → Annalist).
 * `WavpackExtractor` already handles both DSD and PCM `.wv` files; WavPack-PCM rows
 * get `compressionType=null` from the extractor, WavPack-DSD rows get `"WVDSD"` — both
 * tiers now agree.
 *
 * ## Why source-structural analysis
 * `partitionCapableForTier2` is `private` and its `SongEntity` inputs are not
 * constructable pure-JVM (require `ContentUris` / MediaStore stubs). Source-grep is
 * the canonical test tier for private LibrarySyncManager partition logic (established by
 * [CoalescedEnrichmentTier1ExclusionSourceGrepTest]).
 *
 * ## TA1
 * `isWvExt` local is declared in `partitionCapableForTier2` and checks `.wv`.
 *
 * ## TA2
 * The routeUp condition includes `isWvExt` alongside `isDsfExt` and `isDffExt`.
 *
 * ## TA3
 * `.wv` remains in `SIDECAR_AUTHORITATIVE_EXTENSIONS` — the sidecar-cultured Arbiter
 * exemption continues to apply.
 */
class LibrarySyncManagerWvRouteUpStructureTest {

    private val source: String by lazy { loadSource() }

    private fun loadSource(): String {
        val rel = "app/src/main/java/com/voxmachinaaudio/player/data/LibrarySyncManager.kt"
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, rel), File(dir, rel.removePrefix("app/")))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        error("LibrarySyncManager.kt not found from CWD=$cwd")
    }

    /** TA1: isWvExt is declared in the partition function. */
    @Test
    fun `TA1 isWvExt local declared in partitionCapableForTier2`() {
        assertTrue(
            "P2-6: 'val isWvExt = fn.endsWith(\".wv\", ignoreCase = true)' must appear " +
                "in LibrarySyncManager.kt — the WavPack route-up declaration.",
            source.contains("val isWvExt = fn.endsWith(\".wv\", ignoreCase = true)"),
        )
    }

    /** TA2: the routeUp condition references isWvExt. */
    @Test
    fun `TA2 routeUp condition includes isWvExt`() {
        assertTrue(
            "P2-6: the routeUp guard must include 'isWvExt' so .wv files go to Tier 3.",
            source.contains("isWvExt"),
        )
        // Verify the actual compound guard that fires the route-up includes both the
        // existing DSD exts and the new .wv check.
        assertTrue(
            "P2-6: the routeUp branch must reference isDsfExt, isDffExt, and isWvExt together.",
            source.contains("isDsfExt || isDffExt || isWvExt"),
        )
    }

    /** TA3: .wv remains in SIDECAR_AUTHORITATIVE_EXTENSIONS. */
    @Test
    fun `TA3 wv remains in SIDECAR_AUTHORITATIVE_EXTENSIONS`() {
        assertTrue(
            "P2-6: 'wv' must remain in SIDECAR_AUTHORITATIVE_EXTENSIONS — " +
                "sidecar-cultured Arbiter exemption must continue to protect SAF .wv rows.",
            source.contains("\"wv\"") && source.contains("SIDECAR_AUTHORITATIVE_EXTENSIONS"),
        )
    }
}
