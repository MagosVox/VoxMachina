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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.ui.components.QueueRail
import com.voxmachinaaudio.player.ui.theme.BadgeLosslessProcessing
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.OutfitFontFamily
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.QUEUE_OPEN_ART_SCALE_CEILING
import com.voxmachinaaudio.player.ui.util.QUEUE_OPEN_ART_SCALE_FLOOR
import com.voxmachinaaudio.player.ui.util.ResolvedBudget
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.TABLET_CHROME_3BUTTON_DP
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import com.voxmachinaaudio.player.ui.util.isLandscapeShaped
import com.voxmachinaaudio.player.ui.util.queueOpenArtScale
import com.voxmachinaaudio.player.ui.util.queueOpenRailHeightDp
import com.voxmachinaaudio.player.ui.util.HEADER_TOP_INSET_DP
import com.voxmachinaaudio.player.ui.util.INLINE_HEADER_DP
import com.voxmachinaaudio.player.ui.util.LANDSCAPE_TOP_BREATH_DP
import com.voxmachinaaudio.player.ui.util.LUX_UNDERLINE_DP
import com.voxmachinaaudio.player.ui.util.OUTER_BOTTOM_PAD_DP
import com.voxmachinaaudio.player.ui.util.READOUT_LINE_GAP_DP
import com.voxmachinaaudio.player.ui.util.READOUT_MIN_DP
import com.voxmachinaaudio.player.ui.util.READOUT_TOP_SPACER_DP
import com.voxmachinaaudio.player.ui.util.TIMES_ROW_GAP_DP
import com.voxmachinaaudio.player.ui.util.TITLE_ARTIST_GAP_DP
import com.voxmachinaaudio.player.ui.util.resolveNowPlayingBudget
import com.voxmachinaaudio.player.ui.util.tabletLandscapeQueueOpenArtScaleFloor

/**
 * NowPlaying evidentiary renders — campaign "The Enthroned Procession," ruling
 * E11: "each gate produces evidentiary renders at the REAL dp BEFORE its visual
 * shape is inscribed as sealed." `NowPlayingScreen` is VM-locked (driven by a
 * live `queueSnapshot` StateFlow, no fixture seam) and unpreviewable in
 * isolation — this file follows the `NowPlayingLayoutBudgetPreviews.kt`
 * diagnostic-skeleton pattern (Phase II Gate 7 precedent): real layout math,
 * placeholder art boxes, real chrome shape.
 *
 * **Gate E4 (The Excision, Regent ruling 2026-07-13, on live emulator
 * evidence) — "single throne."** The visible peek presentation this file
 * previously witnessed (art-scoped ghost transform, metadata-alpha ramp,
 * wide-layout flank derivation) is RETIRED: art-only ghosts carried no
 * information and read as busy. Those frames are excised WITH the production
 * code and `ProcessionLogic.kt` functions they witnessed — no dormant
 * evidentiary coverage for retired UI, per the no-sprawl law. What remains:
 * the two Gate E3 queue-open derived-clamp frames (their evidence stands
 * unchanged — the clamp is an orthogonal concern to the retired peeks) plus
 * ONE new frame witnessing the current end state: the single throne at rest,
 * honest-budget art centered, no peeks.
 *
 * **Every scale/alpha/fraction/dp value rendered below is COMPUTED in the
 * preview body from the actual Gate E1 (`resolveNowPlayingBudget`,
 * `isLandscapeShaped`) and Gate E3 (`ProcessionLogic.kt` — `queueOpenArtScale`,
 * `queueOpenRailHeightDp`) pure functions — no hand-typed magic numbers.**
 *
 * **TA1:** each `@Preview` renders [ProcessionEvidenceFrame] /
 * [QueueOpenSkeleton] — the real `resolveNowPlayingBudget` +
 * `queueOpenArtScale` arithmetic against a fixed (widthDp, heightDp) device
 * fixture — annotated in-frame with the computed values (`ValuesCaption`); a
 * human reviewer reads the RENDERED actual, there is no reference-image diff
 * (see "EVIDENTIARY ONLY" below).
 *
 * **TA2:** on every landscape geometry this file renders, the queue-open
 * state (art shrunk to make room for the queue rail) shows no clipping and no
 * rail/art overlap — a listener who opens the queue mid-playback on any of
 * these canvases sees both the shrunk artwork and the full track list.
 *
 * **TA3:** preserves the Gate E3 D2 derived-clamp invariant (this file's own
 * `QueueOpenSkeleton` KDoc, "two-question structural analysis") — the freed
 * gap after art shrink always clears `railHeightDp + margin`; preserves the
 * Gate 0 "before" witness for the Raised Throne rite at each new landscape
 * size (campaign `memory/proposed/campaign_rite_of_the_raised_throne.md` §5).
 *
 * EVIDENTIARY ONLY, NOT FOR COMMIT-GATED SEALING. Run:
 * `./gradlew :app:validateDebugScreenshotTest --tests "*ProcessionEvidentiary*"`
 * (read-only — these previews have no reference images and will report as
 * MISSING; the RENDERED actuals under
 * `app/build/outputs/screenshotTest-results/preview/debug/rendered/` are the
 * deliverable). Do NOT run `updateDebugScreenshotTest` against this file.
 */
