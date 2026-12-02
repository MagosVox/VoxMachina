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

package com.voxmachinaaudio.player.audio.dsd

import com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge.ProcessResult
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Rite of the Shaped Bit, Gate 2-B (Juris P1-C) - a modulator fault on the producer thread reaches the
 * consumer as a TYPED modulator-stall error, never as a silent clean end of stream. The REAL
 * [BufferedDsdByteSourcePipeline] (producer thread, ring, [BufferedDsdByteReader]) runs over a REAL
 * [ModulatingDsdByteReader] whose scripted unit stops making progress; the consumer loop is the
 * assembler's shape (`while (!isExhausted) read`). Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class ModulatorProducerFailureTest {

    private fun modulatingReader(unit: ScriptedModulatorUnit, totalFrames: Long = 10_000_000L) =
        ModulatingDsdByteReader(
            decoder = ScriptedPcmSource(totalFrames = totalFrames),
            target = DsdRate.DSD64,
            modulatorFactory = DsdModulatorFactory { _, _, _ -> unit },
        )

    private fun wrap(upstream: DsdByteReader) = BufferedDsdByteSourcePipeline.wrap(
        upstream = upstream, channelCount = 2, dsdRateHz = DsdRate.DSD64.bitRateHz, dsdRate = DsdRate.DSD64,
        bufferCapacityFrames = 1 shl 20, minReadyFrames = 512, threadName = "producer-failure-test",
    )

    /** The assembler's consumer shape: read until exhausted; returns the exception that ended it, if any. */
    private fun drain(pipeline: BufferedDsdByteSourcePipeline.Pipeline, deadlineMs: Long = 10_000L): Throwable? {
        val source = pipeline.source
        val out = ByteArray(2 * 1024)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs)
        while (!source.isExhausted) {
            if (System.nanoTime() > deadline) throw AssertionError("consumer never finished (not exhausted, nothing raised)")
            try {
                if (source.readBytes(out, 1024) == 0) Thread.sleep(1)
            } catch (e: IllegalStateException) {
                return e
            }
        }
        return null
    }

    /**
     * TA1 (what tested): A modulating reader whose unit makes no progress from its 9th process call (index
     *   8) ends the producer with an exception; the consumer loop `while (!isExhausted) readBytes(...)`
     *   over the real pipeline ends with an IllegalStateException whose message begins with
     *   [ErrorCode.MODULATED_STALL_MARKER] and whose cause is the reader's "no progress" fault - never
     *   with a clean exit; the pipeline records the same exception as `producerFailure`; and the
     *   dispatcher's humanizer files the raised error as E17.
     * TA2 (user-observable): A modulator that breaks mid-track stops the track with the modulator-stall
     *   error and its code, instead of the track quietly ending early as though the song were over.
     * TA3 (semantics): Juris P1-C (a reader fault must be typed E17, never a silent EOS); `charter.B2`.
     */
    @Test
    fun `a producer fault surfaces at the consumer as the typed stall and never as a clean end`() {
        val unit = ScriptedModulatorUnit(channels = 2)
        unit.processHook = { index -> if (index >= 8) ProcessResult(0, 0, 0L, 0L, 0L) else null }
        val pipeline = wrap(modulatingReader(unit))
        try {
            pipeline.startAndAwaitFill(5, TimeUnit.SECONDS)
            val raised = drain(pipeline)
            assertNotNull("the fault must be raised at the consumer, not swallowed as an end of stream", raised)
            assertTrue(raised!!.message!!.startsWith(ErrorCode.MODULATED_STALL_MARKER))
            assertTrue(raised.cause!!.message!!.contains("no progress"))
            // The raise text is cause-neutral and leaks nothing raw: the cause rides `cause`, never the message.
            assertFalse(raised.message!!.contains("no progress"))
            assertFalse(raised.message!!.contains("producer", ignoreCase = true))
            assertEquals(raised.cause, pipeline.producerFailure)
            assertEquals(ErrorCode.MODULATED_STALL, SessionCreationDispatcher.humanizeSessionError(raised as Exception).code)
        } finally {
            pipeline.stopAndJoin()
        }
    }

    /**
     * TA1 (what tested): Until the failure has been raised once, `isExhausted` is false even though the
     *   producer is dead and the ring closed; after the raise the flag follows the ring (the failure is
     *   raised exactly once: a second `readBytes` does not throw it again).
     * TA2 (user-observable): The track cannot be declared finished while a fault is waiting to be
     *   reported, and the report is made once, not on every read.
     * TA3 (semantics): The exhaustion check cannot swallow the failure (the assembler consults
     *   `isExhausted` before reading).
     */
    @Test
    fun `exhaustion stays false until the failure is raised, and it is raised once`() {
        val unit = ScriptedModulatorUnit(channels = 2)
        unit.processHook = { index -> if (index >= 8) ProcessResult(0, 0, 0L, 0L, 0L) else null }
        val pipeline = wrap(modulatingReader(unit))
        try {
            pipeline.startAndAwaitFill(5, TimeUnit.SECONDS)
            pipeline.producerThread.join(10_000L)
            assertFalse("the producer must have ended", pipeline.producerThread.isAlive)
            assertNotNull(pipeline.producerFailure)
            assertFalse("a recorded, unraised failure is not an end of stream", pipeline.source.isExhausted)

            val first = drain(pipeline)
            assertNotNull(first)
            // After the raise the reader no longer insists; a further read must not throw again.
            val out = ByteArray(2 * 1024)
            var again: Throwable? = null
            try {
                pipeline.source.readBytes(out, 1024)
            } catch (e: IllegalStateException) {
                again = e
            }
            assertNull("the failure is raised once", again)
        } finally {
            pipeline.stopAndJoin()
        }
    }

    /**
     * TA1 (what tested): A finite modulating reader that ends cleanly (its decoder exhausted, tail
     *   flushed) is drained by the same loop to a normal exit - the drain returns null - with
     *   `producerFailure` null; a healthy pipeline stopped gracefully records no failure either.
     * TA2 (user-observable): A track that simply ends, ends silently as before; a stop is not an error.
     * TA3 (semantics): "Null while the producer runs, after a graceful stop, and after a teardown-time
     *   close" (the member's KDoc).
     */
    @Test
    fun `a clean end and a graceful stop record no failure`() {
        val finite = wrap(modulatingReader(ScriptedModulatorUnit(channels = 2), totalFrames = 4_000L))
        try {
            finite.startAndAwaitFill(5, TimeUnit.SECONDS)
            assertNull("a clean end must not raise", drain(finite))
            assertNull(finite.producerFailure)
        } finally {
            finite.stopAndJoin()
        }

        val running = wrap(modulatingReader(ScriptedModulatorUnit(channels = 2)))
        running.startAndAwaitFill(5, TimeUnit.SECONDS)
        running.stopAndJoin()
        assertNull(running.producerFailure)
    }

    private class FaultingFileReader : DsdByteReader {
        override val channelCount = 2
        override val dsdRateHz = DsdRate.DSD64.bitRateHz
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isSeekable = false
        override val isExhausted: Boolean = false
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            throw IllegalStateException("file reader fault")
        }
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() {}
    }

    /**
     * TA1 (what tested): A producer EXCEPTION over a NON-modulating upstream (a DSD-file reader) is UNCHANGED by
     *   the seal fixup: the drain ends cleanly (returns null, the ring is closed so `isExhausted` becomes true),
     *   nothing is raised at the consumer; `producerFailure` still records the fault for a diagnostician. This pins
     *   a KNOWN LIMIT, not a correct behaviour. (A producer ERROR does not end this way: see the next test.)
     * TA2 (user-observable): A DSD file whose reader throws an Exception still ends as a clean end of stream: the
     *   track finishes early and the listener is told nothing. That is a defect of the native-DSD file path, NOT
     *   something this test endorses; it is recorded and ruled, and left for its own rite.
     * TA3 (semantics): F-SL-7 (Regent 2026-10-25, "Own rite, ruled limit": an Exception on a native DSD-file
     *   producer still ends as a clean EOS; do not change it here); the ruled disposition lives in
     *   `memory/known-issues/defect_native_dsd_file_reader_exception_silent_eos.md` and reopens in its own rite on
     *   main; campaign section 9 (no behavioural change to the sacred three). If that rite lands, this test is the
     *   one to invert.
     */
    @Test
    fun `a file reader fault keeps its earlier end-of-stream behaviour`() {
        val pipeline = wrap(FaultingFileReader())
        try {
            pipeline.startAndAwaitFill(5, TimeUnit.SECONDS)
            assertNull(drain(pipeline))
            assertNotNull(pipeline.producerFailure)
        } finally {
            pipeline.stopAndJoin()
        }
    }

    private class ErroringFileReader(private val error: Throwable) : DsdByteReader {
        override val channelCount = 2
        override val dsdRateHz = DsdRate.DSD64.bitRateHz
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isSeekable = false
        override val isExhausted: Boolean = false
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int = throw error
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() {}
    }

    /**
     * TA1 (what tested): An ERROR (an AssertionError; a LinkageError is the same class of fault) on the producer
     *   thread of a NON-modulating upstream (a DSD-file reader): the consumer drain ends with an
     *   IllegalStateException whose message begins with [ErrorCode.DSD_FILE_READ_FAILED_MARKER], NOT with the
     *   modulated stall marker, whose cause is that Error - never with a clean exit; the dispatcher's humanizer
     *   files it under the cause-neutral sentence ("DSD file could not be processed", TRANSPORT_ERROR, never E17)
     *   and NOT under the parse-failure sentence ("could not be read - unsupported or corrupt"), because an Error on
     *   the producer thread shows no evidence that the file is bad; the raise leaks no raw text into the message; the
     *   coordinator's raw-text humanizer carries the same arm in front of the parse-failure arm, whose condition
     *   does not name the marker (source pin). The failure is raised once.
     * TA2 (user-observable): A native fault in a DSD file's reader stops the track with a DSD-file error and its
     *   code instead of the track "completing" truncated; the listener is not told about a modulator they are not
     *   using, and is not told the file is unsupported or corrupt when nothing shows that it is.
     * TA3 (semantics): `charter.B2` (reasons named: a failure is named by its typed code and never by a cause the
     *   Engine has not witnessed; an Error on the producer thread shows no evidence about the file) and
     *   `ErrorCode.TRANSPORT_ERROR` (E03), cited only for the typed code the existing cause-neutral DSD-file sentence
     *   is filed under here (the `ERROR_CODES.md` E03 row's packet-size sentence is not what this test asserts); Primus P2-3 (the widened `Throwable` catch
     *   must not turn an Error into a clean COMPLETED off the creed); the existing cause-neutral DSD-file sentence is
     *   reused, not a new one. DECLARED fake: the reader that throws.
     */
    @Test
    fun `an Error on a DSD file reader is raised as the file read error and never as a clean end`() {
        val pipeline = wrap(ErroringFileReader(AssertionError("scripted native fault")))
        try {
            pipeline.startAndAwaitFill(5, TimeUnit.SECONDS)
            val raised = drain(pipeline)
            assertNotNull("the Error must be raised at the consumer, not swallowed as an end of stream", raised)
            assertTrue(raised!!.message!!.startsWith(ErrorCode.DSD_FILE_READ_FAILED_MARKER))
            assertFalse(raised.message!!.contains(ErrorCode.MODULATED_STALL_MARKER))
            assertFalse("the cause rides `cause`, never the message", raised.message!!.contains("scripted"))
            assertTrue(raised.cause is AssertionError)
            assertEquals(raised.cause, pipeline.producerFailure)

            val humanized = SessionCreationDispatcher.humanizeSessionError(raised as Exception)
            assertEquals(ErrorCode.TRANSPORT_ERROR, humanized.code)
            assertTrue(humanized.summary, humanized.summary.contains("DSD file could not be processed"))
            assertFalse("no cause is claimed", humanized.summary.contains("unsupported or corrupt"))
            assertFalse(humanized.summary.contains("could not be read"))

            var again: Throwable? = null
            try {
                pipeline.source.readBytes(ByteArray(2 * 1024), 1024)
            } catch (e: IllegalStateException) {
                again = e
            }
            assertNull("the failure is raised once", again)
        } finally {
            pipeline.stopAndJoin()
        }

        val coordinator = com.voxmachinaaudio.player.doctrine.ShapedBitSources.code(
            com.voxmachinaaudio.player.doctrine.ShapedBitSources.source("engine/coordinator/PlaybackCoordinator.kt"),
        )
        val voice = coordinator.indexOf("\"DSD file could not be processed\"")
        assertTrue("the cause-neutral voice must exist in the raw-text humanizer", voice >= 0)
        assertTrue(
            "the raw-text humanizer must carry the same marker arm",
            coordinator.substring(0, voice).takeLast(400).contains("ErrorCode.DSD_FILE_READ_FAILED_MARKER"),
        )
        val parseFailure = coordinator.indexOf("\"DSD file could not be read")
        assertTrue("the parse-failure voice stays", parseFailure > voice)
        assertFalse(
            "the parse-failure arm's condition does not name the marker",
            coordinator.substring(voice, parseFailure).contains("ErrorCode.DSD_FILE_READ_FAILED_MARKER"),
        )
        val dispatcher = com.voxmachinaaudio.player.doctrine.ShapedBitSources.code(
            com.voxmachinaaudio.player.doctrine.ShapedBitSources.source("engine/session/SessionCreationDispatcher.kt"),
        )
        val dispatcherVoice = dispatcher.indexOf("\"DSD file could not be processed\"")
        val dispatcherParse = dispatcher.indexOf("\"DSD file could not be read")
        assertTrue(dispatcherVoice in 0 until dispatcherParse)
        assertFalse(dispatcher.substring(dispatcherVoice, dispatcherParse).contains("ErrorCode.DSD_FILE_READ_FAILED_MARKER"))
    }

    /**
     * TA1 (what tested): A [BufferedDsdByteReader] whose ring was drained and ended AFTER the producer
     *   recorded its failure (the producer's order: failure first, ring's end second): `isExhausted` is
     *   FALSE, the next `readBytes` raises the stalled-stream error once carrying the cause, and only
     *   then does `isExhausted` read TRUE. Source pin: in `isExhausted` the ring state (`ringDrained`) is
     *   read BEFORE the recorded failure (`hasUnraisedFailure()`).
     * TA2 (user-observable): A modulator fault never reads as the song having ended; it stops the track
     *   with its error.
     * TA3 (semantics): The ring-first / failure-second order of `BufferedDsdByteReader.isExhausted` (Gate
     *   2-B ITEM 3, Logis P1-1): the producer records the failure BEFORE it signals the ring's end, so a
     *   drained ring read first has its failure visible to the check that follows. The interleave itself
     *   (a failure landing BETWEEN the two reads) cannot be forced deterministically over the real
     *   [PcmByteBuffer] and [java.util.concurrent.atomic.AtomicReference] (`get()` is final), so the
     *   ORDER is pinned at source; the sequential half proves the end state.
     */
    @Test
    fun `a recorded failure is raised before the track may read as exhausted and the ring is read first`() {
        val buffer = com.voxmachinaaudio.player.audio.source.PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 1024)
        val failure = IllegalStateException("boom")
        val cell = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val reader = BufferedDsdByteReader(
            channelCount = 2, dsdRateHz = DsdRate.DSD64.bitRateHz, dsdRate = DsdRate.DSD64,
            buffer = buffer, upstream = null, producerFailure = cell,
        )
        cell.set(failure)
        buffer.signalEndOfStream()
        assertFalse("the failure has not been raised yet", reader.isExhausted)
        val raised = try {
            reader.readBytes(ByteArray(2 * 16), 16)
            null
        } catch (e: IllegalStateException) {
            e
        }
        assertNotNull("the recorded failure must be raised, not swallowed", raised)
        assertTrue(raised!!.message!!.startsWith(ErrorCode.MODULATED_STALL_MARKER))
        assertEquals(failure, raised.cause)
        assertTrue("after the raise the track may end", reader.isExhausted)

        val code = com.voxmachinaaudio.player.doctrine.ShapedBitSources.code(
            com.voxmachinaaudio.player.doctrine.ShapedBitSources.source("audio/dsd/BufferedDsdByteReader.kt"),
        )
        val body = code.substring(code.indexOf("override val isExhausted"))
        val ring = body.indexOf("ringDrained")
        val failureCheck = body.indexOf("hasUnraisedFailure()")
        assertTrue("both reads must exist", ring >= 0 && failureCheck >= 0)
        assertTrue("the ring must be read before the failure", ring < failureCheck)
    }

    /**
     * TA1 (what tested): An [Error] (an UnsatisfiedLinkError out of the native unit) on the producer
     *   thread is RECORDED as the producer's failure (the catch is Throwable, not Exception): the
     *   consumer drain ends with the typed stalled-stream error whose cause is that Error, never with a
     *   clean exit; a VirtualMachineError is the only Error class still rethrown (not exercised here).
     * TA2 (user-observable): A native fault in the modulator stops the track with its error and code
     *   instead of the track "completing" early.
     * TA3 (semantics): Gate 2-B ITEM 3 (Scrutator P2-2): an Error must not become a clean COMPLETED.
     *   DECLARED fake: the scripted unit whose process hook throws.
     */
    @Test
    fun `an Error on the producer thread is recorded and raised, not turned into a clean end`() {
        val unit = ScriptedModulatorUnit(channels = 2)
        unit.processHook = { index -> if (index >= 8) throw UnsatisfiedLinkError("scripted native fault") else null }
        val pipeline = wrap(modulatingReader(unit))
        try {
            pipeline.startAndAwaitFill(5, TimeUnit.SECONDS)
            val raised = drain(pipeline)
            assertNotNull("the Error must be raised at the consumer", raised)
            assertTrue(raised!!.message!!.startsWith(ErrorCode.MODULATED_STALL_MARKER))
            assertTrue(raised.cause is UnsatisfiedLinkError)
        } finally {
            pipeline.stopAndJoin()
        }
    }

    /**
     * A decoder whose every read parks until its `close()` (a network read on a stalled socket). When
     * [cancelSafe] it carries the [ConcurrentCloseSafe] marker, as the network decoders do.
     */
    private open class ParkedPcmSource : com.voxmachinaaudio.player.audio.source.SeekablePcmSource {
        override val sampleRateHz = 44_100
        override val channelCount = 2
        override val sourceBitDepth = 16
        override val isExhausted = false
        val parked = java.util.concurrent.CountDownLatch(1)
        val released = java.util.concurrent.CountDownLatch(1)
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            parked.countDown()
            released.await(20, TimeUnit.SECONDS)
            return 0
        }
        override fun seekTo(framePosition: Long) {}
        override fun close() { released.countDown() }
    }

    private class CancelSafeParkedSource : ParkedPcmSource(), com.voxmachinaaudio.player.audio.source.ConcurrentCloseSafe

    /**
     * TA1 (what tested): A producer parked inside a cancel-safe decoder's read (a stalled socket): after
     *   `stopAndJoin(500)` the producer thread is DEAD (the reader forwards the closer's `close()` to the
     *   decoder at once, which unparks the read). The control: the same pipeline over a decoder WITHOUT
     *   the marker (a local-file decoder, whose handle must not be closed under its own read) leaves the
     *   producer thread alive after `stopAndJoin(500)` (the close is deferred to the call's exit), and it
     *   is released afterwards so the test leaves no thread behind.
     * TA2 (user-observable): Skipping or stopping a network track whose server has gone quiet returns
     *   the Engine promptly; it does not wait out the socket timeout while the old track holds the DAC.
     * TA3 (semantics): The cancel-on-close of Gate 2-B ITEM 15a (`ConcurrentCloseSafe`, reader rule 5);
     *   DECLARED fakes: the parked decoder.
     */
    @Test
    fun `a producer parked in a cancel-safe network read is released by stop and join`() {
        val safe = CancelSafeParkedSource()
        val safeReader = ModulatingDsdByteReader(
            decoder = safe, target = DsdRate.DSD64,
            modulatorFactory = DsdModulatorFactory { _, _, _ -> ScriptedModulatorUnit(channels = 2) },
        )
        val pipeline = wrap(safeReader)
        pipeline.startAndAwaitFill(300, TimeUnit.MILLISECONDS)
        assertTrue("the producer must be parked in the read", safe.parked.await(5, TimeUnit.SECONDS))
        pipeline.stopAndJoin(500)
        assertFalse("the cancel-safe close must have released the parked producer", pipeline.producerThread.isAlive)

        val local = ParkedPcmSource()
        val localReader = ModulatingDsdByteReader(
            decoder = local, target = DsdRate.DSD64,
            modulatorFactory = DsdModulatorFactory { _, _, _ -> ScriptedModulatorUnit(channels = 2) },
        )
        val control = wrap(localReader)
        try {
            control.startAndAwaitFill(300, TimeUnit.MILLISECONDS)
            assertTrue(local.parked.await(5, TimeUnit.SECONDS))
            control.stopAndJoin(500)
            assertTrue("control: a decoder without the marker is not closed under its read", control.producerThread.isAlive)
        } finally {
            local.released.countDown()
            control.producerThread.join(5_000)
        }
        assertFalse(control.producerThread.isAlive)
    }
}
