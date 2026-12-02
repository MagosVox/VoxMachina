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

package com.voxmachinaaudio.player.network.stream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [StreamDiagnosticsPublisher].
 *
 * SNC Campaign II Gate 3 — Amendment AS, invariant I29.
 *
 * Verifies:
 * - Registration, emission, and collection of [StreamDiagnosticEvent] instances.
 * - Overflow policy: buffer capacity 16 with `BufferOverflow.DROP_OLDEST`. When a
 *   subscriber's delivery buffer is full (16 events buffered, subscriber paused), the
 *   17th emission evicts the oldest buffered event and enqueues the new one.
 *
 * Uses [runBlocking] throughout to avoid TestCoroutineScheduler timing complexity.
 * Collectors subscribe BEFORE any emission — SharedFlow without replay does not
 * buffer events for late subscribers.
 */
class StreamDiagnosticsPublisherTest {

    // ========================================================================
    // A. Basic emit and collect
    // ========================================================================

    @Test
    fun `tryEmit returns true and collected event matches`() = runBlocking {
        val publisher = StreamDiagnosticsPublisher()
        val collected = mutableListOf<StreamDiagnosticEvent>()

        // Subscribe BEFORE emission (SharedFlow has no replay; late subscribers miss past events)
        val job = launch {
            publisher.events.take(1).toList(collected)
        }

        // Yield to let the collector coroutine start and subscribe to the SharedFlow
        delay(10)

        val event = StreamDiagnosticEvent.SeekRangeRequest(byteOffset = 1024L)
        val emitted = publisher.tryEmit(event)

        assertTrue("tryEmit must return true (capacity > 0, DROP_OLDEST)", emitted)
        job.join()

        assertEquals(1, collected.size)
        assertEquals(event, collected[0])
    }

    @Test
    fun `multiple event variants are emitted and collected in order`() = runBlocking {
        val publisher = StreamDiagnosticsPublisher()
        val events = listOf(
            StreamDiagnosticEvent.SeekRangeRequest(byteOffset = 512L),
            StreamDiagnosticEvent.SeekUnsupported,
            StreamDiagnosticEvent.TranscodingDetected("audio/flac", "audio/mpeg"),
            StreamDiagnosticEvent.TranscodingUnverifiable(advertised = "audio/flac"),
        )

        val collected = mutableListOf<StreamDiagnosticEvent>()
        val job = launch {
            publisher.events.take(events.size).toList(collected)
        }

        delay(10) // let collector subscribe

        events.forEach { publisher.tryEmit(it) }
        job.join()

        assertEquals(events, collected)
    }

    // ========================================================================
    // B. Overflow drops OLDEST (I29 — explicit BufferOverflow.DROP_OLDEST)
    //
    // To demonstrate DROP_OLDEST, a subscriber must be registered but consuming
    // slowly (buffer fills up). The producer fires from a background Thread so that
    // the runBlocking coroutine event loop can interleave collector coroutine
    // execution with producer emission — within a single-threaded event loop, a
    // synchronous emit-loop would complete all 18 tryEmit calls before the collector
    // coroutine runs even once, making the "event 1 consumed immediately then pause"
    // scenario impossible.
    //
    // Scenario: collector pauses for 300ms after receiving event 1. Producer fires
    // events 1–18 from a background Thread. Event 1 is delivered and the collector
    // enters its 300ms pause. Events 2–17 (16 events) fill the 16-slot buffer.
    // Event 18 causes DROP_OLDEST eviction of event 2 from the buffer. After the
    // 300ms pause, the collector drains the buffer and receives events 3–18.
    // ========================================================================

