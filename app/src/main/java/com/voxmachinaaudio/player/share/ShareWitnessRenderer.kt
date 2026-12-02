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
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.util.Log
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.voxmachinaaudio.player.ui.components.BarcodeSymbologyDispatch
import com.voxmachinaaudio.player.ui.components.CogMetal
import com.voxmachinaaudio.player.ui.components.CogMetalRenderer
import com.voxmachinaaudio.player.ui.components.FilamentCogPainter
import com.voxmachinaaudio.player.ui.components.FilamentGeometry
import com.voxmachinaaudio.player.ui.components.LuminousLight
import com.voxmachinaaudio.player.ui.components.LuminousPalette
import com.voxmachinaaudio.player.ui.components.LuminousThreadColours
import com.voxmachinaaudio.player.ui.components.LuminousVariant
import com.voxmachinaaudio.player.ui.components.dispatchBarcodeSymbology
import com.voxmachinaaudio.player.ui.components.renderBarcodeGlyph
import com.voxmachinaaudio.player.widget.WidgetBlurHelper
import java.io.ByteArrayOutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * The bitmaps the craft prerenders into the frozen snapshot ([ShareWitnessCraft]),
 * so the Activity's render is composition and a draw, nothing more.
 */
internal object ShareWitnessPrerender {

    /**
     * The barcode's bars and the digits they encode, or null when [raw] is absent or does not encode as a
     * supported 1D symbology (the Charta's own cascade: [dispatchBarcodeSymbology]); the card then shows the
     * plain text row. The bars are one pixel per module (the width asked for is below the code's own, so the
     * writer returns its natural width: modules plus quiet zone, 113 px for EAN-13 and UPC-A); the card draws
     * them at a whole multiple, so every module edge stays hard and the code stays scannable.
     */
    fun barcode(raw: String?): Pair<Bitmap, String>? {
        if (raw.isNullOrBlank()) return null
        val dispatch = dispatchBarcodeSymbology(raw) as? BarcodeSymbologyDispatch.Renderable ?: return null
        return renderBarcodeGlyph(dispatch, barsWidthPx = 1, barsHeightPx = 52) to dispatch.digits
    }

    /**
     * The cover through the app's own image loader, in software (`allowHardware(false)`, the Severed
     * Pointer discipline: a hardware bitmap cannot be drawn into the capture canvas), at the card's 224 px
     * cover size doubled. Null when the track has no art or the load fails.
     */
    suspend fun cover(context: Context, uri: String?): Bitmap? {
        if (uri.isNullOrBlank()) return null
        val request = ImageRequest.Builder(context)
            .data(uri)
            .size(COVER_SIDE_PX)
            .allowHardware(false)
            .build()
        val result = SingletonImageLoader.get(context).execute(request)
        return (result as? SuccessResult)?.image?.toBitmap()
    }

    private const val COVER_SIDE_PX = 448
}

/**
 * The card's render, split at the capture. The Activity captures:
 * [captureCard] composes the card off-screen at the fixed canvas (540 dp = 1080 px, density 2, font scale
 * [SHARE_CARD_FONT_SCALE], 1.15) and draws it into one bitmap of the measured height, on a transparent ground.
 * [SanctumShareRenderer.composeOffscreen] is the only capture path (a live, drawing Activity window). The craft's
 * owner ([ShareWitnessCraft]) finishes: [finishPng] lays the Great Wheel backdrop under the card and encodes the PNG,
 * off the main thread.
 */
internal object ShareWitnessRenderer {

    /**
     * The card of [request], captured onto a transparent ground (the card paints no ground of its own; [finishPng]
     * lays the backdrop under it). [activity] must be a resumed Activity (its window hosts the capture); cancellable
     * while the capture waits for its frame. The caller owns the returned bitmap and hands it to the craft's owner
     * ([ShareWitnessCraft.complete]), which finishes it with [finishPng].
     */
    suspend fun captureCard(activity: Context, request: ShareRenderRequest): Bitmap =
        SanctumShareRenderer.composeOffscreen(
            context = activity,
            widthPx = SHARE_CARD_WIDTH_PX,
            density = Density(density = SHARE_CARD_DENSITY, fontScale = SHARE_CARD_FONT_SCALE),
            content = { ShareWitnessHost(request) },
        ) { composeView, width, height ->
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { composeView.draw(Canvas(it)) }
        }

