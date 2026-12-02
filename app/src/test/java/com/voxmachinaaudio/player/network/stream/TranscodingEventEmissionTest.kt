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

import com.voxmachinaaudio.player.audio.source.network.TranscodingDetector
import com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for transcoding event emission from [TranscodingDetector].
 *
 * SNC Campaign II Gate 3 — Amendment AS. Verifies that the event-emission logic in
 * [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline]
 * produces the correct [StreamDiagnosticEvent] variant based on the
 * [TranscodingVerdict] returned by [TranscodingDetector.compare].
 *
 * Because [AndroidPlaybackSourceResolver.openNetworkPipeline] depends on Android context,
 * OkHttp, native FFmpeg, and the Application singleton, these tests exercise the
 * emission logic inline rather than through the full resolver. The emission mapping
 * is a pure when-branch; testing it directly is simpler and more robust than
 * mocking the entire resolver stack.
 *
 * **Scenarios:**
 * 1. Matching Content-Type → verdict Clean → no emission.
 * 2. Mismatch Content-Type → verdict Transcoded → TranscodingDetected(advertised, observed)
 *    emitted with ORIGINAL (pre-normalisation) strings.
 * 3. Missing Content-Type → verdict Unverifiable → TranscodingUnverifiable(advertised) emitted.
 * 4. Null publisher → no emission, no crash (null-safe path).
 *
 * **SharedFlow subscribe-before-emit discipline:**
 * [StreamDiagnosticsPublisher] is a MutableSharedFlow with no replay. Late subscribers
 * (those that subscribe after tryEmit has been called) will not see events emitted before
 * their subscription. Every test here launches a collector coroutine BEFORE calling
 * [emitTranscodingEvent], yields with [delay] to guarantee the collector has subscribed,
 * then emits. The collector is cancelled after a short window to terminate collection.
 *
 * Uses [runBlocking] throughout to avoid TestCoroutineScheduler timing complexity.
 */
class TranscodingEventEmissionTest {

    // ========================================================================
    // 1. Clean verdict → no emission
    // ========================================================================

    @Test
    fun `clean verdict produces no emission`() = runBlocking {
        val publisher = StreamDiagnosticsPublisher()
        val advertised = "audio/flac"
        val observed = "audio/flac"

        val verdict = TranscodingDetector.compare(advertised, observed)
        assertEquals(TranscodingVerdict.Clean, verdict)

        val collected = mutableListOf<StreamDiagnosticEvent>()
        val job = launch {
            publisher.events.collect { event ->
                collected.add(event)
                if (collected.size >= 16) throw CancellationException("capacity limit")
            }
        }

        // Let collector subscribe before emitting
        delay(10)

        // Apply the same emission logic as AndroidPlaybackSourceResolver.openNetworkPipeline
        emitTranscodingEvent(publisher, verdict, advertised)

        // Short window for any events to arrive
        delay(50)
        job.cancel()
        job.join()

        assertEquals("No events expected for Clean verdict", 0, collected.size)
    }

    // ========================================================================
    // 2. Transcoded verdict → TranscodingDetected with original strings
    // ========================================================================

    @Test
    fun `transcoded verdict emits TranscodingDetected with original advertised and observed strings`() = runBlocking {
        val publisher = StreamDiagnosticsPublisher()
        val advertised = "audio/flac"
        val observed = "audio/mpeg"

        val verdict = TranscodingDetector.compare(advertised, observed)
        assertTrue("Expected Transcoded verdict, got $verdict", verdict is TranscodingVerdict.Transcoded)

        val collected = mutableListOf<StreamDiagnosticEvent>()
        val job = launch {
            publisher.events.collect { event ->
                collected.add(event)
                throw CancellationException("got one")
            }
        }

        delay(10) // let collector subscribe

        emitTranscodingEvent(publisher, verdict, advertised)

        job.join()

        assertEquals("One event expected for Transcoded verdict", 1, collected.size)

        val event = collected[0]
        assertTrue("Expected TranscodingDetected, got $event", event is StreamDiagnosticEvent.TranscodingDetected)
        val detected = event as StreamDiagnosticEvent.TranscodingDetected
        assertEquals("Advertised string must match original (pre-normalisation)", advertised, detected.advertised)
        assertEquals("Observed string must match original (pre-normalisation)", observed, detected.observed)
    }

