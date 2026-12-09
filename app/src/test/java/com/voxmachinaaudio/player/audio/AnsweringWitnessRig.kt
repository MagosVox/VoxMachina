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
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.Parcelable
import org.junit.Assert.assertNull
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * A scripted [UsbDeviceConnection] that serves a raw descriptor blob and answers every control
 * transfer with -1 (so rate discovery takes its fallback path and the HVC witness reads nothing).
 * It is a separate shadow from the session tests' scripted connection: that one has no
 * `getRawDescriptors` and throws on the GET_RANGE transfer a scan issues.
 */
@Implements(UsbDeviceConnection::class)
class RawDescriptorConnectionShadow {
    var raw: ByteArray? = null

    /** Every control transfer issued, as (requestType, request, value, index). */
    val transfers = mutableListOf<List<Int>>()

    @Implementation
    fun getRawDescriptors(): ByteArray? = raw

    @Implementation
    fun getFileDescriptor(): Int = 42

    @Implementation
    fun claimInterface(iface: UsbInterface, force: Boolean): Boolean = true

    @Implementation
    fun releaseInterface(iface: UsbInterface): Boolean = true

    @Implementation
    fun controlTransfer(
        requestType: Int, request: Int, value: Int, index: Int,
        buffer: ByteArray?, length: Int, timeout: Int,
    ): Int {
        transfers += listOf(requestType, request, value, index)
        return -1
    }
}

/**
 * Synthetic USB descriptor fixtures that emit BOTH views of one device from one model: the raw
 * descriptor blob (`UsbDeviceConnection.rawDescriptors`) and the Android `UsbDevice` object graph
 * (flattened over every configuration, as the framework does), then drive the public
 * [DescriptorScanner.scan] over them. One model, two views, so the two cannot disagree.
 */
internal object AnsweringRig {

    /** One endpoint: [wMaxPacketSize] is the RAW descriptor value (transaction bits included). */
    class Ep(val address: Int, val attributes: Int, val wMaxPacketSize: Int, val interval: Int)

    /** One interface alt as the Android framework presents it. */
    class AndroidIface(val id: Int, val alt: Int, val cls: Int, val sub: Int, val proto: Int, val eps: List<Ep>)

    /** Raw bytes, plus the Android interface they declare (null for non-interface descriptors). */
    class Piece(val bytes: ByteArray, val iface: AndroidIface? = null)

    // ---- endpoint attribute shorthands (bmAttributes) ----
    const val ISO_ASYNC_DATA = 0x05          // OUT data, asynchronous
    const val ISO_ADAPTIVE_DATA = 0x09
    const val ISO_SYNC_DATA = 0x0D
    const val ISO_ASYNC_IMPLICIT_IN = 0x25   // asynchronous, usage = implicit feedback data
    const val ISO_ASYNC_DATA_IN = 0x05       // an ordinary IN data endpoint (usage = data)
    const val ISO_FEEDBACK = 0x11            // sync none, usage = feedback

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun piece(vararg v: Int) = Piece(bytes(*v))
    private fun lo(v: Int) = v and 0xFF
    private fun hi(v: Int) = (v shr 8) and 0xFF

    // ---- raw descriptor builders (layouts as in DescriptorScannerTest) ----

    fun iad(first: Int, count: Int, functionClass: Int = 1): List<Piece> =
        listOf(piece(8, 0x0B, first, count, functionClass, 0, 0x20, 0))

    /** A UAC2 AudioControl interface: header, clock source 1, USB-streaming terminals 42/20 and 41/22. */
    fun ac2(num: Int): List<Piece> = listOf(
        Piece(bytes(9, 4, num, 0, 0, 1, 1, 0x20, 0), AndroidIface(num, 0, 1, 1, 0x20, emptyList())),
        piece(9, 0x24, 0x01, 0x00, 0x02, 8, 0x4D, 0, 0),
        piece(8, 0x24, 0x0A, 1, 3, 0x07, 0, 0),
        piece(17, 0x24, 0x02, 42, 0x01, 0x01, 0, 1, 4, 0, 0, 0, 0, 0, 0, 0, 0),
        piece(12, 0x24, 0x03, 20, 0x01, 0x03, 0, 42, 1, 0, 0, 0),
        piece(17, 0x24, 0x02, 41, 0x01, 0x02, 0, 1, 4, 0, 0, 0, 0, 0, 0, 0, 0),
        piece(12, 0x24, 0x03, 22, 0x01, 0x01, 0, 41, 1, 0, 0, 0),
    )

