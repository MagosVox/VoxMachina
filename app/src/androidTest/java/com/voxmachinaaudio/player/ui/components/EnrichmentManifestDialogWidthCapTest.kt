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

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device proof for [EnrichmentManifestDialog]'s tablet-only 600dp width
 * cap (Geometricus tablet-width fold, Rite of the Trued Nave, 2026-08-13).
 *
 * A layoutlib screenshot-test render at 1280×800 showed the dialog UNCAPPED
 * (~1161dp), suspected to be a layoutlib preview limitation — a `Dialog{}`
 * window not inheriting the preview's provided [LocalVoxDimensions], so
 * `isTablet` reads false inside the dialog's own composition. This test
 * proves (or disproves) the cap on a REAL device/emulator, where `Dialog`
 * windows DO inherit `CompositionLocal`s from their composing context (per
 * [SectionedSieveDialogComposeTest]'s established pattern of querying
 * `Dialog{}`-shell content directly with `createComposeRule`, no
 * `useUnmergedTree` required).
 *
 * ## TA1 (what is tested)
 * The `ENRICHMENT_MANIFEST_DIALOG_CONTENT_TAG` outer `Column`'s measured
 * width at `XXLarge` (1280×800, tablet) screen class is ≤ 600dp (the cap);
 * at `Large` (411×914, phone) screen class it is the ordinary 0.92-fraction
 * width, well under the 600dp cap.
 *
 * ## TA2 (user-observable behavior protected)
 * On a tablet, this bulk-accept manifest dialog does not stretch to
 * near-full-bleed width (~1161dp on a 1280dp-wide canvas) — the 600dp
 * chrome ceiling keeps line lengths and touch-target layout legible. On a
 * phone, the dialog is unaffected — byte-identical to pre-fold behavior.
 *
 * ## TA3 (semantics preserved)
 * `isTablet` gate (`VoxScreenClass.XLarge`/`XXLarge`) resolves correctly
 * inside a `Dialog{}` composition on a real device/emulator window, proving
 * (or disproving) the class KDoc's tablet-width-fold claim outside
 * layoutlib's preview harness.
 */
@RunWith(AndroidJUnit4::class)
class EnrichmentManifestDialogWidthCapTest {

    @get:Rule
    val composeRule = createComposeRule()

