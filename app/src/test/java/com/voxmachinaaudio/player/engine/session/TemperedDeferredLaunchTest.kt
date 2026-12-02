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
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason
import com.voxmachinaaudio.player.engine.tempered.TemperedPublisher
import com.voxmachinaaudio.player.engine.tempered.TemperedPublisherTest
import com.voxmachinaaudio.player.engine.tempered.TemperedRowRead
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Basshead's Benediction G2b, the deferred DSD launch (the Regent's "Defer the launch"; Logis P0-1, Juris P1-2): the REAL
 * `executeCreateSession` on the [WideDispatcherShell] with a DoP override spec and no other DSP, the tempered seams
 * replaced by recording ones.
 *
 * TA1:
 * - a DSD launch whose row is not in hand returns without a record and leaves the override spec UNCONSUMED; the read's
 *   continuation re-enters, now with the row in hand, and the demotion decision runs on it (a DAC with no PCM rate
 *   refuses the fallback, so the ladder records DSD_NO_FALLBACK_RATE: the stage alone asked for the float domain);
 * - a launch superseded during its read is dropped at its re-entry: nothing recorded, the spec still unconsumed, and the
 *   newer launch then proceeds.
 * TA2: a DSD track the bass benediction would temper waits at most the bounded read, then is decided on its own row; a
 *   skip during that wait never starts the older track.
 * TA3: execution doc §5.3b (native DSD) and LB3. DECLARED fakes: those of [WideDispatcherShell]; in the first two cases the
 *   read itself is the test's (its continuation is run by hand, and the re-entry runs inline in it, as production's runs on the
 *   read's IO continuation, Rite of the Resumed Print C.1). The no-orchestrator cases below run the REAL [TemperedPublisher] read.
 */
class TemperedDeferredLaunchTest {

    private var shell: WideDispatcherShell? = null
    private val recorded = CopyOnWriteArrayList<TrackRejectionReason>()
    private val continuations = mutableListOf<() -> Unit>()
    private var rowInHand = false

    @After fun tearDown() { shell?.scope?.cancel(); readScope.cancel(); readExecutor.shutdownNow() }

    private val meta = SourceMetadata(
        codec = "DSF", codecClass = CodecClass.UNCOMPRESSED, sampleRateHz = 48_000, bitDepth = null, channelCount = 2,
        durationMs = null, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )
    private val dopSpec = StreamSpec(
        sampleRateHz = 176_400, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.DOP_24,
        endpointAddress = 0x01, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 512,
    )

