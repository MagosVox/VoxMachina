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

import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.usb.UsbConnectionManager
import org.junit.Assert.assertEquals
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Law XIV path-level proof for [PlaybackEngine.setHvcVolumeDbConverged]
 * (Rite of the Remembered Sink — G3, I-SLIDER-PERSIST-WIRE-CONVERGE-STEADY-STATE).
 *
 * Pins the engine-facade contract for the slider + rocker persist-wire convergence:
 *  - When [PlaybackEngine.hvcVolumeRange] is non-null, the returned value is the
 *    DAC-range-clamped + `wRES`-snapped value (i.e. what the wire receives).
 *  - When [PlaybackEngine.hvcVolumeRange] is null (transitional cache-hit window),
 *    the returned value is the fallback `(-60f, 0f)` envelope clamp.
 *  - In both arms the in-memory `_hvcVolumeDb` StateFlow is updated to the returned
 *    value — engine state and wire payload converge.
 *
 * **Pinning strategy** (mirrors [PlaybackEngineRgTrackBoundaryTest]): [PlaybackEngine]
 * cannot be constructed in JVM tests (requires Android `Context`). We allocate bare
 * instances of [PlaybackEngine] and [UsbConnectionManager] via [Unsafe.allocateInstance]
 * and reflectively inject a live [GainController] and a stub [UsbConnectionManager]
 * whose `currentScannerResult` is controlled per-case.
 */
class PlaybackEngineSetHvcVolumeDbConvergedTest {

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

    private fun allocateEngine(range: HvcVolumeRange?): Pair<PlaybackEngine, GainController> {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        val gc = GainController(
            dvcEnabled = { false },
            onGainChanged = { _, _ -> /* swallow */ },
        )
        setField(engine, PlaybackEngine::class.java, "gainController", gc)

        // Stub UsbConnectionManager via Unsafe — sidestep the Android-context-requiring
        // constructor — and seed only the `currentScannerResult` field the
        // `hvcVolumeRange` getter dereferences.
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

    @Test
    fun `setHvcVolumeDbConverged with non-null range returns wire-clamped value`() {
        // Range -50 to -2 dB, 1 dB grid anchored at usableMinDb.
        val range = HvcVolumeRange(usableMinDb = -50f, maxDb = -2f, resDb = 1f)
        val (engine, gc) = allocateEngine(range)

        // -20 lands in-range and on-grid → returns -20.
        val ret = engine.setHvcVolumeDbConverged(-20f)

        assertEquals("In-range / on-grid request returns clamped value", -20f, ret, DELTA)
        assertEquals("StateFlow reflects the returned wire-clamped value", -20f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `setHvcVolumeDbConverged with non-null range clamps above maxDb`() {
        val range = HvcVolumeRange(usableMinDb = -50f, maxDb = -2f, resDb = 1f)
        val (engine, gc) = allocateEngine(range)

        // +10 dB is above maxDb (-2) → clamps to -2.
        val ret = engine.setHvcVolumeDbConverged(10f)

        assertEquals("Above-maxDb request clamps to maxDb", -2f, ret, DELTA)
        assertEquals("StateFlow reflects clamp", -2f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `setHvcVolumeDbConverged with non-null range clamps below usableMinDb`() {
        val range = HvcVolumeRange(usableMinDb = -50f, maxDb = -2f, resDb = 1f)
        val (engine, gc) = allocateEngine(range)

        val ret = engine.setHvcVolumeDbConverged(-100f)

        assertEquals("Below-usableMinDb request clamps to usableMinDb", -50f, ret, DELTA)
        assertEquals("StateFlow reflects clamp", -50f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `setHvcVolumeDbConverged with null range falls back to -60_0 envelope`() {
        val (engine, gc) = allocateEngine(range = null)

        // Above 0 → fallback ceiling.
        val above = engine.setHvcVolumeDbConverged(10f)
        assertEquals("Null-range fallback caps at 0 dB", 0f, above, DELTA)
        assertEquals("StateFlow reflects fallback ceiling", 0f, gc.hvcVolumeDb.value, DELTA)

        // Below -60 → fallback floor.
        val below = engine.setHvcVolumeDbConverged(-200f)
        assertEquals("Null-range fallback floors at -60 dB", -60f, below, DELTA)
        assertEquals("StateFlow reflects fallback floor", -60f, gc.hvcVolumeDb.value, DELTA)

        // In-range → unchanged.
        val mid = engine.setHvcVolumeDbConverged(-25f)
        assertEquals("Null-range fallback passes in-envelope value through", -25f, mid, DELTA)
        assertEquals("StateFlow reflects in-envelope passthrough", -25f, gc.hvcVolumeDb.value, DELTA)
    }

    @Test
    fun `setHvcVolumeDbConverged with non-null range snaps to wRES grid`() {
        // 0.5 dB grid anchored at -60.
        val range = HvcVolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 0.5f)
        val (engine, gc) = allocateEngine(range)

        // -20.3 → nearest 0.5 dB step from -60 anchor → -20.5.
        val ret = engine.setHvcVolumeDbConverged(-20.3f)

        assertEquals("Result lands on wRES grid", -20.5f, ret, DELTA)
        assertEquals("StateFlow reflects snapped value", -20.5f, gc.hvcVolumeDb.value, DELTA)
    }
}
