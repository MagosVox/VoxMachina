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

package com.voxmachinaaudio.player.engine.workflow

import com.voxmachinaaudio.player.audio.source.network.HttpIntegerStreamSource
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.NetworkOpenGuard
import com.voxmachinaaudio.player.network.stream.StreamHandleRegistry
import com.voxmachinaaudio.player.network.stream.StreamOpenOutcome
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Rite of the Counted Links, Veritas cure round: the HTTP FFmpeg open registers its stream with the
 * NetworkOpenGuard that covered the stream's own open, for the length of the native open (the peek, the tail
 * check, the walk and the light opens read the stream there), and unregisters after it.
 *
 * Float lane: [AndroidPlaybackSourceResolver.openNetworkPipeline] (the non-FLAC arm; its FLAC-fallback reopen arm is
 * not reachable here, because FlacNativeBridge.isAvailable() is not injectable on that path). Integer lane:
 * [NetworkIntegerStreamRouting.openHttpIntegerStreamWithFlacFallback] into openFfmpegIntegerSource, both its direct
 * arm and its libFLAC-fallback reopen arm.
 *
 * **Seam (test-side only, no production change):** the guard's private closeable registry is replaced, by
 * reflection, with a recording list. FFmpeg does not load in the JVM, so the native open fails at once; a cancel
 * "during the native open" is therefore made at the one instant the stream is registered (from inside the
 * registry's add, on the opening thread, under the guard's reentrant lock). That proves the stream is in the guard
 * for the open and that a supersede then closes it; that a real blocked native read ends on that close is the
 * device's proof, not this test's.
 *
 * **Bite:** the control test runs the same recorder over an FFmpeg open without the registration (the pre-cure body,
 * HttpIntegerStreamSource.open() as openFfmpegIntegerSource called it) and shows the recorder sees nothing: with the
 * register line absent, every "registered" assertion here fails; with the unregister line absent, every "nothing left
 * registered" assertion fails.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CountedLinksNativeOpenGuardTest {

    private lateinit var server: MockWebServer
    private val client = OkHttpClient()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** The guard's closeable registry, recorded; optionally cancels the guard at the instant of a registration. */
    private class RecordingCloseables(
        private val supersedeOnRegister: Boolean,
    ) : java.util.ArrayList<AutoCloseable>() {
        lateinit var guard: NetworkOpenGuard
        val registered = mutableListOf<AutoCloseable>()
        val unregistered = mutableListOf<AutoCloseable>()
        val closedAtSupersede = mutableListOf<Boolean>()

        override fun add(element: AutoCloseable): Boolean {
            val added = super.add(element)
            registered += element
            if (supersedeOnRegister) {
                guard.cancel()
                closedAtSupersede += isClosed(element)
            }
            return added
        }

        override fun remove(element: AutoCloseable): Boolean {
            unregistered += element
            return super.remove(element)
        }
    }

    private fun guardWith(recorder: RecordingCloseables): NetworkOpenGuard {
        val guard = NetworkOpenGuard()
        val field = NetworkOpenGuard::class.java.getDeclaredField("closeables")
        field.isAccessible = true
        field.set(guard, recorder)
        recorder.guard = guard
        return guard
    }

    private fun enqueueOgg() {
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("Content-Type", "audio/ogg").setBody("OggS-not-really"),
        )
    }

    private fun openStream(): NetworkInputStream {
        enqueueOgg()
        val outcome = NetworkInputStream.open(url = server.url("/t.ogg").toString(), client = client)
        check(outcome is StreamOpenOutcome.Success) { "Expected Success, got $outcome" }
        return outcome.stream
    }

    private fun openFloat(guard: NetworkOpenGuard) {
        enqueueOgg()
        try {
            AndroidPlaybackSourceResolver(RuntimeEnvironment.getApplication()).openNetworkPipeline(
                uriString = server.url("/t.ogg").toString(),
                advertisedMimeType = "audio/ogg",
                displayName = "t.ogg",
                sourceServerId = null,
                openGuard = guard,
            )
            fail("FFmpeg does not load in the JVM: the native open must fail")
        } catch (e: NetworkPipelineOpenException) {
            assertTrue(
                "the failure is the native open's (NetworkCodecError), not an earlier step: ${e.reason}",
                e.reason is ProbeFailureReason.NetworkCodecError,
            )
        }
    }

    // ── Float lane ──────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `float lane - a supersede during the native open closes the stream`() {
        val recorder = RecordingCloseables(supersedeOnRegister = true)
        val guard = guardWith(recorder)
        openFloat(guard)
        assertEquals("the stream is registered for the native open, once", 1, recorder.registered.size)
        assertTrue("the registered closeable is the opened stream", recorder.registered[0] is NetworkInputStream)
        assertEquals("the supersede closed it while registered", listOf(true), recorder.closedAtSupersede)
        assertTrue(guard.isCancelled)
    }

    @Test
    fun `float lane - the stream is unregistered after the native open`() {
        val recorder = RecordingCloseables(supersedeOnRegister = false)
        val guard = guardWith(recorder)
        openFloat(guard)
        assertEquals("registered once", 1, recorder.registered.size)
        assertEquals("unregistered once", 1, recorder.unregistered.size)
        assertSame("the same stream", recorder.registered[0], recorder.unregistered[0])
        assertTrue("nothing left registered", recorder.isEmpty())
    }

    // ── Integer lane ────────────────────────────────────────────────────────────────────────────────────────────

    private fun openInteger(guard: NetworkOpenGuard, stream: NetworkInputStream, flacFirst: Boolean): Int {
        var reopens = 0
        val result = NetworkIntegerStreamRouting.openHttpIntegerStreamWithFlacFallback(
            networkStream = stream,
            registry = StreamHandleRegistry(),
            routingMimeType = if (flacFirst) "audio/flac" else "audio/ogg",
            logTag = "test",
            flacNativeAvailable = flacFirst,
            openGuard = guard,
            reopenNetworkStream = { reopens++; openStream() },
        )
        assertNull("FFmpeg does not load in the JVM: the integer open yields nothing", result)
        return reopens
    }

    @Test
    fun `integer lane - a supersede during the native open closes the stream`() {
        val recorder = RecordingCloseables(supersedeOnRegister = true)
        val guard = guardWith(recorder)
        val stream = openStream()
        assertEquals(0, openInteger(guard, stream, flacFirst = false))
        assertEquals(1, recorder.registered.size)
        assertSame("the stream handed to openFfmpegIntegerSource is the one registered", stream, recorder.registered[0])
        assertEquals("the supersede closed it while registered", listOf(true), recorder.closedAtSupersede)
    }

    @Test
    fun `integer lane - the stream is unregistered after the native open`() {
        val recorder = RecordingCloseables(supersedeOnRegister = false)
        val guard = guardWith(recorder)
        val stream = openStream()
        assertEquals(0, openInteger(guard, stream, flacFirst = false))
        assertEquals(listOf<AutoCloseable>(stream), recorder.registered)
        assertEquals(listOf<AutoCloseable>(stream), recorder.unregistered)
        assertTrue("nothing left registered", recorder.isEmpty())
    }

    @Test
    fun `integer lane - the libFLAC-fallback reopen registers and unregisters the reopened stream`() {
        val recorder = RecordingCloseables(supersedeOnRegister = false)
        val guard = guardWith(recorder)
        val first = openStream()
        assertEquals("one reopen after the libFLAC failure", 1, openInteger(guard, first, flacFirst = true))
        assertEquals("only the reopened stream reaches the FFmpeg open", 1, recorder.registered.size)
        assertTrue("not the first stream", recorder.registered[0] !== first)
        assertEquals(recorder.registered, recorder.unregistered)
        assertTrue("nothing left registered", recorder.isEmpty())
    }

    // ── Bite control ────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `control - an FFmpeg open without the registration leaves the recorder empty`() {
        val recorder = RecordingCloseables(supersedeOnRegister = true)
        guardWith(recorder)
        val stream = openStream()
        runCatching { HttpIntegerStreamSource(stream, StreamHandleRegistry()).open() }
        assertTrue("no registration reaches the guard", recorder.registered.isEmpty())
        assertTrue("so no supersede can close the stream", recorder.closedAtSupersede.isEmpty())
        assertTrue("and nothing is unregistered", recorder.unregistered.isEmpty())
        runCatching { stream.close() }
    }

    private companion object {
        fun isClosed(c: AutoCloseable): Boolean {
            val f = NetworkInputStream::class.java.getDeclaredField("closed")
            f.isAccessible = true
            return f.getBoolean(c)
        }
    }
}
