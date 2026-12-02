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
import android.graphics.BlendModeColorFilter
import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.ensureActive
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/*
 * The Emblem: the waveform inside three turning rings and two ears, in burnished
 * auramite with battle wear that turns under a fixed light. No index lines and no regular marks.
 * Three very large, faint, defocused echo rings turn behind it (on a tall stage only their
 * arcs above and below show; on a wide one they cross the sides and show as near-complete circles); a still-water
 * reflection of the metal lies under it.
 *
 * The static metal is PRERENDERED into bitmaps once per size (off the main thread) and rotated per frame; nothing is
 * regenerated per frame. The per-frame drawing uses preallocated paints, paths and static shaders, so it allocates
 * nothing.
 */

/**
 * The Emblem's geometry as fractions of the outer ring's centre radius [ro]: outer ring 1.00 (thickness 0.06), band
 * 0.722 to 0.897, full-scale ring 0.626, a faint inner ring 0.48 (ornament only), ears at 1.07, 0.05 wide and 0.267
 * tall. Also the strand's [StrandShape]: the thread runs across the full-scale circle, whose own height above the axis
 * is full scale there.
 */
internal class EmblemGeometry : StageGeometry {
    var width = 0f
        private set
    var height = 0f
        private set
    var cx = 0f
        private set
    var cy = 0f
        private set
    var ro = 1f
        private set
    var rFs = 1f
        private set

    /** Pixels per dp (the mock's S). */
    override var density = 1f
        private set

    /**
     * Place the emblem on the stage, which is the WHOLE screen (the mock's window): centred across, at 46% of the
     * screen's height as the mock has it. The ears reach almost to the screen's edge (leaving [marginPx]); height
     * caps it on wide screens. Floored at 1. [marginPx] is the page's content gutter plus a small clearance, so the ears'
     * outer edge ([EARS_OUTER] = 1.095 outer radii from the centre: their centre 1.07 plus half their 0.05 width) stays clear of it; the thread may run past it. The growth is whichever binds first: that width, the 0.38 height, or the
     * floor with the water's least reach.
     *
     * The Emblem fits ABOVE the controls (on a height-limited stage, tablet landscape, a foldable's inner display, the ring's lower
     * arc would run under the transport and the still water would have no room).
     * [floorPx] is the top of the
     * CONTROL/LYRICS area at full LUMINOUS descent (the transport wrapper, which holds the transport and the verse band, with its drop;
     * where it rests once arrived, stable through the glide) in the stage's pixels ([LuminousLight.controlsRestTop] less the stage's root
     * top); the ring's waterline, the water's gap and a minimum reach ([ROOM_BELOW], in outer radii) must lie above it.
     * [ro] shrinks to fit, and the centre goes to the middle of the band between the stage's top and the floor
     * (above the controls), never above where today's ring top would be (the status bar stays clear) and never so low
     * that the waterline and its gap pass the floor; the water runs as long as the room left allows. The fit is a `min` form over the plain caps, so a stage
     * whose floor leaves room (the ring and its water above it) is laid out by the plain caps alone, as is a stage whose floor is
     * not yet known (infinite); a stage whose floor binds (a phone whose controls reach high, every landscape) is fitted to it.
     * @return true when the METAL's inputs changed and it must be re-prerendered: the outer radius [ro] (which carries
     *   the pixel size) and the density, or the very first layout. A height-only change that leaves [ro] alone is not one
     *   (the geometry fields still update on every call).
     */
    fun layout(w: Float, h: Float, density: Float, marginPx: Float, floorPx: Float = Float.POSITIVE_INFINITY): Boolean {
        val ro0 = max(1f, min((w / 2f - marginPx) / EARS_OUTER, h * 0.38f))
        val cy0 = h * 0.46f
        var newRo = ro0
        var newCy = cy0
        if (floorPx > 0f && floorPx < Float.POSITIVE_INFINITY && cy0 + ROOM_BELOW * ro0 > floorPx) {
            // The ring's top edge today; the fit never lifts the ring above it.
            val top0 = cy0 - RING_OUTER * ro0
            newRo = max(1f, min(ro0, (floorPx - top0) / (RING_OUTER + ROOM_BELOW)))
            // Centre it in the space above the controls: the centre of the band from the stage's top to the
            // floor, kept below the top edge's minimum and above the waterline plus its gap. Centring wins over the water's
            // least reach: the reflection clips itself to the room it has.
            val lowest = min(cy0, floorPx - CLEAR_BELOW * newRo)
            newCy = max(top0 + RING_OUTER * newRo, min(floorPx / 2f, lowest))
        }
        val changed = width <= 0f || newRo != ro || density != this.density
        width = w
        height = h
        this.density = density
        cx = w / 2f
        cy = newCy
        ro = newRo
        rFs = newRo * 0.626f
        return changed
    }

    override fun x(u: Float): Float = cx + (u * 2f - 1f) * rFs
    override fun centreY(u: Float): Float = cy
    override fun half(u: Float): Float {
        val dx = (u * 2f - 1f) * rFs
        return sqrt(max(0f, rFs * rFs - dx * dx))
    }
    override fun ribbonFloor(h: Float): Float = 0.4f * density * (h / rFs)

    /** The exposure is metered over the full-scale ring's bore (the mock's emblem metering). */
    override val boreArea: Float get() = (PI.toFloat() * rFs * rFs)

    /** The trails recede into the emblem's centre. */
    override val vanishX: Float get() = cx
    override val vanishY: Float get() = cy

    companion object {
        /** The outer ring's lowest (and highest) reach from the centre, in outer radii (the rod's outer edge, 1.03). */
        const val RING_OUTER = 1.03f

        /** The ears' outer edge from the centre, in outer radii: their centre (1.07) plus half their width (0.05 / 2). */
        const val EARS_OUTER = 1.095f

        /** The water's least reach below its waterline, in outer radii. */
        const val REFLECT_MIN_REACH = 0.30f

        /** What must lie between the centre and the controls' top, in outer radii: the waterline, the gap, the least reach. */
        const val ROOM_BELOW = EmblemPainter.REFLECT_MIRROR + EmblemPainter.REFLECT_GAP + REFLECT_MIN_REACH

        /** The waterline and its gap, in outer radii: the least that must lie between the centre and the floor. */
        const val CLEAR_BELOW = EmblemPainter.REFLECT_MIRROR + EmblemPainter.REFLECT_GAP
    }
}

/** The prerendered metal: the static rings and ears, three wear layers (one per turning ring), the fixed light and the echo rings. */
internal class EmblemMetal(
    /** The outer ring's centre radius this set was rendered for; a frame drawn at another [EmblemGeometry.ro] scales it. */
    val ro: Float,
    val ring: Bitmap,
    val ringSide: Int,
    val marks: Array<Bitmap>,
    val markSide: Int,
    val shade: Bitmap,
    /** The three echo rings, pre-blurred at 1/[EmblemMetalRenderer.ECHO_REDUCTION] resolution, centred on the Emblem. */
    val echoes: Array<Bitmap>,
) {
    /** True once [recycle] ran: a draw must skip a released set. */
    var released = false
        private set

    /** Release the pixels (the set was replaced, or the stage was disposed). */
    fun recycle() {
        released = true
        ring.recycle()
        for (m in marks) m.recycle()
        shade.recycle()
        for (e in echoes) e.recycle()
    }
}

/**
 * Prerenders the metal into software bitmaps (call off the main thread). A port of the mock's `layoutEmblem` and
 * `layoutMarks`: the metal's tone ramp and reflection map, the swept rods and band, the ears, and the wear (patina
 * blotches, burnished swaths, scratches mostly along the ring, dings with a bright rim, crowns rubbed bright), seeded
 * so the same size always wears the same way.
 */
