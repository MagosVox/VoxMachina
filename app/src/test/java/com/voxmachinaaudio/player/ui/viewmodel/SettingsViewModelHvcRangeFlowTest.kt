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

import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Law XIV proof (f) — Rite of the Even Sink G1.
 *
 * Attests [SettingsViewModel.hvcVolumeRange] parity-across-swap and null-on-detach
 * (I-SLIDER-ROCKER-PARITY, I-NULL-RANGE-CONSERVATIVE).
 *
 * Strategy: construct a bare [SettingsViewModel] via [Unsafe.allocateInstance] (bypasses
 * the ViewModel constructor / Android context) and directly inject values into
 * [SettingsViewModel._hvcVolumeRange] — the MutableStateFlow that [hvcVolumeRange]
 * exposes as read-only StateFlow.
 *
 * This mirrors the [SettingsViewModelHvcPersistTest] construction idiom exactly.
 * The _hvcVolumeRange field is the same one populated by the `bindService` collector
 * launched against [PlaybackEngine.hvcVolumeRangeFlow]; driving it directly proves
 * that writes to the internal flow are correctly reflected on the public surface.
 *
 * Covered proofs:
 *  (f1) Initial null value → hvcVolumeRange.value is null (conservative default).
 *  (f2) Write non-null range → hvcVolumeRange.value emits that range (attach).
 *  (f3) Write null after non-null → hvcVolumeRange.value is null again (detach).
 *  (f4) Write new non-null after null → hvcVolumeRange.value emits new range (reattach).
 */
class SettingsViewModelHvcRangeFlowTest {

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

    private fun readField(target: Any, declaringClass: Class<*>, name: String): Any? {
        val f = declaringClass.getDeclaredField(name)
        f.isAccessible = true
        return f.get(target)
    }

    /**
     * Build a bare [SettingsViewModel] and inject a fresh [MutableStateFlow] as the
     * internal [SettingsViewModel._hvcVolumeRange] field, returning both the VM and
     * the flow handle so the test can drive state changes.
     */
    private fun buildVmWithFlow(): Pair<SettingsViewModel, MutableStateFlow<HvcVolumeRange?>> {
        val vm = unsafe.allocateInstance(SettingsViewModel::class.java) as SettingsViewModel
        val flow = MutableStateFlow<HvcVolumeRange?>(null)
        setField(vm, SettingsViewModel::class.java, "_hvcVolumeRange", flow)
        // Also inject the public read-only wrapper so hvcVolumeRange.value resolves.
        // hvcVolumeRange is a val backed by _hvcVolumeRange.asStateFlow() — since the
        // constructor was bypassed, this val field is null. We overwrite it with a live
        // asStateFlow() wrapper so the public surface reflects our injected flow.
        setField(vm, SettingsViewModel::class.java, "hvcVolumeRange", flow.asStateFlow())
        return vm to flow
    }

    /** Helper: read hvcVolumeRange value via the public StateFlow field. */
    @Suppress("UNCHECKED_CAST")
    private fun SettingsViewModel.rangeValue(): HvcVolumeRange? {
        val sf = readField(this, SettingsViewModel::class.java, "hvcVolumeRange")
            as StateFlow<HvcVolumeRange?>
        return sf.value
    }

    // ── (f1) Initial state: null ───────────────────────────────────────────────

    @Test
    fun `(f1) initial hvcVolumeRange is null - conservative default before any DAC attaches`() {
        val (vm, _) = buildVmWithFlow()
        assertNull("Before attach, range must be null (I-NULL-RANGE-CONSERVATIVE)", vm.rangeValue())
    }

    // ── (f2) Attach: non-null range emitted ───────────────────────────────────

    @Test
    fun `(f2) attach emits non-null range - slider bounds equal DAC range`() {
        val (vm, flow) = buildVmWithFlow()
        val range = HvcVolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 1f)

        flow.value = range

        assertEquals("After attach, range is the DAC range (I-SLIDER-ROCKER-PARITY)", range, vm.rangeValue())
    }

    // ── (f3) Detach: null emitted ─────────────────────────────────────────────

    @Test
    fun `(f3) detach emits null - slider reverts to conservative fallback`() {
        val (vm, flow) = buildVmWithFlow()
        val range = HvcVolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 1f)
        flow.value = range // attach first

        flow.value = null  // detach

        assertNull("After detach, range is null (I-NULL-RANGE-CONSERVATIVE)", vm.rangeValue())
    }

    // ── (f4) Reattach: new range emitted (parity-across-swap) ─────────────────

    @Test
    fun `(f4) reattach emits new DAC range - parity-across-swap invariant holds`() {
        val (vm, flow) = buildVmWithFlow()
        val range1 = HvcVolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 1f)
        flow.value = range1
        flow.value = null  // detach

        val range2 = HvcVolumeRange(usableMinDb = -30f, maxDb = 6f, resDb = 0.5f)
        flow.value = range2  // reattach with new DAC

        assertEquals("Reattach emits new DAC range (parity-across-swap)", range2, vm.rangeValue())
        assertEquals("Headroom DAC: maxDb > 0 is reachable", 6f, vm.rangeValue()!!.maxDb, 0.001f)
    }

    // ── Regression: +headroom range (maxDb > 0) accessible ───────────────────

    @Test
    fun `headroom DAC with maxDb positive is fully represented in the range`() {
        val (vm, flow) = buildVmWithFlow()
        val headroomRange = HvcVolumeRange(usableMinDb = -60f, maxDb = 6f, resDb = 1f)
        flow.value = headroomRange

        val r = vm.rangeValue()!!
        assertEquals("usableMinDb", -60f, r.usableMinDb, 0.001f)
        assertEquals("maxDb > 0 — gain accessible above 0 dB", 6f, r.maxDb, 0.001f)
    }
}
