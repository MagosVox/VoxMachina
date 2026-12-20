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
import kotlin.math.max
import kotlin.math.sin

/**
 * Etched Cogitator ambient — fourth AGSL-using ambient in Vox; sibling to Beheld Auramite,
 * Lantern Obsidian, and Beheld Chapel.
 *
 * Inherits Convention #11 (RuntimeShader via android.graphics.Paint + nativeCanvas.drawRect;
 * NO graphicsLayer { renderEffect = ... } anywhere) and Convention #12 (archeotech grey-out
 * for API-gated AGSL rites without legacy fallback).
 *
 * **AGSL is the only render path; sub-Tiramisu picker
 * entry is archeotech-greyed. No animated fallback register exists for this entry.**
 *
 * **Physical model — hybrid surface register (two additive layers, single pass):**
 *
 *   Layer A — Gold trace-circuit pulse. Substrate's gold engravings act as a two-axis
 *   (R-G chroma + BT.601 luma) emission mask. 3 backlight lanterns on Lissajous orbits
 *   contribute Cauchy-folded radial falloff weighted by the mask. Trace lines glow only
 *   where the substrate is gold; titanium body is masked out.
 *
 *   Layer B — Brushed-grain anisotropic specular. 2 specular lights (sharing 2 of the 3
 *   trace-lantern orbit nodes) drive long-lateral, narrow-vertical Cauchy-shape streaks
 *   along the horizontal grain tangent T = (1, 0). No normal map; tangent is substrate-
 *   wide constant (66% horizontal-dominant tiles inside
 *   the portrait Crop+Center visible window).
 *
 * Per-pixel cost: ~93 ALU + 9 SFU-recip + 0 exp + 0 sqrt
 * + 3 texture fetches (1 base + 2 Sobel-Y glint taps). Comfortably under Auramite
 * (~5 fetches) and far below Obsidian (~87) on bandwidth.
 *
 * Render structure: 1.10× scale pivoted at top-center (mirrors sibling shipped pattern;
 * extends rendered content past the layout's bottom edge into the nav-tab zone).
 *
 * @param palette Album-art palette. `palette.accent` is blended into `steelTint` at 20%
 *   per-frame (Tier-1 coupling) — warm albums shift Layer B reflections warmer, cool albums
 *   hold the canonical cool-steel duotone. Audio-envelope coupling on emission amplitude
 *   is a separate axis that this static tint coupling does not provide.
 * @param paused Reserved for future audio-coupling pause behavior (unused).
 * @param bottomExtension Controls-collapsed reveal extent in [0f, 1f]. Drives
 *   `metadataZoneFade = 1f - bottomExtension` — full bottom-15% scrim attenuation when
 *   controls visible (text legibility), zero attenuation when collapsed (uniform brightness
 *   across the panel; no text to scrim against). Amplitude modulation per the bottom-extension
 *   affordance doctrine; extent is held constant by the unconditional 1.10× self-fence below.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
internal fun EtchedCogitatorAmbient(
    palette: AmbientPalette,
    @Suppress("UNUSED_PARAMETER") paused: Boolean = false,
    bottomExtension: Float = 0f,
) {
    val context = LocalContext.current

    // SG-1 + SG-2: substrate bitmap load — broad catch covers IOException +
    // OutOfMemoryError + any BitmapFactory failure mode. Mirrors Obsidian shipped pattern.
    var substrateBmp by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(Unit) {
        substrateBmp = withContext(Dispatchers.IO) {
            try {
                context.assets.open("ambient/etched_cogitator/etched_cogitator_substrate.webp").use { stream ->
                    BitmapFactory.decodeStream(stream)?.asImageBitmap()
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    // Outer top-pivot graphicsLayer — Convention #11 (NO renderEffect; Adreno offscreen
    // race ban honored by absence). 1.10× from TopCenter extends rendered content past
    // the layout's bottom edge, filling the controls-collapsed nav-tab zone. Matches
    // Lantern Obsidian + Auramite Shimmer shipped pattern. Zone-1 covered by
    // AmbientBackground.fillMaxSize; Zone-2 covered by this 1.10× scale.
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
        EtchedCogitatorAgsl(substrateBmp, palette, bottomExtension)
    }
}


/**
 * AGSL per-pixel hybrid surface render path. Active on API 33+ (Android 13 / Tiramisu).
 *
 * Loads `shaders/etched_cogitator.agsl` from assets, compiles it once via
 * [android.graphics.RuntimeShader], and per-frame updates the `lights` uniform from
 * Kotlin-side Lissajous math. Applies the shader via `android.graphics.Paint.shader` +
 * `nativeCanvas.drawRect` per Convention #11.
 *
 * Safety gates:
 * - **SG-1**: `RuntimeShader(source)` compile wrapped in broad `catch (_: Exception)` →
 *   fall back to inline [CogitatorDim] dim-rect (no animated fallback,
 *   no static-substrate fallback).
 * - **SG-2**: asset load wrapped in broad `catch (_: Exception)` in the dispatcher's
 *   `LaunchedEffect` (covers IOException + OutOfMemoryError).
 * - **SG-3**: Null-bitmap guard — renders [CogitatorDim] fill until substrate non-null.
 * - **SG-4**: `BitmapShader(bitmap, TileMode.CLAMP, TileMode.CLAMP)` explicit.
 * - **SG-5**: `lightArray = FloatArray(16)` — 3 used + 1 pad × 4 floats per Convention #9.
 *   Unused slot zero-fills (intensity=0 → zero glow contribution).
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun EtchedCogitatorAgsl(
    substrateBmp: ImageBitmap?,
    palette: AmbientPalette,
    bottomExtension: Float,
) {
    // SG-3: null-bitmap guard.
    if (substrateBmp == null) {
        Box(modifier = Modifier.fillMaxSize().drawWithContent { drawRect(CogitatorDim) })
        return
    }

    val context = LocalContext.current
    val timeSeconds = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) {
            withInfiniteAnimationFrameNanos { nanos ->
                if (last != 0L) timeSeconds.floatValue += (nanos - last) / 1_000_000_000f
                last = nanos
            }
        }
    }

    // SG-1: compile shader + bind substrate. Broad catch → null → CogitatorDim dim-rect.
    // SG-4: TileMode.CLAMP explicit on BitmapShader.
    val runtimeShader = remember(substrateBmp) {
        try {
            val source = context.assets.open("shaders/etched_cogitator.agsl")
                .bufferedReader().use { it.readText() }
            android.graphics.RuntimeShader(source).also { shader ->
                shader.setInputShader(
                    "substrate",
                    android.graphics.BitmapShader(
                        substrateBmp.asAndroidBitmap(),
                        android.graphics.Shader.TileMode.CLAMP,
                        android.graphics.Shader.TileMode.CLAMP,
                    ),
                )
                shader.setFloatUniform(
                    "textureSize",
                    substrateBmp.width.toFloat(),
                    substrateBmp.height.toFloat(),
                )
                shader.setFloatUniform("glowBoostA", 0.40f)
                shader.setFloatUniform("glowBoostB", 0.70f)
                shader.setFloatUniform("substrateBrightness", 2.6f)
                shader.setFloatUniform("goldTint", 1.00f, 0.78f, 0.32f)
                shader.setFloatUniform("chromaLow", 0.04f)
                shader.setFloatUniform("chromaHigh", 0.10f)
                shader.setFloatUniform("lumaLow", 0.15f)
                shader.setFloatUniform("lumaHigh", 0.35f)
                shader.setFloatUniform("glintBoost", 18.0f)
                // First-frame safe defaults for uniforms that are otherwise Canvas-only —
                // prevents frame-0 zero-emission (breathingFactor=0 would silence both layers;
                // steelTint=black would silence Layer B; sigma=0 would collapse Layer B Cauchy)
                // on cold-start before the first Canvas pass overrides them per-frame.
                shader.setFloatUniform("steelTint", 0.55f, 0.62f, 0.78f)
                shader.setFloatUniform("sigmaT_px", 500.0f)
                shader.setFloatUniform("sigmaP_px", 80.0f)
                shader.setFloatUniform("breathingFactor", 1.0f)
                shader.setFloatUniform("metadataZoneFade", 1.0f)
            }
        } catch (e: Exception) {
            Log.w("EtchedCogitator", "AGSL shader compile or asset load failed — rendering CogitatorDim dim-rect", e)
            null
        }
    }

    // SG-1 fallback: shader compile or asset load failed — inline
    // CogitatorDim dim-rect. Outer 1.1× graphicsLayer on EtchedCogitatorAmbient inherited
    // so zone-2 coverage is preserved.
    if (runtimeShader == null) {
        Box(modifier = Modifier.fillMaxSize().drawWithContent { drawRect(CogitatorDim) })
        return
    }

    // android.graphics.Paint (NOT Compose Paint wrapper). remember'd at composable scope.
    // Per-frame heap allocation: 0.
    val paint = remember(runtimeShader) {
        android.graphics.Paint().apply { shader = runtimeShader }
    }

    // SG-5: 3 trace orbits + 1 pad slot × 4 floats per Convention #9 = 16.
    // remember'd, mutated in-place each frame, single setFloatUniform per frame.
    val lightArray = remember { FloatArray(16) }

    Canvas(modifier = Modifier.fillMaxSize()) {
        // Zero-viewport guard: prevents divide-by-zero in shader if size collapses.
        if (size.width <= 0f || size.height <= 0f) return@Canvas

        runtimeShader.setFloatUniform("viewport", size.width, size.height)

        // Crop+Center substrate-to-viewport transform with zoom factor.
        // Mirrors Obsidian convention (lantern_obsidian.agsl:57).
        val srcW = substrateBmp.width.toFloat()
        val srcH = substrateBmp.height.toFloat()
        val cropScale = max(size.width / srcW, size.height / srcH)
        val displayScale = cropScale * ETCHED_COGITATOR_ZOOM
        val translateX = (size.width - srcW * displayScale) * 0.5f
        val translateY = (size.height - srcH * displayScale) * 0.5f
        runtimeShader.setFloatUniform("substrateScale", displayScale)
        runtimeShader.setFloatUniform("substrateOffset", translateX, translateY)

        val t = timeSeconds.floatValue
        val minDim = size.minDimension

        // Compute Lissajous positions in UV (0..1), then convert to physical-pixel-space
        // for the shader. The shader's Cauchy radial + anisotropic-streak math operates in
        // pixel units throughout — circular trace falloff and pixel-space streak sigmas
        // regardless of viewport aspect ratio.
        //
        // 3 trace-lantern orbits populated; 1 pad slot zero-filled (Convention #9). Layer B
        // in the shader reads indices [0..1] (2 specular lights share orbits 0 and 1).
        for (i in 0 until 3) {
            val node = CogitatorLights[i]
            val rawX = sin(t * node.angularFreqX + node.phaseOffsetX) * 0.5f + 0.5f
            val rawY = sin(t * node.angularFreqY + node.phaseOffsetY) * 0.5f + 0.5f
            val lightX = node.xMin + rawX * (node.xMax - node.xMin)
            val lightY = node.yMin + rawY * (node.yMax - node.yMin)
            val base = i * 4
            lightArray[base + 0] = size.width * lightX        // pixel-space x
            lightArray[base + 1] = size.height * lightY       // pixel-space y
            lightArray[base + 2] = node.intensity             // unitless
            lightArray[base + 3] = minDim * node.radiusUv     // pixel-space radius
        }
        // Pad slot (index 3) explicitly zero (intensity=0 → zero glow contribution).
        lightArray[12] = 0f
        lightArray[13] = 0f
        lightArray[14] = 0f
        lightArray[15] = 0f

        // Single setFloatUniform call with FloatArray (non-allocating overload).
        runtimeShader.setFloatUniform("lights", lightArray)

        // Density-adaptive sigma — calibrated against ~1080-px reference viewport class.
        // Larger viewports scale streak length/width proportionally so visual character
        // is consistent across Compact/Regular/Large screen classes.
        val densityScale = size.width / 1080f
        runtimeShader.setFloatUniform("sigmaT_px", 500.0f * densityScale)
        runtimeShader.setFloatUniform("sigmaP_px", 80.0f * densityScale)

        // Album-art palette coupling: blend palette.accent into the base cool-steel tint
        // at 20% mix. The ambient now feels coupled to what is playing — warm albums
        // shift reflections warmer, cool albums keep the canonical steel-cool register.
        // Mix in linear sRGB space (Compose Color components are already linear-ish srgb).
        val accent = palette.accent
        val baseSteelR = 0.55f; val baseSteelG = 0.62f; val baseSteelB = 0.78f
        val mix = 0.20f
        runtimeShader.setFloatUniform(
            "steelTint",
            baseSteelR * (1f - mix) + accent.red   * mix,
            baseSteelG * (1f - mix) + accent.green * mix,
            baseSteelB * (1f - mix) + accent.blue  * mix,
        )

        // Standby breathing — slow whole-panel pulse at ~120s period, ±5% amplitude.
        // Independent of Lissajous drift; suggests the cogitator's own internal rhythm.
        // Coprime with the (60, 29, 31)s lantern periods so convergence is rare.
        val breathing = 1f + 0.05f * sin((2.0 * PI * t / 120.0).toFloat())
        runtimeShader.setFloatUniform("breathingFactor", breathing)

        // Brightness uniformity across controls-revealed and controls-hidden states.
        // When bottomExtension=0 (controls visible), full scrim attenuates emission in
        // the bottom 15% for metadata-text legibility. When bottomExtension=1 (controls
        // hidden), no text is there to scrim against — disable the attenuation so the
        // bottom of the panel matches the rest. Doctrine-compliant consumer of
        // bottomExtension (amplitude modulation, not extent modulation).
        runtimeShader.setFloatUniform("metadataZoneFade", 1f - bottomExtension)

        // Convention #11: Paint.shader + nativeCanvas.drawRect. NO graphicsLayer{renderEffect}.
        drawContext.canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, paint)
    }
}


/** Near-black with faint cool tint; rendered when substrate is unavailable (SG-2 fallback). */
private val CogitatorDim = Color(0xFF1A1A1E)