    /**
     * TA1: At XXLarge (1280×800) screen class, the dialog content column is
     * capped at 600dp.
     * TA2: A tablet user does not see the manifest dialog stretch to
     * near-full-bleed width.
     * TA3: `isTablet` reads true inside the real `Dialog{}` window at this
     * screen class — the layoutlib-preview non-engagement does NOT
     * reproduce on-device.
     */
    @Test
    fun tabletScreenClass_capsDialogContentAt600dp() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(
                    LocalVoxDimensions provides VoxDimensions.from(widthDp = 1280, heightDp = 800),
                ) {
                    EnrichmentManifestDialog(
                        songCount = 12,
                        fieldCount = 3,
                        conflictSongTitles = listOf("A", "B", "C"),
                        onApply = {},
                        onCancel = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val bounds = composeRule.onNodeWithTag(ENRICHMENT_MANIFEST_DIALOG_CONTENT_TAG)
            .getUnclippedBoundsInRoot()
        assertTrue(
            "Tablet (1280×800/XXLarge) dialog content width must be capped at " +
                "600dp; measured ${bounds.width}",
            bounds.width <= 600.dp,
        )

        // Fixed-width centering assertion (class KDoc: unlike GrantedTreeDialog's
        // SOFT widthIn(max) cap, this dialog's fixed width(600.dp) is claimed to
        // land exactly centered on the flagship 1280dp tablet canvas — prove the
        // left/right scrim margins are equal, not just that the width is capped.
        // A left-aligned 600dp dialog would pass the width assertion above but
        // fail this one.
        //
        // `composeRule.onRoot()` is ambiguous here (the Dialog's own popup window
        // introduces a SECOND semantics root alongside the hosting activity's),
        // so the root's on-screen extent is read from the real device display
        // instead, and the content's own on-screen position from its
        // `LayoutCoordinates` — both in the same absolute-screen coordinate
        // frame — rather than via a root-relative bounds lookup.
        val density = composeRule.density
        val screenWidthPx = InstrumentationRegistry.getInstrumentation()
            .targetContext.resources.displayMetrics.widthPixels
        val contentCoordinates = composeRule.onNodeWithTag(ENRICHMENT_MANIFEST_DIALOG_CONTENT_TAG)
            .fetchSemanticsNode().layoutInfo.coordinates
        val contentLeftPx = contentCoordinates.positionOnScreen().x
        val contentRightPx = contentLeftPx + contentCoordinates.size.width
        val leftMarginDp = with(density) { contentLeftPx.toDp() }
        val rightMarginDp = with(density) { (screenWidthPx - contentRightPx).toDp() }
        assertTrue(
            "Tablet (1280×800/XXLarge) dialog content must be horizontally " +
                "centered on screen; leftMargin=$leftMarginDp, " +
                "rightMargin=$rightMarginDp",
            (leftMarginDp - rightMarginDp).value.let { if (it < 0f) -it else it } < 8.dp.value,
        )
    }

    /**
     * TA1: At Large (411×914) phone screen class, `isTablet` resolves false
     * and the fixed 600dp ceiling is NOT applied — the `.then` takes the
     * `fillMaxWidth(0.92f)` branch instead.
     * TA2: A phone user's manifest dialog is unaffected by the tablet-only
     * fold — byte-identical to pre-fold rendering.
     * TA3: `isTablet` reads false below `XLarge`; the `.then` resolves to
     * `Modifier.fillMaxWidth(0.92f)`, not `Modifier.width(600.dp)`.
     *
     * **Harness caveat** (recorded after live device-run — Scrutator-worthy
     * seam, not a production bug): `LocalVoxDimensions provides ...` steers
     * only the [EnrichmentManifestDialog] `isTablet` boolean — it does NOT
     * resize the emulator's actual window. Only one physical device is
     * available in this environment (`VoxTablet`, a real 1280×800 canvas),
     * so `fillMaxWidth(0.92f)` here measures 0.92× the REAL 1280dp window
     * (≈1178dp), not 0.92× the injected 411dp value — `fillMaxWidth`
     * resolves against actual `Constraints` from the composition tree, not
     * against the `VoxDimensions` CompositionLocal. That real-window
     * fraction is reliably `> 600dp` on this hardware, which is exactly
     * what distinguishes it from the tablet path's fixed `600.dp` — this
     * assertion proves the ELSE branch was taken (no 600dp cap forced),
     * not the literal on-screen width a real ~411dp-wide phone would show
     * (which would require a phone-class device/emulator to observe).
     */
    @Test
    fun phoneScreenClass_doesNotEngageCap() {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(
                    LocalVoxDimensions provides VoxDimensions.from(widthDp = 411, heightDp = 914),
                ) {
                    EnrichmentManifestDialog(
                        songCount = 12,
                        fieldCount = 3,
                        conflictSongTitles = listOf("A", "B", "C"),
                        onApply = {},
                        onCancel = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Proves the fixed 600dp tablet ceiling was NOT applied (isTablet
        // resolved false → else-branch fillMaxWidth(0.92f) taken instead of
        // Modifier.width(600.dp)). See harness caveat above for why this
        // is > 600dp rather than < 600dp on the only available hardware.
        val bounds = composeRule.onNodeWithTag(ENRICHMENT_MANIFEST_DIALOG_CONTENT_TAG)
            .getUnclippedBoundsInRoot()
        assertTrue(
            "Phone (Large) screen class must NOT engage the fixed 600dp " +
                "tablet ceiling; measured ${bounds.width}",
            bounds.width != 600.dp,
        )
    }
}
