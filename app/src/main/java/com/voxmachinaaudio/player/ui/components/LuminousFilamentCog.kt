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
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import kotlinx.coroutines.ensureActive
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/*
 * The Filament and Cog (ported from the mock's `EMBLEM = false` page, every path it takes): the second renderer on the
 * Luminous stack, not a second stack. It reuses the reader and history, [LuminousLight] (ballistics, exposure, strands,
 * palette, full scale, the surge, the gestures), the three bloom layers, the lit background with its `DstIn` mask, the
 * hush and the grain. What is its own:
 *
 *  - [FilamentGeometry]: the thread runs free, edge to edge across the whole stage, centred on the cog's bore, its
 *    trails receding up into the bore; the exposure is metered over the whole stage.
 *  - [CogMetalRenderer] / [CogMetal]: the Now Playing cog's twelve teeth given real form, far out of focus and
 *    backlit, prerendered ONCE per size, off the main thread, at one FIXED blur (silhouette and rim layers).
 *  - [FarCogs]: four huge, blurred, dark silhouettes behind the focal plane, each crossing a frame edge so its partner
 *    lies beyond the frame; prerendered with the cog, drawn first, turning at `RATE_COG * FAR_DEPTH * rNear / r`.
 *  - [CogSparkThrower]: embers thrown off the teeth where the cog crosses the stage's edge, living 0.9 to 1.95 s.
 *  - [FilamentCogPainter]: the cog turned and its rim tinted to the thread's colour per frame, the sparks as soft
 *    discs, the thread's sides fading out. No bitmap is rendered, and no blur is set, in a frame.
 *  - [FilamentCogLayers]: the layer order.
 */

/**
 * The Filament and Cog's geometry, in the stage's pixels. The thread runs edge to edge through the cog's bore: full
 * height across the width, easing to the axis over the last 7% at each side so the thread emerges from the dark; 0.3 H
 * keeps full scale inside the bore even at the sides. The cog is centred on the stage; its tip radius sits between half
 * the short side and half the long side, so it crosses the long axis's ends as two shallow arcs, its teeth cropped by
 * the stage's edge.
 */
internal class FilamentGeometry : StageGeometry {
    var width = 0f
        private set
    var height = 0f
        private set
    override var density = 1f
        private set

    /** The stage's long side, the cog's unit (the mock's `long`). */
    val long: Float get() = max(width, height)

    val cx: Float get() = width / 2f
    val cy: Float get() = height / 2f

    /** The cog's tip, root and bore radii (the mock: 0.49 long, 0.86 of the tip, 0.9 of the root). */
    val rTip: Float get() = long * FarCogs.NEAR_TIP
    val rRoot: Float get() = rTip * 0.86f
    val rBore: Float get() = rRoot * 0.9f

    /** Far cog [i]'s centre, derived from the live width and height every call (nothing latched). */
    fun farX(i: Int): Float = width * FarCogs.CX[i]
    fun farY(i: Int): Float = height * FarCogs.CY[i]

    /**
     * @return true when the cog METAL's inputs changed (its [long] side, the density, or the very first layout), so it
     *   must be prerendered again. The width and height fields still update on every call.
     */
    fun layout(w: Float, h: Float, density: Float): Boolean {
        val changed = width <= 0f || max(w, h) != long || density != this.density
        width = w
        height = h
        this.density = density
        return changed
    }

    /** The thread's light fades out over [FilamentCogPainter.EDGE_FADE] of the width at each side, baked into its sprites and fields. */
    override val edgeFadePx: Float get() = width * FilamentCogPainter.EDGE_FADE
    override val stageWidthPx: Float get() = width

    override fun x(u: Float): Float = width * (-0.01f + 1.02f * u)
    override fun centreY(u: Float): Float = cy
    override fun half(u: Float): Float {
        val e = min(1f, min(u, 1f - u) / 0.07f)
        return height * 0.3f * e * e * (3f - 2f * e)
    }
    override fun ribbonFloor(h: Float): Float = 0.4f * density * (h / max(1f, height * 0.3f))

