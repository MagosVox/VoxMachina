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
import androidx.compose.ui.unit.IntSize
import com.voxmachinaaudio.player.data.lyrics.MainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Luminous Immersion, R68 C3 -- the lit cover's mask sigma. The worker builds a lit mask only while a cover is shown;
 * its blur sigma is `min(box.width, box.height) * MASK_BLUR_FRACTION` of the lit box while a cover (current or previous) is held and 0
 * with none (`LitCovers.sigmaFor`, private, run by reflection), and `LuminousLitBackground` writes it to `light.maskSigmaPx`
 * HERE, where the cover lands (`covers.current = next`), not in a `SideEffect` that nothing re-runs when a cover arrives.
 *
 * TA1: (behavioural) 0 with no cover; 0.035 of the short side with a current cover, whichever side is short; with only a previous one
 *   (mid-crossfade) the same; (structural) in the cover effect, the write follows the assignment of `covers.current` before any
 *   suspension (`fade.snapTo`), is repeated where the old cover leaves, and no `SideEffect` writes it; the disposal zeroes it.
 *   The Compose host that would run the effect under Coil is too heavy for this slice: that part is pinned by source.
 * TA3: R68 C3 ("the first entry of a stay always lights"). NOT covered: the worker's mask.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LuminousLitCoverSigmaTest {

    private fun cls(name: String) = Class.forName("com.voxmachinaaudio.player.ui.components.$name")

    @Test
    fun sigmaIsAFractionOfTheShortSideWhileACoverIsHeld_andZeroWithNone() {
        val covers = cls("LitCovers").getDeclaredConstructor().also { it.isAccessible = true }.newInstance()
        val coverClass = cls("LitCover")
        val make = coverClass.getDeclaredConstructor(Bitmap::class.java).also { it.isAccessible = true }
        fun set(name: String, value: Any?) = covers.javaClass.getDeclaredMethod("set$name", coverClass).also { it.isAccessible = true }.invoke(covers, value)
        val sigmaFor = covers.javaClass.declaredMethods.single { it.name.startsWith("sigmaFor") }.also { it.isAccessible = true }
        fun sigma(w: Int, h: Int) = sigmaFor.invoke(covers, IntSize(w, h).packedValue) as Float

        assertEquals("no cover, no mask", 0f, sigma(1080, 1920), 0f)
        val cover = make.newInstance(Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888))
        set("Current", cover)
        assertEquals(1080 * 0.035f, sigma(1080, 1920), 1e-3f)
        assertEquals("the short side, whichever it is", 1080 * 0.035f, sigma(1920, 1080), 1e-3f)
        set("Previous", cover)
        set("Current", null)
        assertEquals("a crossfade's outgoing cover still wants its mask", 1080 * 0.035f, sigma(1080, 1920), 1e-3f)
        set("Previous", null)
        assertEquals(0f, sigma(1080, 1920), 0f)
    }

    @Test
    fun theSigmaIsWrittenWhereTheCoverLands_notInASideEffect() {
        val fx = MainSource.read("ui/components/LuminousEffects.kt").replace("\r\n", "\n")
        val effect = fx.substringAfter("LaunchedEffect(artworkUri, boxSize, litBlurPx) {").substringBefore("DisposableEffect(light)")
        val landed = effect.indexOf("covers.current = next")
        assertTrue(landed > 0)
        val write = effect.indexOf("light.maskSigmaPx = covers.sigmaFor(boxSize)", landed)
        assertTrue("the write follows the assignment", write > landed)
        assertTrue("and precedes any suspension", write < effect.indexOf("fade.snapTo("))
        assertTrue("and is written again where the old cover leaves", effect.indexOf("light.maskSigmaPx = covers.sigmaFor(boxSize)", effect.indexOf("covers.previous = null")) > 0)
        assertFalse("no SideEffect writes it", Regex("""SideEffect\s*\{[^}]*maskSigmaPx""").containsMatchIn(fx))
        assertTrue("the disposal zeroes it", fx.replace(Regex("""\s+"""), " ").contains("DisposableEffect(light) { onDispose { light.maskSigmaPx = 0f } }"))
    }
}
