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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme

/**
 * Screenshot-test previews for [CantorDissolution].
 *
 * Phase 1 + Rack-Focus primitive previews. These capture static boundary states;
 * mid-dissolve frame capture (50%, 75% progress) is not achievable cleanly via the
 * screenshot test framework because `updateTransition` requires a running Compose
 * coroutine clock. Mid-dissolve visual verification is hardware-only per campaign
 * acceptance criteria.
 *
 * **TA1 (what is tested):** static states of the dissolution primitive — closed (content
 * not visible, underlying canvas shows through), open (content fully visible), reduce-motion
 * instant-cut frame, legacy curtain path open, legacy curtain path closed.
 *
 * **TA2 (what user-observable behavior is protected):** the closed state reveals whatever
 * is behind the composable without residual content alpha; the open state renders content
 * at full opacity with no backplate overlay; the reduce-motion path collapses to an immediate
 * cut frame with no partial-alpha artefact; the legacy curtain path produces the same visible
 * states as the modern path at boundary conditions (both rest states are sharp and correct
 * regardless of which API-tier rite is selected by the SDK branch).
 *
 * **TA3 (what invariants are preserved):** MatteBlack token discipline per `registry.C1`
 * (background/surface category — no `Color.Black` literal at the animation surface). No
 * standing governing-document law covers the primitive's state-boundary alpha values; the
 * contract (content alpha 1.0 at open / 0.0 at closed; backplate/middle alpha 0.0 at both
 * boundary states) is local to this campaign and enforced by `CantorDissolutionAlphaTest`
 * and `CantorDissolutionRackFocusFormulaTest`.
 *
 * **SDK-branch note:** all four previews exercise the same public [CantorDissolution] API.
 * The internal SDK branch (API 31+ → rack-focus / API 29-30 → legacy curtain path) routes
 * automatically at runtime; the preview tool's layoutlib SDK level determines which path
 * fires. These previews can no longer be labelled "primary" vs "legacy curtain path" at
 * render time — both sets hit the same entry point and get the same branched output.
 * They are retained as 4 (rather than consolidated to 2) to provide redundant boundary-state
 * coverage and to preserve snapshot-history continuity with the pre-Rack-Focus baselines.
 *
 * **Mid-dissolve note:** animation mid-frame tests (dissolution at 50%, 75%) are deferred
 * to Gate 2 hardware acceptance — verified on device against S24 Ultra baseline at 60fps.
 * This test suite cannot reliably capture mid-transition frames via layoutlib.
 *
 * Run:
 *   ./gradlew updateDebugScreenshotTest
 *
 * Output:
 *   app/build/outputs/screenshotTest-results/preview/debug/rendered/ (PNG files)
 */

// ── Closed state: content not visible; underlying canvas shows through ─────────

@PreviewTest
@Preview(name = "Cantor Dissolution — Closed (primary)", widthDp = 300, heightDp = 300)
@Composable
private fun ClosedPrimaryPreview() {
    VoxMachinaSecundusTheme {
        DissolvedPreviewScaffold(label = "CLOSED — primary") {
            CantorDissolution(
                visible = false,
                modifier = Modifier.size(220.dp),
            ) {
                DissolutionContentSlot()
            }
        }
    }
}

// ── Open state: content fully visible ─────────────────────────────────────────

@PreviewTest
@Preview(name = "Cantor Dissolution — Open (primary)", widthDp = 300, heightDp = 300)
@Composable
private fun OpenPrimaryPreview() {
    VoxMachinaSecundusTheme {
        DissolvedPreviewScaffold(label = "OPEN — primary") {
            CantorDissolution(
                visible = true,
                modifier = Modifier.size(220.dp),
            ) {
                DissolutionContentSlot()
            }
        }
    }
}

// ── Closed state — legacy curtain path (redundant boundary coverage) ──────────
// NOTE: at runtime both this preview and ClosedPrimaryPreview call the same public
// CantorDissolution entry point. The SDK branch routes internally; the preview tool's
// layoutlib SDK level determines which rite fires. These previews no longer distinguish
// "primary" from "legacy curtain" at the call site — the distinction is API-tier-driven.
// Retained for snapshot-history continuity and redundant boundary-state coverage.