internal object EmblemMetalRenderer {
    private const val TAU = (2.0 * PI).toFloat()

    // Burnished gold: deep brown shadows, bronze mids, pale-gold highlights, near-white peaks.
    private val RAMP_AT = floatArrayOf(0f, 0.22f, 0.45f, 0.68f, 0.86f, 1f)
    private val RAMP_RGB = arrayOf(
        intArrayOf(16, 11, 7), intArrayOf(64, 45, 26), intArrayOf(132, 97, 55),
        intArrayOf(204, 165, 104), intArrayOf(244, 222, 172), intArrayOf(255, 249, 232),
    )

    private class Lcg(var seed: Long) {
        fun next(): Float {
            seed = (seed * 16807L) % 2147483647L
            return seed / 2147483647f
        }
    }

    private fun argb(a: Float, r: Int, g: Int, b: Int): Int =
        ((a.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 24) or (r shl 16) or (g shl 8) or b

    private fun tone(brightness: Float, a: Float = 1f): Int {
        val t = brightness.coerceIn(0f, 1f)
        var i = 0
        while (i < RAMP_AT.size - 2 && t > RAMP_AT[i + 1]) i++
        val u = (t - RAMP_AT[i]) / (RAMP_AT[i + 1] - RAMP_AT[i])
        val c0 = RAMP_RGB[i]
        val c1 = RAMP_RGB[i + 1]
        return argb(
            a,
            (c0[0] + (c1[0] - c0[0]) * u).roundToInt(),
            (c0[1] + (c1[1] - c0[1]) * u).roundToInt(),
            (c0[2] + (c1[2] - c0[2]) * u).roundToInt(),
        )
    }

    /** Reflection around the ring: strong narrow streaks at twelve and six, a broad sheen, faint secondary bands. */
    private fun angular(th: Float): Float {
        val ph = th + 0.17f
        val s = abs(sin(ph))
        val c2 = abs(cos(2f * ph))
        val top = if (sin(ph) < 0f) 1f else 0.84f
        return (0.07f + 0.33f * s * s + 0.72f * s.pow(18f) + 0.14f * c2.pow(6f)) * top
    }

    private fun rod(t: Float): Float =
        0.2f + 0.7f * sin(PI.toFloat() * t).pow(2.2f) + 0.55f * exp(-((t - 0.62f) / 0.07f).pow(2))

    private fun band(t: Float): Float =
        0.55f + 0.3f * sin(PI.toFloat() * t).pow(0.7f) +
            0.45f * exp(-((t - 0.97f) / 0.025f).pow(2)) + 0.25f * exp(-((t - 0.03f) / 0.025f).pow(2))

    private fun metal(v: Float, a: Float, c: Float): Shader {
        val n = 96
        val colors = IntArray(n + 1) { i -> tone(angular(i / n.toFloat() * TAU) * v, a) }
        val pos = FloatArray(n + 1) { i -> i / n.toFloat() }
        return SweepGradient(c, c, colors, pos)
    }

    /** Sweep a ring from [rIn] to [rOut] in hairline slices; [profile] shapes the cross section, [jitter] adds brushing. */
    private fun sweep(
        ensureActive: () -> Unit,
        canvas: Canvas,
        c: Float,
        rIn: Float,
        rOut: Float,
        profile: (Float) -> Float,
        jitter: Float,
        px: Float,
        rnd: Lcg,
        a: Float = 1f,
    ) {
        val n = max(12, ((rOut - rIn) / (0.5f * px)).roundToInt())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        for (i in 0 until n) {
            ensureActive()   // The ring phase unwinds on a cancel at the next slice, not at its end
            val t = (i + 0.5f) / n
            paint.strokeWidth = (rOut - rIn) / n + 0.5f
            paint.shader = metal(profile(t) * (1f + (rnd.next() - 0.5f) * jitter), a, c)
            canvas.drawCircle(c, c, rIn + (rOut - rIn) * t, paint)
        }
    }

    /**
     * @param ensureActive called between the phases (the ring, the wear, the shade): a superseded render throws its
     *   cancellation there and stops, releasing what it built.
     */
    fun render(ro: Float, px: Float, ensureActive: () -> Unit = {}): EmblemMetal {
        val ringSide = ceil(2f * 1.14f * ro).toInt() + 4
        val ring = Bitmap.createBitmap(ringSide, ringSide, Bitmap.Config.ARGB_8888)
        val markSide = max(2, ceil(ro * 2.12f).toInt() + 4)
        val marks = ArrayList<Bitmap>(3)
        val echoes = ArrayList<Bitmap>(ECHO_RADII.size)
        var shade: Bitmap? = null
        try {
            paintRing(Canvas(ring), ringSide / 2f, ro, px, ensureActive)
            ensureActive()
            for (i in 0 until 3) marks.add(Bitmap.createBitmap(markSide, markSide, Bitmap.Config.ARGB_8888))
            val sh = Bitmap.createBitmap(markSide, markSide, Bitmap.Config.ALPHA_8)
            shade = sh
            paintMarks(marks.toTypedArray(), sh, markSide, ro, px, ensureActive)
            ensureActive()
            for (i in ECHO_RADII.indices) {
                echoes.add(paintEcho(i, ro, px, ensureActive))
                ensureActive()
            }
            return EmblemMetal(ro, ring, ringSide, marks.toTypedArray(), markSide, sh, echoes.toTypedArray())
        } catch (e: Throwable) {
            ring.recycle()
            for (m in marks) m.recycle()
            for (m in echoes) m.recycle()
            shade?.recycle()
            throw e
        }
    }

    /** The echo rings' radii (times the outer ring's), their defocus sigmas (times it; deeper is blurrier) and the stage pixels to an echo pixel. */
    internal val ECHO_RADII = floatArrayOf(1.25f, 1.6f, 2.0f)
    internal val ECHO_SIGMA = floatArrayOf(0.035f, 0.055f, 0.08f)
    internal const val ECHO_REDUCTION = 4

    /**
     * Echo ring [i], one burnished rod with its own wear ([Wear], as the Emblem's rings are worn; no ears, no marks
     * scratched, which a defocus would not show), drawn in stage pixels at 1/[ECHO_REDUCTION] and blurred ONCE with
     * [StackBlurKernel]. ARGB, not ALPHA_8: the wear's dark patina and bright swaths and the tone ramp are colour.
     */
    private fun paintEcho(i: Int, ro: Float, px: Float, ensureActive: () -> Unit): Bitmap {
        val k = ECHO_REDUCTION
        val r = ro * ECHO_RADII[i]
        val sigma = ro * ECHO_SIGMA[i]
        val half = 1.03f * r + 3f * sigma + 2f
        val side = max(2, ceil(2f * half / k).toInt())
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        try {
            val c = side * k / 2f
            val canvas = Canvas(bitmap)
            canvas.scale(1f / k, 1f / k)
            sweep(ensureActive, canvas, c, r * 0.97f, r * 1.03f, this::rod, 0.04f, px * k, Lcg(31L + i))
            Wear(c, r, px, Lcg(53L + i)).wear(bitmap, r * 0.97f, r * 1.03f, 10, 4, 0.3f, 6, 0, 0f, 0, k)
            ensureActive()
            val pixels = IntArray(side * side)
            bitmap.getPixels(pixels, 0, side, 0, 0, side, side)
            StackBlurKernel.blur(pixels, side, side, CogMetalRenderer.stackRadius(sigma / k))
            bitmap.setPixels(pixels, 0, side, 0, 0, side, side)
            return bitmap
        } catch (e: Throwable) {
            bitmap.recycle()
            throw e
        }
    }

    private fun paintRing(canvas: Canvas, c: Float, ro: Float, px: Float, ensureActive: () -> Unit) {
        val rnd = Lcg(11)
        val rFs = ro * 0.626f
        // Shadows that seat the metal on the backdrop.
        val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tone(0.05f)
            setShadowLayer(ro * 0.07f, 0f, ro * 0.022f, argb(0.8f, 0, 0, 0))
        }
        canvas.drawPath(
            Path().apply {
                fillType = Path.FillType.EVEN_ODD
                addCircle(c, c, ro * 0.897f, Path.Direction.CW)
                addCircle(c, c, ro * 0.722f, Path.Direction.CW)
            },
            shadow,
        )
        canvas.drawPath(
            Path().apply {
                fillType = Path.FillType.EVEN_ODD
                addCircle(c, c, ro * 1.03f, Path.Direction.CW)
                addCircle(c, c, ro * 0.97f, Path.Direction.CW)
            },
            shadow,
        )
        sweep(ensureActive, canvas, c, ro * 0.97f, ro * 1.03f, this::rod, 0.04f, px, rnd)               // the outer ring: a thick polished rod
        sweep(ensureActive, canvas, c, ro * 0.722f, ro * 0.897f, this::band, 0.07f, px, rnd)             // the band: burnished, a whisper of rubbing
        sweep(ensureActive, canvas, c, rFs - ro * 0.0085f, rFs + ro * 0.0085f, this::rod, 0.03f, px, rnd) // full scale: a slim rod
        sweep(ensureActive, canvas, c, ro * 0.476f, ro * 0.484f, this::rod, 0.03f, px, rnd, 0.32f)       // the faint inner ring: ornament only

        // The ears: burnished plates, squared with softened corners, lit from above and to the right.
        for (dir in intArrayOf(-1, 1)) {
            ensureActive()
            val tw = ro * 0.05f
            val th = ro * 0.267f
            val tx = c + dir * ro * 1.07f
            val x = tx - tw / 2f
            val y = c - th / 2f
            val r = tw * 0.16f
            val rect = RectF(x, y, x + tw, y + th)
            val earShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = tone(0.05f)
                setShadowLayer(ro * 0.04f, 0f, ro * 0.012f, argb(0.8f, 0, 0, 0))
            }
            canvas.drawRoundRect(rect, r, r, earShadow)
            val hg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    x, 0f, x + tw, 0f,
                    intArrayOf(tone(0.22f), tone(0.82f), tone(0.6f), tone(0.45f), tone(0.92f), tone(0.25f)),
                    floatArrayOf(0f, 0.12f, 0.3f, 0.72f, 0.9f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRoundRect(rect, r, r, hg)
            val vg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f, y, 0f, y + th,
                    intArrayOf(
                        argb(0.4f, 255, 244, 215), argb(0.08f, 255, 244, 215), argb(0f, 255, 244, 215),
                        argb(0.22f, 0, 0, 0), argb(0.5f, 0, 0, 0),
                    ),
                    floatArrayOf(0f, 0.07f, 0.5f, 0.93f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRoundRect(rect, r, r, vg)
            val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = max(1f, 0.8f * px)
                color = argb(0.4f, 255, 236, 190)
            }
            canvas.drawRoundRect(rect, r, r, edge)
        }
    }

