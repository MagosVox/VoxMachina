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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.queue.QueueEvent
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Rite of the Resumed Print, three cures, L2 (I2), as carried by the Rite of the Held Start (I4): a launch deferred for its
 * BassPrint row whose re-entry throws in the pre-launch section is ended by the entry catch of `executeCreateSession` (the
 * re-entry is itself a call of that public entry; the Three Cures' catch in `deferForTemperedRead` was lifted there), exactly as
 * the Three Cures ended it: SKIPPED with the skip card, or CANCELLED, the prewarm payload released.
 *
 * Harness: the REAL `executeCreateSession` on the [WideDispatcherShell] with a DoP override spec and NO orchestrator (a cold
 * native/DoP DSD start), the row not in hand, so the launch defers. The read is the test's: its continuation is run by hand on the
 * test thread, as production's runs on the read's IO coroutine (outside the bridge's catch; inline, when the read is skipped, inside
 * it: the entry catch ends the fault first either way). The fault is raised ONCE by the `consumePendingDvSnapshot` seam on the
 * re-entry: the first statement after the launch record, the guards and the spec consumption, before `runLaunch` (the provisional
 * UAC probe's section). One-shot, because the entry catch's skip calls the same seam again to clear the pending snapshot (as the
 * bridge's catch clears it), and that call must return. DECLARED fakes (TA3): those of [WideDispatcherShell], and the recording
 * `dispatchQueueEvent`, `addCoordinatorError` and `recordRejection` seams (a null trip: below the halt threshold).
 */
class TemperedDeferredReentryFaultTest {

    private var shell: WideDispatcherShell? = null
    private val continuations = CopyOnWriteArrayList<() -> Unit>()
    private val queueTerminals = CopyOnWriteArrayList<SessionOutcome>()
    private val cards = CopyOnWriteArrayList<String>()
    private val rejections = CopyOnWriteArrayList<ProbeFailureReason?>()
    /** The prewarm slot as the engine holds it (`claimPrewarmPayload` takes it, as `getAndSet(null)` does), and its byte stream. */
    private val prewarmClosed = java.util.concurrent.atomic.AtomicBoolean(false)
    private val prewarmSlot = java.util.concurrent.atomic.AtomicReference<SessionPayload?>(null)
    private val claims = java.util.concurrent.atomic.AtomicInteger(0)
    /** Raised once by the re-entry's DV snapshot read when set (taken as it is raised): the pre-launch section's fault. */
    private val fault = java.util.concurrent.atomic.AtomicReference<(() -> Exception)?>(null)
    /** Every call of the `consumePendingDvSnapshot` seam, the throwing one included. */
    private val dvConsumes = java.util.concurrent.atomic.AtomicInteger(0)

    @After fun tearDown() { shell?.scope?.cancel() }

    private val dopSpec = StreamSpec(
        sampleRateHz = 176_400, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.DOP_24,
        endpointAddress = 0x01, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 512,
    )

    private fun shell(): WideDispatcherShell {
        val s = WideDispatcherShell(
            profiles = emptyList(),
            scanner = ScannerResult(profiles = emptyList(), logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = dopSpec.copy(payloadFormat = PayloadFormat.S24_3LE, sampleRateHz = 48_000),
            live = WideOutputTarget.AUTO, policy = FidelityPolicy.SOURCE_MATCHING, dvEnabled = false, sourceMeta = null,
        )
        shell = s
        s.overrideSpec = dopSpec
        fun seam(name: String, value: Any?) =
            SessionCreationDispatcher::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(s.dispatcher, value)
        seam("temperedLaunchNeedsRead", { _: Long, _: FidelityPolicy -> true })
        seam("temperedReadForLaunch", { _: Long, then: () -> Unit -> continuations.add(then); Unit })
        seam("consumePendingDvSnapshot", { dvConsumes.incrementAndGet(); fault.getAndSet(null)?.let { throw it() }; null as Boolean? })
        seam("claimPrewarmPayload", { claims.incrementAndGet(); prewarmSlot.getAndSet(null) })
        seam("dispatchQueueEvent", { e: QueueEvent -> if (e is QueueEvent.SessionTerminated) queueTerminals.add(e.outcome); Unit })
        seam("addCoordinatorError", { m: String -> cards.add(m); Unit })
        seam("recordRejection", { r: ProbeFailureReason? ->
            rejections.add(r); null as com.voxmachinaaudio.player.engine.queue.RejectionLadder.TripVerdict?
        })
        return s
    }

    /** Defers the launch, arms [fault], runs the read's continuation; what escaped it (null when nothing did). */
    private fun deferThenFail(s: WideDispatcherShell, raise: () -> Exception): Throwable? {
        s.dispatcher.executeCreateSession(1L)
        assertEquals("the launch deferred for its row", 1, continuations.size)
        assertTrue("nothing published at the deferral", s.terminals.isEmpty() && queueTerminals.isEmpty())
        fault.set(raise)
        return runCatching { continuations.single().invoke() }.exceptionOrNull()
    }

    /**
     * TA1 (what tested): the real deferred launch re-enters `executeCreateSession(temperedSettled = true)` from the read's
     *   continuation and throws in its pre-launch section. Nothing escapes the continuation; exactly ONE coordinator
     *   SessionTerminated(SKIPPED), exactly one queue SessionTerminated(SKIPPED), one skip card (the no-orchestrator fallback of
     *   `skipTrackAfterColdBuildFailure`) and one ladder rejection are published. On 213d7b1b8 the throw escapes the continuation
     *   (into the read coroutine's handler, which only logs) and nothing is published.
     * TA2 (user-observable): a DSD track whose launch waited for its BassPrint measurement and then failed is skipped with the skip
     *   card and the queue moves on, where before it stayed "starting" forever, silent.
     * TA3 (semantics): `campaign_rite_of_the_resumed_print_three_cures.md` §3 L2 and invariant I2 (one coordinator terminal and the
     *   matching queue terminal, as the bridge's outer catch gives the same throw with the row in hand). DECLARED fakes: class KDoc.
     */
    @Test
    fun `a deferred re-entry that throws is skipped once, on the coordinator and the queue, with the skip card`() {
        val s = shell()
        val escaped = deferThenFail(s) { IllegalStateException("provisional probe fault") }
        assertNull("the fault is ended in the deferral, not thrown out of it: $escaped", escaped)
        assertEquals("one coordinator terminal, SKIPPED", listOf("SKIPPED"), s.terminals.toList())
        assertEquals("the queue's matching terminal", listOf(SessionOutcome.SKIPPED), queueTerminals.toList())
        assertEquals("the skip card", listOf("Track skipped - the file is missing or was deleted. Refresh the Census."), cards.toList())
        assertEquals("one ladder rejection, untyped", listOf<ProbeFailureReason?>(null), rejections.toList())
        // Rite of the Held Start §3.1: the entry catch's skip clears the pending DV snapshot (the re-entry's throwing read, then
        // the skip's clear); on 00c6fcf12 the deferral's own catch did not clear it (one read).
        assertEquals("the skip clears the pending DV snapshot", 2, dvConsumes.get())
    }

    /**
     * TA1 (what tested): the same throw, raised after the launch's guard was cancelled (`cancelSessionCreationJob`, the engine's
     *   stop) inside the failing seam: exactly one coordinator SessionTerminated(CANCELLED); no queue terminal, no card, no
     *   rejection; nothing escapes. On 213d7b1b8 the throw escapes and nothing is published.
     * TA2 (user-observable): a deferred DSD start the listener had already stopped or skipped, failing afterwards, shows nothing
     *   and moves nothing: the newer command owns what plays.
     * TA3 (semantics): campaign §3 L2 ("a cancelled guard publishes CANCELLED"); the Single Lifecycle rule that a CANCELLED
     *   terminal is log-only and carries no queue-side event (`publishTerminal` KDoc).
     */
    @Test
    fun `a deferred re-entry that throws after its guard was cancelled reports CANCELLED and nothing else`() {
        val s = shell()
        val escaped = deferThenFail(s) { s.dispatcher.cancelSessionCreationJob(); IllegalStateException("fault after the stop") }
        assertNull("nothing escaped: $escaped", escaped)
        assertEquals("one coordinator terminal, CANCELLED", listOf("CANCELLED"), s.terminals.toList())
        assertTrue("no queue terminal: $queueTerminals", queueTerminals.isEmpty())
        assertTrue("no card: $cards", cards.isEmpty())
        assertTrue("no rejection: $rejections", rejections.isEmpty())
        assertEquals("the CANCELLED branch clears nothing (the re-entry's read only)", 1, dvConsumes.get())
    }

    /** Parks an unclaimed DoP prewarm payload whose byte stream records its close (the payload's release). */
    private fun parkPrewarmPayload() {
        val info = com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo(
            sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L * 300,
            dsdRate = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64, durationMs = 300_000, blockSizePerChannel = 4096,
            dataOffset = 92, dataSize = 2_822_400L * 300 / 8 * 2,
            interleaveMode = com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode.BLOCK_PER_CHANNEL,
            bitOrder = com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST,
        )
        val stream = object : java.io.ByteArrayInputStream(ByteArray(0)) { override fun close() { prewarmClosed.set(true) } }
        prewarmSlot.set(SessionPayload.DopPayload(com.voxmachinaaudio.player.audio.dsd.DsdByteSource(stream, info), info,
            com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64))
    }

    /**
     * TA1 (what tested): with an unclaimed DoP payload parked in the prewarm slot, a throwing deferred re-entry's skip claims the
     *   slot once and releases the payload (its byte source is closed); the slot is empty afterwards. With the guard cancelled
     *   before the throw, the CANCELLED branch claims nothing and the payload stays parked, unreleased.
     * TA2 (user-observable): a deferred DSD start that fails and is skipped does not leave the next track's opened file held
     *   when no further start arrives (the queue's last track, a halt); a stopped one leaves the slot to the command that stopped it.
     * TA3 (semantics): campaign "Veritas cure round" (Juris P2-c), as the dispatcher's other pre-launch skips release (B5).
     *   DECLARED fakes: class KDoc, and the `claimPrewarmPayload` slot.
     */
    @Test
    fun `the deferred re-entry's skip releases the unclaimed prewarm payload, and its CANCELLED branch does not`() {
        parkPrewarmPayload()
        val s = shell()
        assertNull(deferThenFail(s) { IllegalStateException("provisional probe fault") })
        assertEquals(listOf("SKIPPED"), s.terminals.toList())
        assertEquals("the skip claimed the slot once", 1, claims.get())
        assertTrue("and released the payload", prewarmClosed.get())
        assertNull("the slot is empty", prewarmSlot.get())

        shell?.scope?.cancel()
        continuations.clear(); queueTerminals.clear(); cards.clear(); rejections.clear(); claims.set(0); prewarmClosed.set(false); fault.set(null)
        parkPrewarmPayload()
        val c = shell()
        assertNull(deferThenFail(c) { c.dispatcher.cancelSessionCreationJob(); IllegalStateException("fault after the stop") })
        assertEquals(listOf("CANCELLED"), c.terminals.toList())
        assertEquals("the CANCELLED branch claims nothing", 0, claims.get())
        assertFalse("nor releases the payload", prewarmClosed.get())
        assertTrue("which stays parked", prewarmSlot.get() != null)
    }

    /**
     * TA1 (what tested): the read's continuation runs on an IO coroutine of a scope whose exception handler records (as
     *   production's read runs on the engine scope). The re-entry throws BEFORE its record exists (the dispatcher's diagnostics
     *   publisher nulled after the deferral: the record's start-mark read is the re-entry's first statement), so the entry catch
     *   names no open record and rethrows. Requires: the deferral's own catch logs it only; nothing reaches the scope's handler;
     *   no coordinator or queue terminal, card, rejection or prewarm claim. On the build before the Veritas cure round (no
     *   catch around the re-entry) the rethrow reaches the handler.
     * TA2 (user-observable): none: a launch with no record shows nothing and ends nothing, as before the rite.
     * TA3 (semantics): `campaign_rite_of_the_held_start.md` §3.1 (no open record: rethrown, then logged only on the deferred IO
     *   path, as before this rite); Juris P1 of its Veritas round. DECLARED fakes: class KDoc, the recording scope, the nulled
     *   `diagnosticsPublisher` (the stand-in for any pre-record fault).
     */
    @Test
    fun `a deferred re-entry fault with no open record on the IO path is logged only`() {
        val s = shell()
        val handled = CopyOnWriteArrayList<Throwable>()
        val io = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() +
            kotlinx.coroutines.CoroutineExceptionHandler { _, t -> handled.add(t) })
        val ran = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        SessionCreationDispatcher::class.java.getDeclaredField("temperedReadForLaunch").also { it.isAccessible = true }
            .set(s.dispatcher, { _: Long, then: () -> Unit ->
                io.launch(kotlinx.coroutines.Dispatchers.IO) { try { go.await(10, java.util.concurrent.TimeUnit.SECONDS); then() } finally { ran.countDown() } }; Unit
            })
        try {
            s.dispatcher.executeCreateSession(1L)
            SessionCreationDispatcher::class.java.getDeclaredField("diagnosticsPublisher").also { it.isAccessible = true }
                .set(s.dispatcher, null)
            go.countDown()
            assertTrue("the re-entry ran on the IO coroutine", ran.await(10, java.util.concurrent.TimeUnit.SECONDS))
            runBlocking { io.coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.join() } }
            assertTrue("nothing reached the scope's handler: $handled", handled.isEmpty())
            assertTrue("no coordinator terminal: ${s.terminals}", s.terminals.isEmpty())
            assertTrue("no queue terminal, card or rejection", queueTerminals.isEmpty() && cards.isEmpty() && rejections.isEmpty())
            assertEquals("nothing claimed", 0, claims.get())
        } finally {
            io.cancel()
        }
    }

    /**
     * TA1 (what tested): a CancellationException raised in the re-entry is rethrown out of the continuation unchanged, and the
     *   catch publishes nothing (no terminal, card or rejection).
     * TA2 (user-observable): a launch torn down mid-flight is never turned into a skip card.
     * TA3 (semantics): campaign §3 L2 (`if (e is CancellationException) throw e`). Unchanged from 213d7b1b8, where nothing
     *   caught it either: this pins that the new catch does not swallow cancellation.
     */
    @Test
    fun `a cancellation in the deferred re-entry is rethrown and publishes nothing`() {
        val s = shell()
        val escaped = deferThenFail(s) { CancellationException("torn down") }
        assertTrue("the cancellation is rethrown: $escaped", escaped is CancellationException)
        assertTrue("no terminal: ${s.terminals}", s.terminals.isEmpty())
        assertTrue("no queue terminal, card or rejection", queueTerminals.isEmpty() && cards.isEmpty() && rejections.isEmpty())
    }
}