private const val PROCESSION_ART_COLOR = 0xFF3A3A3AL

// Rite of the Raised Throne, Gate 0 Fixup 2 (Scrutator P1, pass 2) — device-
// measured TRUE tablet chrome (Scaffold + VoxBottomBar's Material3
// NavigationBar, which is ALWAYS space-reserving), not the OS-only
// status+nav inset. Measured 2026-09-28 on the VoxTablet emulator
// (1280×800 @ 160dpi) via `uiautomator dump`: 3-button-nav Scaffold content
// region resolves to canvas height 639 (800 - 639 = 161dp consumed). Mirrors
// NowPlayingBudgetTest.kt's RT_TABLET_CHROME_3BUTTON_DP and
// NowPlayingLayoutBudgetPreviews.kt's constant of the same name verbatim.
// `ProcessionEvidenceFrame` (below) takes `canvasHeightDp = heightDp.toFloat()`
// directly — unlike the layout-budget file's LocalConfiguration-derived
// canvas, this file's convention has always been to subtract insets (when at
// all) directly at the call site, so the Gate-0-added cells below pass
// `heightDp - RT_TABLET_CHROME_3BUTTON_DP` both to their own `@Preview`
// annotation AND to `QueueOpenSkeleton`'s `heightDp` parameter (which feeds
// both `VoxDimensions.from` and `canvasHeightDp` — harmless here since
// `VoxScreenClass` buckets on width alone and `orientation` is pinned
// `Landscape` throughout this file, so `shortScreen` never fires regardless
// of the height value threaded through). The pre-Gate-0 cells (Single Throne
// AT REST 1280×800, the two original QUEUE FULLY OPEN 1280×800/1280×650
// frames) are untouched — this file never modeled insets before Gate 0, and
// they carry no Fabricator-brief mandate to gain one now.
// Rite of the Raised Throne, Gate 1 obligation 4 (C5, SOLVED): canonical import from
// NowPlayingBudget.kt, not a hand-copy — value unchanged (161dp).
private const val RT_TABLET_CHROME_3BUTTON_DP = TABLET_CHROME_3BUTTON_DP

// ── Shared skeleton scaffold ─────────────────────────────────────────────────

/**
 * Computes the real [ResolvedBudget] for ([widthDp], [heightDp]) and hands it
 * to [content] alongside the derived `contentWidthDp`/`canvasHeightDp`/
 * `landscapeShaped` — the same values `NowPlayingScreen`'s own
 * `BoxWithConstraints` derives in production. The content [Box] is inset by
 * `dims.horizontalPadding` on both sides so its rendered width literally
 * EQUALS `contentWidthDp`.
 */
