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

// MIRROR: copied from audio/transform/NativeResamplingPcmSource.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: imports heretical.native.NativeResamplerBridge and heretical.source/transform types.
// DECLARED DIVERGENCE (not re-mirrored): the process call is capped at maxOut (computeMaxOutputFrames) where the engine lane passes the
//   output buffer's real capacity (native queues what does not fit), and the finite flush runs once per read, capped at maxFlush, where the
//   engine lane sizes it by the buffer and loops until native answers 0. An upstream read that throws after this call has produced
//   frames is held back: the call returns those frames and the next one throws it (a reset drops it), where the engine lane lets it
//   throw at once.
package com.voxmachinaaudio.player.heretical.transform

import android.util.Log
import com.voxmachinaaudio.player.heretical.native.NativeResamplerBridge
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import kotlin.math.ceil

/**
 * The native resampler cascade (Iron Furnace; a two-lane float64 vector path, NEON on arm64).
 *
 * Drop-in replacement for a software resampler. Implements [PcmFloatSource]
 * with the same EOS, seek, and close contracts.
 *
 * ## Signal path
 * Reads interleaved float32 from upstream, passes to native via JNI,
 * receives resampled interleaved float32 output. Native handles
 * de-interleave internally (per-channel stage state).
 *
 * ## Overflow buffer
 * Native may produce more output frames than the caller requested in a
 * single process call (especially during upsampling). Excess frames are
 * retained in [overflowBuf] and drained on subsequent [readInterleaved]
 * calls before reading more upstream data. No frame loss.
 *
 * ## EOS contract (Law C2)
 * When upstream is exhausted and process returns 0, calls [NativeResamplerBridge.nativeFlush]
 * to drain the convolution tail. [isExhausted] returns true only after flush
 * also returns 0. No silent sample discard.
 *
 * ## Seek self-healing
 * When upstream EOS clears (seek or source swap), calls [NativeResamplerBridge.nativeReset]
 * and clears all local state including overflow buffer.
 *
 * ## Close contract (Finding 5)
 * [close] calls [NativeResamplerBridge.nativeDestroy] exactly once, guarded by
 * handle != 0. Double-close is a no-op. Closes upstream exactly once.
 */
