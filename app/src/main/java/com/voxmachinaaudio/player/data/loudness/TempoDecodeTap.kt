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

package com.voxmachinaaudio.player.data.loudness

import android.content.Context
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.common.BeatGrid
import com.voxmachinaaudio.player.audio.assay.TempoAccumulator
import com.voxmachinaaudio.player.common.TempoGrid
import com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource
import com.voxmachinaaudio.player.audio.decode.FlacPcmSource
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer
import com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore
import com.voxmachinaaudio.player.persistence.PlaybackStateStore
import com.voxmachinaaudio.player.persistence.TransitionPreferenceStore
import kotlinx.coroutines.CancellationException
import kotlin.math.abs

/** How far the decoded length may lie from a length playback plans by for a tempo estimate to stand. */
private const val DECODED_LENGTH_TOLERANCE_SECONDS = 0.25

/**
 * Lets one tap at a time, across all scan workers, run [TempoAccumulator.finish], whose arrays grow with the track's
 * length. Nothing else is locked inside it. A cancelled worker waiting here is not released early: it waits its turn,
 * finishes, and ends at its next suspension point.
 */
private val finishLock = Any()

/**
 * The tempo ride-along on the loudness decode. The grid stays [TempoGrid.NONE] when the decoder never
 * starts it (a network source) or when it faults, and loses its tail when the decoded length disagrees with the
 * declared or the source's stated one; a fault never reaches the loudness measurement. [songId] and [mimeType]
 * only name the track in the log.
 */
internal class TempoDecodeTap(
    private val songId: Long? = null,
    private val mimeType: String? = null,
) : FingerprintDecodeTap {
    private var accumulator: TempoAccumulator? = null
    private var sampleRateHz = 0
    private var decodedFrames = 0L
    private var statedSeconds = 0.0

    /** Takes the total a PCM [upstream] states, from the fields playback reads it from. */
    fun takeStatedLength(upstream: PcmFloatSource) {
        val frames = when (upstream) {
            is FlacPcmSource -> upstream.totalSamples
            is FfmpegPcmSource -> upstream.totalFrames
            else -> 0L
        }
        takeStatedLength(frames, upstream.sampleRateHz.toLong())
    }

    /** Takes a stated total of [samples] per channel at [rateHz] (a DSD header's own figures); 0 states none. */
    fun takeStatedLength(samples: Long, rateHz: Long) {
        statedSeconds = if (samples > 0L && rateHz > 0L) samples.toDouble() / rateHz else 0.0
    }

    private val measured: TempoGrid by lazy {
        var result = TempoGrid.NONE
        guarded { result = synchronized(finishLock) { accumulator?.finish() } ?: TempoGrid.NONE }
        result
    }

    /**
     * The grid of a completed decode. Playback plans by two lengths: the stored one, [declaredDurationMs], for the
     * crossfade, and the source's stated total, when it states one, for the session. With an unknown declared length,
     * or a decode more than [DECODED_LENGTH_TOLERANCE_SECONDS] away from either, the grid has no tail: its head and
     * blocks are counted from the decoded start and stand.
     */
    fun estimate(declaredDurationMs: Long): TempoGrid {
        if (sampleRateHz <= 0) return TempoGrid.NONE
        val decodedSeconds = decodedFrames.toDouble() / sampleRateHz
        fun disagrees(seconds: Double) = abs(decodedSeconds - seconds) > DECODED_LENGTH_TOLERANCE_SECONDS
        if (declaredDurationMs > 0L && !disagrees(declaredDurationMs / 1000.0) &&
            (statedSeconds <= 0.0 || !disagrees(statedSeconds))
        ) {
            return measured
        }
        android.util.Log.w("TempoDecodeTap", "Tempo tail refused on length: ${describe(declaredDurationMs)}")
        return measured.copy(tail = BeatGrid.NONE)
    }

    /** The track for a log line: id, type and the three lengths in seconds (0 = unknown). No title, no path. */
    private fun describe(declaredDurationMs: Long?): String {
        val decodedSeconds = if (sampleRateHz > 0) decodedFrames.toDouble() / sampleRateHz else 0.0
        val stored = declaredDurationMs?.let { (it / 1000.0).toString() } ?: "not read"
        return "songId=$songId mime=$mimeType stored=$stored stated=$statedSeconds decoded=$decodedSeconds"
    }

    override fun onStart(sampleRateHz: Int, channelCount: Int) = guarded {
        this.sampleRateHz = sampleRateHz
        accumulator = TempoAccumulator(sampleRateHz, channelCount)
    }

    override fun onSlice(interleaved: FloatArray, frameCount: Int) = guarded {
        accumulator?.accumulate(interleaved, frameCount)
        decodedFrames += frameCount
    }

    override fun onEnd() = Unit

    /** Any throwable, an allocation failure included, drops the estimate and nothing else. */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            accumulator = null
            VoxLog.e("TempoDecodeTap", "Tempo grid dropped: ${describe(null)}: ${t.message}", t)
        }
    }
}

/**
 * True when tempo is worth measuring: the Wide or Heretical policy with at least one crossfade length above 0. A preference that
 * cannot be read counts as not wanted.
 */
internal suspend fun isTempoMeasurementWanted(context: Context): Boolean =
    try {
        PlaybackStateStore(context).loadFidelityPolicy().let { it == FidelityPolicy.WIDE || it == FidelityPolicy.HERETICAL } &&
            (TransitionPreferenceStore.readTransitionSecondsOnce(context) > 0 ||
                TransitionPreferenceStore.readSkipSecondsOnce(context) > 0)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        VoxLog.e("TempoDecodeTap", "Tempo condition unreadable: ${e.message}", e)
        false
    }

/**
 * For a setting change that may have turned tempo measurement on: restarts an idle Backfill pass, under the
 * listener's current consent and speed choices, so the library is measured without waiting for the next periodic run.
 */
internal suspend fun rekickBackfillForTempo(context: Context) {
    try {
        if (!isTempoMeasurementWanted(context)) return
        BackfillWorkerInitializer.rekickBackfillIfIdle(
            context,
            fullSpeed = LoudnessAcquisitionPreferenceStore.readFullSpeedEnabledOnce(context),
            acquisitionEnabled = LoudnessAcquisitionPreferenceStore.readAcquisitionEnabledOnce(context),
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        VoxLog.e("TempoDecodeTap", "Backfill re-kick for tempo failed: ${e.message}", e)
    }
}
