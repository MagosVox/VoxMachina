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

package com.voxmachinaaudio.player.audio.luminous

import com.voxmachinaaudio.player.audio.NativeLuminousBridge
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Where the reader gets its bytes: the native ring in production, a modelled ring in the JVM test. */
internal fun interface LuminousRingSource {
    /**
     * Fill [buffer] (direct, LITTLE_ENDIAN, position 0) with the copy-out header and the entries at or after [seq].
     * Returns the entry count, or a negative value on refusal.
     */
    fun copySince(seq: Long, buffer: ByteBuffer): Int
}

/** The production source: the native seqlock read. */
internal object NativeLuminousRingSource : LuminousRingSource {
    override fun copySince(seq: Long, buffer: ByteBuffer): Int {
        NativeLuminousBridge.ensureLoaded()
        return NativeLuminousBridge.nativeCopySince(seq, buffer)
    }
}

/**
 * The Kotlin reader facade of the Luminous ring.
 *
 * Lives outside `ui/` and is exposed through the view model (`PlaybackViewModel.luminousReader`); one surface at a time polls it:
 * the Luminous stage (`ui/components/LuminousStage.kt`) in LUMINOUS, and outside LUMINOUS and the embedded pane the
 * Player Visualizer (`ui/components/SoundingLine.kt`), only when its toggle is on. Call [poll] once per UI frame. Each poll:
 *  1. does the native seqlock read into one Kotlin-owned direct buffer (no per-frame allocation) and renews the
 *     producer's 500 ms lease;
 *  2. drops any entry that does not belong to the ring's current epoch (a reader never draws across an epoch);
 *  3. advances the monotonic [LuminousContentClock] against the route's heard-position estimate (the discard poll after
 *     [reset] delivers no entries and no presentation: it only takes the cursor to the ring's head).
 *
 * The returned [Frame] is a reused view valid until the next [poll]. Not thread-safe: one thread polls.
 */
