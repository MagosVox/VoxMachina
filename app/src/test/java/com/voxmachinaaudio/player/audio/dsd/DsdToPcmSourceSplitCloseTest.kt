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

package com.voxmachinaaudio.player.audio.dsd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Rite of the Released Measure, G3a: the split close of [DsdToPcmSource] that [com.voxmachinaaudio.player.data.loudness.BoundedPcmFloatSource]
 * drives. Plain JVM through the decimator seam, with a fake decimator and a fake byte reader that only count closes and
 * record their order; no native library.
 *
 * A NEW file, not an addition to `DsdToPcmSourceStateMachineTest`, whose heretical twin is held in parity by
 * `DsdLaneTestMirrorParityTest`; the split close exists only on the engine class.
 */
class DsdToPcmSourceSplitCloseTest {

    private class Order {
        val events = ArrayList<String>()
    }

    private class FakeReader(private val order: Order) : DsdByteReader {
        override val channelCount = 2
        override val dsdRateHz = 2_822_400L
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isExhausted = false
        override val isSeekable = false
        override fun readBytes(output: ByteArray, bytesPerChannel: Int) = 0
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() { order.events += "byteSource" }
    }

    private class FakeDecimator(private val order: Order, private val failClose: Boolean = false) : DsdDecimator {
        override val bytesPerFrame = 64
        override val leadingTrimFrames = 0
        override fun framesFor(dsdBytes: Int) = dsdBytes / 2 / bytesPerFrame
        override fun process(dsdData: ByteArray, dsdBytes: Int, pcmOut: FloatArray, maxOutputFrames: Int) = 0
        override fun flush(pcmOut: FloatArray, maxOutputFrames: Int) = 0
        override fun reset() {}
        override fun close() {
            order.events += "decimator"
            if (failClose) throw IllegalStateException("native close failed")
        }
    }

    private fun source(order: Order, failClose: Boolean = false) = DsdToPcmSource(
        dsdSource = FakeReader(order),
        targetOutputRateHz = 352_800,
    ) { _, _, _ -> FakeDecimator(order, failClose) }

    // TA1: closeByteSource() on a fresh source; asserts only the byte source closed (the decimator did not).
    // TA2: a stuck read can be unblocked at once without freeing the native handle it is inside.
    // TA3: G3a close rule (the byte source's close is the cross-thread-safe half).
    @Test
    fun `closeByteSource closes the byte source and never the decimator`() {
        val order = Order()
        source(order).closeByteSource()
        assertEquals(listOf("byteSource"), order.events)
    }

    // TA1: closeDecimator() on a fresh source; asserts only the decimator closed.
    // TA2: the native handle is freed by its last user without touching the descriptor that was already closed.
    // TA3: G3a close rule (the decimator's close is the half that must not race a read).
    @Test
    fun `closeDecimator closes the decimator and never the byte source`() {
        val order = Order()
        source(order).closeDecimator()
        assertEquals(listOf("decimator"), order.events)
    }

    // TA1: close(); asserts the decimator closes first, then the byte source (the order it always had).
    // TA2: a finished decode releases its resources as before the split.
    // TA3: G3a (close() is unchanged in order and in its try/finally).
    @Test
    fun `close is the decimator then the byte source`() {
        val order = Order()
        source(order).close()
        assertEquals(listOf("decimator", "byteSource"), order.events)
    }

    // TA1: a decimator whose close throws; asserts close() still closes the byte source and rethrows.
    // TA2: a native close failure cannot leak the descriptor.
    // TA3: G3a (the finally that closes the byte source survives the split).
    @Test
    fun `close still closes the byte source when the decimator close throws`() {
        val order = Order()
        assertThrows(IllegalStateException::class.java) { source(order, failClose = true).close() }
        assertEquals(listOf("decimator", "byteSource"), order.events)
    }
}