    private fun shell(): WideDispatcherShell {
        val s = WideDispatcherShell(
            profiles = emptyList(),
            scanner = ScannerResult(profiles = emptyList(), logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = dopSpec.copy(payloadFormat = PayloadFormat.S24_3LE, sampleRateHz = 48_000),
            live = WideOutputTarget.AUTO, policy = FidelityPolicy.SOURCE_MATCHING, dvEnabled = false, sourceMeta = meta,
            dsdInfo = com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo(
                sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L * 300,
                dsdRate = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64, durationMs = 300_000, blockSizePerChannel = 4096,
                dataOffset = 92, dataSize = 2_822_400L * 300 / 8 * 2,
                interleaveMode = com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode.BLOCK_PER_CHANNEL,
                bitOrder = com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST,
            ),
        )
        shell = s
        s.overrideSpec = dopSpec
        fun seam(name: String, value: Any?) =
            SessionCreationDispatcher::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(s.dispatcher, value)
        seam("recordClassifyRejection", { r: TrackRejectionReason -> recorded.add(r); null as com.voxmachinaaudio.player.engine.queue.RejectionLadder.TripVerdict? })
        seam("temperedLaunchNeedsRead", { _: Long, _: FidelityPolicy -> !rowInHand })
        seam("temperedResolvableHeld", { _: Long, _: FidelityPolicy, _: Int -> rowInHand })
        seam("temperedReadForLaunch", { _: Long, then: () -> Unit -> continuations.add(then); Unit })
        return s
    }

    @Test
    fun `a DSD launch with no row in hand defers without consuming its spec, then decides on the row`() {
        val s = shell()
        s.dispatcher.executeCreateSession(1L)
        assertEquals("one bounded read was started", 1, continuations.size)
        assertSame("the spec was peeked, not consumed", dopSpec, s.overrideSpec)
        assertTrue("nothing decided yet", recorded.isEmpty())
        assertEquals("no session was opened", 0, s.opened.size)

        rowInHand = true
        continuations.single().invoke()
        assertTrue("the re-entry ran to its terminal", s.reached.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("the stage alone demoted, and this DAC refuses the fallback", listOf(TrackRejectionReason.DSD_NO_FALLBACK_RATE), recorded.toList())
        assertEquals("deferred once, never again on the re-entry", 1, continuations.size)
    }

    @Test
    fun `a launch superseded during its read is dropped at its re-entry`() {
        val s = shell()
        s.dispatcher.executeCreateSession(1L)
        s.dispatcher.executeCreateSession(2L)
        assertEquals(2, continuations.size)
        rowInHand = true
        continuations[0].invoke()
        assertTrue("the older launch decided nothing", recorded.isEmpty())
        assertSame("and left the spec for the newer one", dopSpec, s.overrideSpec)
        continuations[1].invoke()
        assertTrue(s.reached.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("the newer launch proceeds", listOf(TrackRejectionReason.DSD_NO_FALLBACK_RATE), recorded.toList())
    }

    // ---- Rite of the Resumed Print: the launch with no orchestrator (a cold native/DoP DSD start), on the real read ----

    private val songId = 4_242L
    private val readThreadName = "tempered-launch-read"
    private val readExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, readThreadName) }
    private val readScope = CoroutineScope(SupervisorJob())

    /** The pre-launch section's first decision site after the deferral, by thread: where `recordClassifyRejection` ran. */
    private val decidedOn = CopyOnWriteArrayList<String>()
    private val askedIds = CopyOnWriteArrayList<Long>()

    /**
     * The shell with NO orchestrator (`sourceMeta = null`: the dispatcher's `orchestrator()` is null, as after a cold native/DoP
     * start), the bridge's StartTrack song id [songId] in the `activeStartTrackSongId` supplier, and the tempered seams wired to
     * a REAL [TemperedPublisher] exactly as `PlaybackEngine` wires them (`TemperedWiringTest` pins those lines), its read on a
     * named IO thread. [resolver] is the injected row read (production: the service's DAO read).
     */
    private fun orchestratorlessShell(resolver: suspend (Long) -> TemperedRowRead?): WideDispatcherShell {
        val s = WideDispatcherShell(
            profiles = emptyList(),
            scanner = ScannerResult(profiles = emptyList(), logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = dopSpec.copy(payloadFormat = PayloadFormat.S24_3LE, sampleRateHz = 48_000),
            live = WideOutputTarget.AUTO, policy = FidelityPolicy.SOURCE_MATCHING, dvEnabled = false, sourceMeta = null,
            dsdInfo = com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo(
                sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L * 300,
                dsdRate = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64, durationMs = 300_000, blockSizePerChannel = 4096,
                dataOffset = 92, dataSize = 2_822_400L * 300 / 8 * 2,
                interleaveMode = com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode.BLOCK_PER_CHANNEL,
                bitOrder = com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST,
            ),
        )
        shell = s
        s.overrideSpec = dopSpec
        // The engine's live notch, read by the launch (`temperedSliderLive`) and by the publisher (`slider`), as PlaybackEngine wires both.
        s.slider = 10
        val publisher = TemperedPublisher(
            scope = readScope, currentTrackId = { songId }, slider = { 10 }, policy = { FidelityPolicy.SOURCE_MATCHING },
            io = readExecutor.asCoroutineDispatcher(), coldReadTimeoutMs = 5_000L,
        ).also { it.rowResolver = { id -> askedIds.add(id); resolver(id) } }
        fun seam(name: String, value: Any?) =
            SessionCreationDispatcher::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(s.dispatcher, value)
        seam("activeStartTrackSongId", { songId })
        seam("recordClassifyRejection", { r: TrackRejectionReason ->
            decidedOn.add(Thread.currentThread().name.substringBefore(" @coroutine")); recorded.add(r); null as com.voxmachinaaudio.player.engine.queue.RejectionLadder.TripVerdict?
        })
        seam("temperedLaunchNeedsRead", { id: Long, policy: FidelityPolicy -> publisher.launchNeedsRead(id, policy) })
        seam("temperedResolvableHeld", { id: Long, policy: FidelityPolicy, notch: Int -> publisher.resolvableHeld(id, policy, notch = notch) == true })
        seam("temperedReadForLaunch", { id: Long, then: () -> Unit -> publisher.readForLaunch(id) { continuations.add(then); then() } })
        return s
    }

    /**
     * TA1 (what tested): the real `executeCreateSession` with no orchestrator and the bridge's StartTrack song id 4242: the launch
     *   asks the real publisher for THAT id (not 0), finds no row in hand, defers and starts the real bounded read on the named IO
     *   thread; the read lands the measured row, its continuation re-enters `executeCreateSession(temperedSettled = true)` inline on
     *   that IO thread, and the pre-launch section decides the demotion there: the stage alone asks for the float domain, which this
     *   DAC (no PCM rate) refuses, so the ladder records DSD_NO_FALLBACK_RATE, on the read thread and never on the caller's thread.
     * TA2 (user-observable): with BassPrint on under Source Matching, a measured DSD track started or reached by auto-advance waits up
     *   to the bounded read and is then decided on its own measurement (converted to PCM with BassPrint sounding where the DAC can take
     *   it), and the USB probe of that launch never runs on the UI thread.
     * TA3 (semantics): `campaign_rite_of_the_resumed_print.md` §3 B.2 and C.1, invariants I4 and I6; Benediction LB3 and "Defer the
     *   launch". DECLARED fakes: those of [WideDispatcherShell]; the row read (the service's DAO read) returns the scanned fixture row.
     */
    @Test
    fun `a DSD launch with no orchestrator reads its own song's row, then relaunches on the read's IO thread and demotes`() {
        val s = orchestratorlessShell { TemperedRowRead(TemperedPublisherTest.SCANNED) }
        s.dispatcher.executeCreateSession(1L)
        assertTrue("the re-entry ran to its terminal", s.reached.await(20, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("the read asked for the StartTrack's song, never 0", listOf(songId), askedIds.toList())
        assertEquals("deferred once, re-entered once", 1, continuations.size)
        assertEquals("the stage alone demoted, and this DAC refuses the fallback", listOf(TrackRejectionReason.DSD_NO_FALLBACK_RATE), recorded.toList())
        assertEquals("the pre-launch section ran on the read's IO continuation", listOf(readThreadName), decidedOn.toList())
        assertNotEquals("and not on the caller's thread", Thread.currentThread().name, decidedOn.single())
    }

    /**
     * TA1 (what tested): the same orchestrator-less launch, but its read is still in flight when the read's scope is cancelled (the
     *   engine torn down): the real publisher's read coroutine ends cancelled, its continuation is never run, nothing re-enters
     *   `executeCreateSession`, nothing is decided, no terminal is reached, and the override spec is still unconsumed.
     * TA2 (user-observable): a track whose launch was waiting for its measurement when playback was torn down (the service stopped,
     *   the DAC unplugged) never starts afterwards on its own.
     * TA3 (semantics): campaign §3 C.2 (a cancelled read never re-enters; preflight Logis P2, Juris P1-4). DECLARED fakes: those of
     *   [WideDispatcherShell]; the row read is a test-held suspension.
     */
    @Test
    fun `a launch whose read is cancelled relaunches nothing`() {
        val reading = java.util.concurrent.CountDownLatch(1)
        val never = CompletableDeferred<TemperedRowRead?>()
        val s = orchestratorlessShell { reading.countDown(); never.await() }
        s.dispatcher.executeCreateSession(1L)
        assertTrue("the read is in flight", reading.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val reads = readScope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList()
        readScope.cancel()
        kotlinx.coroutines.runBlocking { reads.forEach { it.join() } }
        assertTrue("the continuation never ran", continuations.isEmpty())
        assertTrue("nothing was decided", recorded.isEmpty())
        assertEquals("no terminal, no build", 1L, s.reached.count)
        assertSame("the spec was never consumed", dopSpec, s.overrideSpec)
    }
}
