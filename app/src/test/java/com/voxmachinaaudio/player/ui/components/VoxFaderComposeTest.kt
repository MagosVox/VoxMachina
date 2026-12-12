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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * [VoxFader] moves, snaps and gates like the Material slider it wraps, and keeps that slider's progress semantics.
 *
 * TA1: a click and a drag change the value, a stepped fader lands only on a step position, a disabled fader reports
 *   not enabled and never changes or calls back, and the progress range reports the value range, the current
 *   value and the step count. TA2: the oracles (0.5 at a 0.6 tap with 3 steps, the 0..1 range) are written here.
 *   NOT covered: rendered pixels (window capture is unavailable under Robolectric here).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoxFaderComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private var current by mutableFloatStateOf(0f)
    private val changes = mutableIntStateOf(0)

    private fun show(initial: Float, enabled: Boolean = true, steps: Int = 0, range: ClosedFloatingPointRange<Float> = 0f..1f) {
        current = initial
        changes.intValue = 0
        rule.setContent {
            MaterialTheme {
                Box(Modifier.background(Color.Black).padding(8.dp)) {
                    VoxFader(
                        value = current,
                        onValueChange = { current = it; changes.intValue++ },
                        modifier = Modifier.fillMaxWidth().testTag("fader"),
                        enabled = enabled,
                        valueRange = range,
                        steps = steps,
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun tapAt(fraction: Float) {
        rule.onNodeWithTag("fader").performTouchInput { click(Offset(width * fraction, centerY)) }
        rule.waitForIdle()
    }

    @Test
    fun clickMovesTheValueToTheTappedPosition() {
        show(initial = 0f)
        tapAt(0.75f)
        assertTrue("value $current after a tap at 75%", current in 0.6f..0.9f)
        assertTrue(changes.intValue >= 1)
    }

    @Test
    fun dragRightCarriesTheValueToTheMaximum() {
        show(initial = 0f)
        rule.onNodeWithTag("fader").performTouchInput { swipeRight() }
        rule.waitForIdle()
        assertEquals(1f, current, 0.02f)
    }

    @Test
    fun steppedFaderSnapsToAStepPosition() {
        show(initial = 0f, steps = 3)
        tapAt(0.6f)
        assertEquals("nearest of 0, 0.25, 0.5, 0.75, 1", 0.5f, current, 1e-4f)
        val positions = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)
        rule.onNodeWithTag("fader").performTouchInput { swipeRight() }
        rule.waitForIdle()
        assertTrue("$current is not a step position", positions.any { kotlin.math.abs(it - current) < 1e-4f })
    }

    @Test
    fun disabledFaderNeverChanges() {
        show(initial = 0.25f, enabled = false)
        rule.onNodeWithTag("fader").assertIsNotEnabled()
        tapAt(0.9f)
        rule.onNodeWithTag("fader").performTouchInput { swipeRight() }
        rule.waitForIdle()
        assertEquals(0.25f, current, 0f)
        assertEquals(0, changes.intValue)
    }

    @Test
    fun enabledFaderReportsEnabled() {
        show(initial = 0.25f)
        rule.onNodeWithTag("fader").assertIsEnabled()
    }

    @Test
    fun progressSemanticsCarryTheRangeTheValueAndTheSteps() {
        show(initial = 3f, steps = 5, range = 0f..6f)
        val info = rule.onNodeWithTag("fader").fetchSemanticsNode().config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)
        assertTrue("ProgressBarRangeInfo present", info != null)
        assertEquals(3f, info!!.current, 1e-4f)
        assertEquals(0f..6f, info.range)
        assertEquals(5, info.steps)
    }
}
