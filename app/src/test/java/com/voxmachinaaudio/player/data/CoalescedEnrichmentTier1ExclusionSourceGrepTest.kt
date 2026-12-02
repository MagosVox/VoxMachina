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
 * Rite of the Coalesced Enrichment — G1 §5 item 4.
 *
 * Source-grep witness for I-CE-1 (Tier 1 fast-path doctrine preserved).
 * Asserts that the `tier1Direct` upsert call site at `LibrarySyncManager.kt:2719`
 * remains textually preserved post-Lever-C. The 2026-05-30 Regent ruling protects
 * MS-capable rows from extractor cost at sync time; Lever C narrows the line-153
 * sibling-pass deferral but MUST NOT touch the Tier 1 direct-upsert path.
 */
class CoalescedEnrichmentTier1ExclusionSourceGrepTest {

    @Test
    fun tier1Direct_upsert_site_textually_preserved_per_I_CE_1() {
        val source = readLibrarySyncManagerSource()
        // The load-bearing fragment at LSM:1780 — Tier 1 direct upsert loop.
        // Preserved literal string ensures no Lever C call site has refactored
        // this seam.
        assertTrue(
            "I-CE-1: the Tier 1 direct-upsert call site `capableTiers.tier1Direct + " +
                "tier2Filled + arbitratedNew` (LSM:1763) must remain textually present. " +
                "The 2026-05-30 Regent ruling protects MS-capable rows from extractor " +
                "cost at sync time; Lever C must NOT route Tier 1 through the extractor.",
            source.contains("capableTiers.tier1Direct + tier2Filled + arbitratedNew"),
        )
    }

    @Test
    fun partitionCapableForTier2_partition_logic_unchanged_per_I_CE_1() {
        val source = readLibrarySyncManagerSource()
        // The partition function still declares its three-way return shape with
        // tier1Direct as a named member.
        assertTrue(
            "I-CE-1: `partitionCapableForTier2` must still expose the `tier1Direct` " +
                "partition member; the partition logic is unchanged post-Lever-C.",
            source.contains("val tier1Direct: List<SongEntity>"),
        )
        assertTrue(
            "I-CE-1: `partitionCapableForTier2` function declaration must remain present.",
            source.contains("partitionCapableForTier2"),
        )
    }

    private fun readLibrarySyncManagerSource(): String {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val rel = "src/main/java/com/voxmachinaaudio/player/data/LibrarySyncManager.kt"
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, "app/$rel"), File(dir, rel))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("LibrarySyncManager.kt not found from CWD=$cwd")
    }
}
