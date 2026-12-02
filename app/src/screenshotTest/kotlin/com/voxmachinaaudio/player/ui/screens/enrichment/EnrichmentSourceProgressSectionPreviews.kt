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

package com.voxmachinaaudio.player.ui.screens.enrichment

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.data.enrichment.EnrichmentProgressStatus
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Render proof for [EnrichmentSourceProgressSection] — Rite of the Legible
 * Vigil, Gate 2 ("UI"), extended at Gate 3 (Errant/Scrutator-Primus pre-merge
 * scour fixes). `memory/proposed/campaign_rite_of_the_legible_vigil.md`
 * §3.1/§3.3/§3.4/§4/§5 G2, §15 Gate 3 record. Cures the Logis P0 (no artifact
 * exercising status -> composable -> rendered output): every reachable
 * [EnrichmentProgressStatus] branch gets its own golden, so the dumb
 * renderer's own state machine (cog visibility, bar presence/fraction, the
 * §3.4 reassurance caption gating, and the §3.4 "wrap not truncate" P1 fix)
 * is proven host-side without a physical device.
 *
 * **Gate 3 fix proof (Errant top finding) — every non-Identifying/
 * AllProcessed golden below now passes a NON-zero `x` alongside its own `y`**
 * (e.g. [EnrichmentSourceProgressSectionRateLimitedHoursPreview] carries
 * `x = 300, y = 500`), proving the bar renders the LIVE partial fraction on
 * every variant rather than the Gate-2 held-state hack's own reset-to-`0`/`0`
 * on a fresh composition (this preview harness's own composition IS fresh
 * every render, so a regression back to that bug would show as an EMPTY bar
 * on every one of these goldens).
 *
 * EVIDENTIARY / RENDER-PROOF, mirrors [EnrichmentReviewArtPreviews]'s theme-
 * wrapper + fixed-dp-frame pattern verbatim. Run:
 * `./gradlew :app:updateDebugScreenshotTest --tests "*EnrichmentSourceProgressSection*"`
 * then `./gradlew :app:validateDebugScreenshotTest --tests "*EnrichmentSourceProgressSection*"`.
 */
private const val REG_W = 390
private const val REG_H = 240

// The §3.4/G2-INV-C1 caption-fit proof — Compact width, doubled font scale.
private const val FIT_W = 320
private const val FIT_H = 700

@Composable
private fun ProgressSectionFrame(
    widthDp: Int = REG_W,
    heightDp: Int = REG_H,
    content: @Composable () -> Unit,
) {
    val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(16.dp),
            ) {
                content()
            }
        }
    }
}

// ── 1. Identifying — cog + bar (~1%) + status line, NO reassurance caption ──

@PreviewTest
@Preview(name = "EnrichmentSourceProgressSection — Identifying, x=40/y=3000 (390×240)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentSourceProgressSectionIdentifyingPreview() {
    ProgressSectionFrame {
        EnrichmentSourceProgressSection(status = EnrichmentProgressStatus.Identifying(x = 40, y = 3000))
    }
}

// ── 2. RateLimited, hours-scale countdown — LIVE bar (x=300/y=500) + status + caption, NO cog ──
// Gate 3 fix proof (Errant top finding): x is NON-zero here, proving the bar
// renders the live partial fraction rather than a Gate-2 held-state 0/0 reset.

@PreviewTest
@Preview(name = "EnrichmentSourceProgressSection — RateLimited, 2 hr countdown (390×240)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentSourceProgressSectionRateLimitedHoursPreview() {
    ProgressSectionFrame {
        EnrichmentSourceProgressSection(
            status = EnrichmentProgressStatus.RateLimited(x = 300, y = 500, remainingMs = 2 * 60 * 60 * 1000L),
        )
    }
}

// ── 3. RateLimited, floor case (200ms) — proves "resuming shortly", never "0 sec" ──

@PreviewTest
@Preview(name = "EnrichmentSourceProgressSection — RateLimited, floor case 200ms (390×240)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentSourceProgressSectionRateLimitedFloorPreview() {
    ProgressSectionFrame {
        EnrichmentSourceProgressSection(status = EnrichmentProgressStatus.RateLimited(x = 300, y = 500, remainingMs = 200L))
    }
}

