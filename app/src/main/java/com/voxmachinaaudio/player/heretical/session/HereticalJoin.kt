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
import com.voxmachinaaudio.player.common.BeatGrid
import com.voxmachinaaudio.player.common.DecodeEndWitness
import com.voxmachinaaudio.player.common.PassageAdmission
import com.voxmachinaaudio.player.common.PassageBeats
import com.voxmachinaaudio.player.common.PassageState
import com.voxmachinaaudio.player.common.PassageStretchPlan
import com.voxmachinaaudio.player.common.TempoGrid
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
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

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
    /** DST-compressed DSD, which is never read ahead of for a fade. */
    val isDst: Boolean = false,
    /** A seek in this song lands on the exact frame. */
    val exactSeek: Boolean = false,
) {
    /** Left by a skip: it has a listening row and no completion. */
    @Volatile var skipped = false
}

/** The beats a skip's cut is planned from: the sounding song's whole grid and the chosen song's opening beat. */
internal class HereticalSkipBeats(val outgoing: TempoGrid, val incoming: BeatGrid)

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
    /** What a crossfade into this song needs; null with no transition length. */
    val fade: HereticalFadeStore? = null,
    /** What a skip into this song needs to fall on the beat; null when either song carries none. */
    val skipBeats: HereticalSkipBeats? = null,
)