    /** The free thread's ribbon half-height is capped at 0.15 of the stage height. */
    override fun ribbonCap(h: Float): Float = 0.15f * height

    /** The exposure is metered over the whole stage. */
    override val boreArea: Float get() = width * height

    /** The past recedes up into the cog's bore (the mock's `(W * 0.5, H * 0.29)`). */
    override val vanishX: Float get() = width * 0.5f
    override val vanishY: Float get() = height * 0.29f
}

/**
 * The far cogs behind The Great Wheel: blurry cogs in the background that give the foreground cog some friends, inside
 * some grand mechanism, not coupled to it (too huge to see the next cog one is
 * connected to). A hand-laid table, one row per cog, all radii in the stage's LONG units (as the near cog's [rTip] is) and
 * the centres as fractions of the live width and height. Each cog is large and crosses or touches a frame edge, so its
 * partner would lie beyond the frame; none sits near the thread's centre (the nearest body ends about 0.08 long from it
 * in a portrait stage, more in landscape). Dark cool silhouettes, never lit metal: fainter and blurrier the smaller they
 * are, which reads as farther.
 *
 * Order: the great wheel low-left (its arc rises from the bottom edge), one off the right edge, the top-left corner, the
 * top-right corner.
 */
internal object FarCogs {
    const val COUNT = 4

    /** The near cog's tip radius in long units (the rate's reference: `rate = RATE_COG * FAR_DEPTH * rNear / r`). */
    const val NEAR_TIP = 0.49f

    /** Centres as fractions of the width and the height (outside 0..1 where the cog's centre lies beyond the frame). */
    val CX = floatArrayOf(0.05f, 1.15f, -0.05f, 1.00f)
    val CY = floatArrayOf(0.98f, 0.40f, 0.03f, -0.02f)

    /** Tip radii in long units. */
    val RADIUS = floatArrayOf(0.36f, 0.24f, 0.30f, 0.17f)

    /** Teeth: finer than the near cog's twelve (a tooth pitch of 0.07 to 0.10 long against its 0.26). */
    val TEETH = intArrayOf(22, 17, 20, 16)

    /** Defocus sigma in long units (the near cog's is 0.011): deeper is blurrier. */
    val SIGMA = floatArrayOf(0.016f, 0.024f, 0.020f, 0.030f)

    /** Silhouette alpha: deeper is fainter. */
    val ALPHA = floatArrayOf(0.55f, 0.42f, 0.48f, 0.36f)

    /** Turning sense, varied so they do not all turn one way. */
    val SENSE = floatArrayOf(-1f, 1f, 1f, -1f)

    /** The root and the bore, as fractions of the tip and of the root (a small hub hole: the body is a dark disc). */
    const val ROOT = 0.86f
    const val BORE = 0.4f

    /** Stage pixels to a stored pixel: the blur is deep, so 1/8 keeps every feature it leaves. */
    const val REDUCTION = 8

    /** Slate blue-black (RGB), opaque; the alpha is per cog. */
    const val COLOUR = 0xFF0E1420.toInt()

    /** How much slower than a near cog of the same size a far cog turns: they are huge and distant, and great wheels crawl. */
    const val FAR_DEPTH = 0.25f

    /** Ring [i]'s cruise rate in degrees per second: `RATE_COG * FAR_DEPTH * rNear / r`, signed (every one under RATE_COG). */
    fun rate(i: Int): Float = SENSE[i] * LuminousLight.RATE_COG * FAR_DEPTH * NEAR_TIP / RADIUS[i]

    /** Every ring's cruise rate for the cog's [TurningKinematics]: ring 0 the near cog, then the far cogs. */
    fun ringRates(): FloatArray = FloatArray(COUNT + 1) { i -> if (i == 0) LuminousLight.RATE_COG else rate(i - 1) }

    /** The seek nudge's weight per ring (ring 0 is 1): a far cog's turn is its rate's multiple of the near cog's. */
    fun nudgeWeights(): FloatArray = FloatArray(COUNT + 1) { i -> if (i == 0) 1f else abs(rate(i - 1)) / LuminousLight.RATE_COG }
}

