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

import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.usb.UsbConnectionManager
import org.junit.Assert.assertEquals
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Law XIV path-level proof for the slider persist-wire convergence
 * (Rite of the Remembered Sink — G3, I-SLIDER-PERSIST-WIRE-CONVERGE-STEADY-STATE).
 *
 * Pins the contract: when [SettingsViewModel.setHvcVolumeDb] is called with a value
 * outside the live DAC range, the engine setpoint converges to the wire-clamped value
 * (the same value that would be persisted by [PlaybackService.persistHvcVolume] on the
 * subsequent successful dispatch). The persist-after-dispatch enforcement lives in
 * [PlaybackService.dispatchHvcSetCurFromSettings] (G1 surface); this test pins the
 * ViewModel-side facade hand-off — that the value handed to the service is already
 * the wire-clamped value.
 *
 * Construction strategy: bare allocations via [Unsafe.allocateInstance] sidestep
 * Android-context-requiring constructors on [PlaybackEngine] and [UsbConnectionManager].
 * The `service` field on [SettingsViewModel] is intentionally left null so the
 * `service?.dispatchHvcSetCurFromSettings(...)` call short-circuits — the test
 * verifies the engine setpoint, which is the same value the ViewModel hands to the
 * service-side dispatcher.
 */
class SettingsViewModelHvcPersistTest {

    private val DELTA = 0.001f

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private fun setField(target: Any, declaringClass: Class<*>, name: String, value: Any?) {
        val f = declaringClass.getDeclaredField(name)
        f.isAccessible = true
        f.set(target, value)
    }

    private fun buildEngine(range: HvcVolumeRange?): Pair<PlaybackEngine, GainController> {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        val gc = GainController(
            dvcEnabled = { false },
            onGainChanged = { _, _ -> /* swallow */ },
        )
        setField(engine, PlaybackEngine::class.java, "gainController", gc)

        val ucm = unsafe.allocateInstance(UsbConnectionManager::class.java) as UsbConnectionManager
        val scanResult = ScannerResult(
            profiles = emptyList(),
            logLines = emptyList(),
            hvcVolumeRange = range,
        )
        setField(ucm, UsbConnectionManager::class.java, "currentScannerResult", scanResult)
        setField(engine, PlaybackEngine::class.java, "usbConnectionManager", ucm)
        return engine to gc
    }

    private fun buildViewModelBoundTo(engine: PlaybackEngine): SettingsViewModel {
        val vm = SettingsViewModel()
        setField(vm, SettingsViewModel::class.java, "engine", engine)
        // stateStore + service intentionally left null — the production setHvcVolumeDb
        // path no longer touches stateStore (G1 rev5 removed the orphan VM write), and
        // service?.dispatchHvcSetCurFromSettings(...) short-circuits on null.
        return vm
    }

    @Test
    fun `slider above maxDb converges to wMAX — engine setpoint equals wire-clamped value`() {
        val range = HvcVolumeRange(usableMinDb = -50f, maxDb = -2f, resDb = 1f)
        val (engine, gc) = buildEngine(range)
        val vm = buildViewModelBoundTo(engine)

        // Slider drag to +5 dB — well above maxDb.
        vm.setHvcVolumeDb(5f)

        // Engine setpoint == wire-clamped value (DAC maxDb), not the raw slider value or
        // the wide engine envelope. This is the value PlaybackService.persistHvcVolume
        // would record on successful dispatch.
        assertEquals("Engine converges to wMAX", -2f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `slider below usableMinDb converges to wMIN — engine setpoint equals wire-clamped value`() {
        val range = HvcVolumeRange(usableMinDb = -50f, maxDb = -2f, resDb = 1f)
        val (engine, gc) = buildEngine(range)
        val vm = buildViewModelBoundTo(engine)

        vm.setHvcVolumeDb(-100f)

        assertEquals("Engine converges to usableMinDb", -50f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `slider in-range converges to on-grid value`() {
        // 0.5 dB grid anchored at -60.
        val range = HvcVolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 0.5f)
        val (engine, gc) = buildEngine(range)
        val vm = buildViewModelBoundTo(engine)

        // -20.3 → nearest 0.5 dB step from -60 anchor → -20.5.
        vm.setHvcVolumeDb(-20.3f)

        assertEquals("Engine snaps to wRES grid", -20.5f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `slider with null range falls back to -60_0 envelope`() {
        val (engine, gc) = buildEngine(range = null)
        val vm = buildViewModelBoundTo(engine)

        vm.setHvcVolumeDb(50f)

        assertEquals("Null-range fallback caps at 0 dB", 0f, gc.hvcVolumeDb.value, DELTA)
    }
}