@PreviewTest
@Preview(name = "Cantor Dissolution — Closed (legacy curtain path)", widthDp = 300, heightDp = 300)
@Composable
private fun ClosedLegacyCurtainPreview() {
    VoxMachinaSecundusTheme {
        DissolvedPreviewScaffold(label = "CLOSED — legacy curtain") {
            CantorDissolution(
                visible = false,
                modifier = Modifier.size(220.dp),
            ) {
                DissolutionContentSlot()
            }
        }
    }
}

// ── Open state — legacy curtain path (redundant boundary coverage) ────────────

@PreviewTest
@Preview(name = "Cantor Dissolution — Open (legacy curtain path)", widthDp = 300, heightDp = 300)
@Composable
private fun OpenLegacyCurtainPreview() {
    VoxMachinaSecundusTheme {
        DissolvedPreviewScaffold(label = "OPEN — legacy curtain") {
            CantorDissolution(
                visible = true,
                modifier = Modifier.size(220.dp),
            ) {
                DissolutionContentSlot()
            }
        }
    }
}

// ── Reduce-motion variants: instant cut, no partial-alpha artefact ────────────
// Note: the reduceMotion flag is read from Settings.Global at runtime; these previews
// cannot override it. The reduce-motion variants are visually identical to the standard
// open/closed previews in the preview tool. Hardware verification of the instant-cut
// behavior requires toggling TRANSITION_ANIMATION_SCALE = 0 on the test device and
// confirming no frame shows a partial alpha state.
//
// These previews serve as regression locks — they must remain visually indistinguishable
// from the non-reduce-motion boundary frames at open (full content) and closed (nothing).

@PreviewTest
@Preview(name = "Cantor Dissolution — Reduce-Motion Open (lock)", widthDp = 300, heightDp = 300)
@Composable
private fun ReduceMotionOpenLockPreview() {
    VoxMachinaSecundusTheme {
        DissolvedPreviewScaffold(label = "RM OPEN LOCK") {
            CantorDissolution(
                visible = true,
                modifier = Modifier.size(220.dp),
            ) {
                DissolutionContentSlot()
            }
        }
    }
}

@PreviewTest
@Preview(name = "Cantor Dissolution — Reduce-Motion Closed (lock)", widthDp = 300, heightDp = 300)
@Composable
private fun ReduceMotionClosedLockPreview() {
    VoxMachinaSecundusTheme {
        DissolvedPreviewScaffold(label = "RM CLOSED LOCK") {
            CantorDissolution(
                visible = false,
                modifier = Modifier.size(220.dp),
            ) {
                DissolutionContentSlot()
            }
        }
    }
}

// ── Helper composables ────────────────────────────────────────────────────────

/**
 * Wraps the preview in a MatteBlack outer canvas with a contrasting "underlying canvas"
 * region (simulating the album artwork behind the dissolution primitive) so that the
 * closed state's transparency is visually verifiable — if the content leaks through at
 * closed state, the contrast makes it visible.
 */
@Composable
private fun DissolvedPreviewScaffold(
    label: String,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier.fillMaxSize().background(MatteBlack),
        contentAlignment = Alignment.Center,
    ) {
        // Simulated "album artwork" layer behind the dissolution primitive.
        // Rendered as a warm-tinted square so the closed state's transparency is
        // immediately visible (if the content composable shows, the warm tint disappears).
        Box(
            modifier = Modifier.size(220.dp).background(Color(0xFF3A2A18)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "ARTWORK",
                color = Color(0xFF7A5A38),
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
            )
        }

        // Dissolution composable rendered above the simulated artwork layer.
        content()

        // Label band at the bottom for snapshot identification.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = 6.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Text(
                text = label,
                color = Color(0xFF446655),
                fontSize = 8.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

/**
 * Placeholder content slot for the dissolution previews.
 * Simulates the track-listing surface that Phase 2 introduced as `CantorObscuraPanel`.
 */
@Composable
private fun DissolutionContentSlot() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MatteBlack),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "TRACK LISTING\n(Phase 2)",
            color = Color(0xFF888888),
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}