@Composable
private fun ProcessionEvidenceFrame(
    widthDp: Int,
    heightDp: Int,
    caption: String,
    content: @Composable BoxScope.(
        dims: VoxDimensions,
        resolved: ResolvedBudget,
        contentWidthDp: Float,
        canvasHeightDp: Float,
        landscapeShaped: Boolean,
    ) -> Unit,
) {
    val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp, orientation = VoxOrientation.Landscape)
    val contentWidthDp = widthDp.toFloat() - 2f * dims.horizontalPadding.value

    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(modifier = Modifier.fillMaxSize().background(MatteBlack)) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Caption band — mirrors NowPlayingLayoutBudgetPreviews' label band.
                    Box(
                        modifier = Modifier.fillMaxWidth().background(Color(0xFF0A1A1A)).padding(4.dp),
                    ) {
                        Text(caption, color = Color(0xFF66CC99), fontSize = 9.sp, fontWeight = FontWeight.Medium)
                    }

                    // The content box is the canvas the budget solves for: the preview's height less the caption
                    // band above it (measured, `weight(1f)`) and less the values band the skeleton keeps free at its
                    // top ([HARNESS_VALUES_BAND_DP]). With no safety margin on the cover, an unsubtracted band
                    // would overflow the column, so the canvas is what the box really has.
                    BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = dims.horizontalPadding)) {
                        val canvasHeightDp = maxHeight.value - HARNESS_VALUES_BAND_DP
                        val text = rememberMirrorTextHeights(dims, contentWidthDp)
                        val resolved = resolveNowPlayingBudget(
                            canvasHeightDp = canvasHeightDp,
                            contentWidthDp = contentWidthDp,
                            dims = dims,
                            text = text,
                        )
                        val landscapeShaped = isLandscapeShaped(canvasHeightDp = canvasHeightDp, contentWidthDp = contentWidthDp)
                        content(dims, resolved, contentWidthDp, canvasHeightDp, landscapeShaped)
                    }
                }
            }
        }
    }
}

/** The band at the top of the evidence frame's content box that the values caption overlays; not part of the canvas. */
private const val HARNESS_VALUES_BAND_DP = 22f

@Composable
private fun ArtBox(modifier: Modifier, label: String, colorArgb: Long) {
    Box(modifier = modifier.background(Color(colorArgb)), contentAlignment = Alignment.Center) {
        Text(label, color = Color.LightGray, textAlign = TextAlign.Center, fontSize = 9.sp)
    }
}

@Composable
private fun ValuesCaption(text: String, modifier: Modifier = Modifier) {
    Box(modifier = modifier.background(Color(0xCC000000)).padding(4.dp)) {
        Text(text, color = Color(0xFFCCAA66), fontSize = 8.sp)
    }
}

/** `honestArtDp` — the Gate E1 height-derived dp art size, width-independent. */
private fun honestArtDp(resolved: ResolvedBudget, contentWidthDp: Float): Float =
    resolved.artworkFraction * contentWidthDp

// ── Frame — SINGLE THRONE AT REST (Gate E4 end-state witness) ────────────────

