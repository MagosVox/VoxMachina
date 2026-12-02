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

import java.util.concurrent.atomic.AtomicReference

/**
 * The format key of a same-format gapless DSD-to-PCM join: the incoming track
 * continues the outgoing track's ONE decimator only when it agrees on the DSD rate and the channel count (the
 * decimator's plan and planes). Bit order and the DSDIFF channel order are NOT keys: a per-track reader adapter
 * ([CanonicalDsdByteReader]) hands the decimator canonical planes whatever the neighbours' containers are.
 */
data class DsdJoinKey(val dsdRateHz: Long, val channelCount: Int)

/**
 * The staged continuation of a same-format gapless join: the incoming track's canonicalised, opened, positioned and
 * PRIMED byte reader (its first chunk was pre-read by the join prewarm, on the prewarm's own thread, and rides inside
 * the reader: [primedDsdReader]), riding from the bridge (which stages it) to the outgoing track's decimator producer
 * (which crosses to it) and to the consumer-side swappable (which commits it at the ring marker). The ticket's own
 * [monitor] is the single linearization point between the producer's crossing and any cancellation: once a ticket is
 * [State.CROSSED] it can no longer be cancelled.
 *
 * It carries no duration, no generation and no callbacks of its own: those live in the swappable's existing pending
 * mechanism ([com.voxmachinaaudio.player.audio.source.SwappablePcmSource.stageContinuation] stores them in the
 * same fields a deferred swap uses), and [crossGuard] is how the producer asks it, at the crossing, whether the staged
 * request is still current. A guard that says no, or a ticket never staged in a swappable, fails closed.
 *
 * STATES: [State.STAGED] (uncrossed, always primed) -> [State.CROSSED] (the producer, at the crossing) and
 * [State.STAGED] -> [State.DEAD] ([cancel] from the engine side or the host, [abandon] from the host or the consumer, or
 * a stale guard at the crossing); a CROSSED ticket becomes DEAD only by [abandon]. After the consumer commits, the
 * swappable simply lets the ticket go: nothing reads it again.
 *
 * OWNERSHIP of [reader]: the ticket owns it until the crossing; the crossing hands it to the decimator's
 * [SwappableDsdByteSource], whose owner closes it with the pipeline. Every uncrossed terminal state closes it here. No
 * thread reads the reader while it is uncrossed (A's producer never reads B before the cross), so a close never lands
 * under a read.
 */
class DsdContinuationTicket(
    val reader: DsdByteReader,
    val key: DsdJoinKey,
    private val crossGuard: () -> Boolean,
) {
    enum class State { STAGED, CROSSED, DEAD }

    /** The one monitor of this ticket. Lock order: any caller lock, then this; this class takes no other lock. */
    val monitor = Any()

    @Volatile
    var state: State = State.STAGED
        private set

    /** True from the crossing until the swappable lets the ticket go after the consumer's commit. */
    val isCrossed: Boolean get() = state == State.CROSSED

    /** True while the ticket is a verdict in hand: staged and able to cross, or already crossed. One volatile read. */
    val isLive: Boolean get() = state != State.DEAD

    /**
     * Producer, at the crossing: STAGED -> CROSSED and the (primed) reader the decimator's swappable must switch to.
     * Null, with the ticket DEAD and its reader closed, when [crossGuard] says the staged request is no longer
     * current; null and untouched when the ticket is dead or already crossed.
     */
    fun cross(): DsdByteReader? = synchronized(monitor) {
        if (state != State.STAGED) return@synchronized null
        if (!crossGuard()) {
            state = State.DEAD
            closeReader()
            return@synchronized null
        }
        state = State.CROSSED
        reader
    }

    /**
     * Cancel an uncrossed ticket (STAGED -> DEAD, reader closed unless [closeTheReader] is false: the caller withdraws a
     * ticket the producer never saw and still owns the reader). False - REFUSED - once the ticket has crossed: the bytes
     * are already running through the one decimator and the caller takes the restart-cold route. A ticket already DEAD
     * is cancelled (true).
     */
    fun cancel(closeTheReader: Boolean = true): Boolean = synchronized(monitor) {
        when (state) {
            State.CROSSED -> false
            State.DEAD -> true
            State.STAGED -> {
                state = State.DEAD
                if (closeTheReader) closeReader()
                true
            }
        }
    }

    /**
     * The ticket will never commit (the live source was replaced, or the outgoing ring is exhausted without a
     * crossing). STAGED -> DEAD and the reader closed; CROSSED -> DEAD without closing (the crossing source owns the
     * reader); a DEAD ticket is left alone.
     */
    fun abandon() {
        synchronized(monitor) {
            when (state) {
                State.STAGED -> {
                    state = State.DEAD
                    closeReader()
                }
                State.CROSSED -> state = State.DEAD
                State.DEAD -> Unit
            }
        }
    }

    private fun closeReader() {
        try {
            reader.close()
        } catch (_: Exception) {
            // The ticket is already dead or cancelled; a reader that cannot close has nothing more to report here.
        }
    }
}

