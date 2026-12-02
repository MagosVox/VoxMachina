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

import com.voxmachinaaudio.player.engine.queue.QueueManager
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Rite of the Witnessed Reskin — Gate B path-level proof (Logis P0).
 *
 * Asserts INV-B1..B5 for the end-of-queue stop defect fix.
 *
 * ## What is tested
 *
 * ### Part I — [HereticalQueueSource.hasNext] decision logic (QueueManager-backed)
 *
 * The production adapter in `PlaybackService` implements `hasNext()` as:
 * `qm.nextTrack() != null`
 * [QueueManager.nextTrack] is pure Kotlin with no Android dependencies. This part
 * constructs a real [QueueManager] + an in-memory [HereticalQueueSource] adapter and
 * asserts the correct [hasNext] outcome for every RepeatMode × position combination.
 *
 * Cases covered:
 * - RepeatMode.OFF: mid-queue          → hasNext true,  advance moves to next track (INV-B1)
 * - RepeatMode.OFF: at last track      → hasNext false, do NOT advance (INV-B1 — the defect fix)
 * - RepeatMode.ONE: any position       → hasNext true,  advance is a no-op → current replays (INV-B2)
 * - RepeatMode.ALL: at last track      → hasNext true,  advance wraps to first (INV-B3)
 * - RepeatMode.ALL: mid-queue          → hasNext true,  advance moves to next
 * - Single-track, RepeatMode.OFF       → hasNext false at start (end-of-queue immediately)
 * - Single-track, RepeatMode.ONE       → hasNext true  (always replays)
 * - Single-track, RepeatMode.ALL       → hasNext true  (wraps to itself)
 *
 * ### Part II — Source-level structural witness
 *
 * [HereticalQueueWorker] is not constructible in a JVM unit test (requires
 * [HereticalSessionFactory], [HereticalLifecycleManager], and real Android paths).
 * The source-level witness confirms:
 * (a) `advanceOrStop` exists as the single shared helper (B.4 de-duplication).
 * (b) The two completion paths call `advanceOrStop` instead of `queueSource.advance()` directly.
 * (c) `advanceOrStop` gates on `hasNext()` BEFORE calling `advance()` (INV-B5).
 *
 * ## Carried (device-only)
 *
 * The full end-to-end path — natural track completion → [HereticalPipelineEvent.SessionCompleted]
 * → `advanceOrStop` → stop or `startTrack` — requires a running heretical session and
 * cannot be exercised in a JVM unit test.
 */
@RunWith(JUnit4::class)
class HereticalQueueWorkerEndOfQueueGateBTest {

    // ---- Test infrastructure ----

    private fun track(name: String) = OneFilePlaybackRequest(
        uriString = "content://test/$name",
        displayName = name,
    )

    /** Minimal in-memory HereticalQueueSource backed by a real QueueManager. */
    private fun makeSource(
        trackNames: List<String>,
        repeatMode: RepeatMode = RepeatMode.OFF,
        shuffleMode: ShuffleMode = ShuffleMode.OFF,
    ): Pair<QueueManager, HereticalQueueSource> {
        val qm = QueueManager(
            tracks = trackNames.map { track(it) },
            repeatMode = repeatMode,
            shuffleMode = shuffleMode,
        )
        val source = object : HereticalQueueSource {
            override val currentTrackUri: String? get() = qm.currentTrack()?.uriString
            override val currentTrackTitle: String? get() = qm.currentTrack()?.displayName
            override val currentTrackArtist: String? get() = null
            override val currentTrackAlbumArtUri: String? get() = null
            override val currentTrackDurationMs: Long get() = -1L
            override fun hasNext(): Boolean = qm.nextTrack() != null
            override fun advance() { qm.advance() }
            override fun previous() { qm.retreat(0L) }
        }
        return qm to source
    }

    // ---- Part I: hasNext() decision logic ----

    // INV-B1 — RepeatMode.OFF mid-queue: hasNext true, advance moves forward.
    @Test
    fun `OFF mid-queue - hasNext true and advance moves to next track`() {
        val (qm, source) = makeSource(listOf("a", "b", "c"), RepeatMode.OFF)
        // Currently at "a" (index 0).
        assertTrue("hasNext must be true mid-queue (OFF)", source.hasNext())
        source.advance()
        assertEquals("advance from 'a' must land on 'b'", "content://test/b", source.currentTrackUri)
    }

    // INV-B1 — RepeatMode.OFF at last track: hasNext false (the bug fix).
    @Test
    fun `OFF at last track - hasNext false - do NOT advance`() {
        val (_, source) = makeSource(listOf("a", "b"), RepeatMode.OFF)
        source.advance() // now at "b" (last)
        assertEquals("must be at last track", "content://test/b", source.currentTrackUri)

        assertFalse(
            "INV-B1: hasNext must be false at OFF-end (RepeatMode.OFF, last track)",
            source.hasNext(),
        )
        // Simulate advanceOrStop behavior: because hasNext() is false, we stop — do NOT advance.
        // Calling advance() here would leave currentTrackUri on "b" (no-op), which was the bug.
        // We verify: hasNext() false → the caller should NOT call advance().
        // (The structural witness in Part II confirms advanceOrStop enforces this at the call site.)
    }

