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

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for [StreamHandleRegistry].
 *
 * SNC Campaign II Gate 1 — Amendment AQ.
 *
 * These tests exercise the registry in isolation (no native FFmpeg loaded).
 * [NetworkInputStream] instances are created from a [MockWebServer] so we get
 * real objects without requiring native libraries.
 *
 * Invariant I16: registry is app-scoped; tested here as a standalone instance.
 */
class StreamHandleRegistryTest {

    private lateinit var server: MockWebServer
    private lateinit var registry: StreamHandleRegistry
    private val client = OkHttpClient()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        registry = StreamHandleRegistry()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun openStream(): NetworkInputStream {
        server.enqueue(MockResponse().setBody("hello").setResponseCode(200))
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url = url, client = client)
        check(outcome is StreamOpenOutcome.Success) { "Expected Success, got $outcome" }
        return outcome.stream
    }

    // -----------------------------------------------------------------------
    // Register / lookup / unregister basics
    // -----------------------------------------------------------------------

    @Test
    fun `register returns positive handle`() {
        val stream = openStream()
        val handle = registry.register(stream)
        try {
            assert(handle > 0L) { "Expected positive handle, got $handle" }
        } finally {
            stream.close()
        }
    }

    @Test
    fun `lookup after register returns same stream`() {
        val stream = openStream()
        val handle = registry.register(stream)
        try {
            val found = registry.lookup(handle)
            assertNotNull("Expected stream, got null", found)
            assertEquals("Stream identity mismatch", stream, found)
        } finally {
            stream.close()
        }
    }

    @Test
    fun `lookup of unknown handle returns null`() {
        assertNull(registry.lookup(999_999L))
    }

    @Test
    fun `unregister removes stream from registry`() {
        val stream = openStream()
        val handle = registry.register(stream)
        stream.close()
        registry.unregister(handle)
        assertNull("Expected null after unregister", registry.lookup(handle))
    }

    @Test
    fun `size reflects registered stream count`() {
        assertEquals(0, registry.size())
        val stream1 = openStream()
        server.enqueue(MockResponse().setBody("world").setResponseCode(200))
        val stream2 = openStream()
        val h1 = registry.register(stream1)
        assertEquals(1, registry.size())
        val h2 = registry.register(stream2)
        assertEquals(2, registry.size())
        registry.unregister(h1)
        assertEquals(1, registry.size())
        registry.unregister(h2)
        assertEquals(0, registry.size())
        stream1.close()
        stream2.close()
    }

    @Test
    fun `open and close 100 sources leaves registry at baseline`() {
        val baseline = registry.size()
        val streams = mutableListOf<NetworkInputStream>()
        val handles = mutableListOf<Long>()

        repeat(100) {
            server.enqueue(MockResponse().setBody("x").setResponseCode(200))
        }

        repeat(100) {
            val stream = openStream()
            streams.add(stream)
            handles.add(registry.register(stream))
        }

        assertEquals("Registry should have 100 entries", baseline + 100, registry.size())

        handles.forEach { registry.unregister(it) }
        streams.forEach { it.close() }

        assertEquals("Registry should return to baseline after all close()", baseline, registry.size())
    }

    @Test
    fun `unregister is idempotent`() {
        val stream = openStream()
        val handle = registry.register(stream)
        stream.close()
        registry.unregister(handle)
        registry.unregister(handle)  // second call must not throw
        assertNull(registry.lookup(handle))
    }

    @Test
    fun `register issues unique handles`() {
        val streams = mutableListOf<NetworkInputStream>()
        val handles = mutableSetOf<Long>()

        repeat(20) {
            server.enqueue(MockResponse().setBody("y").setResponseCode(200))
        }

        repeat(20) {
            val stream = openStream()
            streams.add(stream)
            val handle = registry.register(stream)
            assert(handle !in handles) { "Duplicate handle issued: $handle" }
            handles.add(handle)
        }

        handles.forEach { registry.unregister(it) }
        streams.forEach { it.close() }
    }

    // -----------------------------------------------------------------------
    // Concurrency safety
    // -----------------------------------------------------------------------

    @Test
    fun `concurrent register and lookup are thread-safe`() {
        val threadCount = 8
        val streamsPerThread = 10
        val executor = Executors.newFixedThreadPool(threadCount)
        val latch = CountDownLatch(threadCount)
        val errors = AtomicInteger(0)
        val totalRegistered = AtomicInteger(0)

        repeat(threadCount * streamsPerThread) {
            server.enqueue(MockResponse().setBody("z").setResponseCode(200))
        }

        repeat(threadCount) {
            executor.submit {
                try {
                    val localHandles = mutableListOf<Long>()
                    val localStreams = mutableListOf<NetworkInputStream>()
                    repeat(streamsPerThread) {
                        val stream = openStream()
                        localStreams.add(stream)
                        val handle = registry.register(stream)
                        localHandles.add(handle)
                        totalRegistered.incrementAndGet()
                    }
                    // Verify each handle is still present
                    localHandles.forEach { h ->
                        if (registry.lookup(h) == null) {
                            errors.incrementAndGet()
                        }
                    }
                    // Unregister and close
                    localHandles.forEach { registry.unregister(it) }
                    localStreams.forEach { it.close() }
                } catch (e: Exception) {
                    errors.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }
        }

        assert(latch.await(15, TimeUnit.SECONDS)) { "Threads did not complete in time" }
        executor.shutdown()

        assertEquals("Thread errors detected", 0, errors.get())
        assertEquals("Registry should be empty after all unregisters", 0, registry.size())
    }
}