/**
 * Pre-read [reader]'s first decoder chunk and return it as a reader that serves that chunk first ([PrimedDsdByteReader]),
 * or null when the read failed or the reader was already at its end (the caller closes [reader]). This is the join
 * prewarm's step, run on the PREWARM thread, so a join ticket is staged primed and A's producer never reads B before
 * the cross: a read that blocks (an HTTP stall, or a content-provider read - SAF, cloud, NAS - whose
 * [DsdByteReader.cancel] is a no-op) stalls only the prewarm. There is NO timeout: the prewarm guard's close on a supersede or cancel is the only release, and a read that ignores close can park that prewarm thread; A is still whole through the derived END, and B cold-starts.
 */
internal fun primedDsdReader(reader: DsdByteReader): DsdByteReader? {
    val chunk = DsdToPcmSource.readChunkBytesPerChannel
    val buffer = ByteArray(chunk * reader.channelCount)
    val n = try {
        reader.readBytes(buffer, chunk)
    } catch (_: Exception) {
        -1
    }
    return if (n > 0) PrimedDsdByteReader(reader, buffer, n) else null
}

/**
 * [inner] with its first chunk already read: serves the primed chunk (planar, stride = its count) on the first
 * [readBytes], then reads through. The join prewarm pre-reads the incoming track's first chunk BEFORE it builds the
 * join payload, so a failure aborts the prewarm while the outgoing track is still intact. The first request must be at
 * least the primed count (the decimator's chunk is the size the pre-read used).
 */
internal class PrimedDsdByteReader(
    private val inner: DsdByteReader,
    private val primed: ByteArray,
    primedBytesPerChannel: Int,
) : DsdByteReader {

    private var primedCount = primedBytesPerChannel

    override val channelCount: Int get() = inner.channelCount
    override val dsdRateHz: Long get() = inner.dsdRateHz
    override val dsdRate: DsdRate? get() = inner.dsdRate
    override val isSeekable: Boolean get() = inner.isSeekable
    override val isExhausted: Boolean get() = primedCount == 0 && inner.isExhausted

    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
        if (primedCount == 0) return inner.readBytes(output, bytesPerChannel)
        val n = primedCount
        check(bytesPerChannel >= n) { "primed chunk of $n bytes per channel exceeds the request of $bytesPerChannel" }
        System.arraycopy(primed, 0, output, 0, n * inner.channelCount)
        primedCount = 0
        return n
    }

    override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
        primedCount = 0
        return inner.seekTo(dsdByteOffsetPerChannel)
    }

    override fun close() = inner.close()

    override fun cancel() = inner.cancel()
}

/**
 * The producer side of a join: owned by the outgoing track's [BufferedDsdPcmPipeline] producer thread together with
 * its ONE [DsdToPcmSource] and the [SwappableDsdByteSource] beneath it. It holds the single staging slot, crosses the
 * staged (already primed) [DsdContinuationTicket], carries the HOLD's verdict ([declareNoSuccessor]), and fails closed
 * once the pipeline is terminal or has ended its HOLD.
 *
 * Staging ([stage]) and [declareNoSuccessor] come from the bridge thread; crossing and [closeToStaging] from the
 * producer thread. The slot's open-or-closed decision (stage, [declareNoSuccessor], [closeToStaging], [reopen]) is made
 * under [gate], so a refused [stage] never leaves its ticket in the slot for the producer to close: the caller keeps an
 * untouched reader for the legacy fallback. The ticket's own state is inside its monitor.
 *
 * THE VERDICT. A QUEUE session's host awaits it: its HOLD ends only on a staged ticket that crosses or on
 * [declareNoSuccessor] (and on a seek or a stop). A NON-QUEUE session's host is built [declaredNoSuccessor]: there is no
 * bridge to decide, so its HOLD ends at the track's end in a flush and end of stream, which is the output of a HOLD that
 * had nothing staged (the tail whole).
 *
 * THE SEEK VETO (CC2). From the moment a seek cancels the continuation until the producer has applied that seek, no
 * ticket may cross: [vetoForSeek] raises the no-successor veto (killing any uncrossed ticket, primed or not) and returns
 * the veto's STAMP (its count). The stamp travels with the seek it belongs to, as one atomic pair with the seek target
 * (the session's pending seek request), and the pacing loop arms it ([armSeekStamp]) around the request it claims.
 * [postSeek] (made under [gate] together with the post of the pending seek) records that the posted seek COVERS the armed
 * stamp, and so every earlier one: covered = max(covered, stamp). [reopen] voids the veto only when no veto is raised
 * beyond what the seeks POSTED so far cover (posted, not applied: a [reopen] between a later seek's post and its
 * application may void that seek's veto, but the later seek is then pending at the producer, whose HOLD checks the
 * pending seek before any cross, so no ticket can cross in that window). A later seek's veto therefore survives an earlier seek's [reopen] (its
 * stamp is above the earlier seek's), coalesced seeks carry the latest stamp, and a veto whose seek never arrived is
 * covered by the next stamped seek. A seek with no veto (an adopt-time or internal seek) carries stamp 0 and covers
 * nothing new.
 *
 * The host is paired with a `holdPermitted` [DsdToPcmSource] by [BufferedDsdPcmPipeline.wrap], which checks both sides.
 */