@PreviewTest
@Preview(name = "Procession — Single Throne AT REST 1280×800 (Gate E4 end state)", widthDp = 1280, heightDp = 800)
@Composable
private fun SingleThroneAtRest1280x800() {
    ProcessionEvidenceFrame(
        widthDp = 1280,
        heightDp = 800,
        caption = "Single Throne AT REST 1280×800 — Gate E4 (The Excision, Regent ruling 2026-07-13) end-state witness",
    ) { _, resolved, contentWidthDp, canvasHeightDp, landscapeShaped ->
        val honestArt = honestArtDp(resolved, contentWidthDp)

        ValuesCaption(
            "canvasHeightDp=%.0f contentWidthDp=%.1f landscapeShaped=$landscapeShaped | ".format(canvasHeightDp, contentWidthDp) +
                "artworkFraction=%.3f honestArtDp=%.1f deficitWarning=%s — honest budget art, centered, NO peeks".format(
                    resolved.artworkFraction, honestArt, resolved.deficitWarning,
                ),
            modifier = Modifier.align(Alignment.TopCenter),
        )
        // The single throne: one card, centered, sized to the Gate E1 honest
        // maximum. This is the ENTIRE wide-landscape presentation post-Gate-E4
        // — no flank, no ghosts, no contentPadding delta from portrait's own
        // pager. Adjacent pages (0/1/3/4) still exist in the 5-page pager
        // (invisible correctness — §11 settle-await guard, ±2 prewarm) but are
        // never visibly shown at rest; this frame witnesses exactly what a
        // listener sees.
        Column(modifier = Modifier.align(Alignment.BottomCenter), horizontalAlignment = Alignment.CenterHorizontally) {
            ArtBox(
                modifier = Modifier.width(honestArt.dp).aspectRatio(1f),
                label = "CENTER\nhonestArt=%.0fdp\n(single throne)".format(honestArt),
                colorArgb = PROCESSION_ART_COLOR,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text("Track Title", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text("Artist", color = Color.White.copy(alpha = 0.85f), fontSize = 11.sp)
        }
    }
}

// ── Gate E3 named question: QUEUE FULLY OPEN (queueTransition=1.0) ───────────
// SURVIVES Gate E4 — the D2 recede-baseline viability witness (campaign doc §7
// Gate E3): does 0.55×honestArt + rail + metadata + scrubber + transport
// chrome fit the canvas without occlusion? See `QueueOpenSkeleton`'s KDoc for
// the two-question structural analysis (whole-canvas fit vs rail/shrunk-art
// visual overlap) this frame answers with the REAL `QueueRail` composable,
// not a stand-in. Orthogonal concern to the retired peek presentation — this
// evidence stands unchanged.

/**
 * QueueRail previewability verdict: **REAL component, not a stand-in.**
 * `QueueRail(displayOrder: List<QueueDisplayEntry>, currentDisplayIndex,
 * initialDisplayIndex, onTrackTap, onTrackRemove?, onTrackMove?,
 * reorderEnabled, modifier)` (`QueueRail.kt:127-136`) takes zero
 * ViewModel/StateFlow dependencies — every parameter is plain data or a
 * callback lambda. `QueueDisplayEntry` (`TrackQueue.kt`) is a public, trivially
 * constructible data class (`displayIndex, rawIndex, entryId, request:
 * OneFilePlaybackRequest`). This fixture list feeds the REAL composable
 * directly; its REAL intrinsic height (thumbnail + spacer + title/artist text,
 * `QueueRail.kt:339-489`) is whatever Compose measures in the render — not an
 * estimate substituting for it.
 */
private val gate3FixtureQueue: List<QueueDisplayEntry> = listOf(
    "Aurora Drift" to "Kestrel Loom",
    "Nine Static Hours" to "Vell & Ashgrove",
    "The Long Corridor" to "Marrow Quartet",
    "Salt Bloom" to "Kestrel Loom",
    "Undertow" to "Marrow Quartet",
    "Glasswing" to "Vell & Ashgrove",
).mapIndexed { index, (title, artist) ->
    QueueDisplayEntry(
        displayIndex = index,
        rawIndex = index,
        entryId = 9000L + index,
        request = OneFilePlaybackRequest(
            id = 9000L + index,
            uriString = "content://gate3fixture/$index",
            displayName = title,
            artist = artist,
        ),
    )
}

/**
 * Gate E3 named question, evidentiary witness — D2 = recede baseline +
 * DERIVED squat clamp (Regent-ruled 2026-07-13). Structural mirror of
 * `NowPlayingScreen.kt`'s "Center page — art + queue rail container" —
 * `Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter)`
 * wrapping the art (`graphicsLayer scale = lerp(1, queueOpenArtScaleTarget,
 * queueTransition)`, `TransformOrigin(0.5f, 0f)` — top-anchored, UNSCALED
 * layout height stays `honestArtDp`, per that Box's own comment: "graphicsLayer
 * scale shrinks art visually without affecting layout, so metadata below never
 * moves") and the REAL `QueueRail`, `Modifier.align(Alignment.BottomCenter)
 * .fillMaxWidth()` — the SAME modifier shape production uses.
 *
 * **Two-question structural analysis (worked through before fabricating this
 * frame, not assumed):**
 *  1. **Whole-canvas fit (INV-E1b).** The art+rail Box's own LAYOUT height is
 *     `max(honestArtDp, queueRail's own intrinsic height)` — Compose Box
 *     sizing, UNAFFECTED by `graphicsLayer` (paint-only). `QueueRail`'s
 *     intrinsic height (~thumbnail + spacer + 2 text lines, well under
 *     150dp at any bucket) is far smaller than `honestArtDp` (217-367dp at
 *     the witnessed geometries) in BOTH frames below — so the Box's height
 *     stays `honestArtDp`, IDENTICAL to the non-queue-open case, and the
 *     TOTAL column height is therefore IDENTICAL to what Gate E1 already
 *     proved fits (`INV-E1b`, zero occlusion) — this holds regardless of the
 *     next question's verdict.
 *  2. **Rail vs shrunk-art visual overlap — the question the Gate E3 close
 *     CLOSES rather than merely witnesses.** Pre-close, the shrunk art
 *     painted from `y=0` to `y=0.55×honestArtDp` unconditionally, and the
 *     freed gap (`honestArtDp × 0.45`) fell short of the rail's own height at
 *     the squat 1280×650 geometry — a witnessed ~10.4dp overlap. Post-close,
 *     [queueOpenArtScale] (`ProcessionLogic.kt`) DERIVES the shrink target so
 *     the freed gap (`honestArtDp × (1 - queueOpenArtScale)`) always clears
 *     `railHeightDp + margin` — inert at 1280×800 (0.55 already cleared it),
 *     firing at 1280×650 (art concedes to ~0.465 instead of 0.55).
 */
@Composable
private fun QueueOpenSkeleton(widthDp: Int, heightDp: Int, deviceLabel: String) {
    ProcessionEvidenceFrame(
        widthDp = widthDp,
        heightDp = heightDp,
        caption = "$deviceLabel — Gate E3 QUEUE FULLY OPEN witness (queueTransition=1.0, D2 recede-baseline viability)",
    ) { dims, resolved, contentWidthDp, canvasHeightDp, _ ->
        val honestArt = honestArtDp(resolved, contentWidthDp)

        // Analytical cross-check of QueueRail's own intrinsic height (thumbnail +
        // spacer + title/artist lines) — printed alongside the REAL rendered rail
        // so a reviewer can compare estimate vs actual pixels. Same formula as
        // ProcessionLogic.queueOpenRailHeightDp — called directly (not
        // reimplemented) so this witness and the wiring it validates never drift.
        val railLabelLineHeightDp = with(LocalDensity.current) {
            MaterialTheme.typography.labelSmall.lineHeight.toDp().value
        }
        val railEstimatedHeightDp = queueOpenRailHeightDp(
            queueThumbnailWidthDp = dims.queueThumbnailWidth.value,
            labelLineHeightDp = railLabelLineHeightDp,
        )

        // Gate E3 close — D2 = recede baseline + DERIVED squat clamp (Regent-ruled
        // 2026-07-13). Production formula verbatim (NowPlayingScreen.kt's
        // `queueOpenArtScaleTarget` derivation + its three `lerp(1f,
        // queueOpenArtScaleTarget, queueTransition)` consumption sites): the fixed
        // 0.55 is now a CEILING, not a literal — `queueOpenArtScale` derives the
        // minimum shrink that clears the rail, inert wherever 0.55 already does.
        // Rite of the Raised Throne, Gate 1 reopen (Lever D): production's tabletLandscape
        // floor, mirrored so this witness stays "formula verbatim" (inert at both cells
        // this file renders — 1280×800 / 1280×650 sit above the old floor). The cohort
        // is read from the budget (`resolved.tabletLandscape`), exactly as production does.
        val queueOpenScale = queueOpenArtScale(
            honestArtDp = honestArt,
            railHeightDp = railEstimatedHeightDp,
            floor = if (resolved.tabletLandscape) tabletLandscapeQueueOpenArtScaleFloor(honestArt) else QUEUE_OPEN_ART_SCALE_FLOOR,
        )
        val clampInert = queueOpenScale >= QUEUE_OPEN_ART_SCALE_CEILING - 0.0001f
        val shrunkArtHeightDp = honestArt * queueOpenScale
        val freedGapDp = honestArt - shrunkArtHeightDp
        val railFitsFreedGap = railEstimatedHeightDp <= freedGapDp
        val railOverflowDp = (railEstimatedHeightDp - freedGapDp).coerceAtLeast(0f)

        // The measured text the budget solved with (title block and times row), and the bottom-anchored model of the
        // screen: the column pads the top inset and the bottom pad, the cover unit is pinned
        // under the header strip, the art gap is the minimum to the title and a weighted spacer takes the slack so
        // the title block sits on the seek bar. RESOLVED spacers (trimmed on tabletLandscape, dims.spacerXs verbatim
        // otherwise), not dims' verbatim ones — this cross-check must match what the live budget actually used.
        val text = rememberMirrorTextHeights(dims, contentWidthDp)
        val chromeBelowDp = resolved.spacerXs.value + resolved.scrubberHeight.value + TIMES_ROW_GAP_DP + text.timesRowDp +
            resolved.spacerXs.value + resolved.playButtonSize.value + resolved.spacerXs.value + OUTER_BOTTOM_PAD_DP
        // The strip above the pager: the breathing band alone on tabletLandscape, else the top inset + header + lux + art gap.
        val chromeAboveDp = if (resolved.tabletLandscape) LANDSCAPE_TOP_BREATH_DP
        else HEADER_TOP_INSET_DP + INLINE_HEADER_DP + LUX_UNDERLINE_DP + resolved.artGap.value
        val totalColumnHeightDp = chromeAboveDp + honestArt + resolved.artGap.value + text.blockDp + chromeBelowDp

        ValuesCaption(
            "canvasHeightDp=%.0f | Q1 WHOLE-CANVAS: totalColumnHeightDp=%.1f vs canvas=%.1f -> %s | ".format(
                canvasHeightDp, totalColumnHeightDp, canvasHeightDp,
                if (totalColumnHeightDp <= canvasHeightDp) "FITS" else "OVERFLOW ${"%.1f".format(totalColumnHeightDp - canvasHeightDp)}dp",
            ) +
                "Q2 DERIVED CLAMP (D2, Gate E3 close): honestArtDp=%.1f railEstDp=%.1f -> queueOpenArtScale=%.4f (%s, ceiling=0.55) shrunkArtHeightDp=%.1f freedGapDp=%.1f -> %s".format(
                    honestArt, railEstimatedHeightDp, queueOpenScale, if (clampInert) "INERT" else "DERIVED/CLAMPED",
                    shrunkArtHeightDp, freedGapDp,
                    if (railFitsFreedGap) "FITS, no overlap" else "OVERLAP ~${"%.1f".format(railOverflowDp)}dp",
                ),
            modifier = Modifier.align(Alignment.TopCenter),
        )

        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(top = HARNESS_VALUES_BAND_DP.dp)
                .height(canvasHeightDp.dp)
                .clipToBounds(), // truncation IS the occlusion witness — no artificial safety net
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // The column's top inset: the breathing band on tabletLandscape, else the 8dp header inset.
            // Header/lux placeholder — mirrors NowPlayingLayoutBudgetPreviews' skeleton.
            if (resolved.tabletLandscape) {
                Spacer(Modifier.height(LANDSCAPE_TOP_BREATH_DP.dp))
            } else {
                Spacer(Modifier.height(HEADER_TOP_INSET_DP.dp))
                Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp).height(INLINE_HEADER_DP.dp), contentAlignment = Alignment.Center) {
                    Text("+ VOX MACHINA +", color = Color(0xFFAA9966), fontSize = 11.sp)
                }
                Box(Modifier.fillMaxWidth(0.3f).height(LUX_UNDERLINE_DP.dp).background(Color(0xFF666666)))
                Spacer(Modifier.height(resolved.artGap))
            }

            // Art + queue rail container — REAL structural mirror (see this
            // function's KDoc). Shrunk art visual + the REAL QueueRail, bottom-aligned.
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                Box(
                    modifier = Modifier
                        .width(honestArt.dp)
                        .aspectRatio(1f)
                        .graphicsLayer {
                            scaleX = queueOpenScale; scaleY = queueOpenScale
                            transformOrigin = TransformOrigin(0.5f, 0f)
                        }
                        .background(Color(0xFF3A3A3A)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        // Parameterized (clamp-key Logis P2): the applied scale is DERIVED
                        // at squat geometries (e.g. 0.4654 at 1280×650), not always 0.55.
                        "CENTER\nqueue-open %.4f×\nunscaled=%.0fdp".format(queueOpenScale, honestArt),
                        color = Color.DarkGray, textAlign = TextAlign.Center, fontSize = 11.sp,
                    )
                }
                QueueRail(
                    displayOrder = gate3FixtureQueue,
                    currentDisplayIndex = 2,
                    initialDisplayIndex = 2,
                    onTrackTap = {},
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                )
            }
            // The art gap is the MINIMUM to the title; the weighted spacer takes the slack so the block sits on the seek bar.
            Spacer(Modifier.height(resolved.artGap))
            Spacer(Modifier.weight(1f))

            // Metadata — placeholder mirroring LayoutBudgetSkeleton (production's
            // TrackTitleArtistPanel + TrackDiagnosticsPanel shape).
            Text("Track Title", style = nowPlayingTitleStyle(MaterialTheme.typography, dims), color = WarmWhiteAccent)
            Spacer(Modifier.height(TITLE_ARTIST_GAP_DP.dp))
            Text("Artist", style = nowPlayingArtistStyle(MaterialTheme.typography, dims), color = Color.White.copy(alpha = 0.85f))
            Column(Modifier.fillMaxWidth().heightIn(min = READOUT_MIN_DP.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(READOUT_TOP_SPACER_DP.dp))
                Text("FLAC · 24-bit · 96 kHz", style = MaterialTheme.typography.labelSmall, color = Color.Gray)
                Spacer(Modifier.height(READOUT_LINE_GAP_DP.dp))
                // The badge is production's plain labelSmall line ("LOSSLESS PROCESSING" in `BadgeLosslessProcessing`).
                Text("LOSSLESS PROCESSING", style = MaterialTheme.typography.labelSmall, color = BadgeLosslessProcessing)
            }

            Spacer(Modifier.height(resolved.spacerXs))
            Box(Modifier.fillMaxWidth().height(resolved.scrubberHeight).background(Color(0xFF1A0000)))
            Spacer(Modifier.height(TIMES_ROW_GAP_DP.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("1:23", style = nowPlayingTimesStyle(MaterialTheme.typography), color = Color.Gray)
                Text("−2:45", style = nowPlayingTimesStyle(MaterialTheme.typography), color = Color.Gray)
            }
            Spacer(Modifier.height(resolved.spacerXs))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                repeat(2) { Box(Modifier.size(resolved.skipButtonSize).background(Color(0xFF333333), CircleShape)) }
                Box(Modifier.size(resolved.playButtonSize).background(Color(0xFF222222), CircleShape))
                repeat(2) { Box(Modifier.size(resolved.skipButtonSize).background(Color(0xFF333333), CircleShape)) }
            }
            Spacer(Modifier.height(resolved.spacerXs))
            Spacer(Modifier.height(OUTER_BOTTOM_PAD_DP.dp))
        }
    }
}

