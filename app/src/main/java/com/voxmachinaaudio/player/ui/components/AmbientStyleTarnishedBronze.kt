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

import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Tarnished Bronze ambient — fifth AGSL-using ambient in Vox; sibling to Beheld Auramite,
 * Lantern Obsidian, Etched Cogitator, and Beheld Chapel.
 *
 * Inherits Convention #11 (RuntimeShader via android.graphics.Paint + nativeCanvas.drawRect;
 * NO graphicsLayer { renderEffect = ... } anywhere) and Convention #12 (archeotech grey-out
 * for API-gated AGSL rites without legacy fallback — picker entry visible-but-disabled on
 * sub-Tiramisu devices; binding for all MATERIAL entries).
 *
 * **AGSL is the sole render path.**
 * Sub-Tiramisu picker entry is archeotech-greyed. No animated fallback, no static-substrate
 * fallback. SG-1 (shader compile failure on API 33+) renders an inline [BronzeDim] dim-rect
 * inside the outer 1.10× graphicsLayer — zone-2 coverage preserved.
 *
 * **Render model — Auramite ambient-sun precedent (no palette coupling):**
 * A unit-length 2D direction (`sunDir`) rotates slowly via irrational √2/√3 Lissajous
 * (~39s X-cycle, ~32s Y-cycle, never retraces — slower than Auramite's ~32s/~26s).
 * The AGSL shader uses `sunDir` as a
 * screen-space dot product against each pixel's normalized viewport position, producing
 * a coherent half-screen brightness gradient that sweeps as the direction rotates. This
 * is NOT a point light — there is no falloff, no localized hot-spot; the whole substrate
 * carries a directional brightness slope.
 *
 * Sun color cycles slowly between **warm gold** (`1.00, 0.78, 0.40`) and **warm ember**
 * (`1.00, 0.62, 0.30`) on a ~30s period. Both anchors stay within the bronze-harmonious
 * warm spectrum — no cool-palette excursion ever. **No `AmbientPalette` coupling** — a
 * cool palette × warm bronze produces muddy unblendable output regardless
 * of compositing strategy, so Bronze opts out of palette coupling entirely. The `palette`
 * parameter is retained in the composable signature for API consistency with sibling rites
 * but is intentionally unused.
 *
 * **No audio coupling:** no `audioEnv` uniform exists in `tarnished_bronze.agsl`; `sunStrength` includes
 * only a passive ±15% sine-pulse breathing on a 9s period.
 *
 * **Bottom-extension:** zone-2 coverage is unconditional via the 1.10× top-pivot
 * [graphicsLayer] below. The directional gradient inherently covers the entire viewport
 * (including the controls-collapsed revealed zone) without per-bE position modulation,
 * so [bottomExtension] is accepted but not consumed in the shader path — analogous to
 * Lantern Obsidian's `@Suppress("UNUSED_PARAMETER")` precedent.
 *
 * Conventions:
 * - `RuntimeShader` bound via `Paint.shader` + `nativeCanvas.drawRect` (Convention #11).
 * - No `graphicsLayer { renderEffect = ... }` anywhere in the AGSL path (Adreno race ban).
 * - Outer top-pivot graphicsLayer (`scaleX=1.1, scaleY=1.1, clip=true`) gives ~0.05h
 *   zone-2 overbleed for bottom-extension affordance; zone-1+2 coverage is structurally
 *   guaranteed by the outer `Box.fillMaxSize` from `AmbientBackground`.
 *
 * @param palette Animated 3-color palette from [rememberAmbientPalette]. Retained for
 *   API consistency with sibling rites. **Not consumed** in this ambient — see model notes
 *   above (no palette coupling on the bronze substrate).
 * @param bottomExtension Controls-collapsed reveal extent in [0f, 1f]. Accepted but not
 *   consumed; zone-2 coverage is unconditional via the outer 1.10× graphicsLayer.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
internal fun TarnishedBronzeAmbient(
    palette: AmbientPalette,
    bottomExtension: Float = 0f,
) {
    val context = LocalContext.current

    // Albedo bitmap: loaded once.
    var albedoBmp by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(Unit) {
        albedoBmp = withContext(Dispatchers.IO) {
            try {
                context.assets.open("ambient/tarnished_bronze/tarnished_bronze_albedo.webp")
                    .use { stream -> BitmapFactory.decodeStream(stream)?.asImageBitmap() }
            } catch (_: Exception) {
                null
            }
        }
    }

    // Normal + roughness bitmaps: AGSL path only; loaded unconditionally (single path post-seal).
    var normalBmp by remember { mutableStateOf<ImageBitmap?>(null) }
    var roughBmp by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(Unit) {
        normalBmp = withContext(Dispatchers.IO) {
            try {
                context.assets.open("ambient/tarnished_bronze/tarnished_bronze_normal.webp")
                    .use { stream -> BitmapFactory.decodeStream(stream)?.asImageBitmap() }
            } catch (_: Exception) {
                null
            }
        }
    }
    LaunchedEffect(Unit) {
        roughBmp = withContext(Dispatchers.IO) {
            try {
                context.assets.open("ambient/tarnished_bronze/tarnished_bronze_roughness.webp")
                    .use { stream -> BitmapFactory.decodeStream(stream)?.asImageBitmap() }
            } catch (_: Exception) {
                null
            }
        }
    }

    // Outer top-pivot graphicsLayer — Convention #11 (NO renderEffect; Adreno offscreen
    // race ban honored by absence). 1.10× from TopCenter extends rendered content past
    // the layout's bottom edge, filling the controls-collapsed nav-tab zone. Matches
    // Lantern Obsidian + Auramite Shimmer + Etched Cogitator shipped pattern.
    // Zone-1 covered by AmbientBackground.fillMaxSize; Zone-2 covered by this 1.10× scale.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                transformOrigin = TransformOrigin(0.5f, 0f)
                scaleX = 1.10f
                scaleY = 1.10f
                clip = true
            },
    ) {
        TarnishedBronzeAgsl(albedoBmp, normalBmp, roughBmp, palette, bottomExtension)
    }
}


