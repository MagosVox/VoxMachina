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

package com.voxmachinaaudio.player.heretical.session

import android.util.Log
import com.voxmachinaaudio.player.common.DecodeEndWitness
import com.voxmachinaaudio.player.heretical.HereticalQueueSource
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.source.SwappablePcmSource
import com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource
import com.voxmachinaaudio.player.heretical.transform.ResamplerBuildRefusedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What is true of one song of a session. Codec, device, route and output format belong to the session. */
internal class HereticalSongRecord(
    /** The queue entry a next song was staged from; null for a session's first song. */
    val entryId: Long?,
    val songId: Long?,
    /** The song's own decode chain; null when the session has none. */
    val chain: HereticalDspChainSource?,
    val seekBaseFrames: Long,
    val probedDurationMs: Long,
    @Volatile var diagnostics: HereticalDiagnosticsSnapshot,
    val decodeEndWitness: DecodeEndWitness?,
    /** A next song's ReplayGain inputs, applied where it begins. */
    val rgStamp: HereticalRgStamp = HereticalRgStamp.EMPTY,
    val originDepthBits: Int = 0,
)

/** A song and the output frame of the session at which it begins. */
internal class HereticalHeard(val record: HereticalSongRecord, val startFrame: Long)

/** The queue's next entry. [request] may read the file, so it is called off the pacing thread. */
internal class HereticalNextTrack(
    val entryId: Long,
    val uri: String?,
    val displayName: String?,
    val request: () -> RequestIdentity,
)

/** A next song whose chain is built and whose first frames are read. */
internal class HereticalStagedSong(
    val source: PcmFloatSource,
    val record: HereticalSongRecord,
    val sampleRateHz: Int,
    val durationFrames: Long,
)

/** What the factory gives a session that may run one song into the next. */
internal class HereticalJoinSeat(
    val swappable: SwappablePcmSource,
    val resampler: HotSwappableResamplerSource,
    val gainStage: HereticalGainStage,
    /** Builds the next song for this session's output; null when it would not be played on it. */
    val stage: suspend (HereticalNextTrack) -> HereticalStagedSong?,
    val computeGain: (HereticalSongRecord) -> RgComputed,
    val stamp: (HereticalRgStamp) -> Unit,
)

/** A chain whose first frames were already read: those are served first. */
internal class PrimedPcmFloatSource private constructor(
    private val inner: PcmFloatSource,
    private val head: FloatArray,
    private val headFrames: Int,
) : PcmFloatSource {
    private var served = 0

    override val sampleRateHz: Int get() = inner.sampleRateHz
    override val channelCount: Int get() = inner.channelCount
    override val sourceBitDepth: Int get() = inner.sourceBitDepth
    override val isExhausted: Boolean get() = served >= headFrames && inner.isExhausted

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        val held = minOf(requestedFrames, headFrames - served)
        if (held <= 0) return inner.readInterleaved(target, requestedFrames)
        System.arraycopy(head, served * channelCount, target, 0, held * channelCount)
        served += held
        return held
    }

    override fun close() = inner.close()

    companion object {
        /**
         * Read up to [frames] from [inner] now; null when it gives none. A decoder may give nothing on its first
         * reads while it fills, so reading goes on, bounded, until frames come or the source ends.
         */
        fun prime(inner: PcmFloatSource, frames: Int): PrimedPcmFloatSource? {
            val head = FloatArray(frames * inner.channelCount)
            var read = inner.readInterleaved(head, frames)
            var tries = 0
            while (read <= 0 && !inner.isExhausted && tries++ < PRIME_TRIES) {
                Thread.sleep(PRIME_PAUSE_MS)
                read = inner.readInterleaved(head, frames)
            }
            return if (read > 0) PrimedPcmFloatSource(inner, head, read) else null
        }

        private const val PRIME_TRIES = 500
        private const val PRIME_PAUSE_MS = 2L
    }
}

/**
 * Runs one session's songs into each other: builds the next song near the end of the one being written, puts it
 * under the resampler, and moves the queue and the shown song at the frame where the listener hears it. Until then
 * the queue names the heard song; if its next entry stops being the song written, the heard song is restarted.
 *
 * Runs on the pacing thread. The build runs on IO, [end] on whichever thread releases the session, and
 * [regain] and the volatile reads on any thread.
 */