/**
 * The prerendered near cog: its silhouette (near black, the gear's face in shadow, with a faint warm bounce near the
 * bore) and its rim light (the edges that face the light, as an alpha mask the thread's colour tints), both blurred at
 * one fixed radius, stored at 1/[K] resolution and drawn scaled up.
 */
internal class CogMetal(
    /** The stage's long side this set was rendered for; a frame drawn at another long side scales it. */
    val long: Float,
    /** The side of each layer, in stored pixels. */
    val side: Int,
    val sil: Bitmap,
    /** ALPHA_8: drawn with a paint colour, it IS the tint, so retinting costs a colour write and no bitmap work. */
    val rim: Bitmap,
    /** The far cogs' silhouettes, ALPHA_8, each blurred once at its own sigma and stored at 1/[FarCogs.REDUCTION], square, centred on its cog. */
    val far: Array<Bitmap> = emptyArray(),
) {
    /** True once [recycle] ran: a draw must skip a released set. */
    var released = false
        private set

    fun recycle() {
        released = true
        sil.recycle()
        rim.recycle()
        for (f in far) f.recycle()
    }

    companion object {
        /**
         * The storage reduction. The mock stores at 1/2; the blur is a deep defocus (a sigma of 1.1% of the long side: some 20 to 30 px on a phone),
         * so 1/4 holds every feature the blur leaves and quarters the memory.
         */
        const val K = 4
    }
}

/** Prerenders the cog ([CogMetal]) off the main thread: the mock's `layoutCog`. */
internal object CogMetalRenderer {
    private const val TAU = (2.0 * PI).toFloat()
    private const val TEETH = 12