    /**
     * The wear of one ring set, centred ([c], [c]) with outer radius [ro] (patina pooled in blotches, burnished swaths,
     * scratches, dings, crowns rubbed bright), seeded by [rnd]. The echo rings reuse it at their own radii.
     */
    private class Wear(private val c: Float, private val ro: Float, private val px: Float, private val rnd: Lcg) {
    private fun polX(r: Float, th: Float) = c + cos(th) * r
    private fun polY(r: Float, th: Float) = c + sin(th) * r

    private fun clipRing(canvas: Canvas, rIn: Float, rOut: Float) {
        canvas.clipPath(
            Path().apply {
                fillType = Path.FillType.EVEN_ODD
                addCircle(c, c, rOut, Path.Direction.CW)
                addCircle(c, c, rIn, Path.Direction.CW)
            },
        )
    }

    // Patina pooled in blotches, and swaths burnished bright where hands and use rubbed it.
    private fun patina(canvas: Canvas, rIn: Float, rOut: Float, dark: Int, bright: Int, a: Float) {
        val span = rOut - rIn
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        for (i in 0 until dark + bright) {
            val isDark = i < dark
            val rr = rIn + span * rnd.next()
            val th = rnd.next() * TAU
            val x = polX(rr, th)
            val y = polY(rr, th)
            val rad = span * (0.6f + 1.6f * rnd.next()) + ro * 0.02f * rnd.next()
            val al = a * (0.5f + 0.5f * rnd.next()) * (if (isDark) 1f else 0.55f)
            val (r0, g0, b0) = if (isDark) Triple(22, 13, 4) else Triple(255, 236, 190)
            paint.shader = RadialGradient(
                x, y, max(rad, 0.5f),
                intArrayOf(argb(al, r0, g0, b0), argb(0f, r0, g0, b0)), null, Shader.TileMode.CLAMP,
            )
            canvas.drawRect(x - rad, y - rad, x + rad, y + rad, paint)
        }
    }

    // Scratches: most run along the ring, worn in by its turning; a few gouges cut across.
    private fun scratches(canvas: Canvas, rIn: Float, rOut: Float, count: Int, a: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        val path = Path()
        for (i in 0 until count) {
            val r = rIn + (rOut - rIn) * rnd.next()
            val th = rnd.next() * TAU
            val along = rnd.next() < 0.78f
            val len = ro * (if (along) 0.03f + 0.16f * rnd.next() * rnd.next() else 0.008f + 0.03f * rnd.next())
            val w = (0.35f + 0.6f * rnd.next()) * px
            val al = a * (0.35f + 0.65f * rnd.next())
            fun build(dr: Float) {
                path.rewind()
                if (along) {
                    val dth = len / r
                    val drift = (rnd.next() - 0.5f) * (rOut - rIn) * 0.25f
                    for (k in 0..8) {
                        val u = k / 8f
                        val x = polX(r + dr + drift * u, th + dth * u)
                        val y = polY(r + dr + drift * u, th + dth * u)
                        if (k > 0) path.lineTo(x, y) else path.moveTo(x, y)
                    }
                } else {
                    val tilt = th + (rnd.next() - 0.5f) * 1.2f
                    val x = polX(r + dr, th)
                    val y = polY(r + dr, th)
                    val dx = cos(tilt) * len
                    val dy = sin(tilt) * len
                    path.moveTo(x - dx / 2f, y - dy / 2f)
                    path.lineTo(x + dx / 2f, y + dy / 2f)
                }
            }
            val s0 = rnd.seed
            paint.color = argb(al, 14, 8, 2)
            paint.strokeWidth = w
            build(0f)
            canvas.drawPath(path, paint)
            rnd.seed = s0   // the lip follows the same line
            paint.color = argb(al * 0.55f, 255, 242, 210)
            paint.strokeWidth = w * 0.6f
            build(w * 0.9f)
            canvas.drawPath(path, paint)
        }
    }

    // Dings: small pits, dark in the hollow with a bright struck rim.
    private fun dings(canvas: Canvas, rIn: Float, rOut: Float, count: Int, a: Float) {
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.6f * px
            color = argb(a * 0.5f, 255, 240, 205)
        }
        for (i in 0 until count) {
            val rr = rIn + (rOut - rIn) * rnd.next()
            val th = rnd.next() * TAU
            val x = polX(rr, th)
            val y = polY(rr, th)
            val rad = (0.6f + 1.6f * rnd.next()) * px
            fill.color = argb(a * (0.5f + 0.5f * rnd.next()), 12, 7, 2)
            canvas.drawCircle(x, y, rad, fill)
            val rr2 = rad * 1.15f
            canvas.drawArc(RectF(x - rr2, y - rr2, x + rr2, y + rr2), 18f, 144f, false, rim)
        }
    }

