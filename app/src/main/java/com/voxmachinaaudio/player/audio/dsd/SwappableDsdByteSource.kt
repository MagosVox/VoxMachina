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

package com.voxmachinaaudio.player.audio.dsd

import android.util.Log
import java.util.concurrent.atomic.AtomicReference

/**
 * Proxy [DsdByteReader] that allows drain-aware deferred source replacement.
 *
 * DSD-domain parallel to [SwappablePcmSource][com.voxmachinaaudio.player.audio.source.SwappablePcmSource]
 * and [SwappableByteSource][com.voxmachinaaudio.player.audio.source.SwappableByteSource].
 * Same §PS1–PS7 doctrine.
 *
 * Used in DoP and DSD Native sessions for transport-continuous track transitions.
 * The pacing loop's assembler (DopPayloadAssembler / DsdNativePayloadAssembler)
 * calls [readBytes] via the wrapped source. When the current source exhausts and
 * a pending swap is staged, the new source auto-commits and the assembler seamlessly
 * reads from the next track's DSD data.
 *
 * Accepts any [DsdByteReader] — both raw [DsdByteSource] and buffered
 * [BufferedDsdByteReader]. Session creation wraps the buffered reader so that
 * drain-swap commits only after the ring buffer is consumed, aligning the UI
 * track advance with the actual audio end.
 *
 * **Convention on the `initial` / `prepareSwap` / `swapSource` parameter shape.**
 * Production call sites SHOULD wrap the source in a [BufferedDsdByteReader] before
 * passing it here (see [SessionCreationDispatcher]'s cold-start path and
 * [QueueEventBridge]'s drain-swap `prepareSwap` path). The buffering serves
 * producer-consumer decoupling, not correctness — the [readBytesInterleaved]
 * transpose (charter.C5) guarantees correct interleaved output regardless of the
 * wrapped reader's shape. Unwrapped raw [DsdByteSource] callers (e.g. T14 DoP's
 * immediate-cut swap of `p.dsdByteSource`) are tolerated and produce correct audio,
 * but lose the producer-thread buffering benefit. The transpose is a correctness
 * floor, not a performance license: do not introduce new raw-reader wiring for
 * convenience.
 *
 * **Boundary doctrine:** The transition may waste the old source's remaining queue
 * bytes (up to ~10ms at DSD64). This is transport-continuous (no silence) but not
 * sample-exact. Audibly indistinguishable from gapless on all musical content.
 *
 * Thread safety: [readBytes] on pacing thread; [prepareSwap], [cancelPendingSwap]
 * on engine thread. [AtomicReference] for [current], [pendingLock] for pending state.
 */
class SwappableDsdByteSource(initial: DsdByteReader) : DsdByteReader {

    private val current = AtomicReference(initial)

    // (queue.T13 amended):
    // Generation-ownership flag. Armed by QueueEventBridge.executeQueueImmediateCutSwap
    // on T14 tap (synchronous, engine thread). Disarmed by the build coroutine's
    // try/finally (all execution-begun exit paths) + a dead-Job rollback guard
    // in the bridge (for cancelled-scope launches that never execute the body).
    // Ownership check in disarmT14: only clears if we're still the authoritative
    // owner, preventing a cancelled prior-generation coroutine's finally from
    // clobbering a successor-generation arm.
    @Volatile private var t14InFlightGeneration: Long = -1L

    fun armT14(generation: Long) {
        t14InFlightGeneration = generation
    }

    fun disarmT14(generation: Long) {
        if (t14InFlightGeneration == generation) {
            t14InFlightGeneration = -1L
        }
    }

    // ---- charter.C5 adapter-boundary transpose scratch ----
    //
    // Lazily allocated on first non-buffered [readBytesInterleaved] call; reused
    // thereafter. Pacing-thread-exclusive by construction (single reader of
    // [readBytesInterleaved]) — no synchronization needed. Grows if output size
    // ever exceeds scratch capacity (defensive — should not occur since
    // dopBytesPerChannel is fixed per session).
    private var interleaveScratch: ByteArray? = null


