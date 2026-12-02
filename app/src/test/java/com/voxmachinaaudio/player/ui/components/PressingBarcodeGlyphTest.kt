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

import com.google.zxing.BarcodeFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [dispatchBarcodeSymbology] — the pure, Android/Bitmap-free
 * validation cascade backing the Charta Obscura's barcode glyph
 * (Rite of the Marked Pressing — Gate 2, "Barcode glyph").
 *
 * Covers the campaign doc's validation cascade exactly:
 *  - strip spaces/hyphens to digits-only;
 *  - dispatch by digit-count: 13 → EAN-13, 12 → UPC-A, 8 → EAN-8;
 *  - a checksum pre-flight (actually invoking the ZXing writer) beyond mere
 *    length-dispatch — a well-formed-length-but-bad-checksum string still degrades;
 *  - any failure (wrong length, non-numeric residue, bad checksum — the "tagger
 *    stuffed a catalog number into BARCODE" field case) yields [BarcodeSymbologyDispatch.Degrade],
 *    never a fabricated/invalid glyph. No exception ever escapes this function.
 *
 * Real UPC/EAN codes used below are well-known / commonly cited retail examples with
 * valid check digits (verified against the standard mod-10 UPC/EAN checksum).
 */
class PressingBarcodeGlyphTest {

    @Test
    fun `13 digit valid EAN-13 dispatches to EAN_13 renderable`() {
        // "5901234123457" is the canonical EAN-13 checksum-example code.
        val result = dispatchBarcodeSymbology("5901234123457")
        assertTrue(result is BarcodeSymbologyDispatch.Renderable)
        val renderable = result as BarcodeSymbologyDispatch.Renderable
        assertEquals(BarcodeFormat.EAN_13, renderable.format)
        assertEquals("5901234123457", renderable.digits)
    }

    @Test
    fun `12 digit valid UPC-A dispatches to UPC_A renderable`() {
        // "036000291452" is a well-known valid UPC-A (Kleenex box, commonly cited).
        val result = dispatchBarcodeSymbology("036000291452")
        assertTrue(result is BarcodeSymbologyDispatch.Renderable)
        val renderable = result as BarcodeSymbologyDispatch.Renderable
        assertEquals(BarcodeFormat.UPC_A, renderable.format)
        assertEquals("036000291452", renderable.digits)
    }

    @Test
    fun `8 digit valid EAN-8 dispatches to EAN_8 renderable`() {
        // "96385074" is a valid EAN-8 (checksum-correct).
        val result = dispatchBarcodeSymbology("96385074")
        assertTrue(result is BarcodeSymbologyDispatch.Renderable)
        val renderable = result as BarcodeSymbologyDispatch.Renderable
        assertEquals(BarcodeFormat.EAN_8, renderable.format)
        assertEquals("96385074", renderable.digits)
    }

    @Test
    fun `spaces and hyphens are stripped before length dispatch`() {
        // Same digits as the EAN-13 case above, formatted the way a tag might present it.
        val result = dispatchBarcodeSymbology("590-1234-123457")
        assertTrue(result is BarcodeSymbologyDispatch.Renderable)
        val renderable = result as BarcodeSymbologyDispatch.Renderable
        assertEquals(BarcodeFormat.EAN_13, renderable.format)
        assertEquals("5901234123457", renderable.digits)
    }

    @Test
    fun `wrong length degrades (catalog number stuffed into BARCODE field case)`() {
        // Neither 13, 12, nor 8 digits — the field-evidenced "tagger stuffed a catalog
        // number into BARCODE" shape the campaign doc names explicitly.
        assertEquals(BarcodeSymbologyDispatch.Degrade, dispatchBarcodeSymbology("CAT-00931"))
    }

    @Test
    fun `non-numeric junk degrades`() {
        assertEquals(BarcodeSymbologyDispatch.Degrade, dispatchBarcodeSymbology("not-a-barcode-at-all"))
    }

    @Test
    fun `blank string degrades`() {
        assertEquals(BarcodeSymbologyDispatch.Degrade, dispatchBarcodeSymbology(""))
    }

    @Test
    fun `13 digits with an incorrect check digit degrades — checksum pre-flight, not length-only`() {
        // Same 13 digits as the valid EAN-13 case above, but with the final check digit
        // flipped (457 -> 458) — right length, wrong checksum. Must NOT render an
        // invalid glyph; must degrade to the text-row path.
        assertEquals(BarcodeSymbologyDispatch.Degrade, dispatchBarcodeSymbology("5901234123458"))
    }

    @Test
    fun `12 digits with an incorrect check digit degrades`() {
        val result = dispatchBarcodeSymbology("036000291453")
        assertEquals(BarcodeSymbologyDispatch.Degrade, result)
    }

    @Test
    fun `8 digits with an incorrect check digit degrades`() {
        assertEquals(BarcodeSymbologyDispatch.Degrade, dispatchBarcodeSymbology("96385075"))
    }

    // ── isBarcodeWidthScannable — the container-too-narrow degrade decision ──
    // (Veritas [P0] fixup, 2026-07-07: extracted from the BoxWithConstraints body so the
    // degrade boundary is JVM-testable without the broken createComposeRule harness.)

    @Test
    fun `width below MIN_SCANNABLE_WIDTH_DP floor is not scannable (degrades)`() {
        assertEquals(false, isBarcodeWidthScannable(119))
    }

    @Test
    fun `width exactly at MIN_SCANNABLE_WIDTH_DP floor is scannable`() {
        assertEquals(true, isBarcodeWidthScannable(120))
    }

    @Test
    fun `width above MIN_SCANNABLE_WIDTH_DP floor is scannable`() {
        assertEquals(true, isBarcodeWidthScannable(200))
    }

    @Test
    fun `no exception ever escapes for arbitrary junk input`() {
        val inputs = listOf(
            "", " ", "----", "1".repeat(50), "abc-def-ghi", "12345678901234567890",
            "0000000000000", "999999999999999",
        )
        for (input in inputs) {
            // Must not throw — the whole point of the dispatch function is to never let
            // a ZXing exception escape to the composable.
            dispatchBarcodeSymbology(input)
        }
    }
}
