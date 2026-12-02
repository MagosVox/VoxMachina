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

import android.os.Build
import com.voxmachinaaudio.player.ui.screens.AmbientCategory
import com.voxmachinaaudio.player.ui.screens.categoryOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit test for the Rite of the Sealed Archeotech (2026-05-19) doctrinal invariant:
 * the five AmbientCategory.MATERIAL entries (AURAMITE_SHIMMER, LANTERN_OBSIDIAN,
 * ETCHED_COGITATOR, STAINED_GLASS, TARNISHED_BRONZE) are exactly the set of AmbientStyle
 * entries requiring `minSdk >= Build.VERSION_CODES.TIRAMISU` (33). Any non-MATERIAL entry
 * that drifts to 33+ fails this test; any new MATERIAL entry that forgets the
 * `minSdk = 33` bump also fails. No entry may under-specify minSdk below the project
 * minimum (29). Mechanically enforces the I1 picker-visibility invariant and the P0-A
 * closure in §G1 of the rite — if a future Fabricator forgets the enum bump on a new
 * MATERIAL ambient, or accidentally raises minSdk on a non-MATERIAL entry, this test
 * fails at the doctrinal boundary rather than at runtime. Updated by Rite of the
 * Tarnished Bronze (G1) to include TARNISHED_BRONZE as the fifth MATERIAL entry;
 * categoryOf mapping asserted explicitly to guard the silent-fallthrough trap on the
 * non-exhaustive `when` expression in NowPlayingScreen.kt. Category renamed THREE_D
 * → MATERIAL 2026-05-20 by Rite of the Glass Vigil (which also introduced the sibling
 * CINEMATIC category for video-baked entries — those keep `minSdk = 29` and are
 * therefore excluded from this rite's gated set).
 */
class AmbientStyleSealedArcheotechTest {

    @Test
    fun materialEntriesAreAllGatedAtTiramisu() {
        assertEquals(33, AmbientStyle.AURAMITE_SHIMMER.minSdk)
        assertEquals(33, AmbientStyle.LANTERN_OBSIDIAN.minSdk)
        assertEquals(33, AmbientStyle.ETCHED_COGITATOR.minSdk)
        assertEquals(33, AmbientStyle.STAINED_GLASS.minSdk)
        assertEquals(33, AmbientStyle.TARNISHED_BRONZE.minSdk)
    }

    @Test
    fun exactlyFiveEntriesRequireTiramisu() {
        assertEquals(
            "Exactly the five MATERIAL entries must require minSdk >= TIRAMISU (33) — " +
                "a new MATERIAL entry missing its bump, or a non-MATERIAL entry that drifted to 33+, fails here",
            setOf(
                AmbientStyle.AURAMITE_SHIMMER,
                AmbientStyle.LANTERN_OBSIDIAN,
                AmbientStyle.ETCHED_COGITATOR,
                AmbientStyle.STAINED_GLASS,
                AmbientStyle.TARNISHED_BRONZE,
            ),
            AmbientStyle.values().filter { it.minSdk >= Build.VERSION_CODES.TIRAMISU }.toSet(),
        )
    }

    @Test
    fun noEntryGatedBelowProjectMinSdk() {
        assertTrue(
            "No AmbientStyle entry may under-specify minSdk below the project minimum (29). " +
                "Offending entries: ${AmbientStyle.values().filter { it.minSdk < 29 }}",
            AmbientStyle.values().none { it.minSdk < 29 },
        )
    }

    /**
     * Guards the `categoryOf(TARNISHED_BRONZE) == MATERIAL` mapping explicitly.
     *
     * The `when` expression in `categoryOf` is NOT exhaustive — it uses an `else` arm that
     * silently routes unrecognized entries to PROCEDURAL. A Fabricator omitting the explicit
     * `TARNISHED_BRONZE -> AmbientCategory.MATERIAL` branch would compile cleanly and silently
     * misbehave (picker accordion would place Tarnished Bronze in the Procedural category,
     * style selection would work but the accordion state would be wrong). This test detects
     * that failure at the doctrinal boundary.
     *
     * Per Logis rev2 finding #1: `categoryOf` returns `AmbientCategory?` (nullable; MINIMAL
     * returns null). assertEquals handles nullable correctly.
     */
    @Test
    fun tarnishedBronzeCategoryIsMaterial() {
        assertEquals(AmbientCategory.MATERIAL, categoryOf(AmbientStyle.TARNISHED_BRONZE))
    }
}