    private val pendingLock = Any()
    private var pendingSource: DsdByteReader? = null
    private var pendingDurationFrames: Long = 0L
    private var pendingExpectedGeneration: Long = -1L
    private var pendingGenerationFn: (() -> Long)? = null
    private var pendingOnStaleGenDiscard: (() -> Unit)? = null

    /**
     * Callback invoked on the pacing thread when a deferred swap commits.
     * Receives the pending track's duration in frames.
     *
     * §PS3: cleared before invoke. §PS4: must be non-blocking.
     */
    var onSwapCommitted: ((durationFrames: Long) -> Unit)? = null

    /** True if a deferred swap is staged but not yet committed. */
    val hasPendingSwap: Boolean get() = synchronized(pendingLock) { pendingSource != null }

    override val channelCount: Int get() = current.get().channelCount
    override val dsdRateHz: Long get() = current.get().dsdRateHz
    override val dsdRate: DsdRate? get() = current.get().dsdRate
    override val isSeekable: Boolean get() = current.get().isSeekable

    override val isExhausted: Boolean
        get() = t14InFlightGeneration < 0L && current.get().isExhausted && !hasPendingSwap

    /**
     * Read raw DSD bytes from the current source.
     *
     * On drain (current exhausted + pending staged), auto-commits the pending
     * source and retries the read from the new source.
     */
    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
        val bytesRead = current.get().readBytes(output, bytesPerChannel)

