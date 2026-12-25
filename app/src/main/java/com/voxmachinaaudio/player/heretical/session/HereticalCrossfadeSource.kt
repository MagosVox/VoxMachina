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
import com.voxmachinaaudio.player.common.PassageBeats
import com.voxmachinaaudio.player.common.PassageHold
import com.voxmachinaaudio.player.common.PassageState
import com.voxmachinaaudio.player.common.TempoStretch
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import kotlin.math.max
import kotlin.math.min

/** The arrays one fade needs, allocated off the pacing thread, and the two tracks' beats when both carry one. */
internal class HereticalFadeStore(
    val ring: FloatArray?,
    val stretcher: TempoStretch?,
    val beats: PassageBeats?,
) {
    companion object {
        /** The longest transition length that can be set, in seconds. */
        private const val LONGEST_TRANSITION_SECONDS = 12L

        /**
         * The arrays a hold kept ready for skips needs, sized once for the longest fade of either kind; null on an OOM.
         */
        fun standing(outputRateHz: Int): HereticalFadeStore? = try {
            val chunk = HereticalStreamingSession.CHUNK_FRAMES
            val frames = PassageHold.longestPlanFrames(LONGEST_TRANSITION_SECONDS * outputRateHz, CHANNELS, chunk)
            HereticalFadeStore(
                ring = FloatArray(PassageHold.ringSize(frames.toInt(), CHANNELS, chunk)),
                stretcher = TempoStretch(CHANNELS, outputRateHz),
                beats = null,
            )
        } catch (e: OutOfMemoryError) {
            null
        }

        /**
         * Allocate for a transition of [transitionFrames] output frames; no ring when one of [capacityFrames] already
         * serves. Null with no transition length, or on an OOM.
         */
        fun of(transitionFrames: Long, beats: PassageBeats?, outputRateHz: Int, capacityFrames: Int): HereticalFadeStore? {
            if (transitionFrames <= 0L) return null
            // A matched hold is longer than the transition when the outgoing track is the slower one.
            val chunk = HereticalStreamingSession.CHUNK_FRAMES
            val frames = if (beats == null) {
                min(transitionFrames, PassageHold.capFrames(CHANNELS, chunk))
            } else {
                PassageHold.longestPlanFrames(transitionFrames, CHANNELS, chunk)
            }
            return try {
                HereticalFadeStore(
                    ring = if (capacityFrames >= frames) null else FloatArray(PassageHold.ringSize(frames.toInt(), CHANNELS, chunk)),
                    stretcher = if (beats == null) null else TempoStretch(CHANNELS, outputRateHz),
                    beats = beats,
                )
            } catch (e: OutOfMemoryError) {
                null
            }
        }

        private const val CHANNELS = 2
    }
}

/**
 * The crossfade's stage on the AudioTrack path, between the effects chain and the gain stage. Idle, it is a plain read of
 * the chain. Engaged, it reads ahead of what it passes on until the fade's length is held, then passes the oldest held
 * frames; once the next song commits under the resampler, its frames are mixed with the held tail ([PassageHold]).
 *
 * The hold is built at the first engagement and only this class calls it. Pacing thread only, [capacityFrames] excepted.
 */