@PreviewTest
@Preview(name = "Procession — Gate E3 QUEUE FULLY OPEN queueTransition 1-0 (1280×800)", widthDp = 1280, heightDp = 800)
@Composable
private fun ProcessionQueueFullyOpen1280x800() {
    QueueOpenSkeleton(1280, 800, "Gate E3 QUEUE FULLY OPEN 1280×800")
}

@PreviewTest
@Preview(name = "Procession — Gate E3 QUEUE FULLY OPEN queueTransition 1-0 squat (1280×650)", widthDp = 1280, heightDp = 650)
@Composable
private fun ProcessionQueueFullyOpen1280x650() {
    QueueOpenSkeleton(1280, 650, "Gate E3 QUEUE FULLY OPEN 1280×650 squat")
}

// ── Rite of the Raised Throne — Gate 0 landscape golden matrix (queue-open) ──
// campaign memory/proposed/campaign_rite_of_the_raised_throne.md §5 Gate 0.
// Same QueueOpenSkeleton/ProcessionEvidenceFrame helper, no second harness —
// witnesses the queue-open state at each NEW standalone landscape size added
// to NowPlayingLayoutBudgetPreviews.kt (the embedded-pane and sub-600dp
// freeform cells are excluded here per the Fabricator brief — this matrix is
// standalone-canvas only). `ProcessionEvidenceFrame` threads
// `VoxOrientation.Landscape` unconditionally already (its own KDoc/body,
// this file), matching production for every one of these ≥600dp-wide cells.
//
// Gate 0 Fixup 2 (Scrutator P1, pass 2): every cell below now subtracts
// RT_TABLET_CHROME_3BUTTON_DP (161dp, device-measured TRUE Scaffold chrome —
// see this file's own constant KDoc above) at both the `@Preview` annotation
// and the `QueueOpenSkeleton` call site, mirroring
// NowPlayingLayoutBudgetPreviews.kt's Gate 0 Fixup 2 treatment of the same
// cells. This file never modeled insets before Gate 0 (canvasHeightDp was
// raw `heightDp`) — the pre-Gate-0 frames (Single Throne AT REST, the two
// original 1280×800/1280×650 QUEUE FULLY OPEN frames) are untouched.

