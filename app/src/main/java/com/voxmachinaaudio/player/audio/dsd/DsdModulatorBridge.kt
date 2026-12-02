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

import java.util.concurrent.atomic.AtomicLong

/**
 * JNI bridge to the native PCM -> DSD delta-sigma modulator
 * (`dsd_modulator.{h,cpp}`).
 *
 * Takes interleaved float PCM at the source rate and yields packed native-DSD
 * bytes at the target bit rate, MSB-first (bit 7 = earliest step, i.e.
 * [DsdBitOrder.MSB_FIRST]); the unit owns the oversampler and applies its
 * intrinsic headroom (-6.02 dB, the ONLY headroom in the chain; callers apply
 * none) internally. The unit alters no input sample at either edge of a track:
 * the chain's leading group delay is discarded from the start of the output (the
 * first real sample leaves at position 0) and [finish] flushes zeros only. Driven by
 * [ModulatingDsdByteReader] through the [DsdModulatorApi] seam.
 *
 * **Output layout is PLANAR**: `[ch0 N bytes][ch1 N bytes]`, where N is the
 * `bytesPerChannel` the call returned (the stride is the bytes produced, not the
 * budget) -- the `DsdByteReader.readBytes` contract.
 *
 * **Track lifecycle and the drain contract.** `reset()` -> `process(...)` ... ->
 * `finish(...)` repeatedly until `done` -> (next track) `reset()`.
 * - `process(frames > 0)` consumes frames only while output room remains; bytes
 *   the unit has completed but could not deliver stay queued and come out FIRST
 *   on the next call. `process(frames == 0)` is a pure drain of that queue.
 * - Before end-of-stream the producer MUST call [finish] until it reports
 *   `done`: that pushes the interpolation chain's tail through (the last
 *   few milliseconds of the track - the chain's group delay, 4.10 ms for a 44.1 kHz-family
 *   source into DSD64 and whatever [Description.groupDelayMs] reports - would otherwise never
 *   leave the chain) and delivers
 *   the bytes it completes. Skipping it silently drops the end of the track.
 * - A call that can make no progress is refused, not ignored: `process` with
 *   `frames > 0` and `outBytesPerChannel == 0`, and `finish` with a zero budget,
 *   throw [IllegalArgumentException]. A caller loop therefore cannot spin.
 *
 * **Threading.** Single producer thread, as for [DsdDecimatorBridge]: [process]
 * and [finish] are called from ONE thread only (the bridge reuses one scratch
 * array for the counters, so a second concurrent caller would corrupt it). The
 * native per-handle mutex is held for the WHOLE native call: [reset] and [close]
 * from another thread (a seek, a teardown) wait for an in-flight [process] /
 * [finish]. The caller sizes the chunk so that wait is short; the bridge does
 * not split calls.
 *
 * **Counters travel in the result.** The cumulative overload / clip / non-finite
 * counters are returned by every [process] and [finish] call
 * ([ProcessResult.overloads] and its siblings). There is deliberately no
 * stand-alone counter read: it would have to take that same mutex and a pacer
 * thread calling it would stall behind an in-flight call (about 0.25 s for one
 * second of stereo DSD512 and 0.5 s at DSD1024 on the host bench, x86-64, one thread; arm64 unmeasured). Read the counters on the producer thread, from the
 * last result; never from the pacer. They count loop events, including those in
 * the discarded leading-trim region, and survive [reset].
 *
 * Refusal is typed: a source/target/channel combination the unit will not
 * modulate throws [DsdModulatorRefusedException] carrying the native [Status];
 * [supports] answers the same question without allocating anything and
 * [describe] reports the chain a supported pair runs through.
 */
