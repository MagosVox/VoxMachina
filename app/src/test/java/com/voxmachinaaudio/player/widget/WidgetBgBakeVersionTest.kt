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

package com.voxmachinaaudio.player.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Gate C (Rite of the Witnessed Reskin) — bg bake-version cache invalidation proof tests.
 *
 * Proves the pure-decision predicate [LesserWitnessController.shouldInvalidateBgCache] and
 * verifies that [WidgetBlurHelper.BAKE_VERSION] is set to the expected current value.
 *
 * ## What this guards
 *
 * The substrate bg bitmaps ([LesserWitnessController.SUBSTRATE_BG_CACHE_FILE_*]) are baked
 * once and cached to disk by [LesserWitnessController.ensureSubstrateBgs], which is
 * skip-if-exists. Without a version gate, changing the corner-mask geometry (e.g. from
 * circular to ring-fraction elliptical) would leave old-radius substrate files on-disk
 * after an app update — the substrate corners would use the old radius while the ring and
 * art bgs use the new one.
 *
 * [LesserWitnessController.invalidateBgCacheIfVersionMismatch] runs on controller init,
 * reads [WidgetBlurHelper.PREF_KEY_BG_BAKE_VERSION] from SharedPreferences (default 0 when
 * absent), and delegates to [shouldInvalidateBgCache] to decide whether to purge. If true,
 * all six per-bucket bg files and the legacy single-file bg are deleted; then the version is
 * written. Subsequent runs fast-path (stored == current → no deletion).
 *
 * ## JVM testability
 *
 * The IO deletion path is Context-coupled and is verified on-device. The decision predicate
 * is a pure `Int != Int` comparison — fully testable on a plain JVM without Android stubs.
 * [WidgetBlurHelper.BAKE_VERSION] and [WidgetBlurHelper.PREF_KEY_BG_BAKE_VERSION] are also
 * tested here to lock their values so an accidental revert is caught at build time.
 */
@RunWith(JUnit4::class)
class WidgetBgBakeVersionTest {

    // ---- shouldInvalidateBgCache pure predicate ----

    @Test
    fun `shouldInvalidateBgCache returns true when stored is 0 (fresh install or absent key)`() {
        assertTrue(
            "stored=0 (absent key default) must trigger invalidation against any current version > 0",
            LesserWitnessController.shouldInvalidateBgCache(
                storedVersion  = 0,
                currentVersion = WidgetBlurHelper.BAKE_VERSION,
            ),
        )
    }

    @Test
    fun `shouldInvalidateBgCache returns true when stored is stale (version 2 vs current 3)`() {
        assertTrue(
            "stored=2 (old 400px-edge-cap bake) must trigger invalidation when current=3",
            LesserWitnessController.shouldInvalidateBgCache(
                storedVersion  = 2,
                currentVersion = 3,
            ),
        )
    }

    @Test
    fun `shouldInvalidateBgCache returns false when stored equals current version`() {
        assertFalse(
            "stored == current must NOT trigger invalidation (fast-path, cache is valid)",
            LesserWitnessController.shouldInvalidateBgCache(
                storedVersion  = WidgetBlurHelper.BAKE_VERSION,
                currentVersion = WidgetBlurHelper.BAKE_VERSION,
            ),
        )
    }

    @Test
    fun `shouldInvalidateBgCache returns true when stored is a future version (downgrade scenario)`() {
        // Downgrade: user installed a newer build, then rolled back. Stored > current → stale
        // bitmaps baked with the newer logic — must also invalidate.
        assertTrue(
            "stored > current (downgrade) must trigger invalidation",
            LesserWitnessController.shouldInvalidateBgCache(
                storedVersion  = WidgetBlurHelper.BAKE_VERSION + 1,
                currentVersion = WidgetBlurHelper.BAKE_VERSION,
            ),
        )
    }

    @Test
    fun `shouldInvalidateBgCache is a pure != comparison — symmetric for arbitrary version pairs`() {
        // Verify the predicate is simply != and has no hidden asymmetry.
        val a = 3
        val b = 7
        assertTrue(
            "shouldInvalidateBgCache($a, $b) must match $a != $b",
            LesserWitnessController.shouldInvalidateBgCache(a, b) == (a != b),
        )
        assertFalse(
            "shouldInvalidateBgCache($a, $a) must match $a != $a (false)",
            LesserWitnessController.shouldInvalidateBgCache(a, a),
        )
    }

    // ---- BAKE_VERSION constant lock ----

    @Test
    fun `BAKE_VERSION is 3 — pixel-budget resolution cap plus multi-pass smooth blur`() {
        assertEquals(
            "BAKE_VERSION must be 3 (pixel-budget resolution cap BG_MAX_PIXELS + three-pass box blur; " +
                "bump triggers cache purge on upgrade from v2 400px-edge-cap bake)",
            3,
            WidgetBlurHelper.BAKE_VERSION,
        )
    }

    // ---- PREF_KEY_BG_BAKE_VERSION constant lock ----

    @Test
    fun `PREF_KEY_BG_BAKE_VERSION constant is the expected key string`() {
        assertEquals(
            "PREF_KEY_BG_BAKE_VERSION must be the declared key string",
            "widget_bg_bake_version",
            WidgetBlurHelper.PREF_KEY_BG_BAKE_VERSION,
        )
    }
}
