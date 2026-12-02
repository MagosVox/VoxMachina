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
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.voxmachinaaudio.player.audio.assay.AssayResult
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Rite of the Shared Witness, G1 and G2: a design-review dump, not a proof. Renders the fixtures (the three of the lock and, since
 * Amendment A, a lone-block DSD card and the long-title card) through the production path, `ShareWitnessRenderer.captureCard`
 * (`composeOffscreen`: 1080 px, density 2, font scale 1.15 (Amendment A), bounded pass then unbounded re-measure) then
 * `ShareWitnessRenderer.finishPng` over the default Great Wheel backdrop (G2), and writes the PNGs for the Geometricus and the
 * Regent's eye. G2: each of the five fixtures once with one vivid cover (the deterministic synthetic hue sweep of
 * [ShareWitnessTestRender.vividCover], on the card and lighting the ground) and once with none; plus the SHORTEST card (the minimal
 * bit-perfect card, no tags, no Assay) both ways. The lock names "a card at the 9:16 floor", but no snapshot reaches the floor: at
 * font scale 1.15 the minimal card's content is 1987 px tall, above the 1920 px floor (1080 x 16/9), so the shortest card is
 * dumped in its place. The tallest card is the all-DSP fixture (1080 x 4135). Gated off by default: it
 * runs only when the environment variable `SHARE_RENDER_DUMP_DIR` names an output directory. One file per test, so each stays
 * under 30 s.
 *
 * TA1: renders one fixture per test and writes one PNG; asserts the bytes begin with the PNG signature. TA2: none (a review aid;
 * no listener behaviour). TA3: lock G1.3 and G2.1 (the production render path); no semantic claim is made about the pixels.
 * BITE: none claimed; the geometry, truncation and backdrop proofs live in `ShareWitnessCardLayoutTest`,
 * `ShareWitnessTwoPassHeightTest`, `ShareWitnessFinishPngTest` and `ShareWitnessBackdropCardPixelTest`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h400dp-xhdpi")
class ShareWitnessRenderDump {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val dir: String? = System.getenv("SHARE_RENDER_DUMP_DIR")

    @Before
    fun gate() {
        assumeTrue("SHARE_RENDER_DUMP_DIR not set", !dir.isNullOrBlank())
        rule.setContent { Box {} }   // the compose rule's first content gives the window its lifecycle owners
    }

    private val assay = AssayResult(sealed = true, effectiveBitDepthStrict = 16, integratedLoudnessLufs = -14.0, truePeakDbtp = -1.0)

    private fun fixture(name: String): ShareRenderRequest = when (name) {
        "usb_bitperfect" -> ShareFixtures.request(ShareFixtures.Kind.BIT_PERFECT_MINIMAL, provenance = ShareFixtures.FULL_PROVENANCE, assay = assay)
        // Amendment A: a DSD source gives ONE Source Details block, which keeps half the row.
        "usb_dsd_lone_block" -> ShareFixtures.request(
            ShareFixtures.Kind.USB_ALL_DSP,
            assay = AssayResult(sealed = true, isDsd = true, dsdFormatLabel = "DSD64 / 2.8224 MHz / 1-bit"),
        )
        "usb_long_title" -> ShareFixtures.longIdentityRequest()
        "usb_all_dsp" -> ShareFixtures.request(ShareFixtures.Kind.USB_ALL_DSP)   // the tallest card
        "heretical_penitent" -> ShareFixtures.request(ShareFixtures.Kind.HERETICAL)
        "shortest_minimal" -> ShareFixtures.request(ShareFixtures.Kind.BIT_PERFECT_MINIMAL)   // no tags, no Assay: the shortest card
        else -> error("unknown fixture $name")
    }

    private fun dump(name: String, vivid: Boolean) {
        val cover: Bitmap? = if (vivid) ShareWitnessTestRender.vividCover() else null
        val request = ShareWitnessTestRender.withCover(fixture(name), cover)
        val t0 = System.nanoTime()
        val card = ShareWitnessTestRender.capture(rule.activity, request)
        val w = card.width
        val h = card.height
        val t1 = System.nanoTime()
        val png = ShareWitnessTestRender.finish(card, cover)
        val t2 = System.nanoTime()
        check(png.size > 8 && png[1] == 'P'.code.toByte() && png[2] == 'N'.code.toByte() && png[3] == 'G'.code.toByte()) { "$name is not a PNG" }
        val file = File(File(dir!!).also { it.mkdirs() }, "${name}_${if (vivid) "vivid" else "nocover"}.png")
        file.writeBytes(png)
        println("SHARE_RENDER_DUMP ${file.name} ${w}x$h ${png.size} bytes capture=${(t1 - t0) / 1_000_000} ms finish=${(t2 - t1) / 1_000_000} ms")
    }

    @Test fun usbBitPerfectVivid() = dump("usb_bitperfect", vivid = true)
    @Test fun usbBitPerfectNoCover() = dump("usb_bitperfect", vivid = false)
    @Test fun usbDsdLoneBlockVivid() = dump("usb_dsd_lone_block", vivid = true)
    @Test fun usbDsdLoneBlockNoCover() = dump("usb_dsd_lone_block", vivid = false)
    @Test fun usbLongTitleVivid() = dump("usb_long_title", vivid = true)
    @Test fun usbLongTitleNoCover() = dump("usb_long_title", vivid = false)
    @Test fun usbAllDspTallestVivid() = dump("usb_all_dsp", vivid = true)
    @Test fun usbAllDspTallestNoCover() = dump("usb_all_dsp", vivid = false)
    @Test fun hereticalPenitentVivid() = dump("heretical_penitent", vivid = true)
    @Test fun hereticalPenitentNoCover() = dump("heretical_penitent", vivid = false)
    @Test fun shortestMinimalVivid() = dump("shortest_minimal", vivid = true)
    @Test fun shortestMinimalNoCover() = dump("shortest_minimal", vivid = false)
}
