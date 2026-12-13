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

package com.voxmachinaaudio.player.engine

import com.voxmachinaaudio.player.engine.dsp.DspChainManagerShell
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.UsbSpeedClass
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.dsp.AuditoryCompConfiguration
import com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration
import com.voxmachinaaudio.player.engine.dsp.CrossfeedVoicing
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import com.voxmachinaaudio.player.engine.dsp.EqConfiguration
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
import com.voxmachinaaudio.player.engine.usb.UsbConnectionManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Rite of the Shaped Bit G0, invariant I4 - the counterexample to "a stored processor is an
 * enabler under the creed".
 *
 * The attack: a listener has EQ / convolver / crossfeed / auditory-comp STORED enabled, then
 * selects MODULATED_DSD, then plays a DSD file. If any stored enabler still counted, the
 * session builder would call for the float domain and decimate the DSD file to PCM - the exact
 * decimation the creed forbids. Under the creed the EFFECTIVE enablers are off, so
 * `maybeOverrideDsdSpecForDsp` must return the DSD spec UNCHANGED.
 *
 * Harness: [Unsafe.allocateInstance] plus reflection, the shape of
 * [PlaybackEngineMaybeOverrideDsdSpecTest] (a bare [SessionCreationDispatcher], a bare
 * [UsbConnectionManager], a bare [DspChainManager]).
 */
class ModulatedDsdDspEnablerTest {