    // Worn bright spots along a rod's crown, where it was rubbed down to clean metal.
    private fun crownWear(canvas: Canvas, r: Float, w: Float, count: Int, a: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        val oval = RectF(c - r, c - r, c + r, c + r)
        for (i in 0 until count) {
            val th = rnd.next() * TAU
            val len = ro * (0.04f + 0.2f * rnd.next()) / r
            paint.color = argb(a * (0.4f + 0.6f * rnd.next()), 255, 244, 214)
            paint.strokeWidth = w * (0.4f + 0.6f * rnd.next())
            canvas.drawArc(oval, Math.toDegrees(th.toDouble()).toFloat(), Math.toDegrees(len.toDouble()).toFloat(), false, paint)
        }
    }

    fun wear(bmp: Bitmap, rIn: Float, rOut: Float, dark: Int, bright: Int, patinaA: Float, crown: Int, scr: Int, scrA: Float, dingN: Int, reduction: Int = 1) {
        val canvas = Canvas(bmp)
        canvas.scale(1f / reduction, 1f / reduction)
        canvas.save()
        clipRing(canvas, rIn, rOut)
        patina(canvas, rIn, rOut, dark, bright, patinaA)
        if (crown > 0) crownWear(canvas, rIn + (rOut - rIn) * 0.6f, (rOut - rIn) * 0.22f, crown, 0.22f)
        scratches(canvas, rIn, rOut, scr, scrA)
        dings(canvas, rIn, rOut, dingN, 0.5f)
        canvas.restore()
    }
    }

    private fun paintMarks(marks: Array<Bitmap>, shade: Bitmap, l: Int, ro: Float, px: Float, ensureActive: () -> Unit) {
        val c = l / 2f
        val rFs = ro * 0.626f
        val worn = Wear(c, ro, px, Lcg(29))

        worn.wear(marks[0], ro * 0.97f, ro * 1.03f, 26, 10, 0.32f, 14, 90, 0.5f, 12)
        ensureActive()
        worn.wear(marks[1], ro * 0.722f, ro * 0.897f, 40, 16, 0.26f, 0, 230, 0.42f, 34)
        ensureActive()
        worn.wear(marks[2], rFs - ro * 0.0085f, rFs + ro * 0.0085f, 14, 6, 0.3f, 8, 30, 0.45f, 5)

        // The fixed light the marks turn under: the same reflection map as the metal itself (alpha only).
        val n = 96
        val colors = IntArray(n + 1) { i ->
            val ang = angular(i / n.toFloat() * TAU)
            argb(0.4f + 0.6f * min(1f, ang / 0.9f), 0, 0, 0)
        }
        val pos = FloatArray(n + 1) { i -> i / n.toFloat() }
        Canvas(shade).drawRect(
            0f, 0f, l.toFloat(), l.toFloat(),
            Paint().apply { shader = SweepGradient(c, c, colors, pos) },
        )
    }
}

/**
 * The shared spark thrower (the mock's `throwSparks`): sparks are thrown in proportion to the speed being shed, and
 * while a surge keeps the speed above cruise. One bookkeeping for both renderers; each supplies WHERE a spark is thrown
 * ([spawn]) and how hard gravity pulls ([gravity]). The sparks live in the SAME [SparkField] the player cog uses.
 *
 * @param rateScale the mock's spark rate: 2 for the Emblem, 1 for the cog.
 * @param maxSparks bounds the live sparks, and with them the draw calls of a surge.
 */
internal abstract class StageSparkThrower<G : StageGeometry>(
    protected val rng: Random,
    private val rateScale: Float,
    private val maxSparks: Int,
) {
    private var lastV = 0f
    private var debt = 0f

    /**
     * @param rebase the playing state switched this tick: the ring speed jumps from v (braking) to v squared (winding
     *   up) at the resume instant, which is no shed; the tick only records the speed.
     */
    fun step(dt: Float, v: Float, g: G, field: SparkField, rebase: Boolean = false) {
        if (rebase) lastV = v
        val shed = max(0f, abs(lastV) - abs(v)) / max(dt, 1e-3f)
        lastV = v
        debt += dt * (42f * shed + 15f * max(0f, abs(v) - 1f)) * rateScale
        while (debt >= 1f && field.size < maxSparks) {
            debt -= 1f
            spawn(v, g, field)
        }
        if (debt > 1f) debt = 1f
    }

    fun reset() {
        lastV = 0f
        debt = 0f
    }

    /**
     * A burst of [count] sparks for a seek gesture (the whip, the scrub's cadence), thrown along each ring's own
     * turn in the gesture's direction [dir] (+1 or -1).
     */
    fun burst(count: Int, dir: Float, g: G, field: SparkField) {
        for (i in 0 until count) {
            if (field.size >= maxSparks) return
            spawn(dir * 1.6f, g, field)
        }
    }

    /** Advance the field one frame: drag and gravity (the mock: `exp(-dt * 0.8)`). */
    fun physics(dt: Float, g: G, field: SparkField) {
        field.step(dt, gravity(g), exp(-dt * 0.8f))
    }

    /** Throw one spark into [field] at speed [v] (signed: its sign is the turn's direction). */
    protected abstract fun spawn(v: Float, g: G, field: SparkField)

    /** Gravity in px per second squared. */
    protected abstract fun gravity(g: G): Float
}

/**
 * The Emblem's sparks: half come from where the outer ring's rim runs past the ears; half from random spots along a
 * turning ring's edges (the outer rim, the band's two edges, the full-scale ring), each thrown along its own ring's
 * turn.
 */
internal class EmblemSparkThrower(rng: Random = Random.Default) :
    StageSparkThrower<EmblemGeometry>(rng, rateScale = 2f, maxSparks = MAX_SPARKS) {

    override fun gravity(g: EmblemGeometry): Float = g.ro * 1.1f   // the mock: 1.1 ro per second squared

    override fun spawn(v: Float, g: EmblemGeometry, field: SparkField) {
        val sgn = if (v >= 0f) 1f else -1f
        val sp = min(1f, abs(v) / (1f + SurgeEnvelope.PEAK))
        val ro = g.ro
        if (rng.nextFloat() < 0.5f) {
            // Anywhere along a turning ring's edge, each thrown along its own ring's turn.
            val ri = (rng.nextFloat() * RIM_RING.size).toInt().coerceAtMost(RIM_RING.size - 1)
            val th = rng.nextFloat() * TAU
            val ox = cos(th)
            val oy = sin(th)
            val ringSign = if (RATES[RIM_RING[ri]] >= 0f) 1f else -1f
            val dirT = sgn * ringSign
            val spd = ro * (0.3f + 0.8f * sp) * (0.5f + rng.nextFloat())
            field.emit(
                g.cx + ox * ro * RIM_RADIUS[ri], g.cy + oy * ro * RIM_RADIUS[ri],
                -oy * dirT * spd + ox * ro * 0.12f * rng.nextFloat(), ox * dirT * spd + oy * ro * 0.12f * rng.nextFloat(),
                1f, 0.3f + 0.5f * rng.nextFloat(), 0f,
            )
            return
        }
        // Thrown off where the outer ring's rim runs past the ears.
        val side = if (rng.nextFloat() < 0.5f) -1f else 1f
        val tang = side * sgn * (if (RATES[0] >= 0f) 1f else -1f)
        val speed = ro * (0.3f + 0.8f * sp) * (0.5f + rng.nextFloat())
        field.emit(
            g.cx + side * ro * 1.04f, g.cy + (rng.nextFloat() - 0.5f) * ro * 0.22f,
            side * ro * (0.08f + 0.3f * rng.nextFloat()), tang * speed,
            1f, 0.3f + 0.5f * rng.nextFloat(), 0f,
        )
    }

    companion object {
        /** Bounds the live sparks (the mock's 400), and with them the draw calls of a surge (two lines each). */
        const val MAX_SPARKS = 160
        private const val TAU = (2.0 * PI).toFloat()
        private val RATES = floatArrayOf(LuminousLight.RATE_OUTER, LuminousLight.RATE_BAND, LuminousLight.RATE_FULL_SCALE)
        /** Which ring each rim belongs to: the outer, the band's two edges, the full-scale ring. */
        private val RIM_RING = intArrayOf(0, 1, 1, 2)
        private val RIM_RADIUS = floatArrayOf(1.03f, 0.897f, 0.722f, 0.626f)
    }
}