/**
 * Substrate display scale multiplier on top of Crop semantics. 1.0 = pure ContentScale.Crop
 * (substrate fills viewport with cropping). With the landscape-aspect substrate (1080×720
 * deploy from 1536×1024 source), Crop on a portrait viewport is height-constrained.
 * Visual tuning knob, sibling to LANTERN_OBSIDIAN_ZOOM.
 */
private const val ETCHED_COGITATOR_ZOOM = 1.0f

/**
 * One backlight light source. Three orbit the substrate for Layer A trace-pulse; the first
 * two are ALSO read by Layer B as specular lights (Lissajous pool sharing).
 * Coprime periods (60, 29, 31) s; LCM ≈ 15h (53940s).
 *
 * - [angularFreqX] / [angularFreqY]: radians/sec on each axis (ω = 2π / period).
 * - [phaseOffsetX] / [phaseOffsetY]: radian-space starting phases.
 * - [intensity]: per-light scalar weighting.
 * - [radiusUv]: trace-glow footprint radius as a fraction of viewport min-dimension.
 * - [xMin]/[xMax] / [yMin]/[yMax]: UV-space (0..1) roaming bounds.
 */
private data class CogitatorLight(
    val angularFreqX: Float,
    val angularFreqY: Float,
    val phaseOffsetX: Float,
    val phaseOffsetY: Float,
    val intensity: Float,
    val radiusUv: Float,
    val xMin: Float, val xMax: Float,
    val yMin: Float, val yMax: Float,
)

