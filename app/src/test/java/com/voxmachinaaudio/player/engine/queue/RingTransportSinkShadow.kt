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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.NativeUsbByteSink
import com.voxmachinaaudio.player.audio.PackedAudioBuffer
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
/**
 * The native sink as a ring over a byte log. It holds up to six seconds; what is written beyond that has been heard, and
 * once nothing has been written for a second (and it is not paused) the rest has been heard too. A withdrawal does what
 * the native one does: it keeps the guard, copies the oldest bytes beyond it, and discards everything beyond the guard,
 * so the log is what the listener hears. [hold] stops the writer at a chosen point so a test can act there.
 */
@Implements(className = "com.voxmachinaaudio.player.audio.NativeUsbByteSink", isInAndroidSdk = false)
class RingTransportSinkShadow {
    @Implementation
    fun open(deviceFd: Int, endpointProfile: DescriptorProfile, streamSpec: StreamSpec) = Unit

    @Implementation
    fun notifySetCurResult(succeeded: Boolean) = Unit

    @Implementation
    fun write(buffer: PackedAudioBuffer) {
        Ring.append(buffer.bytes, buffer.frameCount * BYTES_PER_FRAME)
    }

    @Implementation
    fun transportStrategy(): Int = 1

    @Implementation
    fun sourceDepthBytes(): Int = Ring.depth()

    @Implementation
    fun reservoirFillBytes(): Int = Ring.depth()

    @Implementation
    fun pipelineDepthBytes(): Int = Ring.depth()

    @Implementation
    fun reservoirCapacityBytes(): Int = Ring.capacity

    @Implementation
    fun cumulativeWrittenBytes(): Long = Ring.written

    @Implementation
    fun flushReservoir(): Boolean {
        Ring.flush()
        return true
    }

    @Implementation
    fun withdrawReservoir(
        guardBytes: Int, maxBytes: Int, minBytes: Int, out: java.nio.ByteBuffer, hold: Boolean, cutPairOut: FloatArray,
    ): Int = Ring.withdraw(guardBytes, maxBytes, minBytes, out, cutPairOut)

    @Implementation
    fun pauseDrain(): Boolean {
        Ring.paused = true
        return true
    }

    @Implementation
    fun resumeDrain() = Ring.resume()

    @Implementation
    fun setPauseState(paused: Boolean) {
        if (paused) Ring.paused = true else Ring.resume()
    }

    @Implementation
    fun setBoundaryMarker(epoch: Int) = Ring.mark(epoch)

    @Implementation
    fun clearBoundaryMarkers() = Ring.clearMarkers()

    @Implementation
    fun consumeBoundaryEvents(): IntArray? = Ring.due()

    @Implementation
    fun workerTid(): Int = -1

    @Implementation
    fun lastHandshakeWaitMs(): Long = 0L

    @Implementation
    fun diagnostics(): TransportDiagnostics = TransportDiagnostics()

    @Implementation
    fun close() = Unit

    /** One withdrawal as it happened: absolute byte positions in the log. */
    data class Withdrawal(val cutByte: Long, val copied: Int, val discarded: Long)

    object Ring {
        private var data = ByteArray(1 shl 22)
        var written = 0L
            private set
        private var heard = 0L
        private var lastWriteNs = System.nanoTime()
        private var writes = 0
        @Volatile var paused = false
        var capacity = CAPACITY

        /** How long without a write before the rest counts as heard. */
        var quietNs = 1_000_000_000L

        /**
         * A longer quiet to apply while nothing has been withdrawn; 0 for none. A test that cuts a running writer sets it, so
         * that a writer merely descheduled on a loaded machine is not taken for one that has stopped, which would leave the
         * cut less to take.
         */
        var quietBeforeCutNs = 0L

        /** Holds the writer at this many writes after a withdrawal; 0 for none. */
        @Volatile var holdAfterWithdrawal = 0
        @Volatile private var holding = false
        private var writesAfter = 0
        private val markers = ArrayList<Pair<Int, Long>>()
        val withdrawals = CopyOnWriteArrayList<Withdrawal>()

        /** Bytes the device drains between the caller's last fill reading and its next withdrawal. */
        @Volatile var drainBeforeWithdraw = 0

        private var holdAt = Long.MAX_VALUE
        private var held = CountDownLatch(1)
        private val go = Semaphore(0)

