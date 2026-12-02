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

package com.voxmachinaaudio.player.ui.viewmodel

import android.content.Context
import android.content.ContextWrapper
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.Parcelable
import androidx.lifecycle.viewModelScope
import org.robolectric.RuntimeEnvironment
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.common.WideOutputTargetState
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.usb.UsbConnectionManager
import com.voxmachinaaudio.player.persistence.PlaybackStateStore
import com.voxmachinaaudio.player.service.PlaybackService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import sun.misc.Unsafe

/**
 * Second Coda of the Wide Measure, I4: the DISCLOSURE chain of a refused Wide rate, link by link. (a) the engine's
 * `refusedProvisionalRatesHz` reads the connection's `provisionalRejectedRates`; (b) the real
 * `SettingsViewModel.bindService` projection carries it into the picker inputs and re-emits when it changes (the
 * `distinctUntilChanged` compares it); (c) the connection-scoped reset at DAC attach empties it. Real: the ViewModel
 * projection, the engine getter, `UsbConnectionManager.onDeviceAttached`. DECLARED fakes (TA3): the Unsafe-allocated
 * service, engine, gain controller and USB manager shells, the Robolectric `UsbDevice`, the flows the other projections
 * read. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WideRefusedDisclosureChainTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val unsafe: Unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { it.isAccessible = true; it.get(null) as Unsafe }
    private fun <T> allocate(type: Class<T>): T = type.cast(unsafe.allocateInstance(type))!!

    /** Writes a field, final or not, of [target] (Unsafe: a Kotlin `val` is a final field). */
    private fun put(target: Any, name: String, value: Any?) {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            val f = runCatching { c!!.getDeclaredField(name) }.getOrNull()
            if (f != null) { unsafe.putObject(target, unsafe.objectFieldOffset(f), value); return }
            c = c.superclass
        }
        throw NoSuchFieldException(name)
    }

    private inner class Rig {
        val publisher = EngineDiagnosticsPublisher()
        val usb = allocate(UsbConnectionManager::class.java).also {
            put(it, "provisionalRejectedRates", emptySet<Int>())
            put(it, "hvcVolumeRange", MutableStateFlow(null))
        }
        val engine = allocate(PlaybackEngine::class.java).also { e ->
            put(e, "usbConnectionManager", usb)
            put(e, "playbackDiagnostics", publisher.diagnostics)
            val gain = allocate(GainController::class.java)
            put(gain, "hvcVolumeDb", MutableStateFlow(-20f))
            put(gain, "hvcBalanceLeftDb", MutableStateFlow(0f))
            put(gain, "hvcBalanceRightDb", MutableStateFlow(0f))
            put(gain, "rgSink", MutableStateFlow(RgSink.DISABLED))
            put(gain, "normalizationSource", MutableStateFlow(NormalizationSource.values().first()))
            put(e, "gainController", gain)
        }
        val saved = MutableStateFlow<WideOutputTargetState?>(null)
        val service = allocate(PlaybackService::class.java).also { s ->
            ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                .also { it.isAccessible = true }.invoke(s, RuntimeEnvironment.getApplication())
            put(s, "engine", engine)
            put(s, "wideOutputTargetState", saved)
            put(s, "hvcStepN", MutableStateFlow(1))
        }
        val vm = SettingsViewModel().also { it.bindService(service, allocate(PlaybackStateStore::class.java)) }
    }

    /**
     * TA1 (what tested): Sets the connection's `provisionalRejectedRates` to {96,000} on the USB manager the engine
     *   holds, then to {}, and reads `PlaybackEngine.refusedProvisionalRatesHz` each time.
     * TA2 (user-observable): The Wide picker's refusal line is built from what the DAC actually refused on this
     *   connection, not from a stale copy.
     * TA3 (semantics): Second Coda I4 (the substitution is disclosed; the engine getter is the single read of the
     *   connection's refused set).
     */
    @Test
    fun `the engine reports the refused set of the current connection`() {
        val rig = Rig()
        rig.usb.provisionalRejectedRates = setOf(96_000)
        assertEquals(setOf(96_000), rig.engine.refusedProvisionalRatesHz)
        rig.usb.provisionalRejectedRates = emptySet()
        assertEquals(emptySet<Int>(), rig.engine.refusedProvisionalRatesHz)
        rig.vm.viewModelScope.cancel()
    }

    /**
     * TA1 (what tested): Binds the real SettingsViewModel to a service/engine shell whose connection has refused 96,000;
     *   requires the picker inputs to carry {96,000}. Then clears the refused set and publishes an UNRELATED diagnostics
     *   change (the session-starting phase returning to idle) so the projection recomputes with every other input equal; requires the picker
     *   inputs to carry {} (the `distinctUntilChanged` compares the refused set, so the change is re-emitted).
     * TA2 (user-observable): After the DAC refuses 96 kHz the Wide picker says so, and the line goes away when the
     *   refusal is gone (a new connection), without reopening Settings.
     * TA3 (semantics): Second Coda I4 and P-F (disclosure in the picker): the projection carries `refusedRatesHz` and
     *   re-emits on change.
     */
    @Test
    fun `the picker inputs carry the refused set and re-emit when it changes`() = runTest {
        val rig = Rig()
        rig.usb.provisionalRejectedRates = setOf(96_000)
        rig.publisher.markSessionStarting()
        runCurrent()
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(setOf(96_000), rig.vm.wideTargetInputs.value.refusedRatesHz)
        rig.usb.provisionalRejectedRates = emptySet()
        rig.publisher.clearSessionStarting()
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("the change re-emits", emptySet<Int>(), rig.vm.wideTargetInputs.value.refusedRatesHz)
        rig.vm.viewModelScope.cancel()
    }

    /**
     * TA1 (what tested): Seeds a USB manager shell with a refused set {96,000}, then attaches a True Cantor device (one
     *   audio-streaming interface with an isochronous OUT endpoint) through the real `onDeviceAttached`; requires the set
     *   to be empty afterwards, the attach event dispatched, and the connection-scoped reset hook invoked.
     * TA2 (user-observable): Reconnecting the DAC clears the "could not be set on this connection" line and lets the
     *   Wide rate be tried again on the new connection.
     * TA3 (semantics): Second Coda I4 ("for the connection": the refused set is connection-scoped and cleared at attach).
     */
    @Test
    fun `attaching a dac clears the refused set`() {
        val usb = allocate(UsbConnectionManager::class.java)
        var resets = 0
        val events = mutableListOf<CoordinatorEvent>()
        put(usb, "provisionalRejectedRates", setOf(96_000))
        put(usb, "_connectedDeviceName", MutableStateFlow<String?>(null))
        put(usb, "onEvent", { e: CoordinatorEvent -> events.add(e); Unit })
        usb.onConnectionScopedReset = { resets++ }

        val endpoint = ReflectionHelpers.callConstructor(
            UsbEndpoint::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, 0x01),
            ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_ENDPOINT_XFER_ISOC),
            ClassParameter.from(Int::class.javaPrimitiveType, 1024),
            ClassParameter.from(Int::class.javaPrimitiveType, 1),
        )
        val itf = ReflectionHelpers.callConstructor(
            UsbInterface::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, 1),
            ClassParameter.from(Int::class.javaPrimitiveType, 1),
            ClassParameter.from(String::class.java, "AS"),
            ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_CLASS_AUDIO),
            ClassParameter.from(Int::class.javaPrimitiveType, 0x02),
            ClassParameter.from(Int::class.javaPrimitiveType, 0),
        )
        ReflectionHelpers.setField(itf, "mEndpoints", arrayOf<Parcelable>(endpoint))
        val device = ReflectionHelpers.callConstructor(UsbDevice::class.java)
        ReflectionHelpers.setField(device, "mInterfaces", arrayOf(itf))
        ReflectionHelpers.setField(device, "mName", "/dev/bus/usb/001/002")

        usb.onDeviceAttached(device)
        assertEquals(emptySet<Int>(), usb.provisionalRejectedRates)
        assertEquals(1, resets)
        assertTrue(events.any { it is CoordinatorEvent.DeviceAttached })
    }
}
