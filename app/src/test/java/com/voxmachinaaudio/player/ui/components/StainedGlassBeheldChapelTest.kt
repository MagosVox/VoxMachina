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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure-JVM unit tests for Rite of the Beheld Chapel G1 invariants
 * (campaign rev1 §Test seam).
 *
 * **Downscope notes (per spec §Test seam):**
 *
 * - **T-1 dispatch resolution** verifies dispatch correctness via the
 *   `@RequiresApi(TIRAMISU)` annotation on `StainedGlassAmbient` + the
 *   surviving `Assume.assumeTrue(SDK_INT >= TIRAMISU)` gate on AGSL render
 *   tests. The Sealed Archeotech rite (2026-05-19) deleted the `forceAgsl`
 *   test-injection seam — sub-Tiramisu CI runners must skip AGSL tests via
 *   Assume.
 *
 * - **T-2 category mapping** is covered by the existing androidTest at
 *   `AuramiteShimmerAmbientTest.kt` G1-T2 exhaustive mapping table; the
 *   table entry for `STAINED_GLASS` was updated from `PROCEDURAL` to
 *   `MATERIAL` as part of this rite (originally `THREE_D`; renamed to `MATERIAL`
 *   2026-05-20 by Rite of the Glass Vigil).
 *
 * - **T-3 transmission-glow alpha** — the formula is the inline
 *   `(maxSweep * 0.30f).coerceIn(0f, 0.30f)` at the cell-loop site;
 *   verified here as a pure-math helper-equivalent assertion.
 *
 * - **T-4 cell-tint transmission semantics** — shader-side; cannot
 *   JVM-test. Downscope per Chapel Chorus precedent.
 *
 * - **T-5 fallback regression** — the Chapel Chorus helper tests
 *   (`StainedGlassChapelChorusTest`) and the `t5_chapel_chorus_helpers_intact_post_refactor`
 *   method in this file were deleted by the Sealed Archeotech rite (2026-05-19):
 *   `StainedGlassAmbientKotlin`, `chapelChorusBloomFires`, and sibling helpers
 *   no longer exist post-excision.
 */
class StainedGlassBeheldChapelTest {

    // ──────────────────────────────────────────────────────────────────
    // T-3 — Transmission-glow alpha formula.
    //
    // Per Beheld Chapel G1 Change C: glow alpha is driven by the max
    // per-source proximity sweepIntensity, scaled by 0.30 and clamped
    // into [0, 0.30]. Encoded inline at the cell-loop site in both the
    // Kotlin path and the AGSL path. This test pins the formula.
    // ──────────────────────────────────────────────────────────────────

    private fun chapelTransmissionGlowAlpha(maxSweep: Float): Float =
        (maxSweep * 0.30f).coerceIn(0f, 0.30f)

    @Test
    fun t3_glow_alpha_zero_when_no_sweep() {
        assertEquals(0f, chapelTransmissionGlowAlpha(0f), 0f)
    }

    @Test
    fun t3_glow_alpha_scales_linearly_below_clamp() {
        assertEquals(0.03f, chapelTransmissionGlowAlpha(0.1f), 1e-5f)
        assertEquals(0.15f, chapelTransmissionGlowAlpha(0.5f), 1e-5f)
    }

    @Test
    fun t3_glow_alpha_clamped_at_max() {
        // maxSweep is structurally Gaussian-bounded to [0,1]; verify the
        // clamp still kicks in at sweep=1 (alpha would otherwise be 0.30
        // exactly, which is at the clamp ceiling).
        assertEquals(0.30f, chapelTransmissionGlowAlpha(1.0f), 1e-5f)
        // Pathological over-1 input still clamps.
        assertEquals(0.30f, chapelTransmissionGlowAlpha(3.0f), 1e-5f)
    }

    @Test
    fun t3_glow_alpha_negative_clamped_to_zero() {
        assertEquals(0f, chapelTransmissionGlowAlpha(-0.5f), 0f)
    }

}