    private fun argb(a: Float, r: Int, g: Int, b: Int): Int =
        ((a.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 24) or (r shl 16) or (g shl 8) or b

    /**
     * The tooth outline, the Now Playing cog's twelve (or [teeth]) given real form: curved flanks bowed outward like an involute, a
     * rounded tip, filleted roots dipping a touch below the root circle, and the bore cut out (even-odd fill).
     */
    private fun toothPath(c: Float, s: Float, rTip: Float, rRoot: Float, rBore: Float, teeth: Int = TEETH): Path {
        val p = TAU / teeth
        val wr = p * 0.31f
        val wt = p * 0.16f
        val path = Path().apply { fillType = Path.FillType.EVEN_ODD }
        fun px(r: Float, a: Float) = c + cos(a) * r * s
        fun py(r: Float, a: Float) = c + sin(a) * r * s
        val flank = rRoot + (rTip - rRoot) * 0.62f
        for (i in 0 until teeth) {
            val a = i * p
            if (i == 0) path.moveTo(px(rRoot, a - wr), py(rRoot, a - wr))
            // rising flank
            path.quadTo(px(flank, a - wr * 0.86f), py(flank, a - wr * 0.86f), px(rTip * 0.985f, a - wt), py(rTip * 0.985f, a - wt))
            // rounded tip
            path.quadTo(px(rTip * 1.006f, a - wt * 0.4f), py(rTip * 1.006f, a - wt * 0.4f), px(rTip, a), py(rTip, a))
            path.quadTo(px(rTip * 1.006f, a + wt * 0.4f), py(rTip * 1.006f, a + wt * 0.4f), px(rTip * 0.985f, a + wt), py(rTip * 0.985f, a + wt))
            // falling flank
            path.quadTo(px(flank, a + wr * 0.86f), py(flank, a + wr * 0.86f), px(rRoot, a + wr), py(rRoot, a + wr))
            // filleted root
            val mid = a + p / 2f
            path.quadTo(px(rRoot * 0.985f, mid), py(rRoot * 0.985f, mid), px(rRoot, a + p - wr), py(rRoot, a + p - wr))
        }
        path.close()
        path.addCircle(c, c, rBore * s, Path.Direction.CCW)
        return path
    }

    /**
     * A radial gradient from [r0] to [r1] (the canvas gradient's inner and outer radius), whose stops are fractions
     * between them; the colour of the first stop holds inside [r0]. Android's gradient starts at the centre, so the
     * first stop is repeated there.
     */
    private fun ringShader(c: Float, r0: Float, r1: Float, at: FloatArray, colors: IntArray): Shader {
        val f0 = r0 / r1
        val pos = FloatArray(at.size + 1)
        val col = IntArray(at.size + 1)
        pos[0] = 0f
        col[0] = colors[0]
        for (i in at.indices) {
            pos[i + 1] = f0 + (1f - f0) * at[i]
            col[i + 1] = colors[i]
        }
        return RadialGradient(c, c, r1, col, pos, Shader.TileMode.CLAMP)
    }

    /** Blurs our own mutable ARGB_8888 [bitmap] in place with the stack kernel directly, as the Emblem's echoes do (no Coil `Transformation` called as a function). */
    private fun stackBlur(bitmap: Bitmap, radius: Int) {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        StackBlurKernel.blur(pixels, w, h, radius)
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    /** The stack blur's radius for a Gaussian sigma: its triangle kernel has variance r (r + 2) / 6. */
    internal fun stackRadius(sigma: Float): Int = max(1, (sqrt(6f * sigma * sigma + 1f) - 1f).roundToInt())

    /**
     * Far cog [i], a white silhouette drawn at 1/[FarCogs.REDUCTION], blurred ONCE there at its own sigma, then its
     * alpha kept as an ALPHA_8 mask (the rim's way): drawn with a paint colour, it IS the dark cool silhouette. Padded by
     * the tip, three sigma (the kernel's reach) and two pixels, as the Emblem's echoes are.
     */
    private fun paintFar(i: Int, long: Float, ensureActive: () -> Unit): Bitmap {
        val k = FarCogs.REDUCTION
        val s = 1f / k
        val rTip = FarCogs.RADIUS[i] * long
        val rRoot = rTip * FarCogs.ROOT
        val rBore = rRoot * FarCogs.BORE
        val sigma = FarCogs.SIGMA[i] * long
        val half = 1.006f * rTip + 3f * sigma + 2f
        val side = max(2, ceil(2f * half / k).toInt())
        val c = side / 2f
        val argbBitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        try {
            Canvas(argbBitmap).drawPath(
                toothPath(c, s, rTip, rRoot, rBore, FarCogs.TEETH[i]),
                Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() },
            )
            ensureActive()
            stackBlur(argbBitmap, stackRadius(sigma / k))
            return argbBitmap.extractAlpha()
        } finally {
            argbBitmap.recycle()
        }
    }

    /**
     * @param long the stage's long side in px.
     * @param ensureActive called between the phases: a superseded render throws its cancellation there and stops,
     *   releasing what it built.
     */
    suspend fun render(long: Float, ensureActive: () -> Unit = {}): CogMetal {
        val k = CogMetal.K
        val s = 1f / k
        val rTip = long * FarCogs.NEAR_TIP
        val rRoot = rTip * 0.86f
        val rBore = rRoot * 0.9f
        val side = max(2, ceil((rTip * 2f + long * 0.08f) / k).toInt())
        val c = side / 2f
        val radius = stackRadius(long * 0.011f / k)   // deep defocus, in the stored layer's pixels
        var sil: Bitmap? = null
        var rimArgb: Bitmap? = null
        val far = ArrayList<Bitmap>(FarCogs.COUNT)
        try {
            val path = toothPath(c, s, rTip, rRoot, rBore)
            // The silhouette: near black, the gear's face in shadow against the light behind it; a faint warm bounce on
            // the face near the bore keeps it metal, not a hole in the picture.
            val faceBitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            sil = faceBitmap
            Canvas(faceBitmap).drawPath(
                path,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = ringShader(
                        c, rBore * s, rTip * s, floatArrayOf(0f, 0.5f, 1f),
                        intArrayOf(argb(0.97f, 46, 33, 20), argb(0.97f, 20, 14, 9), argb(0.97f, 9, 7, 5)),
                    )
                },
            )
            ensureActive()
            stackBlur(faceBitmap, radius)
            ensureActive()
            // The rim light: the edges that face the light (the bore, the flanks) catch it; the tips, facing away, stay dark.
            val edgeBitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            rimArgb = edgeBitmap
            val edge = Canvas(edgeBitmap)
            edge.drawPath(
                path,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = long * 0.009f / k
                    color = 0xFFFFFFFF.toInt()
                },
            )
            edge.drawRect(
                0f, 0f, side.toFloat(), side.toFloat(),
                Paint().apply {
                    blendMode = BlendMode.DST_IN
                    shader = ringShader(
                        c, rBore * s * 0.97f, rTip * s, floatArrayOf(0f, 0.5f, 1f),
                        intArrayOf(argb(1f, 0, 0, 0), argb(0.85f, 0, 0, 0), argb(0.4f, 0, 0, 0)),
                    )
                },
            )
            ensureActive()
            stackBlur(edgeBitmap, radius)
            val rim = edgeBitmap.extractAlpha()
            edgeBitmap.recycle()
            rimArgb = null
            ensureActive()
            for (i in 0 until FarCogs.COUNT) {
                far.add(paintFar(i, long, ensureActive))
                ensureActive()
            }
            return CogMetal(long, side, sil, rim, far.toTypedArray())
        } catch (e: Throwable) {
            sil?.recycle()
            rimArgb?.recycle()
            for (f in far) f.recycle()
            throw e
        }
    }
}

