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
 * Shared UAC2 SET_CUR sample rate control transfer.
 *
 * One routine, used by both:
 * - [PacedStreamingSession] during session start (normal path)
 * - [PlaybackEngine] for provisional pre-session probe
 *
 * UAC2 spec §5.2.5.1 — Clock Source Control Requests:
 *   bmRequestType = 0x21 (host→device, class, interface)
 *   bRequest      = 0x01 (SET_CUR)
 *   wValue        = 0x0100 (CS_SAM_FREQ_CONTROL=0x01, CN=0x00)
 *   wIndex        = (clockSourceId << 8) | acInterfaceNumber
 *   data          = 4 bytes LE sample rate
 *
 * Claims the AC interface before the transfer, releases after.
 *
 * @return controlTransfer result. >= 0 means accepted by device.
 *   Negative means STALL or error.
 */
object SetCurHelper {

    private const val TAG = "SetCurHelper"

    fun issueSetCurSampleRate(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        clockSourceId: Int,
        acInterfaceNumber: Int,
        sampleRateHz: Int,
    ): Int {
        val acInterface = (0 until device.interfaceCount)
            .map { device.getInterface(it) }
            .firstOrNull { it.id == acInterfaceNumber }
        if (acInterface == null) {
            Log.e(TAG, "SET_CUR: cannot find UsbInterface for acInterfaceNumber=$acInterfaceNumber")
            return -1
        }
        val claimed = connection.claimInterface(acInterface, true)
        Log.i(TAG, "SET_CUR: claimInterface($acInterfaceNumber) = $claimed")
        if (!claimed) {
            Log.e(TAG, "SET_CUR: claimInterface failed")
            return -1
        }

        try {
            val bmRequestType = 0x21  // host-to-device, class, interface
            val bRequest = 0x01       // SET_CUR
            val wValue = 0x0100       // CS_SAM_FREQ_CONTROL=0x01, CN=0x00
            val wIndex = (clockSourceId shl 8) or (acInterfaceNumber and 0xFF)

            val data = ByteArray(4)
            data[0] = (sampleRateHz and 0xFF).toByte()
            data[1] = ((sampleRateHz shr 8) and 0xFF).toByte()
            data[2] = ((sampleRateHz shr 16) and 0xFF).toByte()
            data[3] = ((sampleRateHz shr 24) and 0xFF).toByte()

            Log.i(TAG, "SET_CUR: bmRequestType=0x${bmRequestType.toString(16)} " +
                "bRequest=0x${bRequest.toString(16)} wValue=0x${wValue.toString(16)} " +
                "wIndex=0x${wIndex.toString(16)} (clockSourceId=$clockSourceId acInterface=$acInterfaceNumber) " +
                "data=[0x${data[0].toUByte().toString(16)} 0x${data[1].toUByte().toString(16)} " +
                "0x${data[2].toUByte().toString(16)} 0x${data[3].toUByte().toString(16)}] ($sampleRateHz Hz)")

            val result = connection.controlTransfer(bmRequestType, bRequest, wValue, wIndex, data, data.size, 1000)

            if (result < 0) {
                Log.e(TAG, "SET_CUR FAILED: result=$result")
            } else {
                Log.i(TAG, "SET_CUR ACCEPTED: result=$result (set $sampleRateHz Hz on clockSource=$clockSourceId)")
            }
            return result
        } finally {
            connection.releaseInterface(acInterface)
            Log.i(TAG, "SET_CUR: releaseInterface($acInterfaceNumber)")
        }
    }
}
