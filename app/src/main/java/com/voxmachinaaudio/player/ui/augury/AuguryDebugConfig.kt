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

package com.voxmachinaaudio.player.ui.augury

import com.voxmachinaaudio.player.BuildConfig
import com.voxmachinaaudio.player.data.rediscovery.AuguryShelfSlugs
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
import java.time.LocalDate

/**
 * Development-time toggles to surface the Augury layout for visual review
 * before the Sanctum has accumulated enough whole-track events to cross the
 * 100-event threshold and before any DAILY/CHUNK_TRANSITION materialization
 * has been written by the WorkManager job.
 *
 * **PRODUCTION SAFETY:**
 * both flags are BuildConfig.DEBUG-AND-gated. Release builds (where
 * `BuildConfig.DEBUG == false`) STRUCTURALLY cannot ship a `true` value
 * regardless of the right operand — the AND short-circuits to `false` at
 * initialization. The right operand still defaults to `false` per debug-flag-revert
 * discipline; that's belt-and-suspenders. Even if a forge-local smoke test
 * leaves the right operand at `true`, the release build cannot leak it.
 *
 * Note: declared `val` (not `const val`) because `BuildConfig.DEBUG` is a
 * Java `static final boolean` — Kotlin compiler treats it as runtime, not a
 * compile-time constant. The structural gate still holds: any release-build
 * call site evaluates to `false` because `BuildConfig.DEBUG` is `false` there.
 */
internal object AuguryDebugConfig {
    /**
     * Set right operand true to bypass the 100-event threshold gate.
     *
     * Structural gate: `BuildConfig.DEBUG && <flag>` — release builds always
     * short-circuit to false. PRODUCTION: false.
     */
    val FORCE_UNLOCK: Boolean = BuildConfig.DEBUG && false

    /**
     * Set right operand true to inject 8 stub cards when no real materializations exist.
     *
     * Structural gate: `BuildConfig.DEBUG && <flag>` — release builds always
     * short-circuit to false. PRODUCTION: false.
     */
    val INJECT_STUB_CARDS: Boolean = BuildConfig.DEBUG && false
}

/**
 * Returns 8 stub [AuguryCardRenderState] instances for visual layout review.
 * Sample copy drawn from [RediscoveryAuguryCopy] — no inline editorial strings.
 *
 * Only called when [AuguryDebugConfig.INJECT_STUB_CARDS] is true AND the
 * real materialization reader returned an empty list.
 */
