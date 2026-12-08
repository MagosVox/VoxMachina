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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.doctrine.ModulatedRenderFixtures
import com.voxmachinaaudio.player.share.ShareFixtures
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The DAC stage of the REAL [PipelineCard] names the device alone on the
 * Device row and carries the alt (and, on a PCM render only, the declared depth) on a Mode row.
 *
 * TA1: PCM + chosenBitResolution 24 -> "Alt 2 · 24-bit"; PCM + null -> "Alt 2"; native DSD + 32, modulated DSD + 32, DoP + 24 -> "Alt 2" alone.
 * TA2: a listener reads the opened alt and the depth it declares on their own row, and never a depth on a DSD or DoP session.
 * TA3: the depth prints only on a PCM render, only from chosenBitResolution, never guessed when null; the alt number is the one the
 *   Device row printed before; the Device row no longer carries " · Alt".
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h8000dp-xhdpi")
class PipelineCardModeRowTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val base = ShareFixtures.request(ShareFixtures.Kind.BIT_PERFECT_MINIMAL).snapshot

    /** The text rows of the DAC stage, header excluded, in draw order. */
    private fun dacRows(render: RenderTruth, chosenBitResolution: Int?): List<String> {
        rule.activityRule.scenario.onActivity { a ->
            Settings.Global.putFloat(a.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
            Settings.Global.putFloat(a.contentResolver, Settings.Global.WINDOW_ANIMATION_SCALE, 0f)
            Settings.Global.putFloat(a.contentResolver, Settings.Global.TRANSITION_ANIMATION_SCALE, 0f)
        }
        val s = base
        val device = s.device!!.copy(chosenBitResolution = chosenBitResolution)
        rule.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(density = 2f, fontScale = 1f),
                LocalVoxDimensions provides VoxDimensions.Default,
            ) {
                MaterialTheme {
                    Box(Modifier.width(540.dp)) {
                        PipelineCard(
                            diag = s.diag, source = s.source, render = render, device = device,
                            resamplerConfig = s.resamplerConfig, convolverRowUiState = s.convolverRowUiState,
                            pipelineCardRowsState = s.pipelineCardRowsState, eq = s.eq, integrity = s.integrity, song = s.song,
                            networkTranscodingVerdict = s.networkTranscodingVerdict, clipCounts = s.clipCounts,
                            shareMode = false,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        val texts = TextTruncationProbe.textNodes(rule).map { TextTruncationProbe.textOf(it) }
        val header = texts.indexOf("DAC")
        assertTrue("the DAC stage header is drawn: $texts", header >= 0)
        return texts.drop(header + 1)
    }

    private fun valueAfter(rows: List<String>, label: String): String {
        val i = rows.indexOf(label)
        assertTrue("row $label is drawn in the DAC stage: $rows", i >= 0 && i + 1 < rows.size)
        return rows[i + 1]
    }

    private val pcm get() = base.render as RenderTruth.PcmRender
    private val nativeDsd get() = ModulatedRenderFixtures.nativeDsd()
    private val dop get() = ModulatedRenderFixtures.nativeDsd().copy(transportMode = DsdTransportMode.DOP)
    private val modulated get() = ModulatedRenderFixtures.modulated()

    @Test fun pcmWithDeclaredDepth_modeRowCarriesAltAndDepth() {
        val rows = dacRows(pcm, 24)
        assertEquals("Alt 2 · 24-bit", valueAfter(rows, "Mode"))
    }

    @Test fun pcmWithDeclaredDepthOfSixteen_modeRowCarriesIt() {
        assertEquals("Alt 2 · 16-bit", valueAfter(dacRows(pcm, 16), "Mode"))
    }

    @Test fun pcmWithoutDeclaredDepth_modeRowIsAltAlone() {
        assertEquals("Alt 2", valueAfter(dacRows(pcm, null), "Mode"))
    }

    @Test fun nativeDsdWithThirtyTwo_modeRowIsAltAlone() {
        assertEquals("Alt 2", valueAfter(dacRows(nativeDsd, 32), "Mode"))
    }

    @Test fun modulatedDsdWithThirtyTwo_modeRowIsAltAlone() {
        assertEquals("Alt 2", valueAfter(dacRows(modulated, 32), "Mode"))
    }

    @Test fun dopWithTwentyFour_modeRowIsAltAlone() {
        assertEquals("Alt 2", valueAfter(dacRows(dop, 24), "Mode"))
    }

    private fun assertDeviceNamedAlone(render: RenderTruth, bits: Int) {
        val rows = dacRows(render, bits)
        val device = valueAfter(rows, "Device")
        assertEquals("Test DAC", device)
        assertFalse("the Device row carries no alt: $device", device.contains("Alt"))
        assertTrue("Mode follows Device and precedes Rate: $rows", rows.indexOf("Device") < rows.indexOf("Mode") && rows.indexOf("Mode") < rows.indexOf("Rate"))
    }

    @Test fun deviceRowNamesTheDeviceAlone_pcm() = assertDeviceNamedAlone(pcm, 24)

    @Test fun deviceRowNamesTheDeviceAlone_nativeDsd() = assertDeviceNamedAlone(nativeDsd, 32)

    @Test fun deviceRowNamesTheDeviceAlone_dop() = assertDeviceNamedAlone(dop, 24)

    @Test fun deviceRowNamesTheDeviceAlone_modulated() = assertDeviceNamedAlone(modulated, 32)
}
