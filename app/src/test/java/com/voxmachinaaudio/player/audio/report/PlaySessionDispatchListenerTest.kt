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

package com.voxmachinaaudio.player.audio.report

import com.voxmachinaaudio.player.audio.scrobble.ScrobbleEventListener
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

/**
 * Unit tests for [PlaySessionDispatchListener] — Native Tongues G2 Gate C
 * "stopped()-position plumbing" carry. Exercises the dispatch site in
 * isolation: a fake [ScrobbleEventListener] stands in for the real
 * `ScrobbleOrchestrator` (proving pure passthrough — scrobble behavior
 * byte-identical), and a fake [PlaySessionReporter] registered against
 * [PlaySessionReporterRegistry] captures the [PlaySessionContext]s dispatched.
 */
class PlaySessionDispatchListenerTest {

    private class RecordingScrobbleListener : ScrobbleEventListener {
        var startedCalls = 0
        var endedCalls = 0
        var framesDeliveredMs = 0L
        var seekCalls = 0

        override fun onTrackSessionStarted(meta: ScrobbleMetadata?, startedAt: Instant) {
            startedCalls++
        }

        override fun onTrackSessionEnded() {
            endedCalls++
        }

        override fun onFramesDelivered(elapsedMs: Long) {
            framesDeliveredMs += elapsedMs
        }

        override fun onSeek() {
            seekCalls++
        }
    }

    private class FakeReporter(override val serverId: String) : PlaySessionReporter {
        val playingPositions = mutableListOf<Long?>()
        val progressPositions = mutableListOf<Long?>()
        val stoppedPositions = mutableListOf<Long?>()

        override fun playing(context: PlaySessionContext) {
            playingPositions.add(context.positionMs)
        }

        override fun progress(context: PlaySessionContext) {
            progressPositions.add(context.positionMs)
        }

        override fun stopped(context: PlaySessionContext) {
            stoppedPositions.add(context.positionMs)
        }
    }

    private fun nativeMeta(sourceServerId: String = "jf-1", nativeSongId: String = "song-1") =
        ScrobbleMetadata(
            artist = "Artist",
            trackTitle = "Title",
            album = null,
            albumArtist = null,
            durationMs = 180_000L,
            trackNumber = null,
            nativeSongId = nativeSongId,
            sourceServerId = sourceServerId,
        )

    private fun dlnaMeta() = ScrobbleMetadata(
        artist = "Artist",
        trackTitle = "Title",
        album = null,
        albumArtist = null,
        durationMs = 180_000L,
        trackNumber = null,
        nativeSongId = null,
        sourceServerId = null,
    )

    @Before
    @After
    fun resetRegistry() {
        PlaySessionReporterRegistry.resetForTest()
    }

    @Test
    fun `onTrackSessionStarted delegates to inner unchanged AND dispatches playing with position 0 for a native track`() {
        val inner = RecordingScrobbleListener()
        val listener = PlaySessionDispatchListener(inner)
        val reporter = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(reporter)

        listener.onTrackSessionStarted(nativeMeta(), Instant.now())

        assertEquals("scrobble passthrough must still fire", 1, inner.startedCalls)
        assertEquals(1, reporter.playingPositions.size)
        assertEquals(0L, reporter.playingPositions[0])
    }

    @Test
    fun `onTrackSessionStarted with a DLNA-lane null metadata dispatches no PlaySessionReporter call`() {
        val inner = RecordingScrobbleListener()
        val listener = PlaySessionDispatchListener(inner)
        val reporter = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(reporter)

        listener.onTrackSessionStarted(null, Instant.now())
        listener.onTrackSessionStarted(dlnaMeta(), Instant.now())

        assertEquals(2, inner.startedCalls)
        assertTrue("null/DLNA metadata must never reach a PlaySessionReporter", reporter.playingPositions.isEmpty())
    }

    @Test
    fun `onPositionTick during an active native session dispatches progress with the real position`() {
        val listener = PlaySessionDispatchListener(RecordingScrobbleListener())
        val reporter = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(reporter)

        listener.onTrackSessionStarted(nativeMeta(), Instant.now())
        listener.onPositionTick(42_000L)
        listener.onPositionTick(43_500L)

        assertEquals(listOf(42_000L, 43_500L), reporter.progressPositions)
    }

