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
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.ColorUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Auramite Shimmer ambient — AGSL per-pixel BRDF render path (API 33+ / Tiramisu).
 *
 * **Sole render path:** AGSL is the sole render path. There is no animated
 * fallback. Sub-Tiramisu devices see the archeotech-greyed picker entry;
 * the `AmbientBackground` dispatch-site guard falls to `BlurAmbient` if a persisted
 * `AURAMITE_SHIMMER` selection reaches this composable on a sub-Tiramisu device at runtime.
 *
 * **AGSL physical model:** Per-pixel Lambertian-power BRDF sampling `auramite_normal.webp`
 * (Sobel-derived surface normals) and `auramite_roughness.webp`. Five Lissajous-driven light
 * positions passed as a `float4[5]` uniform. Produces per-grain-feature NdotL variation with
 * roughness-modulated specular power (tight glints on bevel edges, broad diffuse scatter on
 * flat regions). Ambient sun directional wash uses a screen-space gradient dotted against a
 * slowly-rotating Lissajous-driven `sunDir` — whole-substrate directional brightness that
 * reads as sunlight regardless of normal map distribution.
 *
 * Conventions:
 * - `RuntimeShader` bound via `Paint.shader` + `nativeCanvas.drawRect` (Convention #11).
 * - No `graphicsLayer { renderEffect = ... }` anywhere in the AGSL path (Adreno race ban).
 * - Outer top-pivot graphicsLayer (`scaleX=1.1, scaleY=1.1, clip=true`) gives ~0.05h
 *   zone-2 overbleed for bottom-extension affordance; zone-1+2 coverage is structurally
 *   guaranteed by the outer `Box.fillMaxSize` from `AmbientBackground`.
 *
 * Render structure: 1.1× scale pivoted at top-center (TransformOrigin(0.5f, 0f)). The
 * substrate's top stays anchored at viewport-top; its ~0.05h bottom overbleed sits in zone-2
 * (nav-tab area) permanently. As player controls collapse, more of the already-rendered
 * substrate becomes visible — the substrate itself NEVER translates
 * (doctrine: Geometric Canon Amendment VII, the vacated-zone host — the verse band is the one named exception).
 *
 * @param palette Animated 3-color palette from [rememberAmbientPalette]. The [AmbientPalette.accent]
 *   feed drives the environmental specular tint.
 * @param bottomExtension Drives shimmer-node Y-bound interpolation. At 0 (controls
 *   visible), all 5 nodes converge to the visible strip between album art and controls.
 *   At 1 (controls collapsed), nodes spread to their natural per-node ranges.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
internal fun AuramiteShimmerAmbient(
    palette: AmbientPalette,
    bottomExtension: Float = 0f,
) {
    val context = LocalContext.current

    // Albedo bitmap: loaded once, shared with AuramiteShimmerAgsl.
    var albedoBmp by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(Unit) {
        albedoBmp = withContext(Dispatchers.IO) {
            try {
                context.assets.open("ambient/auramite/auramite_albedo.webp").use { stream ->
                    BitmapFactory.decodeStream(stream)?.asImageBitmap()
                }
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
                context.assets.open("ambient/auramite/auramite_normal.webp").use { stream ->
                    BitmapFactory.decodeStream(stream)?.asImageBitmap()
                }
            } catch (_: Exception) {
                null
            }
        }
    }
    LaunchedEffect(Unit) {
        roughBmp = withContext(Dispatchers.IO) {
            try {
                context.assets.open("ambient/auramite/auramite_roughness.webp").use { stream ->
                    BitmapFactory.decodeStream(stream)?.asImageBitmap()
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    // Outer top-pivot graphicsLayer: no renderEffect. Status-bar bleed is impossible by
    // geometry (top-pivot under scaleY=1.1 expands only downward); clip=true is belt-and-
    // suspenders so the guarantee survives any future transformOrigin change.
    // The dim-rect fallback inside AuramiteShimmerAgsl inherits this graphicsLayer
    // envelope, giving zone-2 coverage to the empty-state.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                // Scale is 1.1: a 1.5× scale stacked on top of the ContentScale.Crop
                // upscale (1536-px-wide source → ~1080-px portrait viewport already requires
                // ~2.3× source upscale), and the net ~3.4× produced visible pixel-grid artifacts
                // on the 1536×1024 albedo. 1.1× reduces composite upscale to ~2.5×,
                // retaining a thin zone-2 overbleed.
                transformOrigin = TransformOrigin(0.5f, 0f)
                scaleX = 1.1f
                scaleY = 1.1f
                clip = true
            },
    ) {
        AuramiteShimmerAgsl(albedoBmp, normalBmp, roughBmp, palette, bottomExtension)
    }
}


/**
 * AGSL per-pixel BRDF render path. Active on API 33+ (Android 13 / Tiramisu).
 *
 * Loads `shaders/auramite_shimmer.agsl` from assets, compiles it once via [android.graphics.RuntimeShader].
 * Per-frame updates: viewport, alphaShift, sunDir, sunTint, lightPositions, lightTints — all
 * computed Kotlin-side from Lissajous math (5-light positions + sun direction) and palette state.
 * One-shot updates at remember-init only: textureSize (depends on loaded bitmap dimensions, not
 * time). Applies the shader via `Paint.shader` + `nativeCanvas.drawRect` per Convention #11
 * (no graphicsLayer { renderEffect = ... }).
 *
 * Safety gates:
 * - **SG-1**: `RuntimeShader(source)` compile wrapped in try/catch → fall back to inline
 *             [AuramiteDim] dim-rect (no animated fallback).
 * - **SG-2**: `context.assets.open(...)` load wrapped in try/catch → fall back to inline
 *             [AuramiteDim] dim-rect (no animated fallback).
 * - **SG-3**: Null-bitmap guard — renders [AuramiteDim] fill until all three bitmaps non-null.
 * - **SG-4**: `BitmapShader(bitmap, TileMode.CLAMP, TileMode.CLAMP)` explicit on all three.
 * - **SG-5**: `lightPositions[]` always padded to exactly 5 entries (20 floats); unused slots
 *             `float4(0,0,0,0)` (zero alpha → zero contribution).
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun AuramiteShimmerAgsl(
    albedoBmp: ImageBitmap?,
    normalBmp: ImageBitmap?,
    roughBmp: ImageBitmap?,
    palette: AmbientPalette,
    bottomExtension: Float,
) {
    // SG-3: null-bitmap guard — render AuramiteDim fallback until all three bitmaps loaded.
    if (albedoBmp == null || normalBmp == null || roughBmp == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithContent {
                    drawRect(AuramiteDim)
                },
        )
        return
    }

    val context = LocalContext.current
    val hslScratch = remember { FloatArray(3) }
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

    // SG-1 + SG-2: compile RuntimeShader + load asset; unified catch → inline AuramiteDim
    // dim-rect (no animated fallback).
    // SG-4: TileMode.CLAMP explicit on all three BitmapShader constructions.
    // BitmapShaders are remember'd alongside runtimeShader to prevent per-recomposition re-upload.
    val runtimeShader = remember(albedoBmp, normalBmp, roughBmp) {
        try {
            val source = context.assets.open("shaders/auramite_shimmer.agsl")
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
                shader.setFloatUniform("textureSize",
                    normalBmp.width.toFloat(), normalBmp.height.toFloat())
            }
        } catch (e: Exception) {
            Log.w("AuramiteShimmer", "AGSL init failed; → inline AuramiteDim dim-rect (Sealed Archeotech: no animated fallback)", e)
            null
        }
    }

    // SG-1 fallback: if shader compile or asset load failed, render inline AuramiteDim
    // dim-rect (no animated fallback). The outer 1.1× graphicsLayer
    // in AuramiteShimmerAmbient is inherited so zone-2 coverage is preserved.
    if (runtimeShader == null) {
        Box(modifier = Modifier.fillMaxSize().drawWithContent { drawRect(AuramiteDim) })
        return
    }

    // Paint allocation discipline: remember the Paint at composable scope,
    // reuse per frame. DO NOT construct inside the drawIntoCanvas lambda — GC pressure on
    // sub-flagship tier (Pixel 6a / A53 / Redmi Note 12) is a real dropped-frame vector.
    val paint = remember(runtimeShader) {
        android.graphics.Paint().apply { shader = runtimeShader }
    }

    // Reusable FloatArray for lightPositions: 5 lights × 4 floats = 20.
    // Allocated once at composable scope; mutated each frame.
    val lightArray = remember { FloatArray(20) }

    // Reusable FloatArray for lightTints: 5 lights × 4 floats (rgb + zHeight) = 20.
    // Per-light decorrelation. Allocated once; mutated each frame.
    val lightTintsArray = remember { FloatArray(20) }

    androidx.compose.foundation.Canvas(modifier = Modifier.fillMaxSize()) {
        // Zero-viewport guard: prevents divide-by-zero NaN cascade in shader UV transform.
        if (size.width <= 0f || size.height <= 0f) return@Canvas

        runtimeShader.setFloatUniform("viewport", size.width, size.height)

        ColorUtils.colorToHSL(palette.accent.toArgb(), hslScratch)
        val tintMix = sigmoidTintMix(hslScratch[1])
        val specularTint = lerp(WarmAuramiteCream, palette.accent, tintMix)

        // Decompose base specularTint into HSL once; per-light decorrelation in the loop
        // below rotates hue by node.tintHueOffset while preserving sat + lightness.
        ColorUtils.colorToHSL(specularTint.toArgb(), hslScratch)
        val baseHue = hslScratch[0]
        val baseSat = hslScratch[1]
        val baseLit = hslScratch[2]

        // ── bE-aware alpha attenuation (shared Kotlin logic): the alphaShift floor is 0.60.
        //
        // Rationale: the AGSL composite is hard-cap additive
        // (`min(base+hl, 1.0)`); additive blend delivers more visible pop per unit
        // highlight than screen-blend would, so no screen-blend compensation is needed.
        // Lobes are tight (0.15 maxDist coefficient), which also makes 5-light
        // geometric convergence rare, so convergence-blowout protection is
        // upstream-mitigated rather than downstream-required. The 0.60 floor acknowledges
        // the tighter spatial range at bE=0 without flattening bE=0 perception.
        val bE = bottomExtension.coerceIn(0f, 1f)
        val bESmooth = bE * bE * (3f - 2f * bE)
        val alphaShift = 0.60f + 0.40f * bESmooth
        runtimeShader.setFloatUniform("alphaShift", alphaShift)

        // ── Ambient sun directional wash ─────
        // Sun direction follows its OWN Lissajous path (independent from the 5 catchlight
        // nodes' Lissajous) with irrational √2/√3 ratio — never retraces. Normalize to
        // unit length so screenLit gradient magnitude stays consistent across frames; only
        // the DIRECTION wanders, not the intensity.
        //
        // Phase offset PI/2 on Y desyncs the X and Y oscillations at t=0 so the sun doesn't
        // start at degenerate (0,0). Magnitude guard (sunMag > 0.01) handles the rare moment
        // when both sin terms cross zero simultaneously — falls back to (1, 0) as a safe
        // default direction rather than producing NaN from a zero-vector normalize.
        val twoPi = 2f * PI.toFloat()
        val sunT = timeSeconds.floatValue
        val sunRawX = sin(WxSun * sunT * twoPi)
        val sunRawY = sin(WySun * sunT * twoPi + PI.toFloat() / 2f)
        val sunMag = sqrt(sunRawX * sunRawX + sunRawY * sunRawY)
        val sunDirX = if (sunMag > 0.01f) sunRawX / sunMag else 1f
        val sunDirY = if (sunMag > 0.01f) sunRawY / sunMag else 0f
        runtimeShader.setFloatUniform("sunDir", sunDirX, sunDirY)

        // Sun tint reuses the base specularTint (no per-light decorrelation — there's
        // only one sun). SunIntensityWeight 0.25: visible directional brightness without
        // overdriving the lit side into white-clamp on bright gold albedo.
        runtimeShader.setFloatUniform(
            "sunTint",
            specularTint.red,
            specularTint.green,
            specularTint.blue,
            SunIntensityWeight,
        )

        // bE-aware temporal speedup: at bE=0 the VisibleStrip math compresses every node
        // into a Y band of 0.20 (0.30–0.50), giving less spatial sweep than at bE=1 for
        // the same phase advancement. Without compensation, controls-visible state reads
        // as visually static. Multiply effective time so cramped spatial range is offset
        // by faster temporal phase advance: with multiplier 0.8, bE=0 → 1.8×;
        // bE=1 → 1.0×. (A wider strip needs less compensation.)
        val tSpeed = 1.0f + (1f - bESmooth) * 0.8f
        val t = timeSeconds.floatValue * tSpeed
        // (twoPi declared above in the sun-direction block.)

        // ── SG-5: Light positions — always pad to 5 entries (20 floats) ──────────────────────
        // Packing order: [x0,y0,alpha0,radius0, x1,y1,alpha1,radius1, ...]
        // Unused slots remain float4(0,0,0,0) from the previous frame (or from zero-init);
        // we write all 5 slots every frame to guarantee correctness.
        for (i in 0 until 5) {
            val node = ShimmerNodes[i]

            // Y-bounds interpolation: at bE=0 collapse to VisibleStrip; at bE=1 use natural bounds.
            val yMinEff = VisibleStripTop + (node.yMin - VisibleStripTop) * bESmooth
            val yMaxEff = VisibleStripBottom + (node.yMax - VisibleStripBottom) * bESmooth

            // Lissajous position in substrate-coordinate space [0,1].
            val rawX = sin(WxBase * t * node.freqMulX * twoPi + node.phaseOffsetX) * 0.5f + 0.5f
            val rawY = sin(WyBase * t * node.freqMulY * twoPi + node.phaseOffsetY) * 0.5f + 0.5f
            val lightX = node.xMin + rawX * (node.xMax - node.xMin)
            val lightY = yMinEff + rawY * (yMaxEff - yMinEff)

            // Convert to screen-space px (DrawScope size) for the shader's fragCoord space.
            val lx = size.width * lightX
            val ly = size.height * lightY

            val base = i * 4
            lightArray[base + 0] = lx
            lightArray[base + 1] = ly
            lightArray[base + 2] = node.alphaScale * alphaShift
            lightArray[base + 3] = node.radiusScale

            // ── Per-light tint decorrelation ─────────────────────────────────────────────────
            // Rotate base hue by node.tintHueOffset; preserve base sat + lightness.
            // (h + offset + 360) % 360 keeps hue in [0, 360) for any positive/negative offset.
            hslScratch[0] = ((baseHue + node.tintHueOffset) % 360f + 360f) % 360f
            hslScratch[1] = baseSat
            hslScratch[2] = baseLit
            val tintArgb = ColorUtils.HSLToColor(hslScratch)
            lightTintsArray[base + 0] = ((tintArgb shr 16) and 0xFF) / 255f
            lightTintsArray[base + 1] = ((tintArgb shr 8) and 0xFF) / 255f
            lightTintsArray[base + 2] = (tintArgb and 0xFF) / 255f
            lightTintsArray[base + 3] = node.zHeight
        }
        // android.graphics.RuntimeShader.setFloatUniform(String, FloatArray) — API 33+.
        // Uploads 20 floats each as the float4[5] AGSL array uniforms.
        runtimeShader.setFloatUniform("lightPositions", lightArray)
        runtimeShader.setFloatUniform("lightTints", lightTintsArray)

        // ── Draw: Paint.shader + nativeCanvas.drawRect — Convention #11 ──────────────────────
        // No graphicsLayer { renderEffect = ... } anywhere in this path.
        // Access the underlying android.graphics.Canvas via DrawScope.drawContext.canvas.nativeCanvas.
        drawContext.canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, paint)
    }
}


// Near-black warm undertone (lightness ≈ 4 in Lab): saturated goldenrod (lightness ≈ 52)
// read as alarming, not register-consistent as an empty-state. The dark tone preserves
// register identity at empty-state (SG-1 / SG-3 fallback + substrate loading).
private val AuramiteDim = Color(0xFF1F1600)

// Substrate-Y band visible BETWEEN album art and the player controls when controls
// are fully showing. Calibrated to span all three portrait screen-classes:
//   Compact-Short (320×600): album-art-bottom ≈ 0.263; controls-top ≈ ~0.50; strip OK.
//   Regular      (390×844): album-art-bottom ≈ 0.319; controls-top ≈ ~0.40; strip OK.
//   Large        (430×932): album-art-bottom ≈ 0.397; controls-top ≈ ~0.50; strip OK.
// The strip spans 0.30–0.50: tSpeed compensation handles the controls-visible
// motion-perception, leaving headroom to expand the physical sweep area for a
// less-frantic temporal cadence.
//
// Geometric trade-off accepted: VisibleStripTop=0.30 sits INSIDE the album-art rectangle
// on Regular (album-art bottom ≈0.319, 16px overlap at 844dp) and Large (album-art
// bottom ≈0.397, ~90px overlap at 932dp), under the current rendering equation:
//   - alphaShift floor = 0.60
//   - Composite = hard-cap additive `min(base + highlight, 1.0)`
// Worst-case convergence of a primary light center + sun term within the
// 90px overlap band on Large can hit framebuffer 1.0 clip. This is accepted:
// the visible flash at the album-art edge is rare convergence,
// the wider strip + lower attenuation gives the bE=0 motion perceptibility that
// was tuned for, and the overlap zone is at the bottom edge of the
// album art where users don't focus.
//
// Escape hatches if strict clearance becomes required:
//   raise VisibleStripTop to ≥0.32 (Regular clearance) or ≥0.40 (Large clearance);
//   a narrower strip would require raising the tSpeed multiplier from 0.8 → 1.5.
//
// VisibleStripBottom=0.50 remains the bottom clearance (Large album-art bottom 0.397
// is below this; the bottom edge clears all screen-classes).
private const val VisibleStripTop = 0.30f
private const val VisibleStripBottom = 0.50f

// Pale auramite-cream — the lerp-start color for environmental specular tinting.
// Pure white reads as flat spotlight; this warm-cream gives the highlight a "molten
// gold" register even before the album palette mixes in.
private val WarmAuramiteCream = Color(0xFFFFF1C9)

// Sun motion: randomized Lissajous. Irrational √2/√3 ratio guarantees
// the sun-direction path never retraces, matching the 5-light Lissajous discipline.
// Base coefficient 0.022 gives X-period ≈ 32s, Y-period ≈ 26s; combined directional
// motion feels like ~30s per "noticeable shift" but unpredictable. Normalization in
// the per-frame block keeps sunDir unit-length so the directional gradient magnitude
// stays consistent across frames (only DIRECTION wanders, not intensity).
private val WxSun = sqrt(2f) * 0.022f
private val WySun = sqrt(3f) * 0.022f

// Sun ambient weight on the AGSL path: 0.25. Higher values overdrove the lit-side toward
// white-clamp; 0.25 keeps the lit/unlit-side contrast visible against the gold
// albedo while leaving substrate detail readable through the brighter side.
private const val SunIntensityWeight = 0.25f

// Lissajous base frequencies. Irrational √2/√3 ratio guarantees the path never retraces.
// Scale 0.015: X-period 1/(√2*0.015) ≈ 47s, Y-period ≈ 38s — perceptible drift (slower
// periods read as static), glints firing visibly as the per-pixel NdotL crosses bevel-edge normals.
private val WxBase = sqrt(2f) * 0.015f
private val WyBase = sqrt(3f) * 0.015f

/**
 * A single roaming shimmer light. Five of these run simultaneously on independent
 * Lissajous paths, each with its own phase + frequency mult so they desynchronize.
 *
 * - [phaseOffsetX] / [phaseOffsetY]: radian-space starting phases on each axis. Five
 *   well-spaced values keep node positions visually distinct from composition entry.
 * - [freqMulX] / [freqMulY]: per-axis multipliers on the base ω. Independent per axis
 *   preserves the irrational X/Y Lissajous ratio (paths remain non-retracing).
 * - [radiusScale] / [alphaScale]: scales both passes' radius and alpha. Falloff between
 *   primary/secondary/tertiary prevents Overlay+Plus accumulation from blowing out to
 *   white where paths converge.
 * - [xMin]/[xMax] / [yMin]/[yMax]: substrate-coordinate roaming bounds (layout-X / Y).
 *   Bokeh-precedent structural pattern. The Y-bounds carry the actual album-art
 *   avoidance work (primary/tertiaries have yMin > album-art-bottom; secondaries
 *   roam full Y but rely on the bE=0 VisibleStrip interpolation to pull them into
 *   the visible band when controls are showing). X-bounds cluster centers but do
 *   NOT provide full horizontal separation from album art — see composable KDoc.
 */
private data class ShimmerNode(
    val phaseOffsetX: Float,
    val phaseOffsetY: Float,
    val freqMulX: Float,
    val freqMulY: Float,
    val radiusScale: Float,
    val alphaScale: Float,
    val xMin: Float, val xMax: Float,
    val yMin: Float, val yMax: Float,
    // Per-light decorrelation (AGSL path):
    //   tintHueOffset: AGSL rotates base specularTint hue per node before render.
    //   zHeight: lightDir Z component consumed by the AGSL shader per-pixel BRDF.
    val tintHueOffset: Float = 0f,   // degrees; rotates base specularTint hue per light
    val zHeight: Float = 0.7f,       // lightDir Z; 0.6 = broad/close, 0.85 = tight/far
)

private val ShimmerNodes = listOf(
    // Primary — center column below album art, brightest. Roams the lower pauldron
    // curves + plate-field where album art never reaches. Hero catchlight anchor.
    // tintHueOffset=0 (base cream-accent lerp), zHeight=0.60 (broad/close lobe).
    ShimmerNode(
        phaseOffsetX = 0f, phaseOffsetY = 0f,
        freqMulX = 1.0f, freqMulY = 1.0f,
        radiusScale = 1.0f, alphaScale = 1.0f,
        xMin = 0.20f, xMax = 0.80f,
        yMin = 0.50f, yMax = 1.0f,
        tintHueOffset = 0f, zHeight = 0.60f,
    ),
    // Secondary A — right edge cluster, full Y. Roams the right-side substrate band
    // [0.70, 1.0] in substrate-X coordinates; at the current 1.1× framing scale this
    // maps to a thin rightmost sliver of viewport-X. Partial overlap with album art's
    // horizontal extent is bounded by the Y-bound interpolation against VisibleStrip
    // at bE=0; Outside the bE=0 strip range, secondary A's contribution is bounded by
    // the screen-blend composite (cannot bleach past 1.0) rather than fully avoided.
    // tintHueOffset=+5° (subtle warm shift), zHeight=0.70 (mid).
    ShimmerNode(
        phaseOffsetX = 2.1f, phaseOffsetY = 3.7f,
        freqMulX = 1.13f, freqMulY = 0.88f,
        radiusScale = 0.95f, alphaScale = 0.85f,
        xMin = 0.70f, xMax = 1.0f,
        yMin = 0.0f, yMax = 1.0f,
        tintHueOffset = 5f, zHeight = 0.70f,
    ),
    // Secondary B — left edge cluster, full Y. Mirror of Secondary A (visible portion
    // peeks out at viewport-X ~0–0.10, the leftmost slice past album-art's left edge).
    // tintHueOffset=-5° (subtle cool shift), zHeight=0.70 (mid).
    ShimmerNode(
        phaseOffsetX = 4.5f, phaseOffsetY = 1.3f,
        freqMulX = 0.79f, freqMulY = 1.21f,
        radiusScale = 0.95f, alphaScale = 0.85f,
        xMin = 0.0f, xMax = 0.30f,
        yMin = 0.0f, yMax = 1.0f,
        tintHueOffset = -5f, zHeight = 0.70f,
    ),
    // Tertiary A — inner-right drift companion. Lower-Y biased; smaller; different
    // phase from Secondary A so they don't shadow each other on the right side.
    // tintHueOffset=+3° (mild warm), zHeight=0.85 (tight/far spotlight).
    ShimmerNode(
        phaseOffsetX = 1.4f, phaseOffsetY = 5.2f,
        freqMulX = 1.05f, freqMulY = 0.94f,
        radiusScale = 0.85f, alphaScale = 0.75f,
        xMin = 0.55f, xMax = 0.85f,
        yMin = 0.45f, yMax = 1.0f,
        tintHueOffset = 3f, zHeight = 0.85f,
    ),
    // Tertiary B — inner-left drift companion. Mirror of Tertiary A.
    // tintHueOffset=-3° (mild cool), zHeight=0.85 (tight/far spotlight).
    ShimmerNode(
        phaseOffsetX = 5.7f, phaseOffsetY = 2.6f,
        freqMulX = 0.91f, freqMulY = 1.08f,
        radiusScale = 0.85f, alphaScale = 0.75f,
        xMin = 0.15f, xMax = 0.45f,
        yMin = 0.45f, yMax = 1.0f,
        tintHueOffset = -3f, zHeight = 0.85f,
    ),
)

/**
 * Saturation-modulated specular tint mix.
 *
 * sat → 1.0 → 17.5% mix (asymptotic minimum, deeply saturated palette clamp)
 * sat → 0.0 → 30% mix   (asymptotic maximum, desaturated palette full budget)
 * Smoothstep interpolation between produces sigmoid roll-off.
 */
private fun sigmoidTintMix(saturation: Float): Float {
    val s = saturation.coerceIn(0f, 1f)
    val t = s * s * (3f - 2f * s)  // smoothstep
    return 0.30f - t * 0.125f
}