// ── 4. PacingThrottled — "resuming shortly" + caption, no cog, LIVE bar (x=300/y=500) ──

@PreviewTest
@Preview(name = "EnrichmentSourceProgressSection — PacingThrottled (390×240)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentSourceProgressSectionPacingThrottledPreview() {
    ProgressSectionFrame {
        EnrichmentSourceProgressSection(status = EnrichmentProgressStatus.PacingThrottled(x = 300, y = 500))
    }
}

// ── 5. Paused (device-posture halt reused from LoudnessAcquisitionStatus) + caption, LIVE bar ──

@PreviewTest
@Preview(name = "EnrichmentSourceProgressSection — Paused, thermal ceiling (390×240)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentSourceProgressSectionPausedPreview() {
    ProgressSectionFrame {
        EnrichmentSourceProgressSection(
            status = EnrichmentProgressStatus.Paused(x = 300, y = 500, reason = LoudnessAcquisitionStatus.PAUSED_FOR_HEAT),
        )
    }
}

// ── 6. Offline — status only, no cog, no caption, LIVE bar (x=300/y=500) ──

@PreviewTest
@Preview(name = "EnrichmentSourceProgressSection — Offline (390×240)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentSourceProgressSectionOfflinePreview() {
    ProgressSectionFrame {
        EnrichmentSourceProgressSection(status = EnrichmentProgressStatus.Offline(x = 300, y = 500))
    }
}

// ── 6b. MissingPrerequisite (Gate 3, LV-1 [P1]) — fingerprint-compute off, no cog, NO caption ──

@PreviewTest
@Preview(name = "EnrichmentSourceProgressSection — MissingPrerequisite, fingerprint off (390×240)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentSourceProgressSectionMissingFingerprintPreview() {
    ProgressSectionFrame {
        EnrichmentSourceProgressSection(
            status = EnrichmentProgressStatus.MissingPrerequisite(
                x = 0,
                y = 3000,
                missingToggle = EnrichmentProgressStatus.MissingToggle.FINGERPRINT_COMPUTE_OFF,
            ),
        )
    }
}

// ── 6c. MissingPrerequisite (Gate 3, LV-1 [P1]) — the symmetric egress-off direction ──

@PreviewTest
@Preview(name = "EnrichmentSourceProgressSection — MissingPrerequisite, lookups off (390×240)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentSourceProgressSectionMissingLookupPreview() {
    ProgressSectionFrame {
        EnrichmentSourceProgressSection(
            status = EnrichmentProgressStatus.MissingPrerequisite(
                x = 40,
                y = 3000,
                missingToggle = EnrichmentProgressStatus.MissingToggle.NETWORK_LOOKUP_OFF,
            ),
        )
    }
}

// ── 7. NothingToIdentify — status line only, NO bar ──

@PreviewTest
@Preview(name = "EnrichmentSourceProgressSection — NothingToIdentify (390×240)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentSourceProgressSectionNothingToIdentifyPreview() {
    ProgressSectionFrame {
        EnrichmentSourceProgressSection(status = EnrichmentProgressStatus.NothingToIdentify)
    }
}

// ── 8. AllProcessed — full bar, "All songs processed", no cog, no caption ──

@PreviewTest
@Preview(name = "EnrichmentSourceProgressSection — AllProcessed, total=3000 (390×240)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentSourceProgressSectionAllProcessedPreview() {
    ProgressSectionFrame {
        EnrichmentSourceProgressSection(status = EnrichmentProgressStatus.AllProcessed(total = 3000))
    }
}

// ── 9 / 10. Retired — the Compact × font scale 2.0 wrap proofs (caption, MissingPrerequisite
// label) witnessed an OS font scale the Engine no longer receives: font scale is pinned to 1.0
// at the Activity context (Regent ruling 2026-09-29, registry.L8, Geometric Canon Amendment V). The
// `maxLines` guards they proved remain in the composable; at 1.0 the text fits without wrapping.