    private val profiles: List<DescriptorProfile> = listOf(
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 2, endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81, feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS, channelCount = 2, subslotSize = 3,
            bitResolution = 24, maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000, 96000, 192000),
            endpointInterval = 1, vendorId = 0x1234, productId = 0x5678,
        ),
    )

    private val nativeSpec = StreamSpec(
        alternateSetting = 3, sampleRateHz = 352800, channelCount = 2, subslotSize = 4,
        bitResolution = 32, payloadFormat = PayloadFormat.DSD_RAW, endpointAddress = 0x01,
        feedbackEndpointAddress = 0x82, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
        usbSpeedClass = UsbSpeedClass.FULL,
    )

    private val dopSpec = StreamSpec(
        alternateSetting = 2, sampleRateHz = 176400, channelCount = 2, subslotSize = 3,
        bitResolution = 24, payloadFormat = PayloadFormat.DOP_24, endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
        usbSpeedClass = UsbSpeedClass.FULL,
    )

    private val dsd64Info = DsdStreamInfo(
        sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 0L,
        dsdRate = DsdRate.DSD64, durationMs = 0L, blockSizePerChannel = 0, dataOffset = 0L,
        dataSize = 0L, interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
        bitOrder = DsdBitOrder.MSB_FIRST,
    )

    private val fakeIr = ConvolverIr(
        samples = floatArrayOf(1.0f), rawSamples = floatArrayOf(1.0f), taps = 1, channels = 1,
        originalRateHz = 44100, finalRateHz = 44100, peakGainDb = 0.0f, displayName = "test",
        sourceUri = null,
    )

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private fun scdField(name: String): Field =
        SessionCreationDispatcher::class.java.getDeclaredField(name).also { it.isAccessible = true }

    private fun dspField(name: String): Field =
        DspChainManager::class.java.getDeclaredField(name).also { it.isAccessible = true }

    private val overrideMethod: Method by lazy {
        SessionCreationDispatcher::class.java.getDeclaredMethod(
            "maybeOverrideDsdSpecForDsp", StreamSpec::class.java, Boolean::class.javaPrimitiveType,
            com.voxmachinaaudio.player.common.WideOutputTarget::class.java,
            Set::class.java, FidelityPolicy::class.java, Boolean::class.javaPrimitiveType,
            DspChainManager.RoomIntent::class.java,  // Rite of the Held Room: the build's one snapshot of the room's intent
        ).also { it.isAccessible = true }
    }

    /** A dispatcher whose four stored processors are ALL enabled, under [policy]. */
    private fun dispatcherWithAllProcessorsStoredOn(policy: FidelityPolicy): SessionCreationDispatcher {
        val dispatcher = unsafe.allocateInstance(SessionCreationDispatcher::class.java) as SessionCreationDispatcher

        val usb = unsafe.allocateInstance(UsbConnectionManager::class.java) as UsbConnectionManager
        UsbConnectionManager::class.java.getDeclaredField("currentProfiles")
            .also { it.isAccessible = true }.set(usb, profiles)
        // Chosen Measure G1: the scan baseline Wide Auto resolves to (the control below also runs under WIDE).
        UsbConnectionManager::class.java.getDeclaredField("currentSpec").also { it.isAccessible = true }
            .set(usb, nativeSpec.copy(sampleRateHz = 48_000, payloadFormat = PayloadFormat.S32_LE))
        scdField("usbConnectionManager").set(dispatcher, usb)

        val dsp = DspChainManagerShell.allocate()
        dspField("eqConfiguration").set(
            dsp, EqConfiguration(mode = EqMode.GRAPHIC, bands = emptyList(), enabled = true),
        )
        dspField("convolverConfiguration").set(dsp, ConvolverConfiguration(enabled = true))
        dspField("loadedConvolverIr").set(dsp, fakeIr)
        dspField("crossfeedConfiguration").set(dsp, CrossfeedConfiguration(enabled = true, custom = CrossfeedVoicing.of(700, 60)))
        dspField("auditoryCompConfiguration").set(dsp, AuditoryCompConfiguration(enabled = true))
        scdField("dspChainManager").set(dispatcher, dsp)

        scdField("fidelityPolicyLive").set(dispatcher, { policy })
        scdField("activeDsdStreamInfo").set(dispatcher, { dsd64Info })
        scdField("currentScannerResult").set(dispatcher, { null })
        // The fallback-regime builder consults the connection's refused rates (I4); this connection refused nothing.
        scdField("provisionalRejectedRates").set(dispatcher, { emptySet<Int>() })
        return dispatcher
    }

    private fun override(d: SessionCreationDispatcher, spec: StreamSpec, dv: Boolean = false): StreamSpec? =
        // The snapshots are explicit parameters of the door (Wide Measure: the Wide pair; the refused set); this
        // creed case never reads either (the transport axis is inert and Wide is dormant), so the neutral values are passed.
        // The policy snapshot (Rite of the Concordant Postures G1, C2: the build's `assemblyPolicy`) is the dispatcher's
        // injected policy, so each case still runs under the policy its dispatcher was armed with.
        @Suppress("UNCHECKED_CAST")
        overrideMethod.invoke(
            d, spec, dv, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO, emptySet<Int>(),
            (scdField("fidelityPolicyLive").get(d) as () -> FidelityPolicy)(), false,
            (scdField("dspChainManager").get(d) as DspChainManager).liveRoomIntent(),  // the intent the fixture's fields hold, read as the build reads it
        ).let { (it as? com.voxmachinaaudio.player.engine.session.DspOverrideResult.Spec)?.spec }

    /**
     * TA1 (what tested): with EQ, convolver (IR loaded), crossfeed and auditory-comp ALL stored
     *   enabled and `dvEnabled = false` (the effective digital volume under the creed),
     *   `maybeOverrideDsdSpecForDsp` returns the SAME native and DoP specs (identity), under
     *   MODULATED_DSD.
     *
     * TA2 (user-observable): a listener who keeps their equaliser and room correction on for other
     *   policies, then selects the creed, hears a DSD file carried as DSD: it is not quietly
     *   decimated to PCM for a processor the creed holds off.
     *
     * TA3 (semantics): campaign invariant I4 (counterexample: stored enablers are not effective
     *   under the creed) and I3 (stored preserved, effective derived); `charter.VI.1`.
     */
    @Test
    fun `creed with every processor stored on - DSD spec passes through unchanged`() {
        val d = dispatcherWithAllProcessorsStoredOn(FidelityPolicy.MODULATED_DSD)
        assertSame(nativeSpec, override(d, nativeSpec))
        assertSame(dopSpec, override(d, dopSpec))
    }

    /**
     * TA1 (what tested): the control for the counterexample - the SAME fixture with the policy set
     *   to WIDE and then SOURCE_MATCHING rewrites the native DSD spec to a PCM spec (payload format
     *   neither DSD_RAW nor DOP_24; under WIDE the rewrite is at the 48 kHz scan baseline the fixture carries); under BIT_PERFECT the processors are also refused (existing
     *   behaviour: the spec passes unchanged with dv off).
     *
     * TA2 (user-observable): the ordinary policies still decimate a DSD file to PCM when a stored
     *   processor needs the float domain; the creed's pass-through is not a regression of them.
     *
     * TA3 (semantics): campaign invariant I9 (sacred three byte-for-byte) and the DSD Structural
     *   Fallback Purification doctrine (float-domain demand rewrites DSD to PCM at session build).
     */
    @Test
    fun `control - the ordinary policies still rewrite DSD to PCM for stored processors`() {
        for (p in listOf(FidelityPolicy.WIDE, FidelityPolicy.SOURCE_MATCHING)) {
            val rewritten = override(dispatcherWithAllProcessorsStoredOn(p), nativeSpec)
            assertNotNull("policy $p must rewrite", rewritten)
            val fmt = rewritten!!.payloadFormat
            assertEquals("policy $p must leave DSD", false, fmt == PayloadFormat.DSD_RAW || fmt == PayloadFormat.DOP_24)
        }
        assertSame(
            nativeSpec,
            override(dispatcherWithAllProcessorsStoredOn(FidelityPolicy.BIT_PERFECT), nativeSpec),
        )
    }
}
