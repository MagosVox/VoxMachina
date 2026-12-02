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

import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.share.ShareFixtures
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Rite of the Shared Witness, G1, Amendment A: "the on-screen Pipeline Card does not change". The legibility lift (brighter dim
 * text, one weight step up) applies inside the Pipeline Card ONLY when `shareMode` is true.
 *
 * METHOD. The REAL [PipelineCard] with `shareMode = false`, composed at the screen's own scale (density 2, font scale 1.0, never
 * the share host's `SHARE_CARD_FONT_SCALE`), reduce-motion ON so no colour animates. Every Text row's resolved style (colour as ARGB,
 * weight, font size, style, letter spacing) is read from its layout through the semantics action `GetTextLayoutResult` and written as one
 * line "text | argb | weight | size | style | spacing". The golden is `src/test/resources/shared_witness/pipeline_card_screen_<fixture>.txt`.
 *
 * ORIGIN OF THE GOLDEN. The goldens are the screen-mode card's fingerprint; the pre-amendment `RenderPipelineCard.kt` was snapshotted
 * before the Amendment A edit landed, and the diff of the amended file against it is reviewed to show that every changed line is gated on
 * `shareMode` (recorded in the Testificator's report). Regenerate (only for an intended on-screen change, with the Regent's word) by
 * setting `PIPELINE_FINGERPRINT_DUMP_DIR` to the test resources directory.
 *
 * TA1 (what tested): the full style fingerprint of the screen-mode card, per fixture, equals the golden, line for line.
 * TA2 (user-observable): the Pipeline Card on the player screen looks exactly as it did before the share card was made legible.
 * TA3: Amendment A ("the on-screen Pipeline Card must not change"). BITE: a lift applied unconditionally changes at least one colour
 *   alpha or weight and fails the line comparison; each fingerprint is asserted non-empty, and
 *   `ShareWitnessLegibilityTest` proves share mode really does differ (the guard against a golden that no change could fail).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h8000dp-xhdpi")
class PipelineCardScreenModeUnchangedTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Composable
    private fun Card(kind: ShareFixtures.Kind, share: Boolean) {
        val s = ShareFixtures.request(kind).snapshot
        CompositionLocalProvider(
            LocalDensity provides Density(density = 2f, fontScale = 1f),
            LocalVoxDimensions provides VoxDimensions.Default,
        ) {
            MaterialTheme {
                Box(Modifier.width(540.dp)) {
                    PipelineCard(
                        diag = s.diag, source = s.source, render = s.render, device = s.device,
                        resamplerConfig = s.resamplerConfig, convolverRowUiState = s.convolverRowUiState,
                        pipelineCardRowsState = s.pipelineCardRowsState, eq = s.eq, integrity = s.integrity, song = s.song,
                        networkTranscodingVerdict = s.networkTranscodingVerdict, clipCounts = s.clipCounts,
                        shareMode = share,
                    )
                }
            }
        }
    }

    private fun styleOf(node: SemanticsNode): String? {
        val layouts = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        val st = layouts.firstOrNull()?.layoutInput?.style ?: return null
        return listOf(
            TextTruncationProbe.textOf(node).replace("\n", "\\n"),
            "#%08X".format(st.color.toArgb()),
            st.fontWeight?.weight?.toString() ?: "-",
            st.fontSize.toString(),
            st.fontStyle?.toString() ?: "-",
            st.letterSpacing.toString(),
        ).joinToString(" | ")
    }

    private fun fingerprint(kind: ShareFixtures.Kind, share: Boolean): List<String> {
        rule.activityRule.scenario.onActivity { a ->
            Settings.Global.putFloat(a.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
            Settings.Global.putFloat(a.contentResolver, Settings.Global.WINDOW_ANIMATION_SCALE, 0f)
            Settings.Global.putFloat(a.contentResolver, Settings.Global.TRANSITION_ANIMATION_SCALE, 0f)
        }
        rule.setContent { Card(kind, share) }
        rule.waitForIdle()
        return TextTruncationProbe.textNodes(rule).mapNotNull(::styleOf)
    }

    private fun check(kind: ShareFixtures.Kind, name: String) {
        val now = fingerprint(kind, share = false)
        assertTrue("the screen-mode fingerprint of $kind is not empty (${now.size} rows)", now.size > 5)
        val dir = System.getenv("PIPELINE_FINGERPRINT_DUMP_DIR")
        if (!dir.isNullOrBlank()) {
            File(dir, "shared_witness/$name").also { it.parentFile.mkdirs() }.writeText(now.joinToString("\n") + "\n")
            return
        }
        val stream = javaClass.classLoader!!.getResourceAsStream("shared_witness/$name")
        assertNotNull("golden $name is missing", stream)
        val expected = stream!!.bufferedReader().readLines().filter { it.isNotEmpty() }
        assertEquals("the on-screen Pipeline Card ($kind) changed", expected, now)
    }

    @Test fun usbAllDspScreenCardIsUnchanged() = check(ShareFixtures.Kind.USB_ALL_DSP, "pipeline_card_screen_usb_all_dsp.txt")

    @Test fun usbBitPerfectScreenCardIsUnchanged() = check(ShareFixtures.Kind.BIT_PERFECT_MINIMAL, "pipeline_card_screen_usb_bitperfect.txt")

    @Test fun hereticalScreenCardIsUnchanged() = check(ShareFixtures.Kind.HERETICAL, "pipeline_card_screen_heretical.txt")
}