/**
 * The cog's embers (the mock's `spawnSpark` off the `EMBLEM` branch): thrown off the teeth where the
 * cog crosses the stage's edge, at the cog's own depth, each a soft disc of light that lives 0.9 to 1.95 s against the
 * Emblem's 0.3 to 0.8 s: about 2.6 times as long by the mean (1.425 s to 0.55 s). These are the mock's own figures.
 * The mock's rate is the Emblem's halved.
 */
internal class CogSparkThrower(rng: Random = Random.Default) :
    StageSparkThrower<FilamentGeometry>(rng, rateScale = 1f, maxSparks = MAX_SPARKS) {

    override fun gravity(g: FilamentGeometry): Float = g.long * 0.3f

    override fun spawn(v: Float, g: FilamentGeometry, field: SparkField) {
        val sgn = if (v >= 0f) 1f else -1f
        val sp = min(1f, abs(v) / (1f + SurgeEnvelope.PEAK))
        val long = g.long
        // Where the long axis meets the cog's edge, at either end, within a third of a radian.
        val th = (if (g.height >= g.width) HALF_PI else 0f) + (if (rng.nextFloat() < 0.5f) PI.toFloat() else 0f) +
            (rng.nextFloat() - 0.5f) * 0.6f
        val ex = cos(th)
        val ey = sin(th)
        val speed = long * (0.06f + 0.16f * sp) * (0.5f + rng.nextFloat())
        field.emit(
            g.cx + ex * g.rTip * 0.97f, g.cy + ey * g.rTip * 0.97f,
            -ey * sgn * speed - ex * long * 0.08f * rng.nextFloat(), ex * sgn * speed - ey * long * 0.08f * rng.nextFloat(),
            1f, 0.9f + 1.05f * rng.nextFloat(), long * (0.006f + 0.016f * rng.nextFloat()),
        )
    }

    companion object {
        /** Bounds the live sparks (the mock's 400) and with them the draw calls of a surge (one disc each). */
        const val MAX_SPARKS = 160
        private const val HALF_PI = (PI / 2.0).toFloat()
    }
}

/**
 * The per-frame drawing of the near cog and its light, on the native canvas. Everything is preallocated: the paints, the
 * palette of spark discs and the two edge fades (their shaders are built when the stage is sized, never in a frame).
 */
internal class FilamentCogPainter {
    private val silPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /** The far silhouettes: an ALPHA_8 mask, so the paint colour (slate blue-black) and its alpha are the whole look; plain SRC_OVER, no PLUS. */
    private val farPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /** The rim light: an ALPHA_8 mask, so its paint colour IS the tint; added to the picture. */
    private val rimPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { blendMode = BlendMode.PLUS }

