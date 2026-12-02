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
 * Rite of the Stilled Vigil — G1 wiring witness. Source-structural test: the `newIds`-path
 * `sync()` seam cannot be driven in pure JVM without Robolectric (precedent:
 * [CoalescedEnrichmentTier1ExclusionSourceGrepTest]). Pins two contracts:
 *  - The G1 pre-filter is wired into the `newIds` `buildSeedEntitiesParallel` input.
 *  - It is wired there ONLY — the `changedIds` builder (`arbitratedChanged`) stays UNFILTERED,
 *    per the mandate that a sidecar-cultured-with-twin row reaches `changedIds` only in the
 *    legitimate pre-grant transient (where MS ingest is correct and must not be suppressed).
 */
class StilledVigilG1WiringSourceGrepTest {

    @Test
    fun g1_prefilter_wired_at_newIds_demux() {
        assertTrue(
            "G1 pre-filter `!isSparedSidecarSeed(entity, fsRowMap.keys)` must guard the newIds " +
                "buildSeedEntitiesParallel input.",
            readSource().contains("!isSparedSidecarSeed(entity, fsRowMap.keys)"),
        )
    }

    @Test
    fun g1_prefilter_call_site_is_singular() {
        // Exactly one CALL-site of the predicate (the newIds filter). The multi-line definition
        // `internal fun isSparedSidecarSeed(\n    entity: ...` does not match the `(entity,` call form.
        val calls = Regex("""isSparedSidecarSeed\(entity,""").findAll(readSource()).count()
        assertEquals(
            "G1 pre-filter must be wired at exactly one call-site (newIds), never the changedIds path.",
            1,
            calls,
        )
    }

    @Test
    fun changedIds_builder_remains_unfiltered() {
        assertTrue(
            "changedIds builder must remain `incapableChanged + capableChangedTiers.tier3RouteUp` " +
                "(unfiltered) — filtering it would suppress legitimate pre-grant MS ingest.",
            readSource().contains("incapableChanged + capableChangedTiers.tier3RouteUp"),
        )
    }

    private fun readSource(): String {
        val rel = "src/main/java/com/voxmachinaaudio/player/data/LibrarySyncManager.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("LibrarySyncManager.kt not found")
    }
}