    /**
     * The PNG bytes of the captured [card] laid over its backdrop, on [Dispatchers.Default] (the main thread does no
     * backdrop work). The [backdrop] is built for exactly the card's width and height and drawn UNDER the card
     * in place (`DST_OVER`); the card then always ends on [Ground] (`DST_OVER` again: a no-op under an opaque
     * backdrop), so every exported pixel is opaque. Any throwable from the backdrop except a cancellation
     * takes the plain path: the card on [Ground] alone, saved as any card; a cancellation is rethrown.
     *
     * Owns [card] from entry and recycles it on every path (success, encode failure, cancellation). [cover] is the
     * snapshot's, never recycled here.
     *
     * @param backdrop the backdrop painter (a test seam); the production painter [paintBackdrop] by default. It
     *   returns a new bitmap of the given size, which this recycles after drawing it.
     */
    suspend fun finishPng(
        card: Bitmap,
        cover: Bitmap?,
        backdrop: suspend (width: Int, height: Int, cover: Bitmap?) -> Bitmap = ::paintBackdrop,
    ): ByteArray = try {
        withContext(Dispatchers.Default) {
            try {
                val layer = backdrop(card.width, card.height, cover)
                try {
                    Canvas(card).drawBitmap(layer, 0f, 0f, Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OVER) })
                } finally {
                    layer.recycle()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w("ShareWitness", "the backdrop could not be painted; the card goes on its plain ground", t)
            }
            // Allocates nothing, so cannot itself fail: the plain ground on the failure path, a no-op under a backdrop.
            Canvas(card).drawColor(Ground.toArgb(), PorterDuff.Mode.DST_OVER)
            ByteArrayOutputStream().use { os ->
                check(card.compress(Bitmap.CompressFormat.PNG, 100, os)) { "PNG encode failed" }
                os.toByteArray()
            }
        }
    } finally {
        card.recycle()
    }

    /**
     * The Great Wheel as a still, a pure function of ([width], [height], [cover]): no thread, no blooms, no sparks, no
     * grain, no randomness (the same cover and size always give the same bitmap). Back to front:
     *  - [Ground], opaque;
     *  - the cover as the stage lights it: scaled to a fixed [COVER_BASE_PX] square, blurred and darkened by
     *    [WidgetBlurHelper.prepare] without the widget's corner mask, and stretched over the whole card as the stage
     *    stretches its lit cover over its box (`LitCover`, `LuminousEffects.kt`, the same `FILTER_BITMAP_FLAG` paint);
     *    then veiled by [Ground] at [COVER_VEIL]; no layer and no veil when there is no cover;
     *  - the four far cogs and the near cog through the unedited [FilamentCogPainter], at the stage's rest: one stock
     *    [LuminousLight] in the [LuminousVariant.FILAMENT_COG] variant (its four far-cog rings), never ticked, so every
     *    angle is 0 and the rim shows the fresh light's tint (warmth 0.2, glow 0); its colours snapped to the cover's
     *    palette by one 60 s step (the easing factor is exactly 1 there), drawn at arrival 1.
     * The palette is [LuminousPalette.fromPixels] over a 64 px copy of the cover, as the stage reads it; no cover or no
     * vivid hue takes [LuminousThreadColours]' defaults (the share path holds no ambient accent).
     *
     * The wheel's size follows `max(width, height)`, as on the stage. Called on [Dispatchers.Default] by [finishPng];
     * the metal render stops at its next phase when the caller is cancelled. The metal, the cover's scaled copy and its
     * lit copy are recycled on every path; on a throw the backdrop bitmap is too. The caller owns the returned bitmap;
     * the cover is never recycled.
     */
    internal suspend fun paintBackdrop(width: Int, height: Int, cover: Bitmap?): Bitmap {
        val context = currentCoroutineContext()
        val palette = cover?.let(::coverPalette)
        var lit: Bitmap? = null
        var metal: CogMetal? = null
        var out: Bitmap? = null
        try {
            if (cover != null) {
                // createScaledBitmap returns its source when the size already matches: never recycle the cover itself.
                val base = Bitmap.createScaledBitmap(cover, COVER_BASE_PX, COVER_BASE_PX, true)
                try {
                    lit = WidgetBlurHelper.prepare(base, 1, 1, maskCorners = false)
                } finally {
                    if (base !== cover) base.recycle()
                }
            }
            context.ensureActive()
            val w = width.toFloat()
            val h = height.toFloat()
            val cog = CogMetalRenderer.render(max(w, h)) { context.ensureActive() }
            metal = cog
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            out = bitmap
            val canvas = Canvas(bitmap)
            canvas.drawColor(Ground.toArgb())
            lit?.let {
                canvas.drawBitmap(it, null, RectF(0f, 0f, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
                // The veil, over the cover layer only, plain SRC_OVER.
                canvas.drawColor(Ground.copy(alpha = COVER_VEIL).toArgb())
            }
            // The card's own density, as the stage lays its geometry out at its composition's density
            // (`LuminousStage.kt:603`); the cog's draw reads only the width and height, never the density.
            val geometry = FilamentGeometry().apply { layout(w, h, SHARE_CARD_DENSITY) }
            val light = LuminousLight().apply {
                selectVariant(LuminousVariant.FILAMENT_COG)
                colours.setTargets(palette)
                colours.step(PALETTE_SNAP_S)
            }
            val painter = FilamentCogPainter()
            painter.drawFarCogs(canvas, geometry, cog, light, arrival = 1f)
            painter.drawCog(canvas, geometry, cog, light, arrival = 1f)
            out = null
            return bitmap
        } finally {
            out?.recycle()
            metal?.recycle()
            lit?.recycle()
        }
    }

    /** The palette's two colours (they tint the cogs; no thread is drawn) from a 64 px copy of [cover], or null (the defaults). */
    private fun coverPalette(cover: Bitmap): IntArray? {
        val small = Bitmap.createScaledBitmap(cover, PALETTE_SIDE_PX, PALETTE_SIDE_PX, true)
        try {
            val pixels = IntArray(small.width * small.height)
            small.getPixels(pixels, 0, small.width, 0, 0, small.width, small.height)
            return LuminousPalette.fromPixels(pixels)
        } finally {
            if (small !== cover) small.recycle()
        }
    }

    /** The cover's fixed square before the blur, so the blur does not depend on the size Coil hands back. */
    private const val COVER_BASE_PX = 256

    /** The palette's copy of the cover, as the stage's 64 x 64 load. */
    private const val PALETTE_SIDE_PX = 64

    /** One colour step this long: `1 - exp(-60 / 0.9)` is exactly 1.0f, so the colours equal their targets. */
    internal const val PALETTE_SNAP_S = 60f

    /**
     * The veil: [Ground] at this alpha over the lit cover, drawn only when a cover
     * layer is. Without the thread the whole cover is lit, brighter than the stage ever shows it; the veil brings it
     * to an ember glow and keeps the section headers legible. Never a change to the text or to the blur's darken.
     */
    private const val COVER_VEIL = 0.45f
}
