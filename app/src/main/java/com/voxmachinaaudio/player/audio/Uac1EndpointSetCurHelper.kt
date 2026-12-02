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

import android.util.Log

/** Matches [android.hardware.usb.UsbDeviceConnection.controlTransfer]:
 *  (requestType, request, value, index, buffer, length, timeout) -> bytes transferred or < 0.
 *  The injectable shape both UAC1 endpoint transfers take. */
typealias Uac1ControlTransferFn = (Int, Int, Int, Int, ByteArray, Int, Int) -> Int

/**
 * UAC1 endpoint sample-frequency control transfers.
 *
 * USB Audio 1.0 §5.2.3.2.3.1 — Sampling Frequency Control (endpoint control, Table 5-58, p.96):
 *   SET_CUR: bmRequestType=0x22 (host→device, class, endpoint)
 *            bRequest=0x01, wValue=0x0100, wIndex=endpointAddress, data=3 bytes LE
 *   GET_CUR: bmRequestType=0xA2 (device→host, class, endpoint)
 *            bRequest=0x81, wValue=0x0100, wIndex=endpointAddress, data=3 bytes LE
 *
 * Parallel to [SetCurHelper] (UAC2 Clock Source), never called from the same path.
 * No AC interface claim needed — the endpoint is already claimed via SET_INTERFACE.
 *
 * Both transfers are issued through an injected
 * `controlTransfer`-shaped lambda ([Uac1ControlTransferFn]) rather than a bound
 * [android.hardware.usb.UsbDeviceConnection], so the configurator that sequences them
 * (`Uac1StreamConfigurator`) is JVM-testable through its `Uac1EndpointIo` seam. Production
 * wires the lambda straight to `connection.controlTransfer` with no argument transformation
 * (the `Uac2ClockPollIo.from` idiom).
 *
 * @see SetCurHelper for the UAC2 equivalent
 */
object Uac1EndpointSetCurHelper {

    private const val TAG = "Uac1EpSetCur"

    /** Control-transfer timeout for both the SET_CUR and the GET_CUR, in ms. */
    const val TRANSFER_TIMEOUT_MS = 1000

    /**
     * Issues SET_CUR(SAMPLING_FREQ_CONTROL) to a UAC1 isochronous endpoint.
     *
     * @return bytes transferred: 3 = success, 0 = data stage not delivered,
     *         negative = transfer error.
     */
    fun issueSetCurSamplingFrequency(
        transfer: Uac1ControlTransferFn,
        endpointAddress: Int,
        sampleRateHz: Int,
    ): Int {
        val data = encodeSamplingFrequency(sampleRateHz)

        Log.i(TAG, "SET_CUR: endpoint=0x${endpointAddress.toString(16)} " +
            "$sampleRateHz Hz [${data[0].toUByte().toString(16)} " +
            "${data[1].toUByte().toString(16)} ${data[2].toUByte().toString(16)}]")

        val result = transfer(
            SET_CUR_REQUEST_TYPE, SET_CUR_REQUEST, SAMPLING_FREQ_CONTROL_WVALUE, endpointAddress,
            data, data.size, TRANSFER_TIMEOUT_MS,
        )

        if (result != data.size) {
            Log.e(TAG, "SET_CUR FAILED: result=$result (expected ${data.size})")
        } else {
            Log.i(TAG, "SET_CUR transferred: $sampleRateHz Hz on endpoint=0x${endpointAddress.toString(16)} " +
                "(acceptance is the GET_CUR report's to give — §5.2.3.2.3.1)")
        }
        return result
    }

    /**
     * Issues GET_CUR(SAMPLING_FREQ_CONTROL) to read the endpoint's reported rate.
     *
     * @return the decoded 3-byte value, or null when fewer than 3 bytes came back. The
     *   value is RAW — the plausibility rule ([UsbIsoMath.isInformativeReadback]) is the
     *   caller's to apply; 0 and above-ceiling values are returned as read.
     */
    fun issueGetCurSamplingFrequency(
        transfer: Uac1ControlTransferFn,
        endpointAddress: Int,
    ): Int? {
        val data = ByteArray(3)
        val result = transfer(
            GET_CUR_REQUEST_TYPE, GET_CUR_REQUEST, SAMPLING_FREQ_CONTROL_WVALUE, endpointAddress,
            data, data.size, TRANSFER_TIMEOUT_MS,
        )

        if (result != data.size) {
            Log.e(TAG, "GET_CUR FAILED: result=$result (expected ${data.size}) " +
                "endpoint=0x${endpointAddress.toString(16)}")
            return null
        }

        val rate = decodeSamplingFrequency(data)
        Log.i(TAG, "GET_CUR: $rate Hz from endpoint=0x${endpointAddress.toString(16)}")
        return rate
    }

    /** Encode a sample rate as 3 bytes (size per USB Audio 1.0 §5.2.3.2.3.1 Table 5-58), little-endian
     *  per USB 2.0 §8.1 p.195 (multi-byte fields in standard requests travel LSB first; UAC1 states no
     *  byte order of its own, so the clause applies by extension; mainline `sound/usb/clock.c`
     *  @ v7.3-rc7 :482-484 encodes the same way). */
    @JvmStatic
    internal fun encodeSamplingFrequency(sampleRateHz: Int): ByteArray {
        val data = ByteArray(3)
        data[0] = (sampleRateHz and 0xFF).toByte()
        data[1] = ((sampleRateHz shr 8) and 0xFF).toByte()
        data[2] = ((sampleRateHz shr 16) and 0xFF).toByte()
        return data
    }

    /** Decode a 3-byte sample rate (size per USB Audio 1.0 §5.2.3.2.3.1 Table 5-58), little-endian
     *  per USB 2.0 §8.1 p.195 (mainline `clock.c` @ v7.3-rc7 :514 decodes the same way). */
    @JvmStatic
    internal fun decodeSamplingFrequency(data: ByteArray): Int {
        require(data.size >= 3) { "Need at least 3 bytes, got ${data.size}" }
        return (data[0].toInt() and 0xFF) or
            ((data[1].toInt() and 0xFF) shl 8) or
            ((data[2].toInt() and 0xFF) shl 16)
    }

    /** SET_CUR bmRequestType (host→device, class, endpoint). */
    internal const val SET_CUR_REQUEST_TYPE = 0x22
    /** SET_CUR bRequest. */
    internal const val SET_CUR_REQUEST = 0x01
    /** GET_CUR bmRequestType (device→host, class, endpoint). */
    internal const val GET_CUR_REQUEST_TYPE = 0xA2
    /** GET_CUR bRequest. */
    internal const val GET_CUR_REQUEST = 0x81
    /** SAMPLING_FREQ_CONTROL wValue. */
    internal const val SAMPLING_FREQ_CONTROL_WVALUE = 0x0100
}
