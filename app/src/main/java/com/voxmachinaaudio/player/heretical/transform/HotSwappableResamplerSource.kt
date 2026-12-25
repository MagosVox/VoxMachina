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

// MIRROR: copied from audio/source/HotSwappableResamplerSource.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: imports heretical.source.{PcmFloatSource, BufferedPcmFloatSource, SwappablePcmSource}
//   and heretical.transform.{NativeResamplingPcmSource, ResamplePlan, ResamplerFilterMode}. The lane has no T14
//   immediate-cut path and no seek-reset (seek is a restart: a new session, a new wrapper), so `reconfigure` takes no
//   keepOutgoingTail. `stagedFor` is the lane's own. The filter-mode toggle is the PRODUCTION path of the warm replay
//   (the engine lane's toggle rides an Apply Now seek). `offerTargetRate` stays (no production caller, declared).
package com.voxmachinaaudio.player.heretical.transform

import com.voxmachinaaudio.player.common.CrossfadeRamp
import com.voxmachinaaudio.player.common.CrossfadeWindow
import com.voxmachinaaudio.player.common.InputRing
import android.util.Log
import com.voxmachinaaudio.player.heretical.native.NativeResamplerBridge
import com.voxmachinaaudio.player.heretical.source.BufferedPcmFloatSource
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.source.SwappablePcmSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil

/**
 * Hot-swappable wrapper that places the Iron Furnace resampler above a [SwappablePcmSource]
 * without taking ownership of it.
 *
 * ## Ownership model
 * [inner] is **not** owned by this class. [close] destroys the active [NativeResamplingPcmSource]
 * (if any) but never calls `inner.close`. The session holds [inner] as `sessionSource` and is
 * responsible for its lifetime.
 *
 * ## Non-owning wrapper
 * [NativeResamplingPcmSource.close] calls both `nativeDestroy` and `upstream.close`.
 * To prevent that call from closing [inner], a [NonOwningWrapper] is interposed as the
 * `upstream` argument. Its `close()` is a deliberate no-op.
 *
 * ## Bypass mode
 * When `inputRateHz == outputRateHz` no [NativeResamplingPcmSource] is allocated; reads
 * pass directly to [inner]. [I-0-2]
 *
 * ## Thread safety
 * [readInterleaved] and [reconfigure] are pacing-thread-only.
 *
 * Two [AtomicReference] fields span thread boundaries:
 * - `activeResamplerRef`: pacing-thread writes; engine/diagnostic-thread reads via [isResamplerActive].
 * - `pendingFilterModeRef`: any-thread writes via [offerFilterMode]; pacing-thread read+clear via
 *   `drainPendingFilterMode` at the top of [readInterleaved].
 *
 * ## The filter-mode toggle: warm replay
 * Mirror of the engine lane's. Every consumed input frame also enters an [InputRing]; a toggle retires the outgoing
 * source WITHOUT its native flush and primes the successor from the ring so its output continues at the index the
 * outgoing one reached ([WarmReplay]); across the linear / minimum-phase boundary both kernels run for a window and
 * are mixed with complementary ramps. No lawful start, or the outgoing source at its end: a declared, logged cold splice.
 */
