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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.voxmachinaaudio.player.audio.luminous.LuminousRingFormat
import com.voxmachinaaudio.player.audio.luminous.LuminousRingReader

/**
 * The live feed of the Luminous ring as one surface sees it (its [reset] also clears [playing] and [live]): one poll of the view model's [reader] per frame, the [history] of points that poll appends, and the
 * picture derived from them (the heard count, the window, the flat line). It holds no look; the stage's ticker steps its
 * looks from what the feed exposes.
 *
 * A surface owns one feed, with its own [history] (capacity [LuminousPointHistory.DEFAULT_CAPACITY], never smaller: the
 * history must hold the route's write-ahead). The reader is shared and has one poller at a time: [poll] is called from
 * one frame callback, once a frame. Nothing is latched: every poll derives its picture from the frame and the engine's
 * playing truth.
 */
internal class LuminousFeed(
    private val reader: LuminousRingReader,
    val history: LuminousPointHistory,
    private val enginePlaying: State<() -> Boolean>,
) {
    /** The reader's reused frame: the latest [poll]'s view, valid until the next poll. */
    val frame: LuminousRingReader.Frame = reader.frame

    /** The engine's playing truth as read by the latest [poll]. */
    var playing = false
        private set

    /** The latest [poll] found the ring owned and the content clock placed while the engine plays: the thread is live. */
    var live = false
        private set

    /** The heard points the history holds, as of the latest [poll] that was live (held through a stall). */
    var heard = 0
        private set

    /** The points of the heard window to draw (at most [WINDOW_POINTS]); zero on the flat line. */
    var windowCount by mutableIntStateOf(0)
        private set

    /** The flat line: a paused or stopped engine, an unowned ring or an unplaced clock. */
    var drawLine by mutableStateOf(true)
        private set

    /** Forget the picture: the history and what was derived from it. The reader is the caller's to reset. */
    fun reset() {
        history.clear()
        heard = 0
        windowCount = 0
        drawLine = true
        playing = false
        live = false
    }

    /** Poll the reader at [frameNs], append the frame's points and derive the picture; the result is in the fields. */
    fun poll(frameNs: Long) {
        val frame = reader.poll(frameNs)
        val hadPoints = history.size > 0
        if (!frame.ok || !frame.owned || frame.epochChanged || frame.lapped) history.clear()
        // A history cleared (an epoch, a lap, a dead ring) is a new stream: the trails fade out by its clear count.
        if (hadPoints && history.size == 0) heard = 0
        if (frame.ok && frame.owned) {
            for (i in 0 until frame.entryCount) {
                if (frame.span(i) <= 0) continue
                appendPoint(frame, i)
            }
        }
        playing = enginePlaying.value()
        val placed = frame.ok && frame.owned && !frame.contentStamp.isNaN()
        // A paused or stopped engine, an unowned ring or an unplaced clock: the flat line. A playing engine whose
        // frame is not playing (a stall) holds the stalled window: the clock itself holds. The history keeps the
        // present window behind the clock; the trails are stamps of it, not history.
        live = placed && playing
        if (live) {
            heard = history.trimToWindow(frame.contentStamp, LuminousStrands.RETAIN_POINTS)
            windowCount = minOf(heard, WINDOW_POINTS)
            drawLine = false
        } else {
            windowCount = 0
            drawLine = true
        }
    }

    /**
     * One point of the frame into the history, with the full-scale FLAGS, the side energy, the zero crossings and the
     * mode beside its min and max. Both channels: the point spans the envelope of L and R; a
     * mono tap uses L.
     */
    private fun appendPoint(frame: LuminousRingReader.Frame, i: Int) {
        val flags = frame.entryFlags(i)
        val pos = if (flags and (LuminousRingFormat.FLAG_FS_POS_L or LuminousRingFormat.FLAG_FS_POS_R) != 0) 1 else 0
        val neg = if (flags and (LuminousRingFormat.FLAG_FS_NEG_L or LuminousRingFormat.FLAG_FS_NEG_R) != 0) 2 else 0
        val stereo = frame.entryChannels(i) >= 2
        history.append(
            frame.endStamp(i),
            if (stereo) minOf(frame.minL(i), frame.minR(i)) else frame.minL(i),
            if (stereo) maxOf(frame.maxL(i), frame.maxR(i)) else frame.maxL(i),
            frame.sumSqSide(i), frame.span(i), frame.zeroCrossings(i), pos or neg,
            frame.entryMode(i) == LuminousRingFormat.MODE_PCM,
        )
    }

    private companion object {
        const val WINDOW_POINTS = LuminousRingFormat.SCREEN_POINTS.toInt()
    }
}
