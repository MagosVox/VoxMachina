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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.common.BeatGrid
import com.voxmachinaaudio.player.common.PassageBeats
import com.voxmachinaaudio.player.common.PassageLaw
import com.voxmachinaaudio.player.common.PassageMix
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Both sides' beats from four figures: the outgoing period and beat back from its end, the incoming period and first beat. */
internal fun beatsOf(aPeriodSec: Double, aBeatBackSec: Double, bPeriodSec: Double, bBeatSec: Double) =
    PassageBeats(BeatGrid(aPeriodSec, aBeatBackSec), BeatGrid(bPeriodSec, bBeatSec))

/**
 * Test-side seam for the Passage tests (Rite of the Woven Passage, G1b-i). Everything the Passage unit tests
 * need from [PassageMix] and [PassageHost] goes through this one object: the production-independent oracles
 * (hand-figured from the ratified formula, never read back from the code under test), and a [HostRig] that
 * drives the REAL host the way [FloatPayloadAssembler] does (a chunk-sized in-place buffer, `process`,
 * `serveRelease`, `drainTail`).
 */
internal object PassageSeam {

    // ---- Production-independent oracles ----

    /** wA = cos(theta) / (cos(theta) + sin(theta)), theta = (pi/2) * (i / span). */
    fun wA(i: Int, span: Int): Double {
        val theta = (PI / 2.0) * (i.toDouble() / span.toDouble())
        return cos(theta) / (cos(theta) + sin(theta))
    }

    /** wB = sin(theta) / (cos(theta) + sin(theta)). */
    fun wB(i: Int, span: Int): Double {
        val theta = (PI / 2.0) * (i.toDouble() / span.toDouble())
        return sin(theta) / (cos(theta) + sin(theta))
    }

    /** The oracle sample: out = cA * wA * A + wB * B. */
    fun oracle(a: Float, b: Float, i: Int, span: Int, cA: Float): Double =
        cA * wA(i, span) * a + wB(i, span) * b

    // ---- PassageMix ----

    /** Mixes [frames] frames of [a] and [b] (frame 0 of each at index 0) into a fresh array; frame f is span index [startIndex] + f. */
    fun mix(a: FloatArray, b: FloatArray, channels: Int, frames: Int, startIndex: Int, span: Int, law: PassageLaw): FloatArray {
        val out = FloatArray(frames * channels)
        PassageMix.mix(a, 0, b, 0, out, 0, frames, channels, startIndex, span, law)
        return out
    }

    // ---- PassageHost ----

    /** The host's states as the tests see them. */
    enum class St { IDLE, HOLD, MIX, RELEASE }

    const val RIG_CHUNK = 256

    /** A PassageConfig that makes engage() compute exactly [lf] frames (fade = min(L*R, dA/2, dB/2) = lf). */
    fun configFor(lf: Long, rateHz: Int, seconds: Int = 12, nextId: Long = 7L, prewarmMs: Long = 2_000L) = PassageConfig(
        transitionSeconds = seconds, skipSeconds = 0, nextEntryId = nextId,
        nextDurationFrames = 2 * lf, outgoingDurationFrames = 2 * lf, outputRateHz = rateHz,
        naturalEligible = true, skipEligible = false, prewarmThresholdMs = prewarmMs,
    )

    /** A depth (bytes) generous enough that the transient test (depth >= G + threshold) always passes. */
    const val AMPLE_DEPTH_BYTES = 200_000_000

    /** A remaining-declared-frames generous enough that the remaining cap never binds. */
    const val AMPLE_REMAINING_FRAMES = 1_000_000_000L

    /** Drives one real [PassageHost] on one thread, the way the assembler does. */
    class HostRig(val channels: Int, val rateHz: Int) {
        val host = PassageHost(channels, RIG_CHUNK, rateHz).also { it.chainBusy = false }
        private val buf = FloatArray(RIG_CHUNK * channels)
        private var bodyPending = false

        val state: St get() = St.valueOf(host.state.name)
        val held: Int get() = host.heldFrames
        val deferredPending: Boolean get() = bodyPending

        /** The config [engage] uses (fade = [lf]); the same pair the host latches. */
        fun config(lf: Int): PassageConfig = configFor(lf.toLong(), rateHz)

        /** Engage with exactly [lf] frames, A declaring [remainingFrames] still to come (default 2 * lf; false: refused, host stays IDLE). */
        fun engage(lf: Int, remainingFrames: Long = 2L * lf): Boolean =
            host.engage(config(lf), AMPLE_DEPTH_BYTES, 8, remainingDeclaredFrames = remainingFrames)

        /** One read's post-chain frames (any length; fed to the host in chunk-sized pieces). Returns the frames handed to the packer. */
        fun feed(input: FloatArray): FloatArray {
            val out = ArrayList<Float>()
            var at = 0
            val total = input.size / channels
            while (at < total) {
                val n = minOf(RIG_CHUNK, total - at)
                System.arraycopy(input, at * channels, buf, 0, n * channels)
                val packed = host.process(buf, n)
                for (i in 0 until packed * channels) out.add(buf[i])
                at += n
            }
            return out.toFloatArray()
        }

        /** RELEASE: the assembler's next call with no source read. */
        fun serveLead(maxFrames: Int): FloatArray {
            val k = host.serveRelease(buf, minOf(maxFrames, RIG_CHUNK))
            return buf.copyOf(k * channels)
        }

        /** The zero-frame read with the source exhausted: the MIX remainder fading out alone, until nothing is owed. */
        fun serveAtZeroFrameRead(): FloatArray {
            val out = ArrayList<Float>()
            while (true) {
                val k = host.drainTail(buf, RIG_CHUNK)
                if (k == 0) break
                for (i in 0 until k * channels) out.add(buf[i])
            }
            return out.toFloatArray()
        }

        /** Arms MIX with the two levels (Gliding Level G2). `arm(1f)` is equal levels: today's law (cA = cB = 1). */
        fun arm(gA: Float = 1f, gB: Float = 1f): Int = host.armMix(gA, gB)

        fun release(body: () -> Unit) {
            bodyPending = true
            host.release { bodyPending = false; body() }
        }

        fun dispose() {
            host.dispose()
            bodyPending = false
        }
    }

    fun newHost(channels: Int, rateHz: Int): HostRig = HostRig(channels, rateHz)

    /**
     * The Lf the real engage() computes for these inputs (0 when the fade is forfeited). [dA], [dB] in frames;
     * the prewarm threshold is [prewarmMs]; the guard is the host's own 500 ms.
     */
    fun lf(
        transitionSeconds: Int, rateHz: Int, dA: Long, dB: Long, depthFrames: Long, bytesPerFrame: Int = 8,
        prewarmMs: Long = 2_000L, channels: Int = 2, remainingFrames: Long = AMPLE_REMAINING_FRAMES,
    ): Int {
        val host = PassageHost(channels, RIG_CHUNK, rateHz).also { it.chainBusy = false }
        val guardFrames = PassageHost.RELEASE_GUARD_MS * rateHz / 1000L
        val thrFrames = prewarmMs * rateHz / 1000L
        val depthBytes = ((depthFrames + guardFrames + thrFrames) * bytesPerFrame).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val cfg = PassageConfig(
            transitionSeconds, 0, 7L, dB, dA, rateHz, naturalEligible = true, skipEligible = false, prewarmThresholdMs = prewarmMs,
        )
        return if (host.engage(cfg, depthBytes, bytesPerFrame, remainingFrames)) host.lfArmed else 0
    }

    fun attach(assembler: FloatPayloadAssembler, rig: HostRig) {
        assembler.passageHost = rig.host
    }
}
