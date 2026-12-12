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
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Size
import coil3.toBitmap
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * The Luminous EFFECT STACK, the Compose part (Geometric Canon Amendment VIII). Shared: the Emblem and the Filament and Cog both use it.
 *
 *  - The thread's two colours from the cover: [LuminousThreadPaletteEffect].
 *  - The lit background: [LuminousLitBackground], one plain draw of the cover
 *    cut by the worker's light field in the paint's shader. Over any of the immersive backdrops (Blur, Dual Parallax,
 *    Prismatic, Chromatic Drift, Bokeh) alike: it reads only the cover's URI, never the style.
 *  - The blooms are the worker's blurred fields at the radii below, drawn as tinted quads ([LuminousBloomLayers]).
 *
 * Binding cautions: no animated blur radius, no per-frame `renderEffect` and no runtime shader
 * effect (Convention #11): the blurs run on the worker with the stack kernel, on every API level.
 */

/** The three fixed bloom radii, dp (the mock's three bloom widths, 4, 10 and 24 px of downsample, as blur sigmas): the sigmas of the worker's fields. */
internal val LUMINOUS_BLOOM_RADIUS_DP = floatArrayOf(2f, 5f, 12f)

/** The lit cover's own blur, dp (the mock's 56 px lit blur, at the screen's density). */
private const val LIT_COVER_BLUR_DP = 28f

/** The veil that darkens the ambient background so the light has something to reveal (the mock's 0.30 brightness base). */
private const val LUMINOUS_VEIL_ALPHA = 0.55f

/** The lit copy shows through the mask at 0.95 (the mock). */
private const val LIT_ALPHA = 0.95f

/** The mask's blur, as a fraction of the screen's short side (the mock: 3.5%), fixed for a given screen. */
private const val MASK_BLUR_FRACTION = 0.035f

/** A track change crossfades the lit copy slowly, never a cut (the mock: 1.4 s). */
private const val LIT_CROSSFADE_MS = 1400

/**
 * Takes the thread's two colours from the cover's hue histogram (once per cover) and hands them to [light], which
 * drifts toward them over about a second. The colours are those of [rememberCoverThreadColours].
 */
@Composable
internal fun LuminousThreadPaletteEffect(artworkUri: String?, fallbackArtist: String, light: LuminousLight) {
    val colours = rememberCoverThreadColours(artworkUri, fallbackArtist)
    SideEffect { light.colours.setTargets(colours) }
}

/**
 * The cover's thread colours as six bytes (the low colour's r, g, b, then the high colour's), from the cover's hue
 * histogram (once per cover). A cover with no vivid hue, or no cover, falls back to the Ambient palette's own vibrant
 * accent ([rememberAmbientPalette], reused), lifted in lightness so the thread glows on the dark ground.
 *
 * The load is the SAME 64 x 64 software request the Ambient palette makes, so Coil serves it from its cache.
 */
@Composable
internal fun rememberCoverThreadColours(artworkUri: String?, fallbackArtist: String): IntArray {
    val context = LocalContext.current
    val ambient = rememberAmbientPalette(artworkUri, fallbackArtist)
    var histogram by remember(artworkUri) { mutableStateOf<IntArray?>(null) }
    LaunchedEffect(artworkUri) {
        if (artworkUri == null) {
            histogram = null
            return@LaunchedEffect
        }
        histogram = withContext(Dispatchers.IO) {
            try {
                val loader = SingletonImageLoader.get(context)
                val request = ImageRequest.Builder(context)
                    .data(artworkUri)
                    .size(Size(64, 64))
                    .allowHardware(false)   // pixels must be readable
                    .build()
                val bitmap = (loader.execute(request) as? SuccessResult)?.image?.toBitmap()
                if (bitmap == null) {
                    null
                } else {
                    val w = bitmap.width
                    val h = bitmap.height
                    val pixels = IntArray(w * h)
                    bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                    LuminousPalette.fromPixels(pixels)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }
    val accent = ambient.accent
    val measured = histogram
    return remember(measured, accent) { measured ?: liftAccent(accent) }
}

/** The Ambient accent as a thread colour: its hue and a vivid saturation at the thread's lightness, over the default pale. */
private fun liftAccent(accent: Color): IntArray {
    val hsl = DoubleArray(3)
    LuminousPalette.rgbToHsl((accent.red * 255f).roundToInt(), (accent.green * 255f).roundToInt(), (accent.blue * 255f).roundToInt(), hsl)
    val lo = LuminousPalette.hslToRgb(hsl[0], hsl[1].coerceIn(0.4, 0.85), 0.62)
    return intArrayOf(lo[0], lo[1], lo[2], 226, 234, 246)
}

/**
 * One lit cover as a shader: the pre-blurred picture as a bitmap shader (clamped, stretched over the box as the old
 * `FillBounds` quad was), composed with the light field by `DST_IN`. The bitmap shader is rebuilt when the box changes; the
 * composed shader for each new field (the worker's, about one a tick), not per draw.
 */
private class LitCover(val bitmap: Bitmap) {
    private var shader: BitmapShader? = null
    private var composed: ComposeShader? = null
    private var shaderW = 0f
    private var shaderH = 0f
    private var composedOf: Shader? = null

    fun composedWith(field: Shader, w: Float, h: Float): ComposeShader {
        if (shader == null || w != shaderW || h != shaderH) {
            shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(Matrix().apply { setScale(w / bitmap.width, h / bitmap.height) })
            }
            shaderW = w
            shaderH = h
            composed = null
        }
        val have = composed
        if (have != null && composedOf === field) return have
        return ComposeShader(checkNotNull(shader), field, BlendMode.DST_IN).also {
            composed = it
            composedOf = field
        }
    }
}

/**
 * The lit background's covers and their crossfade state. The current cover and, while a new one fades in, the previous;
 * [draw] lays each as ONE plain `drawRect` whose paint shader is the cover cut by the light field (a new field shader per
 * new field, about one a tick, shared by the covers).
 */
private class LitCovers {
    var current by mutableStateOf<LitCover?>(null)
    var previous by mutableStateOf<LitCover?>(null)

    /** The worker builds a mask only while a cover is shown (its sigma is the [box]'s short side's fraction); 0 with none. */
    fun sigmaFor(box: IntSize): Float =
        if (current != null || previous != null) min(box.width, box.height) * MASK_BLUR_FRACTION else 0f

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var fieldShader: BitmapShader? = null
    private var fieldOf: Sprite? = null
    private var fieldDx = 0f
    private var fieldDy = 0f

    private fun fieldShader(field: Sprite, dx: Float, dy: Float): BitmapShader {
        val have = fieldShader
        if (have != null && fieldOf === field && fieldDx == dx && fieldDy == dy) return have
        fieldOf = field
        fieldDx = dx
        fieldDy = dy
        return BitmapShader(field.bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(
                Matrix().apply {
                    setScale(field.reduction.toFloat(), field.reduction.toFloat())
                    postTranslate(dx + field.left, dy + field.top)
                },
            )
        }.also { fieldShader = it }
    }

    /** @param alpha the cover group's alpha (the stage's arrival and the lit copy's 0.95); [fade] 0 to 1 is the new cover's share. */
    fun draw(canvas: Canvas, light: LuminousLight, alpha: Float, fade: Float, w: Float, h: Float) {
        val field = light.maskField?.invoke()
        if (field == null || field.bitmap.isRecycled) return
        val shader = fieldShader(field, light.stageRootX - light.litRootX, light.stageRootY - light.litRootY)
        val old = previous
        drawCover(canvas, old, shader, if (old != null) alpha * (1f - fade) else 0f, w, h)
        drawCover(canvas, current, shader, if (old != null) alpha * fade else alpha, w, h)
    }

    private fun drawCover(canvas: Canvas, cover: LitCover?, field: Shader, alpha: Float, w: Float, h: Float) {
        if (cover == null || alpha <= 0.002f) return
        paint.shader = cover.composedWith(field, w, h)
        paint.alpha = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        canvas.drawRect(0f, 0f, w, h, paint)
    }
}

/**
 * The lit background (Geometric Canon Amendment VIII): a veil darkens the ambient background behind, then the
 * cover, blurred and a little brighter, shows only where the music's light falls and stays dark elsewhere. The light is
 * the worker's mask FIELD (the thread's strands and trails, blurred once a tick off the main thread); the cover is cut by
 * it in the paint's shader (`DST_IN`), so the whole picture is one plain draw: no offscreen layer, no live blur. A new cover
 * arrives over the old in a slow crossfade (never a cut). With no cover nothing is lit
 * and the worker builds no mask.
 *
 * **The veil's reach.** In the collapsed reveal zone the ambient background paints below the screen's box, over the
 * vacated bottom bar, up to its own fence ([AMBIENT_BOTTOM_REACH] times the box's height); without a matching veil
 * that zone showed the ambient undimmed, past a visible rectangle's edge. The veil is therefore a plain draw of that
 * reach (no layer, so nothing bounds it to the box and nothing can clip it during the 300 ms fade), its alpha read in
 * the draw phase from [progress].
 *
 * **The scrim.** The ambient's readability scrim is folded into the same draw: the ambient draws none while this is
 * composed, so the scrim and the veil are one node. It does not fade with [progress] (the ambient's own never did).
 *
 * The cover is blurred at decode on every API level by [GaussianBlurTransformation]; the mask's blur sigma is a fraction
 * of the box's short side.
 *
 * @param light the shared light; the cover is cut by its mask field.
 * @param artworkUri the displayed track's cover, or null (the veil only).
 * @param progress the stage's arrival 0..1 (the 300 ms fade), read in the draw phase.
 * @param scrimExtension the ambient's bottom extension (0 at rest, 1 with the controls collapsed), as its own scrim takes it.
 * @param scrimFloor the alpha of the scrim's last stop, the same floor the ambient's own scrim takes for its style and
 *   extension (`ambientScrimFloor`), so a filmed style keeps its black bottom through the fade.
 * @param scrimInsetPx how far the ambient's box stops short of the bottom of this one (its own bottom padding), px.
 */
@Composable
internal fun LuminousLitBackground(
    light: LuminousLight,
    artworkUri: String?,
    progress: () -> Float,
    scrimExtension: Float,
    scrimFloor: Float,
    scrimInsetPx: Int,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val context = LocalContext.current
    val litBlurPx = remember(density) { with(density) { LIT_COVER_BLUR_DP.dp.toPx() } }
    val covers = remember { LitCovers() }
    val fade = remember { Animatable(1f) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    Box(modifier = modifier.fillMaxSize()) {
        // The scrim and the veil: one plain draw down to the ambient's own reach, the veil's alpha following the stage's arrival.
        Box(
            Modifier
                .fillMaxSize()
                .drawBehind {
                    val scrimH = (size.height - scrimInsetPx).coerceAtLeast(1f)
                    drawRect(
                        brush = Brush.verticalGradient(
                            colorStops = arrayOf(
                                0.0f to Color.Transparent,
                                0.3f to Color.Transparent,
                                0.6f to MatteBlack.copy(alpha = lerp(0.55f, 0.20f, scrimExtension)),
                                0.82f to MatteBlack.copy(alpha = lerp(0.88f, 0.10f, scrimExtension)),
                                1.0f to MatteBlack.copy(alpha = scrimFloor),
                            ),
                            startY = 0f,
                            endY = scrimH,
                        ),
                        size = androidx.compose.ui.geometry.Size(size.width, scrimH),
                    )
                    drawRect(
                        color = Color.Black.copy(alpha = LUMINOUS_VEIL_ALPHA * progress()),
                        size = androidx.compose.ui.geometry.Size(size.width, size.height * AMBIENT_BOTTOM_REACH),
                    )
                },
        )
        // Its own graphics layer (no alpha, no offscreen), so the per-frame tick read re-records this layer only; the veil stays layerless.
        ComposeCanvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer()
                .onSizeChanged { boxSize = it }
                .onGloballyPositioned {
                    val p = it.positionInRoot()
                    light.litRootX = p.x
                    light.litRootY = p.y
                },
        ) {
            light.tick.intValue   // observe: redraw on each frame tick, never recompose
            drawIntoCanvas { c ->
                covers.draw(c.nativeCanvas, light, progress() * LIT_ALPHA, fade.value, size.width, size.height)
            }
        }
    }
    // The cover: decoded blurred at the box's size (the colour matrix first) and shown by crossfade; the old one fades out.
    LaunchedEffect(artworkUri, boxSize, litBlurPx) {
        if (boxSize.width <= 0 || boxSize.height <= 0) return@LaunchedEffect
        val next = if (artworkUri == null) {
            null
        } else {
            // The shared funnel, at a quarter-size decode and a quarter sigma; the Gaussian runs on every API level here.
            val request = ambientBlurRequest(
                context, artworkUri, litBlurPx, LIT_COVER_COLOUR, 0f, boxSize.width / 2, boxSize.height / 2, gaussianBelowS = true,
            )
            ((SingletonImageLoader.get(context).execute(request) as? SuccessResult)?.image?.toBitmap())?.let { LitCover(it) }
        }
        if (next?.bitmap === covers.current?.bitmap) {
            light.maskSigmaPx = covers.sigmaFor(boxSize)   // the box may have changed under the same cover
            return@LaunchedEffect
        }
        covers.previous = covers.current
        covers.current = next
        // The mask's sigma is written HERE, where the cover lands (and again where the old one leaves), not in a
        // SideEffect that nothing re-runs when the cover arrives: the first entry of a stay always lights.
        light.maskSigmaPx = covers.sigmaFor(boxSize)
        if (covers.previous == null) {
            fade.snapTo(1f)
        } else {
            fade.snapTo(0f)
            fade.animateTo(1f, tween(LIT_CROSSFADE_MS))
            covers.previous = null
            light.maskSigmaPx = covers.sigmaFor(boxSize)
        }
    }
    DisposableEffect(light) { onDispose { light.maskSigmaPx = 0f } }
}

/** The cover's colour matrix: saturation 1.35 then the 1.05 brightness scale (the mock's). */
private val LIT_COVER_COLOUR: FloatArray = ColorMatrix().apply {
    setToSaturation(1.35f)
    timesAssign(ColorMatrix().apply { setToScale(1.05f, 1.05f, 1.05f, 1f) })
}.values
