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

package com.voxmachinaaudio.player.engine.dsp

/**
 * The file's own figures, carried by a frame refusal ([ConvolverIrLoader.FailureReason.TOO_MANY_FRAMES]): [frames] per channel and
 * the [rateHz] the file states. The refusal is by frames ([ConvolverIrLoader.MAX_FILE_FRAMES]), so its length in time follows the rate.
 */
data class IrFrameRefusal(val frames: Long, val rateHz: Int)

/**
 * Loads a WAV impulse response from raw bytes and produces a [ConvolverIr]
 * ready to hand to [ConvolverProcessor].
 *
 * Pipeline:
 * 1. Parse the WAV header via [WavParser] — supports PCM 16/24/32 int and
 *    IEEE_FLOAT 32, mono/stereo, with the file's native sample rate.
 * 2. If the source rate doesn't match the session [targetRateHz], dispatch
 *    through [IrResampleDispatcher] (the resampler cascade in its
 *    minimum-phase mode: no energy before the IR's leading transient above
 *    1e-12 of its peak; only the leading portion the convolver keeps).
 * 3. Cap the post-resample length at [ceiling] of the target rate (truncated, not
 *    rejected — the user gets a usable IR; the kept tap count is shown, no
 *    separate warning is raised).
 * 4. Measure the kernel's peak gain (max|H| in dB) through [IrPeakGainMeasurer], for the pipeline card and the DSP screen.
 *    A measurement that cannot run refuses the load ([FailureReason.UNREADABLE]).
 * 5. Validate channel-count compatibility with the signal channel count
 *    (stereo IR + mono signal is rejected by the native convolver, so the
 *    loader rejects it here too with a clearer message).
 * 6. Wrap the result in a [ConvolverIr] data class.
 *
 * Pure Kotlin, no Android dependency. The caller (typically the ViewModel)
 * is responsible for reading the URI bytes via `ContentResolver.openInputStream`
 * before invoking [load]. JVM tests use a [FakeIrResampleDispatcher] and a fake [IrPeakGainMeasurer]
 * (in the test source set) to exercise the rate-mismatch dispatch path and the
 * measurement without touching the native library.
 */