        @Synchronized
        fun reset() {
            written = 0L
            heard = 0L
            writes = 0
            paused = false
            lastWriteNs = System.nanoTime()
            markers.clear()
            withdrawals.clear()
            drainBeforeWithdraw = 0
            holdAt = Long.MAX_VALUE
            go.drainPermits()
            capacity = CAPACITY
            quietNs = 1_000_000_000L
            quietBeforeCutNs = 0L
            holdAfterWithdrawal = 0
            holding = false
            writesAfter = 0
        }

        /** Stop the writer once [bytes] have been written in all. */
        @Synchronized
        fun hold(bytes: Long) {
            holdAt = bytes
            held = CountDownLatch(1)
        }

        fun awaitHeld() = assertTrue("the writer reaches the held point", held.await(10, TimeUnit.SECONDS))

        /** Lets a held writer go; nothing when it is not held. */
        fun release() {
            synchronized(this) {
                if (!holding) return
                holding = false
                lastWriteNs = System.nanoTime()
            }
            go.release()
        }

        /** Arms [awaitHeld] for the [writes]th write after the next withdrawal. */
        @Synchronized
        fun holdAfter(writes: Int) {
            holdAfterWithdrawal = writes
            writesAfter = 0
            held = CountDownLatch(1)
        }

        fun append(bytes: ByteArray, length: Int) {
            val stop: Boolean
            synchronized(this) {
                while (written + length > data.size) data = data.copyOf(data.size * 2)
                System.arraycopy(bytes, 0, data, written.toInt(), length)
                written += length
                heard = maxOf(heard, written - capacity)
                lastWriteNs = System.nanoTime()
                var due = written >= holdAt
                if (due) holdAt = Long.MAX_VALUE
                if (holdAfterWithdrawal > 0 && withdrawals.isNotEmpty() && ++writesAfter == holdAfterWithdrawal) {
                    holdAfterWithdrawal = 0
                    due = true
                }
                stop = due
                if (stop) holding = true
                writes++
            }
            if (stop) {
                held.countDown()
                go.tryAcquire(10, TimeUnit.SECONDS)
            }
            // Back-pressure, well faster than real time, so the loop's 100 ms polls see the ring.
            if (writes % 3 == 0) Thread.sleep(1)
        }

        @Synchronized
        fun depth(): Int {
            val quiet = if (withdrawals.isEmpty()) maxOf(quietNs, quietBeforeCutNs) else quietNs
            if (!paused && !holding && System.nanoTime() - lastWriteNs > quiet) heard = written
            return (written - heard).toInt()
        }

        @Synchronized
        fun resume() {
            paused = false
            lastWriteNs = System.nanoTime()
        }

        @Synchronized
        fun flush() {
            written = heard
            markers.removeAll { it.second > written }
        }

        @Synchronized
        fun withdraw(guardBytes: Int, maxBytes: Int, minBytes: Int, out: java.nio.ByteBuffer, pair: FloatArray): Int {
            heard = minOf(written, heard + drainBeforeWithdraw)
            drainBeforeWithdraw = 0
            val fill = (written - heard).toInt()
            val cut = (guardBytes + BYTES_PER_FRAME - 1) / BYTES_PER_FRAME * BYTES_PER_FRAME
            var n = minOf(fill - cut, maxBytes, out.capacity())
            n -= Math.floorMod(n, BYTES_PER_FRAME)
            if (cut >= fill || n <= 0 || n < minBytes) {
                flush()
                return 0
            }
            out.duplicate().also { it.clear() }.put(data, (heard + cut).toInt(), n)
            withdrawals += Withdrawal(heard + cut, n, (fill - cut).toLong())
            written = heard + cut
            markers.removeAll { it.second > written }
            pair[0] = 1f
            pair[1] = 1f
            return n
        }

        @Synchronized
        fun mark(epoch: Int) {
            markers.add(epoch to written)
        }

        @Synchronized
        fun clearMarkers() = markers.clear()

        @Synchronized
        fun due(): IntArray? {
            val at = written - depth()
            val due = markers.filter { it.second <= at }
            markers.removeAll(due)
            return due.map { it.first }.toIntArray().takeIf { it.isNotEmpty() }
        }

        @Synchronized
        fun output(): ByteArray = data.copyOf(written.toInt())
    }

    companion object {
        const val BYTES_PER_FRAME = 6
        const val CAPACITY = 6 * 44_100 * BYTES_PER_FRAME
    }
}