        // Drain-swap commit: current exhausted + pending staged → auto-commit (§PS3)
        if (bytesRead == 0 && current.get().isExhausted) {
            val committed = tryCommitPending()
            if (committed) {
                // Source swapped — retry read from new source
                return current.get().readBytes(output, bytesPerChannel)
            }
        }
        return bytesRead
    }

    /**
     * Contract-honoring interleaved read. Returns bytes in interleaved layout
     * `[ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...]` regardless of the wrapped reader's
     * native shape — delegates to [BufferedDsdByteReader.readBytesInterleaved]
     * on the aligned-contract fast path; transposes de-interleaved bytes on the
     * non-buffered fallback (charter.C5 adapter-boundary contract integrity).
     * Used by the DoP native pack path in PacedStreamingSession.
     *
     * On drain (current exhausted + pending staged), auto-commits the pending
     * source and retries the read from the new source, upholding the same
     * interleaved contract on the retry.
     */
    fun readBytesInterleaved(output: ByteArray, bytesPerChannel: Int): Int {
        val cur = current.get()
        val bytesRead = if (cur is BufferedDsdByteReader) {
            cur.readBytesInterleaved(output, bytesPerChannel)
        } else {
            readAndTranspose(cur, output, bytesPerChannel)
        }

        if (bytesRead == 0 && cur.isExhausted) {
            val committed = tryCommitPending()
            if (committed) {
                val next = current.get()
                return if (next is BufferedDsdByteReader) {
                    next.readBytesInterleaved(output, bytesPerChannel)
                } else {
                    readAndTranspose(next, output, bytesPerChannel)
                }
            }
        }
        return bytesRead
    }

    /**
     * charter.C5 adapter-boundary transpose. Reads de-interleaved bytes
     * from a non-buffered [DsdByteReader] into the session-scoped scratch buffer,
     * then transposes into the caller-supplied interleaved [output].
     *
     * Returns the same bytes-per-channel semantic as [DsdByteReader.readBytes].
     */
    private fun readAndTranspose(
        reader: DsdByteReader,
        output: ByteArray,
        bytesPerChannel: Int,
    ): Int {
        var scratch = interleaveScratch
        if (scratch == null || scratch.size < output.size) {
            scratch = ByteArray(output.size)
            interleaveScratch = scratch
        }
        val bytesPerChannelRead = reader.readBytes(scratch, bytesPerChannel)
        if (bytesPerChannelRead <= 0) return bytesPerChannelRead
        transposeDeinterleavedToInterleaved(
            src = scratch,
            dst = output,
            bytesPerChannel = bytesPerChannelRead,
            channelCount = reader.channelCount,
        )
        return bytesPerChannelRead
    }

    /**
     * De-interleaved → interleaved transpose.
     *
     * Input layout (per [DsdByteSource.readBytes]): `[ch0 bytes][ch1 bytes]...[chN bytes]`,
     * each segment [bytesPerChannel] long.
     * Output layout: `[ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...]`.
     *
     * `dst[C*i + ch] = src[ch * bytesPerChannel + i]`.
     */
    private fun transposeDeinterleavedToInterleaved(
        src: ByteArray,
        dst: ByteArray,
        bytesPerChannel: Int,
        channelCount: Int,
    ) {
        for (i in 0 until bytesPerChannel) {
            for (ch in 0 until channelCount) {
                dst[channelCount * i + ch] = src[ch * bytesPerChannel + i]
            }
        }
    }

    /**
     * §PS3 — Capture, Clear, Invoke.
     * Returns true if a pending swap was committed, false if nothing was staged
     * or if the preventive generation guard discarded the pending swap as stale.
     *
     * Preventive guard (§TR6(a)): if a [pendingGenerationFn] is present and the
     * current generation no longer matches [pendingExpectedGeneration], the pending
     * source is closed and discarded without performing the physical swap. The
     * [pendingOnStaleGenDiscard] callback (if any) is invoked outside the lock.
     */
    private fun tryCommitPending(): Boolean {
        var newSource: DsdByteReader? = null
        var duration = 0L
        var cb: ((Long) -> Unit)? = null
        var staleCb: (() -> Unit)? = null
        var committed: Boolean? = null

        synchronized(pendingLock) {
            val src = pendingSource ?: return false

            val expected = pendingExpectedGeneration
            val genFn = pendingGenerationFn
            if (genFn != null && expected != genFn.invoke()) {
                // Unlike [cancelPendingSwap], the stale-discard path DOES clear
                // [onSwapCommitted] because the engine will re-register it on any
                // subsequent [prepareSwap]; stale-discard is terminal for this request,
                // whereas cancel is part of a multi-step cleanup where the engine may
                // re-register without a new [prepareSwap].
                staleCb = pendingOnStaleGenDiscard
                try { src.close() } catch (e: Exception) {
                    Log.w(TAG, "src.close() threw on stale-gen discard; possible resource leak", e)
                }
                pendingSource = null
                pendingDurationFrames = 0L
                onSwapCommitted = null
                pendingExpectedGeneration = -1L
                pendingGenerationFn = null
                pendingOnStaleGenDiscard = null
                committed = false
                return@synchronized
            }

            newSource = src
            duration = pendingDurationFrames
            cb = onSwapCommitted
            onSwapCommitted = null
            pendingDurationFrames = 0L
            pendingSource = null
            pendingExpectedGeneration = -1L
            pendingGenerationFn = null
            pendingOnStaleGenDiscard = null
            committed = true
            commitInFlight = true
        }

        if (committed != true) {
            staleCb?.invoke()
            return false
        }

        // The commit-in-flight flag (set inside the lock on the fresh decision) holds until the callback returns.
        try {
            val old = current.getAndSet(newSource!!)
            old.close()
            cb?.invoke(duration)
        } finally {
            synchronized(pendingLock) { commitInFlight = false }
        }
        return true
    }

    /** True from the fresh commit decision (inside [pendingLock]) until the commit callback has returned. */
    @Volatile private var commitInFlight: Boolean = false

    /** [commitInFlight], read without the lock (the bridge's bounded wait polls it). */
    val isCommitInFlight: Boolean get() = commitInFlight

    /**
     * run [block] inside [pendingLock], handing it whether a commit
     * is in flight. The physical-swap decision in [tryCommitPending] is the linearization point: inside this block the
     * pending slot cannot be committed, so a caller may cancel it in place ([cancelPendingSwap] re-enters the lock).
     * Lock order is the caller's lock, then [pendingLock]; the commit callback still runs OUTSIDE it (§PS3).
     * [block] must not block.
     */
    fun <T> withCommitExcluded(block: (commitInFlight: Boolean) -> T): T =
        synchronized(pendingLock) { block(commitInFlight) }

    /**
     * Atomically swap the underlying source. Closes the old source.
     * Immediate, proactive — no drain. Law T11.
     *
     * Cancels any pending drain-swap first to prevent a stale pending source
     * from auto-committing after the new source exhausts (mirrors
     * [com.voxmachinaaudio.player.audio.source.SwappablePcmSource.swapSource]).
     *
     * Production primitive for queue.T14 immediate cuts. Used for DSD-domain
     * (DoP / DSD Native) transport-continuous skip sessions.
     */
    fun swapSource(newSource: DsdByteReader) {
        cancelPendingSwap()
        val old = current.getAndSet(newSource)
        old.close()
    }

    /**
     * Stage a deferred source swap. The current source continues to drain;
     * when it exhausts, the pending source auto-commits.
     *
     * §PS1: single pending slot. If a pending source already exists,
     * it is closed and replaced.
     *
     * §PS2: targetFrames is NOT extended here — only on commit.
     *
     * §TR6(a) preventive guard: [expectedGeneration] and [generationFn] are required.
     * At commit time, if `generationFn() != expectedGeneration` the swap is discarded
     * before the physical source pointer advances — closing the split-brain window.
     * The [onStaleGenDiscard] callback (optional) fires outside the lock on discard.
     *
     * @param newSource the next track's DSD byte reader (same transport regime).
     *        Typically a [BufferedDsdByteReader] from a freshly built pipeline.
     * @param newDurationFrames the next track's total duration in session-domain frames
     * @param expectedGeneration the generation at SwapSource dispatch time (required)
     * @param generationFn live read of current coordinator generation (required)
     * @param onSwapCommitted callback invoked on the pacing thread at successful commit
     * @param onStaleGenDiscard optional callback invoked outside the lock on preventive discard
     */
    fun prepareSwap(
        newSource: DsdByteReader,
        newDurationFrames: Long,
        expectedGeneration: Long,
        generationFn: () -> Long,
        onSwapCommitted: ((Long) -> Unit)? = null,
        onStaleGenDiscard: (() -> Unit)? = null,
    ) {
        synchronized(pendingLock) {
            // §PS1: close existing pending if present (single slot)
            pendingSource?.close()
            pendingSource = newSource
            pendingDurationFrames = newDurationFrames
            pendingExpectedGeneration = expectedGeneration
            pendingGenerationFn = generationFn
            pendingOnStaleGenDiscard = onStaleGenDiscard
            if (onSwapCommitted != null) this.onSwapCommitted = onSwapCommitted
        }
    }

    /**
     * PRODUCER-THREAD CROSSING MODE. The DSD-to-PCM engine pipeline puts this
     * swappable BENEATH its one [DsdToPcmSource]: the decimator reads this reader, and a same-format gapless join
     * switches the bytes under it without touching it. The deferred-swap machinery above (the pending slot,
     * [prepareSwap], the auto-commit at an exhausted read, [onSwapCommitted]) belongs to the pacing-thread DoP and
     * native lanes and is NOT used in this mode: no source is ever staged here, so an exhausted read commits nothing
     * and the decimator sees the track's end as the zero-byte read it is.
     *
     * [crossTo] is called ONLY by the producer thread that reads this reader (so it never races [readBytes]), and only
     * once the staged [DsdContinuationTicket] has crossed (its state machine owns the cancel-refused-after-crossing
     * rule and the generation guard). [next] already carries the first chunk the prewarm pre-read. The outgoing
     * reader is exhausted; it is closed here. The decimator is not reset, flushed or told.
     *
     * Extending this class (rather than a sibling) is deliberate and additive: it adds one method and changes no
     * existing behaviour, so the DoP contract above is untouched.
     */
    fun crossTo(next: DsdByteReader) {
        val old = current.getAndSet(next)
        try {
            old.close()
        } catch (e: Exception) {
            Log.w(TAG, "crossTo: closing the outgoing reader threw; continuing on the incoming one", e)
        }
    }

    /**
     * Cooperative cancellation forwarder.
     *
     * Forwards to BOTH `current.get().cancel()` and `pendingSource?.cancel()` so
     * that an in-flight decode on the current source AND a staged-but-uncommitted
     * pending source both observe the cancel signal. The production pacing-loop
     * call chain holds this wrapper, not the raw `DsdByteSource` — without this
     * override, the underlying `DstDecodingDsdByteSource.cancel()` is unreachable
     * polymorphically through the `DsdByteReader` surface.
     */
    override fun cancel() {
        current.get().cancel()
        synchronized(pendingLock) {
            pendingSource?.cancel()
        }
    }

    /**
     * Cancel a staged swap. Closes and clears the pending source.
     * No frame accounting to unwind (§PS2 — extend on commit only).
     *
     * [onSwapCommitted] is intentionally NOT cleared here (L3 contract):
     * the engine re-registers the callback on each [prepareSwap] call.
     * The callback is only consumed (cleared) by [tryCommitPending] on commit.
     *
     * [pendingExpectedGeneration], [pendingGenerationFn], and [pendingOnStaleGenDiscard]
     * ARE cleared here: they are bound to the specific in-flight pending request and
     * are moot once that request is cancelled.
     *
     * Safe to call when no swap is pending (no-op).
     */
    fun cancelPendingSwap() {
        synchronized(pendingLock) {
            pendingSource?.close()
            pendingSource = null
            pendingDurationFrames = 0L
            pendingExpectedGeneration = -1L
            pendingGenerationFn = null
            pendingOnStaleGenDiscard = null
        }
    }

    /**
     * Seek the current source. Delegates to the inner [DsdByteSource.seekTo].
     */
    override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
        return current.get().seekTo(dsdByteOffsetPerChannel)
    }

    /** §SC6: Clear buffer EOS on current source. */
    fun clearBufferEos() {
        (current.get() as? BufferedDsdByteReader)?.clearBufferEos()
    }

    /**
     * Close this source. Cancels any pending swap, then closes current.
     *
     * Precondition: must be called only after the pacing loop has stopped.
     * If the pacing thread is in [readBytes] concurrently, a race between
     * [tryCommitPending] and [close] can produce a read-after-close.
     */
    override fun close() {
        cancelPendingSwap()
        current.get().close()
    }

    private companion object {
        private const val TAG = "SwappableDsdByteSource"
    }
}