class ConvolverIrLoader internal constructor(
    private val resampleDispatcher: IrResampleDispatcher,
    private val peakGainMeasurer: IrPeakGainMeasurer,
) {

    /**
     * Sealed result of an IR load attempt. The success case carries a fully
     * formed [ConvolverIr]; the failure case carries a typed reason and a
     * human-readable detail string for the UI to surface. A frame refusal
     * also carries the file's frames and rate in [Failure.frameRefusal]. A failed startup restore of the saved room
     * is stamped [Failure.restore], with the saved file's name in [Failure.name].
     */
    sealed class LoadResult {
        data class Success(val ir: ConvolverIr) : LoadResult()
        data class Failure(
            val reason: FailureReason,
            val detail: String,
            val frameRefusal: IrFrameRefusal? = null,
            val restore: Boolean = false,
            val name: String? = null,
        ) : LoadResult()
    }

    /**
     * IR loading can fail for a much wider set of reasons than WAV parsing
     * alone. The orchestration layer adds resample failures, channel-count
     * compatibility checks, and the catch-all [UNREADABLE].
     */
    enum class FailureReason {
        UNREADABLE,
        BAD_RIFF_MAGIC,
        TRUNCATED,
        MISSING_FMT_CHUNK,
        MISSING_DATA_CHUNK,
        UNSUPPORTED_FORMAT,
        BAD_CHANNEL_COUNT,
        BAD_SAMPLE_RATE,
        TOO_MANY_FRAMES,
        TOO_MANY_BYTES,
        EMPTY_IR,
        RESAMPLE_FAILED,
        STEREO_IR_MONO_SIGNAL,

        /** The saved file could not be opened or read at the startup restore, whatever the cause (never raised by a pick). */
        UNAVAILABLE,

        /** The saved file was not opened before playback started, so the startup restore was abandoned (never raised by a pick). */
        NOT_OPENED_IN_TIME,
    }

    /**
     * Load a WAV file from raw bytes.
     *
     * @param bytes Full WAV file contents (capped upstream at 16 MiB by the
     *   ViewModel layer).
     * @param displayName User-visible label, typically the file's basename.
     * @param sourceUri Persistent URI string for re-decode if the session
     *   target rate changes later. Null for synthetic IRs.
     * @param targetRateHz Session sample rate. The loaded IR is resampled to
     *   match if the source rate differs.
     * @param signalChannelCount The session's channel count (1 or 2). Used to
     *   reject incompatible IR/signal channel combinations early.
     */
    fun load(
        bytes: ByteArray,
        displayName: String,
        sourceUri: String?,
        targetRateHz: Int,
        signalChannelCount: Int,
    ): LoadResult {
        if (targetRateHz <= 0) {
            return LoadResult.Failure(
                FailureReason.BAD_SAMPLE_RATE,
                "targetRateHz must be positive: $targetRateHz",
            )
        }
        if (signalChannelCount !in 1..2) {
            return LoadResult.Failure(
                FailureReason.BAD_CHANNEL_COUNT,
                "signalChannelCount must be 1 or 2: $signalChannelCount",
            )
        }

        // Pre-cap the parser by raw sample count BEFORE resampling. The post-resample cap (the room's [ceiling] at the
        // target rate) is enforced separately below. The refusal is its own literal, MAX_FILE_FRAMES: it does not move
        // with the ceiling.
        val parseResult = WavParser.parse(bytes, maxSamplesPerChannel = MAX_FILE_FRAMES)
        val parsed = when (parseResult) {
            is WavParseResult.Success -> parseResult.data
            is WavParseResult.Failure -> {
                val frames = parseResult.frames
                val rateHz = parseResult.rateHz
                return LoadResult.Failure(
                    mapWavError(parseResult.error),
                    parseResult.detail,
                    frameRefusal = if (frames != null && rateHz != null) IrFrameRefusal(frames, rateHz) else null,
                )
            }
        }

        // Reject stereo IR + mono signal at the loader (the native convolver
        // would reject it too, but a clearer error is friendlier).
        if (parsed.channels == 2 && signalChannelCount == 1) {
            return LoadResult.Failure(
                FailureReason.STEREO_IR_MONO_SIGNAL,
                "stereo IR with mono signal is not supported",
            )
        }

        val resampledSamples: FloatArray
        if (parsed.sampleRate == targetRateHz) {
            resampledSamples = parsed.samples
        } else {
            val out = resampleDispatcher.resample(
                samples = parsed.samples,
                channels = parsed.channels,
                sourceRate = parsed.sampleRate,
                targetRate = targetRateHz,
            ) ?: return LoadResult.Failure(
                FailureReason.RESAMPLE_FAILED,
                "resampler returned null for ${parsed.sampleRate} -> $targetRateHz",
            )
            resampledSamples = out
        }

        val resampledFrames = resampledSamples.size / parsed.channels
        val finalFrames = resampledFrames.coerceAtMost(ceiling(targetRateHz))
        if (finalFrames == 0) {
            return LoadResult.Failure(
                FailureReason.EMPTY_IR,
                "post-resample IR has zero frames",
            )
        }
        val finalSamples = if (finalFrames == resampledFrames) {
            resampledSamples
        } else {
            resampledSamples.copyOf(finalFrames * parsed.channels)
        }

        // Peak gain: the kernel's measured max|H| in dB, the same native figure the room convolver reports.
        val peakGain = peakGainMeasurer.measure(finalSamples, parsed.channels, targetRateHz)
            ?: return LoadResult.Failure(
                FailureReason.UNREADABLE,
                "the IR holds a sample that is not a finite number, or its peak gain could not be measured",
            )

        return LoadResult.Success(
            ConvolverIr(
                samples = finalSamples,
                taps = finalFrames,
                channels = parsed.channels,
                originalRateHz = parsed.sampleRate,
                finalRateHz = targetRateHz,
                peakGainDb = peakGain.db,
                displayName = displayName,
                sourceUri = sourceUri,
                rawSamples = parsed.samples,
                spectrumDb = null,
                peakGainHz = peakGain.hz,
            ),
        )
    }

    private fun mapWavError(error: WavParseError): FailureReason = when (error) {
        WavParseError.BAD_RIFF_MAGIC -> FailureReason.BAD_RIFF_MAGIC
        WavParseError.TRUNCATED -> FailureReason.TRUNCATED
        WavParseError.MISSING_FMT_CHUNK -> FailureReason.MISSING_FMT_CHUNK
        WavParseError.MISSING_DATA_CHUNK -> FailureReason.MISSING_DATA_CHUNK
        WavParseError.UNSUPPORTED_FORMAT -> FailureReason.UNSUPPORTED_FORMAT
        WavParseError.BAD_CHANNEL_COUNT -> FailureReason.BAD_CHANNEL_COUNT
        WavParseError.BAD_SAMPLE_RATE -> FailureReason.BAD_SAMPLE_RATE
        WavParseError.TOO_MANY_FRAMES -> FailureReason.TOO_MANY_FRAMES
        WavParseError.EMPTY_IR -> FailureReason.EMPTY_IR
    }

    companion object {
        /**
         * The loader's refusal, in frames per channel of the source file: 262,144. Its own literal; it does not depend
         * on the room's [ceiling], which moves with the rate.
         */
        internal const val MAX_FILE_FRAMES = 262_144

        /**
         * Production factory: binds the loader to the native Iron Furnace
         * resampler and peak-gain measurer. UI layer uses this to instantiate.
         */
        fun create(): ConvolverIrLoader =
            ConvolverIrLoader(NativeIrResampleDispatcher(), NativeIrPeakGainMeasurer())
    }
}
