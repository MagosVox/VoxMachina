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

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Test-only stand-in for [PdfDocument] under Robolectric, whose native PDF writer is absent (a real `PdfDocument` is born
 * "closed" there and `startPage` throws). Each page is a real software [Bitmap] behind the page's [Canvas], so the renderer's
 * own drawing (page chrome, clip, translate, `composeView.draw`) runs for real; `finishPage` folds the page's size and every
 * pixel into one SHA-256, and `writeTo` writes that hex digest as the "document". Equal digests are equal pixels on every page.
 * It records what the renderer drew and judges nothing; both the oracle and production render through it.
 */
@Implements(PdfDocument::class)
class PixelRecordingPdfDocument {

    /**
     * Test-side record of what the renderer drew: every finished page's height, and (only while [keepLastPage] is set) a
     * copy of the last finished page's pixels, so a test can inspect a page the renderer produced. Read [lastPage] after
     * the render; call [reset] before it. The digest the "document" carries is unaffected.
     */
    companion object {
        /**
         * Opt-in per-page hook (Rite of the Kindred Seal G2): called inside `finishPage` with the page's index, its live bitmap
         * and the drawing calls the renderer made on the page's canvas, BEFORE the bitmap is recycled. The hook must copy out
         * only the strips it needs (a full page is about 75 MB) and must not keep the bitmap. Cleared by [reset]; the digest
         * the "document" carries is unaffected, so the oracle sees no difference.
         */
        @Volatile @JvmField var pageHook: ((index: Int, page: Bitmap, calls: List<CanvasCall>) -> Unit)? = null

        @Volatile @JvmField var keepLastPage: Boolean = false
        @Volatile @JvmField var lastPage: Bitmap? = null
        @JvmField val pageHeights: MutableList<Int> = java.util.Collections.synchronizedList(mutableListOf<Int>())

        fun reset(keep: Boolean) {
            keepLastPage = keep
            lastPage?.recycle()
            lastPage = null
            pageHeights.clear()
            pageHook = null
        }
    }

    /** One drawing call the renderer made on a page's canvas. [depth] is the canvas save count at the call (1 = no save open). */
    sealed class CanvasCall {
        abstract val depth: Int
        data class Clip(val rect: RectF, override val depth: Int) : CanvasCall()
        data class Translate(val dx: Float, val dy: Float, override val depth: Int) : CanvasCall()

        /** A `restore` or `restoreToCount`; [depth] is the save count AFTER it. */
        data class Restore(override val depth: Int) : CanvasCall()

        /** A rect, line or path: its geometric bounds, whether the paint strokes, its stroke width and colour. */
        data class Shape(
            val kind: String, val bounds: RectF, val stroke: Boolean, val strokeWidth: Float, val argb: Int, override val depth: Int,
        ) : CanvasCall()

        /** A `drawText` run: the box it occupies (advance by ascent..descent at the baseline) and its colour. */
        data class Text(val text: String, val bounds: RectF, val argb: Int, override val depth: Int) : CanvasCall()

        /** A bitmap draw (the train's metal layers). */
        data class Image(override val depth: Int) : CanvasCall()
    }

    /** A canvas that logs the calls the renderer's own page code makes, then performs them unchanged. */
    private class RecordingCanvas(bitmap: Bitmap) : Canvas(bitmap) {
        val calls = ArrayList<CanvasCall>()
        private fun log(c: CanvasCall) { if (calls.size < 50_000) calls.add(c) }