internal class HereticalCrossfadeSource(
    private val chain: PcmFloatSource,
    /** The delay of the effects chain below, in frames; read at engagement. */
    private val chainDelayFrames: () -> Int = { 0 },
) : PcmFloatSource {
    // A skip's cut in progress: the frames still to play on alone, then what ends the sounding song, run once.
    private var cutWait = 0
    private var endOutgoing: (() -> Unit)? = null
    private var owedByResampler = 0

    /** The held frames the next arm may mix; newer ones are dropped. */
    private var armKeep = Int.MAX_VALUE

    private var cutRefused = false

    /** A fault of the chain, thrown once the frames held at it have been passed on. */
    private var fault: Exception? = null

    /** Whether a skip is pending, asked at a fault: then nothing is played out first. */
    var skipPending: () -> Boolean = { false }

    /** True from [beginCut] until the mix is armed. */
    var isCutting = false
        private set

    /** The held target was lowered to nothing before a song's end. */
    val isEmptying: Boolean get() = hold?.let { it.state == PassageState.HOLD && it.lfArmed == 0 } == true


    private companion object {
        const val TAG = "HereticalCrossfade"
        const val CHUNK = HereticalStreamingSession.CHUNK_FRAMES
    }

    override val sampleRateHz: Int get() = chain.sampleRateHz
    override val channelCount: Int get() = chain.channelCount
    override val sourceBitDepth: Int get() = chain.sourceBitDepth

    /** The chain's end with nothing held; once a mix is abandoned the chain is not read again. */
    override val isExhausted: Boolean get() = fault == null && heldFrames == 0 && (draining || chain.isExhausted)

    private var hold: PassageHold? = null
    private var draining = false

    /** The scale of the incoming track's frames past the mix's end within the committing read. */
    private var tailScale = 1f
    private var mixEnded = false

    /** Whether the track still holds two thirds of its capacity, asked now. Without a session, never. */
    var trackHoldsEnough: () -> Boolean = { false }

    /** Told at the first read after a mix has ended. */
    var onMixEnded: (() -> Unit)? = null

    /** The frames the ring now allocated holds; read off the pacing thread to size the next one. */
    @Volatile var capacityFrames = 0
        private set

    val state: PassageState get() = hold?.state ?: PassageState.IDLE

    val heldFrames: Int get() = hold?.heldFrames ?: 0

    /** A's frames held and no mix armed: they are still to be passed on by a later read. */
    val heldUnmixed: Int get() = if (state == PassageState.MIX) 0 else heldFrames

    /**
     * Start holding the outgoing tail, up to [boundFrames] output frames; a matched hold, whose mix is no longer than
     * that, may hold up to [maxHeldFrames]. False when [store] gives no room or the length is under the floor: the songs then join without a blend.
     */
    fun engage(store: HereticalFadeStore?, boundFrames: Long, maxHeldFrames: Long = boundFrames): Boolean {
        val standing = state == PassageState.HOLD
        if (!standing && state != PassageState.IDLE || draining || isCutting || fault != null) return false
        val h = hold ?: newHold()
        // A hold already holding keeps its ring.
        if (!standing) h.adopt(store?.ring, store?.stretcher)
        capacityFrames = h.ringCapacityFrames
        val length = min(boundFrames, h.ringCapacityFrames.toLong())
        if (length < h.minFrames) return false
        val delay = chainDelayFrames()
        h.chainDelayFrames = delay
        val beats = store?.beats
        val planned = if (beats == null || !h.hasStretcher) 0L else h.plannedFrames(beats, length, min(maxHeldFrames, h.ringCapacityFrames.toLong()))
        if (planned > 0L) {
            if (standing) h.retarget(planned.toInt(), beats) else h.engagePlanned(planned, beats!!, delay)
            Log.i(TAG, "beat plan latched: h=${h.plan.heldFrames} span=${h.plan.spanFrames} s=${h.plan.stretch} D=$delay")
        } else if (standing) {
            h.retarget(length.toInt())
        } else if (!h.engage(length.toInt())) {
            return false
        }
        if (!standing) h.holdTarget = h.heldFrames
        Log.i(TAG, "fade engaged: length=${h.lfArmed}")
        return true
    }

    private fun newHold() = PassageHold(chain.channelCount, CHUNK, chain.sampleRateHz).also {
        it.chainBusy = false // every effects change rebuilds the session
        hold = it
    }

    /** Take [store]'s arrays ahead of the first engagement. Not on the pacing thread. */
    fun prepare(store: HereticalFadeStore) {
        val h = hold ?: newHold()
        if (h.state != PassageState.IDLE) return
        h.adopt(store.ring, store.stretcher)
        capacityFrames = h.ringCapacityFrames
    }

    /** The fewest frames a fade is made of. */
    val floorFrames: Long get() = (hold ?: newHold()).minFrames

    /** Clear the history of the effects below, where a skipped-to song begins. */
    fun resetEffects() {
        (chain as? HereticalDspChainSource)?.resetEffects()
    }

    /** The effects chain's delay as of the latest engagement. */
    val engagedDelayFrames: Int get() = hold?.chainDelayFrames ?: 0

    /** Change the length held to [frames], with no plan; frames above it are passed on as the chain is left unread. */
    fun retarget(frames: Long) {
        val h = hold?.takeIf { it.state == PassageState.HOLD } ?: return
        h.retarget(min(frames, h.ringCapacityFrames.toLong()).toInt())
    }

    /** Forget a latched plan; the length held stays. */
    fun dropPlan() {
        hold?.takeIf { it.state == PassageState.HOLD }?.let { it.retarget(it.lfArmed) }
    }

    /** Lower the length held to nothing; the held frames are passed on as the chain is left unread. */
    fun empty() {
        val h = hold?.takeIf { it.state == PassageState.HOLD } ?: return
        h.retarget(0)
    }

    /**
     * Latch a skip's beat-matched plan; false with no stretcher. [positionFrames] is the oldest held frame's position
     * in its song.
     */
    fun latchSkip(spanFrames: Long, beats: PassageBeats, positionFrames: Long, waitFrames: Long): Boolean {
        val h = hold?.takeIf { it.state == PassageState.HOLD && it.hasStretcher } ?: return false
        h.latchSkip(spanFrames, beats, positionFrames, waitFrames)
        return true
    }

    /**
     * Cut to the next song: [waitFrames] held frames play on alone with nothing read, then [endOutgoing] is run and the
     * chain is read until the next song is armed, everything held. The mix takes at most [keepFrames] of the held
     * frames, the oldest; [owedFrames] of the sounding song are still to arrive from the chain.
     */
    fun beginCut(waitFrames: Int, keepFrames: Int, owedFrames: Int, endOutgoing: () -> Unit) {
        if (state != PassageState.HOLD) return
        cutWait = waitFrames
        armKeep = keepFrames
        owedByResampler = owedFrames
        this.endOutgoing = endOutgoing
        cutRefused = false
        isCutting = true
    }

    /** The next song will not be taken: the cut reads no further. */
    fun refuseCut() {
        cutRefused = true
    }

    /** Give up a cut whose sounding song has not been ended; the held frames stay. */
    fun cancelCut() {
        if (!isCutting || endOutgoing == null) return
        isCutting = false
        endOutgoing = null
        armKeep = Int.MAX_VALUE
        dropPlan()
    }

    /**
     * The fade is forfeited before its mix: the held frames are passed on unmixed by the reads that follow, and [body]
     * runs where they end.
     */
    fun release(body: (() -> Unit)? = null) {
        val h = hold?.takeIf { it.state == PassageState.HOLD }
        if (h == null) body?.invoke() else h.release(body)
    }

    /**
     * The next song begins with the frames of the read in progress: mix the held tail into it. Returns the mix's span, 0
     * with nothing held.
     */
    fun arm(levelA: Float, levelB: Float): Int {
        val h = hold ?: return 0
        if (h.state != PassageState.HOLD) return 0
        h.keepOldest(armKeep)
        armKeep = Int.MAX_VALUE
        isCutting = false
        if (h.heldFrames == 0) {
            h.dispose()
            return 0
        }
        val span = h.armMix(levelA, levelB)
        h.holdWireThroughFade()
        tailScale = if (h.law.wire > 0f) h.law.gB / h.law.wire else 1f
        return span
    }

    /** The incoming track gives nothing: play the rest of the held tail out alone and end. False outside a mix. */
    fun abandonMix(): Boolean {
        if (state != PassageState.MIX) return false
        draining = true
        return true
    }

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        if (mixEnded) {
            mixEnded = false
            onMixEnded?.invoke()
        }
        val h = hold ?: return chain.readInterleaved(target, requestedFrames)
        fault?.let {
            if (h.state == PassageState.IDLE) {
                fault = null
                throw it
            }
        }
        return when (h.state) {
            PassageState.IDLE -> if (draining) 0 else chain.readInterleaved(target, requestedFrames)
            PassageState.HOLD -> holdTurn(h, target, requestedFrames)
            PassageState.MIX -> mixTurn(h, target, requestedFrames)
            PassageState.RELEASE -> serve(h, target, requestedFrames)
        }
    }

    private fun serve(h: PassageHold, target: FloatArray, frames: Int): Int {
        val served = h.serveRelease(target, frames)
        return if (served > 0) served else readInterleaved(target, frames)
    }

    // One chunk is read, as a plain read does. While the target is short and the track, asked after that read, still
    // holds two thirds of its capacity, the chunk is kept and a second one read. Nothing is passed on before the turn's
    // last read: a next song committing in either finds nothing of this turn written.
    private fun holdTurn(h: PassageHold, target: FloatArray, requestedFrames: Int): Int {
        if (isCutting) return cutTurn(h, target, requestedFrames)
        if (chain.isExhausted) {
            h.release(null)
            return serve(h, target, requestedFrames)
        }
        // A target above a lowered length falls by one chunk a turn, the chain left unread.
        h.holdTarget = min(h.holdTarget, max(h.lfArmed, h.heldFrames))
        val over = h.holdTarget - h.lfArmed
        if (over > 0) {
            h.holdTarget -= min(requestedFrames, over)
            return h.process(target, 0)
        }
        // A kept read raises the target, which never passes the length, so it is capped before it is made.
        val lack = h.lfArmed - h.holdTarget
        var read = holdRead(h, target, if (lack > 0) min(requestedFrames, lack) else requestedFrames)
        if (lack > 0 && read > 0 && h.state == PassageState.HOLD && trackHoldsEnough()) {
            h.holdTarget += read
            h.process(target, read) // held, nothing passed on
            read = holdRead(h, target, requestedFrames)
        }
        if (fault != null) {
            h.release(null)
            return serve(h, target, requestedFrames)
        }
        // With nothing held at a commit the hold is idle and passes the next song's own frames on.
        if (read > 0) return if (h.state == PassageState.MIX) mixed(h, target, read) else h.process(target, read)
        if (h.state != PassageState.HOLD) return 0
        if (chain.isExhausted) {
            h.release(null)
            return serve(h, target, requestedFrames)
        }
        // Nothing for now: the hold gives its oldest frames and filling goes on.
        h.holdTarget = max(0, h.holdTarget - requestedFrames)
        return h.process(target, 0)
    }

    // A read of the chain under a hold with no cut: a fault costs none of the frames already held.
    private fun holdRead(h: PassageHold, target: FloatArray, frames: Int): Int = try {
        chain.readInterleaved(target, frames)
    } catch (e: Exception) {
        if (h.state != PassageState.HOLD || h.heldFrames == 0 || skipPending()) throw e
        Log.w(TAG, "read failed: the held frames are played first", e)
        fault = e
        0
    }

    private fun cutTurn(h: PassageHold, target: FloatArray, requestedFrames: Int): Int {
        val alone = minOf(cutWait, requestedFrames, h.heldFrames)
        if (alone > 0) {
            h.holdTarget = h.heldFrames - alone
            cutWait -= alone
            return h.process(target, 0)
        }
        endOutgoing?.let {
            endOutgoing = null
            // Room for what the resampler still owes: nothing is passed on again before the arm.
            h.keepOldest(h.ringCapacityFrames - owedByResampler)
            h.holdTarget = h.ringCapacityFrames
            it()
        }
        while (!cutRefused) {
            val read = chain.readInterleaved(target, requestedFrames)
            // A refusal inside that read: what follows would never be armed.
            if (cutRefused) break
            if (h.state != PassageState.HOLD) {
                return if (h.state == PassageState.MIX) mixed(h, target, read) else h.process(target, read)
            }
            if (read <= 0) return 0
            h.process(target, read)
        }
        return 0
    }

    // A chunk ends where the mix ends: no more is asked for than the mix still owes.
    private fun mixTurn(h: PassageHold, target: FloatArray, requestedFrames: Int): Int {
        if (!draining) {
            val read = chain.readInterleaved(target, min(requestedFrames, h.mixOwed))
            if (read > 0) return mixed(h, target, read)
            if (!chain.isExhausted) return 0
        }
        val out = h.drainTail(target, min(requestedFrames, CHUNK))
        noteMixEnd(h)
        return out
    }

    private fun mixed(h: PassageHold, target: FloatArray, frames: Int): Int {
        if (frames <= 0) return frames
        val owed = h.mixOwed
        val out = h.process(target, frames)
        // The committing read was not capped: the gain stage still stands at the louder level over its rest.
        for (i in owed * channelCount until out * channelCount) target[i] *= tailScale
        noteMixEnd(h)
        return out
    }

    private fun noteMixEnd(h: PassageHold) {
        if (h.state == PassageState.IDLE) mixEnded = true
    }

    override fun close() = chain.close()
}