public class HotSwappableResamplerSource(
    private val inner: PcmFloatSource,
    inputRateHz: Int,
    private val outputRateHz: Int,
    filterMode: ResamplerFilterMode = ResamplerFilterMode.MATHEMATICAL,
    /**
     * Seam for testing: allows injection of a fake resampler so that unit tests do not
     * require the native JNI library.
     */
    internal val resamplerFactory: (upstream: PcmFloatSource, plan: ResamplePlan) -> PcmFloatSource =
        { up, plan -> NativeResamplingPcmSource(up, plan) },
    /**
     * Seam for testing, and the offer-time ceiling probe: the lane's one predicate
     * ([NativeResamplerBridge.ceilingExceeded]), asked as (sourceRate, targetRate, channels, nativeMode). One predicate
     * for every build ([NativeResamplingPcmSource]'s constructor) and for [offerFilterMode].
     */
    internal val resamplerCeilingExceeded: (Int, Int, Int, Int) -> Boolean =
        { s, t, c, m -> NativeResamplerBridge.ceilingExceeded(s, t, c, m) },  // a lazy lambda: a bound reference would load the native library at construction (JVM tests)
    /**
     * Seam for testing, and the replay window: (sourceRate, targetRate, channels, nativeMode) to the mode's tail in
     * source frames ([WarmReplay.warmFrames]), or null when the mode has no description (no native library, a refused
     * or unbuilt mode): the toggle is then a declared cold splice. Cached per (pair, mode, channels).
     */
    internal val replayWindow: (Int, Int, Int, Int) -> Int? = { s, t, c, m -> describedWindow(s, t, c, m) },
    /**
     * Where staged builds run: a named single background thread owned by this wrapper when null (shut down at close; its
     * lifetime is the session's, so a staged kernel never outlives the session that wanted it). Tests inject a direct
     * executor, so a staged build completes at the offer.
     */
    internal val stageExecutor: java.util.concurrent.Executor? = null,
) : PcmFloatSource {

    /**
     * A [PcmFloatSource] that delegates every member to [delegate] except [close], which
     * is a no-op. Interposed between [HotSwappableResamplerSource] and the active resampler
     * so that the resampler's `close()` does not propagate to [inner]. It is also the one tap where every consumed input
     * frame passes: it counts them and records them in [ring].
     */
    private inner class NonOwningWrapper(private val delegate: PcmFloatSource, val ring: InputRing?) : PcmFloatSource {
        /** The source rate this wrapper reports while a staged kernel is built ahead of the inner source reporting it (-1: the inner's). */
        @Volatile var declaredRateHz: Int = -1

        /** Input frames this resampler has consumed on the track's axis (a replayed successor starts at its replay frame). */
        var framesRead: Long = 0L

        /** Next absolute ring frame to serve before [delegate] is read (-1: none); [tee] reads ONLY the ring (crossfade window). */
        var replayCursor: Long = -1L
        var tee: Boolean = false

        private fun ringPending(): Boolean = ring != null && replayCursor >= 0L && replayCursor < ring.end

        /**
         * True while this kernel's ring catch-up is unfinished (a replay or tee cursor still set, or its count short of the ring's end):
         * no lawful replay can be planned from it. The one predicate: [planReplay] and the toggle's deferral both ask it.
         */
        val catchingUp: Boolean get() = ring != null && (replayCursor >= 0L || framesRead != ring.end)

        override val sampleRateHz: Int get() = if (declaredRateHz > 0) declaredRateHz else delegate.sampleRateHz
        override val channelCount: Int get() = delegate.channelCount
        override val sourceBitDepth: Int get() = delegate.sourceBitDepth
        override val isExhausted: Boolean get() = !ringPending() && delegate.isExhausted
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (ring != null && replayCursor >= 0L) {
                if (replayCursor < ring.end) {
                    val at = maxOf(replayCursor, ring.start)
                    framesRead += at - replayCursor  // the skipped gap counts as read, else catchingUp never settles
                    val n = ring.copyTo(at, target, requestedFrames)
                    replayCursor = at + n
                    framesRead += n
                    return n
                }
                if (tee) return 0
                replayCursor = -1L
            }
            val n = delegate.readInterleaved(target, requestedFrames)
            if (n > 0) {
                framesRead += n
                ring?.append(target, n)
            }
            return n
        }
        /** Deliberate no-op: [inner] is owned by the session, not by the active resampler. */
        override fun close() = Unit
    }

    /** Two kernels running across a phase-class toggle: their outputs wait in queues and leave mixed. */
    private class Fade(
        val old: PcmFloatSource,
        val oldWrapper: NonOwningWrapper,
        val new: PcmFloatSource,
        val newWrapper: NonOwningWrapper,
        val lengthFrames: Int,
        var newProduced: Long,
        var debt: Long,
        /** Budgeted catch-up (see the engine lane); lengthFrames 0 then means an exact switch. */
        val budgeted: Boolean,
        channels: Int,
    ) {
        var pos = 0
        val oldQ = FrameQueue(channels)
        val newQ = FrameQueue(channels)
    }

    /** Interleaved frames waiting to be mixed or served; compacts on append. */
    private class FrameQueue(private val channels: Int) {
        var buf = FloatArray(0)
        var head = 0
        var tail = 0
        val frames: Int get() = (tail - head) / channels
        fun append(src: FloatArray, frames: Int) {
            if (frames <= 0) return
            val n = frames * channels
            if (head > 0) { System.arraycopy(buf, head, buf, 0, tail - head); tail -= head; head = 0 }
            if (buf.size < tail + n) buf = buf.copyOf(maxOf(buf.size * 2, tail + n))
            System.arraycopy(src, 0, buf, tail, n)
            tail += n
        }
        fun consume(frames: Int) { head += frames * channels; if (head >= tail) { head = 0; tail = 0 } }
        fun toArray(): FloatArray = buf.copyOfRange(head, tail)
    }

    /**
     * A successor kernel built OFF the pacing thread. A
     * minimum-phase create costs 35 to 130 ms on the host and several times that on a phone: built inline on the pacing
     * thread it would underrun the transport. It is keyed by (source rate, mode, channels) and, for a toggle, by the ring
     * it will share; the pacing read installs it only when finished AND still the right one, else discards it and stages
     * again, the current kernel playing on meanwhile. A staged kernel that is never installed is destroyed.
     */
    private class Staged(
        val src: Int,
        val mode: ResamplerFilterMode,
        val channels: Int,
        /** A toggle shares the running pair's ring; a rate change brings its own. */
        val reusesRing: Boolean,
        val toggleRing: InputRing?,
    ) {
        @Volatile var done = false
        @Volatile var cancelled = false
        var wrapper: NonOwningWrapper? = null
        var ring: InputRing? = null
        var source: PcmFloatSource? = null
        var refusal: ResamplerBuildRefusedException? = null

        @Synchronized fun complete(w: NonOwningWrapper, r: InputRing?, s: PcmFloatSource) {
            if (cancelled) { s.close(); return }
            wrapper = w; ring = r; source = s; done = true
        }
        @Synchronized fun fail(e: ResamplerBuildRefusedException) { refusal = e; done = true }
        @Synchronized fun discard() { cancelled = true; if (done) { source?.close(); source = null } }
        fun matches(src: Int, mode: ResamplerFilterMode, channels: Int, reusesRing: Boolean, ring: InputRing?): Boolean =
            this.src == src && this.mode == mode && this.channels == channels && this.reusesRing == reusesRing &&
                (!reusesRing || toggleRing === ring)
    }

    /**
     * -1 = unconfigured sentinel; no valid sample rate equals -1. Written on the pacing thread only; volatile because
     * [offerFilterMode] (any thread) reads it for the ceiling probe.
     */
    @Volatile private var currentInputRateHz: Int = -1

    /** The input (source) rate in force, or -1 before the first configuration. For diagnostics (a refusal log names it). */
    internal val inputRateHz: Int get() = currentInputRateHz

    /** The mode that RUNS (not the one last offered): written on the pacing thread, readable from any thread. */
    @Volatile private var runningMode: ResamplerFilterMode = filterMode

    /**
     * The filter mode in force: the RUNNING mode. An offer that was refused, or has not yet drained, does not change
     * it; every surface that names "the mode" derives from this, never from the listener's stored preference.
     */
    public val filterMode: ResamplerFilterMode get() = runningMode

    /**
     * The mode the listener asked for (the last offer, even one this pair refused; initially the constructor's). What
     * runs is [filterMode]: they differ only while the current conversion cannot be built under the preference. The
     * wrapper asks the preference first at every rate change, so a mode refused for one pair is back for the next
     * pair that admits it (derived at each conversion, never latched).
     */
    @Volatile private var preferredMode: ResamplerFilterMode = filterMode

    /** The listener's preferred mode (see [preferredMode]); the admission probe asks under it. */
    public val preferredFilterMode: ResamplerFilterMode get() = preferredMode

    // ---- The tail queue (the swap seam; pacing-thread-only; mirror of the engine lane) ----
    // Interleaved output at [outputRateHz] that a retired resampler still owed: its unserved overflow, its native
    // look-ahead drained by the finite flush, and (when the next source is at the output rate) the input it had in
    // flight. Served BEFORE the replacement's own output: nothing consumed from the outgoing track or filter is
    // destroyed unplayed.
    private var tail = FloatArray(0)
    private var tailPos = 0  // sample index of the next unserved sample in [tail]

    // ---- The boundary index (pacing-thread-only) ----
    // The wrapper's own output stream is counted: [emitted] is every frame [readInterleaved] has returned. A drain-swap
    // boundary is an INDEX in that stream, computed exactly at the commit from the resampler's exact totals: the
    // output owed to the outgoing track is ceil(inputConsumed * outputRate / inputRate), counted from the resampler's
    // (re)start. Reads are truncated AT the index, and the registered action runs when [emitted] reaches it.
    private class Boundary(val index: Long, val action: () -> Unit)

    private val boundaries = ArrayDeque<Boundary>()
    private var emitted = 0L
    private var readBase = 0L          // [emitted] at the start of the read in progress
    private var inRead = false
    private var commitBoundaryIndex: Long? = null  // set by [reconfigure] inside a read; taken by [atOutgoingEnd]

    // The active resampler's input counter (its wrapper) and the output frames it has produced on the track's axis
    // (returned, queued or discarded by a replay). Null / 0 in bypass.
    private var activeWrapper: NonOwningWrapper? = null
    private var activeDelivered = 0L

    // ---- The warm replay (pacing-thread-only) ----
    @Volatile private var ring: InputRing? = null
    private var discardDebt = 0L
    // A gapless commit can land INSIDE the discard read ([discardReplayed]): its reconfigure runs re-entrantly and cannot know how many
    // debt frames that very read returned. It queues the flush whole and records the owed drop here; the read's return settles it.
    private var discardReading = false
    /** Where input frames a kernel had to drop are confessed (the session clip ledger); set by the owner, read on the pacing thread. */
    @Volatile internal var droppedInputSink: ((Long) -> Unit)? = null
        set(value) {
            field = value
            // Frames a kernel dropped before any sink existed were held, never lost: they are reported on attach.
            if (value != null) droppedHeld.getAndSet(0L).takeIf { it > 0L }?.let(value)
        }
    private val droppedHeld = java.util.concurrent.atomic.AtomicLong()
    // The mode a BUDGETED same-class catch-up will apply at its switch: until then the outgoing kernel is heard and [runningMode] is still the old one.
    @Volatile private var catchUpMode: ResamplerFilterMode? = null
    private var deferredTailDrop = 0L
    private var fade: Fade? = null
    private var pumpBuf = FloatArray(0)
    private val closeLater = ArrayList<PcmFloatSource>()
    // Two slots, so a toggle tapped between a track's prepare and its commit cannot destroy the next track's kernel: the
    // next-rate slot (a rate change brings its own ring) and the toggle slot (shares the running pair's ring).
    private val staged = AtomicReference<Staged?>(null)
    private val stagedToggle = AtomicReference<Staged?>(null)
    @Volatile private var closed = false

    // Counts resampler replacements, so a [readInterleaved] can tell that one happened inside its own read.
    private var swapEpoch = 0

    private val activeResamplerRef = AtomicReference<PcmFloatSource?>(null)

    private var activeResampler: PcmFloatSource?
        get() = activeResamplerRef.get()
        set(value) { activeResamplerRef.set(value) }

    private val pendingFilterModeRef = AtomicReference<ResamplerFilterMode?>(null)

    /**
     * Callback invoked on the pacing thread immediately after a filter-mode close+rebuild
     * completes. Set by the session factory to refresh diagnostics. The first parameter is the mode now RUNNING.
     */
    internal var onFilterModeApplied: ((ResamplerFilterMode, sourceRateHz: Int) -> Unit)? = null

    /**
     * Callback invoked on the pacing thread when a filter-mode offer accepted by [offerFilterMode] is refused at the
     * drain because the rebuild could not be made. The current mode and the running resampler are kept; the typed
     * reason is delivered here, never swallowed.
     */
    internal var onFilterModeRefused: ((ResamplerFilterMode, ResamplerRefusalReason) -> Unit)? = null

    /**
     * Callback invoked on the pacing thread when a conversion was built under a mode other than the preferred one
     * because the preference exceeds the memory ceiling for that pair and MATHEMATICAL does not: (preferred, used,
     * sourceRateHz). The track plays under [used]; the owner publishes the divergence. Never fired for the initial
     * configuration (callbacks are set after construction; the owner compares [preferredFilterMode] with [filterMode]).
     */
    internal var onModeFallback: ((preferred: ResamplerFilterMode, used: ResamplerFilterMode, sourceRateHz: Int) -> Unit)? = null

    init {
        reconfigure(inputRateHz)
    }

    // ---- PcmFloatSource contract ----

    /** Always returns [outputRateHz] regardless of bypass/active mode. [I-0-3] */
    override val sampleRateHz: Int get() = outputRateHz

    override val channelCount: Int get() = inner.channelCount
    override val sourceBitDepth: Int get() = inner.sourceBitDepth

    /** A queued tail (or a crossfade window still mixing) is unplayed content: the stream is not exhausted while any remains. */
    override val isExhausted: Boolean
        get() {
            if (tailFrames() != 0) return false
            val f = fade
            if (f != null) return f.oldQ.frames == 0 && f.newQ.frames == 0 && f.old.isExhausted && f.new.isExhausted
            return activeResampler?.isExhausted ?: inner.isExhausted
        }

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        closeDeferred()
        drainPendingTargetRate()   // drain rate offer before filter mode
        drainPendingFilterMode()
        val base = emitted
        readBase = base
        inRead = true
        val count = try {
            readWithinBoundary(target, requestedFrames)
        } finally {
            inRead = false
        }
        return finishRead(target, count, base)
    }

    /** One read, never asking for more than lies before the next pending boundary. */
    private fun readWithinBoundary(target: FloatArray, requestedFrames: Int): Int {
        val room = boundaries.firstOrNull()?.let { minOf(requestedFrames.toLong(), maxOf(1L, it.index - emitted)).toInt() }
        val limit = room ?: requestedFrames
        // The tail a retired resampler owed is served first, alone (a short read; the caller reads again).
        if (tailFrames() > 0) return serveTail(target, 0, limit)
        if (fade?.budgeted != true) applyCatchUpMode()  // the tail is served: the old mode's last frame is behind us, the successor's first is next
        if (fade != null) return readFading(target, limit)
        val resampler = activeResampler
        val epoch = swapEpoch
        if (resampler != null && discardDebt > 0L) {
            // A replayed successor owes its first outputs to the discard, processed here in one catch-up: a 0 read is
            // a benign starved iteration (the pacing loop parks and calls again).
            discardReplayed(resampler, target, limit, epoch)
            if (epoch != swapEpoch) return settleSwapDuringRead(resampler, target, 0, limit)
            if (discardDebt > 0L) return 0
        }
        val read = resampler?.readInterleaved(target, limit)
            ?: inner.readInterleaved(target, limit)
        // A resampler replaced inside that very read (the drain-swap): settle what it left behind.
        if (epoch != swapEpoch) return settleSwapDuringRead(resampler, target, read, limit)
        if (resampler != null) activeDelivered += read
        return read
    }

    /**
     * Close a read of [count] frames at the start of [target], taken at stream index [base]: run the boundary actions
     * that are due AT [base] (the chunk about to be written opens the incoming track), then truncate the read at the
     * next boundary, queueing the frames beyond it at the head of the tail (they are served, in order, after the
     * action ran at the top of the next read). A short read is lawful; the caller reads again.
     */
    private fun finishRead(target: FloatArray, count: Int, base: Long): Int {
        runDueBoundaries()
        var kept = count
        val next = boundaries.firstOrNull()
        if (next != null && base + count > next.index) {
            kept = (next.index - base).toInt().coerceAtLeast(0)
            prependTail(target, kept, count - kept)
        }
        emitted = base + kept
        return kept
    }

    /**
     * Register [action] to run at the exact write position where the outgoing track's output ends and the incoming
     * track's first frame begins. Pacing-thread-only, called from inside the commit, which only ever runs inside a
     * [readInterleaved], after [reconfigure] has computed the boundary index.
     */
    internal fun atOutgoingEnd(action: () -> Unit) {
        val index = commitBoundaryIndex ?: readBase
        commitBoundaryIndex = null
        boundaries.addLast(Boundary(index, action))
    }

    private fun runDueBoundaries() {
        while (true) {
            val head = boundaries.firstOrNull() ?: return
            if (head.index > emitted) return
            boundaries.removeFirst()
            head.action()
        }
    }

    /**
     * The stream index at which the resampler about to be replaced (or kept) stops owing the outgoing track's output,
     * computed at the commit, inside the read in progress: [readBase] plus what it still owes beyond what it has
     * delivered. A bypassed outgoing track has delivered everything it read, so it owes nothing.
     */
    private fun outgoingEndIndex(): Long {
        val wrapper = activeWrapper
        if (activeResampler == null || wrapper == null || currentInputRateHz <= 0) return readBase
        val rate = currentInputRateHz.toLong()
        val total = (wrapper.framesRead * outputRateHz + rate - 1) / rate
        return readBase + (total - activeDelivered - discardDebt + tailFrames()).coerceAtLeast(0L)
    }

    /** The output frames the outgoing track is still owed beyond what has been returned. Pacing thread. */
    internal fun owedFrames(): Long = outgoingEndIndex() - readBase

    /** Queue [frames] interleaved frames of [source] starting at frame [fromFrame] AHEAD of the tail. */
    private fun prependTail(source: FloatArray, fromFrame: Int, frames: Int) {
        if (frames <= 0) return
        val ch = inner.channelCount.coerceAtLeast(1)
        val head = source.copyOfRange(fromFrame * ch, (fromFrame + frames) * ch)
        tail = head + tail.copyOfRange(tailPos, tail.size)
        tailPos = 0
    }

    /**
     * Whether [reconfigure] to [rateHz] can run without building: true when no kernel is needed or the staged one is
     * built under the mode and channels [reconfigure] would ask for, false while it is building or after those
     * changed, null when its build was refused.
     */
    internal fun stagedFor(rateHz: Int): Boolean? {
        if (rateHz == outputRateHz || rateHz == currentInputRateHz) return true
        val st = staged.get()?.takeIf {
            it.src == rateHz && it.done && it.mode == fitMode(rateHz) && it.channels == inner.channelCount
        } ?: return false
        return if (st.refusal == null) true else null
    }

    /** Read and drop the successor's first outputs, up to the debt; [target] is the scratch (it is overwritten after). */
    private fun discardReplayed(resampler: PcmFloatSource, target: FloatArray, limit: Int, epoch: Int) {
        while (discardDebt > 0L && epoch == swapEpoch) {
            val want = minOf(discardDebt, limit.toLong()).toInt()
            discardReading = true
            val got = try { resampler.readInterleaved(target, want) } finally { discardReading = false }
            if (epoch != swapEpoch) {
                // A commit inside that read replaced the kernel and reset the counters. The `got` frames it returned were debt frames,
                // already dropped; the flush began after them, so it owes the drop of (owed - got) only, from the FRONT of the tail
                // (nothing has been served from it: the tail was empty at this read's start and no serve ran inside the commit).
                val rest = (deferredTailDrop - got).coerceAtLeast(0L)
                deferredTailDrop = 0L
                if (rest > 0L) {
                    val ch = inner.channelCount.coerceAtLeast(1)
                    tailPos = minOf(tail.size.toLong(), tailPos + rest * ch).toInt()
                    if (tailPos >= tail.size) clearTail()
                }
                return
            }
            deferredTailDrop = 0L  // no kernel replaced (a same-rate commit): nothing was deferred
            if (discardDebt <= 0L) return  // a self-heal reset inside the read zeroed the debt: nothing further is owed or dropped
            if (got <= 0) {
                if (resampler.isExhausted) discardDebt = 0L
                return
            }
            discardDebt -= got
            activeDelivered += got
        }
    }

    /**
     * The resampler was replaced WHILE [readInterleaved] was reading (the re-entrant drain-swap, on the pacing thread).
     * [read] frames sit at the start of [target]; [readFrom] is what was read. Nothing is discarded (mirror of the
     * engine lane): an active old resampler's output stays first, its drained tail follows, and the upstream read it
     * had in flight goes to the new resampler (or behind the tail when the next track needs none); a bypass old's raw
     * read is the next track's first input and goes to the new resampler. If nothing is ready the new resampler is
     * read at once.
     */
    private fun settleSwapDuringRead(readFrom: PcmFloatSource?, target: FloatArray, read: Int, requestedFrames: Int): Int {
        val ch = inner.channelCount
        val served: Int
        val stranded: FloatArray?
        if (readFrom == null) {
            // Only a native resampler can take the hand-back; a test double keeps the plain read.
            if (activeResampler !is NativeResamplingPcmSource) return read
            served = 0
            stranded = if (read > 0) target.copyOf(read * ch) else null
        } else {
            served = read
            stranded = (readFrom as? NativeResamplingPcmSource)?.takeStrandedInput()
        }
        if (stranded != null && stranded.isNotEmpty()) handOffStranded(stranded)
        val total = served + serveTail(target, served, requestedFrames - served)
        if (total == 0) activeResampler?.let { next -> return next.readInterleaved(target, requestedFrames).also { activeDelivered += it } }
        return total
    }

    /** Input read for a track boundary that no outgoing kernel took: the new kernel's own, or (no kernel) already output. */
    private fun handOffStranded(stranded: FloatArray) {
        val ch = inner.channelCount
        val frames = stranded.size / ch
        when (val next = activeResampler) {
            is NativeResamplingPcmSource -> {
                next.pushBackInput(stranded, frames)
                activeWrapper?.let { it.framesRead += frames }
                ring?.append(stranded, frames)
            }
            null -> appendTail(stranded)  // next track is at the output rate: it is already output
            else -> Unit                  // a test double: no input hand-back to offer
        }
    }

    /** Frames queued in the tail. */
    private fun tailFrames(): Int = (tail.size - tailPos) / inner.channelCount.coerceAtLeast(1)

    /** Copy up to [maxFrames] queued tail frames into [target] at frame [offsetFrames]; returns the frames copied. */
    private fun serveTail(target: FloatArray, offsetFrames: Int, maxFrames: Int): Int {
        val ch = inner.channelCount.coerceAtLeast(1)
        val frames = tailFrames().coerceAtMost(maxFrames)
        if (frames <= 0) return 0
        System.arraycopy(tail, tailPos, target, offsetFrames * ch, frames * ch)
        tailPos += frames * ch
        if (tailPos >= tail.size) clearTail()
        return frames
    }

    /** Queue [samples] (interleaved, output rate) behind whatever the tail still holds. */
    private fun appendTail(samples: FloatArray) {
        if (samples.isEmpty()) return
        tail = if (tailPos >= tail.size) {
            samples
        } else {
            tail.copyOfRange(tailPos, tail.size) + samples
        }
        tailPos = 0
    }

    private fun clearTail() {
        tail = FloatArray(0)
        tailPos = 0
    }

    /**
     * Retire [old] after its replacement (or the bypass) is installed: drain it into the tail queue, then destroy it.
     * A [NativeResamplingPcmSource] is drained with its finite flush; any other source (a test double) is just closed.
     */
    private fun retire(old: PcmFloatSource?, keepTail: Boolean = true, dropFrames: Long = 0L) {
        if (old == null) return
        (old as? NativeResamplingPcmSource)?.onReset = null
        if (keepTail && old is NativeResamplingPcmSource) {
            var drained = old.drainTail()
            if (dropFrames > 0L) {
                // The first [dropFrames] of its output are indices the stream already played (a replay's discard).
                val skip = minOf(dropFrames * inner.channelCount.coerceAtLeast(1), drained.size.toLong()).toInt()
                drained = drained.copyOfRange(skip, drained.size)
            }
            appendTail(drained)
        }
        old.close()
    }

    /** Resources released after the read that could be using them (a reset can fire inside a resampler's own read). */
    private fun closeDeferred() {
        if (closeLater.isEmpty()) return
        closeLater.forEach { it.close() }
        closeLater.clear()
    }

    override fun close() {
        closed = true
        boundaries.clear()
        staged.getAndSet(null)?.discard()  // a staged-but-uninstalled kernel is destroyed with the session
        stagedToggle.getAndSet(null)?.discard()
        if (ownsExecutor) ownedExecutor?.shutdown()
        closeDeferred()
        val f = fade
        fade = null
        if (f != null) { f.old.close(); f.new.close() } else activeResampler?.close()
        activeResamplerRef.set(null)
        clearTail()
        // inner is NOT closed — it is owned by the session.
    }

    // ---- Hot-swap API ----

    /**
     * Returns true when an active resampler is allocated (non-bypass mode).
     * Safe to read from the engine thread; backed by [AtomicReference].
     */
    public val isResamplerActive: Boolean get() = activeResamplerRef.get() != null

    /** True while an accepted filter-mode offer has not yet drained on the pacing thread (the running mode is still the old one). */
    public val isFilterModeOfferPending: Boolean get() = pendingFilterModeRef.get() != null

    /**
     * Offer a new filter mode to apply on the pacing thread's next [readInterleaved] call.
     * Safe to call from any thread — writes to [pendingFilterModeRef] atomically.
     */
    public fun offerFilterMode(mode: ResamplerFilterMode): ResamplerRefusalReason? {
        // The listener's preference is recorded even when this pair refuses it: the next pair is asked under it.
        preferredMode = mode
        // A kernel staged for the NEXT track under the old preference would mismatch fitMode at the commit and force the inline build:
        // restage it (same rate, new mode) so the commit still installs a finished kernel.
        staged.get()?.let { cur -> if (!cur.cancelled) fitMode(cur.src).let { m -> if (m != cur.mode) stage(cur.src, m, reuseRing = false) } }
        // Refused at the offer: the pending slot and the current mode are untouched, the reason returns to the caller.
        probeFilterMode(mode)?.let { return it }
        // Build the successor now, off this thread and off the pacing thread; the pacing read installs it when finished.
        val rate = currentInputRateHz
        if (rate > 0 && rate != outputRateHz && mode != (catchUpMode ?: runningMode)) stageToggle(rate, mode)
        pendingFilterModeRef.set(mode)
        return null
    }

    /**
     * The offer-time ceiling read WITHOUT the offer: the typed refusal when a rebuild under [mode] would pass the
     * resampler's memory ceiling for the running conversion, else null. A running resampler is about to be rebuilt
     * under [mode]; BRICKWALL's working set is about twice MATHEMATICAL's, so a pair admitted under one can fail
     * its build under the other. The ceiling is deterministic per (pair, mode), so a caller can refuse BEFORE it does
     * anything irreversible (the engine lane's Apply Now rewinds first otherwise).
     */
    public fun probeFilterMode(mode: ResamplerFilterMode): ResamplerRefusalReason? {
        val inputRateHz = currentInputRateHz
        if (inputRateHz > 0 && inputRateHz != outputRateHz &&
            resamplerCeilingExceeded(inputRateHz, outputRateHz, inner.channelCount, mode.nativeValue)
        ) {
            return ResamplerRefusalReason.MEMORY_CEILING
        }
        return null
    }

    /**
     * The mode a conversion from [rate] is built under: the preference when it fits the memory ceiling, else
     * MATHEMATICAL when THAT fits (tell, do not skip), else the preference (the build then refuses, typed: neither the preference nor MATHEMATICAL fits the pair).
     */
    private fun fitMode(rate: Int): ResamplerFilterMode {
        val ch = inner.channelCount
        val want = preferredMode
        if (!resamplerCeilingExceeded(rate, outputRateHz, ch, want.nativeValue)) return want
        val safe = ResamplerFilterMode.MATHEMATICAL
        if (want != safe && !resamplerCeilingExceeded(rate, outputRateHz, ch, safe.nativeValue)) return safe
        return want
    }

    // ── Rate-offer extension ────────────────────────────────────

    /**
     * Deferred-write holder for a pending input-rate retarget.
     *
     * Any-thread writes; pacing-thread reads via [drainPendingTargetRate] at the top of
     * [readInterleaved]. Pattern mirrors [pendingFilterModeRef] verbatim.
     *
     * DORMANT (declared): [offerTargetRate] has NO production caller. The
     * resampler is born at the realized HAL rate via
     * [HereticalSessionFactory.buildOutputChain], so no rate offer is posted at COMMIT, and reconnect does not re-offer
     * (the reconnect worker opens a fresh sink with the same requested parameters and swaps it in; the resampler keeps
     * its construction-time target). It is not a second swap mechanism: the drain goes through [reconfigure], the same
     * build / install / retire path as the engine lane's rate change, so it already rides the ring, the counters and the
     * tail; a future gapless rate change on this lane would inherit them. It is kept, not deleted, because
     * `RealizedConcordResamplerTest` pins the reconnect no-op and the lever is the lane's only post-start input-rate door.
     */
    private val pendingTargetRateRef = AtomicReference<Int?>(null)

    /**
     * Offer a new input rate to the resampler, to be applied on the pacing thread's
     * next [readInterleaved] call. Dormant (see [pendingTargetRateRef]).
     *
     * @param newInputRateHz New decoded source rate (resampler INPUT); NOT the realized HAL rate.
     */
    public fun offerTargetRate(newInputRateHz: Int) {
        pendingTargetRateRef.set(newInputRateHz)
    }

    /**
     * Drain a pending target-rate offer and apply it via [reconfigure]. Pacing-thread-only.
     * Called at the top of [readInterleaved] (same pattern as [drainPendingFilterMode]). A stale offer at the rate
     * already active is [reconfigure]'s no-op; [AtomicReference.getAndSet] clears the ref on drain regardless.
     */
    private fun drainPendingTargetRate() {
        val rate = pendingTargetRateRef.getAndSet(null) ?: return
        reconfigure(rate)
    }

    /**
     * Drain a pending filter-mode offer and apply it. Pacing-thread-only. Mirror of the engine lane: the successor is
     * staged first, built off the pacing thread (a refused build keeps everything); then warm replay, a crossfade across the phase class, or a
     * declared cold splice.
     */
    private fun drainPendingFilterMode() {
        // A crossfade window in progress is never cut by a newer offer (a (1-a)(old-new) step), and a replay still
        // discarding is served to completion first (a second toggle would re-plan from a kernel that has delivered
        // nothing of the first replay's window and skip it): the offer waits in the AtomicReference (last write wins)
        // and drains at the first read after.
        // It also waits while the active wrapper's ring catch-up is unfinished (the planReplay condition): a toggle offered during a
        // fade would otherwise become a cold splice where a replay or fade is due. The catch-up completes on reads, which this
        // deferral never blocks, so it terminates.
        if (fade != null || discardDebt > 0L || activeWrapper?.catchingUp == true) return
        val mode = pendingFilterModeRef.get() ?: return
        // The INSTALLED kernel's mode: a mode held for confession ([catchUpMode]) is already installed, while [runningMode] (still the old one) no
        // longer names it. A second offer during the hold supersedes: it installs a kernel of its own (the first is retired, its tail kept in
        // order) and the held mode follows the live install.
        if (mode == (catchUpMode ?: runningMode)) {
            pendingFilterModeRef.compareAndSet(mode, null)
            stagedToggle.getAndSet(null)?.discard()  // an offer back to the running mode leaves no orphan kernel
            return
        }
        val old = activeResampler
        if (old == null) {
            // Bypass mode - field update is sufficient; callback not fired
            // (no resampler to rebuild; diagnostic will update when resampler activates)
            pendingFilterModeRef.compareAndSet(mode, null)
            stagedToggle.getAndSet(null)?.discard()  // no kernel to rebuild: a staged one is an orphan
            runningMode = mode
            return
        }
        // The successor was BUILT OFF this thread (a minimum-phase create is 35 to 130 ms on the host, several times that
        // on a phone). It is installed here only when finished and still the right one for this pair, mode and ring;
        // otherwise it is staged again and the current kernel keeps playing, the offer staying pending.
        val rate = currentInputRateHz
        val ch = inner.channelCount
        var st = stagedToggle.get()
        if (st == null || !st.matches(rate, mode, ch, true, ring)) {
            stageToggle(rate, mode)
            st = stagedToggle.get()
            if (st == null || !st.matches(rate, mode, ch, true, ring)) return
        }
        if (!st.done) return
        if (!stagedToggle.compareAndSet(st, null)) return  // a concurrent restage already destroyed it: the offer stays pending
        pendingFilterModeRef.compareAndSet(mode, null)
        // A refused build keeps the current mode and the running resampler; the typed reason goes to the owner.
        st.refusal?.let { onFilterModeRefused?.invoke(mode, it.reason); return }
        val wrapper = st.wrapper ?: return
        val new = st.source ?: return
        wrapper.declaredRateHz = -1
        val previous = catchUpMode ?: runningMode
        val replay = planReplay(old, mode)
        swapEpoch++
        if (replay == null) {
            // DECLARED COLD SPLICE: no lawful replay start. The old look-ahead is flushed ahead of the successor's
            // output, which starts empty on the continuing input; the track axis restarts here (the ring with it).
            // debug, not warning: a build that finished before an Apply Now seek reset the ring finds nothing to replay, and the cold start
            // there is lawful (a build still running at the seek lets the old kernel refill the ring: the install then plans a replay or fade)
            Log.d(TAG, "Filter-mode toggle $previous -> $mode at $currentInputRateHz Hz: cold splice (no warm replay available)")
            activeResampler = new
            activeWrapper = wrapper
            activeDelivered = 0L
            discardDebt = 0L
            ring?.clear()
            hook(new)
            retire(old)
        } else if (WarmReplay.CROSSFADE_ACROSS_CLASSES && phaseClass(previous) != phaseClass(mode) && replay.oldWrapper != null) {
            startFade(old, replay.oldWrapper, new, wrapper, replay, exact = false)
        } else if (replay.plan.discardOutputs > WarmReplay.CATCHUP_ONE_SHOT_FRAMES && replay.oldWrapper != null) {
            // The catch-up is too long for one read (about 422,000 outputs at 8 to 768): the outgoing kernel keeps playing while the
            // successor catches up across reads, then the switch is exact (the same class agrees at an index bit for bit).
            startFade(old, replay.oldWrapper, new, wrapper, replay, exact = true)
        } else {
            (old as? NativeResamplingPcmSource)?.let { appendTail(it.drainOverflow()) }
            wrapper.framesRead = replay.plan.startFrame
            wrapper.replayCursor = replay.plan.startFrame
            activeResampler = new
            activeWrapper = wrapper
            activeDelivered = (replay.plan.startFrame / replay.q) * replay.p
            discardDebt = replay.plan.discardOutputs
            hook(new)
            retire(old, keepTail = false)
        }
        // ONE gate for every install: the mode is confessed (applied, the owner told) only when no old-mode audio is still to be heard.
        // A budgeted catch-up keeps the outgoing kernel audible until its switch (or, across classes, until the ramp begins); any install
        // that left the retired kernel's overflow or flush in the tail has old-mode frames still to serve. Both hold the mode in
        // [catchUpMode]; [applyCatchUpMode] confesses it (the first read with an empty tail, the switch, the ramp's start).
        if (fade?.budgeted == true || tailFrames() > 0) {
            catchUpMode = mode
        } else {
            catchUpMode = null  // nothing is held any longer: this install supersedes a stale held mode
            val changed = mode != runningMode
            runningMode = mode
            if (changed) onFilterModeApplied?.invoke(mode, currentInputRateHz)
        }
    }

    private class Replay(val plan: WarmReplay.Plan, val p: Int, val q: Int, val warm: Int, val oldWrapper: NonOwningWrapper?)

    /** The replay a toggle to [mode] would perform, or null (a declared cold splice). Pacing-thread-only. */
    private fun planReplay(old: PcmFloatSource, mode: ResamplerFilterMode): Replay? {
        if (!WarmReplay.ENABLED) return null
        val oldNative = old as? NativeResamplingPcmSource ?: return null
        val w = activeWrapper ?: return null
        val r = ring ?: return null
        if (oldNative.hasReachedEos || discardDebt > 0L || w.catchingUp) return null
        val rate = currentInputRateHz
        val warm = replayWindow(rate, outputRateHz, inner.channelCount, mode.nativeValue) ?: return null
        val g = WarmReplay.gcd(rate, outputRateHz)
        val p = outputRateHz / g
        val q = rate / g
        val produced = activeDelivered + oldNative.pendingOverflowFrames
        val plan = WarmReplay.plan(produced, p, q, warm, r.start, r.end) ?: return null
        return Replay(plan, p, q, warm, w)
    }

    /** The phase class of a mode: 0 linear phase (modes 0, 3), 1 minimum phase (modes 1, 2). */
    private fun phaseClass(mode: ResamplerFilterMode): Int = if (mode.nativeValue == 1 || mode.nativeValue == 2) 1 else 0

    /** Own a resampler's reset: its counters, ring and replay state restart with it. */
    private fun hook(source: PcmFloatSource) {
        (source as? NativeResamplingPcmSource)?.onReset = { resetCounters() }
        (source as? NativeResamplingPcmSource)?.onDroppedInput = { n -> droppedInputSink?.invoke(n) ?: droppedHeld.addAndGet(n) }
    }

    // ---- The crossfade window (class-crossing toggles) ----

    /**
     * The window length in OUTPUT frames: the successor's tail W (source frames) at the output rate, floored at
     * [WarmReplay.FADE_MIN_MS] (a ramp shorter than the roughly 3.4 ms time-axis step is a click) and capped at
     * [WarmReplay.FADE_MAX_MS] (both kernels run for the window).
     */
    private fun fadeFrames(warmSourceFrames: Int): Int =
        CrossfadeWindow.framesForSourceTail(warmSourceFrames, outputRateHz, currentInputRateHz)

    private fun startFade(
        old: PcmFloatSource, oldWrapper: NonOwningWrapper, new: PcmFloatSource, newWrapper: NonOwningWrapper, replay: Replay,
        exact: Boolean,
    ) {
        val r = ring ?: return
        // O' (hence f0 and K) INCLUDES the outgoing kernel's unserved overflow, so that overflow is served FIRST, exactly
        // as the non-fade replay does (one bookkeeping for both paths): the old queue then starts at O' like the new one.
        (old as? NativeResamplingPcmSource)?.let { appendTail(it.drainOverflow()) }
        oldWrapper.tee = true
        oldWrapper.replayCursor = r.end
        newWrapper.tee = true
        newWrapper.replayCursor = replay.plan.startFrame
        newWrapper.framesRead = replay.plan.startFrame
        fade = Fade(
            old, oldWrapper, new, newWrapper, if (exact) 0 else fadeFrames(replay.warm),
            newProduced = (replay.plan.startFrame / replay.q) * replay.p, debt = replay.plan.discardOutputs,
            budgeted = replay.plan.discardOutputs > WarmReplay.CATCHUP_ONE_SHOT_FRAMES,
            channels = inner.channelCount,
        )
        hook(new)
        (old as? NativeResamplingPcmSource)?.onReset = null
    }

    private fun readFading(target: FloatArray, limit: Int): Int {
        val f = fade ?: return 0
        if (f.budgeted && f.debt > 0L) {
            val served = catchUp(f, target, limit)
            if (served != CATCHUP_CLEARED) return served
            applyCatchUpMode()  // the ramp begins at this index: its first mixed frame carries the new kernel
        }
        val ch = inner.channelCount
        // Never hand back 0 while a kernel can still emit and the ring / inner can still supply: the sharp stage emits only
        // on a FULL block (44.1 -> 48: 3253 source frames in mode 0, 6506 in mode 3) and the two kernels' blocks are
        // out of phase, so one queue is routinely empty after a pump. Keep pumping (bounded by the ring's length in
        // chunks) until both queues hold a frame, a kernel has finished, or the inner source has nothing to give. A
        // 0 return is read as end of stream by the heretical session.
        val maxPumps = (ring?.capacityFrames ?: 0) / WarmReplay.PUMP_CHUNK_FRAMES + 8
        var pumps = 0
        while (true) {
            pullOld(f, limit)
            pullNew(f, limit)
            if (fade !== f) return settleEndedWindow(target, limit)  // a self-heal reset inside a pull ended the window
            if (f.oldQ.frames > 0 && f.newQ.frames > 0) break
            if ((f.old.isExhausted && f.oldQ.frames == 0) || (f.new.isExhausted && f.newQ.frames == 0)) break
            if (pumps++ >= maxPumps) break
            val pumped = pump()
            // A commit inside the pump ended the window, a rate change or a SAME-rate one (which bumps no epoch): the local window is dead.
            if (fade !== f) return settleEndedWindow(target, limit)
            if (!pumped && !inner.isExhausted) break  // the inner source is starved (a benign 0, as without a window)
        }
        val n = minOf(f.oldQ.frames, f.newQ.frames, limit)
        if (n == 0) {
            // A kernel that finished (end of track) with nothing queued leaves the other to carry on alone.
            if ((f.old.isExhausted && f.oldQ.frames == 0) || (f.new.isExhausted && f.newQ.frames == 0)) {
                finishFade(keepQueued = true)
                applyCatchUpMode()
                return settleEndedWindow(target, limit)
            }
            return 0
        }
        CrossfadeRamp.mix(f.oldQ.buf, f.oldQ.head, f.newQ.buf, f.newQ.head, target, 0, n, ch, f.pos, f.lengthFrames)
        f.oldQ.consume(n)
        f.newQ.consume(n)
        f.pos += n
        if (f.pos >= f.lengthFrames) finishFade(keepQueued = true)
        return n
    }

    private fun scratch(frames: Int): FloatArray {
        val need = frames * inner.channelCount
        if (pumpBuf.size < need) pumpBuf = FloatArray(need)
        return pumpBuf
    }

    private fun pullOld(f: Fade, limit: Int) {
        val want = limit - f.oldQ.frames
        if (want <= 0) return
        val buf = scratch(want)
        val got = f.old.readInterleaved(buf, want)
        if (got > 0) f.oldQ.append(buf, got)
    }

    /**
     * One read of a BUDGETED catch-up (the successor owes more discards than [WarmReplay.CATCHUP_ONE_SHOT_FRAMES]). The outgoing
     * kernel keeps playing from the ring (tee'd, the inner source pumped into it as in the window): its frames are served as they
     * are, each one adding to the successor's debt. The successor discards a bounded slice ([pullNew]). When the debt reaches 0 the
     * successor's produced index equals the index of the next frame to serve: same class, the switch is exact (no ramp; the
     * outgoing queue is dropped, the successor reproduces it bit for bit); across classes the ramp begins from this index
     * (returns [CATCHUP_CLEARED] and the window's mix runs). Terminates: each read the successor gains at least
     * (CATCHUP_SLICE_READS - 1) times the read's limit on the outgoing kernel, so the debt K clears in at most
     * ceil(K / ((CATCHUP_SLICE_READS - 1) * limit)) reads.
     */
    private fun catchUp(f: Fade, target: FloatArray, limit: Int): Int {
        val ch = inner.channelCount
        // The successor discards its bounded slice first (and, once its debt clears, queues its first owed frames).
        val starved = pullNew(f, limit)
        if (fade !== f) return settleEndedWindow(target, limit)  // a self-heal reset inside that read ended the window
        if (f.debt <= 0L) {
            if (f.lengthFrames > 0) return CATCHUP_CLEARED
            // Exact switch. The successor's output at an index equals the outgoing kernel's, bit for bit on the short-window pairs; on
            // the long ratios (8 to 768) it equals it to float rounding (about 1e-14, most samples identical): the two kernels' FFT
            // stages run on block phases that differ (one started at f0 on the ring, the other at the track's start), so the same
            // sums are formed in a different order. The successor's queued frames (already past the index) are served next, in order.
            finishFade(keepQueued = true)
            applyCatchUpMode()
            return settleEndedWindow(target, limit)
        }
        // The successor starved with a debt left: it has consumed all the ring input there is, and its look-ahead can exceed the
        // outgoing kernel's (W_new - W_old beyond the pump slack), so the outgoing kernel's own pumping would never feed it. Pump here too,
        // bounded by [pumpRoom] (which is the whole capacity when the successor sits at the ring's end). TERMINATION: while the inner source
        // gives input, every read either discards at least one output or pumps at least one input frame that the next read discards from;
        // and the debt only grows by the (at most one limit) frames the outgoing kernel serves, which the slice outpaces. When the inner
        // source is exhausted the outgoing kernel finishes and the end-of-track carry-on seats the successor.
        if (starved) {
            pump(pumpRoom(f))
            if (fade !== f) return settleEndedWindow(target, limit)
        }
        // The outgoing kernel plays on from the ring; the inner source is pumped in only as far as the ring can take it.
        val maxPumps = (ring?.capacityFrames ?: 0) / WarmReplay.PUMP_CHUNK_FRAMES + 8
        var pumps = 0
        while (true) {
            pullOld(f, limit)
            if (f.oldQ.frames > 0 || f.old.isExhausted || pumps++ >= maxPumps) break
            val pumped = pump(pumpRoom(f))
            if (fade !== f) return settleEndedWindow(target, limit)  // a commit inside the pump ended the window (finishFade + consumeRingInto)
            if (!pumped && !inner.isExhausted) break
        }
        val n = minOf(f.oldQ.frames, limit)
        if (n == 0) {
            if (!f.old.isExhausted) return 0
            // The outgoing kernel finished: the track ended inside the catch-up; the successor carries on with what it still owes.
            finishFade(keepQueued = true)
            applyCatchUpMode()
            return settleEndedWindow(target, limit)
        }
        System.arraycopy(f.oldQ.buf, f.oldQ.head, target, 0, n * ch)
        f.oldQ.consume(n)
        f.debt += n  // the stream moved on by n: the successor owes n more discards
        return n
    }

    /**
     * The window ended under a read in progress (a commit inside the pump, a self-heal reset inside a pull): the local window is dead,
     * its queues dropped and its kernels re-seated. Return what is lawful now: the tail if any, else a read of the active resampler by
     * the normal path. Never a bare 0 while the stream is not exhausted.
     */
    private fun settleEndedWindow(target: FloatArray, limit: Int): Int {
        val tailed = serveTail(target, 0, limit)
        return if (tailed > 0) tailed else readInterleaved(target, limit)
    }

    /**
     * Input frames the ring can take before the successor's replay cursor would be overrun. INVARIANT while budgeted: ring.end -
     * replayCursor <= capacity, so the ring never skips the cursor ahead (which would break exactness). The lag starts at most at the
     * replay window, shrinks as the successor outruns the outgoing kernel, and is grown only by pumps, which this caps.
     */
    private fun pumpRoom(f: Fade): Int {
        val r = ring ?: return WarmReplay.PUMP_CHUNK_FRAMES
        val cursor = f.newWrapper.replayCursor
        if (cursor < 0L) return WarmReplay.PUMP_CHUNK_FRAMES
        return (r.capacityFrames - (r.end - cursor)).coerceIn(0L, WarmReplay.PUMP_CHUNK_FRAMES.toLong()).toInt()
    }

    /** The budgeted exact catch-up reached its switch (or the successor was seated by the window ending): only now does the mode apply. */
    private fun applyCatchUpMode() {
        val m = catchUpMode ?: return
        catchUpMode = null
        val changed = m != runningMode  // a held mode that returned to the running one (toggled and toggled back) changes nothing to tell
        runningMode = m
        if (changed) onFilterModeApplied?.invoke(m, currentInputRateHz)
    }

    /** Discards the successor's bounded slice (or its whole debt), then queues its owed frames. True when it STARVED with a debt left. */
    private fun pullNew(f: Fade, limit: Int): Boolean {
        // A budgeted catch-up discards a bounded slice per read; a window that fits discards its whole debt, as it always did.
        var budget = if (f.budgeted) limit.toLong() * WarmReplay.CATCHUP_SLICE_READS else Long.MAX_VALUE
        while (f.debt > 0L && budget > 0L) {
            val want = minOf(f.debt, budget, limit.toLong()).toInt()
            val buf = scratch(want)
            val got = f.new.readInterleaved(buf, want)
            if (fade !== f) return false  // a self-heal reset inside that read ended the window
            if (got <= 0) return true
            f.debt -= got
            f.newProduced += got
            budget -= got
        }
        if (f.debt > 0L) return false
        val want = limit - f.newQ.frames
        if (want <= 0) return false
        val buf = scratch(want)
        val got = f.new.readInterleaved(buf, want)
        if (got > 0) {
            f.newQ.append(buf, got)
            f.newProduced += got
        }
        return false
    }

    /** Read one chunk of [inner] into the ring for the two tee'd kernels; true when frames arrived. */
    private fun pump(max: Int = WarmReplay.PUMP_CHUNK_FRAMES): Boolean {
        if (max <= 0) return false
        val ch = inner.channelCount
        val buf = scratch(max)  // reused: no allocation on the pacing thread
        val epoch = swapEpoch
        val n = inner.readInterleaved(buf, max)
        if (n <= 0) return false
        if (epoch != swapEpoch) {
            handOffStranded(buf.copyOf(n * ch))
            return false
        }
        ring?.append(buf, n)
        return true
    }

    /**
     * End the crossfade window: the successor becomes the active resampler, the outgoing kernel is closed with no flush,
     * and with [keepQueued] the successor's queued frames are served next, in order.
     */
    private fun finishFade(keepQueued: Boolean) {
        val f = fade ?: return
        fade = null
        f.newWrapper.tee = false
        if (keepQueued && f.newQ.frames > 0) appendTail(f.newQ.toArray())
        (f.old as? NativeResamplingPcmSource)?.onReset = null
        closeLater.add(f.old)
        activeResampler = f.new
        activeWrapper = f.newWrapper
        activeDelivered = f.newProduced
        discardDebt = f.debt
        hook(f.new)
        swapEpoch++
    }

    /**
     * Feed the retiring kernel the ring input it was handed but has not yet consumed (a crossfade window ends with
     * input pumped into the ring that the successor's queue-full pull never took): process it now, its output going to
     * the tail in order, so the outgoing track's last frames are not lost when the kernel is flushed. The wrapper is
     * held to the ring ([tee]) so it can never read the NEXT track's input from the inner source.
     */
    private fun consumeRingInto(old: PcmFloatSource?, w: NonOwningWrapper?) {
        if (old !is NativeResamplingPcmSource || w == null || w.replayCursor < 0L) return
        val r = ring ?: return
        if (w.replayCursor >= r.end) {
            w.replayCursor = -1L  // the catch-up is complete: an armed cursor would serve the ring's NEXT frames a second time (see below)
            return
        }
        val ch = inner.channelCount.coerceAtLeast(1)
        w.tee = true
        val buf = FloatArray(4096 * ch)
        while (w.replayCursor < r.end) {
            val n = old.readInterleaved(buf, 4096)
            if (n <= 0) break
            var from = 0
            if (discardDebt > 0L) {  // a replay not yet complete: its first outputs were played already
                val drop = minOf(discardDebt, n.toLong()).toInt()
                discardDebt -= drop
                from = drop
            }
            activeDelivered += n
            if (n > from) appendTail(buf.copyOfRange(from * ch, n * ch))
        }
        // Fully consumed: close the cursor. Left at ring.end it stays ARMED, and the next frames appended to the ring (the pump's hand-off of
        // the next track's first input, which the kernel also takes from its pushback) would be served from the ring a second time. A break
        // on n <= 0 leaves the cursor, since a catch-up is still owed.
        if (w.replayCursor >= r.end) w.replayCursor = -1L
    }

    /**
     * Reconfigure the resampler for a new input rate. Pacing-thread-only.
     *
     * Three branches, resolved in order:
     * - `newInputRateHz == currentInputRateHz` → **no-op**.
     * - `newInputRateHz == outputRateHz` → **bypass mode**: null active resampler.
     * - else → **active rebuild**: create new resampler, replace old, close old.
     */
    public fun reconfigure(newInputRateHz: Int) {
        finishFade(keepQueued = true)
        // Output the retiring kernel was still to DISCARD was delivered already: dropped from the drain, never re-emitted.
        consumeRingInto(activeResampler, activeWrapper)
        // Captured AFTER the catch-up: consumeRingInto already dropped its share of the debt from the kernel's output; only the remainder is
        // dropped from the drained tail (each owed output is dropped exactly once).
        val owedDiscard = discardDebt
        // Inside the discard read the drop is deferred to its return (see [discardReplayed]); a cut drains nothing, so owes none.
        val deferDrop = discardReading && owedDiscard > 0L
        if (deferDrop) deferredTailDrop = owedDiscard
        val tailDrop = if (deferDrop) 0L else owedDiscard
        // Inside a read this is the drain-swap commit: fix the boundary index NOW, from the outgoing resampler's
        // totals, before anything is replaced or reset (see [atOutgoingEnd]).
        if (inRead) commitBoundaryIndex = outgoingEndIndex()
        if (newInputRateHz == currentInputRateHz) {
            // The retained kernel's catch-up (consumeRingInto) held it to the ring; it reads the inner source again.
            activeWrapper?.tee = false
            activeWrapper?.let { w -> if (w.replayCursor >= (ring?.end ?: 0L)) w.replayCursor = -1L }  // the retained wrapper's cursor is closed, never armed
            applyCatchUpMode()  // a retained successor of a budgeted catch-up serves the next track: its mode applies
            return
        }
        if (newInputRateHz == outputRateHz) {
            val old = activeResampler
            swapEpoch++
            activeResampler = null
            activeWrapper = null
            activeDelivered = 0L
            discardDebt = 0L
            ring = null
            currentInputRateHz = newInputRateHz
            catchUpMode = null  // a budgeted catch-up cut short by a rate change never applied its mode: the preference governs this pair
            stagedToggle.getAndSet(null)?.discard()  // a toggle kernel staged on the old pair's ring has no pair to join
            runningMode = preferredMode  // no conversion: nothing constrains the preference
            // Drain, then close: the old resampler's tail is served before the bypassed source's frames.
            retire(old, true, tailDrop)
        } else {
            // The preference when it fits this pair, else MATHEMATICAL when that fits (fit-first: tell, do not skip).
            val mode = fitMode(newInputRateHz)
            val plan = ResamplePlan(
                sourceRateHz = newInputRateHz,
                targetRateHz = outputRateHz,
                filterMode = mode,
            )
            // A refused build (ResamplerBuildRefusedException) leaves the outgoing kernel, its rate and its mode as they were: nothing
            // is replaced or reset below it. What is settled above (a crossfade window ended, the ring catch-up fed, the boundary index
            // fixed) belongs to the outgoing track and stands whatever follows.
            // A kernel STAGED for this rate (off the pacing thread, when the next track was prepared) is installed as it
            // is; with none, it is built here, inline (the declared fallback: a missed stage costs the build).
            val ready = staged.get()?.takeIf {
                it.done && it.refusal == null && it.matches(newInputRateHz, mode, inner.channelCount, false, null)
            }?.takeIf { staged.compareAndSet(it, null) }  // lost the race to a restage: build inline
            if (ready == null) staged.getAndSet(null)?.discard()
            val newRing = if (ready != null) ready.ring else buildRing(newInputRateHz)
            val wrapper = ready?.wrapper ?: NonOwningWrapper(inner, newRing)
            wrapper.declaredRateHz = -1
            val newResampler = ready?.source ?: resamplerFactory(wrapper, plan)
            val old = activeResampler
            swapEpoch++
            activeResampler = newResampler
            activeWrapper = wrapper
            activeDelivered = 0L
            discardDebt = 0L
            ring = newRing
            currentInputRateHz = newInputRateHz
            catchUpMode = null  // (see the bypass branch): the pair is built under the preference
            stagedToggle.getAndSet(null)?.discard()
            val modeChanged = mode != runningMode
            runningMode = mode
            hook(newResampler)
            // Drain, then close: the old resampler's tail is served before the new resampler's output.
            retire(old, true, tailDrop)
            if (modeChanged) onFilterModeApplied?.invoke(mode, newInputRateHz)
            if (mode != preferredMode) onModeFallback?.invoke(preferredMode, mode, newInputRateHz)
        }
    }

    // ---- Staged builds (off the pacing thread) ----

    private val ownsExecutor = stageExecutor == null
    @Volatile private var ownedExecutor: java.util.concurrent.ExecutorService? = null
    private val executor: java.util.concurrent.Executor
        get() = stageExecutor ?: synchronized(this) {
            ownedExecutor ?: java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "resampler-stage").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
            }.also { ownedExecutor = it }
        }

    /** Stage a successor for a TOGGLE on the running pair (sharing the ring). Any thread. */
    private fun stageToggle(rate: Int, mode: ResamplerFilterMode) = stage(rate, mode, reuseRing = true)

    /**
     * Build a successor for [rate] under [mode] on the stage executor (any thread). Idempotent for the same key;
     * a different key replaces (and destroys) what was staged.
     */
    private fun stage(rate: Int, mode: ResamplerFilterMode, reuseRing: Boolean) {
        val ch = inner.channelCount
        if (closed) return
        val shared = if (reuseRing) ring else null
        val slot = if (reuseRing) stagedToggle else staged
        // No ring (nothing described, or replay off): the successor is still staged, with a null ring, and installs as a declared cold splice.
        val cur = slot.get()
        if (cur != null && !cur.cancelled && cur.matches(rate, mode, ch, reuseRing, shared)) return
        val st = Staged(rate, mode, ch, reuseRing, shared)
        slot.getAndSet(st)?.discard()
        if (closed) { slot.getAndSet(null)?.discard(); return }  // closed between the check and the slot
        submit(slot, st) {
            if (st.cancelled) return@submit  // superseded before it ran: do not build it
            try {
                val builtRing = if (reuseRing) shared else buildRing(rate)
                val wrapper = NonOwningWrapper(inner, builtRing)
                wrapper.declaredRateHz = rate  // the inner source may not report the new rate until its swap commits
                val plan = ResamplePlan(sourceRateHz = rate, targetRateHz = outputRateHz, filterMode = mode)
                st.complete(wrapper, builtRing, resamplerFactory(wrapper, plan))
            } catch (e: ResamplerBuildRefusedException) {
                st.fail(e)
            } catch (t: Throwable) {
                Log.w(TAG, "Staged resampler build failed: ${t.javaClass.simpleName}")
                st.fail(ResamplerBuildRefusedException(BUILD_FAILED_REASON, rate, outputRateHz))
            }
        }
    }

    /** Run a staged build; a stage executor already shut down (a late offer after close) leaves no unbuilt Staged. */
    private fun submit(slot: AtomicReference<Staged?>, st: Staged, task: () -> Unit) {
        try {
            executor.execute(task)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            slot.compareAndSet(st, null)
            st.discard()
        }
    }

    /**
     * Stage the kernel for the NEXT track's rate while the current one still plays (the gapless rate change), so
     * [reconfigure] installs a finished kernel instead of building one on the pacing thread inside the commit. Any
     * thread; called when the next track is prepared. No-op for the output rate (bypass needs no kernel).
     */
    public fun stageForRate(nextInputRateHz: Int) {
        // The running rate needs no kernel: reconfigure takes its same-rate branch and would never install it.
        if (nextInputRateHz <= 0 || nextInputRateHz == outputRateHz || nextInputRateHz == currentInputRateHz) return
        stage(nextInputRateHz, fitMode(nextInputRateHz), reuseRing = false)
    }

    /** The input-history ring of a pair (see the engine lane's `buildRing`). Null when replay is off or nothing is described. */
    private fun buildRing(sourceRateHz: Int): InputRing? {
        if (!WarmReplay.ENABLED) return null
        val ch = inner.channelCount
        val widest = ResamplerFilterMode.entries.mapNotNull { replayWindow(sourceRateHz, outputRateHz, ch, it.nativeValue) }.maxOrNull()
            ?: return null
        val q = sourceRateHz / WarmReplay.gcd(sourceRateHz, outputRateHz)
        val frames = WarmReplay.ringFrames(widest, q, ch)
        return if (frames > 0) InputRing(frames, ch) else null
    }

    /**
     * Delegate §SC6 buffer-EOS reset to [inner].
     */
    public fun clearBufferEos() {
        (inner as? SwappablePcmSource)?.clearBufferEos()
            ?: (inner as? BufferedPcmFloatSource)?.buffer?.resetForSeek()
    }

    /** The resampler's state was cleared (the self-heal): its totals, input history and any pending replay restart with it. */
    private fun resetCounters() {
        finishFade(keepQueued = false)
        activeWrapper?.let { it.framesRead = 0L; it.replayCursor = -1L; it.tee = false }
        activeDelivered = 0L
        discardDebt = 0L
        ring?.clear()
        applyCatchUpMode()  // the window ended (a cut, a seek): the successor is the active kernel
    }

    private companion object {
        const val TAG = "HereticalHotSwapResampler"
        /** [catchUp]'s answer when the debt cleared into a ramp: the window's mix runs in the same read. */
        const val CATCHUP_CLEARED = -1
        val BUILD_FAILED_REASON = ResamplerRefusalReason.BUILD_FAILED

        private data class Key(val src: Int, val tgt: Int, val mode: Int, val channels: Int)
        private val windows = ConcurrentHashMap<Key, Int>()

        /** A mode's tail in source frames from the handle-less description, cached; null without a native description. */
        fun describedWindow(s: Int, t: Int, c: Int, m: Int): Int? {
            val key = Key(s, t, m, c)
            windows[key]?.let { return it }
            val d = try {
                NativeResamplerBridge.describe(s, t, m, c)
            } catch (_: LinkageError) {
                null
            } ?: return null
            if (d.status != 0) return null
            val w = WarmReplay.warmFrames(d.groupDelaySourceFrames, d.blockLatencySourceFrames, d.spanSourceFrames, m == 1 || m == 2)
            if (windows.size >= 64) windows.clear()
            windows[key] = w
            return w
        }
    }
}
