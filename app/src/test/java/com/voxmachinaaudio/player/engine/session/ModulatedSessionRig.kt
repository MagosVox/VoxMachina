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

package com.voxmachinaaudio.player.engine.session

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PackedAudioBuffer
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.UsbByteSink
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The shared rig of the session tests that run the REAL [PacedStreamingSession.start] on a worker thread
 * over a scripted USB connection (Robolectric sdk-33 with [ScriptedUsbDeviceConnectionShadow]): the
 * device and connection built by reflection, a DSD64 native wire description (88 200 packed frames per
 * second, stereo, 4-byte subslots, 8 bytes per frame), and the two DECLARED fakes - a recording INLINE
 * sink (a `NativeUsbByteSink` is JNI) and a DSD reader that never delivers. Declared seams for the
 * attestation standard (`Doctrine/test_attestation_charter.md`).
 */
internal object ModulatedSessionRig {

    /** The DSD64 native-wire alternate: UAC1, 4-byte subslot, one rate (88 200 packed frames per second). */
    fun dsdProfile() = DescriptorProfile(
        interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS, channelCount = 2, subslotSize = 4,
        bitResolution = 32, maxPacketSize = 1024, sampleRates = setOf(DSD64_FRAME_RATE_HZ), isUac1 = true,
        endpointSamplingFreqControl = true, formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
    )

    fun dsdSpec() = StreamSpec(
        sampleRateHz = DSD64_FRAME_RATE_HZ, channelCount = 2, subslotSize = 4, bitResolution = 32,
        payloadFormat = PayloadFormat.DSD_RAW, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    const val DSD64_FRAME_RATE_HZ = 88_200

    fun audioStreamingInterface(): UsbInterface = ReflectionHelpers.callConstructor(
        UsbInterface::class.java,
        ClassParameter.from(Int::class.javaPrimitiveType, 1),
        ClassParameter.from(Int::class.javaPrimitiveType, 1),
        ClassParameter.from(String::class.java, "AS"),
        ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_CLASS_AUDIO),
        ClassParameter.from(Int::class.javaPrimitiveType, 0x02),
        ClassParameter.from(Int::class.javaPrimitiveType, 0),
    )

    /** A device with one audio streaming interface and a connection whose UAC1 SET_CUR reads back [rateHz]. */
    fun deviceAndConnection(rateHz: Int): Pair<UsbDevice, UsbDeviceConnection> {
        val device: UsbDevice = ReflectionHelpers.callConstructor(UsbDevice::class.java)
        ReflectionHelpers.setField(device, "mInterfaces", arrayOf(audioStreamingInterface()))
        val connection: UsbDeviceConnection = ReflectionHelpers.callConstructor(
            UsbDeviceConnection::class.java, ClassParameter.from(UsbDevice::class.java, device),
        )
        val shadow = Shadow.extract<ScriptedUsbDeviceConnectionShadow>(connection)
        shadow.events = CopyOnWriteArrayList<String>()
        shadow.getCurAnswers = listOf(rateHz)
        return device to connection
    }

    /** An INLINE sink that records every write, in order, and counts the writes. */
    class RecordingSink : UsbByteSink {
        private val written = ArrayList<ByteArray>()
        @Volatile var writes = 0
        override fun open(deviceFd: Int, endpointProfile: DescriptorProfile, streamSpec: StreamSpec) {}
        override fun notifySetCurResult(succeeded: Boolean) {}
        override fun write(buffer: PackedAudioBuffer) {
            synchronized(written) { written += buffer.bytes.copyOf() }
            writes++
        }
        override fun close() {}
        override fun diagnostics(): TransportDiagnostics = TransportDiagnostics()

        /** Every write so far, in order (the pre-roll and any inserted silence included). */
        fun recordedWrites(): List<ByteArray> = synchronized(written) { ArrayList(written) }
    }

    /** A DSD reader that never delivers a byte and never ends: every pacing iteration over it is Starved. */
    class NeverDeliversDsd : DsdByteReader {
        override val channelCount: Int = 2
        override val dsdRateHz: Long = DsdRate.DSD64.bitRateHz
        override val dsdRate: DsdRate = DsdRate.DSD64
        override val isExhausted: Boolean = false
        override val isSeekable: Boolean = false
        @Volatile var reads = 0
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            reads++
            return 0
        }
        override fun seekTo(dsdByteOffsetPerChannel: Long): Long = 0L
        override fun close() {}
    }
}
