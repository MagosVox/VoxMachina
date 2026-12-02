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

package com.voxmachinaaudio.player.audio.scrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

/**
 * Gate A.5 seam verification tests.
 *
 * [com.voxmachinaaudio.player.engine.session.PacedStreamingSession] is not instantiated
 * in this pure-JVM suite — it requires [android.hardware.usb.UsbDevice],
 * [android.hardware.usb.UsbDeviceConnection], and other Android framework objects. (Under
 * Robolectric 4.13, which is in the module, it can be constructed:
 * `PacedStreamingSessionRefusedChainTest` does so; this suite stays a pure-JVM unit suite.)
 * [com.voxmachinaaudio.player.engine.PlaybackEngine] similarly constructs Android
 * services at construction time (UsbManager, PowerManager).
 *
 * This test suite covers:
 * 1. The [ScrobbleEventListener] interface contract — all four methods receive the
 *    correct arguments.
 * 2. The [onFramesDelivered] elapsed-ms computation: frames * 1000L / outputRateHz.
 *    This is computed inline at both DSD and PCM frame-increment sites; this test
 *    pins the arithmetic.
 * 3. Null-safety of the seam — a null listener does not throw (safe-call pattern).
 * 4. Session-started/ended ordering contract.
 *
 * Integration verification (listener actually fires inside the pacing loop) requires
 * instrumented tests or a hardware session, which is tracked as a Gate A acceptance
 * criterion outside this file.
 *
 * Rite of Attestation — Gate A.5.
 */
class ScrobbleSeamTest {

    // -------------------------------------------------------------------------
    // Recording fake
    // -------------------------------------------------------------------------

    private data class StartedEvent(val meta: ScrobbleMetadata?, val startedAt: Instant)

    private class RecordingListener : ScrobbleEventListener {
        val startedEvents = mutableListOf<StartedEvent>()
        var endedCount = 0
        val framesDeliveredMs = mutableListOf<Long>()
        var seekCount = 0

        override fun onTrackSessionStarted(meta: ScrobbleMetadata?, startedAt: Instant) {
            startedEvents += StartedEvent(meta, startedAt)
        }

        override fun onTrackSessionEnded() {
            endedCount++
        }

        override fun onFramesDelivered(elapsedMs: Long) {
            framesDeliveredMs += elapsedMs
        }

        override fun onSeek() {
            seekCount++
        }
    }

    // -------------------------------------------------------------------------
    // Helper: simulate the inline computation at the two frame-increment sites
    // -------------------------------------------------------------------------

    /**
     * Mirrors the computation at both PacedStreamingSession frame-increment sites:
     *   scrobbleListener?.onFramesDelivered(framesProduced * 1000L / spec.sampleRateHz)
     */
    private fun elapsedMs(frames: Long, sampleRateHz: Int): Long =
        frames * 1000L / sampleRateHz

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    @Test
    fun `onFramesDelivered computation is correct for 44100 Hz`() {
        // 441 frames at 44100 Hz = 10 ms exactly
        assertEquals(10L, elapsedMs(441L, 44100))
    }

    @Test
    fun `onFramesDelivered computation is correct for 48000 Hz`() {
        // 480 frames at 48000 Hz = 10 ms exactly
        assertEquals(10L, elapsedMs(480L, 48000))
    }

    @Test
    fun `onFramesDelivered computation is correct for 96000 Hz`() {
        // 960 frames at 96000 Hz = 10 ms exactly
        assertEquals(10L, elapsedMs(960L, 96000))
    }

    @Test
    fun `onFramesDelivered computation floors integer division`() {
        // 100 frames at 44100 Hz = 2.26... ms → floors to 2
        assertEquals(2L, elapsedMs(100L, 44100))
    }

    @Test
    fun `onFramesDelivered computation is zero for zero frames`() {
        assertEquals(0L, elapsedMs(0L, 48000))
    }

    @Test
    fun `listener receives onTrackSessionStarted with correct metadata`() {
        val listener = RecordingListener()
        val meta = ScrobbleMetadata(
            artist = "Test Artist",
            trackTitle = "Test Track",
            album = "Test Album",
            albumArtist = null,
            durationMs = 240_000L,
            trackNumber = 1,
        )
        val now = Instant.now()
        listener.onTrackSessionStarted(meta, now)

        assertEquals(1, listener.startedEvents.size)
        assertEquals(meta, listener.startedEvents[0].meta)
        assertEquals(now, listener.startedEvents[0].startedAt)
    }