class DsdJoinHost(
    val key: DsdJoinKey,
    internal val source: DsdToPcmSource,
    private val crossing: SwappableDsdByteSource,
    private val declaredNoSuccessor: Boolean = false,
) {
    private val slot = AtomicReference<DsdContinuationTicket?>(null)

    /** Serialises the slot's open/closed decisions (see the class KDoc). Lock order: this, then a ticket's monitor. */
    private val gate = Any()

    @Volatile
    private var closed = false

    @Volatile
    private var noSuccessor = declaredNoSuccessor

    /** Seek vetoes raised so far, and the highest stamp a posted seek covers (both under [gate]). */
    private var seekVetoes = 0L
    private var seekVetoesCovered = 0L

    /** The stamp of the seek request being posted, armed by the pacing thread that posts it (0: none). */
    @Volatile
    private var armedSeekStamp = 0L

    /** True from the producer's HOLD verdict (cross or end) until the first frames after it are written. */
    @Volatile
    private var resolutionUnwritten = false

    /** True once the pipeline is terminal, stopped or its HOLD ended in a flush: no continuation can be staged. */
    val isClosed: Boolean get() = closed

    /** True while a continuation can still be staged: the host is open and no no-successor verdict has been declared. */
    val acceptsContinuation: Boolean get() = !closed && !noSuccessor

    /**
     * True while the HOLD waits for the bridge: the source HOLDs at its track's end, the host is open, no no-successor
     * verdict has been declared and NO live ticket is staged. A ticket staged (always primed) or already crossed is a
     * verdict in flight, not a wait. Derived live from the facts, never latched: it is what the pacing loop reads to
     * leave emission for the unfused drain-wait, and what the coordinator's pacing tick reads to raise the derived END.
     * A host built [declaredNoSuccessor] never awaits.
     */
    val isAwaitingVerdict: Boolean
        get() = !closed && !noSuccessor && source.isHolding && !hasLiveTicket()

    /**
     * True while a HOLD's verdict is landing and its first frames are not yet in the ring: the hold is still held with the
     * verdict in hand (a staged ticket crossing, or the end declared and the producer about to flush), or the producer
     * has resolved it (crossed or ended) and has not yet written the first frames after. The pacing loop lights no stall
     * glow through it; the fuse still counts. A host still awaiting its verdict is not resolving.
     */
    val isResolving: Boolean
        get() = resolutionUnwritten || (source.isHolding && !isAwaitingVerdict)

    /** A staged ticket able to cross (or crossed, in the instant before the slot is released); a dead one may linger. */
    private fun hasLiveTicket(): Boolean = slot.get()?.isLive == true

    /** True when the outgoing track has played past the join floor (its trim plus one chunk): it is not a stub that cannot cross. */
    val floorReached: Boolean get() = source.deliveredFrames >= source.joinFloorFrames

    /** The currently staged ticket, if any (any state). */
    fun staged(): DsdContinuationTicket? = slot.get()

    /**
     * Stage [ticket]. False - FAIL CLOSED - when the host is closed, a no-successor verdict was declared (a seek veto
     * included), the key differs, or a live ticket already occupies the slot (the caller cancels that one first). A dead
     * ticket in the slot is replaced. The decision and the publication are one step under [gate], so a false return has
     * touched nothing: the ticket is not in the slot and its reader was never closed by this host.
     */
    fun stage(ticket: DsdContinuationTicket): Boolean = synchronized(gate) {
        if (!acceptsContinuation || ticket.key != key) return@synchronized false
        val current = slot.get()
        if (current != null && current.state != DsdContinuationTicket.State.DEAD) return@synchronized false
        slot.set(ticket)
        true
    }

    /**
     * The bridge's verdict that no continuation will come (a legacy or float swap staged over the live pipeline, or the
     * coordinator's derived END): the HOLD ends in a flush and end of stream, and staging is refused from here on. An
     * UNCROSSED staged ticket is killed with it, primed or not (the verdict yields to no ticket: a crossed one is past
     * recall and keeps its route). Idempotent and thread-safe; void only at the next seek ([reopen]), when the track
     * reaches its end afresh.
     */
    fun declareNoSuccessor() {
        synchronized(gate) {
            noSuccessor = true
            slot.get()?.cancel()
        }
    }

    /**
     * The derived END (the coordinator's timely END, via `QueueEventBridge.endLiveDsdHoldIfAwaiting`, and the session's
     * one backstop, the Phase 2 empty-reservoir declaration in `PacedStreamingSession`): the awaiting check and the
     * declaration are ONE step under [gate], so a ticket staged between the two cannot be killed by a stale END. The END
     * yields to any live (staged or crossed) ticket. True when it declared.
     */
    fun declareEndIfAwaiting(): Boolean = synchronized(gate) {
        if (!isAwaitingVerdict) return@synchronized false
        noSuccessor = true
        true
    }

    /**
     * Raise the seek veto (call from the seek, before it cancels the continuation): the no-successor verdict is
     * declared, an uncrossed ticket is killed and staging is refused until the producer has applied the seek ([reopen]).
     * A ticket that already crossed is not touched; the caller's cancel is refused and takes the restart-cold route.
     * Returns the veto's stamp, which the caller must hand to the session together with the seek target.
     */
    fun vetoForSeek(): Long = synchronized(gate) {
        declareNoSuccessor()
        ++seekVetoes
    }

    /** The pacing thread arms the claimed seek's [stamp] just before it posts the request ([postSeek]), and disarms (0) after. */
    fun armSeekStamp(stamp: Long) {
        armedSeekStamp = stamp
    }

    /**
     * Post a seek request: [post] publishes the pending seek, and under the same [gate] hold the posted seek covers the
     * armed stamp (and every lower one): covered = max(covered, stamp). Vetoes above it belong to later seeks.
     */
    internal fun postSeek(post: () -> Unit) {
        synchronized(gate) {
            post()
            seekVetoesCovered = maxOf(seekVetoesCovered, armedSeekStamp)
        }
    }

    /** Producer: whether the HOLD ends now, in a flush: the no-successor verdict was declared (by the bridge, a seek veto, or at build). */
    fun holdMustEnd(): Boolean = noSuccessor

    /**
     * Producer, in a HOLD: cross to the staged ticket if it is live, the guard passes and the source can cross. On
     * success the decimator's reader has been switched, [DsdToPcmSource.crossHold] has recorded N_A, and the slot is
     * released (the consumer-side swappable holds the ticket from here). False leaves everything as it was (or the
     * ticket DEAD, when the guard refused).
     */
    fun tryCross(): Boolean {
        val ticket = slot.get() ?: return false
        if (!source.holdCanCross()) return false
        val next = ticket.cross() ?: return false
        resolutionUnwritten = true  // before the source leaves its HOLD: the session never sees a gap between the two
        crossing.crossTo(next)
        source.crossHold()
        slot.compareAndSet(ticket, null)
        return true
    }

    /** Producer: the HOLD is about to end in a flush (call before [DsdToPcmSource.endHold]). */
    internal fun noteHoldEnding() {
        resolutionUnwritten = true
    }

    /** Producer: frames were written to the ring, or the stream ended; the verdict's first output is out. */
    internal fun noteOutputWritten() {
        if (resolutionUnwritten) resolutionUnwritten = false
    }

    /**
     * The host will stage no more (the HOLD ended in a flush, the thread is terminal, or the pipeline was stopped). Any
     * uncrossed staged ticket is cancelled - its reader closed - and the consumer resolves it to a cold start.
     */
    fun closeToStaging() {
        val ticket = synchronized(gate) {
            closed = true
            slot.get()
        } ?: return
        // Only an uncrossed ticket: a crossed one has left the slot, and its commit still awaits the ring marker.
        ticket.cancel()
    }

    /**
     * Producer: a seek restarted production on this pipeline, so a continuation can be staged again and the track
     * will reach its end afresh. The earlier no-successor verdict is void, unless a later seek's veto is still
     * outstanding (raised after the seek applied here was requested): then it stays until that seek is applied. A host
     * built [declaredNoSuccessor] returns to that verdict.
     */
    fun reopen() {
        synchronized(gate) {
            closed = false
            if (seekVetoes == seekVetoesCovered) noSuccessor = declaredNoSuccessor
        }
        resolutionUnwritten = false
    }
}