internal class LuminousRingReader(
    private val source: LuminousRingSource = NativeLuminousRingSource,
    maxEntriesPerPoll: Int = DEFAULT_MAX_ENTRIES_PER_POLL,
    private val clock: LuminousContentClock = LuminousContentClock(),
) {
    private val buffer: ByteBuffer = ByteBuffer
        .allocateDirect(LuminousRingFormat.HEADER_BYTES + maxEntriesPerPoll * LuminousRingFormat.ENTRY_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN)

    private var nextSeq: Long = 0L
    private var lastEpoch: Int = Int.MIN_VALUE
    private var linkFailed: Boolean = false
    private var discardNext: Boolean = false

    /** The reused view over the latest poll. */
    val frame: Frame = Frame()

    /**
     * Forget the cursor and the clock (e.g. when the stage is torn down and rebuilt), and make the next poll that reads
     * the ring a DISCARD: it makes the native call as usual (so on a cold ring it is the arming call itself), moves the
     * cursor to the ring's head, and delivers no entries and no presentation. Whatever a ring already armed by another
     * surface holds is a backlog that predates this reader, as the arming call's is (the ring's "no stale backlog").
     */
    fun reset() {
        discardNext = true
        linkFailed = false
        nextSeq = 0L
        lastEpoch = Int.MIN_VALUE
        clock.reset()
    }

    /**
     * Read the ring and place the content clock at [nowNs] (System.nanoTime).
     * [Frame.ok] is false when the native read refused or the format version does not match; the frame is then empty.
     */
    fun poll(nowNs: Long = System.nanoTime()): Frame {
        val f = frame
        if (linkFailed) {            // the library never loaded: the stage draws nothing, and nothing is retried
            f.setEmpty()
            return f
        }
        buffer.clear()
        // The fault guard: a native fault or refusal yields an EMPTY frame and never reaches the UI.
        // The JNI side already fences C++ exceptions; this catches the managed side (a refused call, a library that
        // will not link), so a stage frame can never crash the screen.
        val n = try {
            source.copySince(nextSeq, buffer)
        } catch (_: LinkageError) {
            linkFailed = true
            -1
        } catch (_: RuntimeException) {
            -1
        }
        if (n < 0 || buffer.getInt(LuminousRingFormat.H_VERSION) != LuminousRingFormat.FORMAT_VERSION) {
            f.setEmpty()
            return f
        }

        val epoch = buffer.getInt(LuminousRingFormat.H_EPOCH)
        val flags = buffer.getInt(LuminousRingFormat.H_FLAGS)
        // The discard (see [reset]): the cursor goes to the head this call observed, not to the end of what it copied
        // (a buffer smaller than the backlog would leave the cursor inside it); the copied entries, the lap this call
        // may have reported and the presentation are dropped. The cold ring's arming call reports the same: nothing.
        val discard = discardNext
        discardNext = false
        nextSeq = buffer.getLong(if (discard) LuminousRingFormat.H_HEAD_SEQ else LuminousRingFormat.H_NEXT_SEQ)

        // Entries are in time order and the epoch is monotone: the current epoch's entries are a suffix.
        var first = if (discard) n else 0
        while (first < n && entryEpochAt(first) != epoch) first++

        val pres: LuminousContentClock.Presentation? =
            if (!discard && flags and LuminousRingFormat.COPY_PRESENTATION_VALID != 0) {
                LuminousContentClock.Presentation(
                    epoch = buffer.getInt(LuminousRingFormat.H_PRES_EPOCH),
                    kind = buffer.get(LuminousRingFormat.H_PRES_KIND).toInt() and 0xFF,
                    playing = buffer.get(LuminousRingFormat.H_PRES_PLAYING).toInt() != 0,
                    stampsPerSecond = buffer.getInt(LuminousRingFormat.H_PRES_SPS).toLong() and 0xFFFFFFFFL,
                    heardStamp = buffer.getLong(LuminousRingFormat.H_PRES_HEARD_STAMP),
                    atNs = buffer.getLong(LuminousRingFormat.H_PRES_AT_NS),
                )
            } else {
                null
            }
        val owned = flags and LuminousRingFormat.COPY_OWNED != 0
        val contentStamp = clock.advance(nowNs, epoch, pres)

        f.set(
            buffer = buffer,
            epoch = epoch,
            epochChanged = epoch != lastEpoch,
            lapped = !discard && flags and LuminousRingFormat.COPY_LAPPED != 0,
            owned = owned,
            firstEntry = first,
            entryCount = n - first,
            route = buffer.getInt(LuminousRingFormat.H_OWNER_ROUTE),
            playing = pres?.playing ?: false,
            stampsPerSecond = pres?.stampsPerSecond ?: 0L,
            presentationKind = pres?.kind ?: LuminousRingFormat.PRESENTATION_NONE,
            contentStamp = contentStamp,
        )
        lastEpoch = epoch
        return f
    }

    private fun entryEpochAt(i: Int): Int =
        buffer.getInt(LuminousRingFormat.HEADER_BYTES + i * LuminousRingFormat.ENTRY_BYTES + LuminousRingFormat.E_EPOCH)

    /**
     * A view over one poll. Entry accessors take an index in `0 until entryCount` and read the reader's direct
     * buffer in place (no allocation). Valid until the next [LuminousRingReader.poll].
     */
    class Frame internal constructor() {
        private var buf: ByteBuffer? = null
        private var base = 0

        /** False when the native read refused or the format version mismatched. */
        var ok: Boolean = false
            private set

        /** The ring's current epoch. */
        var epoch: Int = 0
            private set

        /** The epoch differs from the previous poll's: clear any history the consumer keeps. */
        var epochChanged: Boolean = false
            private set

        /** The reader fell behind (or ahead of) the ring and resumed near its head: there is a gap. */
        var lapped: Boolean = false
            private set

        /** A producer owns the ring. False means nothing is playing through a tapped route. */
        var owned: Boolean = false
            private set

        /** Entries of the CURRENT epoch new since the previous poll. */
        var entryCount: Int = 0
            private set

        /** The owning route (LuminousRingFormat.ROUTE_*). */
        var route: Int = 0
            private set

        /** The route reports playing (false while paused or unplaced). */
        var playing: Boolean = false
            private set

        /** Stamp units per second of the route's domain (frames per second on the Android routes). */
        var stampsPerSecond: Long = 0L
            private set

        /** LuminousRingFormat.PRESENTATION_*: the true timestamp, the head/frames-read fallback, or none. */
        var presentationKind: Int = 0
            private set

        /** The monotonic content clock in stamp units; NaN until the route is placed in this epoch. */
        var contentStamp: Double = Double.NaN
            private set

        internal fun setEmpty() {
            ok = false
            buf = null
            entryCount = 0
            owned = false
            playing = false
            epochChanged = false
            lapped = false
            presentationKind = 0
            contentStamp = Double.NaN
        }

        @Suppress("LongParameterList")
        internal fun set(
            buffer: ByteBuffer,
            epoch: Int,
            epochChanged: Boolean,
            lapped: Boolean,
            owned: Boolean,
            firstEntry: Int,
            entryCount: Int,
            route: Int,
            playing: Boolean,
            stampsPerSecond: Long,
            presentationKind: Int,
            contentStamp: Double,
        ) {
            this.ok = true
            this.buf = buffer
            this.base = LuminousRingFormat.HEADER_BYTES + firstEntry * LuminousRingFormat.ENTRY_BYTES
            this.epoch = epoch
            this.epochChanged = epochChanged
            this.lapped = lapped
            this.owned = owned
            this.entryCount = entryCount
            this.route = route
            this.playing = playing
            this.stampsPerSecond = stampsPerSecond
            this.presentationKind = presentationKind
            this.contentStamp = contentStamp
        }

        private fun off(i: Int, field: Int): Int {
            require(i in 0 until entryCount) { "entry $i out of 0 until $entryCount" }
            return base + i * LuminousRingFormat.ENTRY_BYTES + field
        }

        private fun info(i: Int): Int = buf!!.getInt(off(i, LuminousRingFormat.E_INFO))

        fun entryRoute(i: Int): Int = info(i) and 0xFF
        fun entryFlags(i: Int): Int = (info(i) ushr 8) and 0xFF
        fun entryChannels(i: Int): Int = (info(i) ushr 16) and 0xFF
        fun entryMode(i: Int): Int = (info(i) ushr 24) and 0xFF
        fun entryEpoch(i: Int): Int = buf!!.getInt(off(i, LuminousRingFormat.E_EPOCH))

        /** The cursor of the slice's first unit, in the route's stamp domain. */
        fun stamp(i: Int): Long = buf!!.getLong(off(i, LuminousRingFormat.E_STAMP))
        fun span(i: Int): Int = buf!!.getInt(off(i, LuminousRingFormat.E_SPAN))

        /** One past the slice's last unit: `stamp + span`. Visible once `endStamp <= contentStamp`. */
        fun endStamp(i: Int): Long = stamp(i) + span(i)
        fun minL(i: Int): Float = buf!!.getFloat(off(i, LuminousRingFormat.E_MIN_L))
        fun maxL(i: Int): Float = buf!!.getFloat(off(i, LuminousRingFormat.E_MAX_L))
        fun minR(i: Int): Float = buf!!.getFloat(off(i, LuminousRingFormat.E_MIN_R))
        fun maxR(i: Int): Float = buf!!.getFloat(off(i, LuminousRingFormat.E_MAX_R))

        /** Additive sums: add over any window, divide by the window's total frames, sqrt for the RMS. */
        fun sumSqL(i: Int): Float = buf!!.getFloat(off(i, LuminousRingFormat.E_SUMSQ_L))
        fun sumSqR(i: Int): Float = buf!!.getFloat(off(i, LuminousRingFormat.E_SUMSQ_R))
        fun sumSqSide(i: Int): Float = buf!!.getFloat(off(i, LuminousRingFormat.E_SUMSQ_SIDE))
        fun zeroCrossings(i: Int): Int = buf!!.getInt(off(i, LuminousRingFormat.E_ZERO_CROSS))
        fun fullScaleCount(i: Int): Int = buf!!.getInt(off(i, LuminousRingFormat.E_FULL_SCALE_COUNT))
        fun dsdMeta(i: Int): Int = buf!!.getInt(off(i, LuminousRingFormat.E_DSD_META))
        fun isPartial(i: Int): Boolean = entryFlags(i) and LuminousRingFormat.FLAG_PARTIAL != 0

        /** Any full-scale code on either channel in this slice. */
        fun hasFullScale(i: Int): Boolean =
            entryFlags(i) and (
                LuminousRingFormat.FLAG_FS_POS_L or LuminousRingFormat.FLAG_FS_NEG_L or
                    LuminousRingFormat.FLAG_FS_POS_R or LuminousRingFormat.FLAG_FS_NEG_R
                ) != 0
    }

    companion object {
        /** 8000 points/s: a 120 Hz poll sees ~67 new entries; 512 covers a 64 ms stall (32 KiB buffer). */
        const val DEFAULT_MAX_ENTRIES_PER_POLL = 512
    }
}