/**
 * AGSL render path. Active on API 33+ (Android 13 / Tiramisu).
 *
 * Loads `shaders/tarnished_bronze.agsl` from assets, compiles it once via
 * [android.graphics.RuntimeShader]. Per-frame updates: viewport, sunDir, sunColor,
 * sunStrength — all computed Kotlin-side from a single Lissajous rotation plus a
 * warm-shade slow cycle. One-shot updates at remember-init only: textureSize
 * (depends on loaded bitmap dimensions, not time). Applies the shader via
 * `Paint.shader` + `nativeCanvas.drawRect` per Convention #11.
 *
 * The AGSL shader uses `sunDir` for a screen-space directional gradient — not for a
 * point-light position. Each pixel's normalized viewport coord is dotted against `sunDir`,
 * producing a coherent half-screen brightness slope that rotates as `sunDir` does.
 *
 * Two enrichment registers layered atop the directional sun:
 *   1. **Normal-modulated specular.** A 3D sun vector (sunDir lifted by Z=0.6 for a broad
 *      lobe) is dotted against the decoded normal at each pixel; pow(NdotL, specPower)
 *      drives an additive sun-tinted glint, gated by screenLit so it fires only on the
 *      lit half-screen. Burnished sweeps and chevron/patina micro-relief now catch the
 *      sun directly as it rotates. Roughness attenuates both the wash and the glint.
 *   2. **Patina breathing.** A low-frequency 2D drift across substrate-UV space modulates
 *      substrate luminance (±8%) and a small ember-warmth tilt on the positive half of
 *      the wave only. Different bronze zones now drift on their own slow rhythm
 *      independent of the sun sweep. Frequencies on irrational ratios; the wave never
 *      perfectly retraces. Warm-spectrum only — no cool excursion.
 *      Driven by the `timeSeconds` uniform uploaded per-frame.
 *
 * Safety gates:
 * - **SG-1**: `RuntimeShader(source)` compile wrapped in try/catch → fall back to inline
 *   [BronzeDim] dim-rect (no animated fallback).
 * - **SG-2**: `context.assets.open(...)` load wrapped in try/catch → fall back to inline
 *   [BronzeDim] dim-rect (no animated fallback).
 * - **SG-3**: Null-bitmap guard — renders [BronzeDim] fill until all three bitmaps non-null.
 * - **SG-4**: `BitmapShader(bitmap, TileMode.CLAMP, TileMode.CLAMP)` explicit on all three.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun TarnishedBronzeAgsl(
    albedoBmp: ImageBitmap?,
    normalBmp: ImageBitmap?,
    roughBmp: ImageBitmap?,
    palette: AmbientPalette,
    bottomExtension: Float,
) {
    // SG-3: null-bitmap guard — render BronzeDim fallback until all three bitmaps loaded.
    if (albedoBmp == null || normalBmp == null || roughBmp == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithContent {
                    drawRect(BronzeDim)
                },
        )
        return
    }

    val context = LocalContext.current
    val timeSeconds = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) {
            withInfiniteAnimationFrameNanos { nanos: Long ->
                if (last != 0L) {
                    timeSeconds.floatValue += (nanos - last) / 1_000_000_000f
                }
                last = nanos
            }
        }
    }

    // SG-1 + SG-2: compile RuntimeShader + load asset; unified catch → inline BronzeDim
    // dim-rect (no animated fallback).
    // SG-4: TileMode.CLAMP explicit on all three BitmapShader constructions.
    // BitmapShaders are remember'd alongside runtimeShader to prevent per-recomposition re-upload.
    val runtimeShader = remember(albedoBmp, normalBmp, roughBmp) {
        try {
            val source = context.assets.open("shaders/tarnished_bronze.agsl")
                .bufferedReader().use { it.readText() }
            android.graphics.RuntimeShader(source).also { shader ->
                shader.setInputShader(
                    "substrate",
                    android.graphics.BitmapShader(
                        albedoBmp.asAndroidBitmap(),
                        android.graphics.Shader.TileMode.CLAMP,
                        android.graphics.Shader.TileMode.CLAMP,
                    ),
                )
                shader.setInputShader(
                    "normalMap",
                    android.graphics.BitmapShader(
                        normalBmp.asAndroidBitmap(),
                        android.graphics.Shader.TileMode.CLAMP,
                        android.graphics.Shader.TileMode.CLAMP,
                    ),
                )
                shader.setInputShader(
                    "roughnessMap",
                    android.graphics.BitmapShader(
                        roughBmp.asAndroidBitmap(),
                        android.graphics.Shader.TileMode.CLAMP,
                        android.graphics.Shader.TileMode.CLAMP,
                    ),
                )
                // textureSize: populated from runtime bitmap dimensions, NOT hardcoded.
                // If BitmapFactory.Options.inSampleSize > 1 downsizes the bitmap, this
                // reflects the actual loaded dimensions and UV math stays correct.
                shader.setFloatUniform(
                    "textureSize",
                    normalBmp.width.toFloat(),
                    normalBmp.height.toFloat(),
                )
                // Per-light intensities are uploaded per-frame from the Canvas block.
            }
        } catch (e: Exception) {
            Log.w(
                "TarnishedBronze",
                "AGSL init failed; → inline BronzeDim dim-rect (Sealed Archeotech: no animated fallback)",
                e,
            )
            null
        }
    }

    // SG-1 fallback: shader compile or asset load failed → inline BronzeDim dim-rect.
    // Outer 1.10× graphicsLayer in TarnishedBronzeAmbient is inherited so zone-2 coverage
    // is preserved.
    if (runtimeShader == null) {
        Box(modifier = Modifier.fillMaxSize().drawWithContent { drawRect(BronzeDim) })
        return
    }

    // Paint allocation discipline: remember the Paint at composable
    // scope, reuse per frame. DO NOT construct inside the drawIntoCanvas lambda.
    val paint = remember(runtimeShader) {
        android.graphics.Paint().apply { shader = runtimeShader }
    }

    Canvas(modifier = Modifier.fillMaxSize()) {
        // Zero-viewport guard: prevents divide-by-zero NaN cascade in shader UV transform.
        if (size.width <= 0f || size.height <= 0f) return@Canvas

        // ── Viewport uniform ──────────────────────────────────────────────────────────────────
        runtimeShader.setFloatUniform("viewport", size.width, size.height)

        val t = timeSeconds.floatValue
        @Suppress("UNUSED_VARIABLE") val bE = bottomExtension.coerceIn(0f, 1f)

        // ── Directional sun (angle-parametrized) ─────────────
        // sunDir is a unit vector at angle θ(t). The angle is a linear rotation plus a
        // small irrational-ratio sinusoidal wander, so the path never perfectly retraces
        // yet the angular velocity stays bounded.
        //
        // θ is parametrized directly (not a 2D-Lissajous trace plus normalize): dividing by
        // `sunMag` when the raw 2D Lissajous passed near the origin swung the unit
        // direction by ~90° in a short window. dθ/dt = ω_base + amp·ω_wander·cos(...) is
        // bounded everywhere; no division-by-near-zero, no snap behavior at any corner.
        //
        // Album palette is incompatible with the warm bronze substrate; the sun
        // cycles between warm gold and ember only.
        val twoPi = 2f * PI.toFloat()
        val theta = BronzeSunOmegaBase * t * twoPi +
            BronzeSunWanderAmp * sin(BronzeSunOmegaWander * t * twoPi)
        val sunDirX = cos(theta)
        val sunDirY = sin(theta)

        // Warm-shade slow cycle: gold ↔ ember on ~30s period.
        val warmPhase = sin(PI.toFloat() * t / BronzeWarmCyclePeriod).let { it * it }
        val sunR = BronzeWarmGold[0] + warmPhase * (BronzeWarmEmber[0] - BronzeWarmGold[0])
        val sunG = BronzeWarmGold[1] + warmPhase * (BronzeWarmEmber[1] - BronzeWarmGold[1])
        val sunB = BronzeWarmGold[2] + warmPhase * (BronzeWarmEmber[2] - BronzeWarmGold[2])

        // Sun strength: base weight × subtle intensity breathing. Base weight is calibrated
        // higher than Auramite's sun (Bronze is the ONLY light source — no per-node catchlights
        // to stack on top of the directional gradient). Pulse range is bounded by the floor
        // constant so even the dimmest side preserves bronze identity. ~9s breathing period.
        val pulse = sin(PI.toFloat() * t / BronzeSunPulsePeriod).let { it * it }
        val strength = BronzeSunBaseWeight * (BronzeSunPulseFloor + (1f - BronzeSunPulseFloor) * pulse)

        runtimeShader.setFloatUniform("sunDir", sunDirX, sunDirY)
        runtimeShader.setFloatUniform("sunColor", sunR, sunG, sunB)
        runtimeShader.setFloatUniform("sunStrength", strength)
        // Drives patina-breathing regional drift inside the shader. Free-running time —
        // not the warm/pulse phase variables — the patina pattern needs its own clock.
        runtimeShader.setFloatUniform("timeSeconds", t)

        // palette parameter retained for API consistency with other ambients but unused here.
        @Suppress("UNUSED_EXPRESSION") palette

        // Convention #11: Paint.shader + nativeCanvas.drawRect. NO graphicsLayer{renderEffect}.
        drawContext.canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, paint)
    }
}

// ── Shared constants ─────────────────────────────────────────────────────────────────────────

// Near-black with warm bronze undertone; rendered when substrate is unavailable
// (SG-1 / SG-3 fallback). Mirrors the register-consistent dim-rect pattern:
// AuramiteDim (0xFF1F1600), ObsidianDim (dark-near-black), CogitatorDim (0xFF1A1A1E).
// Lightness ≈ 4 in Lab preserves identity at empty-state.
private val BronzeDim = Color(0xFF1C1200)

// ── Single warm sun angle parametrization ──────────────────────
// θ(t) = ω_base · t · 2π  +  amp · sin(ω_wander · t · 2π)
//
// Base rotation: one full revolution every ~60 s (slower than Auramite's ~32 s for a more
// meditative drift; Bronze is the only motion register on this substrate). Wander amplitude
// 0.35 rad (~20°) gives subtle non-uniform rotation. ω_wander on an irrational ratio to
// ω_base (sqrt(2) factor) so the perturbation never perfectly retraces the base loop.
//
// θ is parametrized directly rather than via 2D-Lissajous-plus-normalize, which produced
// angular-velocity spikes when the raw trace passed near the origin.
// Bounded dθ/dt = ω_base + amp·ω_wander everywhere.
private const val BronzeSunOmegaBase   = 1f / 60f                      // 60-second base revolution
private const val BronzeSunWanderAmp   = 0.35f                          // radians (~20°)
private val BronzeSunOmegaWander       = sqrt(2f) * (1f / 47f)         // irrational ratio to base; ~33s wander

// Sun strength: base weight (max sun contribution), pulse floor + pulse period.
// Base weight is the analogue of Auramite's sunTint.a (0.25). Bronze gets a substantially
// higher weight since it's the ONLY light source — no per-node catchlights stacking on top.
// Calibrated so the lit half of the screen is visibly warm without blowing out the bronze
// identity on the dim half.
private const val BronzeSunBaseWeight  = 0.80f
private const val BronzeSunPulseFloor  = 0.75f   // pulse range 0.60 - 0.80 of base
private const val BronzeSunPulsePeriod = 9f

// Warm-shade slow cycle period. ~30s feels like a slow color drift, not perceptible
// as a "color change" moment but visibly different over the span of a song.
private const val BronzeWarmCyclePeriod = 30f

// Two warm anchor colors for the sun. Both stay within the bronze-harmonious warm
// spectrum — no cool excursion. Floats are sRGB-ish linear-ish; uploaded directly to
// the AGSL float3 uniform.
private val BronzeWarmGold  = floatArrayOf(1.00f, 0.78f, 0.40f)  // gold, peak warmth
private val BronzeWarmEmber = floatArrayOf(1.00f, 0.62f, 0.30f)  // ember, deeper orange