        override fun clipRect(left: Float, top: Float, right: Float, bottom: Float): Boolean {
            log(CanvasCall.Clip(RectF(left, top, right, bottom), saveCount))
            return super.clipRect(left, top, right, bottom)
        }
        override fun clipRect(left: Int, top: Int, right: Int, bottom: Int): Boolean {
            log(CanvasCall.Clip(RectF(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()), saveCount))
            return super.clipRect(left, top, right, bottom)
        }
        override fun clipRect(rect: RectF): Boolean { log(CanvasCall.Clip(RectF(rect), saveCount)); return super.clipRect(rect) }
        override fun clipRect(rect: Rect): Boolean { log(CanvasCall.Clip(RectF(rect), saveCount)); return super.clipRect(rect) }
        override fun restore() { super.restore(); log(CanvasCall.Restore(saveCount)) }
        override fun restoreToCount(saveCount: Int) { super.restoreToCount(saveCount); log(CanvasCall.Restore(this.saveCount)) }
        override fun translate(dx: Float, dy: Float) { log(CanvasCall.Translate(dx, dy, saveCount)); super.translate(dx, dy) }

        private fun shape(kind: String, b: RectF, p: Paint) =
            log(CanvasCall.Shape(kind, b, p.style != Paint.Style.FILL, p.strokeWidth, p.color, saveCount))

        override fun drawRect(left: Float, top: Float, right: Float, bottom: Float, paint: Paint) {
            shape("rect", RectF(left, top, right, bottom), paint); super.drawRect(left, top, right, bottom, paint)
        }
        override fun drawRect(r: RectF, paint: Paint) { shape("rect", RectF(r), paint); super.drawRect(r, paint) }
        override fun drawRect(r: Rect, paint: Paint) { shape("rect", RectF(r), paint); super.drawRect(r, paint) }
        override fun drawLine(startX: Float, startY: Float, stopX: Float, stopY: Float, paint: Paint) {
            shape("line", RectF(minOf(startX, stopX), minOf(startY, stopY), maxOf(startX, stopX), maxOf(startY, stopY)), paint)
            super.drawLine(startX, startY, stopX, stopY, paint)
        }
        override fun drawLines(pts: FloatArray, offset: Int, count: Int, paint: Paint) {
            var i = offset
            while (i + 3 < offset + count) {
                shape(
                    "line",
                    RectF(minOf(pts[i], pts[i + 2]), minOf(pts[i + 1], pts[i + 3]), maxOf(pts[i], pts[i + 2]), maxOf(pts[i + 1], pts[i + 3])),
                    paint,
                )
                i += 4
            }
            super.drawLines(pts, offset, count, paint)
        }
        override fun drawLines(pts: FloatArray, paint: Paint) { drawLines(pts, 0, pts.size, paint) }
        override fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) {
            shape("circle", RectF(cx - radius, cy - radius, cx + radius, cy + radius), paint); super.drawCircle(cx, cy, radius, paint)
        }
        override fun drawRoundRect(rect: RectF, rx: Float, ry: Float, paint: Paint) { shape("roundrect", RectF(rect), paint); super.drawRoundRect(rect, rx, ry, paint) }
        override fun drawRoundRect(left: Float, top: Float, right: Float, bottom: Float, rx: Float, ry: Float, paint: Paint) {
            shape("roundrect", RectF(left, top, right, bottom), paint); super.drawRoundRect(left, top, right, bottom, rx, ry, paint)
        }
        override fun drawOval(oval: RectF, paint: Paint) { shape("oval", RectF(oval), paint); super.drawOval(oval, paint) }
        override fun drawArc(oval: RectF, startAngle: Float, sweepAngle: Float, useCenter: Boolean, paint: Paint) {
            shape("arc", RectF(oval), paint); super.drawArc(oval, startAngle, sweepAngle, useCenter, paint)
        }
        override fun drawPath(path: Path, paint: Paint) {
            val b = RectF(); path.computeBounds(b, true); shape("path", b, paint); super.drawPath(path, paint)
        }