    /** One soft disc per cooling step, white-gold to orange-red (the mock: `255, 240 - 150 u, 190 - 170 u`). */
    private val discPaints = Array(DISC_STEPS) { i ->
        val u = i / (DISC_STEPS - 1).toFloat()
        val gr = (240f - 150f * u).roundToInt()
        val bl = (190f - 170f * u).roundToInt()
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            blendMode = BlendMode.PLUS
            shader = RadialGradient(
                0f, 0f, 1f,
                intArrayOf(
                    EmblemPainter.argbF(0.5f, 255, gr, bl), EmblemPainter.argbF(0.38f, 255, gr, bl), EmblemPainter.argbF(0f, 255, gr, bl),
                ),
                floatArrayOf(0f, 0.65f, 1f), Shader.TileMode.CLAMP,
            )
        }
    }

    /**
     * The cog, turned by the foundation's own angle: the silhouette, then the rim light tinted to the thread's colour
     * and added, brighter with the glow. A set rendered for another size is scaled to this one until the new one lands.
     */
    fun drawCog(canvas: Canvas, g: FilamentGeometry, metal: CogMetal, light: LuminousLight, arrival: Float = 1f) {
        val fit = g.long / metal.long
        val half = metal.side / 2f
        canvas.save()
        canvas.translate(g.cx, g.cy)
        canvas.rotate(light.kin.angle)
        canvas.scale(CogMetal.K * fit, CogMetal.K * fit)
        val a = arrival.coerceIn(0f, 1f)   // The cog's own fade-in from the moment its metal exists; the thread is not touched
        silPaint.alpha = (255f * a).toInt()
        canvas.drawBitmap(metal.sil, -half, -half, silPaint)
        // The tint follows the thread's colour every frame (the mock refreshes it about every 0.15 s): a colour write.
        rimPaint.color = light.colours.mix(light.ballistics.warmth, 0.45f + 0.55f * min(1f, light.ballistics.glow * 1.4f))
        rimPaint.alpha = (rimPaint.alpha * a).toInt()
        canvas.drawBitmap(metal.rim, -half, -half, rimPaint)
        canvas.restore()
    }

    /**
     * The far cogs, each turned by its own ring (`extraAngles[i]`, a pure rotate: never a multiple of the near
     * cog's angle) about its centre in the live geometry, drawn dark and cool under the thread. The arrival fades them
     * in with the near cog.
     */
    fun drawFarCogs(canvas: Canvas, g: FilamentGeometry, metal: CogMetal, light: LuminousLight, arrival: Float = 1f) {
        val fit = g.long / metal.long
        val a = arrival.coerceIn(0f, 1f)
        val angles = light.kin.extraAngles
        farPaint.color = FarCogs.COLOUR
        for (i in metal.far.indices) {
            if (i >= angles.size) break
            val bitmap = metal.far[i]
            val half = bitmap.width / 2f
            farPaint.alpha = (255f * FarCogs.ALPHA[i] * a + 0.5f).toInt().coerceIn(0, 255)
            canvas.save()
            canvas.translate(g.farX(i), g.farY(i))
            canvas.rotate(angles[i])
            canvas.scale(FarCogs.REDUCTION * fit, FarCogs.REDUCTION * fit)
            canvas.drawBitmap(bitmap, -half, -half, farPaint)
            canvas.restore()
        }
    }

    /** Far out of focus, as the cog is: each spark is a soft disc of light, fading as it cools. */
    fun drawSparks(canvas: Canvas, field: SparkField) {
        for (i in 0 until field.size) {
            val p = field[i]
            val u = 1f - p.life.coerceIn(0f, 1f)
            val a = p.life * p.life
            val paint = discPaints[(u * (DISC_STEPS - 1) + 0.5f).toInt().coerceIn(0, DISC_STEPS - 1)]
            paint.alpha = (a.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            val rad = p.size * (1f + 0.6f * u)
            canvas.save()
            canvas.translate(p.x, p.y)
            canvas.scale(rad, rad)
            canvas.drawCircle(0f, 0f, 1f, paint)
            canvas.restore()
        }
    }

    companion object {
        /** Spark colours quantised to this many cooling steps (a spark lives about a second and a half). */
        const val DISC_STEPS = 16

        /** The thread's light fades out over this fraction of the width at each side (the mock: 7%; "the thread emerges from the dark"). */
        const val EDGE_FADE = 0.07f
    }
}

