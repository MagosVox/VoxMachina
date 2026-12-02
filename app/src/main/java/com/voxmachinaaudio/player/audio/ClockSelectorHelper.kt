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

package com.voxmachinaaudio.player.audio

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.util.Log

/**
 * Issues SET_CUR(CS_CLOCK_SELECTOR_CONTROL) for each selector node in the
 * resolved clock path, root-to-leaf order.
 *
 * Must be called BEFORE [SetCurHelper.issueSetCurSampleRate] — the selector
 * configuration activates the clock path that the sample-rate SET_CUR targets.
 *
 * UAC2 spec §5.2.5.1 — Clock Selector Control Requests:
 *   bmRequestType = 0x21  (host→device, class, interface)
 *   bRequest      = 0x01  (SET_CUR)
 *   wValue        = 0x0100 (CS_CLOCK_SELECTOR_CONTROL=0x01 << 8 | channel=0x00)
 *   wIndex        = (selectorEntityId << 8) | acInterfaceNumber
 *   wLength       = 1
 *   data[0]       = chosenSourceIndex (1-based)
 *
 * Claims and releases the AC interface around all transfers (same pattern as
 * [SetCurHelper]).
 *
 * Parallel to [SetCurHelper] — one helper per UAC2 control request class.
 */
internal object ClockSelectorHelper {

    private const val TAG = "ClockSelectorHelper"

    /**
     * Issue SET_CUR(CS_CLOCK_SELECTOR_CONTROL) for every [SelectorControl] in
     * [selectorControls], in order (root-to-leaf).
     *
     * Returns true if all transfers succeeded (or list is empty).
     * Returns false on the first failing transfer; subsequent controls are NOT issued.
     *
     * The caller interprets failure severity via the device quirk's
     * [com.voxmachinaaudio.player.audio.device.SetCurBehavior]:
     *  - REQUIRED → abort session
     *  - OPTIONAL → log warning, continue
     *  - SKIP     → this method is not called (guarded upstream)
     *
     * [selectorControlsIssuedOut] and [selectorControlsFailedOut] are output-parameter
     * arrays (size 1) updated with the counts of transfers attempted and failed.
     */
    fun applyPath(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        selectorControls: List<SelectorControl>,
        acInterfaceNumber: Int,
        selectorControlsIssuedOut: IntArray = IntArray(1),
        selectorControlsFailedOut: IntArray = IntArray(1),
    ): Boolean {
        if (selectorControls.isEmpty()) {
            Log.d(TAG, "applyPath: selectorControls empty — no-op")
            return true
        }

        val acInterface = (0 until device.interfaceCount)
            .map { device.getInterface(it) }
            .firstOrNull { it.id == acInterfaceNumber }
        if (acInterface == null) {
            Log.e(TAG, "applyPath: cannot find UsbInterface for acInterfaceNumber=$acInterfaceNumber")
            selectorControlsIssuedOut[0] = 0
            selectorControlsFailedOut[0] = 0
            return false
        }

        val claimed = connection.claimInterface(acInterface, true)
        Log.i(TAG, "applyPath: claimInterface($acInterfaceNumber) = $claimed " +
            "controls=${selectorControls.size}")
        if (!claimed) {
            Log.e(TAG, "applyPath: claimInterface failed")
            selectorControlsIssuedOut[0] = 0
            selectorControlsFailedOut[0] = 0
            return false
        }

        return try {
            applyPathInternal(
                connection, selectorControls, acInterfaceNumber,
                selectorControlsIssuedOut, selectorControlsFailedOut,
            )
        } finally {
            connection.releaseInterface(acInterface)
            Log.i(TAG, "applyPath: releaseInterface($acInterfaceNumber)")
        }
    }

    /**
     * Compute the wIndex field for a SET_CUR(CS_CLOCK_SELECTOR_CONTROL) transfer.
     * Extracted for testability — pure computation, no Android types required.
     *
     * UAC2 §5.2.5.1: wIndex = (selectorEntityId << 8) | acInterfaceNumber
     */
    internal fun buildWIndex(selectorEntityId: Int, acInterfaceNumber: Int): Int =
        (selectorEntityId shl 8) or (acInterfaceNumber and 0xFF)

    private fun applyPathInternal(
        connection: UsbDeviceConnection,
        selectorControls: List<SelectorControl>,
        acInterfaceNumber: Int,
        selectorControlsIssuedOut: IntArray,
        selectorControlsFailedOut: IntArray,
    ): Boolean {
        val bmRequestType = 0x21  // host-to-device, class, interface
        val bRequest      = 0x01  // SET_CUR
        val wValue        = 0x0100 // CS_CLOCK_SELECTOR_CONTROL=0x01, channel=0x00

        var issued = 0
        var failed = 0

        for (ctrl in selectorControls) {
            val wIndex = buildWIndex(ctrl.selectorEntityId, acInterfaceNumber)
            val data   = byteArrayOf(ctrl.chosenSourceIndex.toByte())

            Log.i(TAG, "applyPath: SET_CUR CLOCK_SELECTOR " +
                "selectorEntity=${ctrl.selectorEntityId} " +
                "chosenIndex=${ctrl.chosenSourceIndex} " +
                "wIndex=0x${wIndex.toString(16)}")

            val result = connection.controlTransfer(
                bmRequestType, bRequest, wValue, wIndex,
                data, data.size, 1000,
            )
            issued++

            if (result < 0) {
                Log.e(TAG, "applyPath: SET_CUR CLOCK_SELECTOR FAILED " +
                    "selectorEntity=${ctrl.selectorEntityId} result=$result")
                failed++
                selectorControlsIssuedOut[0] = issued
                selectorControlsFailedOut[0] = failed
                return false
            } else {
                Log.i(TAG, "applyPath: SET_CUR CLOCK_SELECTOR accepted " +
                    "selectorEntity=${ctrl.selectorEntityId} result=$result")
            }
        }

        selectorControlsIssuedOut[0] = issued
        selectorControlsFailedOut[0] = failed
        return true
    }
}