    /** A UAC1 AudioControl interface: header (bcdADC 1.00) and one terminal pair. */
    fun ac1(num: Int): List<Piece> = listOf(
        Piece(bytes(9, 4, num, 0, 0, 1, 1, 0, 0), AndroidIface(num, 0, 1, 1, 0, emptyList())),
        piece(9, 0x24, 0x01, 0x00, 0x01, 0x28, 0, 1, 1),
        piece(12, 0x24, 0x02, 1, 0x01, 0x01, 0, 2, 3, 0, 0, 0),
        piece(9, 0x24, 0x03, 2, 0x01, 0x03, 0, 1, 0),
    )

    /** The zero-bandwidth alt 0 of a streaming interface. */
    fun zeroAlt(iface: Int, uac2: Boolean = true): List<Piece> = listOf(
        Piece(
            bytes(9, 4, iface, 0, 0, 1, 2, if (uac2) 0x20 else 0, 0),
            AndroidIface(iface, 0, 1, 2, if (uac2) 0x20 else 0, emptyList()),
        ),
    )

    /** A streaming alt carrying [eps] (one standard endpoint plus its class-specific one each). */
    fun streamAlt(
        iface: Int, alt: Int, link: Int, eps: List<Ep>,
        uac2: Boolean = true, channels: Int = 2, subslot: Int = 4, bits: Int = 24,
        formatType: Int = 1, withGeneral: Boolean = true,
    ): List<Piece> {
        val out = mutableListOf<Piece>()
        out += Piece(
            bytes(9, 4, iface, alt, eps.size, 1, 2, if (uac2) 0x20 else 0, 0),
            AndroidIface(iface, alt, 1, 2, if (uac2) 0x20 else 0, eps),
        )
        if (uac2) {
            if (withGeneral) out += piece(16, 0x24, 0x01, link, 0, 1, 1, 0, 0, 0, channels, 0, 0, 0, 0, 0)
            out += piece(6, 0x24, 0x02, formatType, subslot, bits)
        } else {
            out += piece(7, 0x24, 0x01, link, 1, 1, 0)
            out += piece(11, 0x24, 0x02, 1, channels, subslot, bits, 1, 0x44, 0xAC, 0x00)
        }
        for (ep in eps) {
            if (uac2) {
                out += piece(7, 5, ep.address, ep.attributes, lo(ep.wMaxPacketSize), hi(ep.wMaxPacketSize), ep.interval)
                out += piece(8, 0x25, 0x01, 0, 0, 0, 0, 0)
            } else {
                out += piece(9, 5, ep.address, ep.attributes, lo(ep.wMaxPacketSize), hi(ep.wMaxPacketSize), ep.interval, 0, 0)
                out += piece(7, 0x25, 0x01, 0x01, 0, 0, 0)
            }
        }
        return out
    }

    /**
     * One audio function: [iad] (optional) over [ac]..; the AC interface [ac]; playback interface
     * [play] alt 1 (OUT [out] plus [feedback]); and one capture interface per entry of [captures]
     * (interface number to its IN endpoint), each with a zero alt and alt 1.
     */
    fun function(
        ac: Int = 0, play: Int = 1, out: Ep = Ep(0x01, ISO_ASYNC_DATA, 400, 1),
        feedback: Ep? = null, captures: List<Pair<Int, Ep>> = emptyList(),
        withIad: Boolean = true, uac2: Boolean = true,
    ): List<Piece> {
        val ifaces = listOf(ac, play) + captures.map { it.first }
        val first = ifaces.min()
        val count = ifaces.max() - first + 1
        var all = emptyList<Piece>()
        if (withIad) all += iad(first, count)
        all += if (uac2) ac2(ac) else ac1(ac)
        all += zeroAlt(play, uac2) + streamAlt(play, 1, 42, listOfNotNull(out, feedback), uac2)
        for ((num, ep) in captures) all += zeroAlt(num, uac2) + streamAlt(num, 1, 22, listOf(ep), uac2, channels = 4)
        return all
    }