/**
 * The per-frame drawing of the Emblem's own parts, on the native canvas: the echo rings behind it, the metal (the
 * ring and the turning marks), the thread's pool on the rings, the still-water reflection, the axis, the
 * full-scale ring and the sparks (the thread and its trails are the shared [LuminousThreadPainter]'s). The paints and the
 * static shaders are built once (the unit shaders are placed by the canvas matrix); a frame builds no path or paint. A
 * frame does rebuild the little shader objects whose inputs it changes: the marks' turn (local matrices) and the
 * pool's field (one per worker tick).
 */
internal class EmblemPainter {
    private val plus = BlendMode.PLUS
    private val paintStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dstInPaint = Paint().apply { blendMode = BlendMode.DST_IN }
    private val srcInPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { blendMode = BlendMode.SRC_IN }
    private val plusLayer = Paint().apply { blendMode = plus }
    private val blade = Path()
    private val oval = RectF()

    // Static unit shaders, placed by the canvas matrix.
    private val blobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(0f, 0f, 1f, intArrayOf(0xFFFFFFFF.toInt(), 0x00FFFFFF), null, Shader.TileMode.CLAMP)
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        blendMode = plus
        shader = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(argbF(1f, 255, 250, 236), argbF(0.5f, 236, 208, 150), argbF(0f, 236, 208, 150)),
            floatArrayOf(0f, 0.3f, 1f), Shader.TileMode.CLAMP,
        )
    }
    private val streakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        blendMode = plus
        shader = LinearGradient(
            -1f, 0f, 1f, 0f,
            intArrayOf(argbF(0f, 255, 240, 205), argbF(1f, 255, 246, 226), argbF(0f, 255, 240, 205)),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP,
        )
    }
    private val bladeGoldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { blendMode = plus }
    private val bladeRootPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { blendMode = plus }
    private val hairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { blendMode = plus }
    private var shaderRo = -1f

    /** Build the size-dependent static shaders (the blade's gold and the hairline); not per frame. */
    private fun ensureShaders(g: EmblemGeometry) {
        if (shaderRo == g.ro && shaderW == g.width) return
        shaderRo = g.ro
        shaderW = g.width
        val x0 = g.rFs
        val xe = g.ro * 1.07f
        // Gold along the blade: clear at the root (the thread's own colour shows there), gold by 60%, pale at the ear.
        bladeGoldPaint.shader = LinearGradient(
            x0, 0f, xe, 0f,
            intArrayOf(argbF(0f, 236, 208, 150), argbF(0.85f, 236, 208, 150), argbF(1f, 255, 240, 205)),
            floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP,
        )
        val xOut = g.width / 2f + 2f
        hairPaint.shader = LinearGradient(
            xe, 0f, max(xOut, xe + 1f), 0f,
            intArrayOf(argbF(1f, 255, 240, 205), argbF(0f, 255, 240, 205)), null, Shader.TileMode.CLAMP,
        )
    }
    private var shaderW = -1f

    /**
     * Layer 0: the emblem's metal at its dim rest (brighter with the glow), the wear turning under the fixed light, the
     * metal catching the thread's light where the light is near, and the axis with the ears' light.
     */
    fun drawMetal(canvas: Canvas, g: EmblemGeometry, metal: EmblemMetal, light: LuminousLight, arrival: Float = 1f, pool: Sprite? = null) {
        ensureShaders(g)
        val glow = light.ballistics.glow
        val lv = light.lv
        val cx = g.cx
        val cy = g.cy
        // `arrival` is the rings' own fade-in from the moment their metal exists; it scales the metal only.
        val arr = arrival.coerceIn(0f, 1f)
        val aRest = (min(1f, 0.86f + 0.14f * glow) * arr * 255f).toInt()

        // Until a new prerender lands after a resize, the old set is drawn scaled by the new radius over the old.
        val fit = g.ro / metal.ro
        stepEchoes(light)
        prepareMarks(metal, cx, cy, light)
        drawEchoes(canvas, g, metal, light, arr, fit)
        canvas.save()
        if (fit != 1f) canvas.scale(fit, fit, cx, cy)
        drawRingAndMarks(canvas, cx, cy, metal, aRest)

        // The metal catches the thread's light where the light is near: soft blobs where the thread meets the full-scale
        // ring, lit through the ring's own alpha (SrcIn) and added to the picture.
        if (lv > 0.02f) {
            val rs = metal.ringSide / 2f
            val blobR = g.ro * (0.16f + 0.22f * lv)
            // The layer is bounded to the blobs' union (one pixel of antialiasing beyond each circle), still inside
            // the ring's square. Everywhere else the layer is clear, and the SrcIn ring draw of a clear dst is clear, so the
            // PLUS composite adds nothing there: the picture is identical, the layer a fraction of the ring's square.
            val bx = min(rs, g.rFs + blobR + 1f)
            val by = min(rs, blobR + 1f)
            canvas.saveLayer(cx - bx, cy - by, cx + bx, cy + by, plusLayer)
            blobPaint.alpha = (255f * min(1f, 0.6f * lv * light.exposure.value) * arr).toInt()
            for (i in 0 until 2) {
                val side = if (i == 0) -1 else 1
                canvas.save()
                canvas.translate(cx + side * g.rFs, cy)
                canvas.scale(blobR, blobR)
                canvas.drawCircle(0f, 0f, 1f, blobPaint)
                canvas.restore()
            }
            canvas.drawBitmap(metal.ring, cx - rs, cy - rs, srcInPaint)
            canvas.restore()
        }
        canvas.restore()

        drawPool(canvas, g, metal, light, pool, fit, arr)
        drawReflection(canvas, g, metal, light, fit, arr)
        drawAxis(canvas, g, light)
    }

    /**
     * The ring, then the wear turning under a fixed light, composited at [aRest]. The reflection draws the same, flipped.
     * Each of the three mark layers is ONE rect whose shader is the mark's bitmap (turned by its local matrix,
     * [prepareMarks]) composed with the fixed shade by `DST_IN`: the same picture the group's `saveLayerAlpha` and the shade's
     * DstIn pass made. The marks lie on three separate rings and never overlap, so the paint's alpha on each equals the
     * group's alpha, and no layer is made, here or inside the water.
     */
    private fun drawRingAndMarks(canvas: Canvas, cx: Float, cy: Float, metal: EmblemMetal, aRest: Int) {
        bitmapPaint.alpha = aRest
        canvas.drawBitmap(metal.ring, cx - metal.ringSide / 2f, cy - metal.ringSide / 2f, bitmapPaint)
        val half = metal.markSide / 2f
        markPaint.alpha = aRest
        for (i in 0 until 3) {
            markPaint.shader = markComposed[i]
            canvas.drawRect(cx - half, cy - half, cx + half, cy + half, markPaint)
        }
    }

    private val markPaint = Paint()
    private val markMatrix = Matrix()
    private val markShaders = arrayOfNulls<BitmapShader>(3)
    private val markComposed = arrayOfNulls<ComposeShader>(3)
    private var marksOf: EmblemMetal? = null
    private var marksCx = Float.NaN
    private var marksCy = Float.NaN

    /**
     * The marks' shaders for this frame. Rebuilt only for a new metal set or placement (the shade's shader is fixed
     * in the square); each frame sets only the three marks' local matrices to their turn, about the bitmap's centre, then
     * placed at the square. Called once a frame, before the metal, the echoes and the water draw.
     */
    private fun prepareMarks(metal: EmblemMetal, cx: Float, cy: Float, light: LuminousLight) {
        val half = metal.markSide / 2f
        if (marksOf !== metal || marksCx != cx || marksCy != cy) {
            marksOf = metal
            marksCx = cx
            marksCy = cy
            val shade = BitmapShader(metal.shade, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(Matrix().apply { setTranslate(cx - half, cy - half) })
            }
            for (i in 0 until 3) {
                val mark = BitmapShader(metal.marks[i], Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                markShaders[i] = mark
                markComposed[i] = ComposeShader(mark, shade, BlendMode.DST_IN)
            }
        }
        for (i in 0 until 3) {
            val deg = if (i == 0) light.kin.angle else light.kin.extraAngles[i - 1]
            markMatrix.setRotate(deg, half, half)
            markMatrix.postTranslate(cx - half, cy - half)
            markShaders[i]?.setLocalMatrix(markMatrix)
        }
    }

    /** Forget every shader that holds a bitmap of the released metal, so its pixels can be freed. */
    fun forgetMetal() {
        marksOf = null
        for (i in 0 until 3) {
            markShaders[i] = null
            markComposed[i] = null
        }
        poolRing = null
        ringShader = null
        poolShader = null
        poolField = null
    }

    private val echoPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /** Each echo's own continuous angle (degrees, wrapped to [0, 360) here), and the source ring's angle at the last frame. */
    private val echoAngle = FloatArray(ECHO_SPIN.size)
    private val echoSource = FloatArray(ECHO_SPIN.size)
    private var echoPrimed = false
    private var echoLight: LuminousLight? = null
    private var echoKin: TurningKinematics? = null

    /**
     * The echo rings, the layer under the metal: very large, defocused, faint arcs above and below the Emblem on a tall stage (near-complete circles on a wide one),
     * each turning slowly by [ECHO_SPIN] times its source ring's per-frame delta (unwrapped across the source's own
     * 360 wrap, so no snap), the direction alternating; the alpha falls with depth and breathes a little with the glow.
     * Plain bitmap draws, no layer. [stepEchoes] advances the angles once a frame; this only draws (the reflection draws them again).
     */
    private fun drawEchoes(canvas: Canvas, g: EmblemGeometry, metal: EmblemMetal, light: LuminousLight, arrival: Float, fit: Float) {
        val k = EmblemMetalRenderer.ECHO_REDUCTION.toFloat()
        val breath = 0.88f + 0.12f * light.ballistics.glow
        for (i in metal.echoes.indices) {
            val echo = metal.echoes[i]
            if (echo.isRecycled) continue
            echoPaint.alpha = (ECHO_ALPHA[i] * breath * arrival * 255f).toInt()
            val half = echo.width * k / 2f * fit
            val yIn = if (i >= ECHO_BAND_FROM) echoBandInner(i, g) else 0f
            if (yIn <= 0f) {
                drawEchoRing(canvas, g, echo, echoAngle[i], fit, k)
                continue
            }
            // Only the arcs above and below the Emblem reach the screen; the middle band between them is the ring's
            // empty bore. Clipped to the two bands, not off the chrome: the look is unchanged, the fill is not paid.
            canvas.save()
            canvas.clipRect(0f, g.cy - half, g.width, g.cy - yIn)
            drawEchoRing(canvas, g, echo, echoAngle[i], fit, k)
            canvas.restore()
            canvas.save()
            canvas.clipRect(0f, g.cy + yIn, g.width, g.cy + half)
            drawEchoRing(canvas, g, echo, echoAngle[i], fit, k)
            canvas.restore()
        }
    }

    private fun drawEchoRing(canvas: Canvas, g: EmblemGeometry, echo: Bitmap, deg: Float, fit: Float, k: Float) {
        val half = echo.width * k / 2f
        canvas.save()
        canvas.rotate(deg, g.cx, g.cy)
        if (fit != 1f) canvas.scale(fit, fit, g.cx, g.cy)
        canvas.translate(g.cx - half, g.cy - half)
        canvas.scale(k, k)
        canvas.drawBitmap(echo, 0f, 0f, echoPaint)
        canvas.restore()
    }

    /**
     * How far above and below the Emblem's centre echo ring [i]'s annulus (its rod, its blur and a pad) first meets the
     * screen's width: the annulus's inner radius at the screen's side, `sqrt(rIn^2 - cx^2)`. 0 when the ring crosses the
     * sides (it shows beside the Emblem as well, so no band is cut).
     */
    private fun echoBandInner(i: Int, g: EmblemGeometry): Float {
        val rIn = (EmblemMetalRenderer.ECHO_RADII[i] * ECHO_INNER_ROD - 3f * EmblemMetalRenderer.ECHO_SIGMA[i]) * g.ro - ECHO_BAND_PAD_PX
        return if (rIn > g.cx) sqrt(rIn * rIn - g.cx * g.cx) else 0f
    }

    /** Advances each echo's angle by its source ring's unwrapped per-frame delta times [ECHO_SPIN], once a frame. */
    private fun stepEchoes(light: LuminousLight) {
        // A new stay's light, or a swap's other turning, is a new source: the first frame steps zero, never the
        // distance between the old source's angle and the new one's.
        if (echoLight !== light || echoKin !== light.kin) {
            echoLight = light
            echoKin = light.kin
            echoPrimed = false
        }
        for (i in echoAngle.indices) {
            val source = if (i == 0) light.kin.angle else light.kin.extraAngles[i - 1]
            var delta = source - echoSource[i]
            if (delta > 180f) delta -= 360f else if (delta < -180f) delta += 360f
            if (echoPrimed) echoAngle[i] = ((echoAngle[i] + delta * ECHO_SPIN[i]) % 360f + 360f) % 360f
            echoSource[i] = source
        }
        echoPrimed = true
    }

    private val reflectFade = Paint().apply { blendMode = BlendMode.DST_IN }
    private var reflectMirror = 0f
    private var reflectReach = 0

    /**
     * Still water below. The Emblem's metal (the echo rings, the ring and the turning marks) is drawn flipped
     * about a waterline just under the outer ring's lowest point, inside ONE layer bounded to the water's strip (the
     * stage's width by the reach, a fifth of the screen), then cut by a vertical alpha ramp (DST_IN) that eases out from
     * 1 at the line to 0 at the reach ([REFLECT_FADE_COLORS]), and composited at [REFLECT_ALPHA]. The reach ends
     * [REFLECT_GAP] of the ring short of the control/lyrics area's live root top (the transport wrapper, where the controls and the
     * verse band begin; [LuminousLight.controlsRootTop]), so it fades before the lyrics; with no room it is clipped shorter or not drawn.
     * The ramp's shader is rebuilt when the waterline changes or the reach moves by more than [REFLECT_REACH_SLACK_PX] (the
     * reach follows the controls' glide, so it changed every frame of it); within that slack the ramp keeps its last extent,
     * which is off by under a few hundredths of the fade's alpha at the strip's last rows.
     */
    private fun drawReflection(canvas: Canvas, g: EmblemGeometry, metal: EmblemMetal, light: LuminousLight, fit: Float, arrival: Float) {
        val mirror = g.cy + REFLECT_MIRROR * g.ro
        val reach = min(REFLECT_REACH * g.ro, light.controlsRootTop - light.stageRootY - REFLECT_GAP * g.ro - mirror).toInt()
        if (reach < 2 || metal.ring.isRecycled) return
        if (reflectMirror != mirror || abs(reach - reflectReach) > REFLECT_REACH_SLACK_PX) {
            reflectMirror = mirror
            reflectReach = reach
            reflectFade.shader = LinearGradient(0f, mirror, 0f, mirror + reach, REFLECT_FADE_COLORS, REFLECT_FADE_AT, Shader.TileMode.CLAMP)
        }
        canvas.saveLayerAlpha(0f, mirror, g.width, mirror + reach, (REFLECT_ALPHA * arrival * 255f).toInt())
        canvas.save()
        canvas.scale(1f, -1f, g.cx, mirror)
        drawEchoes(canvas, g, metal, light, 1f, fit)
        canvas.save()
        if (fit != 1f) canvas.scale(fit, fit, g.cx, g.cy)
        drawRingAndMarks(canvas, g.cx, g.cy, metal, 255)
        canvas.restore()
        canvas.restore()
        canvas.drawRect(0f, mirror, g.width, mirror + reach, reflectFade)
        canvas.restore()
    }

    private val poolPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { blendMode = plus }
    private var poolRing: Bitmap? = null
    private var poolFit = 0f
    private var poolCx = 0f
    private var poolCy = 0f
    private var ringShader: BitmapShader? = null
    private var poolField: Sprite? = null
    private var poolShader: ComposeShader? = null
    private var poolTint = 0

    /**
     * The thread's light pools on the rings. One plain PLUS `drawRect` over the ring's bounds, its shader the ring
     * cut by the 5 dp [pool] field (`SRC_IN`: the field, only where the ring is), tinted with the thread's colour and
     * gained by glow, exposure and [arrival]. The ring's shader is rebuilt only for a new ring bitmap or placement; the
     * ComposeShader (and the field's BitmapShader) for each new field, which is the worker's, about one a tick. The tint is a colour filter, so it holds whether or not
     * the ALPHA_8 field takes the paint's colour inside a ComposeShader. Drawn outside the prerender-fit scale, which the field does not share.
     */
    private fun drawPool(canvas: Canvas, g: EmblemGeometry, metal: EmblemMetal, light: LuminousLight, pool: Sprite?, fit: Float, arrival: Float) {
        val alpha = min(1f, light.ballistics.glow * light.exposure.value) * arrival
        if (pool == null || pool.bitmap.isRecycled || alpha <= 0.004f) return
        val half = metal.ringSide / 2f * fit
        if (poolRing !== metal.ring || poolFit != fit || poolCx != g.cx || poolCy != g.cy) {
            poolRing = metal.ring
            poolFit = fit
            poolCx = g.cx
            poolCy = g.cy
            ringShader = BitmapShader(metal.ring, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(Matrix().apply { setScale(fit, fit); postTranslate(g.cx - half, g.cy - half) })
            }
            poolShader = null
        }
        if (poolShader == null || poolField !== pool) {
            poolField = pool
            val field = BitmapShader(pool.bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(Matrix().apply { setScale(pool.reduction.toFloat(), pool.reduction.toFloat()); postTranslate(pool.left, pool.top) })
            }
            poolShader = ComposeShader(checkNotNull(ringShader), field, BlendMode.SRC_IN)
        }
        val tint = light.colours.mix(light.ballistics.warmth, 1f) or 0xFF000000.toInt()
        if (tint != poolTint) {
            poolTint = tint
            poolPaint.colorFilter = BlendModeColorFilter(tint, BlendMode.SRC_IN)
        }
        poolPaint.shader = poolShader
        poolPaint.alpha = (alpha * 255f + 0.5f).toInt()
        canvas.drawRect(g.cx - half, g.cy - half, g.cx + half, g.cy + half, poolPaint)
    }

    /** The axis runs out through the rings to the ears: a tapered blade, a hairline beyond, a streak and a core at each ear. */
    private fun drawAxis(canvas: Canvas, g: EmblemGeometry, light: LuminousLight) {
        val lv = light.lv
        val s = g.density
        val x0 = g.rFs
        val xe = g.ro * 1.07f
        val t0 = (2.4f + 1.2f * lv) * s
        val t1 = 0.7f * s
        blade.rewind()
        blade.moveTo(x0, -t0 / 2f)
        blade.lineTo(xe, -t1 / 2f)
        blade.lineTo(xe, t1 / 2f)
        blade.lineTo(x0, t0 / 2f)
        blade.close()
        bladeRootPaint.color = light.colours.mix(light.ballistics.warmth, 0.85f)
        bladeGoldPaint.alpha = (255f * min(1f, 0.6f + 0.4f * lv)).toInt()
        val xOut = g.width / 2f + 2f
        for (i in 0 until 2) {
            val dir = if (i == 0) -1 else 1
            canvas.save()
            canvas.translate(g.cx, g.cy)
            canvas.scale(dir.toFloat(), 1f)
            canvas.drawPath(blade, bladeRootPaint)     // the thread's colour at the root
            canvas.drawPath(blade, bladeGoldPaint)     // turning to gold as it reaches the metal
            hairPaint.alpha = (255f * min(1f, 0.6f + 0.3f * lv)).toInt()
            canvas.drawRect(xe, -t1 / 2f, xOut, t1 / 2f, hairPaint)   // beyond the ear, a hairline fading out at the edge
            // The ear's light: a long horizontal streak and a small bright core.
            val sw = g.ro * (0.22f + 0.3f * lv)
            val sh = max(1.4f * s, g.ro * 0.007f)
            streakPaint.alpha = (255f * min(1f, 0.5f + 0.45f * lv)).toInt()
            canvas.save()
            canvas.translate(xe, 0f)
            canvas.scale(sw, sh)
            canvas.drawRect(-1f, -0.5f, 1f, 0.5f, streakPaint)
            canvas.restore()
            val fr = g.ro * (0.035f + 0.05f * lv)
            corePaint.alpha = (255f * min(1f, 0.7f + 0.3f * lv)).toInt()
            canvas.save()
            canvas.translate(xe, 0f)
            canvas.scale(fr, fr)
            canvas.drawCircle(0f, 0f, 1f, corePaint)
            canvas.restore()
            canvas.restore()
        }
    }

    /**
     * Full scale on the inner ring. A lone code at full scale (its FLAG, never a float threshold) sparks where the
     * waveform meets the ring; a passage that keeps reaching it makes the whole ring burn steadily instead.
     */
    fun drawFullScale(canvas: Canvas, g: EmblemGeometry, light: LuminousLight) {
        val fs = light.fullScale
        val s = g.density
        paintStroke.blendMode = plus
        paintStroke.style = Paint.Style.STROKE
        if (fs.hold > 0.01f) {
            val b = min(1f, fs.hold * 1.25f)
            paintStroke.strokeWidth = 12f * s
            paintStroke.color = argbF(0.16f * b, 255, 214, 160)
            canvas.drawCircle(g.cx, g.cy, g.rFs, paintStroke)
            paintStroke.strokeWidth = 2.2f * s
            paintStroke.color = argbF(0.6f * b, 255, 240, 214)
            canvas.drawCircle(g.cx, g.cy, g.rFs, paintStroke)
        }
        val spark = fs.flash * (1f - min(1f, fs.hold * 1.6f))
        if (spark >= 0.01f) {
            val n = light.strands.points
            val k = fs.flashPoint.coerceIn(0, n - 1)
            val dx = light.strands.x[k] - g.cx
            val h = sqrt(max(0f, g.rFs * g.rFs - dx * dx))
            val ang = atan2(-fs.flashSign * h, dx)
            oval.set(g.cx - g.rFs, g.cy - g.rFs, g.cx + g.rFs, g.cy + g.rFs)
            val startDeg = Math.toDegrees((ang - 0.14f).toDouble()).toFloat()
            val sweepDeg = Math.toDegrees(0.28).toFloat()
            paintStroke.strokeWidth = 9f * s
            paintStroke.color = argbF(0.25f * spark, 255, 220, 170)
            canvas.drawArc(oval, startDeg, sweepDeg, false, paintStroke)
            paintStroke.strokeWidth = 3f * s
            paintStroke.color = argbF(0.9f * spark, 255, 244, 222)
            canvas.drawArc(oval, startDeg, sweepDeg, false, paintStroke)
        }
        paintStroke.blendMode = null
    }

    /** Sparks: a hot streak along each one's flight inside a faint glow of its own; white-gold when thrown, cooling to orange-red. */
    fun drawSparks(canvas: Canvas, g: EmblemGeometry, field: SparkField) {
        if (field.size == 0) return
        val s = g.density
        paintStroke.blendMode = plus
        for (i in 0 until field.size) {
            val p = field[i]
            val u = 1f - p.life.coerceIn(0f, 1f)
            val a = p.life * p.life
            val gr = (240f - 150f * u).roundToInt()
            val bl = (190f - 170f * u).roundToInt()
            val tx = p.x - p.vx * 0.06f
            val ty = p.y - p.vy * 0.06f
            paintStroke.strokeWidth = (4.5f - 1.5f * u) * s
            paintStroke.color = argbF(0.22f * a, 255, gr, bl)
            canvas.drawLine(p.x, p.y, tx, ty, paintStroke)
            paintStroke.strokeWidth = (1.7f - 0.7f * u) * s
            paintStroke.color = argbF(min(1f, 1.2f * a), 255, gr, bl)
            canvas.drawLine(p.x, p.y, tx, ty, paintStroke)
        }
        paintStroke.blendMode = null
    }

    companion object {
        /** The echo rings' alphas, nearest first. */
        private val ECHO_ALPHA = floatArrayOf(0.345f, 0.276f, 0.207f)

        /** The reflection's waterline below the Emblem's centre, in outer radii (just under the outer ring's lowest point, 1.03), its greatest reach, its gap above the controls, and its alpha at the line. */
        internal const val REFLECT_MIRROR = 1.04f
        private const val REFLECT_REACH = 0.9f
        internal const val REFLECT_GAP = 0.05f
        private const val REFLECT_ALPHA = 0.55f

        /** The reflection's ramp is not rebuilt for a reach change of this many pixels or fewer. */
        private const val REFLECT_REACH_SLACK_PX = 4

        /** The echo rings from this index (the second) are clipped to the bands where they show. */
        private const val ECHO_BAND_FROM = 1

        /** The echo rod's inner edge in rod radii (0.97, `EmblemMetalRenderer.paintEcho`), and the band's pad in px. */
        private const val ECHO_INNER_ROD = 0.97f
        private const val ECHO_BAND_PAD_PX = 4f

        /** The water's fade, an ease-out (slow at the start): alpha 1 - t squared at [REFLECT_FADE_STEPS] steps down the reach. */
        private const val REFLECT_FADE_STEPS = 8
        private val REFLECT_FADE_AT = FloatArray(REFLECT_FADE_STEPS + 1) { it / REFLECT_FADE_STEPS.toFloat() }
        private val REFLECT_FADE_COLORS = IntArray(REFLECT_FADE_STEPS + 1) {
            val t = it / REFLECT_FADE_STEPS.toFloat()
            (((1f - t * t) * 255f + 0.5f).toInt() shl 24) or 0xFFFFFF
        }

        /** The echo rings' spin, times their source rings' turning (the sign alternates). */
        private val ECHO_SPIN = floatArrayOf(-0.264f, 0.192f, -0.132f)

        fun argbF(a: Float, r: Int, g: Int, b: Int): Int =
            ((a.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 24) or (r.coerceIn(0, 255) shl 16) or
                (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
    }
}


/**
 * The Emblem as a renderer on the stage's shared stack: its geometry, its sparks, its
 * prerendered metal and the drawing of its own parts (the metal and axis; the sparks, thread and full-scale ring). The
 * bloom, the lit mask, the hush and the grain are the stage's.
 */
internal class EmblemRenderer(rng: Random = Random.Default) : StageRenderer {
    val geometry = EmblemGeometry()
    val thrower = EmblemSparkThrower(rng)

    /** The ring of trail stamps and the present line's sprites (its worker starts with the first tick, stops with [release]). */
    val trails = LuminousTrailRing()
    override val look: StageLook<*> = StageLook(geometry, thrower, trails)
    private val painter = EmblemPainter()
    private val thread = LuminousThreadPainter()
    private var metal: EmblemMetal? = null

    /** The metal is installed (the rings' arrival fade targets 1 iff this holds; a state, so the fade is derived, never latched). */
    override var hasMetal by mutableStateOf(false)
        private set

    override fun layout(w: Float, h: Float, density: Float, marginPx: Float, floorPx: Float): Boolean =
        geometry.layout(w, h, density, marginPx, floorPx)

    /** Bumped by [release]: a render that began before it must not install its set afterwards. */
    override var epoch = 0
        private set

    override suspend fun prerender(): Boolean {
        if (geometry.width <= 0f) return false
        val ro = geometry.ro
        val px = geometry.density
        val began = epoch
        val fresh = prerenderOffThread({ began != epoch }, { it.recycle() }) {
            EmblemMetalRenderer.render(ro, px) { ensureActive() }
        } ?: return false
        val old = metal
        metal = fresh
        hasMetal = true
        old?.recycle()   // drawn scaled until now; a frame already recorded holds its own reference
        return true
    }

    override fun release() {
        epoch++
        trails.release(epoch)
        discard()
    }

    override fun discard() {
        metal?.recycle()
        metal = null
        painter.forgetMetal()
        hasMetal = false
    }

    /** Layer 0: the metal at rest, the wear turning, the metal catching the thread, the axis. Skips a released or absent set. */
    fun drawMetal(canvas: Canvas, light: LuminousLight, arrival: Float = 1f) {
        val m = metal
        if (m != null && !m.released && geometry.width > 0f) painter.drawMetal(canvas, geometry, m, light, arrival, trails.present?.fields?.bloomMid)
    }

    /** The crisp light, back to front: the sparks, the trails, the present thread, then full scale. */
    fun drawLights(canvas: Canvas, light: LuminousLight) {
        painter.drawSparks(canvas, geometry, light.kin.sparks)
        thread.drawTrails(canvas, trails, light, TrailLayer.CRISP)
        thread.drawPresent(canvas, trails)
        painter.drawFullScale(canvas, geometry, light)
    }

    override fun drawTrails(canvas: Canvas, light: LuminousLight, layer: TrailLayer) {
        if (geometry.width > 0f) thread.drawTrails(canvas, trails, light, layer)
    }

    override fun maskField(): Sprite? = trails.present?.mask
}

/** The grain tile: a fixed field of triangular noise of about eight levels around mid-grey. */
internal object LuminousGrain {
    /** Generated once (256 x 256). Under an overlay blend it moves each pixel by a fraction of a level; black stays black. */
    fun tile(rng: Random = Random.Default): Bitmap {
        val n = 256
        val px = IntArray(n * n)
        for (i in px.indices) {
            val v = (128f + (rng.nextFloat() + rng.nextFloat() - 1f) * 8f).roundToInt().coerceIn(0, 255)
            px[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        return Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888)
    }

    fun paint(tile: Bitmap): Paint = Paint().apply {
        shader = android.graphics.BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        blendMode = BlendMode.OVERLAY
    }
}

