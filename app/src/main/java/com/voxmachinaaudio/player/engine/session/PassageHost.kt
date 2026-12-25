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

import android.util.Log
import com.voxmachinaaudio.player.audio.PcmUnpacker
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.diagnostics.CrossfadeStretch
import com.voxmachinaaudio.player.common.PassageAdmission
import com.voxmachinaaudio.player.common.PassageBeats
import com.voxmachinaaudio.player.common.PassageHold
import com.voxmachinaaudio.player.common.PassageLaw
import com.voxmachinaaudio.player.common.PassageSourceKind
import com.voxmachinaaudio.player.common.PassageState
import com.voxmachinaaudio.player.common.PassageStretchPlan
import com.voxmachinaaudio.player.common.TempoSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * The Passage's host: the natural fade's hold at the packer's input, as a
 * state machine owned by the pacing thread alone (`tc.Th4`, `arch.DSP.1(b)`). **No lock, no read-modify-write
 * atomic and no allocation per chunk**: every member is read and written on the pacing thread, and the
 * bridge's placement runs on it too (inside the committing read). The ring is allocated at engagement
 * (reused when large enough); the scratch array once, with the host.
 *
 * The held tail itself (the ring, its FIFO, the mix, the release and the stretch plan) is a [PassageHold], which this
 * host owns: from engagement A's post-chain frames are held at the packer's input, and `placeBoundary` arms the mix once
 * B commits. The host adds what is this transport's own: the engagement's stored-depth tests, the release backstop, the
 * arm's validation and the whole skip fade.
 *
 * The host never touches the sink, the queue or the gain path. It moves float frames and, for the skip fade,
 * holds a byte segment of A's withdrawn wire bytes and hands out raw prefix bytes from it. The one thing it calls out to is the skip's level
 * callback ([loadSkip]), a closure the bridge builds; the host reads only the law it returns.
 *
 * **The skip fade is the host's second filler.** The same `MIX` state, with A's side read from a byte
 * segment the T14 cut withdrew from the transport ring (unpacked per chunk by [PcmUnpacker]) instead of the
 * float ring: [loadSkip] enters `MIX` directly, the segment's first frames may go out raw as an A-alone prefix
 * ([takePrefix], while B is starved), and [mixIn] reads A from the segment for the next [mixSpan] frames. The
 * segment is allocated once per session by a background task OFF the pacing thread ([allocateSkipSegment]) and
 * adopted here ([adoptSkipSegment]); never at the cut, never mid-play.
 *
 * **A matched skip** ([planSkip]) is planned at the cut: the segment's first frames go out raw as a counted wait, less
 * than one outgoing beat, before B is read ([skipWaitPending]), and the mix then pulls its A side from the frames after
 * them through the stretcher. A wait not served exactly, a changed or changing chain or a late B drops the plan, and
 * the unmatched skip goes on.
 *
 * @param channels the session's channel count.
 * @param framesPerChunk the session's chunk size in frames (the most any one [process] call carries).
 * @param outputRateHz the session's output rate, the frame domain of every figure here.
 */
