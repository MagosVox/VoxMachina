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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.theme.textContrastColorsFor
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Render-boundary goldens for [TextContrastScreen] — Rite of the Raised
 * Word, G2-FIXUP (`memory/proposed/campaign_rite_of_the_raised_word.md`,
 * the fixup item 4 [P0, Logis] "render boundary unproven": nothing showed
 * that a non-zero level actually re-colors the folded sites / the exemplar).
 *
 * The root app provider (`MainActivity.kt`) does NOT run in `@Preview` —
 * these goldens wire [LocalTextContrastColors] directly via
 * [textContrastColorsFor], mirroring [TextContrastFrame]'s
 * `CompositionLocalProvider` verbatim against the repo's established
 * screenshot-test idiom ([com.voxmachinaaudio.player.ui.screens.CodexScreenGate7Previews]'s
 * `CodexPortraitFrame`/`CodexLandscapeFrame`, [com.voxmachinaaudio.player.ui.screens.ManageDuplicatesPreScanEmptyStatePreviews]'s
 * 4-bucket scaffold).
 *
 * **Anchor level.** Per campaign §11, the three tiers clear AA on the
 * binding CharcoalGray host at different stops (secondary Stop 2 / tertiary
 * Stop 3 / quaternary Stop 4). [ANCHOR_LEVEL] (0-indexed level 3 = Stop 4)
 * is the first stop at which ALL THREE are simultaneously AA-compliant —
 * the single most meaningful "the whole page now reads AA" render for a
 * page (the D4 exemplar) that shows all three tiers at once.
 *
 * **Bucket set.** The anchor renders at this repo's established 4-bucket
 * convention (`ManageDuplicatesPreScanEmptyStatePreviews`'s own citation:
 * "Compact 320×600, Compact-Short 355×640, Regular 390×844, Large
 * 430×932"). The remaining stops (1, 2, 3, 5 — i.e. every stop except the
 * anchor) render at Regular only, per campaign §6 "other stops × Regular
 * only."
 *
 * **What this proves / what it does not.** These goldens prove the RENDER
 * boundary: [LocalTextContrastColors] varying by level actually changes the
 * rendered `Text.color` on the folded sites and the exemplar (a regression
 * that silently stopped reading the local, or hardcoded a color, would
 * flatten these goldens to look identical across levels). They do NOT prove
 * the live slider-commit → DataStore → recompose INTERACTION chain — no
 * Robolectric/compose-ui-test-junit4 harness exists in `app/src/test`
 * (confirmed twice per campaign record) — that remains an explicitly
 * disclosed instrumented carry.
 *
 * `./gradlew :app:updateDebugScreenshotTest --tests "*TextContrastScreen*"`
 * then `./gradlew :app:validateDebugScreenshotTest --tests "*TextContrastScreen*"`.
 */
private const val COMPACT_W = 320
private const val COMPACT_H = 600
private const val COMPACT_SHORT_W = 355
private const val COMPACT_SHORT_H = 640
private const val REG_W = 390
private const val REG_H = 844
private const val LARGE_W = 430
private const val LARGE_H = 932

/** Stop 4 (0-indexed level 3) — see class KDoc "Anchor level." */
private const val ANCHOR_LEVEL = 3

@Composable
private fun TextContrastFrame(
    widthDp: Int,
    heightDp: Int,
    level: Int,
    content: @Composable () -> Unit,
) {
    val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(
            LocalVoxDimensions provides dims,
            LocalTextContrastColors provides textContrastColorsFor(level),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                content()
            }
        }
    }
}

// ── 1. Anchor (Stop 4 / level 3) — the established 4-bucket set ──────────

@PreviewTest
@Preview(name = "TextContrastScreen — anchor Stop 4 — Compact (320×600)", widthDp = COMPACT_W, heightDp = COMPACT_H)
@Composable
private fun TextContrastScreenAnchorCompact() {
    TextContrastFrame(COMPACT_W, COMPACT_H, ANCHOR_LEVEL) {
        TextContrastScreen(level = ANCHOR_LEVEL, onLevelChange = {}, onBack = {})
    }
}

@PreviewTest
@Preview(name = "TextContrastScreen — anchor Stop 4 — Compact-Short (355×640)", widthDp = COMPACT_SHORT_W, heightDp = COMPACT_SHORT_H)
@Composable
private fun TextContrastScreenAnchorCompactShort() {
    TextContrastFrame(COMPACT_SHORT_W, COMPACT_SHORT_H, ANCHOR_LEVEL) {
        TextContrastScreen(level = ANCHOR_LEVEL, onLevelChange = {}, onBack = {})
    }
}

@PreviewTest
@Preview(name = "TextContrastScreen — anchor Stop 4 — Regular (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun TextContrastScreenAnchorRegular() {
    TextContrastFrame(REG_W, REG_H, ANCHOR_LEVEL) {
        TextContrastScreen(level = ANCHOR_LEVEL, onLevelChange = {}, onBack = {})
    }
}

@PreviewTest
@Preview(name = "TextContrastScreen — anchor Stop 4 — Large (430×932)", widthDp = LARGE_W, heightDp = LARGE_H)
@Composable
private fun TextContrastScreenAnchorLarge() {
    TextContrastFrame(LARGE_W, LARGE_H, ANCHOR_LEVEL) {
        TextContrastScreen(level = ANCHOR_LEVEL, onLevelChange = {}, onBack = {})
    }
}

// ── 2. Other stops — Regular screen-class only ───────────────────────────

@PreviewTest
@Preview(name = "TextContrastScreen — Stop 1 Standard — Regular (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun TextContrastScreenStop1Standard() {
    TextContrastFrame(REG_W, REG_H, 0) {
        TextContrastScreen(level = 0, onLevelChange = {}, onBack = {})
    }
}

@PreviewTest
@Preview(name = "TextContrastScreen — Stop 2 — Regular (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun TextContrastScreenStop2() {
    TextContrastFrame(REG_W, REG_H, 1) {
        TextContrastScreen(level = 1, onLevelChange = {}, onBack = {})
    }
}

@PreviewTest
@Preview(name = "TextContrastScreen — Stop 3 — Regular (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun TextContrastScreenStop3() {
    TextContrastFrame(REG_W, REG_H, 2) {
        TextContrastScreen(level = 2, onLevelChange = {}, onBack = {})
    }
}

@PreviewTest
@Preview(name = "TextContrastScreen — Stop 5 Maximum — Regular (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun TextContrastScreenStop5Maximum() {
    TextContrastFrame(REG_W, REG_H, 4) {
        TextContrastScreen(level = 4, onLevelChange = {}, onBack = {})
    }
}

// ── 3. INV-9 whole-stack golden — Compact 320×600, Standard ──────────────
// header + slider + exemplar + reset render in ONE Composable already (the
// screen IS the whole stack) — this golden pins INV-9's own cited width
// (320×600) at Standard, independent of the AA/anchor demonstration above.

@PreviewTest
@Preview(name = "TextContrastScreen — INV-9 whole-stack — Compact 320×600, Standard", widthDp = COMPACT_W, heightDp = COMPACT_H)
@Composable
private fun TextContrastScreenWholeStackCompact() {
    TextContrastFrame(COMPACT_W, COMPACT_H, 0) {
        TextContrastScreen(level = 0, onLevelChange = {}, onBack = {})
    }
}

// ── 4. Retired 2026-09-29 — the Compact × font scale 2x cell witnessed an OS font
// scale the Engine no longer receives (pinned to 1.0 at the Activity context; registry.L8,
// Geometric Canon Amendment V). Cells 1–3 are the 1.0 witnesses.