@PreviewTest
@Preview(name = "Procession — Gate E3 QUEUE FULLY OPEN Raised Throne (1024×640)", widthDp = 1024, heightDp = 640 - RT_TABLET_CHROME_3BUTTON_DP)
@Composable
private fun ProcessionQueueFullyOpen1024x640() {
    QueueOpenSkeleton(1024, 640 - RT_TABLET_CHROME_3BUTTON_DP, "Gate E3 QUEUE FULLY OPEN 1024×640 (canvas 479 −161, Raised Throne Gate 0 landscape golden)")
}

@PreviewTest
@Preview(name = "Procession — Gate E3 QUEUE FULLY OPEN Raised Throne (1400×875)", widthDp = 1400, heightDp = 875 - RT_TABLET_CHROME_3BUTTON_DP)
@Composable
private fun ProcessionQueueFullyOpen1400x875() {
    QueueOpenSkeleton(1400, 875 - RT_TABLET_CHROME_3BUTTON_DP, "Gate E3 QUEUE FULLY OPEN 1400×875 (canvas 714 −161, Raised Throne Gate 0 landscape golden)")
}

@PreviewTest
@Preview(name = "Procession — Gate E3 QUEUE FULLY OPEN Raised Throne (1480×925)", widthDp = 1480, heightDp = 925 - RT_TABLET_CHROME_3BUTTON_DP)
@Composable
private fun ProcessionQueueFullyOpen1480x925() {
    QueueOpenSkeleton(1480, 925 - RT_TABLET_CHROME_3BUTTON_DP, "Gate E3 QUEUE FULLY OPEN 1480×925 (canvas 764 −161, Raised Throne Gate 0 landscape golden)")
}

