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

package com.voxmachinaaudio.player.heretical.native

import android.util.Log

/**
 * The AudioTrack sink's handle on the Luminous ring.
 *
 * One per sink. It owns the native producer, the accepted-frame cursor (the stream domain: frames this AudioTrack
 * accepted since it was created, the same domain as `playbackHeadPosition` and `getTimestamp().framePosition`),
 * and the failure policy: the tap is a DISPLAY feature, so any native fault (library missing, bad handle) kills
 * the tap permanently and never reaches the playback path.
 *
 * ARMED HINT. The native ring is armed only while a reader holds the lease. Every native call reports the armed
 * state; this class caches it ([armedHint], at most one chunk stale). While the hint is false, a write does not
 * cross into native at all except once per [DISARMED_PROBE_NS] (to notice a re-arm), and the sink skips its
 * timestamp reads.
 *
 * Threading: every method is called from the sink's pacing thread (or the thread that closes it after the pacing
 * thread has been joined), never from a real-time thread.
 */
internal class HereticalLuminousTap {

    @Volatile private var handle: Long = 0L
    @Volatile private var dead: Boolean = false
    private var cursorFrames: Long = 0L

    /** The armed state reported by the last native call (optimistic until told otherwise). */
    @Volatile var armedHint: Boolean = true
        private set
    private var lastProbeNs: Long = 0L

    val isOpen: Boolean get() = handle != 0L && !dead

    /** Frames the track has accepted since it was created (the stamp domain of the tap). */
    val acceptedFrames: Long get() = cursorFrames

    /**
     * Take the ring for this sink. [kind] is a `NativeLuminousBridge.KIND_*`; [depthBits] the effective depth;
     * [originDepthBits] the integer depth a float payload originated at (0 = float origin or unknown).
     * Idempotent: an already-open tap is left as is.
     */
    fun open(sampleRateHz: Int, channelCount: Int, kind: Int, depthBits: Int, originDepthBits: Int): Boolean {
        if (dead) return false
        if (handle != 0L) return true
        return guarded("open") {
            val h = NativeLuminousBridge.nativeProducerOpen(
                NativeLuminousBridge.ROUTE_AUDIO_TRACK,
                sampleRateHz,
                channelCount,
                kind,
                depthBits,
                false,
                originDepthBits,
            )
            if (h > 0L) {
                handle = h
                armedHint = true
            }
            h > 0L
        } ?: false
    }

    /** [frames] float frames the track accepted, starting at [offsetFloats] of [buf]. */
    fun onAcceptedFloats(buf: FloatArray, offsetFloats: Int, frames: Int) {
        if (frames <= 0) return
        val h = handle
        val c = cursorFrames
        cursorFrames = c + frames
        if (h == 0L || dead || !shouldCross()) return
        guarded("tapFloats") { armedHint = NativeLuminousBridge.nativeTapFloats(h, buf, offsetFloats, frames, c) }
    }

    /** [frames] packed-integer frames the track accepted, starting at [offsetBytes] of [buf]. */
    fun onAcceptedBytes(buf: ByteArray, offsetBytes: Int, frames: Int) {
        if (frames <= 0) return
        val h = handle
        val c = cursorFrames
        cursorFrames = c + frames
        if (h == 0L || dead || !shouldCross()) return
        guarded("tapBytes") { armedHint = NativeLuminousBridge.nativeTapBytes(h, buf, offsetBytes, frames, c) }
    }

    /** Armed: always cross. Disarmed: cross at most once per [DISARMED_PROBE_NS] to notice a re-arm. */
    private fun shouldCross(): Boolean {
        if (armedHint) return true
        val now = System.nanoTime()
        if (now - lastProbeNs < DISARMED_PROBE_NS) return false
        lastProbeNs = now
        return true
    }

    /**
     * The AudioTrack was rebuilt (DEAD_OBJECT recovery): its frame domain restarts at 0. A write that failed
     * was never tapped, so nothing is re-drawn; the epoch bump marks the new track's frame-domain discontinuity
     * (and resets the placement latch natively).
     */
    fun onRecreate() {
        cursorFrames = 0L
        val h = handle
        if (h == 0L || dead) return
        guarded("bumpEpoch") { NativeLuminousBridge.nativeProducerBumpEpoch(h) }
    }

    /**
     * R7 placement (see `NativeLuminousBridge.nativePublishPlacement`). Updates [armedHint]. All times are
     * `System.nanoTime`.
     */
    fun publishPlacement(
        haveTimestamp: Boolean,
        tsFrame: Long,
        tsTimeNs: Long,
        haveFallback: Boolean,
        fallbackFrame: Long,
        playing: Boolean,
        nowNs: Long,
        playStartNs: Long,
    ) {
        val h = handle
        if (h == 0L || dead) return
        guarded("placement") {
            armedHint = NativeLuminousBridge.nativePublishPlacement(
                h, haveTimestamp, tsFrame, tsTimeNs, haveFallback, fallbackFrame, playing, nowNs,
                cursorFrames, playStartNs,
            )
        }
    }

    /** Release the ring. Idempotent. [sameTrack]: it is reopened over the same AudioTrack, so the cursor counts on. */
    fun close(sameTrack: Boolean = false) {
        if (!sameTrack) cursorFrames = 0L
        val h = handle
        handle = 0L
        if (h == 0L || dead) return
        guarded("close") { NativeLuminousBridge.nativeProducerClose(h) }
    }

    /**
     * Run a native call; on any fault kill the tap for good. Before the handle is zeroed the producer is closed
     * in its OWN catch, so the owner token and the registry entry are released. A [VirtualMachineError] is not
     * swallowed.
     */
    @Suppress("TooGenericExceptionCaught")
    private inline fun <T> guarded(what: String, block: () -> T): T? = try {
        block()
    } catch (e: VirtualMachineError) {
        throw e
    } catch (t: Throwable) {
        // UnsatisfiedLinkError, a failed class initialiser: the display tap is optional, playback is not.
        dead = true
        val h = handle
        handle = 0L
        if (h != 0L && what != "close") {
            try {
                NativeLuminousBridge.nativeProducerClose(h)
            } catch (e: VirtualMachineError) {
                throw e
            } catch (_: Throwable) {
                // The library never loaded: there is nothing to release.
            }
        }
        Log.w(TAG, "Luminous tap disabled ($what failed)", t)
        null
    }

    private companion object {
        const val TAG = "HereticalLuminousTap"
        /** While disarmed, a write crosses into native at most this often (~one chunk) to notice a re-arm. */
        const val DISARMED_PROBE_NS = 50_000_000L
    }
}
