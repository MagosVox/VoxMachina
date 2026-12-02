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

package com.voxmachinaaudio.player.engine.gain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.pow

/**
 * Unit tests for [GainController] — the gain computation extracted in
 * The Great Fragmentation Gate 1.
 *
 * No engine wiring, no session, no Android dependencies. Pure math.
 */
class GainControllerTest {

    private var dvcEnabled = false
    private val gainPushes = mutableListOf<Pair<Float, Float>>()
    private lateinit var controller: GainController

    @Before
    fun setUp() {
        dvcEnabled = false
        gainPushes.clear()
        controller = GainController(
            dvcEnabled = { dvcEnabled },
            onGainChanged = { left, right -> gainPushes.add(left to right) },
        )
    }

    // ---- DVC-off fast path: unity gain ----

    @Test
    fun `DVC off produces unity gain`() {
        dvcEnabled = false
        controller.setDigitalVolumeDb(-6f)
        val (left, right) = controller.computeLinearGain()
        assertEquals(1.0f, left, 0.0001f)
        assertEquals(1.0f, right, 0.0001f)
    }

    @Test
    fun `DVC off ignores channel balance`() {
        dvcEnabled = false
        controller.setChannelBalanceDb(-12f, 0f)
        val (left, right) = controller.computeLinearGain()
        assertEquals(1.0f, left, 0.0001f)
        assertEquals(1.0f, right, 0.0001f)
    }

    // ---- DVC-on gain math ----

    @Test
    fun `DVC on at 0dB produces unity`() {
        dvcEnabled = true
        controller.setDigitalVolumeDb(0f)
        val (left, right) = controller.computeLinearGain()
        assertEquals(1.0f, left, 0.0001f)
        assertEquals(1.0f, right, 0.0001f)
    }

    @Test
    fun `DVC on at -6dB produces correct attenuation`() {
        dvcEnabled = true
        controller.setDigitalVolumeDb(-6f)
        val expected = 10.0.pow(-6.0 / 20.0).toFloat()
        val (left, right) = controller.computeLinearGain()
        assertEquals(expected, left, 0.0001f)
        assertEquals(expected, right, 0.0001f)
    }

    @Test
    fun `DVC volume coerced to -60dB floor`() {
        controller.setDigitalVolumeDb(-100f)
        assertEquals(-60f, controller.digitalVolumeDb, 0.0001f)
    }

    @Test
    fun `DVC volume coerced to 0dB ceiling`() {
        controller.setDigitalVolumeDb(10f)
        assertEquals(0f, controller.digitalVolumeDb, 0.0001f)
    }

    // ---- Channel balance ----

    @Test
    fun `channel balance left attenuation with DVC on`() {
        dvcEnabled = true
        controller.setDigitalVolumeDb(0f)
        controller.setChannelBalanceDb(-12f, 0f)
        val (left, right) = controller.computeLinearGain()
        val expectedLeft = 10.0.pow(-12.0 / 20.0).toFloat()
        assertEquals(expectedLeft, left, 0.0001f)
        assertEquals(1.0f, right, 0.0001f)
    }

    @Test
    fun `channel balance coerced to -24dB floor`() {
        controller.setChannelBalanceDb(-50f, 0f)
        assertEquals(-24f, controller.channelBalanceLeftDb, 0.0001f)
        assertEquals(0f, controller.channelBalanceRightDb, 0.0001f)
    }

    @Test
    fun `channel balance coerced to 0dB ceiling`() {
        controller.setChannelBalanceDb(5f, 5f)
        assertEquals(0f, controller.channelBalanceLeftDb, 0.0001f)
        assertEquals(0f, controller.channelBalanceRightDb, 0.0001f)
    }

    @Test
    fun `channel balance no-op guard on identical values`() {
        controller.setChannelBalanceDb(-6f, -3f)
        gainPushes.clear()
        controller.setChannelBalanceDb(-6f, -3f)  // identical
        assertTrue("No-op guard should prevent onGainChanged", gainPushes.isEmpty())
    }

    // ---- Duck / unduck ----

    @Test
    fun `duck compounds with DVC volume`() {
        dvcEnabled = true
        controller.setDigitalVolumeDb(-6f)
        controller.duck()
        val expectedDb = -6f + -12f  // DVC + duck
        val expected = 10.0.pow(expectedDb / 20.0).toFloat()
        val (left, right) = controller.computeLinearGain()
        assertEquals(expected, left, 0.0001f)
        assertEquals(expected, right, 0.0001f)
    }

    @Test
    fun `unduck restores pre-duck gain`() {
        dvcEnabled = true
        controller.setDigitalVolumeDb(-6f)
        val preDuck = controller.computeLinearGain()
        controller.duck()
        controller.unduck()
        val postUnduck = controller.computeLinearGain()
        assertEquals(preDuck.first, postUnduck.first, 0.0001f)
        assertEquals(preDuck.second, postUnduck.second, 0.0001f)
    }

    @Test
    fun `duck with DVC off still attenuates via duck component`() {
        dvcEnabled = false
        controller.duck()
        val expected = 10.0.pow(-12.0 / 20.0).toFloat()
        val (left, right) = controller.computeLinearGain()
        assertEquals(expected, left, 0.0001f)
        assertEquals(expected, right, 0.0001f)
    }

    // ---- setDigitalVolumeEnabled ----

    @Test
    fun `setDigitalVolumeEnabled returns true on change`() {
        assertTrue(controller.setDigitalVolumeEnabled(true))
        assertTrue(controller.digitalVolumeEnabledLive)
    }

    @Test
    fun `setDigitalVolumeEnabled returns false on same-value`() {
        controller.setDigitalVolumeEnabled(true)
        assertFalse(controller.setDigitalVolumeEnabled(true))
    }

    @Test
    fun `setDigitalVolumeEnabled does NOT push gain`() {
        gainPushes.clear()
        controller.setDigitalVolumeEnabled(true)
        assertTrue("setDigitalVolumeEnabled must NOT call onGainChanged", gainPushes.isEmpty())
    }

    // ---- onGainChanged callback ----

    @Test
    fun `duck fires onGainChanged`() {
        gainPushes.clear()
        controller.duck()
        assertEquals(1, gainPushes.size)
    }

    @Test
    fun `setDigitalVolumeDb fires onGainChanged`() {
        gainPushes.clear()
        controller.setDigitalVolumeDb(-3f)
        assertEquals(1, gainPushes.size)
    }

    @Test
    fun `setChannelBalanceDb fires onGainChanged on change`() {
        gainPushes.clear()
        controller.setChannelBalanceDb(-6f, 0f)
        assertEquals(1, gainPushes.size)
    }

    @Test
    fun `onGainChanged receives correct values`() {
        dvcEnabled = true
        controller.setDigitalVolumeDb(-6f)
        gainPushes.clear()
        controller.setChannelBalanceDb(-12f, 0f)
        val (left, right) = gainPushes.last()
        val expectedLeft = 10.0.pow((-6.0 + -12.0) / 20.0).toFloat()
        val expectedRight = 10.0.pow(-6.0 / 20.0).toFloat()
        assertEquals(expectedLeft, left, 0.0001f)
        assertEquals(expectedRight, right, 0.0001f)
    }
}