    // INV-B1 — RepeatMode.OFF single-track queue: hasNext false immediately.
    @Test
    fun `OFF single-track - hasNext false at start`() {
        val (_, source) = makeSource(listOf("only"), RepeatMode.OFF)
        assertFalse(
            "INV-B1: single-track OFF must have hasNext false (no next track exists)",
            source.hasNext(),
        )
        assertNotNull("currentTrackUri must still be non-null (track is loaded)", source.currentTrackUri)
    }

    // INV-B2 — RepeatMode.ONE: hasNext always true; advance is no-op; current track replays.
    @Test
    fun `ONE any position - hasNext true and advance is no-op (current track replays)`() {
        val (qm, source) = makeSource(listOf("x", "y"), RepeatMode.ONE)
        // At first track.
        val uriBefore = source.currentTrackUri
        assertTrue("INV-B2: hasNext must be true for RepeatMode.ONE", source.hasNext())
        source.advance() // no-op for ONE
        assertEquals(
            "INV-B2: advance() under ONE must not change current track",
            uriBefore,
            source.currentTrackUri,
        )
        // Confirm QueueManager's currentTrack unchanged.
        assertEquals("QueueManager current must still be 'x'", "x", qm.currentTrack()?.displayName)
    }

    // INV-B2 — RepeatMode.ONE single-track: hasNext true.
    @Test
    fun `ONE single-track - hasNext true`() {
        val (_, source) = makeSource(listOf("solo"), RepeatMode.ONE)
        assertTrue("INV-B2: single-track ONE must have hasNext true (always replays)", source.hasNext())
    }

    // INV-B3 — RepeatMode.ALL at last track: hasNext true, advance wraps to first.
    @Test
    fun `ALL at last track - hasNext true and advance wraps to first`() {
        val (qm, source) = makeSource(listOf("a", "b", "c"), RepeatMode.ALL)
        source.advance() // a→b
        source.advance() // b→c (last)
        assertEquals("must be at last track 'c'", "content://test/c", source.currentTrackUri)

        assertTrue(
            "INV-B3: hasNext must be true at ALL-end (wraps to first)",
            source.hasNext(),
        )
        source.advance() // wraps
        assertEquals(
            "INV-B3: advance() at ALL-end must wrap to first track",
            "content://test/a",
            source.currentTrackUri,
        )
        assertEquals("QueueManager current must be 'a' after wrap", "a", qm.currentTrack()?.displayName)
    }

    // INV-B3 — RepeatMode.ALL single-track: hasNext true, advance wraps to itself.
    @Test
    fun `ALL single-track - hasNext true and advance stays on same track`() {
        val (_, source) = makeSource(listOf("loop"), RepeatMode.ALL)
        assertTrue("INV-B3: single-track ALL must have hasNext true", source.hasNext())
        val uriBefore = source.currentTrackUri
        source.advance()
        assertEquals(
            "INV-B3: single-track ALL advance must wrap to itself",
            uriBefore,
            source.currentTrackUri,
        )
    }

    // INV-B4 — hermeticity: hasNext() crosses the seam as a primitive Boolean only.
    // Verified structurally: the interface declares `fun hasNext(): Boolean` (not a type from
    // engine.* or heretical.*). No assertion needed beyond compile-time type-checking.
    // This test confirms the call can be made on the HereticalQueueSource interface (not QueueManager).
    @Test
    fun `hasNext is callable on HereticalQueueSource interface - hermeticity holds`() {
        val (_, source) = makeSource(listOf("a", "b"), RepeatMode.OFF)
        // source is typed as HereticalQueueSource (no QueueManager in scope here).
        // If hasNext() were not on the interface this would not compile.
        val result: Boolean = source.hasNext()
        assertTrue("hasNext must return a primitive Boolean (INV-B4)", result || !result) // always true; existence is the test
    }

    // ---- Part II: Source-level structural witness for HereticalQueueWorker ----

