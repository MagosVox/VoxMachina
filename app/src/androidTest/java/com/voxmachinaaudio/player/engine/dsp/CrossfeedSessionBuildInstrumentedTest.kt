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

package com.voxmachinaaudio.player.engine.dsp

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.session.SessionFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The crossfeed arm of the REAL `SessionFactory.createSession`, executed on a device: the two fields it writes into the
 * structural truth from the running processor (`crossfeedPreset`, `crossfeedVoicing`). It cannot run on the JVM
 * (createSession needs a UsbDevice and its transport); the declared seams are those of
 * RoomBuildFailureSessionBuildInstrumentedTest: Unsafe-allocated UsbDevice and UsbDeviceConnection shells (the factory
 * only builds the session object, it never opens the device), a hand-stated profile, spec and silent source.
 *
 * TA1 (what tested): Builds a real CrossfeedProcessor for each of LOW, MEDIUM and HIGH beside a carried custom voicing
 *   (1700 Hz, 12.5 dB), for CUSTOM at 1250 Hz / 7.5 dB, and passes it to the real createSession (WIDE policy); asserts
 *   the result's classificationInput.structural.crossfeedPreset is the processor's preset and crossfeedVoicing the
 *   processor's resolved voicing (the preset's own numbers under a named preset, the carried ones under CUSTOM), and
 *   that a session built with no crossfeed processor has both null.
 * TA2 (user-observable): The pipeline card of a USB session names the crossfeed choice that is actually running.
 * TA3 (semantics): Preserves that the factory seeds StructuralTruth from the running processor, not from the setting.
 */
@RunWith(AndroidJUnit4::class)
class CrossfeedSessionBuildInstrumentedTest {

    private val unsafe: sun.misc.Unsafe =
        sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as sun.misc.Unsafe

    private fun <T> shell(c: Class<T>): T = c.cast(unsafe.allocateInstance(c))!!

    private class Silence(override val sampleRateHz: Int, override val channelCount: Int) : PcmFloatSource {
        override val sourceBitDepth = 32
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int { java.util.Arrays.fill(target, 0, requestedFrames * channelCount, 0f); return requestedFrames }
        override fun close() {}
    }

    private fun structural(proc: CrossfeedProcessor?) = SessionFactory.createSession(
        device = shell(UsbDevice::class.java), connection = shell(UsbDeviceConnection::class.java),
        profile = DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01, feedbackEndpointAddress = 0x81, feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS, channelCount = 2, subslotSize = 3, bitResolution = 24, maxPacketSize = 1024,
            sampleRates = setOf(48_000), endpointInterval = 1,
        ),
        spec = StreamSpec(
            sampleRateHz = 48_000, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.S24_3LE,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
        ),
        source = Silence(48_000, 2), sourceSampleRateHz = 48_000, targetFrames = 48_000L,
        crossfeedProcessor = proc, fidelityPolicy = FidelityPolicy.WIDE,
    ).classificationInput.let { assertNotNull("the float session carries its classification input", it); it!!.structural }

    @Test
    fun the_factory_writes_the_running_processors_preset_and_voicing_into_the_structural_truth() {
        val carried = CrossfeedVoicing.of(1700, 125)
        val cases = listOf(
            Triple(CrossfeedPreset.LOW, carried, CrossfeedPreset.LOW.voicing!!),
            Triple(CrossfeedPreset.MEDIUM, carried, CrossfeedPreset.MEDIUM.voicing!!),
            Triple(CrossfeedPreset.HIGH, carried, CrossfeedPreset.HIGH.voicing!!),
            Triple(CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(1250, 75), CrossfeedVoicing.of(1250, 75)),
        )
        for ((preset, custom, expected) in cases) {
            val s = structural(CrossfeedProcessor(48_000, preset, custom))
            assertEquals("$preset preset", preset, s.crossfeedPreset)
            assertEquals("$preset voicing", expected, s.crossfeedVoicing)
        }
        val none = structural(null)
        assertNull(none.crossfeedPreset)
        assertNull(none.crossfeedVoicing)
    }
}