@PreviewTest
@Preview(name = "Procession — Gate E3 QUEUE FULLY OPEN Raised Throne (1200×860)", widthDp = 1200, heightDp = 860 - RT_TABLET_CHROME_3BUTTON_DP)
@Composable
private fun ProcessionQueueFullyOpen1200x860() {
    QueueOpenSkeleton(1200, 860 - RT_TABLET_CHROME_3BUTTON_DP, "Gate E3 QUEUE FULLY OPEN 1200×860 ~1.4:1 (canvas 699 −161, Raised Throne Gate 0 landscape golden)")
}

@PreviewTest
@Preview(name = "Procession — Gate E3 QUEUE FULLY OPEN Raised Throne (1200×900)", widthDp = 1200, heightDp = 900 - RT_TABLET_CHROME_3BUTTON_DP)
@Composable
private fun ProcessionQueueFullyOpen1200x900() {
    QueueOpenSkeleton(1200, 900 - RT_TABLET_CHROME_3BUTTON_DP, "Gate E3 QUEUE FULLY OPEN 1200×900 4:3 (canvas 739 −161, Raised Throne Gate 0 landscape golden)")
}

@PreviewTest
@Preview(name = "Procession — Gate E3 QUEUE FULLY OPEN Raised Throne split-screen (700×500)", widthDp = 700, heightDp = 500 - RT_TABLET_CHROME_3BUTTON_DP)
@Composable
private fun ProcessionQueueFullyOpen700x500() {
    QueueOpenSkeleton(700, 500 - RT_TABLET_CHROME_3BUTTON_DP, "Gate E3 QUEUE FULLY OPEN 700×500 tablet split-screen half (canvas 339 −161), ≥600dp wide (Raised Throne Gate 0, F4 in scope)")
}