/**
 * Common read contract for DSD byte sources.
 * Both [DsdByteSource] and [SwappableDsdByteSource] implement this,
 * allowing assemblers to accept either without knowing which one.
 */
interface DsdByteReader {
    val channelCount: Int
    val dsdRateHz: Long
    val dsdRate: DsdRate?
    val isExhausted: Boolean
    val isSeekable: Boolean
    /**
     * Reads up to [bytesPerChannel] DSD bytes per channel into [output], planar.
     *
     * PLANAR STRIDE CONTRACT: the layout is `[ch0 n bytes][ch1 n bytes]...` where `n` is the RETURNED count. The
     * per-channel stride EQUALS the returned count, NOT the requested [bytesPerChannel]: a short read (the final
     * read of a stream) is laid out at its own count, so channel `c` begins at `c * n`. A caller that decodes
     * channels at `c * n` is therefore correct for every return, full or short. Returns 0 at end of stream. A
     * buffering reader (one that fills from a producer) may also return 0 while starved with [isExhausted] false;
     * a caller that must tell the two apart checks [isExhausted] after a 0.
     */
    fun readBytes(output: ByteArray, bytesPerChannel: Int): Int
    fun seekTo(dsdByteOffsetPerChannel: Long): Long
    fun close()

    /**
     * Cooperative cancellation. Default no-op so existing
     * implementors (raw `DsdByteSource`, `BufferedDsdByteReader`, the WavPack
     * decoding source) inherit a no-op without source-breaking changes. The
     * production pacing-loop chain holds [DsdByteReader] through
     * [SwappableDsdByteSource]; the wrapper's override is the load-bearing
     * forward.
     *
     * JOIN CONTRACT: a reader staged as a join ticket must unblock a blocked [readBytes] on
     * [cancel] (and must not be closed under that read: the ticket closes it after the read returns). Only the HTTP
     * reader can block; the local readers do not.
     */
    fun cancel() { /* no-op default */ }
}