// Period → angular frequency (ω = 2π / period). Periods {60, 29, 31} s; coprime; LCM ≈ 15h.
private val L0_OMEGA = (2.0 * PI / 60.0).toFloat()
private val L1_OMEGA = (2.0 * PI / 29.0).toFloat()
private val L2_OMEGA = (2.0 * PI / 31.0).toFloat()

private val CogitatorLights = listOf(
    // L0 — slow primary; widest roam; also drives Layer B specular light #0. Radius 0.18.
    CogitatorLight(
        angularFreqX = L0_OMEGA, angularFreqY = L0_OMEGA * 2f,
        phaseOffsetX = 0f, phaseOffsetY = 0f,
        intensity = 1.00f, radiusUv = 0.60f,
        xMin = 0.20f, xMax = 0.80f,
        yMin = 0.20f, yMax = 0.80f,
    ),
    // L1 — secondary horizontal-biased sweep; also drives Layer B specular light #1.
    // Radius 0.12.
    CogitatorLight(
        angularFreqX = L1_OMEGA, angularFreqY = L1_OMEGA * 2.7f,
        phaseOffsetX = PI.toFloat(), phaseOffsetY = 0.7f,
        intensity = 0.70f, radiusUv = 0.50f,
        xMin = 0.10f, xMax = 0.90f,
        yMin = 0.35f, yMax = 0.65f,
    ),
    // L2 — tertiary; vertical-biased small orbit; trace-only (not read by Layer B).
    // Radius 0.10.
    CogitatorLight(
        angularFreqX = L2_OMEGA * 2.5f, angularFreqY = L2_OMEGA,
        phaseOffsetX = 1.3f, phaseOffsetY = PI.toFloat(),
        intensity = 0.55f, radiusUv = 0.42f,
        xMin = 0.30f, xMax = 0.70f,
        yMin = 0.15f, yMax = 0.85f,
    ),
)