/** What the factory gives a session that may run one song into the next. */
internal class HereticalJoinSeat(
    val swappable: SwappablePcmSource,
    val resampler: HotSwappableResamplerSource,
    val gainStage: HereticalGainStage,
    /** Builds the next song for this session's output; null when it would not be played on it. */
    /** Builds the next song; the second argument is the library id of the song it follows, whose beats are read with its own. */
    val stage: suspend (HereticalNextTrack, Long?) -> HereticalStagedSong?,
    val computeGain: (HereticalSongRecord) -> RgComputed,
    val stamp: (HereticalRgStamp) -> Unit,
    /** The session's crossfade stage, under the gain stage; null joins without a blend. */
    val crossfade: HereticalCrossfadeSource? = null,
    /** The transition length set now, in seconds. */
    val transitionSeconds: () -> Int = { 0 },
    /** The skip length set now, in seconds. */
    val skipSeconds: () -> Int = { 0 },
    /** The queue's current song's identity; it may read the file, so it is called off the pacing thread. */
    val currentRequest: () -> RequestIdentity = { error("no request reader") },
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
 * With a skip length set, a few seconds of the sounding song are kept ready. A skip then moves the queue at once and
 * is pending until the chosen song is heard: the queue names that song while the listener hears another. A skip that
 * cannot be blended is given up by [restartHeard].
 *
 * Runs on the pacing thread. The build runs on IO, [end] on whichever thread releases the session, [admitsSkip],
 * [arrive] and [handOver] on the thread that presses, and [regain] and the volatile reads on any thread.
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
        /** Over the lead: a fade's length held, at up to two chunks read per chunk written, and a margin. */
        const val FADE_LEAD_LENGTHS = 3L
        const val FADE_LEAD_MARGIN_MS = 1000L
        /** The highest DSD bit rate blended: DSD128 of the 48 kHz family. */
        const val MAX_BLENDED_DSD_HZ = 6_144_000L
        /** The longest beat a track carries, at 60 beats a minute. */
        const val LONGEST_BEAT_MS = 1000L
    }

    private class Skip {
        /** Null until the queue has moved. */
        @Volatile var target: HereticalNextTrack? = null
        /** The chosen song's record once it is under the resampler. Pacing thread. */
        var record: HereticalSongRecord? = null
    }

    /** No further skip is taken: the pacing loop has ended, with a skip [pending] or without. */
    private class Closed(val pending: Boolean)

    // Null, the pending [Skip], or [Closed].
    private val claim = AtomicReference<Any?>(null)
    private val pendingSkip: Skip? get() = claim.get() as? Skip

    /** From a press until the chosen song is heard, and for good in a session that ended in between. */
    val isSkipPending: Boolean get() = claim.get().let { it is Skip || (it as? Closed)?.pending == true }

    // The arrays of a hold kept ready, once made; off the pacing thread.
    @Volatile private var readyStore: HereticalFadeStore? = null

    /** The staged build. [done] with no [song] is a refusal, held so the same entry is not built twice. */
    private class Slot(val entryId: Long, val owner: Any? = null) {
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
    private var ended = false

    /** A commit was refused on the read that ended the song's content: its tail is still to be read. */
    private var tailRestored = false

    // The crossfade, pacing thread only: the staged song awaiting its commit, and the entry the hold was engaged for.
    private var pendingStaged: HereticalStagedSong? = null
    private var engagedEntry: Long? = null

    // Non-null from a mix's arm until its end: the level the blend glides to, stepped to then (a song committing inside the
    // mix replaces it with its own). [newerLevel] is a change made meanwhile, ramped to after that step. Both are guarded
    // with the gain stage's level by [levelLock].
    private var mixEndLevel: GainState? = null
    private var newerLevel: GainState? = null
    private val levelLock = Any()

    /** The session's output frames the latest mix spans, from [mixStartFrame] to [mixEndFrame]; equal with none. */
    @Volatile var mixStartFrame = 0L
        private set
    @Volatile var mixEndFrame = 0L
        private set

    /** True from a next song's commit until it is heard or refused: the output is being written a song other than the heard one. */
    @Volatile var handOverOpen = false
        private set

    init {
        seat.crossfade?.let { stage ->
            stage.onMixEnded = ::applyMixEndLevel
            // The join is made off the pacing thread.
            if (seat.skipSeconds() > 0) readyStore = HereticalFadeStore.standing(sampleRateHz)?.also(stage::prepare)
        }
    }

    /**
     * Whether a press can be blended, from this session's state alone. [paused] and [blendSounding] are the listener's
     * transport and a mix still being heard; paused, no press is taken. A second press while one is pending is taken
     * until the cut is made.
     */
    fun admitsSkip(paused: Boolean, blendSounding: Boolean): Boolean {
        val stage = seat.crossfade ?: return false
        if (paused || seat.skipSeconds() <= 0 || ended || lapsed || restartHeard || !mayJoin() || isUnheard) return false
        if (pendingSkip != null) return true
        return !blendSounding && stage.state == PassageState.HOLD && stage.heldFrames >= stage.floorFrames &&
            blends(writing) && writing.probedDurationMs > 0L
    }

    /** Claim the session for a skip, before the queue moves; false once the pacing loop has ended. */
    fun arrive(): Boolean {
        while (true) {
            val current = claim.get()
            if (current is Closed) return false
            if (claim.compareAndSet(current, Skip())) return true
        }
    }

    /** The queue has moved: blend into what it now names. False when it names nothing that can be played. */
    fun handOver(): Boolean {
        // Closed meanwhile: the session's end gives the skip up.
        val skip = pendingSkip ?: return true
        val entryId = queue.currentEntryId ?: return false
        val uri = queue.currentTrackUri ?: return false
        skip.target = HereticalNextTrack(entryId, uri, queue.currentTrackTitle) { seat.currentRequest() }
        return true
    }

    /**
     * The pacing loop has ended: take no further skip. True when one was pending; without [takeExit] it is given up
     * and stops being pending.
     */
    fun closeSkips(takeExit: Boolean = true): Boolean {
        val before = claim.getAndUpdate { it as? Closed ?: Closed(takeExit && it is Skip) }
        return if (before is Closed) before.pending else before is Skip
    }

    /** The written song has been committed and is not yet heard; never once [lapsed], when no restart is owed. */
    val isUnheard: Boolean get() = !lapsed && writing !== heardRecord

    /** A next song is staged or handed over, so a read of zero may not be the end. */
    val isJoining: Boolean
        get() = pendingStaged != null || isUnheard || pendingSkip != null ||
            (tailRestored && writing.chain?.isExhausted == false) ||
            (seat.crossfade?.heldFrames ?: 0) > 0

    /** Before each read: [framesWritten] is the output frame that read will produce first. */
    fun tick(framesWritten: Long) {
        if (lapsed) return
        writePosition = framesWritten
        val skip = pendingSkip
        if (skip != null) {
            tickSkip(skip, framesWritten)
            return
        }
        val nextId = queue.publishedNextEntryId
        if (isUnheard) {
            if (nextId != writing.entryId) {
                restartHeard = true
                Log.i(TAG, "join refused: the next entry changed before it was heard")
            }
            return
        }
        // An edit while the tail is held and not yet mixed gives the held frames back; in a mix the next entry is a third song.
        if (engagedEntry != null && engagedEntry != nextId) {
            // With a skip length set they stay held, at the length kept ready.
            if (seat.skipSeconds() > 0) seat.crossfade?.retarget(readyFrames()) else seat.crossfade?.release()
            engagedEntry = null
        }
        slot?.let { if (it.entryId != nextId) retire() }
        keepReady(nextId, framesWritten)
        pendingStaged?.let { pending ->
            val it = pending.record.entryId!!
            if (it == nextId) {
                // A filter change after staging drops the built kernel: stage it again while there is time.
                if (seat.resampler.stagedFor(pending.sampleRateHz) != true) seat.resampler.stageForRate(pending.sampleRateHz)
                engage(it, framesWritten)
                return
            }
            seat.swappable.cancelPendingSwap()
            writing.chain?.endsAtContent = false
            pendingStaged = null
            Log.i(TAG, "join refused: the next entry changed")
        }
        val song = writing
        if (nextId == null || heardEntryId == null || !mayJoin() || song.probedDurationMs <= 0L) return
        val leftMs = song.probedDurationMs - readFrames(framesWritten) * 1000L / sampleRateHz
        val seconds = seat.transitionSeconds()
        val fadeLeadMs = if (seat.crossfade == null || seconds <= 0) 0L else FADE_LEAD_LENGTHS * seconds * 1000L + FADE_LEAD_MARGIN_MS
        if (leftMs > NETWORK_LEAD_MS + fadeLeadMs) return
        val current = slot
        if (current != null) {
            install(current)
            return
        }
        val track = readNextTrack() ?: return
        val network = track.uri?.startsWith("http", ignoreCase = true) == true
        if (track.entryId != nextId || (!network && leftMs > LEAD_MS + fadeLeadMs)) return
        build(track, song.songId)
    }

    /** The written song's frames read from its chain: those written and, ahead of them, those held. */
    private fun readFrames(framesWritten: Long): Long {
        val held = seat.crossfade?.heldUnmixed ?: 0
        return framesWritten - writingStart + writing.seekBaseFrames + held
    }

    /**
     * Start holding the written song's tail for the staged next one. The length is the transition set now, within half of
     * each song and what reading can still reach: the frames held already and, at two chunks read per chunk written,
     * half of what is left to read.
     */
    private fun engage(entryId: Long, framesWritten: Long) {
        val crossfade = seat.crossfade ?: return
        val state = crossfade.state
        if (engagedEntry == entryId || (state != PassageState.IDLE && state != PassageState.HOLD)) return
        // Held frames being let go are not taken up again.
        if (crossfade.isEmptying && crossfade.heldFrames > 0) return
        val staged = pendingStaged ?: return
        val seconds = seat.transitionSeconds()
        if (seconds <= 0 || !blends(writing) || !blends(staged.record)) return
        val outgoing = writing.probedDurationMs * sampleRateHz / 1000L
        val incoming = staged.record.probedDurationMs * sampleRateHz / 1000L
        val left = outgoing - readFrames(framesWritten)
        val reach = crossfade.heldFrames + left / 2
        val bound = minOf(seconds.toLong() * sampleRateHz, outgoing / 2, incoming / 2, reach)
        // A matched hold may be longer than the mix, never past the half bounds.
        if (crossfade.engage(staged.fade, bound, minOf(outgoing / 2, reach))) engagedEntry = entryId
    }

    /** The frames kept ready for a skip: its longest stretch of the sounding song, and one beat to wait for. */
    private fun readyFrames(): Long =
        (seat.skipSeconds().toLong() * sampleRateHz / (1.0 - PassageAdmission.TEMPO_LIMIT)).toLong() +
            LONGEST_BEAT_MS * sampleRateHz / 1000L

    // With a skip length set, a few seconds of the sounding song are held. Before its end they are let go, unless a
    // crossfade holds them, so the join that follows is made with nothing held.
    private fun keepReady(nextId: Long?, framesWritten: Long) {
        val stage = seat.crossfade ?: return
        if (engagedEntry != null) return
        val song = writing
        val wanted = seat.skipSeconds() > 0
        val duration = song.probedDurationMs * sampleRateHz / 1000L
        val left = duration - readFrames(framesWritten)
        val ending = nextId != null && left <= LEAD_MS * sampleRateHz / 1000L
        when (stage.state) {
            PassageState.HOLD -> if (!wanted || ending) stage.empty()
            PassageState.IDLE -> if (wanted && !ending && duration > 0L && mayJoin() && blends(song)) {
                stage.engage(readyStore, minOf(readyFrames(), duration / 2, left / 2))
            }
            else -> Unit
        }
    }

    // The pending skip's turn: nothing else is staged or engaged.
    private fun tickSkip(skip: Skip, framesWritten: Long) {
        val stage = seat.crossfade ?: return
        if (restartHeard) return
        if (isUnheard) {
            if (writing !== skip.record) giveUp("another song was handed over first")
            return
        }
        val target = skip.target ?: return
        // The cut is made and its commit is still to come.
        if (skip.record != null) return
        if (pendingStaged != null) {
            seat.swappable.cancelPendingSwap()
            writing.chain?.endsAtContent = false
            pendingStaged = null
        }
        engagedEntry = null
        if (slot?.owner !== skip) stage.cancelCut()
        // The sounding song has been read to its end: it plays out, and the session's end gives the skip up.
        if (stage.state == PassageState.RELEASE) return
        if (!mayJoin() || stage.state != PassageState.HOLD) return giveUp("nothing is held to blend from")
        if (stage.isCutting) return
        // Frames being let go, or held to a natural fade's shorter length, are filled again while the song is built.
        stage.retarget(max(stage.heldFrames.toLong(), readyFrames()))
        val staging = slot
        if (staging == null || staging.owner !== skip) {
            retire()
            build(target, writing.songId, skip)
            return
        }
        val staged = synchronized(staging) {
            if (!staging.done) return
            staging.song
        }
        if (staged == null) return giveUp("the chosen song could not be built")
        if (!blends(staged.record) || staged.record.probedDurationMs <= 0L) return giveUp("the chosen song is not blended")
        seat.resampler.stageForRate(staged.sampleRateHz)
        when (seat.resampler.stagedFor(staged.sampleRateHz)) {
            false -> Unit
            null -> giveUp("the resampler could not be built")
            true -> cut(skip, staging, staged, framesWritten)
        }
    }

    // Plan the cut over what is held; the sounding song is ended once the wait has played.
    private fun cut(skip: Skip, staging: Slot, staged: HereticalStagedSong, framesWritten: Long) {
        val stage = seat.crossfade ?: return
        val song = writing
        val chain = song.chain ?: return giveUp("the sounding song cannot be cut")
        // Its end is already on the way through the resampler: it plays out.
        if (chain.contentEnded) return
        val held = stage.heldFrames.toLong()
        if (held < stage.floorFrames) return giveUp("too little is held")
        val length = minOf(
            seat.skipSeconds().toLong() * sampleRateHz,
            song.probedDurationMs * sampleRateHz / 2000L,
            staged.record.probedDurationMs * sampleRateHz / 2000L,
        )
        if (length < stage.floorFrames) return giveUp("the fade would be too short")
        val owed = seat.resampler.owedFrames().toInt()
        val span = minOf(length, held)
        var wait = 0L
        var keep = span
        stage.dropPlan()
        val grids = staged.skipBeats
        if (grids != null && (song.seekBaseFrames == 0L || song.exactSeek)) {
            // The oldest held frame's position in its song.
            val position = framesWritten - writingStart + song.seekBaseFrames
            val delay = stage.engagedDelayFrames
            val beats = PassageBeats(
                PassageStretchPlan.beatAt(grids.outgoing, (position - delay).toDouble() / sampleRateHz),
                grids.incoming,
            )
            val w = PassageStretchPlan.skipWait(
                beats, sampleRateHz, delay, position, span, held + owed, HereticalStreamingSession.CHUNK_FRAMES,
            )
            if (w in 0L..held && stage.latchSkip(span, beats, position, w)) {
                wait = w
                keep = PassageStretchPlan.skipHeldFrames(span, PassageStretchPlan.stretchOf(beats))
                Log.i(TAG, "skip beat plan latched: P=$position w=$w span=$span")
            }
        }
        val entryId = staged.record.entryId!!
        stage.beginCut(wait.toInt(), keep.toInt(), owed) {
            synchronized(staging) { staging.song = null } // the swappable source owns it now
            slot = null
            skip.record = staged.record
            seat.swappable.prepareSwap(
                newSource = staged.source,
                newDurationFrames = staged.durationFrames,
                expectedGeneration = entryId,
                generationFn = { if (admitsCut(skip, staged.sampleRateHz)) entryId else NO_ENTRY },
                onSwapCommitted = { commit(staged, skip) },
                onStaleGenDiscard = {
                    handOverOpen = false
                    giveUp("the chosen song is no longer wanted")
                },
            )
            chain.endsAtContent = true
            chain.cut = true
        }
    }

    // As [admits], for a skip: the chosen song is matched by its own claim.
    private fun admitsCut(skip: Skip, rateHz: Int): Boolean {
        handOverOpen = true
        val admitted = !ended && claim.get() === skip && mayJoin() && seat.resampler.stagedFor(rateHz) == true
        if (!admitted) handOverOpen = false
        return admitted
    }

    private fun giveUp(reason: String) {
        restartHeard = true
        seat.crossfade?.refuseCut()
        Log.i(TAG, "skip not blended: $reason")
    }

    // DST, and DSD above DSD128, decode too slowly to be read ahead of: joined without a blend.
    private fun blends(song: HereticalSongRecord): Boolean =
        !song.isDst && (!song.diagnostics.isDsdSource || song.diagnostics.dsdFrequencyHz <= MAX_BLENDED_DSD_HZ)

    private fun build(track: HereticalNextTrack, outgoingSongId: Long?, owner: Any? = null) {
        val staging = Slot(track.entryId, owner)
        slot = staging
        staging.job = scope.launch(Dispatchers.IO) {
            // A skip length set since the session began: made here, taken up once nothing is held.
            if (readyStore == null && seat.crossfade != null && seat.skipSeconds() > 0) {
                readyStore = HereticalFadeStore.standing(sampleRateHz)
            }
            val song = try {
                seat.stage(track, outgoingSongId)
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
        pendingStaged = staged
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
                pendingStaged = null
                handOverOpen = false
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

    /** Runs under the swappable source's lock: volatile reads and the hand-over flag only. */
    private fun admits(entryId: Long, rateHz: Int): Boolean {
        // Open before the read: a queue arranged from here on keeps the next entry.
        handOverOpen = true
        val admitted = !ended && pendingSkip == null && queue.publishedNextEntryId == entryId && mayJoin() &&
            // So the commit never builds a resampler on the pacing thread.
            seat.resampler.stagedFor(rateHz) == true
        if (!admitted) handOverOpen = false
        return admitted
    }

    private fun commit(staged: HereticalStagedSong, skip: Skip? = null) {
        val song = staged.record
        // Held frames are mixed only into the song they were held for, or into a skipped-to one.
        val mixes = skip != null || engagedEntry == song.entryId
        pendingStaged = null
        engagedEntry = null
        tailRestored = false
        handOverOpen = true
        try {
            seat.resampler.reconfigure(staged.sampleRateHz)
        } catch (e: ResamplerBuildRefusedException) {
            Log.w(TAG, "join refused at the commit: ${e.message}")
            restartHeard = true
            seat.crossfade?.refuseCut()
            handOverOpen = false
            return
        }
        song.diagnostics = song.diagnostics
            .copy(resamplerFilterMode = seat.resampler.filterMode.takeIf { staged.sampleRateHz != sampleRateHz })
        writing = song
        Log.i(TAG, "join committed: entry=${song.entryId}")
        val begin = {
            // Computed here, so the song starts at the level the settings give it now.
            val rg = seat.computeGain(song)
            song.diagnostics = song.diagnostics.withGain(rg)
            startAt(rg.linear)
            seat.stamp(song.rgStamp)
            writingStart = writePosition
            boundary = HereticalHeard(song, writePosition)
        }
        seat.resampler.atOutgoingEnd {
            val crossfade = seat.crossfade
            if (skip != null) crossfade?.resetEffects()
            // Frames still held and not to be mixed are passed on first; the next song begins behind them.
            if (!mixes && crossfade?.state == PassageState.HOLD && crossfade.heldFrames > 0) {
                crossfade.release(begin)
            } else {
                begin()
            }
        }
    }

    /**
     * The incoming song's frames begin here, at [level]. With a tail held they are mixed with it and the gain stage stands
     * at the louder of the two levels until the mix ends; a song committing inside a mix only changes the level it ends at.
     */
    private fun startAt(level: Float) = synchronized(levelLock) {
        val crossfade = seat.crossfade
        if (crossfade?.state == PassageState.MIX) {
            mixEndLevel = GainState(level)
            newerLevel = null // [level] was computed from the settings as they are now
            return@synchronized
        }
        val outgoing = seat.gainStage.level
        val span = crossfade?.arm(outgoing, level) ?: 0
        if (span <= 0) {
            seat.gainStage.stepGainState(GainState(level))
            return@synchronized
        }
        mixEndLevel = GainState(level)
        seat.gainStage.stepGainState(GainState(max(outgoing, level)))
        mixStartFrame = writePosition
        mixEndFrame = writePosition + span
    }

    // Pacing thread, at the first read after the mix.
    private fun applyMixEndLevel() = synchronized(levelLock) {
        mixEndLevel?.let { seat.gainStage.stepGainState(it) }
        newerLevel?.let { seat.gainStage.updateGainState(it) }
        mixEndLevel = null
        newerLevel = null
    }

    /** A change of the listener's level, from any thread: during a mix it is kept and applied at the mix's end. */
    fun updateLevel(level: GainState) = synchronized(levelLock) {
        if (mixEndLevel != null) newerLevel = level else seat.gainStage.updateGainState(level)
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
        val skip = pendingSkip
        if (skip != null) {
            handOverOpen = false
            // The queue moved at the press and is not moved again.
            if (skip.record !== next.record || queue.currentEntryId != to) {
                giveUp("the queue no longer names the chosen song")
                return null
            }
            heardRecord.skipped = true
            heardEntryId = to
            heardRecord = next.record
            claim.compareAndSet(skip, null)
            Log.i(TAG, "skip heard: entry=$to")
            return next
        }
        val advanced = from != null && to != null && queue.advanceIfNext(from, to)
        handOverOpen = false
        if (!advanced) {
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
        handOverOpen = false
        pendingStaged = null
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
