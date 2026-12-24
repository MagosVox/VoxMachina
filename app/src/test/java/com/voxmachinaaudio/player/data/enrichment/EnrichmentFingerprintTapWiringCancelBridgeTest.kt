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

package com.voxmachinaaudio.player.data.enrichment

import com.voxmachinaaudio.player.data.loudness.TempoDecodeTap
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import java.lang.reflect.Proxy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Abiding Measure G3 (L11; I-AM-19): the cancel bridge at the shared seam
 * [EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap], asserted AT THE SEAM, so the queue scanner and the
 * fingerprint worker (which never pass the parameter) are proven by the default and the library arm by the flag.
 *
 * The decoder double blocks inside `measure` on a plain latch (a real blocking call on a pool thread) and counts `cancel()`
 * calls. With `releaseOnCancel` the double returns as the real decoder does once cancelled; without it the test opens the latch
 * itself, so a caller cancelled mid-decode with the bridge OFF is shown to wait for the decode and to tell it nothing.
 * Both overrides are made together, as the decoder's KDoc requires.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentFingerprintTapWiringCancelBridgeTest {

    private class BlockingDecoder(private val releaseOnCancel: Boolean, private val throwsAtEnd: Boolean = false) :
        LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()) {
        val cancelCalls = AtomicInteger(0)
        val measureCalls = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)

        override fun cancel() {
            cancelCalls.incrementAndGet()
            super.cancel()
            if (releaseOnCancel) proceed.countDown()
        }

        override fun measure(
            uriString: String, displayName: String, requestMimeType: String?, producerPriority: Int,
            requestCompressionType: String?, durationMs: Long, onProgress: (Float) -> Unit,
            fingerprintTap: FingerprintDecodeTap?,
            tempoTap: TempoDecodeTap?,
        ): Result? {
            measureCalls.incrementAndGet()
            entered.countDown()
            check(proceed.await(5, TimeUnit.SECONDS)) { "the decode was never released" }
            if (throwsAtEnd) throw IllegalStateException("decode blew up")
            return Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
        }
    }

    /** The seam call; with [bridge] false the parameter is OMITTED, so the default itself is what the test exercises. */
    private suspend fun callSeam(decoder: LoudnessMeasurementDecoder, bridge: Boolean): LoudnessMeasurementDecoder.Result? =
        if (bridge) {
            EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
                decoder = decoder, songId = 1L, uriString = "content://stub/1", displayName = "t",
                requestMimeType = "audio/flac", producerPriority = 10, cancelDecoderOnCancellation = true,
            )
        } else {
            EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
                decoder = decoder, songId = 1L, uriString = "content://stub/1", displayName = "t",
                requestMimeType = "audio/flac", producerPriority = 10,
            )
        }

    private class Call(val job: Job, val result: AtomicReference<LoudnessMeasurementDecoder.Result?>, val cancelled: AtomicReference<CancellationException?>)

    private fun start(scope: CoroutineScope, decoder: LoudnessMeasurementDecoder, bridge: Boolean): Call {
        val result = AtomicReference<LoudnessMeasurementDecoder.Result?>(null)
        val cancelled = AtomicReference<CancellationException?>(null)
        val job = scope.launch(Dispatchers.IO) {
            try {
                result.set(callSeam(decoder, bridge))
            } catch (e: CancellationException) {
                cancelled.set(e)
                throw e
            }
        }
        return Call(job, result, cancelled)
    }

    private fun join(job: Job) = runBlocking { withTimeout(15_000) { job.join() } }

    // TA1: the seam with its parameter at the DEFAULT (never named); the calling coroutine is cancelled while the decoder is blocked
    //      inside measure; then the decoder is released; asserts cancel() was called zero times, measure ran once, and the call
    //      returned the decoder's result (the call is the original direct, uninterruptible one).
    // TA2: the queue scanner's and the fingerprint worker's decodes behave exactly as before: a cancelled caller waits for the
    //      decode and the playing queue's measurement is neither cut short nor re-run.
    // TA3: I-AM-19 (with the parameter at its default the seam behaves as before); L11 ("off by default").
    @Test
    fun `with the parameter at its default a cancelled caller does not cancel the decoder`() {
        val decoder = BlockingDecoder(releaseOnCancel = false)
        val job = Job()
        val call = start(CoroutineScope(Dispatchers.Default + job), decoder, bridge = false)
        assertTrue(decoder.entered.await(10, TimeUnit.SECONDS))
        job.cancel()
        assertEquals("no cancel() while blocked", 0, decoder.cancelCalls.get())
        decoder.proceed.countDown()
        join(call.job)

        assertEquals("cancel() was never called", 0, decoder.cancelCalls.get())
        assertEquals(1, decoder.measureCalls.get())
        assertNotNull("the direct call returned the decoder's result", call.result.get())
    }

    // TA1: the same scenario with the parameter ON; the decoder returns only once cancel() arrives; asserts cancel() was called
    //      exactly once, the call ended in a CancellationException, and the decoder's returned result was dropped (no result).
    // TA2: a stopped library measurement stops the track in decode at its next slice and keeps nothing from it.
    // TA3: L11; I-AM-18 at the seam; the positive control of the default-off test above (same scenario, only the flag differs).
    @Test
    fun `with the bridge on a cancelled caller cancels the decoder once and the result is dropped`() {
        val decoder = BlockingDecoder(releaseOnCancel = true)
        val job = Job()
        val call = start(CoroutineScope(Dispatchers.Default + job), decoder, bridge = true)
        assertTrue(decoder.entered.await(10, TimeUnit.SECONDS))
        job.cancel()
        join(call.job)

        assertEquals(1, decoder.cancelCalls.get())
        assertNotNull("the call ended in the caller's cancellation", call.cancelled.get())
        assertNull("no result was handed back", call.result.get())
    }

    // TA1: the bridge ON and nothing cancelled; the decoder is released normally; asserts the result is returned and cancel() was
    //      never called.
    // TA2: a measurement that is not stopped is untouched by the bridge: the same level lands.
    // TA3: L11 ("the bridge fires on coroutine cancellation only"); I-AM-24 at the seam (normal completion cancels nothing).
    @Test
    fun `with the bridge on and no cancellation the decode completes and cancel is never called`() {
        val decoder = BlockingDecoder(releaseOnCancel = true)
        val call = start(CoroutineScope(Dispatchers.Default + Job()), decoder, bridge = true)
        assertTrue(decoder.entered.await(10, TimeUnit.SECONDS))
        decoder.proceed.countDown()
        join(call.job)

        assertNotNull(call.result.get())
        assertNull(call.cancelled.get())
        assertEquals(0, decoder.cancelCalls.get())
    }

    // TA1: the bridge ON and the caller already cancelled when the seam is called; asserts measure() is never entered and the call
    //      ends in a CancellationException; the same already-cancelled call with the bridge OFF DOES enter measure (unchanged).
    // TA2: a stop that lands before a track begins starts no decode of it (library arm), while the queue scanner is unchanged.
    // TA3: L11 ("a caller already cancelled starts no decode"); I-AM-19 (OFF is as before).
    @Test
    fun `a caller already cancelled starts no decode with the bridge on and is unchanged with it off`() {
        for ((bridge, wantMeasureCalls) in listOf(true to 0, false to 1)) {
            val decoder = BlockingDecoder(releaseOnCancel = true)
            decoder.proceed.countDown()
            val job = Job()
            val result = AtomicReference<LoudnessMeasurementDecoder.Result?>(null)
            val cancelled = AtomicReference<CancellationException?>(null)
            val scope = CoroutineScope(Dispatchers.Default + job)
            val started = CountDownLatch(1)
            val go = CountDownLatch(1)
            val child = scope.launch(Dispatchers.IO) {
                started.countDown()
                go.await()
                try {
                    result.set(callSeam(decoder, bridge))
                } catch (e: CancellationException) {
                    cancelled.set(e)
                    throw e
                }
            }
            assertTrue(started.await(10, TimeUnit.SECONDS))
            job.cancel()
            go.countDown()
            join(child)

            assertEquals("bridge=$bridge: measure calls", wantMeasureCalls, decoder.measureCalls.get())
            if (bridge) assertNotNull("bridge on: cancelled", cancelled.get()) else assertFalse("bridge off: not interrupted", cancelled.get() != null)
        }
    }

    /**
     * A PendingEnrichmentDao that answers null to everything and records each method called (suspend or not): an ADMITTED tap
     * (enrichment on, a wired dao) so a FAILED outcome WOULD be written if the seam reached its failure bookkeeping.
     */
    private fun recordingDao(calls: MutableList<String>): PendingEnrichmentDao =
        Proxy.newProxyInstance(PendingEnrichmentDao::class.java.classLoader, arrayOf(PendingEnrichmentDao::class.java)) { _, m, _ ->
            calls += m.name
            null
        } as PendingEnrichmentDao

    private suspend fun callSeamAdmitted(decoder: LoudnessMeasurementDecoder, dao: PendingEnrichmentDao): LoudnessMeasurementDecoder.Result? =
        EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap(
            decoder = decoder, songId = 1L, uriString = "content://stub/1", displayName = "t",
            requestMimeType = "audio/flac", producerPriority = 10,
            pendingEnrichmentDao = dao, enrichmentEnabledProvider = { true }, cancelDecoderOnCancellation = true,
        )

    // TA1: the bridge ON with an admitted tap (enrichment on, a recording dao); the decoder blocks in measure, the caller is cancelled
    //      (which calls cancel()), and the decoder then THROWS; asserts the caller ends in a CancellationException (not the decoder's
    //      IllegalStateException) and the dao saw no call other than the admission read findBySongId (no FAILED outcome written).
    // TA2: a stopped library measurement whose decode dies on the way out is reported as a stop, never as an unreadable file: the
    //      track is not struck and not marked failed for fingerprinting.
    // TA3: L11 ("nothing is committed and nothing is charged for such a track"); I-AM-18 at the seam; the bridge's catch-and-resume
    //      shape (a bare rethrow would surface the decoder's exception and write FAILED).
    @Test
    fun `a decode that throws after the caller was cancelled ends as the cancellation and records nothing`() {
        val decoder = BlockingDecoder(releaseOnCancel = true, throwsAtEnd = true)
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val dao = recordingDao(calls)
        val seen = AtomicReference<Throwable?>(null)
        val job = Job()
        val child = CoroutineScope(Dispatchers.Default + job).launch(Dispatchers.IO) {
            try {
                callSeamAdmitted(decoder, dao)
            } catch (t: Throwable) {
                seen.set(t)
                throw t
            }
        }
        assertTrue(decoder.entered.await(10, TimeUnit.SECONDS))
        job.cancel()
        join(child)

        assertTrue("the caller saw the cancellation, not the decode's throw: ${seen.get()}", seen.get() is CancellationException)
        assertEquals("cancel() reached the decoder once", 1, decoder.cancelCalls.get())
        assertEquals("no bookkeeping beyond the admission read", emptyList<String>(), calls.filter { it != "findBySongId" })
    }

    // TA1: the bridge ON with an admitted tap, the caller NOT cancelled, and the decoder throws; asserts the caller sees that very
    //      exception (IllegalStateException "decode blew up"), cancel() was never called, and the dao saw a failure-outcome write
    //      (a call other than findBySongId), as before the bridge.
    // TA2: a file that genuinely cannot be decoded is still reported to the caller's own failure accounting and marked failed once,
    //      so a bad file is not decoded forever.
    // TA3: L11 ("a throw inside is handed to the caller unchanged"); the P2 fold's FAILED-then-rethrow rule; I-AM-19's counterpart.
    @Test
    fun `a decode that throws with the caller not cancelled reaches the caller unchanged and records FAILED`() {
        val decoder = BlockingDecoder(releaseOnCancel = true, throwsAtEnd = true)
        decoder.proceed.countDown()
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val dao = recordingDao(calls)
        val seen = AtomicReference<Throwable?>(null)
        val child = CoroutineScope(Dispatchers.Default + Job()).launch(Dispatchers.IO) {
            try {
                callSeamAdmitted(decoder, dao)
            } catch (t: Throwable) {
                seen.set(t)
            }
        }
        join(child)

        assertTrue("the decode's own exception: ${seen.get()}", seen.get() is IllegalStateException && seen.get()!!.message == "decode blew up")
        assertEquals(0, decoder.cancelCalls.get())
        assertTrue("a FAILED outcome was written: $calls", calls.any { it != "findBySongId" })
    }
}