    // ========================================================================
    // 3. Unverifiable verdict → TranscodingUnverifiable with advertised MIME
    // ========================================================================

    @Test
    fun `unverifiable verdict emits TranscodingUnverifiable with advertised MIME`() = runBlocking {
        val publisher = StreamDiagnosticsPublisher()
        val advertised = "audio/flac"
        val observed: String? = null  // Server omitted Content-Type

        val verdict = TranscodingDetector.compare(advertised, observed)
        assertTrue("Expected Unverifiable verdict, got $verdict", verdict is TranscodingVerdict.Unverifiable)

        val collected = mutableListOf<StreamDiagnosticEvent>()
        val job = launch {
            publisher.events.collect { event ->
                collected.add(event)
                throw CancellationException("got one")
            }
        }

        delay(10) // let collector subscribe

        emitTranscodingEvent(publisher, verdict, advertised)

        job.join()

        assertEquals("One event expected for Unverifiable verdict", 1, collected.size)

        val event = collected[0]
        assertTrue("Expected TranscodingUnverifiable, got $event", event is StreamDiagnosticEvent.TranscodingUnverifiable)
        val unverifiable = event as StreamDiagnosticEvent.TranscodingUnverifiable
        assertEquals("Advertised MIME must be carried", advertised, unverifiable.advertised)
    }

    @Test
    fun `unverifiable verdict with null advertised MIME carries null`() = runBlocking {
        val publisher = StreamDiagnosticsPublisher()
        val advertised: String? = null  // DIDL-Lite omitted protocolInfo MIME
        val observed: String? = null    // Server omitted Content-Type

        val verdict = TranscodingDetector.compare(advertised, observed)
        assertTrue("Expected Unverifiable verdict, got $verdict", verdict is TranscodingVerdict.Unverifiable)

        val collected = mutableListOf<StreamDiagnosticEvent>()
        val job = launch {
            publisher.events.collect { event ->
                collected.add(event)
                throw CancellationException("got one")
            }
        }

        delay(10) // let collector subscribe

        emitTranscodingEvent(publisher, verdict, advertised)

        job.join()

        assertEquals("One event expected", 1, collected.size)
        val event = collected[0] as StreamDiagnosticEvent.TranscodingUnverifiable
        assertEquals("Advertised must be null when DIDL-Lite had no MIME", null, event.advertised)
    }

    // ========================================================================
    // 4. Null publisher → no emission, no crash
    // ========================================================================

    @Test
    fun `null publisher produces no emissions and no crash`() {
        val publisher: StreamDiagnosticsPublisher? = null
        val verdict = TranscodingDetector.compare("audio/flac", "audio/mpeg")

        // Must not throw
        emitTranscodingEvent(publisher, verdict, "audio/flac")
        // No assertions on events — publisher is null, nothing to collect
    }

    // ========================================================================
    // Helpers — mirrors the emission logic in AndroidPlaybackSourceResolver
    // ========================================================================

    /**
     * Replicates the transcoding emission when-branch from
     * [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline].
     *
     * Testing this logic inline avoids the full resolver stack (Context, OkHttp, native FFmpeg)
     * while directly verifying the emit contract. The when-branch is a pure mapping from verdict
     * to event variant; it does not read any external state.
     */
    private fun emitTranscodingEvent(
        publisher: StreamDiagnosticsPublisher?,
        verdict: TranscodingVerdict,
        advertisedMimeType: String?,
    ) {
        when (verdict) {
            is TranscodingVerdict.Transcoded ->
                publisher?.tryEmit(
                    StreamDiagnosticEvent.TranscodingDetected(
                        advertised = verdict.advertised,
                        observed = verdict.observed,
                    )
                )
            is TranscodingVerdict.Unverifiable ->
                publisher?.tryEmit(
                    StreamDiagnosticEvent.TranscodingUnverifiable(advertised = advertisedMimeType)
                )
            TranscodingVerdict.Clean -> { /* silence = clean signal */ }
        }
    }
}
