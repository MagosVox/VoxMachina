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

package com.voxmachinaaudio.player.audio.transform

import android.util.Log
import com.voxmachinaaudio.player.audio.NativeResamplerBridge
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.engine.policy.AdmissionReason
import com.voxmachinaaudio.player.engine.policy.nativeResamplerCeilingExceeded
import kotlin.math.ceil

/**
 * The native resampler cascade (Iron Furnace; a two-lane float64 vector path, NEON on arm64).
 *
 * Implements [PcmFloatSource]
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
 * ## EOS contract (Law C2 — Finding 1)
 * When upstream is exhausted and process returns 0, calls [NativeResamplerBridge.nativeFlush]
 * to drain the convolution tail. [isExhausted] returns true only after flush
 * also returns 0. No silent sample discard.
 *
 * ## Seek self-healing (post-EOS only)
 * The self-heal branch in [readInterleaved] fires only when upstream EOS had
 * already been latched and then clears (e.g. a seek issued after the track
 * ran out, or a source swap) — it detects the transition and calls
 * [NativeResamplerBridge.nativeReset], clearing all local state including
 * the overflow buffer.
 *
 * **Ordinary mid-track seeks do NOT hit this branch** — `upstreamExhausted`
 * is still `false` at that point, so nothing resets the native FIR history
 * or the overflow buffer, and stale pre-seek audio can be served across the
 * seek. [resetForSeek] is the explicit mid-track path callers must invoke.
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
        private const val TAG = "NativeResampler"
        private const val INPUT_CHUNK_FRAMES = 1024
        private const val MIN_FLUSH_FRAMES = 64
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
     * The one build site. The ceiling is asked first through the policy's probe (the same handle-less `describe`
     * admission reads, [nativeResamplerCeilingExceeded]); a handle of 0 is then a typed failure too. A source that
     * holds no handle is never constructed: it would read zeros while reporting itself merely starved.
     *
     * @throws ResamplerBuildRefusedException the conversion passes the memory ceiling, or the native build failed.
     */
    private fun createHandleOrRefuse(): Long {
        val mode = plan.filterMode.nativeValue
        if (nativeResamplerCeilingExceeded(plan.sourceRateHz, plan.targetRateHz, upstream.channelCount, mode)) {
            throw ResamplerBuildRefusedException(
                AdmissionReason.RESAMPLER_MEMORY_CEILING, plan.sourceRateHz, plan.targetRateHz,
            )
        }
        val created = NativeResamplerBridge.nativeCreate(
            plan.sourceRateHz, plan.targetRateHz, upstream.channelCount, mode,
        )
        if (created == 0L) {
            throw ResamplerBuildRefusedException(
                AdmissionReason.RESAMPLER_BUILD_FAILED, plan.sourceRateHz, plan.targetRateHz,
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

    // Overflow buffer for excess native output: native may produce more frames than the caller requested.
    // Excess is stored here and drained on the next readInterleaved call.
    // Pre-sized for the largest excess one process call can leave (its whole output buffer): no allocation on the pacing thread.
    private var overflowBuf = FloatArray(computeMaxOutputFrames(INPUT_CHUNK_FRAMES) * upstream.channelCount)
    private var overflowFrames = 0
    private var overflowReadPos = 0  // sample position in overflowBuf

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
    // Interleaved source-rate samples that this source reads BEFORE it reads upstream again.
    private var pushbackBuf = FloatArray(0)
    private var pushbackFrames = 0
    private var pushbackReadPos = 0  // sample position in pushbackBuf

    // The in-flight upstream read a retirement (see [drainTail]) cut off: read, never processed.
    private var strandedInput: FloatArray? = null

    private var inputBuf = FloatArray(INPUT_CHUNK_FRAMES * upstream.channelCount)
    private var outputBuf = FloatArray(computeMaxOutputFrames(INPUT_CHUNK_FRAMES) * upstream.channelCount)

    /**
     * Output-buffer sizing for [inputFrames] of input: the ratio's steady-state yield plus a small margin. A SIZING
     * figure only. The native side enforces the capacity it is handed (output that does not fit is queued, never
     * written past the buffer), so nothing downstream trusts this estimate to be an upper bound.
     */
    private fun computeMaxOutputFrames(inputFrames: Int): Int {
        val ratio = plan.targetRateHz.toDouble() / plan.sourceRateHz.toDouble()
        return ceil(inputFrames * ratio).toInt() + 64
    }

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        if (handle == 0L) return 0

        // Self-heal: upstream EOS cleared externally (seek or source swap). One body, not a copy: the reset path.
        if (upstreamExhausted && !upstream.isExhausted) {
            resetForSeek()
            Log.d(TAG, "Self-heal: upstream EOS cleared, native reset")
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
                    upstream.readInterleaved(inputBuf, toRead)
                }

                // Guard: reconfigure() may retire this source mid-loop via the single-thread
                // re-entrancy path: tryCommitPending → onSwapCommitted → reconfigure() →
                // drainTail() + close(). The entry guard covers post-close entry; this covers
                // in-progress close. The read that was in flight is NOT discarded: it is the next
                // source's first input, so it is kept for the owner to take ([takeStrandedInput]).
                if (handle == 0L) {
                    if (read > 0) strandedInput = inputBuf.copyOf(read * ch)
                    break
                }

                if (read > 0) {
                    ensureOutputBuf(computeMaxOutputFrames(read) * ch)

                    // The real capacity of the buffer, in frames; native withholds (queues) what does not fit.
                    val produced = NativeResamplerBridge.nativeProcess(
                        handle, inputBuf, read, outputBuf, outputBuf.size / ch,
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
                            break  // caller's request satisfied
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
                // Flush remaining convolution tail
                val remainingOut = requestedFrames - totalOut
                // The flush tail has no length bound (an 11.025 -> 16 tail exceeds 64 frames): drain until the
                // native side answers 0, whatever each answer's size, into the buffer's real capacity.
                ensureOutputBuf(remainingOut.coerceAtLeast(MIN_FLUSH_FRAMES) * ch)

                val flushed = NativeResamplerBridge.nativeFlush(handle, outputBuf, outputBuf.size / ch)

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
                        break  // caller's request satisfied; the next call drains the overflow, then flushes on
                    }
                } else {
                    flushComplete = true
                    Log.d(TAG, "Flush complete")
                    break
                }
            }
        }

        return totalOut
    }

    /**
     * Explicit mid-track seek reset.
     *
     * Ordinary seeks do NOT clear `upstreamExhausted` (it is already `false`
     * mid-track), so the self-heal branch in [readInterleaved] never fires
     * for them — the native FIR history and the Kotlin overflow buffer would
     * otherwise silently carry pre-seek audio across the seek. Callers must
     * invoke this explicitly on every seek to discard that stale state.
     *
     * Mirrors the self-heal block verbatim: resets the native phase
     * accumulator + sinc-history delay line via
     * [NativeResamplerBridge.nativeReset], and clears local EOS/overflow
     * state. [inputBuf]/[outputBuf] are scratch buffers only and carry no
     * cross-seek state, so they are left untouched.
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
        // The owner counts this source's input and output: it restarts from zero with the native state.
        onReset?.invoke()
    }

    /**
     * Invoked (on the thread that reset) at the end of every [resetForSeek], including the self-heal's: the owner of
     * this source ([com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource]) restarts the counters
     * and the input-history ring that were kept against the state just cleared.
     */
    var onReset: (() -> Unit)? = null

    /** Output frames produced by native and not yet served (the Kotlin overflow remainder). */
    val pendingOverflowFrames: Int get() = overflowFrames

    /** Input frames handed back by a swap and not yet processed by native. */
    val pendingInputFrames: Int get() = pushbackFrames

    /** True once upstream's end of stream has been seen: this source is in (or past) its flush. */
    val hasReachedEos: Boolean get() = upstreamExhausted

    /**
     * Drain everything this source owes the listener, once, before its handle is destroyed (the swap seam).
     *
     * Returns the interleaved output not yet served: the overflow remainder, then the native look-ahead (group delay
     * plus block latency, about 80 to 170 ms on common pairs), drained with the existing finite flush until the native
     * side answers 0. The caller serves it ahead of whatever replaces this source, then calls [close]; nothing the
     * outgoing track or the outgoing filter had already consumed is destroyed unplayed. Idempotent: a second call
     * returns an empty array. Safe to call from inside an in-flight [readInterleaved] (the re-entrant swap path): it
     * touches neither [inputBuf] nor [outputBuf]. The allocation is the swap's own (one flush buffer and the result),
     * made on the thread that is already building the next resampler.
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
     * The first half of [drainTail]: only the Kotlin overflow remainder, output native already produced and this
     * source has not yet served (genuine output of its filter, at its own place in the stream). Takes it and clears
     * it; touches no native state. The filter-mode toggle retires its old source with this half alone: the native
     * flush that [drainTail] adds zero-extends past the point the listener's stream continues, and the toggle's
     * successor is primed on the real input instead (the measured 0.16 to 0.81 dB splice dip is the flush's).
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
     * The second half of [drainTail]: the native look-ahead, drained with the existing finite flush until the native
     * side answers 0. Correct only at the true end of what this source was fed (the end of a track, a rate change's
     * outgoing side); marks the flush complete.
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
     * Intended for a freshly built source (nothing queued yet); frames already handed back are kept ahead of these.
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
