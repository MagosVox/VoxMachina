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
import android.graphics.Shader
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * The worker's rasteriser. One [StrandSnapshot] becomes the present line's crisp sprite and, when the tick is a
 * stamp, the stamp's crisp sprites, each in FRESH bitmaps cropped to the strand's real bounds plus the stroke pad
 * (software canvas, on the worker thread; it reads only the snapshot and the stamps' immutable strands). The geometry is
 * the strand's own: the thread smoothed through the points with quadratic midpoints, the stereo ribbon, and the
 * present's min/max band (all at scale 1: a stamp is scaled about its vanishing point when drawn).
 *
 * It also bakes the light FIELDS of the tick: for each bloom and the lit mask (the Cog's wrap is the wide bloom again), the present strand and
 * the live stamps (at their ages, on every [BLOOM_EVERY]th and [MASK_EVERY]th) are drawn as coverage at low resolution,
 * then blurred with [StackBlurKernel] at the layer's own sigma ([CogMetalRenderer.stackRadius]) and, where the renderer
 * fades its light at the stage's sides, faded there. The blurs the GPU ran every frame are done here once a tick.
 * Coverage-only bitmaps are ALPHA_8, tinted at draw time with the thread's colour; the weights (the band, ribbon and
 * stroke alphas, the gains) are baked into the coverage. The crisp ARGB sprite carries the dark keylines.
 *
 * The crisp sprite ([crispFrame]), the stamps ([stampFrame]) and the fields ([fieldFrame]) are three jobs for three threads, each its own [Job] of its own paths.
 */
internal object LuminousTrailRaster {
    /** The pad beyond a stroke's half width: antialiasing and the bilinear draw's footprint. */
    private const val EDGE_PAD = 2f

    /** The weakest alpha a light-field record is worth drawing at. */
    private const val MIN_ALPHA = 0.004f

    /** The most pixels a light field holds; a tall box (an excited waveform) raises the field's reduction until it fits. Not the fine (2 dp) field, always at 1/2. */
    internal const val FIELD_MAX_PX = 150_000

    /**
     * The cap loop's reduction never exceeds this. An infinite box would otherwise double the reduction to 0 and spin the lane
     * thread; a finite box still over [FIELD_MAX_PX] at the bound (above about 6e8 px squared, unreachable on any stage) is
     * baked at the bound, over the cap.
     */
    internal const val FIELD_MAX_REDUCTION = 64

    /** Thread A: the present's crisp sprite; any bitmap made before a failure is freed and the failure rethrown. */
    fun crispFrame(snap: StrandSnapshot): TrailFrame {
        val job = Job(snap)
        try {
            val crisp = job.sprite(job.px0, job.py0, job.px1, job.py1, job.crispPad, 1, Bitmap.Config.ARGB_8888, edgeFade = true) { job.crisp(it) }
            return TrailFrame(snap.epoch, crisp, null, null)
        } catch (e: Throwable) {
            job.made.forEach { it.recycle() }
            throw e
        }
    }

    /** Thread C: the stamp's sprites for [snap], a stamp tick; any bitmap made before a failure is freed and the failure rethrown. */
    fun stampFrame(snap: StrandSnapshot): TrailFrame {
        val job = Job(snap)
        try {
            return TrailFrame(snap.epoch, null, null, job.stamp())
        } catch (e: Throwable) {
            job.made.forEach { it.recycle() }
            throw e
        }
    }

    /** Thread B: the light fields of [snap]; any bitmap made before a failure is freed and the failure rethrown. */
    fun fieldFrame(snap: StrandSnapshot): TrailFrame {
        val job = Job(snap)
        try {
            val d = snap.density
            val fine = job.field(LUMINOUS_BLOOM_RADIUS_DP[0] * d, 2, BLOOM_EVERY, BLOOM_GAIN[0] * BLOOM_ENERGY, BLOOM_FATTEN, capped = false)
            val mid = job.field(LUMINOUS_BLOOM_RADIUS_DP[1] * d, 4, BLOOM_EVERY, BLOOM_GAIN[1] * BLOOM_ENERGY, BLOOM_FATTEN)
            val wide = job.field(LUMINOUS_BLOOM_RADIUS_DP[2] * d, 8, BLOOM_EVERY, (0.35f + 0.25f * snap.glow) * BLOOM_ENERGY, BLOOM_FATTEN)
            val mask = if (snap.maskSigmaPx > 0f) {
                job.field(snap.maskSigmaPx, 8, MASK_EVERY, MASK_GAIN * (1f - 0.6f * snap.hush), MASK_FATTEN)
            } else {
                null
            }
            return TrailFrame(snap.epoch, null, LightFields(fine, mid, wide, (0.12f + 0.2f * snap.glow) / (0.35f + 0.25f * snap.glow), mask), null)
        } catch (e: Throwable) {
            job.made.forEach { it.recycle() }
            throw e
        }
    }

    private fun strandPath(path: Path, x: FloatArray, y: FloatArray) {
        val n = x.size
        path.moveTo(x[0], y[0])
        for (j in 1 until n - 1) path.quadTo(x[j], y[j], (x[j] + x[j + 1]) / 2f, (y[j] + y[j + 1]) / 2f)
        path.lineTo(x[n - 1], y[n - 1])
    }

    private fun ribbonPath(path: Path, x: FloatArray, y: FloatArray, t: FloatArray) {
        val n = x.size
        path.moveTo(x[0], y[0] - t[0])
        for (k in 1 until n) path.lineTo(x[k], y[k] - t[k])
        for (k in n - 1 downTo 0) path.lineTo(x[k], y[k] + t[k])
        path.close()
    }

    private class Job(val s: StrandSnapshot) {
        val made = ArrayList<Bitmap>(12)
        private val strand = Path()
        private val ribbon = Path()
        private val band = Path()
        private val stampStrands = arrayOfNulls<Path>(s.viewCount)
        private val stampRibbons = arrayOfNulls<Path>(s.viewCount)
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        /** The present strand's box (the ribbon and the band included) at scale 1. */
        var px0 = Float.MAX_VALUE
        var px1 = -Float.MAX_VALUE
        var py0 = Float.MAX_VALUE
        var py1 = -Float.MAX_VALUE

        /** The centre line's own extent (a quadratic smoothing stays inside its points' hull); the stamp's stroke sprite is boxed to it. */
        private var sx0 = Float.MAX_VALUE
        private var sx1 = -Float.MAX_VALUE
        private var sy0 = Float.MAX_VALUE
        private var sy1 = -Float.MAX_VALUE

        private val line = (1f + 1.2f * s.lv) * s.density
        val crispPad = (5.5f + 2f * s.lv) * s.density / 2f + EDGE_PAD

        init {
            val n = s.points
            strandPath(strand, s.x, s.y)
            ribbonPath(ribbon, s.x, s.y, s.t)
            band.moveTo(s.x[0], s.hi[0])
            for (k in 1 until n) band.lineTo(s.x[k], s.hi[k])
            for (k in n - 1 downTo 0) band.lineTo(s.x[k], s.lo[k])
            band.close()
            for (k in 0 until n) {
                px0 = min(px0, s.x[k])
                px1 = max(px1, s.x[k])
                sx0 = min(sx0, s.x[k])
                sx1 = max(sx1, s.x[k])
                sy0 = min(sy0, s.y[k])
                sy1 = max(sy1, s.y[k])
                py0 = min(py0, min(s.y[k] - s.t[k], s.hi[k]))
                py1 = max(py1, max(s.y[k] + s.t[k], s.lo[k]))
            }
        }

        /**
         * A sprite of the box ([x0], [y0]) to ([x1], [y1]) plus [pad], at [reduction] stage pixels to a pixel, its origin
         * aligned to that grid; [draw] paints it in stage pixels, and [edgeFade] then fades the renderer's sides out of it.
         */
        fun sprite(
            x0: Float,
            y0: Float,
            x1: Float,
            y1: Float,
            pad: Float,
            reduction: Int,
            config: Bitmap.Config,
            edgeFade: Boolean,
            draw: (Canvas) -> Unit,
        ): Sprite {
            val left = floor((x0 - pad) / reduction) * reduction
            val top = floor((y0 - pad) / reduction) * reduction
            val w = max(1, ceil((x1 + pad - left) / reduction).toInt())
            val h = max(1, ceil((y1 + pad - top) / reduction).toInt())
            val bitmap = Bitmap.createBitmap(w, h, config)
            made.add(bitmap)
            val canvas = Canvas(bitmap)
            canvas.scale(1f / reduction, 1f / reduction)
            canvas.translate(-left, -top)
            draw(canvas)
            if (edgeFade && s.edgeFadePx > 0f) fadeSides(canvas, top, top + h * reduction)
            return Sprite(bitmap, left, top, reduction)
        }

        /** Erases the stage's sides (the Cog's "thread emerges from the dark", baked in place of the group that erased it per frame). */
        private fun fadeSides(c: Canvas, top: Float, bottom: Float) {
            val f = s.edgeFadePx
            val wStage = s.stageWidthPx
            val opaque = 0xFF000000.toInt()
            val erase = Paint().apply { blendMode = BlendMode.DST_OUT }
            erase.shader = LinearGradient(0f, 0f, f, 0f, opaque, 0, Shader.TileMode.CLAMP)
            c.drawRect(0f, top, f, bottom, erase)
            erase.shader = LinearGradient(wStage - f, 0f, wStage, 0f, 0, opaque, Shader.TileMode.CLAMP)
            c.drawRect(wStage - f, top, wStage, bottom, erase)
        }

        /** The present's crisp light: slot 0's band, ribbon and strand as the trails drew it, then the dark keylines and the line of light. */
        fun crisp(c: Canvas) {
            val a = s.exposure * TRAIL_GAIN
            val lv = s.lv
            if (s.bandArea > 1f) {
                fill.color = argb(a * (0.22f + 0.2f * lv))
                c.drawPath(band, fill)
            }
            fill.color = argb(a * (0.035f + 0.13f * lv))
            c.drawPath(ribbon, fill)
            stroke.strokeWidth = line
            stroke.color = argb(a * (0.11f + 0.24f * lv))
            c.drawPath(strand, stroke)
            stroke.color = keyline(0.55f)
            stroke.strokeWidth = (5.5f + 2f * lv) * s.density
            c.drawPath(strand, stroke)
            stroke.color = keyline(0.5f)
            stroke.strokeWidth = (2.6f + 1f * lv) * s.density
            c.drawPath(strand, stroke)
            stroke.color = argb(0.55f + 0.4f * lv)
            stroke.strokeWidth = (1.1f + 0.5f * lv) * s.density
            c.drawPath(strand, stroke)
        }

        private fun strandOf(i: Int): Path {
            val v = checkNotNull(s.views[i])
            return stampStrands[i] ?: Path().also {
                strandPath(it, v.x, v.y)
                stampStrands[i] = it
            }
        }

        private fun ribbonOf(i: Int): Path {
            val v = checkNotNull(s.views[i])
            return stampRibbons[i] ?: Path().also {
                ribbonPath(it, v.x, v.y, v.t)
                stampRibbons[i] = it
            }
        }

        /** One strand's coverage into a field: the band (the present only), the ribbon and the strand widened by [fatten], each at its own weight times [alpha]. */
        private fun record(c: Canvas, strandP: Path, ribbonP: Path, lv: Float, ribbonShare: Float, alpha: Float, fatten: Float, withBand: Boolean) {
            if (withBand && s.bandArea > 1f) {
                fill.color = coverage(alpha * (0.22f + 0.2f * lv))
                c.drawPath(band, fill)
            }
            fill.color = coverage(alpha * ribbonShare * (0.035f + 0.13f * lv))
            c.drawPath(ribbonP, fill)
            stroke.strokeWidth = (1f + 1.2f * lv) * s.density * fatten
            stroke.color = coverage(alpha * (0.11f + 0.24f * lv))
            c.drawPath(strandP, stroke)
        }

        /**
         * One light field: the present and the stamps that carry this field (every [every]th by seq), baked at [gain],
         * blurred at [sigmaPx] stage pixels. Its box is the union of what it draws, scaled as it draws it, plus the blur's pad.
         * [reduction] is the least, doubled while a [capped] box would exceed [FIELD_MAX_PX] and the reduction is under
         * [FIELD_MAX_REDUCTION] (the fine field is not); the sprite maps to the same stage rect from its origin and reduction.
         */
        fun field(sigmaPx: Float, reduction: Int, every: Int, gain: Float, fatten: Float, capped: Boolean = true): Sprite {
            val lit = s.exposure * gain
            val trailLit = lit * s.trailGain
            var x0 = px0
            var x1 = px1
            var y0 = py0
            var y1 = py1
            for (i in 0 until s.viewCount) {
                val v = checkNotNull(s.views[i])
                if (v.seq % every != 0 || s.viewLevel[i] * trailLit <= MIN_ALPHA) continue
                val k = s.viewScale[i]
                x0 = min(x0, v.vx + (v.minX - v.vx) * k)
                x1 = max(x1, v.vx + (v.maxX - v.vx) * k)
                y0 = min(y0, v.vy + (v.minY - v.vy) * k)
                y1 = max(y1, v.vy + (v.maxY - v.vy) * k)
            }
            val pad = cropPadPx(sigmaPx, blurGridPx(sigmaPx), (1f + 1.2f) * s.density * fatten / 2f)
            var k = reduction
            // The reduction is bounded: an INFINITE box would otherwise double `k` to 0 and spin this lane thread forever (a NaN
            // box compares false and exits). A finite box still over the cap at the bound is baked at the bound, over the cap.
            while (capped && k < FIELD_MAX_REDUCTION && (x1 - x0 + 2f * pad) * (y1 - y0 + 2f * pad) / (k.toFloat() * k) > FIELD_MAX_PX) k *= 2
            val sp = sprite(x0, y0, x1, y1, pad, k, Bitmap.Config.ALPHA_8, edgeFade = false) { c ->
                for (i in 0 until s.viewCount) {
                    val v = checkNotNull(s.views[i])
                    val a = s.viewLevel[i] * trailLit
                    if (v.seq % every != 0 || a <= MIN_ALPHA) continue
                    c.save()
                    c.translate(v.vx, v.vy)
                    c.scale(s.viewScale[i], s.viewScale[i])
                    c.translate(-v.vx, -v.vy)
                    record(c, strandOf(i), ribbonOf(i), v.lv, s.viewFill[i], a, fatten, withBand = false)
                    c.restore()
                }
                record(c, strand, ribbon, s.lv, 1f, lit, fatten, withBand = true)
            }
            blur(sp, sigmaPx)
            return sp
        }

        /** Blurs a field in place with the one-channel stack kernel, its radius [sigmaPx] stage pixels at the field's own reduction, and fades the stage's sides out of it in the same pass. */
        private fun blur(sp: Sprite, sigmaPx: Float) {
            val bitmap = sp.bitmap
            val w = bitmap.width
            val rowBytes = bitmap.rowBytes
            val bytes = ByteArray(rowBytes * bitmap.height)
            bitmap.copyPixelsToBuffer(ByteBuffer.wrap(bytes))
            val f = s.edgeFadePx
            val gain = if (f > 0f) {
                FloatArray(w) { x ->
                    val xs = sp.left + (x + 0.5f) * sp.reduction
                    min(1f, min(xs / f, (s.stageWidthPx - xs) / f)).coerceAtLeast(0f)
                }
            } else {
                null
            }
            StackBlurKernel.blurAlpha(bytes, w, bitmap.height, rowBytes, CogMetalRenderer.stackRadius(sigmaPx / sp.reduction), gain)
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
        }

        /** The stamp: the crisp stroke and the ribbon as coverage at full weight (their alphas are applied at draw), and the strand kept for the fields. */
        fun stamp(): TrailStamp {
            val strokeSprite = sprite(sx0, sy0, sx1, sy1, line / 2f + EDGE_PAD, 1, Bitmap.Config.ALPHA_8, edgeFade = true) { c ->
                stroke.strokeWidth = line
                stroke.color = coverage(1f)
                c.drawPath(strand, stroke)
            }
            val ribbonSprite = sprite(px0, py0, px1, py1, EDGE_PAD, 1, Bitmap.Config.ALPHA_8, edgeFade = true) { c ->
                fill.color = coverage(1f)
                c.drawPath(ribbon, fill)
            }
            return TrailStamp(
                s.stampSeq, s.streamEpoch, s.audio, s.lv, s.ribbonArea, s.pathLength, s.vx, s.vy,
                s.x.copyOf(), s.y.copyOf(), s.t.copyOf(), px0, px1, py0, py1,
                strokeSprite, ribbonSprite,
            )
        }

        private fun argb(alpha: Float): Int = alphaBits(alpha) or s.rgb

        private fun keyline(alpha: Float): Int = alphaBits(alpha) or KEYLINE_RGB

        /** An ALPHA_8 canvas reads only the colour's alpha. */
        private fun coverage(alpha: Float): Int = alphaBits(alpha)

        private fun alphaBits(alpha: Float): Int = ((alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt()) shl 24
    }

    /** The dark keyline's colour (4, 5, 8), as the present thread has always carved it. */
    private const val KEYLINE_RGB = (4 shl 16) or (5 shl 8) or 8
}