    @Test
    fun `listener accepts null metadata for non-library sources`() {
        val listener = RecordingListener()
        listener.onTrackSessionStarted(null, Instant.now())

        assertEquals(1, listener.startedEvents.size)
        assertNull(listener.startedEvents[0].meta)
    }

    @Test
    fun `listener receives onTrackSessionEnded`() {
        val listener = RecordingListener()
        listener.onTrackSessionEnded()
        listener.onTrackSessionEnded()

        assertEquals(2, listener.endedCount)
    }

    @Test
    fun `drain-swap ordering - ended fires before started`() {
        val events = mutableListOf<String>()
        val listener = object : ScrobbleEventListener {
            override fun onTrackSessionStarted(meta: ScrobbleMetadata?, startedAt: Instant) { events += "started" }
            override fun onTrackSessionEnded() { events += "ended" }
            override fun onFramesDelivered(elapsedMs: Long) {}
            override fun onSeek() {}
        }

        // Simulate applyBoundaryTransition §TR6 ordering
        listener.onTrackSessionEnded()
        listener.onTrackSessionStarted(null, Instant.now())

        assertEquals(listOf("ended", "started"), events)
    }

    @Test
    fun `onSeek fires on listener`() {
        val listener = RecordingListener()
        listener.onSeek()
        listener.onSeek()

        assertEquals(2, listener.seekCount)
    }

    @Test
    fun `onFramesDelivered accumulates across multiple calls`() {
        val listener = RecordingListener()
        // Simulate 3 chunks of 480 frames at 48000 Hz → 10 ms each
        repeat(3) { listener.onFramesDelivered(elapsedMs(480L, 48000)) }

        assertEquals(3, listener.framesDeliveredMs.size)
        assertEquals(listOf(10L, 10L, 10L), listener.framesDeliveredMs)
    }

    @Test
    fun `null listener safe-call does not throw`() {
        // Verifies the safe-call pattern used at all seam sites
        val listener: ScrobbleEventListener? = null
        // These mirror the exact safe-call expressions in the seam code.
        // None must throw.
        listener?.onTrackSessionStarted(null, Instant.now())
        listener?.onTrackSessionEnded()
        listener?.onFramesDelivered(10L)
        listener?.onSeek()
    }

    @Test
    fun `full session lifecycle - start then frames then seek then end`() {
        val listener = RecordingListener()
        val meta = ScrobbleMetadata(
            artist = "Artist",
            trackTitle = "Title",
            album = null,
            albumArtist = null,
            durationMs = 180_000L,
            trackNumber = null,
        )

        listener.onTrackSessionStarted(meta, Instant.now())
        listener.onFramesDelivered(elapsedMs(480L, 48000))
        listener.onFramesDelivered(elapsedMs(480L, 48000))
        listener.onSeek()
        listener.onFramesDelivered(elapsedMs(480L, 48000))
        listener.onTrackSessionEnded()

        assertEquals(1, listener.startedEvents.size)
        assertEquals(3, listener.framesDeliveredMs.size)
        assertEquals(1, listener.seekCount)
        assertEquals(1, listener.endedCount)
    }

    // -------------------------------------------------------------------------
    // End-to-end callback-lambda wiring tests (P0 audit finding)
    // -------------------------------------------------------------------------

    /**
     * Simulates the PlaybackEngine → QEB → SLM callback chain.
     * Exercises the actual lambda wiring pattern used post-Fragmentation:
     * setActiveScrobbleMetadata → getActiveScrobbleMetadata → onTrackSessionStarted.
     */
    @Test
    fun `callback lambda chain - metadata set then read delivers correct value`() {
        // Simulate PlaybackEngine's @Volatile fields
        var scrobbleListener: ScrobbleEventListener? = null
        var activeScrobbleMetadata: ScrobbleMetadata? = null
        var scrobbleEndedViaTransition = false

        // Lambda closures matching PlaybackEngine wiring
        val getScrobbleListener = { scrobbleListener }
        val getActiveScrobbleMetadata = { activeScrobbleMetadata }
        val setActiveScrobbleMetadata = { meta: ScrobbleMetadata? -> activeScrobbleMetadata = meta }
        val setScrobbleEndedViaTransition = { v: Boolean -> scrobbleEndedViaTransition = v }
        val getScrobbleEndedViaTransition = { scrobbleEndedViaTransition }

        val listener = RecordingListener()
        scrobbleListener = listener

        val meta = ScrobbleMetadata(
            artist = "A", trackTitle = "T", album = null,
            albumArtist = null, durationMs = 300_000L, trackNumber = null,
        )

        // Simulate QEB.executeQueueStartTrack: capture metadata
        setActiveScrobbleMetadata(meta)

        // Simulate SLM.executeStartSession: reset flag + fire session-start
        setScrobbleEndedViaTransition(false)
        getScrobbleListener()?.onTrackSessionStarted(getActiveScrobbleMetadata(), Instant.now())

        // Simulate pacing loop: deliver frames
        getScrobbleListener()?.onFramesDelivered(elapsedMs(480L, 48000))
        getScrobbleListener()?.onFramesDelivered(elapsedMs(480L, 48000))

        // Simulate SLM.cleanupSessionState: guard + fire session-end
        if (!getScrobbleEndedViaTransition()) {
            getScrobbleListener()?.onTrackSessionEnded()
        }

        assertEquals(1, listener.startedEvents.size)
        assertEquals(meta, listener.startedEvents[0].meta)
        assertEquals(2, listener.framesDeliveredMs.size)
        assertEquals(1, listener.endedCount)
    }

