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

    private companion object {
        const val TAG = "HereticalCrossfade"
        const val CHUNK = HereticalStreamingSession.CHUNK_FRAMES
    }

    override val sampleRateHz: Int get() = chain.sampleRateHz
    override val channelCount: Int get() = chain.channelCount
    override val sourceBitDepth: Int get() = chain.sourceBitDepth

    /** The chain's end with nothing held; once a mix is abandoned the chain is not read again. */
    override val isExhausted: Boolean get() = heldFrames == 0 && (draining || chain.isExhausted)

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
        if (state != PassageState.IDLE || draining) return false
        val h = hold ?: PassageHold(chain.channelCount, CHUNK, chain.sampleRateHz).also {
            it.chainBusy = false // every effects change rebuilds the session
            hold = it
        }
        h.adopt(store?.ring, store?.stretcher)
        capacityFrames = h.ringCapacityFrames
        val length = min(boundFrames, h.ringCapacityFrames.toLong())
        if (length < h.minFrames) return false
        val delay = chainDelayFrames()
        h.chainDelayFrames = delay
        val beats = store?.beats
        val planned = if (beats == null || !h.hasStretcher) 0L else h.plannedFrames(beats, length, min(maxHeldFrames, h.ringCapacityFrames.toLong()))
        if (planned > 0L) {
            h.engagePlanned(planned, beats!!, delay)
            Log.i(TAG, "beat plan latched: h=${h.plan.heldFrames} span=${h.plan.spanFrames} s=${h.plan.stretch} D=$delay")
        } else if (!h.engage(length.toInt())) {
            return false
        }
        h.holdTarget = h.heldFrames
        Log.i(TAG, "fade engaged: length=${h.lfArmed}")
        return true
    }

    /** The fade is forfeited before its mix: the held frames are passed on unmixed by the reads that follow. */
    fun release() {
        hold?.takeIf { it.state == PassageState.HOLD }?.release(null)
    }

    /**
     * The next song begins with the frames of the read in progress: mix the held tail into it. Returns the mix's span, 0
     * with nothing held.
     */
    fun arm(levelA: Float, levelB: Float): Int {
        val h = hold ?: return 0
        if (h.state != PassageState.HOLD) return 0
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
        if (chain.isExhausted) {
            h.release(null)
            return serve(h, target, requestedFrames)
        }
        // A kept read raises the target, which never passes the length, so it is capped before it is made.
        val lack = h.lfArmed - h.holdTarget
        var read = chain.readInterleaved(target, if (lack > 0) min(requestedFrames, lack) else requestedFrames)
        if (lack > 0 && read > 0 && h.state == PassageState.HOLD && trackHoldsEnough()) {
            h.holdTarget += read
            h.process(target, read) // held, nothing passed on
            read = chain.readInterleaved(target, requestedFrames)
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
