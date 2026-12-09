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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.engine.usb.UsbConnectionManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * The resampler readout takes its output rate from the SESSION's spec, not the USB connection's scan-probe spec.
 *
 * [SessionCreationDispatcher.onResamplerReconfigured] (reached from the drain-swap and T14 commits) derives the
 * published [ResamplerConfiguration] from the source rate it is handed and the output rate of the running session.
 * With a forced 384 kHz session the probe spec still reads 48 kHz (or 44.1 kHz); comparing against the probe made a
 * 48 kHz track publish no configuration and a 44.1 kHz track publish 44100 -> 48000.
 *
 * Fixture: a bare dispatcher ([Unsafe.allocateInstance], the pattern of PlaybackEngineMaybeOverrideDsdSpecTest) with
 * only the fields the path reads injected: the USB manager's probe `currentSpec`, `getActiveSessionSpec`,
 * `diagnosticsPublisher` (a real [EngineDiagnosticsPublisher]), `setActiveResamplerConfig`, `recomputeLiveFidelity`
 * and `resamplerFilterModeLive`. `sessionResampler` stays null. Every expected rate is a literal; none is read back
 * from the code under test. On the JVM the native describe is absent, so the configuration is undescribed: only the
 * rates and nullness are asserted.
 */
class ResamplerReadoutOutputRateTest {

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private fun spec(rateHz: Int, channels: Int = 2) = StreamSpec(
        sampleRateHz = rateHz,
        channelCount = channels,
        subslotSize = 4,
        bitResolution = 32,
        payloadFormat = PayloadFormat.S32_LE,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 1024,
    )

    private class Rig(
        val dispatcher: SessionCreationDispatcher,
        val publisher: EngineDiagnosticsPublisher,
        val setCalls: MutableList<ResamplerConfiguration?>,
    )

    private fun setField(target: Any, name: String, value: Any?) {
        val f = target.javaClass.getDeclaredField(name)
        f.isAccessible = true
        f.set(target, value)
    }

    /** [probeRateHz] is the scan-probe spec; [sessionRateHz] null means no session spec is held. */
    private fun rig(probeRateHz: Int, sessionRateHz: Int?): Rig {
        val dispatcher = unsafe.allocateInstance(SessionCreationDispatcher::class.java) as SessionCreationDispatcher
        val usb = unsafe.allocateInstance(UsbConnectionManager::class.java) as UsbConnectionManager
        setField(usb, "currentSpec", spec(probeRateHz))
        val publisher = EngineDiagnosticsPublisher()
        val setCalls = mutableListOf<ResamplerConfiguration?>()
        val sessionSpec = sessionRateHz?.let { spec(it) }
        setField(dispatcher, "usbConnectionManager", usb)
        setField(dispatcher, "getActiveSessionSpec", { sessionSpec })
        setField(dispatcher, "diagnosticsPublisher", publisher)
        setField(dispatcher, "setActiveResamplerConfig", { c: ResamplerConfiguration? -> setCalls.add(c); Unit })
        setField(dispatcher, "recomputeLiveFidelity", { })
        setField(dispatcher, "resamplerFilterModeLive", { ResamplerFilterMode.MATHEMATICAL })
        return Rig(dispatcher, publisher, setCalls)
    }

    /** A non-null prior readout, so a later null is a real withdrawal and not the publisher's initial state. */
    private fun seedPriorConfig(r: Rig) {
        r.publisher.updateResamplerConfig(
            ResamplerConfiguration.of(ResamplePlan(sourceRateHz = 96_000, targetRateHz = 192_000, filterMode = ResamplerFilterMode.MATHEMATICAL), channels = 2),
        )
        assertNotNull("seed must be present", r.publisher.diagnostics.value.resamplerConfig)
    }

    // I1: fails on the uncured code. The probe is 48000, so source 48000 == "output" 48000 reads as bypass and null is published.
    @Test
    fun `I1 - 48 kHz track under a 384 kHz session publishes 48000 to 384000`() {
        val r = rig(probeRateHz = 48_000, sessionRateHz = 384_000)
        r.dispatcher.onResamplerReconfigured(48_000)
        val published = r.publisher.diagnostics.value.resamplerConfig
        assertNotNull("a 48 kHz source into a 384 kHz session is an active conversion", published)
        assertEquals(48_000, published!!.sourceRateHz)
        assertEquals(384_000, published.targetRateHz)
        assertEquals(384_000, r.setCalls.last()!!.targetRateHz)
    }

    // I2: fails on the uncured code. It publishes 44100 -> 48000 (the probe rate) instead of 44100 -> 384000.
    @Test
    fun `I2 - 44_1 kHz track under a 384 kHz session publishes 44100 to 384000 never 48000`() {
        val r = rig(probeRateHz = 48_000, sessionRateHz = 384_000)
        r.dispatcher.onResamplerReconfigured(44_100)
        val published = r.publisher.diagnostics.value.resamplerConfig
        assertNotNull(published)
        assertEquals(44_100, published!!.sourceRateHz)
        assertEquals(384_000, published.targetRateHz)
        assertEquals(384_000, r.setCalls.last()!!.targetRateHz)
    }

    // I3: a source at the session rate is a true bypass. (Also fails on the uncured code: 384000 != probe 48000 publishes a config.)
    @Test
    fun `I3 - 384 kHz track under a 384 kHz session publishes null bypass`() {
        val r = rig(probeRateHz = 48_000, sessionRateHz = 384_000)
        seedPriorConfig(r)
        r.dispatcher.onResamplerReconfigured(384_000)
        assertNull(r.publisher.diagnostics.value.resamplerConfig)
        assertNull(r.setCalls.last())
    }

    // I4: with no session spec the probe spec governs, as before.
    @Test
    fun `I4 - no session spec falls back to the probe spec for the target`() {
        val r = rig(probeRateHz = 48_000, sessionRateHz = null)
        r.dispatcher.onResamplerReconfigured(44_100)
        val published = r.publisher.diagnostics.value.resamplerConfig
        assertNotNull(published)
        assertEquals(44_100, published!!.sourceRateHz)
        assertEquals(48_000, published.targetRateHz)
    }

    @Test
    fun `I4 - no session spec and a source at the probe rate publishes null bypass`() {
        val r = rig(probeRateHz = 48_000, sessionRateHz = null)
        seedPriorConfig(r)
        r.dispatcher.onResamplerReconfigured(48_000)
        assertNull(r.publisher.diagnostics.value.resamplerConfig)
        assertNull(r.setCalls.last())
    }
}
