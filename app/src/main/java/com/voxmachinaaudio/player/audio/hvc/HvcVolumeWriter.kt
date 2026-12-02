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

package com.voxmachinaaudio.player.audio.hvc

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.util.Log
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Transport dispatcher for HVC Feature Unit volume control.
 *
 * Encapsulates `SET_CUR` issuance to the Feature Unit volume control register
 * per UAC1 §5.2.2 / UAC2 §5.2.2 / USB §9.3.
 *
 * **Injectable transport (mirrors [HvcClassifier] pattern):** the primary constructor
 * accepts [controlTransferFn], [claimInterfaceFn], and [releaseInterfaceFn] callbacks
 * in place of hard-coupling to [UsbDeviceConnection]. Production callers use the
 * [HvcVolumeWriter.from] factory which wires these to the real connection; tests use
 * the constructor directly with scripted fakes, enabling pure-JVM path-level proof
 * without Android USB framework classes.
 *
 * **Thread model:** [issueVolumeBlocking] is the
 * non-`suspend` wire core — plain synchronous claim→transfer→release, no internal
 * dispatch of its own. It runs on whatever thread the caller supplies, which in
 * production is [com.voxmachinaaudio.player.engine.usb.UsbConnectionManager]'s
 * AC-control thread (reached via `withContext(acDispatcher)` at the call site,
 * PlaybackService's `dispatchHvcSetCurLocked`) — this is what confines the L/R SET_CUR
 * pair to one AC-claim critical section. [setVolumeDb] is a thin `suspend`
 * wrapper retained for callers/tests that want self-dispatching behavior
 * (`withContext(Dispatchers.IO)`); [PlaybackService]'s HVC dispatch path does not
 * use it. charter.E4 compliance: every SET_CUR issuance is logged to both
 * Logcat and [logFn] for diagnostic exports.
 *
 * **No mute-bracketing:**
 * plain `SET_CUR` only — no mute before, no unmute after.
 *
 * @param controlTransferFn   Issues USB control transfers. Signature matches
 *                            [UsbDeviceConnection.controlTransfer]:
 *                            (requestType, request, value, index, buffer, length, timeout) → Int.
 * @param claimInterfaceFn    Claims the AC interface before transfers; receives
 *                            (interfaceId, force) and returns success flag.
 *                            Defaults to returning true for test convenience.
 * @param releaseInterfaceFn  Releases the AC interface after transfers; receives interfaceId.
 *                            No-op default for test convenience.
 * @param logFn               Routes SET_CUR log output into the diagnostic export chain
 *                            alongside other scan output (charter.E4 dual-emission).
 *                            Each line is ALSO emitted to Logcat. Default no-op.
 */
@VisibleForTesting
internal class HvcVolumeWriter(
    private val controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int,
    private val claimInterfaceFn: (Int, Boolean) -> Boolean = { _, _ -> true },
    private val releaseInterfaceFn: (Int) -> Unit = {},
    private val logFn: (String) -> Unit = {},
) {

    companion object {
        private const val TAG = "HvcVolumeWriter"

        // SET_CUR parameters (UAC1 §5.2.2 / UAC2 §5.2.2 / USB §9.3)
        // bmRequestType: host→device, class, interface
        private const val BM_REQUEST_TYPE_OUT: Int = 0x21
        private const val SET_CUR: Int = 0x01
        // Volume Control Selector (wValue high byte)
        private const val VOLUME_CS: Int = 0x02
        // Control transfer timeout — bounded, non-audio-path
        private const val CONTROL_TRANSFER_TIMEOUT_MS: Int = 250

        /**
         * Production factory — wires [controlTransferFn], [claimInterfaceFn], and
         * [releaseInterfaceFn] to the real [UsbDeviceConnection] and [UsbDevice].
         *
         * Mirrors [HvcClassifier.from] — same construction pattern for consistency and
         * test-substitutability.
         *
         * @param device      The attached USB device (used to look up [UsbInterface] for claim).
         * @param connection  The open USB device connection.
         * @param logFn       Log routing callback; default no-op.
         */
        fun from(
            device: UsbDevice,
            connection: UsbDeviceConnection,
            logFn: (String) -> Unit = {},
        ): HvcVolumeWriter = HvcVolumeWriter(
            controlTransferFn = { rt, req, v, idx, buf, len, to ->
                connection.controlTransfer(rt, req, v, idx, buf, len, to)
            },
            claimInterfaceFn  = { ifaceId, force ->
                val iface = (0 until device.interfaceCount)
                    .map { device.getInterface(it) }
                    .firstOrNull { it.id == ifaceId }
                if (iface != null) connection.claimInterface(iface, force) else false
            },
            releaseInterfaceFn = { ifaceId ->
                val iface = (0 until device.interfaceCount)
                    .map { device.getInterface(it) }
                    .firstOrNull { it.id == ifaceId }
                if (iface != null) connection.releaseInterface(iface)
            },
            logFn = logFn,
        )

        /**
         * Encode a dB value to the Q7.8 LE 2-byte buffer format used by USB Audio Class.
         *
         * Spec: 1 unit = 1/256 dB. `0x0000` = 0 dB, `0x0100` = +1 dB, `0xFF00` = -1 dB.
         * Same encoding under UAC1 §5.2.2.4.3.2 and UAC2 §5.2.5.7.1.
         *
         * @param db     Value in dB (e.g. -20.0f).
         * @param buffer Caller-supplied 2-byte array. Modified in place.
         */
        fun encodeQ78(db: Float, buffer: ByteArray) {
            require(buffer.size >= 2) { "encodeQ78: buffer must be at least 2 bytes" }
            val raw = Math.round(db * 256.0f).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            buffer[0] = (raw and 0xFF).toByte()
            buffer[1] = ((raw shr 8) and 0xFF).toByte()
        }
    }

    /**
     * Issue a `SET_CUR` Volume Control request to the Feature Unit.
     *
     * Dispatches to [Dispatchers.IO] so callers (binder thread, Main, etc.) are never
     * blocked on USB control transfer latency. Audio callback thread is never touched.
     *
     * **Range clamping:** the [db] parameter should already be clamped to the DAC's usable
     * range by the caller (PlaybackService uses [HvcVolumeRange] for this). This method does
     * not re-validate the range — it trusts the caller to have done so.
     *
     * **claim/release bracket:** mirrors the [HvcClassifier.validateVolumeRange] pattern.
     * The AC interface is claimed before the class-specific transfer and released in a
     * `finally` block. On claim failure, returns false immediately without issuing SET_CUR.
     *
     * **Logging (charter.E4 dual-emission):** full parameter breakdown logged to both
     * Logcat and [logFn] on issuance and result.
     *
     * @param channelSelector  USB Audio channel: `0x00` = master, `0x01` = left, `0x02` = right.
     * @param db               Volume setpoint in dB. Caller is responsible for range clamping.
     * @param fuId             Feature Unit entity ID (for wIndex high byte).
     * @param acInterfaceNumber Audio Control interface number (for claim + wIndex low byte).
     * @return true if the control transfer completed with a non-negative result code;
     *         false on claim failure or transfer error (negative result code).
     */
    suspend fun setVolumeDb(
        channelSelector: Int,
        db: Float,
        fuId: Int,
        acInterfaceNumber: Int,
    ): Boolean = withContext(Dispatchers.IO) {
        issueVolumeBlocking(channelSelector, db, fuId, acInterfaceNumber)
    }

    /**
     * Non-`suspend` wire core of [setVolumeDb].
     * Plain synchronous claim→transfer→release; no `withContext`/`suspend` anywhere in
     * this function, so it can be submitted directly to
     * [com.voxmachinaaudio.player.engine.usb.UsbConnectionManager]'s AC-control
     * thread (via `acExecutor.submit` under the hood of
     * [com.voxmachinaaudio.player.engine.usb.UsbConnectionManager.acDispatcher]'s
     * `withContext` hop) without a second dispatch. Caller is responsible for thread
     * placement — see [setVolumeDb]'s KDoc thread-model note.
     *
     * Same parameters, same wire format, same return contract as [setVolumeDb].
     */
    fun issueVolumeBlocking(
        channelSelector: Int,
        db: Float,
        fuId: Int,
        acInterfaceNumber: Int,
    ): Boolean {
        val wValue = (VOLUME_CS shl 8) or channelSelector
        val wIndex = (fuId shl 8) or acInterfaceNumber

        val buf = ByteArray(2)
        encodeQ78(db, buf)

        val issueMsg = "issueVolumeBlocking: SET_CUR — " +
            "bmRequestType=0x${BM_REQUEST_TYPE_OUT.toString(16)} " +
            "bRequest=0x${SET_CUR.toString(16)} " +
            "wValue=0x${wValue.toString(16)} (volumeCS=$VOLUME_CS ch=$channelSelector) " +
            "wIndex=0x${wIndex.toString(16)} (fuId=$fuId acIface=$acInterfaceNumber) " +
            "db=$db " +
            "buf=[0x${(buf[0].toInt() and 0xFF).toString(16).padStart(2,'0')} " +
            "0x${(buf[1].toInt() and 0xFF).toString(16).padStart(2,'0')}]"
        Log.i(TAG, issueMsg); logFn(issueMsg)

        val claimed = claimInterfaceFn(acInterfaceNumber, /* force = */ true)
        val claimMsg = "issueVolumeBlocking: claimInterface($acInterfaceNumber) = $claimed"
        Log.i(TAG, claimMsg); logFn(claimMsg)

        if (!claimed) {
            val msg = "WARN: issueVolumeBlocking: claimInterface failed — SET_CUR aborted"
            Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
            return false
        }

        val result: Int
        try {
            result = controlTransferFn(
                BM_REQUEST_TYPE_OUT, SET_CUR, wValue, wIndex,
                buf, buf.size, CONTROL_TRANSFER_TIMEOUT_MS,
            )
        } finally {
            releaseInterfaceFn(acInterfaceNumber)
            val releaseMsg = "issueVolumeBlocking: releaseInterface($acInterfaceNumber)"
            Log.i(TAG, releaseMsg); logFn(releaseMsg)
        }

        val resultMsg = "issueVolumeBlocking: SET_CUR result=$result"
        if (result >= 0) {
            Log.i(TAG, resultMsg); logFn(resultMsg)
        } else {
            Log.w(TAG, resultMsg); logFn("WARN: $resultMsg")
        }

        return result >= 0
    }
}
