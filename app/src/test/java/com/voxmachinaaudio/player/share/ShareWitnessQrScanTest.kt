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
import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Rite of the Shared Witness, G1, Amendment A: the card's gold QR must scan. The card is rendered through the production
 * `ShareWitnessRenderer.captureCard` then `finishPng` (G2: over the default backdrop), the QR region is cropped from the PNG at its native size on the card (no resampling), and decoded
 * with ZXing's `QRCodeReader` (`TRY_HARDER`, `HybridBinarizer`) after the recipe that reads gold-on-black dots: a pixel is black when
 * r > 90, g > 80 and b < 120 (the gold modules), white otherwise, on a 40 px white quiet zone.
 *
 * TA1 (what tested): decodes the crop of the QR region (the bounding box of the gold pixels in the lower right of the card, below the
 *   Pipeline); asserts the decoded text is exactly the main Play listing URL. The sizes tried (native crop, and 2x, 3x nearest-neighbour
 *   enlargements) are printed; ONLY the native size is asserted.
 * TA2 (user-observable): a listener pointing a phone at the shared picture reaches the Play listing.
 * TA3: Amendment A (the static gold QR at 240 px on the card). BITE: a QR whose modules are too small, too faint or broken fails the decode.
 * The test is NOT weakened to pass: if the native crop does not decode, it fails with the sizes tried.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h400dp-xhdpi")
class ShareWitnessQrScanTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val listing = "https://play.google.com/store/apps/details?id=com.voxmachinaaudio.player"

    /** The finished PNG and the card layer (the captured card before `finishPng`), through the whole production path. */
    private fun render(request: ShareRenderRequest): Pair<Bitmap, Bitmap> = ShareWitnessTestRender.renderWithLayer(rule.activity, request)

    private fun isGold(c: Int, rMin: Int = 90, gMin: Int = 80): Boolean {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return r > rMin && g > gMin && b < 120
    }

    /** G2: an OPAQUE pure-black pixel (on the card layer the transparent ground is 0x00000000, which is not the plate). */
    private fun isQrBlack(c: Int): Boolean = c == 0xFF000000.toInt()

    /**
     * The QR's crop: the bounding box of the QR's pure-black plate (exactly 0xFF000000; the Source Details plate is near-black but not
     * zero) in the lowest 480 px (the QR is centred in the footer).
     * G2 (named amendment): the near cog's teeth and the far cogs now fall in the lowest 480 px of the finished image, so the plate is
     * FOUND on the card layer [layer] (the captured card on its transparent ground) and the crop at those coordinates is CUT from the
     * finished image [card], the picture the listener scans.
     */
    private fun cropQr(card: Bitmap, layer: Bitmap): Bitmap {
        val top = card.height - 480
        val left = 0
        var minX = Int.MAX_VALUE; var minY = Int.MAX_VALUE; var maxX = -1; var maxY = -1
        val row = IntArray(card.width - left)
        for (y in top until layer.height) {
            layer.getPixels(row, 0, row.size, left, y, row.size, 1)
            for (i in row.indices) if (isQrBlack(row[i])) {
                val x = left + i
                if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxY) maxY = y
            }
        }
        assertTrue("the QR's black plate found in the lower right", maxX >= 0)
        return Bitmap.createBitmap(card, minX, minY, maxX - minX + 1, maxY - minY + 1)
    }

    /** [qr] reduced to [size] px square by area averaging (box filter). */
    private fun areaScaled(qr: Bitmap, size: Int): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val sx = qr.width.toDouble() / size
        val sy = qr.height.toDouble() / size
        for (y in 0 until size) for (x in 0 until size) {
            val x0 = (x * sx).toInt(); val x1 = maxOf(x0 + 1, ((x + 1) * sx).toInt().coerceAtMost(qr.width))
            val y0 = (y * sy).toInt(); val y1 = maxOf(y0 + 1, ((y + 1) * sy).toInt().coerceAtMost(qr.height))
            var r = 0; var g = 0; var b = 0; var n = 0
            for (yy in y0 until y1) for (xx in x0 until x1) {
                val c = qr.getPixel(xx, yy); r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF; n++
            }
            out.setPixel(x, y, (0xFF shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n))
        }
        return out
    }

    private fun decode(qr: Bitmap, scale: Int, rMin: Int = 90, gMin: Int = 80): String? {
        val q = 40
        val w = qr.width * scale + 2 * q
        val h = qr.height * scale + 2 * q
        val px = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        for (y in 0 until qr.height) for (x in 0 until qr.width) {
            if (isGold(qr.getPixel(x, y), rMin, gMin)) {
                for (dy in 0 until scale) for (dx in 0 until scale) px[(q + y * scale + dy) * w + q + x * scale + dx] = 0xFF000000.toInt()
            }
        }
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, h, px)))
        return try {
            QRCodeReader().decode(bitmap, mapOf(DecodeHintType.TRY_HARDER to true)).text
        } catch (e: Exception) {
            null
        }
    }

    @Test
    fun theGoldQrOnTheCardDecodesToTheListing() {
        rule.setContent { Box {} }
        val (card, layer) = render(ShareFixtures.request(ShareFixtures.Kind.USB_ALL_DSP))
        assertEquals("the finished image is the card layer's size", layer.height, card.height)
        val qr = cropQr(card, layer)
        File(System.getProperty("java.io.tmpdir"), "qr_crop.png").also { it.parentFile?.mkdirs() }
            .outputStream().use { qr.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val tried = listOf(1, 2, 3).associateWith { decode(qr, it) }
        println("QR crop ${qr.width}x${qr.height}; decoded by scale: $tried")
        // POSITIVE CONTROL: the static asset itself (720 px) must decode with this recipe, so a null above is the card's QR render, not the recipe.
        val asset = BitmapFactory.decodeResource(rule.activity.resources, com.voxmachinaaudio.player.R.drawable.share_qr_play)
        val control = decode(asset, 1)
        println("QR asset ${asset.width}x${asset.height} control: " + (control ?: "NOT DECODED"))
        assertEquals("the recipe decodes the ${asset.width} px asset (positive control)", listing, control)
        assertEquals("the QR plate is 240 px (120 dp) square on the card", 240, qr.width)
        assertEquals("the QR plate is square", qr.width, qr.height)
        assertEquals("QR decoded at the card's native ${qr.width}x${qr.height} px (scales tried: $tried)", listing, tried[1])
    }
}