// ── Geometricus P2 (Gate 0 pass 1) — wider landscape-aspect coverage,
// mirroring the three cells added to NowPlayingLayoutBudgetPreviews.kt. Same
// EVIDENTIARY-ONLY discipline as the rest of this file — no reference images.

@PreviewTest
@Preview(name = "Procession — Gate E3 QUEUE FULLY OPEN Raised Throne (1280×720)", widthDp = 1280, heightDp = 720 - RT_TABLET_CHROME_3BUTTON_DP)
@Composable
private fun ProcessionQueueFullyOpen1280x720() {
    QueueOpenSkeleton(1280, 720 - RT_TABLET_CHROME_3BUTTON_DP, "Gate E3 QUEUE FULLY OPEN 1280×720 16:9 (canvas 559 −161, Raised Throne Gate 0 landscape golden)")
}

@PreviewTest
@Preview(name = "Procession — Gate E3 QUEUE FULLY OPEN Raised Throne (1366×768)", widthDp = 1366, heightDp = 768 - RT_TABLET_CHROME_3BUTTON_DP)
@Composable
private fun ProcessionQueueFullyOpen1366x768() {
    QueueOpenSkeleton(1366, 768 - RT_TABLET_CHROME_3BUTTON_DP, "Gate E3 QUEUE FULLY OPEN 1366×768 Chromebook/DeX-class 16:9 (canvas 607 −161, Raised Throne Gate 0 landscape golden)")
}

@PreviewTest
@Preview(name = "Procession — Gate E3 QUEUE FULLY OPEN Raised Throne (1600×800)", widthDp = 1600, heightDp = 800 - RT_TABLET_CHROME_3BUTTON_DP)
@Composable
private fun ProcessionQueueFullyOpen1600x800() {
    QueueOpenSkeleton(1600, 800 - RT_TABLET_CHROME_3BUTTON_DP, "Gate E3 QUEUE FULLY OPEN 1600×800 2:1 ultrawide (canvas 639 −161, Raised Throne Gate 0 landscape golden)")
}
