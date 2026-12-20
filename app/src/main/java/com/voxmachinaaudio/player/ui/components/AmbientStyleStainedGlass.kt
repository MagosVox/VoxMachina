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

import android.graphics.Bitmap
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.graphics.ColorUtils
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Size as CoilSize
import coil3.toBitmap
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Beheld Chapel ambient — AGSL per-pixel BRDF render path (API 33+ / Tiramisu).
 *
 * **Render path:** AGSL is the sole render path — two shaders
 *   (`stained_glass_cell.agsl` + `stained_glass_lead.agsl`), per-pixel Lambertian-power
 *   BRDF on cells + Phong on lead, 3-source Lissajous light wander, bE-aware
 *   VisibleStrip Y-bound interpolation.
 *   Sub-Tiramisu picker entry is archeotech-greyed (Convention #12); the
 *   `AmbientBackground` dispatch-site guard falls to `BlurAmbient` on sub-Tiramisu
 *   devices for any persisted `STAINED_GLASS` selection at runtime.
 *
 * **AGSL path:** two-shader per-pixel render via `RuntimeShader`. Cell pass draws
 * each polygon via `Paint.shader` + `nativeCanvas.drawPath` (polygon-correct fragment
 * culling + sub-pixel AA). Lead pass is a full-canvas `nativeCanvas.drawRect` with
 * the lead shader. Both honor Convention #11.
 *
 * Conventions:
 * - `RuntimeShader` bound via `Paint.shader` + `nativeCanvas.drawPath` /
 *   `nativeCanvas.drawRect` (Convention #11). No `graphicsLayer { renderEffect = ... }`
 *   anywhere in the AGSL path (Adreno race ban).
 * - Sub-Tiramisu picker entries archeotech-greyed via `AmbientBackground` + picker
 *   (Convention #12 — archeotech grey-out on sub-Tiramisu; binding all
 *   `AmbientCategory.MATERIAL` entries).
 *
 * Bottom-extension affordance: draw-coordinate overflow (`effectiveH = h × 1.18f`).
 * The rendered content extends past the layout's bottom edge into the nav-tab zone
 * permanently — no outer `graphicsLayer` required or used (Convention #11 hazard
 * prevention). The outer `Box.fillMaxSize` from `AmbientBackground` provides the
 * zone-1+2 structural guarantee.
 *
 * @param palette Multi-color palette (≥4 entries) from [rememberStainedGlassPalette].
 *   Drives per-cell transmission filter on the AGSL path.
 * @param bottomExtension 0=controls visible (lights cluster in narrow visible strip),
 *   1=controls collapsed (full bounds reach). Smoothstep'd internally; drives VisibleStrip
 *   Y-bound interpolation + tSpeed angular-velocity compensation.
 */
@RequiresApi(android.os.Build.VERSION_CODES.TIRAMISU)
@Composable
internal fun StainedGlassAmbient(
    palette: List<Color>,
    bottomExtension: Float = 0f,
    @VisibleForTesting testOverride: ChapelChorusTestOverride? = null,
) {
    StainedGlassAmbientAgsl(palette, bottomExtension, testOverride)
}

// STAINED GLASS
//
// Lloyd-relaxed Voronoi panel (~18 cells, generated offline via
// StainedGlassCellGenerator with kotlin.random.Random(0L) — distinct
// from BokehAmbient's Random(42) seed — chapel-as-place is global,
// not per-track). Hue-distant 4-color palette pulled from album art
// via expandedSwatches(). Dark-grey leading with ±0.3dp width jitter.
// Per-cell low-frequency noise for material reading. Wide sunshaft
// transit on a 30s mid-dwell sinusoid TR→BL.

/** Cell shape: pre-computed centroid + clipped polygon vertices in unit-width × 1.4-height space. */
internal data class StainedGlassCell(val centroid: Offset, val vertices: List<Offset>)

// --- GENERATED by StainedGlassCellGenerator (kotlin.random.Random(0L)) ---
// W=1.0 H=1.4 N=18 K=4 Lloyd=1
internal val STAINED_GLASS_CELLS: List<StainedGlassCell> = listOf(
    StainedGlassCell(centroid = Offset(0.174842f, 0.559843f), vertices = listOf(Offset(0.000000f, 0.650556f), Offset(0.000000f, 0.449811f), Offset(0.356936f, 0.468214f), Offset(0.369306f, 0.538406f), Offset(0.299909f, 0.681120f))),
    StainedGlassCell(centroid = Offset(0.383766f, 0.090605f), vertices = listOf(Offset(0.246287f, 0.000000f), Offset(0.514739f, 0.000000f), Offset(0.513237f, 0.124793f), Offset(0.375691f, 0.233579f), Offset(0.256077f, 0.113165f))),
    StainedGlassCell(centroid = Offset(0.108384f, 0.104691f), vertices = listOf(Offset(0.000000f, 0.000000f), Offset(0.246287f, 0.000000f), Offset(0.256077f, 0.113165f), Offset(0.000000f, 0.279221f))),
    StainedGlassCell(centroid = Offset(0.188694f, 0.383215f), vertices = listOf(Offset(0.000000f, 0.301268f), Offset(0.368267f, 0.314727f), Offset(0.388736f, 0.370964f), Offset(0.356936f, 0.468214f), Offset(0.000000f, 0.449811f))),
    StainedGlassCell(centroid = Offset(0.692047f, 0.088867f), vertices = listOf(Offset(0.514739f, 0.000000f), Offset(0.934662f, 0.000000f), Offset(0.728551f, 0.223764f), Offset(0.675610f, 0.226677f), Offset(0.513237f, 0.124793f))),
    StainedGlassCell(centroid = Offset(0.505647f, 0.263351f), vertices = listOf(Offset(0.375691f, 0.233579f), Offset(0.513237f, 0.124793f), Offset(0.675610f, 0.226677f), Offset(0.552171f, 0.375108f), Offset(0.388736f, 0.370964f), Offset(0.368267f, 0.314727f))),
    StainedGlassCell(centroid = Offset(0.215246f, 0.239614f), vertices = listOf(Offset(0.000000f, 0.279221f), Offset(0.256077f, 0.113165f), Offset(0.375691f, 0.233579f), Offset(0.368267f, 0.314727f), Offset(0.000000f, 0.301268f))),
    StainedGlassCell(centroid = Offset(0.491106f, 0.477244f), vertices = listOf(Offset(0.356936f, 0.468214f), Offset(0.388736f, 0.370964f), Offset(0.552171f, 0.375108f), Offset(0.628976f, 0.475120f), Offset(0.585243f, 0.602122f), Offset(0.369306f, 0.538406f))),
    StainedGlassCell(centroid = Offset(0.475090f, 0.717655f), vertices = listOf(Offset(0.369306f, 0.538406f), Offset(0.585243f, 0.602122f), Offset(0.656137f, 0.737808f), Offset(0.627382f, 0.836133f), Offset(0.445699f, 0.890318f), Offset(0.370397f, 0.838144f), Offset(0.299909f, 0.681120f))),
    StainedGlassCell(centroid = Offset(0.898270f, 0.268296f), vertices = listOf(Offset(0.728551f, 0.223764f), Offset(0.934662f, 0.000000f), Offset(1.000000f, 0.000000f), Offset(1.000000f, 0.544637f), Offset(0.973210f, 0.543012f), Offset(0.808885f, 0.430301f))),
    StainedGlassCell(centroid = Offset(0.748777f, 0.565955f), vertices = listOf(Offset(0.628976f, 0.475120f), Offset(0.808885f, 0.430301f), Offset(0.973210f, 0.543012f), Offset(0.656137f, 0.737808f), Offset(0.585243f, 0.602122f))),
    StainedGlassCell(centroid = Offset(0.683061f, 0.359660f), vertices = listOf(Offset(0.552171f, 0.375108f), Offset(0.675610f, 0.226677f), Offset(0.728551f, 0.223764f), Offset(0.808885f, 0.430301f), Offset(0.628976f, 0.475120f))),
    StainedGlassCell(centroid = Offset(0.854927f, 0.805561f), vertices = listOf(Offset(0.656137f, 0.737808f), Offset(0.973210f, 0.543012f), Offset(1.000000f, 0.544637f), Offset(1.000000f, 1.024453f), Offset(0.818045f, 1.013776f), Offset(0.627382f, 0.836133f))),
    StainedGlassCell(centroid = Offset(0.150816f, 0.793875f), vertices = listOf(Offset(0.000000f, 0.650556f), Offset(0.299909f, 0.681120f), Offset(0.370397f, 0.838144f), Offset(0.000000f, 0.972694f))),
    StainedGlassCell(centroid = Offset(0.575371f, 1.077440f), vertices = listOf(Offset(0.445699f, 0.890318f), Offset(0.627382f, 0.836133f), Offset(0.818045f, 1.013776f), Offset(0.511270f, 1.398734f), Offset(0.394106f, 1.136522f))),
    StainedGlassCell(centroid = Offset(0.819427f, 1.238036f), vertices = listOf(Offset(0.818045f, 1.013776f), Offset(1.000000f, 1.024453f), Offset(1.000000f, 1.400000f), Offset(0.511232f, 1.400000f), Offset(0.511270f, 1.398734f))),
    StainedGlassCell(centroid = Offset(0.218915f, 1.259485f), vertices = listOf(Offset(0.000000f, 1.400000f), Offset(0.000000f, 1.075338f), Offset(0.394106f, 1.136522f), Offset(0.511270f, 1.398734f), Offset(0.511232f, 1.400000f))),
    StainedGlassCell(centroid = Offset(0.244342f, 0.997365f), vertices = listOf(Offset(-0.000000f, 0.972694f), Offset(0.370397f, 0.838144f), Offset(0.445699f, 0.890318f), Offset(0.394106f, 1.136522f), Offset(0.000000f, 1.075338f))),
)

/**
 * Retained despite zero runtime consumers: this
 * adjacency map is the structural invariant target of [ExpandedSwatchesTest] (no-
 * adjacent-same-color-index constraint on [STAINED_GLASS_CELL_COLOR_INDEX]) and
 * [StainedGlassCellAssignmentSnapshotTest] (adjacency-keys-cover-every-cell). The
 * AGSL cell pass consumes [STAINED_GLASS_CELL_COLOR_INDEX] directly; the adjacency
 * map gates that index's correctness via the surviving JVM unit tests. Do not delete
 * in a future dead-code sweep — the load-bearing-via-tests pattern is doctrinally
 * sound.
 */
internal val STAINED_GLASS_ADJACENCY: Map<Int, Set<Int>> = mapOf(
    0 to setOf(2, 3, 7, 8, 13),
    1 to setOf(2, 4, 5, 6),
    2 to setOf(0, 1, 3, 6, 13),
    3 to setOf(0, 2, 5, 6, 7),
    4 to setOf(1, 5, 9, 11),
    5 to setOf(1, 3, 4, 6, 7, 11),
    6 to setOf(1, 2, 3, 5),
    7 to setOf(0, 3, 5, 8, 10, 11),
    8 to setOf(0, 7, 10, 12, 13, 14, 17),
    9 to setOf(4, 10, 11, 12),
    10 to setOf(7, 8, 9, 11, 12),
    11 to setOf(4, 5, 7, 9, 10),
    12 to setOf(8, 9, 10, 14, 15),
    13 to setOf(0, 2, 8, 16, 17),
    14 to setOf(8, 12, 15, 16, 17),
    15 to setOf(12, 14, 16),
    16 to setOf(13, 14, 15, 17),
    17 to setOf(8, 13, 14, 16),
)

internal val STAINED_GLASS_CELL_COLOR_INDEX: IntArray = intArrayOf(
    2, 1, 0, 3, 2, 0, 2, 1, 0, 0, 2, 3, 1, 1, 2, 3, 0, 3,
)
// --- END GENERATED ---

/** Cathedral Pool — 8-color superset for degenerate-cover top-up. */
internal val CATHEDRAL_POOL: List<Color> = listOf(
    Color(0xFFA86A2C),  // warm amber
    Color(0xFF2A4A7C),  // deep blue
    Color(0xFF8B1A2C),  // ruby
    Color(0xFF3A6A2C),  // leaf green
    Color(0xFF6A2C8B),  // violet
    Color(0xFFC68A2C),  // gold
    Color(0xFF2C8B8B),  // teal
    Color(0xFF8B4A2C),  // sienna
)

/** Required swatch count (E2 cardinality contract): max color index + 1. */
internal val STAINED_GLASS_REQUIRED_SWATCHES: Int =
    (STAINED_GLASS_CELL_COLOR_INDEX.maxOrNull() ?: 0) + 1

/** Bi-anchor for dark-cover fallback. */
private val EMBER_ANCHOR = Color(0xFF8B5A2B)   // even-index warm
private val LAPIS_ANCHOR = Color(0xFF2B5A8B)   // odd-index cool

// Light path is a continuous Lissajous wander on an annular ellipse around the
// panel center (a cycle-wrap randomized path produced a visibly obvious 30s loop) —
// see WANDER_* constants below + the runtime computation inside
// StainedGlassAmbient's drawBehind. No path constants needed.

// Lissajous wander constants. Two incommensurable sweep periods (27.3s + 41.7s)
// give a combined motion that doesn't visibly repeat — beam wanders perpetually.
// The annular ellipse keeps the beam center outside the album-art zone (inner
// radii ~32-35% of panel) while reaching toward panel edges (outer radii ~48%).
private const val WANDER_PERIOD_X_MS = 27_300
private const val WANDER_PERIOD_Y_MS = 41_700
private const val WANDER_INNER_RX_FRAC = 0.32f
private const val WANDER_INNER_RY_FRAC = 0.35f
private const val WANDER_OUTER_RX_FRAC = 0.48f
private const val WANDER_OUTER_RY_FRAC = 0.48f

// Secondary light sources A + B.
// Periods chosen mutually incommensurable + incommensurable with the primary
// (27_300 / 41_700); no GCD > 1 in seconds within ~5% rounding. Combined
// trajectory of all 3 sources never visibly repeats.
private const val WANDER_PERIOD_X_A_MS = 53_000
private const val WANDER_PERIOD_Y_A_MS = 79_000
private const val WANDER_PERIOD_X_B_MS = 37_000
private const val WANDER_PERIOD_Y_B_MS = 67_000

// Secondary A "warm clerestory" — orbit anchored in upper-left, smaller reach.
// cy + ry maxima = effectiveH * (0.30 + 0.32) = effectiveH * 0.62 — does not
// reach overflow cells directly, but Gaussian falloff contributes through.
private const val WANDER_A_CX_FRAC = 0.35f
private const val WANDER_A_CY_FRAC = 0.30f
private const val WANDER_A_INNER_RX_FRAC = 0.18f
private const val WANDER_A_INNER_RY_FRAC = 0.22f
private const val WANDER_A_OUTER_RX_FRAC = 0.30f
private const val WANDER_A_OUTER_RY_FRAC = 0.32f

// Secondary B "cool side-lancet" — orbit anchored mid-right, reaches just
// into the overflow zone (effectiveH * 0.85 = h * 1.003 at orbit-bottom).
private const val WANDER_B_CX_FRAC = 0.72f
private const val WANDER_B_CY_FRAC = 0.55f
private const val WANDER_B_INNER_RX_FRAC = 0.20f
private const val WANDER_B_INNER_RY_FRAC = 0.20f
private const val WANDER_B_OUTER_RX_FRAC = 0.32f
private const val WANDER_B_OUTER_RY_FRAC = 0.30f

// VisibleStrip Y-bound interpolation. Mirror of
// Auramite Shimmer's `VisibleStripTop` / `VisibleStripBottom` pattern. At
// bottomExtension=0 (player controls visible), all 3 light sources collapse
// to the narrow Y band between album art and controls; at bE=1 (controls
// collapsed) sources reach their natural Lissajous Y ranges. Strip in
// effectiveH-fractions (where effectiveH = h × 1.18).
//
// Per-bucket pixel calibration (NowPlayingScreen layout positions per
// Auramite's calibration at AmbientStyleAuramiteShimmer.kt:413-441):
//
//   ┌──────────────┬──────────┬──────────────────┬─────────────┬──────────┐
//   │ Bucket       │ h (dp)   │ Strip [top, bot] │ Album-art-┘ │ Controls-┐│
//   │              │          │ in viewport-h    │ ≈ × h       │ ≈ × h    ││
//   ├──────────────┼──────────┼──────────────────┼─────────────┼──────────┤
//   │ Compact-Short│  600     │ [0.354h, 0.649h] │ 0.263 (158) │ 0.50 (300│
//   │ Regular      │  844     │ [0.354h, 0.649h] │ 0.319 (269) │ 0.40 (338│
//   │ Large        │  932     │ [0.354h, 0.649h] │ 0.397 (370) │ 0.50 (466│
//   └──────────────┴──────────┴──────────────────┴─────────────┴──────────┘
//
// Strip-top vs album-art-bottom overlap (accepted trade-off):
//   - Compact-Short: strip-top 213dp vs album-art-bottom 158dp → 0 overlap (54dp clearance).
//   - Regular:       strip-top 299dp vs album-art-bottom 269dp → ~30dp overlap.
//   - Large:         strip-top 330dp vs album-art-bottom 370dp → 0 overlap (40dp clearance).
//
// Strip-bottom always extends past controls-top; the strip's lower portion
// at bE=0 is occluded by the controls overlay (controls-top < strip-bottom),
// which is doctrinally correct — ambient renders behind controls regardless.
//
// Coordinate-space note: these fractions are of `effectiveH` (= h × 1.18),
// NOT of substrate or viewport-h directly as Auramite uses. Conversion to
// viewport-h: stripTop_viewport = 0.30 × 1.18 = 0.354h; same for bottom.
private const val CHAPEL_VISIBLE_STRIP_TOP_FRAC = 0.30f
private const val CHAPEL_VISIBLE_STRIP_BOTTOM_FRAC = 0.55f

/**
 * Test-injection seam for [StainedGlassAmbient]. Default `null` for all three
 * positions resolves to Lissajous-driven motion (production path). Non-null
 * overrides pin a source's pixel-space position for deterministic invariant tests.
 */
@VisibleForTesting
internal data class ChapelChorusTestOverride(
    val primaryPosition: Offset? = null,
    val secondaryAPosition: Offset? = null,
    val secondaryBPosition: Offset? = null,
)

/** C(8,4)=70 — deterministic 4-of-8 cathedral combinations enumerated lexicographically. */
private val CATHEDRAL_COMBINATIONS: List<IntArray> = buildList {
    for (a in 0..4) for (b in a + 1..5) for (c in b + 1..6) for (d in c + 1..7) {
        add(intArrayOf(a, b, c, d))
    }
}

/**
 * E2 — Hue-distant expanded palette with dark-cover bi-anchor + degenerate-cover
 * artist-hash cathedral rotation.
 *
 * Output cardinality contract: returns exactly [STAINED_GLASS_REQUIRED_SWATCHES] colors.
 * If real-swatch + cathedral selection runs short, pads from unused Cathedral Pool entries.
 *
 * Provisional API (Stained-Glass-only); may be
 * absorbed by a shared `AlbumArtPalette` service.
 */
internal fun expandedSwatches(bitmap: Bitmap?, fallbackArtist: String): List<Color> {
    // Delegate HARDWARE→ARGB_8888 copy + recycle discipline to the shared seam at
    // [paletteFromBitmap]. Do not fork the discipline inline —
    // a missed `recycle()` on the owned copy would leak the 64×64 ARGB_8888 buffer.
    // Centralized here so the invariant has one enforcement site.
    val rawSwatches: List<Color> = try {
        paletteFromBitmap(bitmap)?.swatches?.map { Color(it.rgb) } ?: emptyList()
    } catch (_: Throwable) {
        emptyList()
    }
    return expandedSwatchesFromColors(rawSwatches, fallbackArtist)
}

/**
 * Pure-logic core of [expandedSwatches] — operates on a pre-extracted swatch list,
 * making it unit-testable on the JVM without Android Bitmap. The Bitmap-accepting
 * wrapper above delegates to [paletteFromBitmap] (which owns V14 recycle discipline)
 * then extracts swatches and forwards here.
 */
internal fun expandedSwatchesFromColors(
    rawSwatches: List<Color>,
    fallbackArtist: String,
): List<Color> {
    val n = STAINED_GLASS_REQUIRED_SWATCHES
    val cathedralRotation = cathedralRotationFor(fallbackArtist)

    // Empty-swatches branch — never touch swatches.first().
    if (rawSwatches.isEmpty()) return cathedralRotation

    // Degenerate-cover top-up — fewer than 4 distinct swatches → cathedral.
    if (rawSwatches.size < 4) return cathedralRotation

    // Greedy hue-distance selection in HSL space: dominant + maximize-min-hue-distance.
    val selected = greedyHueDistantSelection(rawSwatches, n)

    // Dark-cover floor — alternating bi-anchor.
    val (darkAll, lowChromaAll) = run {
        val scratch = DoubleArray(3)
        var dark = true
        var lowC = true
        selected.forEach { c ->
            ColorUtils.colorToLAB(c.toArgb(), scratch)
            val L = scratch[0]
            val chroma = sqrt(scratch[1] * scratch[1] + scratch[2] * scratch[2])
            if (L >= 18.0) dark = false
            if (chroma >= 15.0) lowC = false
        }
        dark to lowC
    }
    val anchored = if (darkAll || lowChromaAll) {
        selected.mapIndexed { i, c ->
            val anchor = if (i % 2 == 0) EMBER_ANCHOR else LAPIS_ANCHOR
            blendRgb(c, anchor, 0.60f)  // 60/40 toward anchor
        }
    } else selected

    // Cardinality contract. Pad from unused Cathedral Pool entries.
    val sized: List<Color> = if (anchored.size >= n) anchored.take(n) else {
        val padded = anchored.toMutableList()
        var idx = 0
        while (padded.size < n && idx < CATHEDRAL_POOL.size) {
            val candidate = CATHEDRAL_POOL[idx]
            if (padded.none { colorsClose(it, candidate) }) padded += candidate
            idx++
        }
        // Hard floor — should not be reachable for n ≤ 8.
        while (padded.size < n) padded += CATHEDRAL_POOL[padded.size % CATHEDRAL_POOL.size]
        padded
    }
    // Stained-glass enrichment: boost chroma, suppress luminance toward jewel-toned
    // mid-low-L range. Palette.from() returns UI-friendly mid-L/mid-C swatches; real
    // stained glass is deep + saturated.
    return sized.map { enrichForStainedGlass(it) }
}

/**
 * Jewel-tone enrichment for stained-glass cells. Pulls each swatch toward the
 * high-chroma / mid-low-luminance region where real leaded glass lives. Without this,
 * Palette.from() output renders as pastel.
 *
 * Lab math: boost C by ×1.5 (clamp 100), pull L toward target 45 by 35% interpolation.
 * Result has the same hue, deeper presence, more saturation. Cathedral Pool entries are
 * already jewel-toned and pass through this with minimal change; mid-L pastel input
 * gets the biggest correction.
 */
private fun enrichForStainedGlass(c: Color): Color {
    val lab = DoubleArray(3)
    ColorUtils.colorToLAB(c.toArgb(), lab)
    val L = lab[0]
    val a = lab[1]
    val b = lab[2]
    // JVM unit-test defensive guard: Android's ColorUtils.colorToLAB returns zeros under
    // unit-test default-values configuration. A non-black input with L≈0 means the
    // conversion isn't available — pass through unchanged so tests of downstream
    // contracts (cardinality, bi-anchor) still observe the un-enriched palette.
    val argbIn = c.toArgb()
    val rgbSum = ((argbIn shr 16) and 0xFF) + ((argbIn shr 8) and 0xFF) + (argbIn and 0xFF)
    if (L < 0.5 && rgbSum > 24) return c
    val C = sqrt(a * a + b * b)
    val h = atan2(b, a)
    // Darken pane baseline. Resting body sits at deeper L
    // so the inner-stop highlight reserves the bright range for transmitted light only.
    // L target 38, suppression fraction 0.50 (strong pull toward target).
    val Lnew = (L + (38.0 - L) * 0.50).coerceIn(18.0, 70.0)
    // Boost C by ×1.5, clamp to reasonable Lab chroma ceiling.
    val Cnew = (C * 1.5).coerceAtMost(100.0)
    val aNew = Cnew * cos(h)
    val bNew = Cnew * sin(h)
    return Color(ColorUtils.LABToColor(Lnew, aNew, bNew))
}

private fun cathedralRotationFor(artist: String): List<Color> {
    val crc = CRC32().apply { update(artist.toByteArray()) }.value
    val combo = CATHEDRAL_COMBINATIONS[(crc % CATHEDRAL_COMBINATIONS.size).toInt()]
    return combo.map { CATHEDRAL_POOL[it] }
}

private fun greedyHueDistantSelection(pool: List<Color>, n: Int): List<Color> {
    if (pool.isEmpty()) return emptyList()
    val hsl = FloatArray(3)
    val poolHue = pool.map { c ->
        ColorUtils.RGBToHSL(
            (c.red * 255).toInt().coerceIn(0, 255),
            (c.green * 255).toInt().coerceIn(0, 255),
            (c.blue * 255).toInt().coerceIn(0, 255),
            hsl,
        )
        hsl[0]
    }
    val picked = mutableListOf<Int>()
    picked += 0  // dominant is first swatch (Palette returns dominant-ordered)
    while (picked.size < n && picked.size < pool.size) {
        var bestIdx = -1
        var bestDist = -1f
        for (i in pool.indices) {
            if (i in picked) continue
            val minDist = picked.minOf { j -> hueDist(poolHue[i], poolHue[j]) }
            if (minDist > bestDist) {
                bestDist = minDist
                bestIdx = i
            }
        }
        if (bestIdx < 0) break
        picked += bestIdx
    }
    return picked.map { pool[it] }
}

private fun hueDist(h1: Float, h2: Float): Float {
    val d = abs(h1 - h2) % 360f
    return if (d > 180f) 360f - d else d
}

private fun blendRgb(base: Color, anchor: Color, anchorFraction: Float): Color {
    val f = anchorFraction.coerceIn(0f, 1f)
    return Color(
        red = base.red + (anchor.red - base.red) * f,
        green = base.green + (anchor.green - base.green) * f,
        blue = base.blue + (anchor.blue - base.blue) * f,
        alpha = 1f,
    )
}

private fun colorsClose(a: Color, b: Color): Boolean =
    abs(a.red - b.red) < 0.01f && abs(a.green - b.green) < 0.01f && abs(a.blue - b.blue) < 0.01f

private fun Color.toArgb(): Int {
    val a = (alpha * 255).toInt().coerceIn(0, 255)
    val r = (red * 255).toInt().coerceIn(0, 255)
    val g = (green * 255).toInt().coerceIn(0, 255)
    val b = (blue * 255).toInt().coerceIn(0, 255)
    return (a shl 24) or (r shl 16) or (g shl 8) or b
}

/**
 * E2 — Composable hook owning its own ImageRequest with Size(64,64) + .allowHardware(false)
 * per AmbientBackground.kt:196 precedent. Returns the n-color palette for Stained Glass.
 * Does NOT widen the shared 3-color contract.
 */
@Composable
internal fun rememberStainedGlassPalette(
    artworkUri: String?,
    fallbackArtist: String,
): List<Color> {
    val context = LocalContext.current
    // Route palette loads through the app-wide guarded
    // SingletonImageLoader (VoxMachinaApplication.newImageLoader) so the SSRF-gated
    // OkHttp call factory applies to network art URIs — mirrors rememberAmbientPalette
    // in AmbientBackground.kt. The DISABLED memory-cache behavior sits on the
    // per-request ImageRequest.Builder below, so the shared singleton is never
    // mutated and this palette request stays cache-disabled.
    val imageLoader = SingletonImageLoader.get(context)
    var palette by remember(artworkUri, fallbackArtist) {
        mutableStateOf(expandedSwatches(null, fallbackArtist))
    }
    LaunchedEffect(artworkUri, fallbackArtist) {
        if (artworkUri == null) {
            palette = expandedSwatches(null, fallbackArtist)
            return@LaunchedEffect
        }
        val resolved = withContext(Dispatchers.IO) {
            try {
                val request = ImageRequest.Builder(context)
                    .data(artworkUri)
                    .size(CoilSize(64, 64))
                    .allowHardware(false)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .build()
                val result = imageLoader.execute(request)
                expandedSwatches((result as? SuccessResult)?.image?.toBitmap(), fallbackArtist)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                expandedSwatches(null, fallbackArtist)
            }
        }
        palette = resolved
    }
    return palette
}


/**
 * AGSL per-pixel BRDF render path for Stained Glass. Active on API 33+.
 *
 * Loads three bitmaps from `ambient/chapel/`, compiles two AGSL shaders from
 * `shaders/stained_glass_cell.agsl` + `shaders/stained_glass_lead.agsl`, and
 * per-frame updates uniforms (light positions + tints) from the 3-source
 * Lissajous math. Convention #11 throughout: Paint.shader + nativeCanvas.drawRect;
 * NO graphicsLayer { renderEffect = ... }.
 *
 * SG-1 + SG-3 fall back to inline MatteBlack rect with Size(w, h*1.18f) for
 * zone-2 overflow (no animated fallback).
 */
@androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.TIRAMISU)
@Composable
private fun StainedGlassAmbientAgsl(
    palette: List<Color>,
    bottomExtension: Float = 0f,
    testOverride: ChapelChorusTestOverride? = null,
) {
    val context = LocalContext.current
    val density = LocalDensity.current

    // Asset bitmap async load — Auramite precedent.
    var cellNormalBmp by remember {
        mutableStateOf<ImageBitmap?>(null)
    }
    var cellRoughBmp by remember {
        mutableStateOf<ImageBitmap?>(null)
    }
    var leadNormalBmp by remember {
        mutableStateOf<ImageBitmap?>(null)
    }
    LaunchedEffect(Unit) {
        cellNormalBmp = withContext(Dispatchers.IO) {
            try {
                context.assets.open("ambient/chapel/stained_glass_cell_normal.webp").use { s ->
                    android.graphics.BitmapFactory.decodeStream(s)
                        ?.asImageBitmap()
                }
            } catch (_: Exception) { null }
        }
    }
    LaunchedEffect(Unit) {
        cellRoughBmp = withContext(Dispatchers.IO) {
            try {
                context.assets.open("ambient/chapel/stained_glass_cell_roughness.webp").use { s ->
                    android.graphics.BitmapFactory.decodeStream(s)
                        ?.asImageBitmap()
                }
            } catch (_: Exception) { null }
        }
    }
    LaunchedEffect(Unit) {
        leadNormalBmp = withContext(Dispatchers.IO) {
            try {
                context.assets.open("ambient/chapel/stained_glass_lead_normal.webp").use { s ->
                    android.graphics.BitmapFactory.decodeStream(s)
                        ?.asImageBitmap()
                }
            } catch (_: Exception) { null }
        }
    }

    // SG-3: null-bitmap fallback — inline MatteBlack rect with
    // 1.18× height for zone-2 overflow (matches Chapel's bottom-extension affordance
    // via draw-coord overflow; no outer graphicsLayer per doctrine).
    val cnB = cellNormalBmp
    val crB = cellRoughBmp
    val lnB = leadNormalBmp
    if (cnB == null || crB == null || lnB == null) {
        androidx.compose.foundation.layout.Spacer(modifier = Modifier.fillMaxSize().drawBehind {
            drawRect(color = MatteBlack, size = Size(size.width, size.height * 1.18f))
        })
        return
    }

    // Palette animation (track-transition crossfade).
    val animatedPalette = palette.mapIndexed { idx, target ->
        animateColorAsState(
            targetValue = target,
            animationSpec = tween(durationMillis = 1000),
            label = "beheldChapelP$idx",
        ).value
    }

    // Reduced-motion read once.
    val animScale = remember(Unit) {
        try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            )
        } catch (_: Throwable) { 1f }
    }
    val reduceMotion = animScale == 0f

    // Lissajous wander. Composable-scope state.
    val infinite = rememberInfiniteTransition(label = "beheldChapel")
    val wanderX = infinite.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(WANDER_PERIOD_X_MS, easing = LinearEasing), RepeatMode.Restart),
        label = "wX",
    )
    val wanderY = infinite.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(WANDER_PERIOD_Y_MS, easing = LinearEasing), RepeatMode.Restart),
        label = "wY",
    )
    val wanderXA = infinite.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(WANDER_PERIOD_X_A_MS, easing = LinearEasing), RepeatMode.Restart),
        label = "wXA",
    )
    val wanderYA = infinite.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(WANDER_PERIOD_Y_A_MS, easing = LinearEasing), RepeatMode.Restart),
        label = "wYA",
    )
    val wanderXB = infinite.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(WANDER_PERIOD_X_B_MS, easing = LinearEasing), RepeatMode.Restart),
        label = "wXB",
    )
    val wanderYB = infinite.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(WANDER_PERIOD_Y_B_MS, easing = LinearEasing), RepeatMode.Restart),
        label = "wYB",
    )

    // Compile the two RuntimeShaders once + bind BitmapShaders. Null on failure
    // → SG-1 MatteBlack fallback (no animated fallback).
    val shaders = remember(cnB, crB, lnB) {
        try {
            val cellSrc = context.assets.open("shaders/stained_glass_cell.agsl")
                .bufferedReader().use { it.readText() }
            val leadSrc = context.assets.open("shaders/stained_glass_lead.agsl")
                .bufferedReader().use { it.readText() }
            val cs = android.graphics.RuntimeShader(cellSrc).apply {
                setInputShader(
                    "cellNormal",
                    android.graphics.BitmapShader(
                        cnB.asAndroidBitmap(),
                        android.graphics.Shader.TileMode.REPEAT,
                        android.graphics.Shader.TileMode.REPEAT,
                    ),
                )
                setInputShader(
                    "cellRoughness",
                    android.graphics.BitmapShader(
                        crB.asAndroidBitmap(),
                        android.graphics.Shader.TileMode.REPEAT,
                        android.graphics.Shader.TileMode.REPEAT,
                    ),
                )
            }
            val ls = android.graphics.RuntimeShader(leadSrc).apply {
                setInputShader(
                    "leadNormal",
                    android.graphics.BitmapShader(
                        lnB.asAndroidBitmap(),
                        android.graphics.Shader.TileMode.CLAMP,
                        android.graphics.Shader.TileMode.CLAMP,
                    ),
                )
            }
            cs to ls
        } catch (e: Exception) {
            android.util.Log.w("BeheldChapel", "AGSL init failed (Sealed Archeotech: MatteBlack fallback)", e)
            null
        }
    }

    // SG-1: shader-compile failure fallback — inline MatteBlack rect
    // with 1.18× height for zone-2 overflow. No animated fallback per doctrine.
    if (shaders == null) {
        androidx.compose.foundation.layout.Spacer(modifier = Modifier.fillMaxSize().drawBehind {
            drawRect(color = MatteBlack, size = Size(size.width, size.height * 1.18f))
        })
        return
    }
    val (cellShader, leadShader) = shaders
    val cellPaint = remember(cellShader) {
        // isAntiAlias=true + isFilterBitmap=true.
        // Cell polygons render via drawPath (not clipPath+drawRect)
        // so Paint AA delivers sub-pixel coverage on polygon edges. Bilinear
        // filtering smooths cell-substrate texture sampling under tile scale.
        android.graphics.Paint().apply {
            shader = cellShader
            isAntiAlias = true
            isFilterBitmap = true
        }
    }
    val leadPaint = remember(leadShader) {
        // isFilterBitmap=true for lead bake texture sampling.
        // Lead-edge AA is handled in-shader via smoothstep alpha on nSample.b.
        android.graphics.Paint().apply {
            shader = leadShader
            isAntiAlias = true
            isFilterBitmap = true
        }
    }

    // Hoisted scratch — zero per-frame allocation on the hot path (Invariant 6).
    val lightArray = remember { FloatArray(12) }        // 3 lights × 4 floats
    val tintArray = remember { FloatArray(12) }         // 3 tints × 4 floats
    val adjacentTintArray = remember { FloatArray(20) } // 5 adjacent × 4 floats
    val cellTintScratch = remember { FloatArray(4) }
    val cellPath = remember { Path() }

    // Per-cell radii (parity).
    val cellRadii = remember(Unit) {
        FloatArray(STAINED_GLASS_CELLS.size) { i ->
            val c = STAINED_GLASS_CELLS[i]
            var maxR = 0f
            c.vertices.forEach { v ->
                val r = hypot(v.x - c.centroid.x, v.y - c.centroid.y)
                if (r > maxR) maxR = r
            }
            maxR
        }
    }

    // Unique-edge structures parity (lead is full-canvas, but adjacency is needed
    // per the lead shader's `cellTintsAdjacent` uniform — sampled from up to 5
    // neighbors of each cell, averaged inside the shader).
    val tilePxState = with(density) { 120.dp.toPx() }

    androidx.compose.foundation.layout.Spacer(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                if (size.width <= 0f || size.height <= 0f) return@drawBehind
                if (animatedPalette.isEmpty()) return@drawBehind

                drawRect(MatteBlack)

                val w = size.width
                val h = size.height
                val effectiveH = h * 1.18f
                val cellsXScale = w
                val cellsYScale = effectiveH / 1.4f
                val isoScale = kotlin.math.max(cellsXScale, cellsYScale)

                // 3-source Lissajous with bE-aware VisibleStrip Y-bound
                // interpolation + tSpeed (Auramite Shimmer pattern). At bE=0
                // (controls visible) all 3 source orbits collapse to the
                // narrow Y band between album art and controls; at bE=1 they
                // reach their natural Lissajous Y range. tSpeed boosts angular
                // velocity by 1.8× at bE=0 to compensate for the tighter spatial
                // sweep.
                val bE = bottomExtension.coerceIn(0f, 1f)
                val bESmooth = bE * bE * (3f - 2f * bE)
                val tSpeed = 1.0f + (1f - bESmooth) * 0.8f
                val alphaShift = 0.60f + 0.40f * bESmooth

                // VisibleStrip in effectiveH coords (mirror of Auramite's
                // VisibleStripTop/Bottom — narrow Y band visible between album
                // art and controls when player controls are showing).
                val stripCy = effectiveH *
                    (CHAPEL_VISIBLE_STRIP_TOP_FRAC + CHAPEL_VISIBLE_STRIP_BOTTOM_FRAC) * 0.5f
                val stripRy = effectiveH *
                    (CHAPEL_VISIBLE_STRIP_BOTTOM_FRAC - CHAPEL_VISIBLE_STRIP_TOP_FRAC) * 0.5f

                val twoPi = (2.0 * Math.PI).toFloat()
                val tx = if (reduceMotion) 0.0f else wanderX.value
                val ty = if (reduceMotion) 0.5f else wanderY.value
                val wanderAngle = tx * twoPi * tSpeed
                val radialT = 0.5f + 0.5f * kotlin.math.sin(ty * twoPi * tSpeed)
                val ellipseCx = w * 0.5f
                val pCyNatural = effectiveH * 0.42f
                val innerRx = w * WANDER_INNER_RX_FRAC
                val innerRy = effectiveH * WANDER_INNER_RY_FRAC
                val outerRx = w * WANDER_OUTER_RX_FRAC
                val outerRy = effectiveH * WANDER_OUTER_RY_FRAC
                val rx = innerRx + (outerRx - innerRx) * radialT
                val ryNatural = innerRy + (outerRy - innerRy) * radialT
                // Y-bound interpolation against VisibleStrip.
                val pCyEff = stripCy + (pCyNatural - stripCy) * bESmooth
                val pRyEff = stripRy + (ryNatural - stripRy) * bESmooth
                val cosA = kotlin.math.cos(wanderAngle)
                val sinA = kotlin.math.sin(wanderAngle)
                val pCxComputed = ellipseCx + rx * cosA
                val pCyComputed = pCyEff + pRyEff * sinA
                val pCx = testOverride?.primaryPosition?.x ?: pCxComputed
                val pCy = testOverride?.primaryPosition?.y ?: pCyComputed

                val txA = if (reduceMotion) 0.0f else wanderXA.value
                val tyA = if (reduceMotion) 0.5f else wanderYA.value
                val angleA = txA * twoPi * tSpeed
                val radialTA = 0.5f + 0.5f * kotlin.math.sin(tyA * twoPi * tSpeed)
                val rxA = w * WANDER_A_INNER_RX_FRAC +
                    (w * WANDER_A_OUTER_RX_FRAC - w * WANDER_A_INNER_RX_FRAC) * radialTA
                val ryANatural = effectiveH * WANDER_A_INNER_RY_FRAC +
                    (effectiveH * WANDER_A_OUTER_RY_FRAC - effectiveH * WANDER_A_INNER_RY_FRAC) * radialTA
                val aCyNatural = effectiveH * WANDER_A_CY_FRAC
                val aCyEff = stripCy + (aCyNatural - stripCy) * bESmooth
                val aRyEff = stripRy + (ryANatural - stripRy) * bESmooth
                val aCxComputed = w * WANDER_A_CX_FRAC + rxA * kotlin.math.cos(angleA)
                val aCyComputed = aCyEff + aRyEff * kotlin.math.sin(angleA)
                val aCx = testOverride?.secondaryAPosition?.x ?: aCxComputed
                val aCy = testOverride?.secondaryAPosition?.y ?: aCyComputed

                val txB = if (reduceMotion) 0.0f else wanderXB.value
                val tyB = if (reduceMotion) 0.5f else wanderYB.value
                val angleB = txB * twoPi * tSpeed
                val radialTB = 0.5f + 0.5f * kotlin.math.sin(tyB * twoPi * tSpeed)
                val rxB = w * WANDER_B_INNER_RX_FRAC +
                    (w * WANDER_B_OUTER_RX_FRAC - w * WANDER_B_INNER_RX_FRAC) * radialTB
                val ryBNatural = effectiveH * WANDER_B_INNER_RY_FRAC +
                    (effectiveH * WANDER_B_OUTER_RY_FRAC - effectiveH * WANDER_B_INNER_RY_FRAC) * radialTB
                val bCyNatural = effectiveH * WANDER_B_CY_FRAC
                val bCyEff = stripCy + (bCyNatural - stripCy) * bESmooth
                val bRyEff = stripRy + (ryBNatural - stripRy) * bESmooth
                val bCxComputed = w * WANDER_B_CX_FRAC + rxB * kotlin.math.cos(angleB)
                val bCyComputed = bCyEff + bRyEff * kotlin.math.sin(angleB)
                val bCx = testOverride?.secondaryBPosition?.x ?: bCxComputed
                val bCy = testOverride?.secondaryBPosition?.y ?: bCyComputed

                // Update shared light uniform scratch (3 sources × 4 floats).
                // Packing: (x, y, alpha, radiusScale).
                lightArray[0] = pCx; lightArray[1] = pCy; lightArray[2] = alphaShift * 1.0f; lightArray[3] = 1.0f
                lightArray[4] = aCx; lightArray[5] = aCy; lightArray[6] = alphaShift * 0.85f; lightArray[7] = 0.95f
                lightArray[8] = bCx; lightArray[9] = bCy; lightArray[10] = alphaShift * 0.85f; lightArray[11] = 0.95f

                // Tints: primary warm-ivory, A warm-clerestory, B cool side-lancet.
                // (r, g, b, zHeight)
                tintArray[0] = 1.0f; tintArray[1] = 0.929f; tintArray[2] = 0.816f; tintArray[3] = 0.60f
                tintArray[4] = 1.0f; tintArray[5] = 0.894f; tintArray[6] = 0.690f; tintArray[7] = 0.70f
                tintArray[8] = 0.784f; tintArray[9] = 0.847f; tintArray[10] = 0.910f; tintArray[11] = 0.70f

                // Common cell-shader uniforms (update once before the per-cell loop).
                cellShader.setFloatUniform("viewport", w, effectiveH)
                cellShader.setFloatUniform("tilePx", tilePxState)
                cellShader.setFloatUniform("lightPositions", lightArray)
                cellShader.setFloatUniform("lightTints", tintArray)
                cellShader.setFloatUniform("alphaShift", alphaShift)

                // ── AGSL cell pass — Convention #11 (4th of 5 sites): per-cell
                // drawPath(cellPath, cellPaint) with Paint.isAntiAlias=true.
                // NO graphicsLayer{renderEffect}. Polygon-correct fragment culling comes from the
                // cell path itself; an in-shader circle-SDF guard would clip each cell to its
                // circumscribed disc and let adjacent discs bleed past polygon edges.
                val nativeCanvas = drawContext.canvas.nativeCanvas
                for (i in STAINED_GLASS_CELLS.indices) {
                    val cell = STAINED_GLASS_CELLS[i]
                    val cx = cell.centroid.x * cellsXScale
                    val cy = cell.centroid.y * cellsYScale
                    val radiusPx = cellRadii[i] * isoScale

                    // Build polygon path from vertices (reused for glow below).
                    cellPath.reset()
                    cell.vertices.forEachIndexed { idx, v ->
                        val vx = v.x * cellsXScale
                        val vy = v.y * cellsYScale
                        if (idx == 0) cellPath.moveTo(vx, vy) else cellPath.lineTo(vx, vy)
                    }
                    cellPath.close()

                    val colorIdx = STAINED_GLASS_CELL_COLOR_INDEX[i]
                        .coerceIn(0, animatedPalette.size - 1)
                    val tintColor = animatedPalette[colorIdx]
                    val argb = tintColor.toArgb()
                    cellTintScratch[0] = ((argb shr 16) and 0xFF) / 255f
                    cellTintScratch[1] = ((argb shr 8) and 0xFF) / 255f
                    cellTintScratch[2] = (argb and 0xFF) / 255f
                    cellTintScratch[3] = 1f
                    cellShader.setFloatUniform("cellTint", cellTintScratch)

                    // drawPath replaces clipPath + drawRect. Android hardware Canvas.clipPath does NOT
                    // anti-alias the clip edge reliably (driver-variable on
                    // API 33+, no AA pre-33). drawPath with isAntiAlias=true
                    // Paint rasterizes the polygon with sub-pixel coverage
                    // alpha — eliminates jagged cell-edge artifacts. Single draw call (no stencil setup).
                    // Convention #11 honored: Paint.shader binding
                    // is unchanged; primitive is drawPath instead of drawRect
                    // (same Skia paint-level mechanism; no RenderNode effect).
                    nativeCanvas.drawPath(cellPath.asAndroidPath(), cellPaint)

                    // Change C transmission glow — additive screen-blend bleed of
                    // each cell's palette tint past its border.
                    val dxP = cx - pCx; val dyP = cy - pCy
                    val diagonal = hypot(w, effectiveH)
                    val halfPowerDist = 0.15f * diagonal
                    val sigma = halfPowerDist / sqrt(2.0 * kotlin.math.ln(2.0)).toFloat()
                    val twoSigmaSq = 2f * sigma * sigma
                    val sP = exp(-((dxP * dxP + dyP * dyP).toDouble()) / twoSigmaSq.toDouble()).toFloat()
                    val dxA = cx - aCx; val dyA = cy - aCy
                    val sA = exp(-((dxA * dxA + dyA * dyA).toDouble()) / twoSigmaSq.toDouble()).toFloat()
                    val dxB = cx - bCx; val dyB = cy - bCy
                    val sB = exp(-((dxB * dxB + dyB * dyB).toDouble()) / twoSigmaSq.toDouble()).toFloat()
                    val maxSweep = kotlin.math.max(sP, kotlin.math.max(sA, sB))
                    if (maxSweep > 0.05f) {
                        val glowAlpha = (maxSweep * 0.30f).coerceIn(0f, 0.30f)
                        val glowRadius = radiusPx * 1.08f
                        drawPath(
                            cellPath,
                            Brush.radialGradient(
                                colors = listOf(
                                    tintColor.copy(alpha = glowAlpha),
                                    Color.Transparent,
                                ),
                                center = Offset(cx, cy),
                                radius = glowRadius,
                            ),
                            blendMode = BlendMode.Screen,
                        )
                    }
                }

                // Populate adjacent tint scratch from cell 0..4 palette indices
                // as a deterministic stable proxy — shader averages populated slots.
                for (j in 0 until 5) {
                    val idx = STAINED_GLASS_CELL_COLOR_INDEX[j]
                        .coerceIn(0, animatedPalette.size - 1)
                    val c = animatedPalette[idx].toArgb()
                    val base = j * 4
                    adjacentTintArray[base + 0] = ((c shr 16) and 0xFF) / 255f
                    adjacentTintArray[base + 1] = ((c shr 8) and 0xFF) / 255f
                    adjacentTintArray[base + 2] = (c and 0xFF) / 255f
                    adjacentTintArray[base + 3] = 1f
                }

                leadShader.setFloatUniform("viewport", w, effectiveH)
                leadShader.setFloatUniform("leadRoughness", 0.45f)
                leadShader.setFloatUniform("lightPositions", lightArray)
                leadShader.setFloatUniform("lightTints", tintArray)
                leadShader.setFloatUniform("cellTintsAdjacent", adjacentTintArray)
                leadShader.setFloatUniform("bevelTintMix", 0.45f)

                // ── AGSL lead pass — Convention #11 (5th of 5 sites): single
                // full-canvas drawRect with direct linear-scale UV. NO
                // graphicsLayer{renderEffect}. ─────────────────────────────────
                nativeCanvas.drawRect(0f, 0f, w, effectiveH, leadPaint)

                // Vignette parity (matches the Chapel Chorus vignette).
                drawRect(
                    brush = Brush.radialGradient(
                        colorStops = arrayOf(
                            0.0f to Color.Transparent,
                            0.55f to Color.Transparent,
                            1.0f to Color.Black.copy(alpha = 0.20f),
                        ),
                        center = Offset(w * 0.5f, effectiveH * 0.5f),
                        radius = kotlin.math.max(w, effectiveH) * 0.70f,
                    ),
                    topLeft = Offset.Zero,
                    size = Size(w, effectiveH),
                )
            },
    )
}
