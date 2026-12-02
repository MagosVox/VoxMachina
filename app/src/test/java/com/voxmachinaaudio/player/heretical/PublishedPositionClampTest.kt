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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.audio.diagnostics.PacingDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalMediaSyncProjection
import com.voxmachinaaudio.player.heretical.session.HereticalSessionSnapshot
import com.voxmachinaaudio.player.heretical.session.HereticalSessionState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of the Anchored Ceiling G2 (P1-3): the PUBLISHED position never runs past the duration while the room's decay plays out, on both lanes, at the clamp seams.
 * Engine: PacingDiagnostics.trackDeployedFrames (what the view model publishes). Heretical: HereticalMediaSyncProjection.update.
 */
class PublishedPositionClampTest {

    private fun pacing(position: Long, depth: Long, duration: Long) = PacingDiagnostics(
        framesEmitted = position, targetFrames = duration, elapsedMs = 0, framesPerChunk = 256, driftNs = 0, peakDriftNs = 0, peakPositiveDriftNs = 0,
        positiveDriftOver250usCount = 0, positiveDriftOver500usCount = 0, positiveDriftOver1msCount = 0, positiveDriftOver2msCount = 0,
        lateChunkCount = 0, emptyReadCount = 0, firstFrameArrivalMs = null, preRollFrames = 0, sessionThreadPriority = 0, wakeLockHeld = false,
        trackPositionFrames = position, trackDurationFrames = duration, pipelineDepthFrames = depth,
    )

    /**
     * TA1 (what tested): engine lane. Duration 100,000 frames: position 232,095 (duration + a 132,095-frame decay), depth 0 -> 100,000; position 100,000 -> 100,000; position 50,000 depth 1,000 -> 49,000
     *   (mid-track untouched: position - depth); position 100,500 depth 1,000 -> 99,500 (below duration, unclamped); position 232,095 with duration 0 (unknown) -> 232,095 (no clamp without a duration);
     *   the frame accounting trackPositionFrames stays 232,095 (not clamped).
     * TA2 (user-observable): during the room's ring-out the seek bar rests at the end instead of running past it. TA3: campaign section 15 P1-3.
     */
    @Test
    fun `engine deployed position is clamped at the duration`() {
        assertEquals(100_000L, pacing(232_095, 0, 100_000).trackDeployedFrames)
        assertEquals(100_000L, pacing(100_000, 0, 100_000).trackDeployedFrames)
        assertEquals(49_000L, pacing(50_000, 1_000, 100_000).trackDeployedFrames)
        assertEquals(99_500L, pacing(100_500, 1_000, 100_000).trackDeployedFrames)
        assertEquals(232_095L, pacing(232_095, 0, 0).trackDeployedFrames)
        assertEquals(232_095L, pacing(232_095, 0, 100_000).trackPositionFrames)
    }

    private class Queue(val dur: Long) : HereticalQueueSource {
        override val currentTrackUri: String? = "u"
        override val currentTrackTitle: String? = "t"
        override val currentTrackArtist: String? = "a"
        override val currentTrackAlbumArtUri: String? = null
        override val currentTrackDurationMs: Long = dur
        override fun advance() {}
        override fun previous() {}
    }

    /**
     * TA1 (what tested): heretical lane at 48,000 Hz. Probed duration 10,000 ms: a snapshot at 960,000 frames (20,000 ms, past the end by the decay) publishes positionMs 10,000; at 240,000 frames (5,000 ms)
     *   publishes 5,000; at exactly 480,000 frames publishes 10,000. With no probed duration the queue's 8,000 ms is the effective one: 960,000 frames -> 8,000. With the duration unknown (-1 and -1) the position
     *   is unclamped: 960,000 frames -> 20,000.
     * TA2 / TA3: as above; section 15 P1-3, both lanes.
     */
    @Test
    fun `heretical published position is clamped at the effective duration`() {
        fun pos(frames: Long, probed: Long, queueDur: Long): Long {
            val p = HereticalMediaSyncProjection(Queue(queueDur))
            p.update(HereticalSessionSnapshot(frames, 0, HereticalSessionState.PLAYING), 48_000, probed)
            return p.state.value.positionMs
        }
        assertEquals(10_000L, pos(960_000, 10_000, -1))
        assertEquals(5_000L, pos(240_000, 10_000, -1))
        assertEquals(10_000L, pos(480_000, 10_000, -1))
        assertEquals(8_000L, pos(960_000, -1, 8_000))
        assertEquals(20_000L, pos(960_000, -1, -1))
    }
}