        private fun text(t: String, x: Float, y: Float, p: Paint) {
            val w = p.measureText(t)
            val left = when (p.textAlign) { Paint.Align.CENTER -> x - w / 2f; Paint.Align.RIGHT -> x - w; else -> x }
            val fm = p.fontMetrics
            log(CanvasCall.Text(t, RectF(left, y + fm.ascent, left + w, y + fm.descent), p.color, saveCount))
        }
        override fun drawText(text: String, x: Float, y: Float, paint: Paint) { text(text, x, y, paint); super.drawText(text, x, y, paint) }
        override fun drawText(text: CharSequence, start: Int, end: Int, x: Float, y: Float, paint: Paint) {
            text(text.subSequence(start, end).toString(), x, y, paint); super.drawText(text, start, end, x, y, paint)
        }
        override fun drawText(text: String, start: Int, end: Int, x: Float, y: Float, paint: Paint) {
            text(text.substring(start, end), x, y, paint); super.drawText(text, start, end, x, y, paint)
        }
        override fun drawText(text: CharArray, index: Int, count: Int, x: Float, y: Float, paint: Paint) {
            text(String(text, index, count), x, y, paint); super.drawText(text, index, count, x, y, paint)
        }

        override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: RectF, paint: Paint?) {
            log(CanvasCall.Image(saveCount)); super.drawBitmap(bitmap, src, dst, paint)
        }
        override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: Rect, paint: Paint?) {
            log(CanvasCall.Image(saveCount)); super.drawBitmap(bitmap, src, dst, paint)
        }
        override fun drawBitmap(bitmap: Bitmap, left: Float, top: Float, paint: Paint?) {
            log(CanvasCall.Image(saveCount))
            super.drawBitmap(bitmap, left, top, paint)
        }
        override fun drawBitmap(bitmap: Bitmap, matrix: Matrix, paint: Paint?) {

            log(CanvasCall.Image(saveCount)); super.drawBitmap(bitmap, matrix, paint)
        }
    }

    private val digest: MessageDigest = MessageDigest.getInstance("SHA-256")
    private var current: Bitmap? = null
    private var currentCanvas: RecordingCanvas? = null
    private var pageIndex = 0

    @Implementation
    fun __constructor__() {
        // the real constructor would create the native document
    }

    @Implementation
    fun startPage(info: PdfDocument.PageInfo): PdfDocument.Page {
        val bitmap = Bitmap.createBitmap(info.pageWidth, info.pageHeight, Bitmap.Config.ARGB_8888)
        current = bitmap
        val ctor = PdfDocument.Page::class.java
            .getDeclaredConstructor(Canvas::class.java, PdfDocument.PageInfo::class.java)
            .apply { isAccessible = true }
        val canvas = RecordingCanvas(bitmap)
        currentCanvas = canvas
        return ctor.newInstance(canvas, info)
    }

    @Implementation
    fun finishPage(page: PdfDocument.Page) {
        val bitmap = checkNotNull(current) { "finishPage without startPage" }
        current = null
        val w = bitmap.width
        val h = bitmap.height
        pageHeights.add(h)
        pageHook?.invoke(pageIndex, bitmap, currentCanvas?.calls ?: emptyList())
        pageIndex++
        currentCanvas = null
        if (keepLastPage) {
            lastPage?.recycle()
            lastPage = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        digest.update("${w}x$h;".toByteArray())
        val rows = 64
        val px = IntArray(w * rows)
        var y = 0
        while (y < h) {
            val n = minOf(rows, h - y)
            bitmap.getPixels(px, 0, w, 0, y, w, n)
            val bytes = ByteBuffer.allocate(w * n * 4).also { it.asIntBuffer().put(px, 0, w * n) }.array()
            digest.update(bytes)
            y += n
        }
        bitmap.recycle()
    }

    @Implementation
    fun writeTo(out: OutputStream) {
        val d = (digest.clone() as MessageDigest).digest()
        out.write(d.joinToString("") { "%02x".format(it) }.toByteArray())
    }

    @Implementation
    fun close() {
        // nothing native to release
    }

    @Implementation
    fun getPages(): List<PdfDocument.PageInfo> = emptyList()
}