internal class PassageHost(
    private val channels: Int,
    private val framesPerChunk: Int,
    private val outputRateHz: Int,
) {
    companion object {
        private const val TAG = "PassageHost"

        /**
         * G: the late-B release guard, 500 ms of ring depth. Engagement needs a ring of at least G + the prewarm
         * threshold; the Held-branch backstop releases the held tail unmixed when the ring falls to G.
         */
        const val RELEASE_GUARD_MS = 500L

        /** The fade is forfeited below this length ([PassageHold.FLOOR_MS]). */
        const val FLOOR_MS = PassageHold.FLOOR_MS

        /** The host engages once A's declared remaining source is at most Lf (or a longer stretch plan's h) + this margin. */
        const val ENGAGE_MARGIN_MS = 1_000L

        /** The stretch plan's slack off the remaining bound ([PassageHold.PLAN_END_SLACK_MS]). */
        const val PLAN_END_SLACK_MS = PassageHold.PLAN_END_SLACK_MS

        /** The hold's memory cap ([PassageHold.HOLD_CAP_BYTES]). */
        const val HOLD_CAP_BYTES = PassageHold.HOLD_CAP_BYTES

        /**
         * The skip fade's guard G: 200 ms of the outgoing ring kept ahead of the cut, under A's factor. PROVISIONAL:
         * a figure pending the G8 measurement (the worst first chunk after the cut). Also the fill gate of the
         * A-alone prefix for a late B: A's raw bytes are appended only while the ring holds at most this (a matched
         * skip's wait is appended whatever the ring holds).
         */
        const val SKIP_GUARD_MS = 200L

        /**
         * The skip fade's prefix budget M: 1 s of A's bytes beyond the mix, the most the A-alone prefix may cover
         * while B starts. PROVISIONAL: a figure pending the G8 measurement. The withdrawal asks
         * for the mix span + M.
         */
        const val SKIP_PREFIX_BUDGET_MS = 1_000L

        /** The skip segment's admission ceiling: 32 MiB of packed bytes; a format whose (S + M) does not fit takes S = 0. */
        const val SKIP_SEGMENT_CAP_BYTES = 32L * 1024L * 1024L

        /**
         * The arm's validation, pure (called by `QueueEventBridge`'s `placeBoundary` wrapper with live facts). It
         * re-checks only the NON-slider facts (arch.DSP.1(b): a held tail keeps its length): the session's own
         * classified policy is Wide, the payload is float, the transport is RESERVOIR; the committed entry is the
         * armed next entry; B declares at least twice the mix's span;
         * and B's probed source is inside [PassageAdmission] at the live output rate.
         */
        fun armValid(
            policyClassifiedUnder: com.voxmachinaaudio.player.common.FidelityPolicy?,
            floatPayloadDomain: Boolean,
            reservoirTransportLive: Boolean,
            outputRateHz: Int,
            committedEntryId: Long?,
            armedNextEntryId: Long?,
            declaredFramesB: Long,
            heldFrames: Int,
            sourceKindB: PassageSourceKind,
            sourceRateHzB: Int,
            spanFrames: Int = heldFrames,
        ): Boolean =
            policyClassifiedUnder == com.voxmachinaaudio.player.common.FidelityPolicy.WIDE &&
                floatPayloadDomain && reservoirTransportLive &&
                committedEntryId != null && committedEntryId == armedNextEntryId &&
                declaredFramesB >= 2L * spanFrames &&
                PassageAdmission.admits(sourceKindB, sourceRateHzB, outputRateHz)
    }

    private val hold = PassageHold(channels, framesPerChunk, outputRateHz)

    /** The current state. Written on the pacing thread only; read by the bridge's placement on that same thread. */
    val state: PassageState get() = hold.state

    /** The frames held ([PassageHold.heldFrames]). */
    val heldFrames: Int get() = hold.heldFrames

    /** The queue entry id of the next track this hold was armed for at engagement; null while IDLE. */
    var armedNextEntryId: Long? = null
        private set

    /** Lf: the hold length fixed at engagement, in frames. */
    val lfArmed: Int get() = hold.lfArmed

    // The next-entry id of a pair not to be engaged again: latched when the fade is forfeited (the floor, a release, an
    // empty arm) and when a mix completes (the published config still names that next entry until the audible boundary
    // republishes it). Cleared when a Passage arms, by [dispose], and by [wantsEngagement] once the config no longer
    // names that entry while IDLE, so it never outlives its pair: a repeat-all queue returning to the same entry, or L
    // toggled to 0 and back, engages afresh, while a stale config naming the same next entry still cannot re-engage.
    private var lastEngagedEntryId: Long? = null

    /** The crossfade's heard law ([PassageHold.law]); the skip's load resets it to unity and its level callback sets it. */
    val law: PassageLaw get() = hold.law

    // The next entry whose plan could not be allocated.
    private var planRefusedEntryId: Long? = null

    /** The live DSP chain's delay in output frames, written by the assembler each chunk (pacing thread). */
    var chainDelayFrames: Int
        get() = hold.chainDelayFrames
        set(value) { hold.chainDelayFrames = value }

    /**
     * True while a DSP stage is changing, written with [chainDelayFrames], and until the first write, so that no plan
     * latches an unread delay. No plan engages or survives the arm meanwhile; the unmatched crossfade does not read it.
     */
    var chainBusy: Boolean
        get() = hold.chainBusy
        set(value) { hold.chainBusy = value }

    /**
     * Frames the chain has produced since [chainDelayFrames] last changed or [chainBusy] was last true. A skip's cut
     * discards buffered frames; only those this count covers are known to carry the current delay. The chain's reset at a
     * cut or a seek keeps the delay, so neither resets the count. Pacing thread only.
     */
    var chainSteadyFrames: Long = 0L

    /** The chain's figures for one chunk of [frames] frames, from the assembler. */
    fun noteChain(delayFrames: Int, busy: Boolean, frames: Int) {
        chainSteadyFrames = if (busy || delayFrames != chainDelayFrames) 0L else chainSteadyFrames + frames
        chainDelayFrames = delayFrames
        chainBusy = busy
    }

    /** The held frames the current mix consumes: h under a plan, the span without one. Read after [armMix]. */
    val mixSourceFrames: Int get() = hold.mixSourceFrames

    /** The latched plan's figures for the diagnostics, null with none. Allocates: read once, at the placement. */
    val plannedStretch: CrossfadeStretch? get() = if (hold.plan.active) CrossfadeStretch(hold.plan.stretch, hold.plan.heldFrames) else null

    /** The mix's length were it armed now: the plan's span, else the held frames. */
    val spanForArm: Int get() = hold.spanForArm

    /** Whether the hold about to be mixed is still the one planned; true with no plan. */
    fun planHolds(): Boolean = hold.planHolds()

    /** At the arm (HOLD): a latched plan that no longer holds is cleared ([PassageHold.dropStalePlan]). */
    fun dropStalePlan() = hold.dropStalePlan(armedNextEntryId)

    /** The assembler is about to feed the chain's end-of-stream ring-out: held, it would move A's beats against the plan. */
    fun noteRingOut() = hold.noteRingOut()

    // SKIP: the withdrawn segment of A's packed bytes, a direct buffer the native withdrawal fills. It is
    // allocated once ([ensureSkipSegment]) and reused; the rest is per skip, reset by [dispose].
    private var skipSegment: ByteBuffer? = null
    private var skipSpec: StreamSpec? = null
    private var skipBytesPerFrame = 0
    private var skipPrefixBuf = ByteArray(0)
    // Frames of the segment that went out raw. The mix reads on from there; under a matched skip's plan, from the wait.
    private var segPos = 0
    private var prefixBudget = 0 // frames the raw prefix may cover (whole chunks), fixed at the load
    private val skipLoaded: Boolean get() = hold.loadedOutside // pacing thread only; the session publishes the cross-thread view
    private val skipSource = TempoSource { fromFrame, frames, into ->
        val start = (if (hold.plan.active) hold.plan.waitFrames else segPos) + fromFrame
        PcmUnpacker.unpackInto(skipSegment!!, start * skipBytesPerFrame, frames, skipSpec!!, into)
    }
    private val skipMixStart: () -> Unit = { startSkipMix() }
    // The skip's level callback held by [loadSkip]: taken and nulled by [mixIn] at the mix's first chunk, dropped by [dispose].
    private var mixLevelCallback: ((spanFrames: Int) -> PassageLaw)? = null
    // A matched skip's publication, held by [planSkip] until the mix starts with the plan.
    private var skipMatched: ((CrossfadeStretch) -> Unit)? = null

    /** The mix span in frames (the natural fade's span, the skip's Sf); fixed at the arm or the load. */
    val mixSpanFrames: Int get() = hold.mixSpanFrames

    /** The segment's capacity in bytes (what the withdrawal may copy out), 0 when there is none. */
    val skipSegmentCapacityBytes: Int get() = skipSegment?.capacity() ?: 0

    /** The segment's direct buffer, filled by the native withdrawal; null when the skip fade is not admitted here. */
    val skipSegmentBuffer: ByteBuffer? get() = skipSegment

    /** True when a skip fade may be taken now: the host is IDLE (no hold, no mix) and the segment exists. The tap reads it. */
    val skipReady: Boolean get() = state == PassageState.IDLE && skipSegment != null

    /** True from [loadSkip] until the skip's mix completes or the host is disposed: the gain route's "a skip-loaded host is active". */
    val skipActive: Boolean get() = skipLoaded

    /** True while the raw A-alone prefix may take another chunk: loaded, B not yet mixed, and the budget not spent. */
    val skipPrefixPending: Boolean get() = skipLoaded && hold.mixIndex == 0 && segPos + framesPerChunk <= prefixBudget

    /** True while a matched skip's wait has chunks left: they go out whatever the ring holds. */
    val skipWaitPending: Boolean get() = skipLoaded && hold.plan.active && hold.mixIndex == 0 && segPos < hold.plan.waitFrames

    /** True while a release is owed: held frames to serve, or a deferred placement not yet run. Gates Phase 1's exit. */
    val owesRelease: Boolean get() = state == PassageState.RELEASE && (heldFrames > 0 || hold.bodyWaiting)

    /** The frames the pacing snapshot subtracts from the target: Lf from engagement until the placement, else 0. */
    fun snapshotTargetTerm(): Long = if (state == PassageState.HOLD) lfArmed.toLong() else 0L

    /** True while the host holds A's tail with no placement yet (the only state a late-B release or a validation can act on). */
    val holding: Boolean get() = state == PassageState.HOLD && heldFrames > 0

    /**
     * Whether the engagement test should read the ring's depth now: IDLE, an eligible config naming a next entry not
     * already tried, and A's declared remaining source within max(Lf, a stretch plan's h) + 1 s. Arithmetic only (no JNI): the session calls
     * this every chunk once a host exists, ineligible configs included (the latch fold below relies on that), and [engage] only when it answers true.
     *
     * @param remainingDeclaredFrames `currentTargetFrames - framesEmitted`, clamped at 0 by the caller (never negative), read by the session before the chunk's read.
     */
    fun wantsEngagement(config: PassageConfig, remainingDeclaredFrames: Long): Boolean {
        // The latch lives only while the config still names its pair: an intervening ineligible config, L = 0 or a
        // different next entry clears it (level-triggered, as the coordinator's stay-latch reset is).
        if (state == PassageState.IDLE && config.nextEntryId != lastEngagedEntryId) lastEngagedEntryId = null
        if (state == PassageState.IDLE && config.nextEntryId != planRefusedEntryId) planRefusedEntryId = null
        if (state != PassageState.IDLE || !config.naturalEligible) return false
        val id = config.nextEntryId ?: return false
        if (id == lastEngagedEntryId) return false
        val fade = fadeFramesBound(config)
        if (fade < minFrames()) return false
        val margin = ENGAGE_MARGIN_MS * outputRateHz / 1000L
        // A plan longer than the unmatched hold opens the window earlier; a shorter one is decided at today's.
        return remainingDeclaredFrames <= max(fade, plannedHeld(config, fade, Long.MAX_VALUE)) + margin
    }

    /** The plan's h for [config] with [remainingDeclaredFrames] of the outgoing track left, or 0. Allocates nothing. */
    private fun plannedHeld(config: PassageConfig, fade: Long, remainingDeclaredFrames: Long): Long {
        val beats = config.beats ?: return 0L
        if (chainBusy || config.nextEntryId == planRefusedEntryId) return 0L
        val dA = config.outgoingDurationFrames ?: return 0L
        val dB = config.nextDurationFrames ?: return 0L
        val capFrames = holdCapFrames()
        return hold.plannedFrames(
            beats,
            todayFrames = min(min(fade, capFrames), remainingDeclaredFrames),
            maxHeldFrames = min(min(min(dA, dB) / 2, capFrames), remainingDeclaredFrames - PLAN_END_SLACK_MS * outputRateHz / 1000L),
        )
    }

    private fun holdCapFrames(): Long = hold.capFrames

    /**
     * Engage: fix Lf = min(L*R, dA/2, dB/2, the hold's capacity, A's declared remaining), "Shorten the fade".
     *
     * Two refusals. A ring shallower than G + threshold is TRANSIENT (a seek, a slow decode): false, not latched, and
     * [wantsEngagement] answers again next chunk. That test is what stops the fade at G + threshold before the end
     * (2.5 s local, 8.5 s network): HOLD's FIFO fills at decode speed from a ring of at least G + threshold, and the
     * Held-branch backstop releases the tail unmixed at G if the decode is too slow. The remaining cap keeps
     * [snapshotTargetTerm] non-negative. Lf below the 20 ms floor once past the transient test is STRUCTURAL: the fade
     * is forfeited, the host stays IDLE and this next entry is not tried again while the config still names it.
     *
     * With beats in [config] the stretch plan is tried first: it needs a ring of G + threshold + h, its h must fit the
     * same bounds (the remaining one less [PLAN_END_SLACK_MS]), and its ring and stretcher must allocate. Refused, the
     * unmatched test below runs in this same call; before the unmatched fade's own time (a plan longer than Lf opens the
     * window early) the call returns false and a later one runs it. A failed plan allocation latches the plan alone.
     *
     * @param sourceDepthBytes the sink's live source depth, read by the session for this call: each chunk
     *   while the refusal is transient (inside the window only), once otherwise.
     * @param bytesPerFrame the wire's bytes per frame.
     * @param remainingDeclaredFrames `currentTargetFrames - framesEmitted` clamped at 0 by the caller (never negative), the value passed to [wantsEngagement].
     * @return true when the host is now in HOLD.
     */
    fun engage(config: PassageConfig, sourceDepthBytes: Int, bytesPerFrame: Int, remainingDeclaredFrames: Long): Boolean {
        val fade = fadeFramesBound(config)
        if (fade < 0L) return false
        val capFrames = holdCapFrames()
        val guardFrames = RELEASE_GUARD_MS * outputRateHz / 1000L
        val thresholdFrames = config.prewarmThresholdMs * outputRateHz / 1000L
        val depthFrames = sourceDepthBytes.toLong() / max(1, bytesPerFrame)
        // Transient: a ring too shallow to hold G + threshold at all is not a verdict on the pair; retry next chunk.
        if (depthFrames < guardFrames + thresholdFrames) return false
        val held = plannedHeld(config, fade, remainingDeclaredFrames)
        if (held > 0L && depthFrames >= guardFrames + thresholdFrames + held && allocatePlan(config)) {
            hold.engagePlanned(held, config.beats!!, chainDelayFrames)
            armedNextEntryId = config.nextEntryId
            Log.i(TAG, "beat plan latched: entry=${config.nextEntryId} h=${hold.plan.heldFrames} span=${hold.plan.spanFrames} " +
                "s=${hold.plan.stretch} D=${hold.plan.chainDelayFrames} remaining=$remainingDeclaredFrames depth=$depthFrames")
            return true
        }
        // With beats the window may have opened for a longer plan: the unmatched hold still starts at its own time.
        if (config.beats != null && remainingDeclaredFrames > fade + ENGAGE_MARGIN_MS * outputRateHz / 1000L) return false
        val lf = min(min(fade, capFrames), remainingDeclaredFrames)
        // Below the floor the fade is forfeited; below one chunk it is too (fifo's n <= Lf precondition, structural).
        if (lf < minFrames()) {
            config.beats?.let { logRefusal(config.nextEntryId, it, held, depthFrames) }
            lastEngagedEntryId = config.nextEntryId
            return false
        }
        // Allocated on the pacing thread. An OOM declines the engagement for this pair, as the floor does: the host stays
        // IDLE, the ring keeps its size (empty, if a plan's refused allocation dropped it), and the drain swap is today's.
        if (!hold.engage(lf.toInt())) {
            lastEngagedEntryId = config.nextEntryId
            return false
        }
        config.beats?.let { logRefusal(config.nextEntryId, it, held, depthFrames) }
        armedNextEntryId = config.nextEntryId
        return true
    }

    // Called only where a refusal is final: the unmatched hold is taken, or the fade is forfeited.
    private fun logRefusal(entryId: Long?, beats: PassageBeats, held: Long, depthFrames: Long) {
        val reason = when {
            chainBusy -> "a DSP stage is changing"
            entryId == planRefusedEntryId -> "allocation failed"
            !PassageAdmission.admitsStretch(beats.outgoing.periodSec, beats.incoming.periodSec, outputRateHz) ->
                "tempo or output rate outside the limit"
            held > 0L -> "ring too shallow for h=$held (depth=$depthFrames)"
            else -> "no held length fits"
        }
        Log.i(TAG, "beat plan refused: entry=$entryId $reason")
    }

    // The longest h this slider length can plan, within the hold's capacity: a ring of this size does not grow with each
    // pair's h.
    private fun longestPlanFrames(config: PassageConfig): Long = PassageHold.longestPlanFrames(
        config.transitionSeconds.toLong() * config.outputRateHz, channels, framesPerChunk,
    )

    // The ring and, once a session, the stretcher. An OOM refuses the plan alone for this next entry.
    private fun allocatePlan(config: PassageConfig): Boolean {
        if (hold.allocatePlan(longestPlanFrames(config))) return true
        planRefusedEntryId = config.nextEntryId
        return false
    }

    /** min(L*R, dA/2, dB/2) in frames, or -1 when a duration is unknown (a primitive: no boxing per chunk). */
    private fun fadeFramesBound(config: PassageConfig): Long {
        val dA = config.outgoingDurationFrames ?: return -1L
        val dB = config.nextDurationFrames ?: return -1L
        return min(config.transitionSeconds.toLong() * config.outputRateHz, min(dA / 2, dB / 2))
    }

    private fun minFrames(): Long = hold.minFrames

    /** One chunk of post-chain frames ([PassageHold.process]). */
    fun process(buf: FloatArray, frames: Int): Int {
        val mixing = state == PassageState.MIX
        val out = hold.process(buf, frames)
        if (mixing) latchIfMixed()
        return out
    }

    // A completed mix is not engaged again for the same next entry.
    private fun latchIfMixed() {
        if (state == PassageState.IDLE) lastEngagedEntryId = armedNextEntryId
    }

    /**
     * Arm MIX at the placement (HOLD only, [PassageHold.armMix]). Returns the mix's span, 0 when nothing was held.
     */
    fun armMix(levelA: Float, levelB: Float): Int {
        val span = hold.armMix(levelA, levelB, armedNextEntryId)
        lastEngagedEntryId = if (span == 0) armedNextEntryId else null
        return span
    }

    /**
     * The sink moved the wire factor's change to the crossfade's end ([PassageHold.holdWireThroughFade]). The placement
     * runs it on the pacing thread, right after [armMix].
     */
    fun holdWireThroughFade() = hold.holdWireThroughFade()

    /**
     * Plan the beat match of the skip just loaded (MIX, nothing served yet): the withdrawn frames play on alone until
     * the beats coincide, and the mix then pulls them through the stretcher. A refusal leaves the unmatched skip.
     * [chainDelayFrames] and [chainBusy] are read here as the last chunk before the cut wrote them, and the delay must
     * have held over all the frames the cut discarded ([chainSteadyFrames]).
     *
     * @param cutFrames the cut in the session's frame count.
     * @param discardedFrames the buffered frames the cut discarded.
     * @param positionFrames the cut in frames from the outgoing track's start.
     * @param positionExact false when a seek has put the position in doubt and the source does not seek exactly.
     * @param mixEndFrames where the last mix marked before this skip ends, in the session's frame count; -1 with none.
     *   A cut before it still hears the earlier mix.
     */
    fun planSkip(
        match: SkipMatch,
        cutFrames: Long,
        discardedFrames: Long,
        positionFrames: Long,
        positionExact: Boolean,
        withdrawnBytes: Int,
        mixEndFrames: Long,
    ) {
        check(skipLoaded && hold.mixIndex == 0 && segPos == 0) { "planSkip outside a fresh skip load: $state" }
        val withdrawn = (withdrawnBytes / skipBytesPerFrame).toLong()
        val delay = chainDelayFrames
        val timeSec = (positionFrames - delay).toDouble() / outputRateHz
        val beats = PassageBeats(PassageStretchPlan.beatAt(match.outgoing, timeSec), match.incoming)
        var wait = -1L
        val reason = when {
            cutFrames < mixEndFrames -> "an earlier mix is still sounding at the cut"
            !positionExact -> "the position after a seek is not exact"
            chainBusy -> "a DSP stage is changing"
            chainSteadyFrames < discardedFrames -> "the chain's delay changed within the buffered audio"
            !PassageAdmission.admitsStretch(beats.outgoing.periodSec, beats.incoming.periodSec, outputRateHz) ->
                "no beat at the cut, or tempo or output rate outside the limit"
            else -> {
                wait = PassageStretchPlan.skipWait(beats, outputRateHz, delay, positionFrames, mixSpanFrames.toLong(), withdrawn, framesPerChunk)
                when {
                    wait < 0L -> "the wait and the mix do not fit the withdrawn frames"
                    !hold.stretcherReady() -> "allocation failed"
                    else -> null
                }
            }
        }
        if (reason != null) {
            Log.i(TAG, "skip beat plan refused: P=$positionFrames cut=$cutFrames withdrawn=$withdrawn $reason")
            return
        }
        val plan = hold.plan
        plan.latchSkip(mixSpanFrames.toLong(), beats, outputRateHz, delay, positionFrames, wait)
        skipMatched = match.onMatched
        Log.i(TAG, "skip beat plan latched: P=$positionFrames cut=$cutFrames w=$wait h=${plan.heldFrames} " +
            "span=${plan.spanFrames} s=${plan.stretch} D=$delay withdrawn=$withdrawn")
    }

    // At the skip mix's first chunk: the level callback is taken and nulled, then a matched plan is checked.
    private fun startSkipMix() {
        val cb = mixLevelCallback
        mixLevelCallback = null
        if (cb != null) hold.law = cb(mixSpanFrames)
        if (hold.plan.active) startSkipStretch()
    }

    // The one check: exactly the wait went out alone and the chain is as planned.
    private fun startSkipStretch() {
        val plan = hold.plan
        if (segPos != plan.waitFrames || chainDelayFrames != plan.chainDelayFrames || chainBusy) {
            // More than the wait served: the incoming track was late, and the prefix went on past the wait.
            val late = if (segPos > plan.waitFrames) " (served past w: the incoming track was late)" else ""
            dropSkipPlan("served=$segPos w=${plan.waitFrames}$late D=$chainDelayFrames plannedD=${plan.chainDelayFrames} busy=$chainBusy")
            return
        }
        hold.beginStretch()
        skipMatched?.invoke(CrossfadeStretch(plan.stretch, plan.heldFrames))
        skipMatched = null
    }

    // The unmatched skip goes on from here: its mix reads the segment from the frames served.
    private fun dropSkipPlan(why: String) {
        Log.i(TAG, "skip beat plan dropped: $why")
        hold.plan.clear()
        skipMatched = null
    }

    /**
     * Adopt the skip segment the session's one-shot background task allocated ([allocateSkipSegment]); pacing thread,
     * IDLE only, once. Nothing is allocated here. A segment built for another spec (the cache is keyed on the WHOLE
     * [StreamSpec]) is refused; until one is adopted [skipReady] is false and the skip takes S = 0.
     */
    fun adoptSkipSegment(segment: SkipSegment, spec: StreamSpec) {
        if (state != PassageState.IDLE || skipSegment != null || segment.spec != spec) return
        skipPrefixBuf = segment.prefixBuf
        skipSpec = segment.spec
        skipBytesPerFrame = segment.bytesPerFrame
        skipSegment = segment.buffer
    }

    /** The fade floor in frames: the 20 ms floor and never less than one chunk. The tap's Sf and the withdrawal share it. */
    val skipFloorFrames: Long get() = minFrames()

    /**
     * Load the skip fade after the withdrawal ([withdrawnBytes] now lie in [skipSegmentBuffer] from byte 0) and enter
     * MIX directly: the span is min([sfFrames], the withdrawn frames); the raw prefix may cover the whole chunks of the
     * rest. Returns the span, or 0 when it falls below the fade floor (nothing is loaded, the segment is discarded). The native
     * withdrawal enforces the same floor ([skipFloorFrames]) under its locks, so a positive withdrawal always loads; a caller that
     * still sees 0 must open the gain route itself and settle the hold's queue entry and native entry, never leaving a hold stranded.
     *
     * The law starts at unity: with no [onMix] (the flush fallback, a sink that carries no normalization) A is attenuated by nothing
     * (cA = cB = 1) and the mixed bytes play under the target's factor, staged at the cut. A loaded skip with [onMix], the bridge's level
     * callback, holds it: [mixIn] takes and nulls it at the mix's first chunk, before mixing, and calls it with the span; its return
     * becomes [law], the heard law with A's and B's per-frame scales (levels are floats; the host never sees the sink). Nothing is
     * held for a load that returns 0 or when [onMix] is null.
     */
    fun loadSkip(withdrawnBytes: Int, sfFrames: Long, onMix: ((spanFrames: Int) -> PassageLaw)? = null): Int {
        if (state != PassageState.IDLE || skipSegment == null || skipBytesPerFrame <= 0) return 0
        val withdrawn = withdrawnBytes / skipBytesPerFrame
        val span = min(sfFrames, withdrawn.toLong()).toInt()
        if (span.toLong() < minFrames()) return 0
        segPos = 0
        prefixBudget = (withdrawn - span) / framesPerChunk * framesPerChunk
        mixLevelCallback = onMix
        hold.load(span, skipSource, skipMixStart)
        return span
    }

    /**
     * The next A-alone prefix chunk: exactly one chunk of the segment's next PACKED bytes, raw (no unpack, no chain, no
     * second dither), in a host-owned buffer valid until the next call; null when no prefix is pending. The caller appends it
     * to the ring, advances the frame count and the target by [framesPerChunk], and credits nothing.
     */
    fun takePrefix(): ByteArray? {
        val seg = skipSegment
        if (seg == null || !skipPrefixPending) return null
        val bytes = framesPerChunk * skipBytesPerFrame
        seg.position(segPos * skipBytesPerFrame)
        seg.get(skipPrefixBuf, 0, bytes)
        segPos += framesPerChunk
        return skipPrefixBuf
    }

    /** The source has ended inside the span: the remainder fades out alone ([PassageHold.drainTail]). */
    fun drainTail(buf: FloatArray, maxFrames: Int): Int {
        val mixing = state == PassageState.MIX
        val out = hold.drainTail(buf, maxFrames)
        if (mixing) latchIfMixed()
        return out
    }

    /** Release the held tail unmixed ([PassageHold.release]): a late B, a failed validation. */
    fun release(body: (() -> Unit)?) {
        if (state == PassageState.HOLD) lastEngagedEntryId = armedNextEntryId
        hold.release(body)
    }

    /** Serve the released tail ([PassageHold.serveRelease]). */
    fun serveRelease(buf: FloatArray, maxFrames: Int): Int = hold.serveRelease(buf, maxFrames)

    /**
     * Run the deferred placement body now, once, if one is waiting (RELEASE only; null otherwise). Besides
     * [serveRelease] and the release itself, the seek gates call it just before [dispose], so a body the seek would
     * drop is run, not lost: the bridge's ledger count (raised at the commit) is then pushed, exactly as a body run
     * normally leaves it, except for the offset: the session flags the seek gate's run
     * ([PacedStreamingSession.deferredRunsAtSeek]) and the body then records the unchanged current track offset as the
     * transition's, not the pre-seek cursor (the seek's target is that offset plus p). The host itself passes the body
     * nothing and changes nothing by it. The body's own epoch check still voids it when a cancel got there first.
     */
    fun runDeferred() = hold.runDeferred()

    /**
     * True when the ring's depth has fallen to a guard: the natural fade's G ([RELEASE_GUARD_MS]) says B is late and the
     * held tail is released (no swap pending). The skip passes its own guard ([SKIP_GUARD_MS]) and reads the ring's fill:
     * at or below it the A-alone prefix may take another chunk.
     */
    fun releaseDue(sourceDepthBytes: Int, bytesPerFrame: Int, guardMs: Long = RELEASE_GUARD_MS): Boolean =
        sourceDepthBytes.toLong() <= guardMs * outputRateHz / 1000L * bytesPerFrame

    /**
     * Drop everything held, and a still-waiting deferred placement with it (a T14, a stop: the event discards the
     * content the frames belong to, and the body's own epoch check would void it anyway). The seek gates do NOT reach
     * this with a body waiting: they run it first ([runDeferred], via the session's `disposePassageAtSeek`). The ring is kept.
     */
    fun dispose() {
        hold.dispose()
        armedNextEntryId = null
        lastEngagedEntryId = null
        planRefusedEntryId = null
        mixLevelCallback = null
        skipMatched = null
        segPos = 0
        prefixBudget = 0
    }
}