class NativeResamplingPcmSource(
    private val upstream: PcmFloatSource,
    private val plan: ResamplePlan,
) : PcmFloatSource {

    companion object {
        private const val TAG = "HereticalNativeResampler"
        private const val INPUT_CHUNK_FRAMES = 1024
        private const val FLUSH_CHUNK_FRAMES = 4096
    }

    init {
        NativeResamplerBridge.ensureLoaded()
        require(upstream.sampleRateHz == plan.sourceRateHz) {
            "Upstream sampleRateHz=${upstream.sampleRateHz} does not match " +
                "plan sourceRateHz=${plan.sourceRateHz}"
        }
        require(plan.sourceRateHz > 0) { "Source rate must be > 0" }
        require(plan.targetRateHz > 0) { "Target rate must be > 0" }
        require(plan.sourceRateHz != plan.targetRateHz) { "Source and target rates must differ" }
    }

    private var handle: Long = createHandleOrRefuse()

    /**
     * The one build site (mirror of the engine lane). The ceiling is asked first through the lane's one predicate
     * ([NativeResamplerBridge.ceilingExceeded]); a handle of 0 is then a typed failure too. A source that holds no
     * handle is never constructed: it would read zeros while reporting itself merely starved.
     *
     * @throws ResamplerBuildRefusedException the conversion passes the memory ceiling, or the native build failed.
     */
    private fun createHandleOrRefuse(): Long {
        val mode = plan.filterMode.nativeValue
        if (!NativeResamplerBridge.buildable(plan.sourceRateHz, plan.targetRateHz, upstream.channelCount, mode)) {
            throw ResamplerBuildRefusedException(
                ResamplerRefusalReason.BUILD_FAILED, plan.sourceRateHz, plan.targetRateHz,
            )
        }
        if (NativeResamplerBridge.ceilingExceeded(plan.sourceRateHz, plan.targetRateHz, upstream.channelCount, mode)) {
            throw ResamplerBuildRefusedException(
                ResamplerRefusalReason.MEMORY_CEILING, plan.sourceRateHz, plan.targetRateHz,
            )
        }
        val created = NativeResamplerBridge.nativeCreate(
            plan.sourceRateHz, plan.targetRateHz, upstream.channelCount, mode,
        )
        if (created == 0L) {
            throw ResamplerBuildRefusedException(
                ResamplerRefusalReason.BUILD_FAILED, plan.sourceRateHz, plan.targetRateHz,
            )
        }
        return created
    }

    override val sampleRateHz: Int get() = plan.targetRateHz
    override val channelCount: Int get() = upstream.channelCount
    override val sourceBitDepth: Int get() = upstream.sourceBitDepth

    private var upstreamExhausted = false
    private var flushComplete = false

    override val isExhausted: Boolean
        get() = upstreamExhausted && flushComplete

    // ---- Overflow buffer for excess native output ----
    // Pre-sized for the largest excess one process call can leave (its whole output buffer): no allocation on the pacing thread.
    private var overflowBuf = FloatArray(computeMaxOutputFrames(INPUT_CHUNK_FRAMES) * upstream.channelCount)
    private var overflowFrames = 0
    private var overflowReadPos = 0

    // ---- Dropped input (a confession of lost content) ----
    // The native handle counts the input frames it had to drop; any increase is logged once per handle and handed to the owner
    // ([onDroppedInput]), which folds it into the session clip ledger. Read after every process / flush call.
    internal var onDroppedInput: ((Long) -> Unit)? = null
    private var droppedSeen = 0L
    private var droppedLogged = false

    private fun noteDropped() {
        if (handle == 0L) return
        val total = NativeResamplerBridge.nativeDroppedFrames(handle)
        if (total < droppedSeen) droppedSeen = total  // the native counter restarted with a reset
        if (total > droppedSeen) {
            val delta = total - droppedSeen
            droppedSeen = total
            if (!droppedLogged) {
                droppedLogged = true
                Log.e(TAG, "Resampler dropped $delta input frame(s) (cumulative $total) at ${plan.sourceRateHz} Hz to ${plan.targetRateHz} Hz: content lost")
            }
            onDroppedInput?.invoke(delta)
        }
    }

    // ---- Input handed back for re-processing (swap seam; see [pushBackInput] / [takeStrandedInput]) ----
    private var pushbackBuf = FloatArray(0)
    private var pushbackFrames = 0
    private var pushbackReadPos = 0

    // The in-flight upstream read a retirement (see [drainTail]) cut off: read, never processed.
    private var strandedInput: FloatArray? = null

    private var pendingReadFailure: Exception? = null

    private var inputBuf = FloatArray(INPUT_CHUNK_FRAMES * upstream.channelCount)
    private var outputBuf = FloatArray(computeMaxOutputFrames(INPUT_CHUNK_FRAMES) * upstream.channelCount)

    private fun computeMaxOutputFrames(inputFrames: Int): Int {
        val ratio = plan.targetRateHz.toDouble() / plan.sourceRateHz.toDouble()
        return ceil(inputFrames * ratio).toInt() + 64 // margin for filter tails
    }

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        if (handle == 0L) return 0

        // Self-heal: upstream EOS cleared externally (seek or source swap). One body, not a copy: the reset path.
        if (upstreamExhausted && !upstream.isExhausted) {
            resetForSeek()
            Log.d(TAG, "Self-heal: upstream EOS cleared, native reset")
        }

        // A read failure held back behind frames already produced.
        pendingReadFailure?.let {
            pendingReadFailure = null
            throw it
        }

        if (flushComplete) return 0

        val ch = upstream.channelCount
        var totalOut = 0

        if (overflowFrames > 0) {
            val fromOverflow = overflowFrames.coerceAtMost(requestedFrames)
            System.arraycopy(overflowBuf, overflowReadPos, target, 0, fromOverflow * ch)
            totalOut += fromOverflow
            overflowFrames -= fromOverflow
            overflowReadPos += fromOverflow * ch
            if (overflowFrames == 0) overflowReadPos = 0
            if (totalOut >= requestedFrames) return totalOut
        }

        while (totalOut < requestedFrames) {
            if (!upstreamExhausted) {
                val toRead = INPUT_CHUNK_FRAMES
                ensureInputBuf(toRead * ch)

                val read = if (pushbackFrames > 0) {
                    // Input handed back by a swap (pushBackInput) is read before upstream is read again.
                    val n = pushbackFrames.coerceAtMost(toRead)
                    System.arraycopy(pushbackBuf, pushbackReadPos, inputBuf, 0, n * ch)
                    pushbackFrames -= n
                    pushbackReadPos += n * ch
                    if (pushbackFrames == 0) pushbackReadPos = 0
                    n
                } else {
                    try {
                        upstream.readInterleaved(inputBuf, toRead)
                    } catch (e: Exception) {
                        if (totalOut == 0) throw e
                        pendingReadFailure = e
                        break
                    }
                }

                // Retired mid-read (the re-entrant drain-swap): the read in flight is the next source's first
                // input, kept for the owner to take ([takeStrandedInput]), never discarded.
                if (handle == 0L) {
                    if (read > 0) strandedInput = inputBuf.copyOf(read * ch)
                    break
                }

                if (read > 0) {
                    val maxOut = computeMaxOutputFrames(read)
                    ensureOutputBuf(maxOut * ch)

                    val produced = NativeResamplerBridge.nativeProcess(
                        handle, inputBuf, read, outputBuf, maxOut,
                    )
                    noteDropped()

                    if (produced > 0) {
                        val remainingOut = requestedFrames - totalOut
                        val framesToCopy = produced.coerceAtMost(remainingOut)
                        System.arraycopy(outputBuf, 0, target, totalOut * ch, framesToCopy * ch)
                        totalOut += framesToCopy

                        val excess = produced - framesToCopy
                        if (excess > 0) {
                            ensureOverflowBuf(excess * ch)
                            System.arraycopy(outputBuf, framesToCopy * ch, overflowBuf, 0, excess * ch)
                            overflowFrames = excess
                            overflowReadPos = 0
                            break
                        }
                    }
                } else {
                    if (upstream.isExhausted) {
                        upstreamExhausted = true
                        Log.d(TAG, "Upstream exhausted, entering flush")
                    } else {
                        // Temporary starvation — return what we have
                        break
                    }
                }
            }

            if (upstreamExhausted && !flushComplete) {
                val remainingOut = requestedFrames - totalOut
                val maxFlush = remainingOut.coerceAtLeast(64)
                ensureOutputBuf(maxFlush * ch)

                val flushed = NativeResamplerBridge.nativeFlush(handle, outputBuf, maxFlush)

                noteDropped()
                if (flushed > 0) {
                    val framesToCopy = flushed.coerceAtMost(remainingOut)
                    System.arraycopy(outputBuf, 0, target, totalOut * ch, framesToCopy * ch)
                    totalOut += framesToCopy

                    val excess = flushed - framesToCopy
                    if (excess > 0) {
                        ensureOverflowBuf(excess * ch)
                        System.arraycopy(outputBuf, framesToCopy * ch, overflowBuf, 0, excess * ch)
                        overflowFrames = excess
                        overflowReadPos = 0
                    }
                } else {
                    flushComplete = true
                    Log.d(TAG, "Flush complete")
                }
                break
            }
        }

        return totalOut
    }

    /**
     * Reset to a cold start: the native history and phase, the overflow, the handed-back input and the flush state.
     * Mirror of the engine lane's `resetForSeek`. The heretical lane's own seek is a restart (a new session, a new
     * resampler: `HereticalLifecycleManager.seekTo`), so no seek reaches a live source; what reaches this is the
     * self-heal in [readInterleaved] (upstream EOS cleared under a live source), which calls it rather than keep a
     * second copy of the body.
     */
    fun resetForSeek() {
        if (handle != 0L) {
            NativeResamplerBridge.nativeReset(handle)
        }
        droppedSeen = 0L
        upstreamExhausted = false
        flushComplete = false
        overflowFrames = 0
        overflowReadPos = 0
        pushbackFrames = 0
        pushbackReadPos = 0
        strandedInput = null
        pendingReadFailure = null
        onReset?.invoke()
    }

    /**
     * Invoked (on the thread that reset) at the end of every [resetForSeek], including the self-heal's: the owner of
     * this source restarts the counters and the input-history ring kept against the state just cleared.
     */
    var onReset: (() -> Unit)? = null

    /** Output frames produced by native and not yet served (the Kotlin overflow remainder). */
    val pendingOverflowFrames: Int get() = overflowFrames

    /** Input frames handed back by a swap and not yet processed by native. */
    val pendingInputFrames: Int get() = pushbackFrames

    /** True once upstream's end of stream has been seen: this source is in (or past) its flush. */
    val hasReachedEos: Boolean get() = upstreamExhausted

    /**
     * Drain everything this source owes the listener, once, before its handle is destroyed (the swap seam; mirror of
     * the engine lane). Returns the interleaved output not yet served: the overflow remainder, then the native
     * look-ahead drained with the existing finite flush until the native side answers 0. The caller serves it ahead of
     * whatever replaces this source, then calls [close]. Idempotent: a second call returns an empty array. Safe to
     * call from inside an in-flight [readInterleaved] (it touches neither [inputBuf] nor [outputBuf]).
     */
    fun drainTail(): FloatArray {
        if (handle == 0L) return FloatArray(0)
        val overflow = drainOverflow()
        val flush = drainFlush()
        if (overflow.isEmpty()) return flush
        if (flush.isEmpty()) return overflow
        return overflow + flush
    }

    /**
     * The first half of [drainTail]: only the Kotlin overflow remainder (genuine output of this source's filter that
     * it has not yet served). Touches no native state. The filter-mode toggle retires its old source with this half
     * alone (a cold-splice toggle drains the whole tail); the native flush zero-extends past the point the listener's stream continues.
     */
    fun drainOverflow(): FloatArray {
        if (handle == 0L || overflowFrames <= 0) return FloatArray(0)
        val ch = upstream.channelCount
        val rest = overflowBuf.copyOfRange(overflowReadPos, overflowReadPos + overflowFrames * ch)
        overflowFrames = 0
        overflowReadPos = 0
        return rest
    }

    /**
     * The second half of [drainTail]: the native look-ahead, drained with the finite flush until the native side
     * answers 0. Correct only at the true end of what this source was fed; marks the flush complete.
     */
    private fun drainFlush(): FloatArray {
        if (handle == 0L) return FloatArray(0)
        val ch = upstream.channelCount
        val chunks = ArrayList<FloatArray>()
        var samples = 0
        val scratch = FloatArray(FLUSH_CHUNK_FRAMES * ch)
        while (true) {
            val flushed = NativeResamplerBridge.nativeFlush(handle, scratch, FLUSH_CHUNK_FRAMES)
            noteDropped()
            if (flushed <= 0) break
            chunks.add(scratch.copyOf(flushed * ch))
            samples += flushed * ch
        }
        flushComplete = true
        val tail = FloatArray(samples)
        var at = 0
        for (c in chunks) {
            System.arraycopy(c, 0, tail, at, c.size)
            at += c.size
        }
        return tail
    }

    /**
     * Take (and clear) the upstream read this source had in flight when it was retired mid-[readInterleaved]:
     * interleaved source-rate samples that were read but never processed. Null when there was none.
     */
    fun takeStrandedInput(): FloatArray? = strandedInput.also { strandedInput = null }

    /**
     * Hand [frames] interleaved source-rate frames from [samples] back to this source: they are read before upstream
     * is read again, so input another source had consumed in flight is processed here, in order, never discarded.
     */
    fun pushBackInput(samples: FloatArray, frames: Int) {
        if (frames <= 0) return
        val ch = upstream.channelCount
        val keep = pushbackFrames * ch
        val merged = FloatArray(keep + frames * ch)
        System.arraycopy(pushbackBuf, pushbackReadPos, merged, 0, keep)
        System.arraycopy(samples, 0, merged, keep, frames * ch)
        pushbackBuf = merged
        pushbackReadPos = 0
        pushbackFrames += frames
    }

    override fun close() {
        if (handle != 0L) {
            NativeResamplerBridge.nativeDestroy(handle)
            handle = 0L
        }
        upstream.close()
    }

    private fun ensureInputBuf(minSamples: Int) {
        if (inputBuf.size < minSamples) inputBuf = FloatArray(minSamples)
    }

    private fun ensureOutputBuf(minSamples: Int) {
        if (outputBuf.size < minSamples) outputBuf = FloatArray(minSamples)
    }

    private fun ensureOverflowBuf(minSamples: Int) {
        if (overflowBuf.size < minSamples) overflowBuf = FloatArray(minSamples)
    }
}