    @Test
    fun `onPositionTick with no active session is a silent no-op`() {
        val listener = PlaySessionDispatchListener(RecordingScrobbleListener())
        val reporter = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(reporter)

        // No onTrackSessionStarted call yet.
        listener.onPositionTick(5_000L)

        assertTrue(reporter.progressPositions.isEmpty())
    }

    @Test
    fun `onTrackSessionEnded dispatches stopped carrying the LAST OBSERVED position -- never null, never a synthetic zero`() {
        val inner = RecordingScrobbleListener()
        val listener = PlaySessionDispatchListener(inner)
        val reporter = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(reporter)

        listener.onTrackSessionStarted(nativeMeta(), Instant.now())
        listener.onPositionTick(10_000L)
        listener.onPositionTick(87_250L) // last observed position before the abrupt/error teardown
        listener.onTrackSessionEnded()

        assertEquals("scrobble passthrough must still fire", 1, inner.endedCalls)
        assertEquals(1, reporter.stoppedPositions.size)
        assertEquals(
            "stopped() must carry the LAST position this class actually observed",
            87_250L,
            reporter.stoppedPositions[0],
        )
    }

    @Test
    fun `onTrackSessionEnded with no prior position tick still dispatches stopped at position 0 -- last resort, not a crash`() {
        val listener = PlaySessionDispatchListener(RecordingScrobbleListener())
        val reporter = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(reporter)

        listener.onTrackSessionStarted(nativeMeta(), Instant.now())
        // No onPositionTick call before teardown -- e.g. an immediate error.
        listener.onTrackSessionEnded()

        assertEquals(1, reporter.stoppedPositions.size)
        assertEquals(0L, reporter.stoppedPositions[0])
    }

    @Test
    fun `onTrackSessionEnded with no active session dispatches nothing -- idempotent no-op`() {
        val inner = RecordingScrobbleListener()
        val listener = PlaySessionDispatchListener(inner)
        val reporter = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(reporter)

        listener.onTrackSessionEnded()

        assertEquals(1, inner.endedCalls)
        assertTrue(reporter.stoppedPositions.isEmpty())
    }

    @Test
    fun `a fresh onTrackSessionStarted supersedes the prior session -- no stray stopped for the old one`() {
        val listener = PlaySessionDispatchListener(RecordingScrobbleListener())
        val reporter = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(reporter)

        listener.onTrackSessionStarted(nativeMeta(nativeSongId = "song-A"), Instant.now())
        listener.onPositionTick(5_000L)
        // A new session starts WITHOUT the prior one's onTrackSessionEnded ever
        // firing -- mirrors PlaySessionReporter.playing's own documented
        // "discards any prior session ... WHETHER OR NOT stopped was ever
        // called" contract, one layer up.
        listener.onTrackSessionStarted(nativeMeta(nativeSongId = "song-B"), Instant.now())

        assertEquals(2, reporter.playingPositions.size)
        assertTrue(reporter.stoppedPositions.isEmpty())

        listener.onTrackSessionEnded()
        assertEquals(1, reporter.stoppedPositions.size)
    }

    // -------------------------------------------------------------------------
    // Track-identity correlation (W-C1a Noosphericus P1-6) — a next-track
    // near-zero tick racing ahead of the outgoing track's onTrackSessionEnded
    // must never contaminate stopped() (G2-C / jellyfin#14351).
    // -------------------------------------------------------------------------

    @Test
    fun `a next-track near-zero tick arriving BEFORE end-A never contaminates stopped(A)'s position`() {
        val listener = PlaySessionDispatchListener(RecordingScrobbleListener())
        val reporter = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(reporter)

        listener.onTrackSessionStarted(nativeMeta(nativeSongId = "item-A"), Instant.now())
        listener.onPositionTick(230_000L, "http://s/Audio/item-A/stream?static=true")
        // Track B's collector emission races ahead of A's onTrackSessionEnded:
        listener.onPositionTick(150L, "http://s/Audio/item-B/stream?static=true")
        listener.onTrackSessionEnded()

        assertEquals(1, reporter.stoppedPositions.size)
        assertEquals(
            "stopped(A) must report A's own last position — never the racing next-track's near-zero tick",
            230_000L,
            reporter.stoppedPositions[0],
        )
        assertEquals(
            "the mismatched tick must not be dispatched as progress for A either",
            listOf(230_000L),
            reporter.progressPositions,
        )
    }

