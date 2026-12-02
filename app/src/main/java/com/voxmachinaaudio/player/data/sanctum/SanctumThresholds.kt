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

package com.voxmachinaaudio.player.data.sanctum

/**
 * Threshold constants for the Lossless Catalog and DSD-Rich Catalog
 * listener laurels, and the Steward of the Faded Scrolls one-shot.
 *
 * # Dual-consumer pattern
 * These constants govern TWO mirroring sites:
 *  1. **Live grant predicate** — [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel]
 *     `listenerLaurelsState`. Evaluated on every `sanctum_events` change-ticker
 *     emission against the `LaurelInputSnapshot`; drives the listener-visible laurel grant.
 *  2. **First-cross stamp predicate** — [SanctumWriter]'s library-scan observation path
 *     (`recordLibraryScan`). Evaluated on every library scan completion against the freshly
 *     inserted `axis='library_scan_*'` rows. When the threshold is crossed, the stamp is
 *     written via [SanctumWriter.stampNewLaurelConferrals] (the method lives on
 *     [SanctumWriter]; the [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel]
 *     listenerLaurelsState path is its caller) as an `axis='laurel_conferred'`
 *     row with a `/oneshot` key suffix — NOT via [SanctumWriter.recordOneShotIfAbsent].
 *     [SanctumWriter.recordOneShotIfAbsent]'s ONLY caller is
 *     [SanctumWriter.recordCodexXxviiRead] (the XXVII read sentinel (named for the Sanctum's old numeral; the Sanctum is now Entry XXXIV)).
 *
 * Both consumers MUST import from this single source to keep the stamp-vs-grant
 * arithmetic structurally identical. Cross-layer-inversion guard: the data layer
 * ([SanctumWriter]) cannot import from the UI layer ([SanctumViewModel]),
 * so the constants live here in `data/sanctum/`. The UI layer imports from this
 * file rather than the other way around.
 */
internal object SanctumThresholds {

    /** Lossless Catalog one-shot: ≥95% lossless ratio (9500 × 10000). */
    const val LOSSLESS_CATALOG_RATIO_THRESHOLD: Int = 9_500

    /** Lossless Catalog one-shot: ≥500-song library floor. */
    const val LOSSLESS_CATALOG_SIZE_FLOOR: Long = 500L

    /** DSD-Rich Catalog one-shot: ≥30% DSD ratio (3000 / 10000). */
    const val DSD_RICH_CATALOG_RATIO_THRESHOLD: Int = 3_000

    /** DSD-Rich Catalog one-shot: ≥100 DSD songs (approximate from ratio × library size). */
    const val DSD_RICH_CATALOG_SONG_FLOOR: Long = 100L

    /**
     * Steward of the Faded Scrolls one-shot: ≤40% lossless (≤4000 basis points).
     * Complement predicate to [LOSSLESS_CATALOG_RATIO_THRESHOLD] (≥9500 bp);
     * the 4001–9499 dead-band yields neither honor.
     */
    const val STEWARD_LOSSLESS_CEILING_BP: Int = 4_000

    /**
     * Steward of the Faded Scrolls one-shot: ≥500-song library floor.
     * Deliberate symmetry with [LOSSLESS_CATALOG_SIZE_FLOOR] — both catalog-composition
     * one-shots share the same size gate.
     */
    const val STEWARD_CATALOG_SIZE_FLOOR: Long = 500L

    // All hour values stored as epoch-ms inline (h * 3_600_000L).
    // Count values stored as Long.

    // listener-scope hours (12 thresholds ascending, ms)
    // 5 / 15 / 40 / 80 / 160 / 280 / 430 / 600 / 800 / 1000 / 1300 / 1700 h
    val WAYWARD_LISTENER_HOURS_MS: LongArray = longArrayOf(
        5L * 3_600_000L,    15L * 3_600_000L,   40L * 3_600_000L,
        80L * 3_600_000L,   160L * 3_600_000L,  280L * 3_600_000L,
        430L * 3_600_000L,  600L * 3_600_000L,  800L * 3_600_000L,
        1_000L * 3_600_000L, 1_300L * 3_600_000L, 1_700L * 3_600_000L,
    )