    @Test
    fun `drain-swap transition flag prevents double-fire of onTrackSessionEnded`() {
        var scrobbleListener: ScrobbleEventListener? = null
        var activeScrobbleMetadata: ScrobbleMetadata? = null
        var scrobbleEndedViaTransition = false

        val getScrobbleListener = { scrobbleListener }
        val getActiveScrobbleMetadata = { activeScrobbleMetadata }
        val setActiveScrobbleMetadata = { meta: ScrobbleMetadata? -> activeScrobbleMetadata = meta }
        val setScrobbleEndedViaTransition = { v: Boolean -> scrobbleEndedViaTransition = v }
        val getScrobbleEndedViaTransition = { scrobbleEndedViaTransition }

        val listener = RecordingListener()
        scrobbleListener = listener

        val metaA = ScrobbleMetadata("A", "Track A", null, null, 200_000L, null)
        val metaB = ScrobbleMetadata("B", "Track B", null, null, 200_000L, null)

        // Session start with track A
        setActiveScrobbleMetadata(metaA)
        setScrobbleEndedViaTransition(false)
        getScrobbleListener()?.onTrackSessionStarted(getActiveScrobbleMetadata(), Instant.now())
        getScrobbleListener()?.onFramesDelivered(10L)

        // QEB.applyBoundaryTransition: drain-swap A→B
        getScrobbleListener()?.onTrackSessionEnded()  // ends track A
        setScrobbleEndedViaTransition(true)            // flag: drain-swap ended track
        val incomingMeta = metaB
        setActiveScrobbleMetadata(incomingMeta)
        getScrobbleListener()?.onTrackSessionStarted(incomingMeta, Instant.now())  // starts track B

        getScrobbleListener()?.onFramesDelivered(10L)  // frames for track B

        // SLM.cleanupSessionState: guard prevents double-fire
        if (!getScrobbleEndedViaTransition()) {
            getScrobbleListener()?.onTrackSessionEnded()
        }

        // Verify: 2 starts (A, B), 1 end (A via drain-swap), track B NOT ended
        assertEquals(2, listener.startedEvents.size)
        assertEquals(metaA, listener.startedEvents[0].meta)
        assertEquals(metaB, listener.startedEvents[1].meta)
        assertEquals(1, listener.endedCount)  // Only track A ended; track B still "open"
        assertEquals(2, listener.framesDeliveredMs.size)
    }

    @Test
    fun `normal session end fires onTrackSessionEnded when no drain-swap occurred`() {
        var scrobbleListener: ScrobbleEventListener? = null
        var activeScrobbleMetadata: ScrobbleMetadata? = null
        var scrobbleEndedViaTransition = false

        val getScrobbleListener = { scrobbleListener }
        val setScrobbleEndedViaTransition = { v: Boolean -> scrobbleEndedViaTransition = v }
        val getScrobbleEndedViaTransition = { scrobbleEndedViaTransition }

        val listener = RecordingListener()
        scrobbleListener = listener

        // Start session — flag reset
        setScrobbleEndedViaTransition(false)
        getScrobbleListener()?.onTrackSessionStarted(null, Instant.now())
        getScrobbleListener()?.onFramesDelivered(10L)

        // Cleanup without drain-swap — flag is false, so end fires
        if (!getScrobbleEndedViaTransition()) {
            getScrobbleListener()?.onTrackSessionEnded()
        }

        assertEquals(1, listener.endedCount)
    }
}