    @Test
    fun `overflow drops OLDEST event when subscriber buffer is full`() = runBlocking {
        val publisher = StreamDiagnosticsPublisher()
        val received = mutableListOf<Long>()

        // Subscriber pauses after event 1, allowing producer to overfill the buffer
        val job = launch {
            publisher.events.collect { event ->
                val offset = (event as StreamDiagnosticEvent.SeekRangeRequest).byteOffset
                received.add(offset)
                if (offset == 1L) {
                    // Pause so that events 2..18 pile up in the 16-slot buffer.
                    // Events 2..17 fill 16 slots; event 18 causes DROP_OLDEST eviction of event 2.
                    delay(300)
                }
                if (offset == 18L) {
                    throw CancellationException("done")
                }
            }
        }

        delay(20) // let collector subscribe

        // Emit from a background Thread so the runBlocking event loop can interleave
        // the collector coroutine (which must run to consume event 1 and then pause)
        // with the producer stream. tryEmit is thread-safe on MutableSharedFlow.
        val producerThread = Thread {
            for (i in 1..18) {
                publisher.tryEmit(StreamDiagnosticEvent.SeekRangeRequest(byteOffset = i.toLong()))
                // Small yield between emits so the coroutine scheduler has a chance to
                // deliver event 1 to the collector before the buffer fills.
                if (i == 1) Thread.sleep(50)
            }
        }
        producerThread.start()

        delay(500) // wait for subscriber to resume and drain buffer
        producerThread.join()
        job.cancel()
        job.join()

        // After pause, subscriber should receive events from the buffer:
        // Buffer had [2..17] (16 events), then event 18 arrived and dropped event 2 (OLDEST).
        // Final buffer: [3..18] (16 events). Subscriber resumes and drains: 3..18.
        // Total received: event 1 (immediate) + events 3..18 (from buffer after overflow).
        assertTrue("Must receive at least some events", received.isNotEmpty())
        assertEquals("First event must be 1 (received immediately)", 1L, received.first())

        // The second event after resuming must be 3 (event 2 was dropped as oldest)
        if (received.size > 1) {
            assertEquals(
                "Second event must be 3 (event 2 dropped by DROP_OLDEST overflow)",
                3L,
                received[1],
            )
        }
    }

    @Test
    fun `overflow policy is DROP_OLDEST not DROP_NEWEST — new event always accepted`() = runBlocking {
        val publisher = StreamDiagnosticsPublisher()
        val received = mutableListOf<Long>()

        val job = launch {
            publisher.events.collect { event ->
                val offset = (event as StreamDiagnosticEvent.SeekRangeRequest).byteOffset
                received.add(offset)
                if (offset == 1L) {
                    delay(300) // pause to fill buffer
                }
                if (received.size >= 17) {
                    throw CancellationException("done")
                }
            }
        }

        delay(20)

        // Emit from a background Thread so the coroutine scheduler can interleave the
        // collector (which must run to consume event 1 and pause) with the producer.
        // tryEmit always returns true with DROP_OLDEST and extraBufferCapacity > 0.
        val emitResults = mutableListOf<Boolean>()
        val producerThread = Thread {
            for (i in 1..18) {
                val ok = publisher.tryEmit(
                    StreamDiagnosticEvent.SeekRangeRequest(byteOffset = i.toLong()),
                )
                emitResults.add(ok)
                if (i == 1) Thread.sleep(50) // give event loop time to deliver event 1
            }
        }
        producerThread.start()

        delay(500)
        producerThread.join()
        job.cancel()
        job.join()

        // All 18 tryEmit calls must return true — DROP_OLDEST always accepts the new event.
        assertTrue("All tryEmit calls must return true with DROP_OLDEST", emitResults.all { it })
        assertEquals("All 18 tryEmit results recorded", 18, emitResults.size)

        // Verify newest event (18) was received, not dropped
        val last = received.lastOrNull()
        assertEquals(
            "Newest event (18) must be received — DROP_OLDEST preserves newest (not DROP_NEWEST)",
            18L,
            last,
        )
    }

    // ========================================================================
    // C. Multiple collectors receive the same events (SharedFlow broadcast)
    // ========================================================================

    @Test
    fun `two concurrent collectors both receive emitted events`() = runBlocking {
        val publisher = StreamDiagnosticsPublisher()
        val collected1 = mutableListOf<StreamDiagnosticEvent>()
        val collected2 = mutableListOf<StreamDiagnosticEvent>()

        val job1 = launch { publisher.events.take(2).toList(collected1) }
        val job2 = launch { publisher.events.take(2).toList(collected2) }

        delay(10) // let both collectors subscribe

        publisher.tryEmit(StreamDiagnosticEvent.SeekRangeRequest(byteOffset = 100L))
        publisher.tryEmit(StreamDiagnosticEvent.SeekUnsupported)

        job1.join()
        job2.join()

        assertEquals(2, collected1.size)
        assertEquals(2, collected2.size)
        assertEquals(collected1, collected2)
    }

    // ========================================================================
    // D. SeekUnsupported (object variant) is correctly emitted
    // ========================================================================

    @Test
    fun `SeekUnsupported object variant is emitted and equals itself`() = runBlocking {
        val publisher = StreamDiagnosticsPublisher()
        val collected = mutableListOf<StreamDiagnosticEvent>()

        val job = launch {
            publisher.events.take(1).toList(collected)
        }
        delay(10)

        publisher.tryEmit(StreamDiagnosticEvent.SeekUnsupported)
        job.join()

        assertEquals(1, collected.size)
        assertTrue(collected[0] is StreamDiagnosticEvent.SeekUnsupported)
    }
}
