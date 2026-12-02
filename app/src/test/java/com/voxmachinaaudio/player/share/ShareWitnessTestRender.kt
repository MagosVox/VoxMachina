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

package com.voxmachinaaudio.player.share

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Looper
import kotlinx.coroutines.runBlocking
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Rite of the Shared Witness, G2: the shared helper that runs the whole production path (capture, then finish over the default
 * backdrop; G2.1) for the share pixel tests that read a finished card. It is not the only test code that renders: the Compose-rule
 * tests (`ShareWitnessLegibilityTest`, `ShareWitnessAmendmentATest`, and `ShareWitnessCardLayoutTest` besides its own use of this
 * helper) compose the card in place,
 * `ShareWitnessTwoPassHeightTest` drives `SanctumShareRenderer.composeOffscreen` with its own pump, `ShareWitnessFinishPngTest`
 * and `ShareWitnessFinishHandOffTest` call `finishPng` directly with a substituted backdrop, and `ShareWitnessFinishPngTest`
 * paints its own reference oracle.
 * [capture] runs `ShareWitnessRenderer.captureCard` on a worker while the test thread pumps the main looper (the G1 pump);
 * [finish] runs `ShareWitnessRenderer.finishPng` over the default backdrop; [render] is the two in sequence, as
 * the Activity and the view model run them. Every caller runs under Robolectric with `GraphicsMode.NATIVE`.
 */
internal object ShareWitnessTestRender {

    /** The card's ground, as `ShareWitnessCard.kt` declares it (opaque). */
    val GROUND: Int = 0xFF06070A.toInt()

    /** The card's bitmap for [request], captured on a resumed Activity ([activity]); the caller owns it. */
    fun capture(activity: Context, request: ShareRenderRequest): Bitmap {
        val result = AtomicReference<Bitmap>()
        val error = AtomicReference<Throwable>()
        val worker = thread {
            try { result.set(runBlocking { ShareWitnessRenderer.captureCard(activity, request) }) } catch (t: Throwable) { error.set(t) }
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40)
        while (worker.isAlive && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            Thread.sleep(2)
        }
        error.get()?.let { throw it }
        return result.get() ?: throw AssertionError("the capture did not finish within 40 s")
    }

    /** The PNG of [card] finished over the production backdrop for [cover]. [card] is consumed (finishPng recycles it). */
    fun finish(card: Bitmap, cover: Bitmap?): ByteArray = runBlocking { ShareWitnessRenderer.finishPng(card, cover) }

    /** The decoded PNG of [request]'s card through the whole production path; the snapshot's own cover lights the backdrop. */
    fun render(activity: Context, request: ShareRenderRequest): Bitmap = decode(finish(capture(activity, request), request.snapshot.cover))

    /**
     * As [render], also returning the card layer (a copy of the captured bitmap taken before `finishPng` consumes it): the
     * card's own pixels on its transparent ground, free of the backdrop.
     */
    fun renderWithLayer(activity: Context, request: ShareRenderRequest): Pair<Bitmap, Bitmap> {
        val card = capture(activity, request)
        val layer = card.copy(Bitmap.Config.ARGB_8888, false)
        return decode(finish(card, request.snapshot.cover)) to layer
    }

    fun decode(png: ByteArray): Bitmap =
        BitmapFactory.decodeByteArray(png, 0, png.size) ?: throw AssertionError("not a decodable PNG (${png.size} bytes)")

    /** [request] with [cover] on the card (its art) and therefore under it (the backdrop's light). */
    fun withCover(request: ShareRenderRequest, cover: Bitmap?): ShareRenderRequest =
        ShareRenderRequest(request.snapshot.copy(cover = cover), request.assay, struckAtMillis = request.struckAtMillis)

    /**
     * A deterministic vivid synthetic cover, [side] px square (the prerender's 448 px by default): the hue sweeps 0..330 degrees
     * across, full saturation, lightness 0.5 at the centre row falling to 0.3 at the top and bottom. Opaque.
     */
    fun vividCover(side: Int = 448): Bitmap {
        val px = IntArray(side * side)
        val hsv = FloatArray(3)
        for (y in 0 until side) for (x in 0 until side) {
            hsv[0] = 330f * x / (side - 1)
            hsv[1] = 1f
            hsv[2] = 1f - 0.45f * kotlin.math.abs(y - side / 2f) / (side / 2f)
            px[y * side + x] = Color.HSVToColor(255, hsv)
        }
        return Bitmap.createBitmap(px, side, side, Bitmap.Config.ARGB_8888).copy(Bitmap.Config.ARGB_8888, true)
    }

    /** One solid opaque colour, [side] px square. */
    fun solidCover(colour: Int, side: Int = 448): Bitmap =
        Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply { eraseColor(colour) }

    /** A cover of no pixels at all: every pixel alpha 0 (a transparent PNG's art). */
    fun transparentCover(side: Int = 448): Bitmap =
        Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.TRANSPARENT) }

    /** A partly transparent cover: the vivid sweep, its left half alpha 0 and its bottom quarter alpha 96. */
    fun partlyTransparentCover(side: Int = 448): Bitmap {
        val src = vividCover(side)
        val px = IntArray(side * side)
        src.getPixels(px, 0, side, 0, 0, side, side)
        src.recycle()
        for (y in 0 until side) for (x in 0 until side) {
            val i = y * side + x
            val a = when { x < side / 2 -> 0; y >= side * 3 / 4 -> 96; else -> 255 }
            px[i] = (a shl 24) or (px[i] and 0xFFFFFF)
        }
        return Bitmap.createBitmap(px, side, side, Bitmap.Config.ARGB_8888).copy(Bitmap.Config.ARGB_8888, true)
    }

    /** The first pixel (x, y, ARGB hex) of [bmp] whose alpha is below 255, or null when every pixel is opaque. */
    fun firstNonOpaque(bmp: Bitmap): String? {
        val row = IntArray(bmp.width)
        for (y in 0 until bmp.height) {
            bmp.getPixels(row, 0, bmp.width, 0, y, bmp.width, 1)
            for (x in row.indices) if ((row[x] ushr 24) != 0xFF) return "($x, $y) = #%08X".format(row[x])
        }
        return null
    }
}