/**
 * The skip fade's segment, allocated once per session OFF the pacing thread: the
 * direct buffer the native withdrawal fills, the raw-prefix chunk buffer, and the spec they were built for. Immutable;
 * every field exists or the segment does not.
 */
internal class SkipSegment(
    val buffer: java.nio.ByteBuffer,
    val prefixBuf: ByteArray,
    val spec: StreamSpec,
    val bytesPerFrame: Int,
)

/**
 * Allocate the skip segment for [spec]: (MAX_SKIP_SECONDS + M) * R * c * bytes-per-sample, so no slider value needs a
 * reallocation. Returns null over [PassageHost.SKIP_SEGMENT_CAP_BYTES] or when the allocator refuses (the skip then
 * takes S = 0 for the session). Both allocations succeed before the object exists. Run it on a background thread.
 */
internal fun allocateSkipSegment(spec: StreamSpec, framesPerChunk: Int): SkipSegment? {
    val bpf = spec.channelCount * spec.subslotSize
    val bytes = (PassageConfig.MAX_SKIP_SECONDS * 1000L + PassageHost.SKIP_PREFIX_BUDGET_MS) * spec.sampleRateHz / 1000L * bpf
    if (bytes > PassageHost.SKIP_SEGMENT_CAP_BYTES) return null
    return try {
        val buffer = ByteBuffer.allocateDirect(bytes.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        val prefix = ByteArray(framesPerChunk * bpf)
        SkipSegment(buffer, prefix, spec, bpf)
    } catch (_: OutOfMemoryError) {
        null
    }
}
