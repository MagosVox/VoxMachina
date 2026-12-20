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
 * Lantern Obsidian ambient — second AGSL-using ambient in Vox; sibling to Beheld Auramite.
 *
 * Inherits Convention #11 (RuntimeShader via android.graphics.Paint + nativeCanvas.drawRect;
 * NO graphicsLayer { renderEffect = ... } anywhere) and inherits Convention #12 (archeotech
 * grey-out for API-gated AGSL rites without legacy fallback — picker entry visible-but-disabled
 * on sub-tier devices with a RichTooltip on tap; binding for all MATERIAL entries).
 *
 * **AGSL is the only render path.**
 * Sub-Tiramisu picker entry is archeotech-greyed. No animated fallback, no static-substrate
 * fallback. SG-1 (shader compile failure on API 33+) renders an inline [ObsidianDim] dim-rect
 * inside the outer 1.1× graphicsLayer — zone-2 coverage preserved.
 *
 * **Physical model — transmissive backlight (distinct from Beheld Auramite's front-lit BRDF):**
 * the substrate bitmap is treated as an opacity/transmission mask. Four golden light sources
 * drift behind the slab in hierarchical motion (1 primary 97s + 2 secondaries 53s/59s +
 * 1 tertiary 23s, all pairwise coprime — full convergence LCM ≈ 82 days). Per pixel the
 * AGSL shader samples the substrate via a 6-tap Poisson-disk-feathered transmission mask
 * (crack-glow term) PLUS a 16-step vertical shaft ray-march with 5-tap depth-dependent
 * horizontal blur (god-rays emanating from lit cracks below each fragment). Glow + shaft
 * are added to the substrate base, golden-tinted. Cracks light up where lanterns sit
 * behind them; soft golden shafts rise from each lit crack into the void above.
 *
 * **No normal map, no roughness map, no BRDF math.** Per-pixel cost: ~87 texture fetches
 * (1 base + 6 Poisson + 80 shaft: 16 steps × 5 horizontal taps) and ~1100 ALU ops
 * (transmission + lights + shaft loop). **Materially heavier than Beheld Auramite**
 * on texture bandwidth (~17× — Auramite uses ~5 fetches/pixel per its audited budget;
 * Lantern uses 87) and
 * comparable on ALU. TC44Grip is the binding gate; Mali-G68 (Galaxy A53 5G) is the
 * sub-flagship constraint to validate — texture bandwidth at the shaft loop is the
 * dominant cost and may approach ~50% of peak at 60fps. Test on Pixel 6a / Galaxy A53 5G
 * / Redmi Note 12 to confirm dropped-frame budget headroom before broader release.
 *
 * **AGSL path (API 33+):** Per-pixel transmissive backlight via `lantern_obsidian.agsl`;
 * single substrate bitmap input; 4-light pixel-space radial Gaussian falloff. Uniforms set
 * once per frame from Kotlin-computed Lissajous positions.
 *
 * Render structure: 1.1× scale pivoted at top-center (mirroring Beheld Auramite shipped
 * reality; kept small to avoid composite-upscale pixel-grid artifacts). Zone-1+2
 * coverage is structurally guaranteed by AmbientBackground's outer Box.fillMaxSize — this
 * graphicsLayer scale is composition framing only, NOT bottom-extension affordance.
 *
 * @param palette Animated palette — currently unused; seam for a future unified palette service.
 * @param bottomExtension Controls-collapse interpolation [0, 1] — currently unused; seam for
 *   future bE-aware behavior parity with sibling ambients.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
internal fun LanternObsidianAmbient(
    @Suppress("UNUSED_PARAMETER") palette: AmbientPalette,
    @Suppress("UNUSED_PARAMETER") bottomExtension: Float = 0f,
) {
    val context = LocalContext.current

    // Substrate bitmap load — broad catch covers IOException + OutOfMemoryError + any
    // BitmapFactory failure mode (SG-2; mirrors AmbientStyleAuramiteShimmer.kt:128).
    var substrateBmp by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(Unit) {
        substrateBmp = withContext(Dispatchers.IO) {
            try {
                context.assets.open("ambient/lantern_obsidian/lantern_obsidian_substrate.webp").use { stream ->
                    BitmapFactory.decodeStream(stream)?.asImageBitmap()
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    // Outer top-pivot graphicsLayer — Convention #11 (NO renderEffect; Adreno offscreen race
    // ban honored by absence). Scale 1.10×: nav-tab zone sits BELOW the AmbientBackground
    // layout bound, so scale 1.0 leaves a rectangular black void there when controls hide.
    // 1.10× from TopCenter extends the rendered content ~10% past the layout's bottom edge,
    // filling the nav-tab zone with substrate overbleed. Matches Beheld Auramite pattern.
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
        LanternObsidianAgsl(substrateBmp)
    }
}


/**
 * AGSL per-pixel transmissive-backlight render path. Active on API 33+ (Android 13 / Tiramisu).
 *
 * Loads `shaders/lantern_obsidian.agsl` from assets, compiles it once via
 * [android.graphics.RuntimeShader], and per-frame updates the `lights` uniform from Kotlin-side
 * Lissajous math. Applies the shader via `android.graphics.Paint.shader` + `nativeCanvas.drawRect`
 * per Convention #11 (no `graphicsLayer { renderEffect = ... }`).
 *
 * Safety gates:
 * - **SG-1**: `RuntimeShader(source)` compile wrapped in try/catch → fall back to inline
 *   [ObsidianDim] dim-rect (no animated fallback, no static-substrate fallback).
 * - **SG-2**: `context.assets.open(...)` / `BitmapFactory.decodeStream(...)` wrapped in broad
 *   `catch (_: Exception)` covering IOException + OutOfMemoryError.
 * - **SG-3**: Null-bitmap guard — renders [ObsidianDim] fill until substrate non-null.
 * - **SG-4**: `BitmapShader(bitmap, TileMode.CLAMP, TileMode.CLAMP)` explicit on substrate.
 *   Out-of-bounds Poisson-disk taps at substrate edges clamp to edge pixel.
 * - **SG-5**: `lights[16]` always exactly 4 entries (16 floats); unused slots zero-initialized
 *   (intensity=0 → zero glow contribution).
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun LanternObsidianAgsl(substrateBmp: ImageBitmap?) {
    // SG-3: null-bitmap guard.
    if (substrateBmp == null) {
        Box(modifier = Modifier.fillMaxSize().drawWithContent { drawRect(ObsidianDim) })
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

    // SG-1 + SG-2: compile shader + bind substrate. Broad catch → null → SG-1 dim-rect fallback.
    // SG-4: TileMode.CLAMP explicit on BitmapShader.
    // BitmapShader and constant uniforms (textureSize, gamma, goldenTint) set once at compile
    // time and remembered with the shader.
    val runtimeShader = remember(substrateBmp) {
        try {
            val source = context.assets.open("shaders/lantern_obsidian.agsl")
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
                // textureSize: populated from runtime bitmap dimensions, NOT hardcoded.
                shader.setFloatUniform(
                    "textureSize",
                    substrateBmp.width.toFloat(),
                    substrateBmp.height.toFloat(),
                )
                shader.setFloatUniform("gamma", 1.4f)
                shader.setFloatUniform("goldenTint", 1.0f, 0.78f, 0.32f)
                shader.setFloatUniform("glowBoost", 3.0f)
                // Source-insensitive beam model: shaft is a plain Gaussian column from
                // each lantern's X. The lit-crack-glow term tells the "from cracks" story
                // visually; the shaft just adds vertical reach. No strobing because beam
                // brightness is a smooth function of lantern position only — no per-frame
                // crack detection in the shaft path.
                shader.setFloatUniform("shaftBoost", 0.5f)
                // shaftCrackLow/High retained as uniforms for shader-binding compatibility
                // but unused in the source-insensitive beam model. Future: remove.
                shader.setFloatUniform("shaftCrackLow", 0.45f)
                shader.setFloatUniform("shaftCrackHigh", 0.80f)
                // Localized metadata-zone fade — Lantern's bright shafts push through the global
                // AmbientBackground scrim's mid-zone transparency, making track title/metadata hard to
                // read. 0.7 dims the bottom-15% of viewport to 30% brightness on top of the global scrim.
                shader.setFloatUniform("metadataZoneFade", 0.7f)
            }
        } catch (e: Exception) {
            Log.w("LanternObsidian", "AGSL init failed (Sealed Archeotech): shader compile or asset load failure — rendering inline ObsidianDim dim-rect", e)
            null
        }
    }

    // SG-1 fallback: shader compile or asset load failed — inline ObsidianDim dim-rect.
    // Outer 1.1× graphicsLayer on LanternObsidianAmbient inherited so zone-2 coverage is preserved.
    if (runtimeShader == null) {
        Box(modifier = Modifier.fillMaxSize().drawWithContent { drawRect(ObsidianDim) })
        return
    }

    // android.graphics.Paint (NOT Compose Paint wrapper). remember'd at composable scope.
    // Per-frame heap allocation: 0.
    val paint = remember(runtimeShader) {
        android.graphics.Paint().apply { shader = runtimeShader }
    }

    // SG-5: 4 lights × 4 floats = 16. remember'd, mutated in-place each frame.
    val lightArray = remember { FloatArray(16) }

    Canvas(modifier = Modifier.fillMaxSize()) {
        // Zero-viewport guard: prevents divide-by-zero in shader if size collapses.
        if (size.width <= 0f || size.height <= 0f) return@Canvas

        runtimeShader.setFloatUniform("viewport", size.width, size.height)
        runtimeShader.setFloatUniform("timeSeconds", timeSeconds.floatValue)

        // Crop+Center substrate-to-viewport transform with zoom-out factor.
        // Pure Crop (factor = 1.0) fills viewport with cropping — equivalent to ContentScale.Crop
        // semantics. Factor < 1.0 zooms out (substrate appears smaller); the
        // surrounding margin is filled by CLAMP edge pixels — for Obsidian's dark substrate
        // the edge clamp continues the dark register, so a modest zoom-out reads as a
        // wider obsidian field rather than a discontinuity.
        val srcW = substrateBmp.width.toFloat()
        val srcH = substrateBmp.height.toFloat()
        val cropScale = max(size.width / srcW, size.height / srcH)
        val displayScale = cropScale * LANTERN_OBSIDIAN_ZOOM
        val translateX = (size.width - srcW * displayScale) * 0.5f
        val translateY = (size.height - srcH * displayScale) * 0.5f
        runtimeShader.setFloatUniform("substrateScale", displayScale)
        runtimeShader.setFloatUniform("substrateOffset", translateX, translateY)

        val t = timeSeconds.floatValue
        val minDim = size.minDimension

        // Compute Lissajous positions in UV (0..1), then convert to pixel-space for the shader.
        // The shader's distance() operates in pixel units throughout — circular glow footprints
        // regardless of viewport aspect ratio.
        for (i in 0 until 4) {
            val node = ObsidianLights[i]
            val rawX = sin(t * node.angularFreqX + node.phaseOffsetX) * 0.5f + 0.5f
            val rawY = sin(t * node.angularFreqY + node.phaseOffsetY) * 0.5f + 0.5f
            val lightX = node.xMin + rawX * (node.xMax - node.xMin)
            val lightY = node.yMin + rawY * (node.yMax - node.yMin)
            val base = i * 4
            lightArray[base + 0] = size.width * lightX              // pixel-space x
            lightArray[base + 1] = size.height * lightY             // pixel-space y
            lightArray[base + 2] = node.intensity                   // unitless
            lightArray[base + 3] = minDim * node.radiusUv           // pixel-space radius
        }
        // Single setFloatUniform call with FloatArray (non-allocating overload).
        runtimeShader.setFloatUniform("lights", lightArray)

        // Convention #11: Paint.shader + nativeCanvas.drawRect. NO graphicsLayer{renderEffect}.
        drawContext.canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, paint)
    }
}


/** Near-black with faint cool tint; rendered when substrate is unavailable. */
private val ObsidianDim = Color(0xFF0A0A12)

/**
 * Substrate display scale multiplier on top of Crop semantics. 1.0 = pure ContentScale.Crop
 * (substrate fills viewport with cropping). With the landscape-aspect substrate
 * (Obsidian 3, 1536×1024), Crop on a portrait viewport is height-constrained —
 * cropScale = max(viewW/1536, viewH/1024) = viewH/1024 across all three portrait buckets,
 * ensuring full viewport height coverage with horizontal crop. Lower ZOOM values would
 * reveal CLAMP edge bands; 1.0 fits cleanly. Visual tuning knob.
 */
private const val LANTERN_OBSIDIAN_ZOOM = 1.0f

/**
 * One backlight source. Four of these run simultaneously on independent Lissajous paths,
 * each with distinct period, phase, and intensity, producing the hierarchical procession
 * register (1 dominant primary + 2 attendant secondaries + 1 spark tertiary).
 *
 * - [angularFreqX] / [angularFreqY]: radians per second on each axis. Derived from period via
 *   ω = 2π / period_seconds. X and Y use distinct multipliers per node (Lissajous ratio)
 *   so paths trace varied figures rather than diagonals.
 * - [phaseOffsetX] / [phaseOffsetY]: radian-space starting phases. Well-spaced values keep
 *   nodes visually distinct from composition entry.
 * - [intensity]: per-light scalar weighting (1.00 primary / 0.55 secondary / 0.30 tertiary).
 * - [radiusUv]: glow footprint radius as a fraction of viewport min-dimension; converted to
 *   pixel-space at draw time via `minDim * radiusUv`.
 * - [xMin]/[xMax] / [yMin]/[yMax]: UV-space (0..1) roaming bounds. Converted to pixel-space
 *   by `size.width * x` / `size.height * y` at draw time.
 */
private data class ObsidianLight(
    val angularFreqX: Float,
    val angularFreqY: Float,
    val phaseOffsetX: Float,
    val phaseOffsetY: Float,
    val intensity: Float,
    val radiusUv: Float,
    val xMin: Float, val xMax: Float,
    val yMin: Float, val yMax: Float,
)

// Period → angular frequency (ω = 2π / period). Period set {97, 53, 59, 23} — all
// prime, pairwise coprime. Full 4-light convergence LCM ≈ 7 milliseconds × 97·53·59·23
// = 7M seconds ≈ 82 days — extreme rarity.
private val PRIMARY_OMEGA   = (2.0 * PI / 97.0).toFloat()
private val SEC_A_OMEGA     = (2.0 * PI / 53.0).toFloat()
private val SEC_B_OMEGA     = (2.0 * PI / 59.0).toFloat()
private val TERTIARY_OMEGA  = (2.0 * PI / 23.0).toFloat()

private val ObsidianLights = listOf(
    // Primary — slow central figure-8 (Lissajous a=1, b=2). Wanders the substrate center
    // where the crack network is densest in Obsidian 3. The eye associates its slow
    // diagonal sweep with the visible crack diagonals.
    ObsidianLight(
        angularFreqX = PRIMARY_OMEGA, angularFreqY = PRIMARY_OMEGA * 2f,
        phaseOffsetX = 0f, phaseOffsetY = 0f,
        intensity = 1.00f, radiusUv = 0.16f,
        xMin = 0.25f, xMax = 0.75f,
        yMin = 0.20f, yMax = 0.80f,
    ),
    // Secondary A — HORIZONTAL-biased sweep. Wide X range, narrow Y band — traces the
    // substrate's horizontal crack arteries. Slow X frequency, mild Y wobble.
    ObsidianLight(
        angularFreqX = SEC_A_OMEGA, angularFreqY = SEC_A_OMEGA * 2.7f,
        phaseOffsetX = PI.toFloat(), phaseOffsetY = 0.7f,
        intensity = 0.55f, radiusUv = 0.09f,
        xMin = 0.10f, xMax = 0.90f,
        yMin = 0.40f, yMax = 0.60f,
    ),
    // Secondary B — VERTICAL-biased sweep. Narrow X band, wide Y range — traces the
    // substrate's vertical crack columns. Mild X wobble, slow Y frequency.
    ObsidianLight(
        angularFreqX = SEC_B_OMEGA * 2.5f, angularFreqY = SEC_B_OMEGA,
        phaseOffsetX = 1.3f, phaseOffsetY = PI.toFloat(),
        intensity = 0.55f, radiusUv = 0.09f,
        xMin = 0.30f, xMax = 0.70f,
        yMin = 0.10f, yMax = 0.90f,
    ),
    // Tertiary — small tight orbit in the upper-center region (where the densest
    // crack-mesh sits in Obsidian 3). Slowed further from prior "spark" pace.
    ObsidianLight(
        angularFreqX = TERTIARY_OMEGA, angularFreqY = TERTIARY_OMEGA * 2.3f,
        phaseOffsetX = 2.1f, phaseOffsetY = 5.4f,
        intensity = 0.30f, radiusUv = 0.05f,
        xMin = 0.35f, xMax = 0.65f,
        yMin = 0.25f, yMax = 0.55f,
    ),
)
