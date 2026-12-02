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

package com.voxmachinaaudio.player.service.scheduler

import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Pure zero-buffer producer for the Bounded Malediction Daemon's [BufferWriter].
 *
 * Ward I — Of the Silent Throat:
 * - Allocates a single zero buffer **inside its private scope** at construction. The
 *   buffer reference never escapes this producer.
 * - The buffer is filled with zeros before every [writer] invocation — defense in
 *   depth against any future JNI / reflection / hostile-code mutation.
 * - Has NO knowledge of real PCM routing, decoder output, the reservoir, the engine,
 *   or any DSP stage. It calls [writer].[write][BufferWriter.write] only.
 *
 * The write cadence is fixed at [WRITE_PERIOD_MS] (50ms of zero PCM at the
 * [sampleRate]), independent of the real USB write cadence.
 *
 * @param writer the [BufferWriter] that receives the zero buffer on every cadence tick.
 *   In production this is a [RouteAuditingWriter]; in tests it is a capturing test
 *   double so no real [android.media.AudioTrack] is needed on the JVM test runner.
 * @param sampleRate the AudioTrack's chosen sample rate, used to size the zero buffer.
 * @param producerScope coroutine scope used to launch the write loop. Cancelled from
 *   outside when the daemon tears down.
 * @param dispatcher the [CoroutineDispatcher] for the write loop. Defaults to
 *   [Dispatchers.IO]. Injectable for testing so the test scheduler governs the cadence.
 */
internal class SilentBufferProducer(
    private val writer: BufferWriter,
    sampleRate: Int,
    producerScope: CoroutineScope,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    companion object {
        private const val TAG = "SilentBufferProducer"
        internal const val WRITE_PERIOD_MS = 50L
        private const val CHANNEL_COUNT = 2
        private const val BYTES_PER_SAMPLE = 2
    }

    /** Total bytes for [WRITE_PERIOD_MS] ms of stereo 16-bit PCM at [sampleRate]. */
    internal val bufferSize: Int = ((sampleRate * WRITE_PERIOD_MS) / 1000).toInt() *
        CHANNEL_COUNT * BYTES_PER_SAMPLE

    /**
     * Private zero buffer. Allocated once; never escapes this producer.
     * Re-zeroed before each write (Ward I defense in depth).
     */
    private val zeros: ByteArray = ByteArray(bufferSize)

    init {
        producerScope.launch(dispatcher) {
            while (isActive) {
                // Re-zero before every write — Ward I defense in depth.
                zeros.fill(0)
                val written = writer.write(zeros)
                if (written < 0) {
                    Log.w(TAG, "write returned error: $written")
                }
                delay(WRITE_PERIOD_MS)
            }
        }
    }
}