    private fun readWorkerSource(): String {
        val cwd = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        val rel = "src/main/java/com/voxmachinaaudio/player/heretical/HereticalQueueWorker.kt"
        var dir: java.io.File? = cwd
        while (dir != null) {
            val candidates = listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("HereticalQueueWorker.kt not found from CWD=$cwd")
    }

    // B.4 — de-duplication: advanceOrStop helper exists.
    @Test
    fun `advanceOrStop helper exists in HereticalQueueWorker (B4 de-duplication)`() {
        val source = readWorkerSource()
        assertTrue(
            "B.4: HereticalQueueWorker must define an advanceOrStop helper to de-duplicate " +
                "completion paths. If missing, AAudio and AudioTrack paths can drift again.",
            source.contains("fun advanceOrStop("),
        )
    }

    // B.2 + INV-B5 — both completion paths call advanceOrStop, not advance() directly.
    @Test
    fun `SessionCompleted AAudio path calls advanceOrStop not queueSource advance directly`() {
        val source = readWorkerSource()
        // Find the AAudio SessionCompleted handler region.
        val aaudioMarker = "startTrack (AAudio): session completed"
        val idx = source.indexOf(aaudioMarker)
        assertTrue("AAudio completion log marker must exist in HereticalQueueWorker", idx >= 0)
        // Extract next 300 chars after the marker as the handler body.
        val region = source.substring(idx, minOf(idx + 300, source.length))
        assertTrue(
            "INV-B5: AAudio completion path must call advanceOrStop after SessionCompleted",
            region.contains("advanceOrStop("),
        )
        assertFalse(
            "INV-B5: AAudio completion path must NOT call queueSource.advance() directly — " +
                "that bypasses the hasNext() guard and re-introduces the end-of-queue replay bug.",
            region.contains("queueSource.advance()"),
        )
    }

    @Test
    fun `SessionCompleted AudioTrack path calls advanceOrStop not queueSource advance directly`() {
        val source = readWorkerSource()
        // The AAudio completion path is identified by the unique "(AAudio)" token in its log tag.
        // Excise the entire AAudio block from the source so the subsequent search is unambiguous —
        // we find the AudioTrack path by exclusion, not by a fragile character-window look-back.
        val aaudioBlockMarker = "startTrack (AAudio): session completed"
        val aaudioBlockIdx = source.indexOf(aaudioBlockMarker)
        assertTrue(
            "AAudio completion log marker must exist (needed to bound the exclusion region)",
            aaudioBlockIdx >= 0,
        )
        // Strip everything from the AAudio marker through the end of its enclosing `if` block.
        // The AAudio block ends at the `}` that closes the `if (event is SessionCompleted)` arm;
        // both paths share the same structure, so we excise from the marker to the next standalone
        // `advanceOrStop(` call-site's closing `)` + the surrounding `}` brace pair.
        // Strategy: split on the AAudio block marker, take only the REMAINDER after the AAudio block.
        // The AudioTrack path log marker ("startTrack: session completed") appears AFTER the AAudio block.
        val afterAaudioBlock = source.substring(aaudioBlockIdx + aaudioBlockMarker.length)

        // Now locate the AudioTrack completion marker in the remainder (no AAudio context present).
        val audioTrackMarker = "startTrack: session completed"
        val audioTrackIdx = afterAaudioBlock.indexOf(audioTrackMarker)
        assertTrue(
            "AudioTrack completion log marker ('startTrack: session completed') must exist " +
                "in HereticalQueueWorker AFTER the AAudio block",
            audioTrackIdx >= 0,
        )
        // Extract the handler region: 300 chars from the AudioTrack marker covers the call site.
        val region = afterAaudioBlock.substring(audioTrackIdx, minOf(audioTrackIdx + 300, afterAaudioBlock.length))
        assertTrue(
            "INV-B5: AudioTrack completion path must call advanceOrStop after SessionCompleted",
            region.contains("advanceOrStop("),
        )
        assertFalse(
            "INV-B5: AudioTrack completion path must NOT call queueSource.advance() directly — " +
                "that bypasses the hasNext() guard and re-introduces the end-of-queue replay bug.",
            region.contains("queueSource.advance()"),
        )
    }

    // INV-B5 — hasNext() is consulted BEFORE advance() inside advanceOrStop.
    @Test
    fun `advanceOrStop consults hasNext before calling advance (INV-B5 order)`() {
        val source = readWorkerSource()
        val helperStart = source.indexOf("fun advanceOrStop(")
        assertTrue("advanceOrStop must exist", helperStart >= 0)
        // Find the closing brace of advanceOrStop by counting braces from the opening brace.
        val bodyStart = source.indexOf("{", helperStart)
        assertTrue("advanceOrStop must have a body", bodyStart >= 0)
        var depth = 0
        var pos = bodyStart
        while (pos < source.length) {
            when (source[pos]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) break }
            }
            pos++
        }
        val helperBody = source.substring(bodyStart, pos + 1)
        val hasNextPos = helperBody.indexOf("hasNext()")
        val advancePos = helperBody.indexOf("queueSource.advance()")
        assertTrue("advanceOrStop must call hasNext()", hasNextPos >= 0)
        assertTrue("advanceOrStop must call queueSource.advance()", advancePos >= 0)
        assertTrue(
            "INV-B5: hasNext() must appear BEFORE queueSource.advance() inside advanceOrStop",
            hasNextPos < advancePos,
        )
    }
}
