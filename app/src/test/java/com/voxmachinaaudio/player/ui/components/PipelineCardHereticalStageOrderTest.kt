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

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The Heretical Pipeline Card lists RESAMPLE and DSP in the order the session runs them, and states a cut room.
 * DECLARED SEAMS: the real [PipelineCard] under Robolectric in a window tall enough to lay out every stage; hand-built snapshots.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h8000dp-xhdpi")
class PipelineCardHereticalStageOrderTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    /** A 44.1 kHz song played at 48 kHz with the equalizer on; [sharing] is -1 for AudioTrack, 0 or 1 for AAudio. */
    private fun resampledWithEq(sharing: Int) = HereticalDiagnosticsSnapshot(
        codec = null, sampleRateHz = 48_000, bitsPerSample = 16, isCodecWitnessed = false, deviceProductName = "Fake", profile = null,
        sourceSampleRateHz = 44_100, resamplerFilterMode = ResamplerFilterMode.MATHEMATICAL,
        eqActive = true, eqBandCount = 5, aaudioSharingMode = sharing,
    )

    private fun show(snapshot: HereticalDiagnosticsSnapshot) {
        rule.setContent {
            CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.Default) {
                MaterialTheme { PipelineCard(diag = HereticalDiagnostics(snapshot)) }
            }
        }
        rule.waitForIdle()
    }

    private fun top(title: String): Float = rule.onNodeWithText(title, useUnmergedTree = true).fetchSemanticsNode().positionInRoot.y

    /**
     * TA1 (what tested): an AudioTrack snapshot (no AAudio sharing mode): the RESAMPLE title is laid out above the DSP title.
     * TA2 (user-observable): the card reads resample, then effects, which is what the listener is hearing.
     * TA3 (semantics): local contract: the card shows stages in signal order.
     */
    @Test
    fun `an AudioTrack session shows RESAMPLE then DSP`() {
        show(resampledWithEq(sharing = -1))
        assertTrue(top("RESAMPLE") < top("DSP"))
    }

    /**
     * TA1 (what tested): an AAudio snapshot (exclusive sharing mode): the DSP title is laid out above the RESAMPLE title.
     * TA2 (user-observable): on the Penitent stream the card keeps effects before resampling, as that stream runs them.
     * TA3 (semantics): local contract: the card shows stages in signal order.
     */
    @Test
    fun `an AAudio session shows DSP then RESAMPLE`() {
        show(resampledWithEq(sharing = 0))
        assertTrue(top("DSP") < top("RESAMPLE"))
    }

    /** An AudioTrack session with a room on: [taps] kept at 48 kHz of a file of [fileFrames] frames at 48 kHz. */
    private fun room(taps: Int, fileFrames: Int) = resampledWithEq(sharing = -1).copy(
        convolverActive = true, convolverIrName = "Hall", convolverIrTaps = taps, convolverIrRateHz = 48_000,
        convolverIrFileFrames = fileFrames, convolverIrFileRateHz = 48_000,
    )

    private fun shows(text: String): Boolean = rule.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /**
     * TA1 (what tested): 65,536 taps kept of a 96,000-frame file at 48 kHz: the card shows "Kept" with "1365 ms of 2000 ms".
     * TA2 (user-observable): a room that was cut says how much of it plays, in the same words as on the USB card.
     * TA3 (semantics): local contract: the cut is stated, never silent.
     */
    @Test
    fun `a cut room shows the Kept row`() {
        show(room(taps = 65_536, fileFrames = 96_000))
        assertTrue(shows("Kept"))
        assertTrue(shows("1365 ms of 2000 ms"))
    }

    /**
     * TA1 (what tested): the whole 48,000-frame file kept: the Convolver row is shown and no "Kept" row.
     * TA2 (user-observable): a room that plays whole carries no cut notice.
     * TA3 (semantics): the same local contract: a cut is stated only where there is one.
     */
    @Test
    fun `a whole room shows no Kept row`() {
        show(room(taps = 48_000, fileFrames = 48_000))
        assertTrue(shows("Convolver"))
        assertTrue(!shows("Kept"))
    }
}