internal class HereticalJoin(
    private val seat: HereticalJoinSeat,
    first: HereticalSongRecord,
    entryId: Long?,
    private val queue: HereticalQueueSource,
    private val readNextTrack: () -> HereticalNextTrack?,
    private val mayJoin: () -> Boolean,
    private val scope: CoroutineScope,
    private val sampleRateHz: Int,
) {
    private companion object {
        const val TAG = "HereticalJoin"
        const val LEAD_MS = 2000L
        const val NETWORK_LEAD_MS = 8000L
        const val NO_ENTRY = -1L
    }

    /** The staged build. [done] with no [song] is a refusal, held so the same entry is not built twice. */
    private class Slot(val entryId: Long) {
        var job: Job? = null
        var song: HereticalStagedSong? = null
        var done = false
        var retired = false
    }

    /** The song being written; it differs from the heard one between a commit and [hear]. */
    @Volatile var writing: HereticalSongRecord = first
        private set
    private var heardRecord = first

    /** The queue entry of the heard song. */
    @Volatile var heardEntryId: Long? = entryId
        private set
    /** Committed and not yet heard. */
    @Volatile var boundary: HereticalHeard? = null
        private set
    /** The heard song must be restarted at its position. */
    @Volatile var restartHeard = false

    /** The restart is owed to the next song itself, the queue still naming it: the restarted session must not join. */
    val nextSongFailed: Boolean get() = restartHeard && queue.publishedNextEntryId == writing.entryId

    /** The queue would not move to the written song: the session ends as the heard song's own end. */
    var lapsed = false
        private set

    private var writingStart = 0L
    private var writePosition = 0L
    private var slot: Slot? = null
    private var pendingEntry: Long? = null
    private var pendingRateHz = 0
    private var ended = false

    /** A commit was refused on the read that ended the song's content: its tail is still to be read. */
    private var tailRestored = false

    /** The written song has been committed and is not yet heard; never once [lapsed], when no restart is owed. */
    val isUnheard: Boolean get() = !lapsed && writing !== heardRecord

    /** A next song is staged or handed over, so a read of zero may not be the end. */
    val isJoining: Boolean
        get() = pendingEntry != null || isUnheard || (tailRestored && writing.chain?.isExhausted == false)

    /** Before each read: [framesWritten] is the output frame that read will produce first. */
    fun tick(framesWritten: Long) {
        if (lapsed) return
        writePosition = framesWritten
        val nextId = queue.publishedNextEntryId
        if (isUnheard) {
            if (nextId != writing.entryId) {
                restartHeard = true
                Log.i(TAG, "join refused: the next entry changed before it was heard")
            }
            return
        }
        slot?.let { if (it.entryId != nextId) retire() }
        pendingEntry?.let {
            if (it == nextId) {
                // A filter change after staging drops the built kernel: stage it again while there is time.
                if (seat.resampler.stagedFor(pendingRateHz) != true) seat.resampler.stageForRate(pendingRateHz)
                return
            }
            seat.swappable.cancelPendingSwap()
            writing.chain?.endsAtContent = false
            pendingEntry = null
            Log.i(TAG, "join refused: the next entry changed")
        }
        val song = writing
        if (nextId == null || heardEntryId == null || !mayJoin() || song.probedDurationMs <= 0L) return
        val playedFrames = framesWritten - writingStart + song.seekBaseFrames
        val leftMs = song.probedDurationMs - playedFrames * 1000L / sampleRateHz
        if (leftMs > NETWORK_LEAD_MS) return
        val current = slot
        if (current != null) {
            install(current)
            return
        }
        val track = readNextTrack() ?: return
        val network = track.uri?.startsWith("http", ignoreCase = true) == true
        if (track.entryId != nextId || (!network && leftMs > LEAD_MS)) return
        build(track)
    }

    private fun build(track: HereticalNextTrack) {
        val staging = Slot(track.entryId)
        slot = staging
        staging.job = scope.launch(Dispatchers.IO) {
            val song = try {
                seat.stage(track)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "join refused: the next song could not be built", e)
                null
            }
            synchronized(staging) {
                if (staging.retired) song?.source?.close() else staging.song = song
                staging.done = true
            }
        }
    }

    private fun install(staging: Slot) {
        val staged = synchronized(staging) { if (staging.done) staging.song else null } ?: return
        // Once the chain has ended, the resampler and the effects may already have been told so.
        if (writing.chain?.contentEnded == true) {
            refuse(staging, "ready after the song ended")
            return
        }
        seat.resampler.stageForRate(staged.sampleRateHz)
        when (seat.resampler.stagedFor(staged.sampleRateHz)) {
            false -> return
            null -> {
                refuse(staging, "the resampler could not be built")
                return
            }
            true -> Unit
        }
        synchronized(staging) { staging.song = null } // the swappable source owns it now
        slot = null
        val entryId = staging.entryId
        pendingEntry = entryId
        pendingRateHz = staged.sampleRateHz
        writing.chain?.endsAtContent = true
        seat.swappable.prepareSwap(
            newSource = staged.source,
            newDurationFrames = staged.durationFrames,
            expectedGeneration = entryId,
            generationFn = { if (admits(entryId, staged.sampleRateHz)) entryId else NO_ENTRY },
            onSwapCommitted = { commit(staged) },
            onStaleGenDiscard = {
                // The tail comes back, and the same entry is not built again.
                writing.chain?.endsAtContent = false
                pendingEntry = null
                tailRestored = true
                slot = Slot(entryId).also { it.done = true }
                Log.i(TAG, "join refused at the commit: the next song is no longer admitted or its resampler is not ready")
            },
        )
        Log.i(TAG, "join staged: entry=$entryId rate=${staged.sampleRateHz}")
    }

    private fun refuse(staging: Slot, reason: String) {
        synchronized(staging) {
            staging.song?.source?.close()
            staging.song = null
        }
        Log.i(TAG, "join refused: $reason")
    }

    /** Runs under the swappable source's lock: volatile reads only. */
    private fun admits(entryId: Long, rateHz: Int): Boolean =
        !ended && queue.publishedNextEntryId == entryId && mayJoin() &&
            // So the commit never builds a resampler on the pacing thread.
            seat.resampler.stagedFor(rateHz) == true

    private fun commit(staged: HereticalStagedSong) {
        val song = staged.record
        pendingEntry = null
        tailRestored = false
        try {
            seat.resampler.reconfigure(staged.sampleRateHz)
        } catch (e: ResamplerBuildRefusedException) {
            Log.w(TAG, "join refused at the commit: ${e.message}")
            restartHeard = true
            return
        }
        song.diagnostics = song.diagnostics
            .copy(resamplerFilterMode = seat.resampler.filterMode.takeIf { staged.sampleRateHz != sampleRateHz })
        writing = song
        Log.i(TAG, "join committed: entry=${song.entryId}")
        seat.resampler.atOutgoingEnd {
            // Computed here, so the song starts at the level the settings give it now.
            val rg = seat.computeGain(song)
            song.diagnostics = song.diagnostics.withGain(rg)
            seat.gainStage.stepGainState(GainState(rg.linear))
            seat.stamp(song.rgStamp)
            writingStart = writePosition
            boundary = HereticalHeard(song, writePosition)
        }
    }

    /** The gain of the song being written was recomputed: its record carries it to the readout when heard. */
    fun regain(rg: RgComputed) {
        writing.diagnostics = writing.diagnostics.withGain(rg)
    }

    private fun HereticalDiagnosticsSnapshot.withGain(rg: RgComputed): HereticalDiagnosticsSnapshot = copy(
        replayGainLinear = rg.linear,
        replayGainActive = rg.active,
        replayGainMode = rg.modeLabel,
        normalizationSource = rg.source,
        temperedReturnedDb = if (temperedActive) rg.returnedDb else 0f,
    )

    /**
     * When the output has played up to the boundary ([headFrames]), move the queue to the written song and return it
     * as the heard one; else null. A queue that will not move there leaves [lapsed], or, with the pointer elsewhere,
     * [restartHeard].
     */
    fun hear(headFrames: Long): HereticalHeard? {
        val next = boundary ?: return null
        if (restartHeard || lapsed || headFrames < next.startFrame) return null
        boundary = null
        val from = heardEntryId
        val to = next.record.entryId
        if (from == null || to == null || !queue.advanceIfNext(from, to)) {
            // With the pointer elsewhere a listener's act is under way; the song's own end would advance past it.
            if (from != null && queue.currentEntryId != from) restartHeard = true else lapsed = true
            Log.i(TAG, "join refused: the queue no longer leads to the written song")
            return null
        }
        heardEntryId = to
        heardRecord = next.record
        Log.i(TAG, "join heard: entry=$to")
        return next
    }

    /** The session is ending: retire the staged build without waiting for it. */
    fun end() {
        ended = true
        retire()
    }

    private fun retire() {
        val staging = slot ?: return
        slot = null
        staging.job?.cancel()
        synchronized(staging) {
            staging.retired = true
            staging.song?.source?.close()
            staging.song = null
        }
    }
}
