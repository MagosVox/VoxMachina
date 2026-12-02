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
 * UAC2 GET_CUR on CS_SAM_FREQ_CONTROL — reads the current clock rate
 * from the Clock Source entity after SET_CUR has been issued.
 *
 * Follows [SetCurHelper]'s AC interface claim/release pattern:
 * claim acInterface → controlTransfer → release in try-finally.
 *
 * UAC2 spec §5.2.5.1 — Clock Source Control Requests:
 *   bmRequestType = 0xA1 (device→host, class, interface)
 *   bRequest      = 0x01 (GET_CUR)
 *   wValue        = 0x0100 (CS_SAM_FREQ_CONTROL=0x01, CN=0x00)
 *   wIndex        = (clockSourceId << 8) | acInterfaceNumber
 *   data          = 4 bytes LE sample rate (IN)
 */
object ClockReadbackHelper {

    private const val TAG = "ClockReadbackHelper"

    /**
     * Read the current clock rate from the device.
     *
     * @return current clock rate in Hz, or null on STALL/error/unsupported.
     */
    fun readCurrentRate(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        clockSourceId: Int,
        acInterfaceNumber: Int,
    ): Int? {
        val acInterface = (0 until device.interfaceCount)
            .map { device.getInterface(it) }
            .firstOrNull { it.id == acInterfaceNumber }
        if (acInterface == null) {
            Log.w(TAG, "GET_CUR: cannot find UsbInterface for acInterfaceNumber=$acInterfaceNumber")
            return null
        }

        val claimed = connection.claimInterface(acInterface, true)
        if (!claimed) {
            Log.w(TAG, "GET_CUR: claimInterface failed for acInterfaceNumber=$acInterfaceNumber")
            return null
        }

        try {
            val bmRequestType = 0xA1  // device-to-host, class, interface
            val bRequest = 0x01       // GET_CUR
            val wValue = 0x0100       // CS_SAM_FREQ_CONTROL=0x01, CN=0x00
            val wIndex = (clockSourceId shl 8) or (acInterfaceNumber and 0xFF)
            val data = ByteArray(4)   // 4-byte LE sample rate response

            Log.i(TAG, "GET_CUR: bmRequestType=0x${bmRequestType.toString(16)} " +
                "bRequest=0x${bRequest.toString(16)} wValue=0x${wValue.toString(16)} " +
                "wIndex=0x${wIndex.toString(16)} (clockSourceId=$clockSourceId acInterface=$acInterfaceNumber)")

            val result = connection.controlTransfer(
                bmRequestType, bRequest, wValue, wIndex, data, data.size, 250
            )

            if (result < 4) {
                Log.w(TAG, "GET_CUR: controlTransfer returned $result (expected 4 bytes)")
                return null
            }

            val rateHz = parseRateFromBuffer(data)

            Log.i(TAG, "GET_CUR: clock readback = $rateHz Hz (clockSource=$clockSourceId)")
            return rateHz
        } finally {
            connection.releaseInterface(acInterface)
            Log.i(TAG, "GET_CUR: releaseInterface($acInterfaceNumber)")
        }
    }

    /**
     * Parse a 4-byte little-endian sample rate from a USB control transfer buffer.
     * Extracted for testability — the control transfer itself requires hardware.
     */
    internal fun parseRateFromBuffer(data: ByteArray): Int =
        (data[0].toInt() and 0xFF) or
            ((data[1].toInt() and 0xFF) shl 8) or
            ((data[2].toInt() and 0xFF) shl 16) or
            ((data[3].toInt() and 0xFF) shl 24)
}