/**
 * The thread's half of the Filament and Cog: the strand's geometry, its ring of trail stamps and the drawing of them through
 * the shared [LuminousThreadPainter]. The stage's [FilamentCogRenderer] composes one, and the Player Visualizer's band
 * owns another, so the stage and the band draw the thread through the same code. It holds no
 * cog, no sparks and no metal. It owns the epoch of its ring: [release] bumps it, so a result the worker finishes after
 * the release is dropped.
 */
internal class FilamentThread {
    val geometry = FilamentGeometry()

    /** The ring of trail stamps and the present line's sprites (its worker starts with the first tick, stops with [release]). */
    val trails = LuminousTrailRing()
    private val painter = LuminousThreadPainter()

    /** Bumped by [release]. */
    var epoch = 0
        private set

    /** Stop the ring's worker and free every stamp (ON_STOP, a swap, leaving composition, the Player Visualizer band's rest edge); [arm] lifts the latch. */
    fun release() {
        epoch++
        trails.release(epoch)
    }

    /** Lift the latch of [release] (ON_START; the ring becoming the displayed one; the Player Visualizer band's lift out of rest). */
    fun arm() = trails.arm()

    /** The crisp thread: the trail stamps, then the present thread's sprite. */
    fun drawThread(canvas: Canvas, light: LuminousLight) {
        if (geometry.width <= 0f) return
        painter.drawTrails(canvas, trails, light, TrailLayer.CRISP)
        painter.drawPresent(canvas, trails)
    }

    /** The thread's light for one [layer]: the blooms, the wrap, the crisp stamps. */
    fun drawTrails(canvas: Canvas, light: LuminousLight, layer: TrailLayer) {
        if (geometry.width > 0f) painter.drawTrails(canvas, trails, light, layer)
    }

    /** The worker's newest lit-mask field, or null. */
    fun maskField(): Sprite? = trails.present?.mask
}

/**
 * The Filament and Cog as a renderer on the stage's shared stack. Owns its geometry, its sparks, its cog bitmaps
 * and its painters; the stage owns the rest.
 */
internal class FilamentCogRenderer(rng: Random = Random.Default) : StageRenderer {
    /** The thread's half: its geometry, its ring of trail stamps and their drawing (the Player Visualizer's band owns another). */
    private val thread = FilamentThread()
    val geometry: FilamentGeometry get() = thread.geometry
    val thrower = CogSparkThrower(rng)

    /** The ring of trail stamps and the present line's sprites (its worker starts with the first tick, stops with [release]). */
    val trails: LuminousTrailRing get() = thread.trails
    override val look: StageLook<*> = StageLook(geometry, thrower, trails)
    private val painter = FilamentCogPainter()
    private var metal: CogMetal? = null

    /** The cog is installed (the arrival fade targets 1 iff this holds). */
    override var hasMetal by mutableStateOf(false)
        private set

    override fun layout(w: Float, h: Float, density: Float, marginPx: Float, floorPx: Float): Boolean = geometry.layout(w, h, density)   // the great cog fills the stage: no floor

    /** Bumped by [release]: a render that began before it must not install its set afterwards. */
    override val epoch: Int get() = thread.epoch

    override suspend fun prerender(): Boolean {
        if (geometry.width <= 0f) return false
        val long = geometry.long
        val began = epoch
        val fresh = prerenderOffThread({ began != epoch }, { it.recycle() }) {
            CogMetalRenderer.render(long) { ensureActive() }
        } ?: return false
        val old = metal
        metal = fresh
        hasMetal = true
        old?.recycle()   // drawn scaled until now; a frame already recorded holds its own reference
        return true
    }

