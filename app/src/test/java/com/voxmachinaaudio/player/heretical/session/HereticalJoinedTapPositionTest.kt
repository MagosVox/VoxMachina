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

import android.media.AudioFormat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** The native tap edge: every open answers a handle, every byte and float tap records the stream position it was stamped with. */
@Implements(className = "com.voxmachinaaudio.player.heretical.native.NativeLuminousBridge", isInAndroidSdk = false)
class StampRecordingProducer {
    companion object {
        val stamps = ArrayList<Long>()

        @JvmStatic
        @Implementation
        fun nativeProducerOpen(
            route: Int, sampleRateHz: Int, channelCount: Int, kind: Int, depthBits: Int, msbJustified: Boolean, originDepthBits: Int,
        ): Long = 7L

        @JvmStatic
        @Implementation
        fun nativeTapFloats(handle: Long, buf: FloatArray, offsetFloats: Int, frames: Int, cursorFrames: Long): Boolean {
            stamps += cursorFrames
            return true
        }

        @JvmStatic
        @Implementation
        fun nativeProducerClose(handle: Long) = Unit

        @JvmStatic
        @Implementation
        fun nativeProducerBumpEpoch(handle: Long) = Unit

        @JvmStatic
        @Implementation
        fun nativePublishPlacement(
            handle: Long, haveTimestamp: Boolean, tsFrame: Long, tsTimeNs: Long, haveFallback: Boolean, fallbackFrame: Long,
            playing: Boolean, nowNs: Long, writtenFrames: Long, playStartNs: Long,
        ): Boolean = true
    }
}

/**
 * The waveform's stream position on a float output whose tap is reopened because the song now heard has another source depth.
 *
 * DECLARED SEAMS: the real sink and tap over Robolectric's AudioTrack; the native producer is shadowed.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [ScriptedAudioTrack::class, StampRecordingProducer::class],
    instrumentedPackages = ["com.voxmachinaaudio.player.heretical.native"],
)
class HereticalJoinedTapPositionTest {

    @Before
    @After
    fun reset() {
        ScriptedOutput.reset()
        StampRecordingProducer.stamps.clear()
    }

    private fun HereticalAudioTrackSink.write(frames: Int) =
        assertEquals("accepted", frames * 2, writeFloat(FloatArray(frames * 2), 0, frames * 2))

    private fun HereticalAudioTrackSink.begin() {
        open().getOrThrow()
        start().getOrThrow()
    }

    /**
     * TA1: 100 frames accepted, then a song of another source depth is heard: the next tap is stamped 100, and the one after 150.
     *   A track recreated for recovery, and a track opened after a close, are each stamped from 0.
     * TA2: the waveform keeps its place when one song runs into another of a different depth, and starts over with a new track.
     * TA3: local contract: the tap's position counts the frames the current track has accepted.
     */
    @Test
    fun `reopening the tap for another depth keeps its position and a new track starts at zero`() {
        val sink = HereticalAudioTrackSink(
            format = HereticalAudioFormat(48_000, AudioFormat.ENCODING_PCM_FLOAT, 4096), preferredDevice = null,
            onRoutingChanged = { _, _ -> }, originDepthBits = 16,
        )
        sink.begin()
        sink.write(100)
        sink.followOriginDepth(24)
        sink.write(50)
        sink.write(10)
        assertEquals(listOf(0L, 100L, 150L), StampRecordingProducer.stamps)

        StampRecordingProducer.stamps.clear()
        sink.recreateForRecovery().getOrThrow()
        sink.write(10)
        assertEquals("recreated", listOf(0L), StampRecordingProducer.stamps)

        sink.close()
        StampRecordingProducer.stamps.clear()
        sink.begin()
        sink.write(10)
        assertEquals("opened again", listOf(0L), StampRecordingProducer.stamps)
        sink.close()
    }
}
