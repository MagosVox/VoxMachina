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

import android.graphics.Canvas
import android.graphics.Paint

/**
 * The thread and its trails, on the native canvas: the part of the look BOTH renderers share. It draws SPRITES, never paths. The trails are the stamps of a [LuminousTrailRing], each a
 * textured quad scaled about the renderer's vanishing point and tinted by age; the present thread is the worker's newest
 * sprite, one frame late; the blooms and the wrap are the worker's blurred fields, one tinted quad each. Only what the renderer lends differs: the ring (and with it the thread's shape and the point the
 * trails recede toward). A frame builds no paint, path or bitmap.
 */
internal class LuminousThreadPainter {
    /** Tints a coverage sprite by its colour, and filters a scaled one. */
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    /** The present's crisp sprite is ARGB at scale 1 on whole pixels: drawn as it is. */
    private val presentPaint = Paint()

    /**
     * One [layer] of [ring]'s light. [TrailLayer.CRISP]: the stamps oldest first (so the nearest lie on top), each drawn at
     * its age (it recedes toward the vanishing point and fades; a faint ribbon, the stereo width, under the nearest). Any
     * other layer is the worker's light FIELD: the present strand and the stamps, baked and blurred, tinted and
     * drawn as one bilinear quad.
     */
    fun drawTrails(canvas: Canvas, ring: LuminousTrailRing, light: LuminousLight, layer: TrailLayer) {
        if (layer != TrailLayer.CRISP) {
            val present = ring.present ?: return
            present.of(layer)?.let { drawSprite(canvas, it, light, 0f, 0f, 1f, present.gainOf(layer)) }
            return
        }
        val trailLit = light.exposure.value * TRAIL_GAIN * light.trailGain
        for (i in 0 until ring.stampCount) {
            val s = ring.stampAt(i)
            val a = s.level * trailLit
            s.ribbon?.let { drawSprite(canvas, it, light, s.vx, s.vy, s.scale, a * s.fill * (0.035f + 0.13f * s.lv)) }
            drawSprite(canvas, s.stroke, light, s.vx, s.vy, s.scale, a * (0.11f + 0.24f * s.lv))
        }
    }

    /** The present thread: the worker's newest sprite, a dark keyline carved through the glow, then a crisp line of light inside it. */
    fun drawPresent(canvas: Canvas, ring: LuminousTrailRing) {
        val crisp = ring.present?.crisp ?: return
        if (!crisp.bitmap.isRecycled) canvas.drawBitmap(crisp.bitmap, crisp.left, crisp.top, presentPaint)
    }

    /** One coverage sprite as a quad: placed at its origin, scaled by [scale] about ([vx], [vy]), tinted with the thread's colour at [alpha]. */
    private fun drawSprite(canvas: Canvas, sprite: Sprite, light: LuminousLight, vx: Float, vy: Float, scale: Float, alpha: Float) {
        if (alpha <= MIN_ALPHA || sprite.bitmap.isRecycled) return
        paint.color = light.colours.mix(light.ballistics.warmth, alpha)
        canvas.save()
        canvas.translate(vx, vy)
        canvas.scale(scale, scale)
        canvas.translate(sprite.left - vx, sprite.top - vy)
        if (sprite.reduction != 1) canvas.scale(sprite.reduction.toFloat(), sprite.reduction.toFloat())
        canvas.drawBitmap(sprite.bitmap, 0f, 0f, paint)
        canvas.restore()
    }

    private companion object {
        /** Below this alpha a sprite is not drawn. */
        const val MIN_ALPHA = 0.004f
    }
}