internal fun buildStubAuguryCards(): List<AuguryCardRenderState> {
    val dayKey = LocalDate.now().toString()
    return listOf(
        AuguryCardRenderState(
            slug = AuguryShelfSlugs.CHUNK_VIBE,
            dayKey = dayKey,
            firstRenderDayKey = null,
            title = "Late Night Lo-Fi",
            subtitle = RediscoveryAuguryCopy.VibeCatalog.subtitlePoolsBySlug["late_night_lofi"]?.firstOrNull() ?: "",
            explanation = RediscoveryAuguryCopy.CardExplanations.chunkVibe.firstOrNull()
                ?.replace("{VibeName}", "Late Night Lo-Fi") ?: "",
            closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
            trackCount = 47,
            songIds = emptyList(),
            continuousAffordance = false,
            isStale = false,
            wagerModeBySongId = null,
        ),
        AuguryCardRenderState(
            slug = AuguryShelfSlugs.THE_ANTIPHON,
            dayKey = dayKey,
            firstRenderDayKey = null,
            title = RediscoveryAuguryCopy.Ceremonial.THE_ANTIPHON_TITLE,
            subtitle = "Smoky Jazz — the hour for jazz clubs that no longer exist.",
            explanation = RediscoveryAuguryCopy.CardExplanations.theAntiphon.firstOrNull() ?: "",
            closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
            trackCount = 23,
            songIds = emptyList(),
            continuousAffordance = false,
            isStale = false,
            wagerModeBySongId = null,
        ),
        AuguryCardRenderState(
            slug = AuguryShelfSlugs.THE_FATED,
            dayKey = dayKey,
            firstRenderDayKey = null,
            title = RediscoveryAuguryCopy.Ceremonial.THE_FATED_TITLE,
            subtitle = RediscoveryAuguryCopy.CardSubtitles.theFated.firstOrNull() ?: "",
            explanation = RediscoveryAuguryCopy.CardExplanations.theFated.firstOrNull() ?: "",
            closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
            trackCount = 31,
            songIds = emptyList(),
            continuousAffordance = false,
            isStale = false,
            wagerModeBySongId = null,
        ),
        AuguryCardRenderState(
            slug = AuguryShelfSlugs.FROM_SAME_SHELF,
            dayKey = dayKey,
            firstRenderDayKey = null,
            title = RediscoveryAuguryCopy.Ceremonial.FROM_SAME_SHELF_TITLE,
            subtitle = RediscoveryAuguryCopy.CardSubtitles.fromSameShelf.firstOrNull() ?: "",
            explanation = RediscoveryAuguryCopy.CardExplanations.fromSameShelf.firstOrNull() ?: "",
            closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
            trackCount = 67,
            songIds = emptyList(),
            continuousAffordance = true,
            isStale = false,
            wagerModeBySongId = null,
        ),
        AuguryCardRenderState(
            slug = AuguryShelfSlugs.BY_THE_SAME_HAND,
            dayKey = dayKey,
            firstRenderDayKey = null,
            title = "By the Same Hand: Ralph Vaughan Williams",
            subtitle = "Ralph Vaughan Williams claims your listening of late.",
            explanation = RediscoveryAuguryCopy.CardExplanations.byTheSameHand.firstOrNull()
                ?.replace("{Composer}", "Ralph Vaughan Williams") ?: "",
            closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
            trackCount = 18,
            songIds = emptyList(),
            continuousAffordance = false,
            isStale = false,
            wagerModeBySongId = null,
        ),
        AuguryCardRenderState(
            slug = AuguryShelfSlugs.LAPSED_BELOVEDS,
            dayKey = dayKey,
            firstRenderDayKey = null,
            title = RediscoveryAuguryCopy.Ceremonial.LAPSED_BELOVEDS_TITLE,
            subtitle = RediscoveryAuguryCopy.CardSubtitles.lapsedBeloveds.firstOrNull() ?: "",
            explanation = RediscoveryAuguryCopy.CardExplanations.lapsedBeloveds.firstOrNull() ?: "",
            closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
            trackCount = 33,
            songIds = emptyList(),
            continuousAffordance = false,
            isStale = true,
            wagerModeBySongId = null,
        ),
        AuguryCardRenderState(
            slug = AuguryShelfSlugs.THE_FORGES_WAGER,
            dayKey = dayKey,
            firstRenderDayKey = null,
            title = RediscoveryAuguryCopy.Ceremonial.THE_FORGES_WAGER_TITLE,
            subtitle = RediscoveryAuguryCopy.CardSubtitles.theForgesWagerModeA.firstOrNull() ?: "",
            explanation = RediscoveryAuguryCopy.CardExplanations.theForgesWager.firstOrNull() ?: "",
            closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
            trackCount = 12,
            songIds = emptyList(),
            continuousAffordance = false,
            isStale = false,
            wagerModeBySongId = null,
        ),
        AuguryCardRenderState(
            slug = AuguryShelfSlugs.THE_GENRE_CODEX,
            dayKey = dayKey,
            firstRenderDayKey = null,
            title = "The Jazz Codex",
            subtitle = "Today, Jazz — the cohort you return to, sampled heard and unheard.",
            explanation = RediscoveryAuguryCopy.CardExplanations.theGenreCodex.firstOrNull()
                ?.replace("{Genre}", "Jazz") ?: "",
            closingLine = RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING,
            trackCount = 89,
            songIds = emptyList(),
            continuousAffordance = false,
            isStale = false,
            wagerModeBySongId = null,
        ),
    )
}