    // ---- assembly ----

    fun config(value: Int, vararg groups: List<Piece>): List<Piece> {
        val body = groups.flatMap { it }
        val interfaceCount = body.mapNotNull { it.iface?.id }.distinct().size
        val total = 9 + body.sumOf { it.bytes.size }
        return listOf(piece(9, 2, lo(total), hi(total), interfaceCount, value, 0, 0x80, 250)) + body
    }

    /** The blob: an 18-byte device descriptor (bcdUSB 2.00) followed by each configuration. */
    fun blob(configs: List<List<Piece>>): ByteArray {
        val device = bytes(18, 1, 0x00, 0x02, 0xEF, 2, 1, 64, 0x34, 0x12, 0x78, 0x56, 0x01, 0x01, 0, 0, 0, configs.size)
        return device + configs.flatMap { cfg -> cfg.map { it.bytes } }.fold(ByteArray(0)) { a, b -> a + b }
    }

    /** The control transfers the most recent [scan] issued, in order. */
    var lastTransfers: List<List<Int>> = emptyList()
        private set

    /** Scans [configs] through the public scanner, as Robolectric sdk-33. Fails on a scan error. */
    fun scan(configs: List<List<Piece>>): ScannerResult {
        val raw = blob(configs)
        val ifaces = configs.flatMap { cfg -> cfg.mapNotNull { it.iface } }.map { androidInterface(it) }
        val device: UsbDevice = ReflectionHelpers.callConstructor(UsbDevice::class.java)
        ReflectionHelpers.setField(device, "mInterfaces", ifaces.toTypedArray())
        ReflectionHelpers.setField(device, "mName", "/dev/bus/usb/001/002")
        ReflectionHelpers.setField(device, "mVendorId", 0x1234)
        ReflectionHelpers.setField(device, "mProductId", 0x5678)
        val connection: UsbDeviceConnection = ReflectionHelpers.callConstructor(
            UsbDeviceConnection::class.java, ClassParameter.from(UsbDevice::class.java, device),
        )
        val shadow = Shadow.extract<RawDescriptorConnectionShadow>(connection)
        shadow.raw = raw
        val result = DescriptorScanner.scan(device, connection, RuntimeEnvironment.getApplication())
        lastTransfers = shadow.transfers.toList()
        assertNull("scan must not fail (a swallowed error would empty the profile list):\n${result.logLines.takeLast(12).joinToString("\n")}", result.error)
        return result
    }

    fun scan(vararg groups: List<Piece>): ScannerResult = scan(listOf(config(1, *groups)))

    private fun androidInterface(spec: AndroidIface): UsbInterface {
        val itf = ReflectionHelpers.callConstructor(
            UsbInterface::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, spec.id),
            ClassParameter.from(Int::class.javaPrimitiveType, spec.alt),
            ClassParameter.from(String::class.java, "if${spec.id}"),
            ClassParameter.from(Int::class.javaPrimitiveType, spec.cls),
            ClassParameter.from(Int::class.javaPrimitiveType, spec.sub),
            ClassParameter.from(Int::class.javaPrimitiveType, spec.proto),
        )
        val endpoints = spec.eps.map { ep ->
            ReflectionHelpers.callConstructor(
                UsbEndpoint::class.java,
                ClassParameter.from(Int::class.javaPrimitiveType, ep.address),
                ClassParameter.from(Int::class.javaPrimitiveType, ep.attributes),
                ClassParameter.from(Int::class.javaPrimitiveType, ep.wMaxPacketSize),
                ClassParameter.from(Int::class.javaPrimitiveType, ep.interval),
            )
        }
        ReflectionHelpers.setField(itf, "mEndpoints", endpoints.toTypedArray<Parcelable>())
        return itf
    }
}