class DsdModulatorBridge(
    val sourceRateHz: Int,
    val targetRateHz: Int,
    val channels: Int,
) : DsdModulatorApi {

    /**
     * Mirrors the native `DsdModulatorStatus` (`dsd_modulator.h`).
     *
     * PARITY PIN: the codes below are pinned natively by `static_assert`s in
     * `dsd_modulator.h` and by the gtest `DsdModulatorAdmission.StatusCodesArePinned`:
     * OK=0, UNSUPPORTED_CHANNEL_COUNT=1, UNSUPPORTED_TARGET_RATE=2,
     * UNSUPPORTED_SOURCE_RATE=3, OSR_BELOW_MINIMUM=4, INTERNAL_FAILURE=5 (six
     * statuses). Adding or renumbering one changes both sides in one commit.
     */
    enum class Status(val code: Int) {
        OK(0),
        UNSUPPORTED_CHANNEL_COUNT(1),
        UNSUPPORTED_TARGET_RATE(2),
        UNSUPPORTED_SOURCE_RATE(3),
        OSR_BELOW_MINIMUM(4),

        /** Allocation failure or an unexpected exception while the native unit was constructed. */
        INTERNAL_FAILURE(5),
        ;

        companion object {
            /** @throws IllegalArgumentException for a code the native side does not define (a parity break, never silently mapped). */
            fun fromCode(code: Int): Status =
                entries.firstOrNull { it.code == code }
                    ?: throw IllegalArgumentException("Unknown DSD modulator status code $code")
        }
    }

    /**
     * Result of one [process] call: frames consumed, bytes written per channel, and the unit's
     * CUMULATIVE counters as they stood when the call returned (read inside the same native call).
     *
     * @property overloads cumulative loop-overload events (state resets). A non-zero delta is a
     *   transformation event the caller must surface.
     * @property clips cumulative loop-input steps clamped to the stable range.
     * @property nonFinite cumulative non-finite input samples replaced by zero.
     */
    data class ProcessResult(
        val framesConsumed: Int,
        val bytesPerChannel: Int,
        val overloads: Long,
        val clips: Long,
        val nonFinite: Long,
    )

    /**
     * Result of one [finish] call: bytes written per channel, whether the tail is fully delivered,
     * and the same cumulative counters as [ProcessResult] (see its properties).
     */
    data class FinishResult(
        val bytesPerChannel: Int,
        val done: Boolean,
        val overloads: Long,
        val clips: Long,
        val nonFinite: Long,
    )

    /**
     * The chain a supported (source, target) pair runs through, for the Signal Path.
     *
     * The Signal Path reads: intrinsic group delay [groupDelayFrames] (= [groupDelayMs]); leading
     * delay trimmed ([leadingDelayTrimmed]: the first real sample of a track leaves at output
     * position 0); boundary gap between two tracks = [tailFlushFrames] flush frames minus the
     * trimmed delay (the gap between A's last real sample leaving and B's first leaving is
     * `tailFlushFrames - groupDelayFrames + 1` source frames). The unit alters no sample at either
     * edge of a track.
     *
     * @property headroomDb the unit's intrinsic headroom (the only one in the chain), dB re PCM full scale.
     * @property rationalFrontEnd exact [rationalP]/[rationalQ] conversion present (48 kHz family).
     * @property stageCount halfband x2 stages after the optional front end.
     * @property groupDelayFrames the chain's INTRINSIC group delay in SOURCE-rate frames (discarded
     *   from the start of every track's output, to within half a source frame).
     * @property leadingDelayTrimmed always true: the leading delay is discarded after construction and every [reset].
     * @property tailFlushFrames zero source frames [finish] pushes after the last real frame.
     */
    data class Description(
        val headroomDb: Double,
        val loopOrder: Int,
        val rationalFrontEnd: Boolean,
        val rationalP: Int,
        val rationalQ: Int,
        val stageCount: Int,
        val groupDelayFrames: Double,
        val groupDelayMs: Double,
        val leadingDelayTrimmed: Boolean,
        val tailFlushFrames: Int,
    )

    class DsdModulatorRefusedException(val status: Status) :
        IllegalArgumentException("DSD modulator refused: $status")

    private val nativeHandle: AtomicLong

    /** Native counter out-array ([overloads, clips, nonFinite]); touched by the single producer thread only. */
    private val counterScratch = LongArray(COUNTER_FIELDS)

    init {
        val created = nativeCreate(sourceRateHz, targetRateHz, channels)
        check(created != 0L) { "Native modulator create returned no handle" }
        if (created < 0L) throw DsdModulatorRefusedException(Status.fromCode((-created).toInt()))
        nativeHandle = AtomicLong(created)
    }

    /**
     * Modulate source frames into DSD bytes (planar output; see the class contract).
     *
     * Consumes frames only while output room (or bytes queued from an earlier
     * call) remains, so a fixed byte budget is filled exactly whenever the input
     * suffices. Call with `frames == 0` to drain queued bytes. At the end of the
     * track call [finish] until `done`.
     *
     * @param pcm interleaved float32 frames at [sourceRateHz].
     * @param out room for `outBytesPerChannel * channels` bytes.
     * @return frames consumed from [pcm], bytes written per channel, and the cumulative counters.
     * @throws IllegalArgumentException when `frames > 0` and `outBytesPerChannel == 0`
     *   (no progress is possible), or an array is smaller than the call declares.
     */
    override fun process(
        pcm: FloatArray,
        frames: Int,
        out: ByteArray,
        outBytesPerChannel: Int,
    ): ProcessResult {
        require(frames >= 0) { "frames must be >= 0 (was $frames)" }
        require(outBytesPerChannel >= 0) { "outBytesPerChannel must be >= 0 (was $outBytesPerChannel)" }
        require(frames == 0 || outBytesPerChannel > 0) {
            "process(frames=$frames) with no output budget can make no progress; drain with frames == 0 or give a budget"
        }
        require(pcm.size.toLong() >= frames.toLong() * channels) { "pcm holds ${pcm.size} samples, need frames * channels" }
        require(out.size.toLong() >= outBytesPerChannel.toLong() * channels) { "out holds ${out.size} bytes, need outBytesPerChannel * channels" }
        val handle = nativeHandle.get()
        check(handle != 0L) { "Modulator already destroyed" }
        val packed = nativeProcess(handle, pcm, frames, out, outBytesPerChannel, counterScratch)
        // Law A3: distinguish failed from exhausted. Negative = native failure.
        check(packed >= 0L) { "Native modulator failed (code $packed)" }
        return ProcessResult(
            framesConsumed = (packed ushr 32).toInt(),
            bytesPerChannel = (packed and 0xFFFFFFFFL).toInt(),
            overloads = counterScratch[0],
            clips = counterScratch[1],
            nonFinite = counterScratch[2],
        )
    }

    /**
     * End of track: flush the chain's tail and deliver the bytes it completes. Call
     * repeatedly (the budget may be smaller than the tail) until [FinishResult.done];
     * then call [reset] before the next track. Flush only -- the track's last real
     * frame is not faded.
     *
     * @param out room for `outBytesPerChannel * channels` bytes (planar, see the class contract).
     * @throws IllegalArgumentException when `outBytesPerChannel <= 0` (no progress is possible).
     */
    override fun finish(out: ByteArray, outBytesPerChannel: Int): FinishResult {
        require(outBytesPerChannel > 0) { "finish() needs a positive output budget (was $outBytesPerChannel)" }
        require(out.size.toLong() >= outBytesPerChannel.toLong() * channels) { "out holds ${out.size} bytes, need outBytesPerChannel * channels" }
        val handle = nativeHandle.get()
        check(handle != 0L) { "Modulator already destroyed" }
        val packed = nativeFinish(handle, out, outBytesPerChannel, counterScratch)
        check(packed >= 0L) { "Native modulator finish failed (code $packed)" }
        return FinishResult(
            bytesPerChannel = (packed and 0xFFFFFFFFL).toInt(),
            done = ((packed ushr 32) and 1L) == 1L,
            overloads = counterScratch[0],
            clips = counterScratch[1],
            nonFinite = counterScratch[2],
        )
    }

    /**
     * Restore the settled zero state (seek, splice, rate change, next track) and re-arm the
     * leading-delay trim, so the next track's first real sample leaves at output position 0.
     * Counters are cumulative and survive.
     */
    override fun reset() {
        val handle = nativeHandle.get()
        check(handle != 0L) { "Modulator already destroyed" }
        val status = nativeReset(handle)
        check(status >= 0) { "Native modulator reset failed (code $status)" }
    }

    override fun close() {
        val handle = nativeHandle.getAndSet(0L)
        if (handle != 0L) {
            nativeDestroy(handle)
        }
    }

    private external fun nativeCreate(sourceRateHz: Int, targetRateHz: Int, channels: Int): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeProcess(
        handle: Long,
        pcm: FloatArray,
        frames: Int,
        out: ByteArray,
        outBytesPerChannel: Int,
        counters: LongArray,
    ): Long
    private external fun nativeFinish(handle: Long, out: ByteArray, outBytesPerChannel: Int, counters: LongArray): Long
    private external fun nativeReset(handle: Long): Int

    companion object {
        init {
            System.loadLibrary("voxmachina_secundus_transport")
        }

        /** Admission check without allocation: [Status.OK] or the typed reason the unit would refuse. */
        fun supports(sourceRateHz: Int, targetRateHz: Int, channels: Int): Status =
            Status.fromCode(nativeSupports(sourceRateHz, targetRateHz, channels))

        /**
         * The chain a supported pair runs through (headroom, loop order, conversion stages,
         * group delay), for the Signal Path. No native object is created.
         *
         * @throws DsdModulatorRefusedException when the pair is refused (the status says why).
         */
        fun describe(sourceRateHz: Int, targetRateHz: Int): Description {
            val raw = nativeDescribe(sourceRateHz, targetRateHz)
            if (raw == null) {
                val status = supports(sourceRateHz, targetRateHz, 1)
                check(status != Status.OK) { "Native describe failed for a supported pair" }
                throw DsdModulatorRefusedException(status)
            }
            check(raw.size == DESCRIPTION_FIELDS) { "Native describe returned ${raw.size} fields, expected $DESCRIPTION_FIELDS" }
            return Description(
                headroomDb = raw[0],
                loopOrder = raw[1].toInt(),
                rationalFrontEnd = raw[2] != 0.0,
                rationalP = raw[3].toInt(),
                rationalQ = raw[4].toInt(),
                stageCount = raw[5].toInt(),
                groupDelayFrames = raw[6],
                groupDelayMs = raw[7],
                leadingDelayTrimmed = raw[8] != 0.0,
                tailFlushFrames = raw[9].toInt(),
            )
        }

        /** Field count of the native `double[]` description: headroomDb, loopOrder, rational, P, Q, stages, delay frames, delay ms, trimmed, tail flush. */
        private const val DESCRIPTION_FIELDS = 10

        /** Field count of the native `long[]` counter out-array: overloads, clips, non-finite. */
        private const val COUNTER_FIELDS = 3

        // `internal` members are name-mangled on the JVM (`nativeSupports$app_debug`), which would
        // break the static JNI symbol lookup; @JvmName pins the unmangled name the C++ side exports.

        /** Raw native entry (static JNI symbol on this class); call [supports] instead. */
        @JvmStatic
        @JvmName("nativeSupports")
        internal external fun nativeSupports(sourceRateHz: Int, targetRateHz: Int, channels: Int): Int

        /** Raw native entry (static JNI symbol on this class); call [describe] instead. Null when refused. */
        @JvmStatic
        @JvmName("nativeDescribe")
        internal external fun nativeDescribe(sourceRateHz: Int, targetRateHz: Int): DoubleArray?
    }
}