    // listener-scope whole-tracks
    // 50 / 150 / 400 / 800 / 1600 / 2800 / 4500 / 6500 / 9000 / 12000 / 15000 / 20000
    val WAYWARD_LISTENER_TRACKS: LongArray = longArrayOf(
        50L, 150L, 400L, 800L, 1_600L, 2_800L, 4_500L, 6_500L, 9_000L, 12_000L, 15_000L, 20_000L,
    )

    // strict-grant hours (ms)
    // 2 / 8 / 20 / 40 / 80 / 150 / 250 / 400 / 600 / 850 / 1150 / 1500 h
    val PENITENT_STRICT_HOURS_MS: LongArray = longArrayOf(
        2L * 3_600_000L,    8L * 3_600_000L,    20L * 3_600_000L,
        40L * 3_600_000L,   80L * 3_600_000L,   150L * 3_600_000L,
        250L * 3_600_000L,  400L * 3_600_000L,  600L * 3_600_000L,
        850L * 3_600_000L,  1_150L * 3_600_000L, 1_500L * 3_600_000L,
    )

    // "the Prostrate Hours" denied-grant hours (ms)
    // 1 / 4 / 10 / 20 / 40 / 75 / 120 / 180 / 260 / 360 / 480 / 620 h
    val PENITENT_PROSTRATE_HOURS_MS: LongArray = longArrayOf(
        1L * 3_600_000L,    4L * 3_600_000L,    10L * 3_600_000L,
        20L * 3_600_000L,   40L * 3_600_000L,   75L * 3_600_000L,
        120L * 3_600_000L,  180L * 3_600_000L,  260L * 3_600_000L,
        360L * 3_600_000L,  480L * 3_600_000L,  620L * 3_600_000L,
    )

    // per-route hours (ms)
    // 2 / 6 / 15 / 30 / 60 / 110 / 170 / 250 / 350 / 450 / 560 / 700 h
    val WAYWARD_ROUTE_HOURS_MS: LongArray = longArrayOf(
        2L * 3_600_000L,    6L * 3_600_000L,    15L * 3_600_000L,
        30L * 3_600_000L,   60L * 3_600_000L,   110L * 3_600_000L,
        170L * 3_600_000L,  250L * 3_600_000L,  350L * 3_600_000L,
        450L * 3_600_000L,  560L * 3_600_000L,  700L * 3_600_000L,
    )

    // per-route whole-tracks
    // 20 / 60 / 150 / 300 / 600 / 1100 / 1800 / 2700 / 3800 / 5000 / 6400 / 8000
    val WAYWARD_ROUTE_TRACKS: LongArray = longArrayOf(
        20L, 60L, 150L, 300L, 600L, 1_100L, 1_800L, 2_700L, 3_800L, 5_000L, 6_400L, 8_000L,
    )

    // strict-grant hours per route (ms)
    // 1 / 3 / 8 / 16 / 30 / 55 / 85 / 130 / 180 / 240 / 300 / 380 h
    val PENITENT_ROUTE_STRICT_HOURS_MS: LongArray = longArrayOf(
        1L * 3_600_000L,    3L * 3_600_000L,    8L * 3_600_000L,
        16L * 3_600_000L,   30L * 3_600_000L,   55L * 3_600_000L,
        85L * 3_600_000L,   130L * 3_600_000L,  180L * 3_600_000L,
        240L * 3_600_000L,  300L * 3_600_000L,  380L * 3_600_000L,
    )

    // Prostrate hours per route (ms)
    // 1 / 3 / 7 / 14 / 26 / 45 / 70 / 100 / 140 / 185 / 240 / 310 h
    val PENITENT_ROUTE_PROSTRATE_HOURS_MS: LongArray = longArrayOf(
        1L * 3_600_000L,    3L * 3_600_000L,    7L * 3_600_000L,
        14L * 3_600_000L,   26L * 3_600_000L,   45L * 3_600_000L,
        70L * 3_600_000L,   100L * 3_600_000L,  140L * 3_600_000L,
        185L * 3_600_000L,  240L * 3_600_000L,  310L * 3_600_000L,
    )

    /** Threshold: 50 `penitent_completion value='denied'` rows. */
    const val PENITENT_DENIED_WHOLE_TRACKS_THRESHOLD: Long = 50L

    /** Threshold: the heretical and penitent route-hours ladders both reach Apostate-First (30h per route, ms). */
    val DX_WAYWARD_FAMILIAR_ROUTE_MS: Long = 30L * 3_600_000L
}