    override fun release() {
        thread.release()
        discard()
    }

    override fun discard() {
        metal?.recycle()
        metal = null
        hasMetal = false
    }

    /** The cog, silhouette and rim light; nothing until its first prerender lands, and never from a released set. */
    fun drawCog(canvas: Canvas, light: LuminousLight, arrival: Float = 1f) {
        val m = metal
        if (m != null && !m.released && geometry.width > 0f) painter.drawCog(canvas, geometry, m, light, arrival)
    }

    /** The far cogs behind the focal plane; nothing until the metal lands, and never from a released set. */
    fun drawFarCogs(canvas: Canvas, light: LuminousLight, arrival: Float = 1f) {
        val m = metal
        if (m != null && !m.released && geometry.width > 0f) painter.drawFarCogs(canvas, geometry, m, light, arrival)
    }

    /** The crisp thread: the trail stamps, then the present thread's sprite. */
    fun drawThread(canvas: Canvas, light: LuminousLight) = thread.drawThread(canvas, light)

    /** The light wrap: the widest bloom spills back over the cog's near edge (the mock: 0.12 + 0.2 glow; the wide bloom's sprite at that gain's share). */
    fun drawWrap(canvas: Canvas, light: LuminousLight) = thread.drawTrails(canvas, light, TrailLayer.WRAP)

    fun drawSparks(canvas: Canvas, light: LuminousLight) {
        if (geometry.width > 0f) painter.drawSparks(canvas, light.kin.sparks)
    }

    override fun drawTrails(canvas: Canvas, light: LuminousLight, layer: TrailLayer) = thread.drawTrails(canvas, light, layer)

    /** The lit cover is cut at the stage's sides as the thread is (the mock erases its whole picture there): the fade is in the field. */
    override fun maskField(): Sprite? = thread.maskField()
}

/**
 * The Filament and Cog's layers, back to front (the mock's order), no offscreen group and no blur runs per frame.
 *  0. The far cogs, dark blurred silhouettes behind everything, the thread's light spilling over them;
 *  1. the LIGHT: the three bloom fields and the crisp thread (the trail stamps, the present line), already faded toward
 *     both sides in the worker's sprites and fields;
 *  2. the near cog over the light, the silhouette occluding it, the rim catching the thread's colour;
 *  3. the light wrap: the widest bloom's field over the cog's near edge;
 *  4. the cog's embers. The hush and the grain are NOT here: they are the screen's own overlay ([LuminousHushAndGrain]),
 *     so they reach as far as the ambient does and no edge shows at the stage's bottom.
 */
@Composable
internal fun FilamentCogLayers(cog: FilamentCogRenderer, light: LuminousLight, arrival: () -> Float = { 1f }) {
    ComposeCanvas(modifier = Modifier.fillMaxSize()) {
        light.tick.intValue
        drawIntoCanvas { c -> cog.drawFarCogs(c.nativeCanvas, light, arrival()) }
    }
    LuminousBloomLayers(cog::drawTrails, light)
    ComposeCanvas(modifier = Modifier.fillMaxSize()) {
        light.tick.intValue   // observe: redraw on each frame tick, never recompose
        drawIntoCanvas { c -> cog.drawThread(c.nativeCanvas, light) }
    }
    ComposeCanvas(modifier = Modifier.fillMaxSize()) {
        light.tick.intValue
        drawIntoCanvas { c -> cog.drawCog(c.nativeCanvas, light, arrival()) }
    }
    ComposeCanvas(modifier = Modifier.fillMaxSize()) {
        light.tick.intValue
        drawIntoCanvas { c -> cog.drawWrap(c.nativeCanvas, light) }
    }
    ComposeCanvas(modifier = Modifier.fillMaxSize()) {
        light.tick.intValue
        drawIntoCanvas { c ->
            val nc = c.nativeCanvas
            cog.drawSparks(nc, light)
        }
    }
}