    @Test
    fun `a stale prior-track tick arriving AFTER start-B never contaminates B's early position`() {
        val listener = PlaySessionDispatchListener(RecordingScrobbleListener())
        val reporter = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(reporter)

        listener.onTrackSessionStarted(nativeMeta(nativeSongId = "item-B"), Instant.now())
        // An in-flight emission scheduled before the track swap lands late,
        // still carrying the PRIOR track's identity and late position:
        listener.onPositionTick(230_000L, "http://s/Audio/item-A/stream?static=true")
        listener.onTrackSessionEnded()

        assertEquals(1, reporter.stoppedPositions.size)
        assertEquals(
            "a stale prior-track tick must be refused — stopped(B) reports what B actually observed (nothing)",
            0L,
            reporter.stoppedPositions[0],
        )
    }

    @Test
    fun `a tick with no URI identity evidence is accepted (refuse only on positive mismatch)`() {
        val listener = PlaySessionDispatchListener(RecordingScrobbleListener())
        val reporter = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(reporter)

        listener.onTrackSessionStarted(nativeMeta(nativeSongId = "item-A"), Instant.now())
        listener.onPositionTick(60_000L, trackUri = null)
        listener.onTrackSessionEnded()

        assertEquals(listOf(60_000L), reporter.progressPositions)
        assertEquals(60_000L, reporter.stoppedPositions[0])
    }

    @Test
    fun `uriReferencesSongId matches whole tokens only -- Jellyfin path segment and Subsonic query value`() {
        // Jellyfin shape: item id as a path segment.
        assertTrue(PlaySessionDispatchListener.uriReferencesSongId("http://s/Audio/abc123/stream?static=true", "abc123"))
        // Subsonic shape: id as a query-parameter value.
        assertTrue(PlaySessionDispatchListener.uriReferencesSongId("http://s/rest/stream.view?id=123&format=raw", "123"))
        // URL-encoded query value still matches its decoded id.
        assertTrue(PlaySessionDispatchListener.uriReferencesSongId("http://s/rest/download.view?id=al%2F42", "al/42"))
        // NEVER a bare substring: id=1234 must not match songId 123.
        assertTrue(!PlaySessionDispatchListener.uriReferencesSongId("http://s/rest/stream.view?id=1234", "123"))
        assertTrue(!PlaySessionDispatchListener.uriReferencesSongId("http://s/Audio/abc1234/stream", "abc123"))
    }

    @Test
    fun `onFramesDelivered and onSeek are pure passthrough -- no PlaySessionReporter work on the hot path`() {
        val inner = RecordingScrobbleListener()
        val listener = PlaySessionDispatchListener(inner)
        val reporter = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(reporter)

        listener.onFramesDelivered(500L)
        listener.onSeek()

        assertEquals(500L, inner.framesDeliveredMs)
        assertEquals(1, inner.seekCalls)
        assertTrue(reporter.playingPositions.isEmpty())
        assertTrue(reporter.progressPositions.isEmpty())
        assertTrue(reporter.stoppedPositions.isEmpty())
    }

    @Test
    fun `no reporter registered -- dispatch calls are silent no-ops, scrobble passthrough unaffected (NT-I5)`() {
        val inner = RecordingScrobbleListener()
        val listener = PlaySessionDispatchListener(inner)
        // Deliberately no PlaySessionReporterRegistry.register call.

        listener.onTrackSessionStarted(nativeMeta(), Instant.now())
        listener.onPositionTick(1_000L)
        listener.onTrackSessionEnded()

        assertEquals(1, inner.startedCalls)
        assertEquals(1, inner.endedCalls)
    }
}
