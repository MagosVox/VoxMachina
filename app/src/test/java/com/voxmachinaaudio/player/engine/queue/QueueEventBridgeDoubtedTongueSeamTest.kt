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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
import com.voxmachinaaudio.player.engine.workflow.NetworkPipelineOpenException
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import com.voxmachinaaudio.player.engine.workflow.collapsedSummaryLine
import com.voxmachinaaudio.player.engine.workflow.userVisibleCopy
import com.voxmachinaaudio.player.network.stream.NetworkOpenGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import sun.misc.Unsafe
import java.io.File
import java.io.IOException
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * Rite of the Doubted Tongue, Gate 2 — the Shared Seam as the bridge assembles it.
 *
 * Campaign: `memory/completed/campaign_rite_of_the_doubted_tongue.md`. Attestation standard:
 * `Doctrine/test_attestation_charter.md` — each test below carries TA1/TA2/TA3.
 *
 * **Harness (declared limit).** [QueueEventBridge] cannot be constructed in a JVM test (it
 * needs an Android `Context`); this file reuses [QueueEventBridgeGateBServerIdTest]'s
 * `Unsafe.allocateInstance` + reflection idiom. That reaches `tryParseDsdHeaderSuspending`
 * (internal, called directly) and the two private builders (`buildPipelineForPrewarm`,
 * `buildPipelineForImmediateCut`, invoked reflectively as suspend functions) up to the
 * point where they need engine state. It does NOT reach the cold-start launch body that
 * mints the `EngineError` / ladder / SKIPPED dispatch: that door is pinned by the pure
 * [QueueEventBridge.dsdRefusalErrorCode] selector, the typed copy, the ladder verdict, and
 * a source-structure pin (the idiom of [QueueEventBridgeTeachingCopyDoorPinTest]).
 * The payload type a prewarmed network DSD finally produces is likewise unreachable (it
 * needs the regime classifier's live engine state); the prewarm tests pin that the
 * DSD builder is ENTERED, which is the INV-DT-2 routing decision.
 *
 * **Coda of the Even Interval, F5 (attestation refresh).** Wide Measure appended `wideOutputTargetSnapshot` to the payload builders and gave the bridge two
 * constructor-default fields an `Unsafe` shell never receives. Repair, shell and reflection only: shell via ModulatedBuilderHarness.wideAutoShell(); buildDsdStreamPayload / buildDsdPrewarmPayload looked up and invoked with the trailing WideOutputTarget (AUTO). Every assertion is unchanged.
 * TA1/TA2/TA3 of each test below stand as written; the TA3 declared fake is the allocated shell, which carries NO Wide target (AUTO)
 * and exercises none: Wide-target behaviour stays covered by Wide Measure's own tests.
 */
class QueueEventBridgeDoubtedTongueSeamTest {

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---- Bare-bridge plumbing ----

    private fun setField(bridge: QueueEventBridge, name: String, value: Any?) {
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(bridge, value)
    }

    private fun bareBridge(digitalVolumeProbe: (() -> Boolean)? = null): QueueEventBridge {
        val bridge = ModulatedBuilderHarness.wideAutoShell()
        setField(bridge, "scope", CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        setField(bridge, "getCurrentSpec", { testSpec })
        if (digitalVolumeProbe != null) setField(bridge, "getDigitalVolumeEnabledLive", digitalVolumeProbe)
        return bridge
    }

    private val testSpec = StreamSpec(
        sampleRateHz = 44100, channelCount = 2, subslotSize = 3, bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    private fun failureField(bridge: QueueEventBridge): ProbeFailureReason? =
        QueueEventBridge::class.java.getDeclaredField("lastDsdParseFailure")
            .also { it.isAccessible = true }.get(bridge) as ProbeFailureReason?

    private fun seedFailure(bridge: QueueEventBridge, reason: ProbeFailureReason?) =
        setField(bridge, "lastDsdParseFailure", reason)

    private val staleNetworkFailure = ProbeFailureReason.LocalCodecError("stale stamp from a prior track")

    /** Invokes a private `suspend` method reflectively, unwrapping reflection's wrapper. */
    private suspend fun invokeSuspend(m: Method, target: Any, vararg args: Any?): Any? =
        try {
            suspendCoroutineUninterceptedOrReturn { cont -> m.invoke(target, *args, cont) }
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }

    /** A private `suspend fun` compiles with a trailing Continuation parameter. */
    private fun privateSuspendMethod(name: String, vararg params: Class<*>): Method =
        QueueEventBridge::class.java
            .getDeclaredMethod(name, *params, kotlin.coroutines.Continuation::class.java)
            .also { it.isAccessible = true }

    // ---- Synthetic DSF over the wire ----

    private fun dsf(blockSize: Int = 4096, sampleRateHz: Int = 2_822_400): ByteArray {
        val payload = 4096 * 2
        val dataChunkSize = payload.toLong() + 12L
        val buf = ByteBuffer.allocate(92 + payload).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("DSD ".toByteArray(Charsets.US_ASCII))
        buf.putLong(28L); buf.putLong(92L + dataChunkSize); buf.putLong(0L)
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putLong(52L)
        buf.putInt(1); buf.putInt(0); buf.putInt(2); buf.putInt(2)
        buf.putInt(sampleRateHz); buf.putInt(1); buf.putLong(sampleRateHz.toLong())
        buf.putInt(blockSize); buf.putInt(0)
        buf.put("data".toByteArray(Charsets.US_ASCII)); buf.putLong(dataChunkSize)
        return buf.array()
    }

    private fun serve(bytes: ByteArray, contentType: String = "audio/mpeg") {
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", contentType)
                .setBody(Buffer().write(bytes)),
        )
    }

    /** What a Subsonic server's download URL looks like: extensionless; the title names the track. */
    private fun networkUrl() = server.url("/rest/download.view?id=7").toString()

    // =========================================================================
    // Cold start / immediate cut share this probe (INV-DT-2, INV-DT-3 network lane)
    // =========================================================================

    /**
     * TA1 (what tested): Serves a valid DSF over a local HTTP server with `Content-Type:
     *   audio/mpeg`, an extensionless URL and a title-only name, and calls the bridge's
     *   suspending header probe with MIME `audio/mpeg`; asserts it returns DSD64 info and
     *   leaves no failure stamp.
     * TA2 (user-observable): A DSD album that a home server labels as MP3 is recognised as
     *   DSD when playback starts or when a skip cuts to it, instead of being decoded as
     *   ordinary audio and shown with a clean fidelity readout.
     * TA3 (semantics): INV-DT-2 of `campaign_rite_of_the_doubted_tongue.md` — a server-claimed
     *   MIME never suppresses the DSD byte sniff; Charter §XI.1.
     */
    @Test
    fun `the network probe recognises DSD bytes a server labelled as MP3`() = runBlocking {
        serve(dsf())
        val bridge = bareBridge()
        val info = bridge.tryParseDsdHeaderSuspending(networkUrl(), "Goldberg Variations", "audio/mpeg")
        assertNotNull("INV-DT-2: the byte sniff must run despite the MIME", info)
        assertEquals(DsdRate.DSD64, info!!.dsdRate)
        assertNull("a witnessed DSD is not a failure", failureField(bridge))
    }

    /**
     * TA1 (what tested): Serves a DSF whose block size is 8192 under `audio/mpeg`; calls the
     *   suspending probe with the default sink; asserts null, that the failure stamp is a
     *   typed unsupported-container reason whose message is exactly the reviewed lane-neutral
     *   constant, and that the listener copy carries none of the parser's own diagnostic
     *   nouns (metadata/data offsets, sizes, "block size", the Long.MAX_VALUE guard,
     *   "Malformed", "guard").
     * TA2 (user-observable): A malformed DSD file from a server is refused with a plain,
     *   readable reason on the error band — never raw parser diagnostics — instead of
     *   vanishing into ordinary playback.
     * TA3 (semantics): INV-DT-3 — the previously dead landing pad for a malformed header is
     *   now reached on the network lane, typed (G2 correction W1); the Linguistica
     *   copy-review law (`LINGUISTICA`-marked constant, no internal vocabulary on glass).
     */
    @Test
    fun `a structurally malformed network DSD stamps a typed refusal`() = runBlocking {
        serve(dsf(blockSize = 8192))
        val bridge = bareBridge()
        val info = bridge.tryParseDsdHeaderSuspending(networkUrl(), "Goldberg Variations", "audio/mpeg")
        assertNull(info)
        val stamped = failureField(bridge)
        assertTrue(
            "the stamp must be the typed container refusal, was $stamped",
            stamped is ProbeFailureReason.UnsupportedContainerVariant,
        )
        assertEquals(
            "the network lane stamps the SAME reviewed copy as the local lane",
            QueueEventBridge.DSD_CONTAINER_REFUSED_COPY,
            (stamped as ProbeFailureReason.UnsupportedContainerVariant).message,
        )
        for (banned in listOf("metadataOffset", "dataOffset", "dataSize", "block size", "Long.MAX_VALUE", "Malformed", "guard")) {
            assertFalse("parser diagnostic '$banned' must never reach the listener", stamped.userVisibleCopy().contains(banned))
        }
    }

    /**
     * TA1 (what tested): Serves `fLaC`-magic bytes with `Content-Type: audio/flac` and calls
     *   the suspending probe for a `.flac`-named track with MIME `audio/flac`; asserts null,
     *   no failure stamp, and exactly one request to the server (the single sniff fetch).
     * TA2 (user-observable): An ordinary FLAC album streamed from a home server plays exactly
     *   as before — the stricter DSD witness neither refuses it nor fetches it twice.
     * TA3 (semantics): N1 of the G2 Veritas (Noosphericus) — a correctly labelled network PCM
     *   track is untouched; INV-DT-5/6 (no fabricated DSD, stricter-or-equal witness).
     */
    @Test
    fun `a correctly labelled network FLAC is untouched by the doubted witness`() = runBlocking {
        serve("fLaC".toByteArray(Charsets.US_ASCII) + ByteArray(120), contentType = "audio/flac")
        val bridge = bareBridge()
        val info = bridge.tryParseDsdHeaderSuspending(networkUrl(), "x.flac", "audio/flac")
        assertNull("FLAC bytes are not DSD", info)
        assertNull("a non-DSD track is not a failure", failureField(bridge))
        assertEquals("the sniff fetch is the only request", 1, server.requestCount)
    }

    /**
     * TA1 (what tested): Pre-seeds the cold-start failure field with a stale reason, then
     *   probes a malformed network DSD passing a capturing failure sink; asserts the sink
     *   received the typed refusal and the field still holds the pre-seeded value.
     * TA2 (user-observable): While its header is being read, a track being prepared in the
     *   background can never make the track the listener just started look broken, nor erase
     *   its real error.
     * TA3 (semantics): The G7-P1 cold-start-owned-field race (QueueEventBridge KDoc on the
     *   failure field) — at the probe stage a prewarm must not write what cold start reads.
     */
    @Test
    fun `an injected sink receives the refusal and the cold-start field is untouched`() = runBlocking {
        serve(dsf(blockSize = 8192))
        val bridge = bareBridge()
        seedFailure(bridge, staleNetworkFailure)
        val captured = mutableListOf<ProbeFailureReason>()
        bridge.tryParseDsdHeaderSuspending(
            networkUrl(), "t", "audio/mpeg", failureSink = { captured += it },
        )
        assertEquals(1, captured.size)
        assertTrue(captured[0] is ProbeFailureReason.UnsupportedContainerVariant)
        assertSame("the injected sink must leave the cold-start field alone", staleNetworkFailure, failureField(bridge))
    }

    /**
     * TA1 (what tested): Pre-seeds the failure field with a stale reason (a failed network
     *   track's), then probes a LOCAL `file://` URI with the default sink; asserts the field
     *   is cleared. A second run with a latched (superseded) open guard asserts the stale
     *   value is NOT cleared by the superseded body.
     * TA2 (user-observable): After one network track fails, the next local track is judged
     *   on its own merits and is never refused for the previous track's error; a track the
     *   listener has already skipped past cannot wipe the verdict of the track that replaced it.
     * TA3 (semantics): INV-DT-3 (`lastDsdParseFailure` cleared at the top of EVERY scheme)
     *   and the G7-P1 guard-gated-writer rule.
     */
    @Test
    fun `the failure stamp is cleared for a local scheme, and only by a live lane`() = runBlocking {
        val bridge = bareBridge()
        seedFailure(bridge, staleNetworkFailure)
        bridge.tryParseDsdHeaderSuspending("file:///music/a.dsf", "a.dsf", null)
        assertNull("INV-DT-3: cleared at the top of a local-scheme probe", failureField(bridge))

        seedFailure(bridge, staleNetworkFailure)
        val superseded = NetworkOpenGuard().also { it.cancel() }
        bridge.tryParseDsdHeaderSuspending("file:///music/a.dsf", "a.dsf", null, openGuard = superseded)
        assertSame("a superseded lane must not clear the successor's stamp", staleNetworkFailure, failureField(bridge))
    }

    // =========================================================================
    // Prewarm and immediate-cut builders (Strand C — D6-A)
    // =========================================================================

    private fun prewarmMethod(): Method =
        privateSuspendMethod("buildPipelineForPrewarm", OneFilePlaybackRequest::class.java, NetworkOpenGuard::class.java)

    private fun immediateCutMethod(): Method =
        privateSuspendMethod("buildPipelineForImmediateCut", QueueCommand.ImmediateCutSwap::class.java)

    private class DsdArmReached : RuntimeException("DSD builder entered")

    private fun request(mime: String?) = OneFilePlaybackRequest(
        uriString = networkUrl(), displayName = "Goldberg Variations", mimeType = mime,
    )

    /**
     * TA1 (what tested): Serves a valid DSF under `audio/mpeg` and calls the prewarm
     *   builder (a suspend function) for it, with the live-volume lookup — the first
     *   thing the DSD builder reads — rigged to signal entry; asserts the DSD builder is
     *   entered. A control run with non-DSD bytes asserts it is NOT entered.
     * TA2 (user-observable): A mislabelled network DSD album prepared ahead for gapless
     *   playback arrives as DSD at the track change, not as ordinary audio with a clean
     *   fidelity readout.
     * TA3 (semantics): INV-DT-2 — the prewarm entrance (both the drain-swap and regime-break
     *   arms share this builder) witnesses the bytes, not the server's label. Declared
     *   limit: entry is asserted, not the payload type (unreachable without live engine state).
     */
    @Test
    fun `the prewarm builder routes a mislabelled network DSD to the DSD builder`() = runBlocking {
        serve(dsf())
        val entered = AtomicInteger(0)
        val bridge = bareBridge { entered.incrementAndGet(); throw DsdArmReached() }
        try {
            invokeSuspend(prewarmMethod(), bridge, request("audio/mpeg"), null)
            fail("the rigged DSD builder must have thrown")
        } catch (e: DsdArmReached) {
            // expected: the DSD arm was entered on the strength of the BYTES.
        }
        assertEquals(1, entered.get())

        serve("RIFF".toByteArray(Charsets.US_ASCII) + ByteArray(60))
        val controlEntered = AtomicInteger(0)
        val control = bareBridge { controlEntered.incrementAndGet(); false }
        runCatching { invokeSuspend(prewarmMethod(), control, request("audio/mpeg"), null) }
        assertEquals("non-DSD bytes must stay on the PCM path", 0, controlEntered.get())
    }

    /**
     * TA1 (what tested): Serves a malformed DSF (block size 8192) and then a DSF at an
     *   unmodelled rate (3.072 MHz), calling the prewarm builder for each with the failure
     *   field pre-seeded; asserts each call throws (mentioning the refusal) and the field
     *   keeps its pre-seeded value.
     * TA2 (user-observable): A damaged or unsupported DSD file is not silently prepared as
     *   ordinary audio for the next track; the track is handed to normal playback, which
     *   shows its refusal, and the track already playing is undisturbed.
     * TA3 (semantics): INV-DT-3 (refuse, never fall through to FFmpeg) and the prewarm
     *   refusal idiom (thrown, not recorded) of `campaign_rite_of_the_doubted_tongue.md`;
     *   the probe-stage half of G7-P1 and, since G2B, its payload-stage half (the builders'
     *   refusals are captured and thrown, never stamped - pinned by the sink-routing tests below).
     */
    @Test
    fun `the prewarm builder refuses a malformed or unmodelled-rate DSD by throwing, writing nothing shared at the probe stage`() = runBlocking {
        for ((label, bytes, expected) in listOf(
            Triple("malformed", dsf(blockSize = 8192), "DSD header probe refused"),
            Triple("unmodelled rate", dsf(sampleRateHz = 3_072_000), "unmodelled DSD rate"),
        )) {
            serve(bytes)
            val bridge = bareBridge()
            seedFailure(bridge, staleNetworkFailure)
            try {
                invokeSuspend(prewarmMethod(), bridge, request("audio/mpeg"), null)
                fail("$label: the prewarm builder must throw")
            } catch (e: IllegalStateException) {
                assertTrue("$label: message was '${e.message}'", e.message!!.contains(expected))
            }
            assertSame("$label: prewarm must not touch the cold-start field", staleNetworkFailure, failureField(bridge))
        }
    }

    /**
     * TA1 (what tested): Serves a malformed DSF and calls the immediate-cut builder for a
     *   skip-to-track command; asserts it throws the refusal (which the caller turns into a
     *   cold start) and that the failure field keeps its pre-seeded value.
     * TA2 (user-observable): Skipping straight to a damaged DSD file shows the normal
     *   refusal from the regular start path rather than playing it down-converted.
     * TA3 (semantics): INV-DT-3 of `campaign_rite_of_the_doubted_tongue.md` on the
     *   immediate-cut entrance; G7-P1 (no shared-field write from this lane).
     */
    @Test
    fun `the immediate-cut builder refuses a malformed network DSD by throwing`() = runBlocking {
        serve(dsf(blockSize = 8192))
        val bridge = bareBridge()
        seedFailure(bridge, staleNetworkFailure)
        val command = QueueCommand.ImmediateCutSwap(fromTrack = null, toTrack = request("audio/mpeg"), generation = 1L)
        try {
            invokeSuspend(immediateCutMethod(), bridge, command)
            fail("the immediate-cut builder must throw")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!, e.message!!.contains("ImmediateCutSwap"))
        }
        assertSame(staleNetworkFailure, failureField(bridge))
    }

    // =========================================================================
    // The cold door's readout (R3) — pinned where the door itself is undrivable
    // =========================================================================

    /**
     * TA1 (what tested): Asks the bridge's refusal-code selector for three container
     *   refusals (the reviewed container copy, the unmodelled-rate copy, an arbitrary
     *   message) and for five true network-link reasons (HTTP 500, auth required, transport
     *   error, auth rejected, transcoding); asserts every container refusal gets the
     *   track-rejection code E35 (inside the fold-exempt E20-E39 range, never E15) and every
     *   link reason keeps E15.
     * TA2 (user-observable): The error band for a DSD file the Engine refused — on the
     *   listener's own device or from a server — never says a network probe failed; a
     *   genuinely unreachable, unauthenticated or converted stream still does.
     * TA3 (semantics): R3 of `campaign_rite_of_the_doubted_tongue.md` as amended at G2
     *   (Senioris S-R1: keyed on the REASON, not the URI); `ErrorCode` track-rejection range
     *   E20-E39 (fold-exempt, INV-T1).
     */
    @Test
    fun `a container refusal carries E35 on either lane, every network-link reason carries E15`() {
        for (container in listOf(
            ProbeFailureReason.UnsupportedContainerVariant(QueueEventBridge.DSD_CONTAINER_REFUSED_COPY),
            ProbeFailureReason.UnsupportedContainerVariant(QueueEventBridge.DSD_RATE_UNMODELLED_COPY),
            ProbeFailureReason.UnsupportedContainerVariant("anything"),
        )) {
            val code = QueueEventBridge.dsdRefusalErrorCode(container)
            assertEquals("container refusal: $container", ErrorCode.SKIP_DSD_CONTAINER_REFUSED, code)
            assertNotEquals(ErrorCode.NETWORK_PROBE_FAILED, code)
            assertTrue("fold-exempt track-rejection range", ErrorCode.isTrackRejection(code))
        }
        for (link in listOf(
            ProbeFailureReason.NetworkOpenFailed(500, "Internal Server Error"),
            ProbeFailureReason.NetworkAuthRequired(null),
            ProbeFailureReason.NetworkError(IOException("connection reset")),
            ProbeFailureReason.NetworkAuthRejected(IOException("403"), httpCode = 403),
            ProbeFailureReason.TranscodingRejected(advertised = "audio/x-dsf", observed = "flac"),
        )) {
            assertEquals("link reason: $link", ErrorCode.NETWORK_PROBE_FAILED, QueueEventBridge.dsdRefusalErrorCode(link))
        }
    }

    /**
     * TA1 (what tested): Builds the typed refusal both arms stamp from the reviewed
     *   lane-neutral constant, reads its collapsed summary and full copy, and feeds it to the
     *   rejection ladder below its trip threshold; asserts the full copy is exactly the whole
     *   constant, the collapsed summary is exactly its FIRST sentence, the copy carries no
     *   internal vocabulary, and the ladder returns no halt verdict (the SKIPPED,
     *   auto-advance branch).
     * TA2 (user-observable): The collapsed error card reads one plain sentence — the Engine
     *   could not accept this DSD file's container, so it was not played — and expanding it
     *   adds that the Engine will not hand it to a decoder that would convert it to PCM; the
     *   queue moves on to the next track rather than halting.
     * TA3 (semantics): INV-DT-3 (witnessed readout, track-local SKIPPED) and R3; the Gate 5
     *   collapsed-bubble split (first sentence collapsed, whole copy expanded); ladder
     *   semantics per `RejectionLadder`.
     */
    @Test
    fun `the container refusal copy is plain, splits at its first sentence, and the ladder skips rather than halts`() {
        val reason = ProbeFailureReason.UnsupportedContainerVariant(QueueEventBridge.DSD_CONTAINER_REFUSED_COPY)
        assertEquals("the expanded card shows the whole constant", QueueEventBridge.DSD_CONTAINER_REFUSED_COPY, reason.userVisibleCopy())
        assertEquals(
            "the collapsed card shows the first sentence",
            "The Engine could not accept this DSD file's container, so it was not played.",
            reason.collapsedSummaryLine(),
        )
        assertEquals(
            "the collapsed line is exactly the copy's first sentence",
            reason.userVisibleCopy().substringBefore(". ") + ".",
            reason.collapsedSummaryLine(),
        )
        assertNotEquals("the copy has a second sentence for the expanded card", reason.userVisibleCopy(), reason.collapsedSummaryLine())
        for (banned in listOf("FFmpeg", "parser", "DSF", "DFF", "magic", "chunk", "E15", "Malformed")) {
            assertFalse("copy must carry no internal noun '$banned'", reason.userVisibleCopy().contains(banned))
        }
        val ladder = RejectionLadder(threshold = 3)
        assertNull("below threshold: single SKIPPED dispatch", ladder.recordRejection(reason))
    }

    // =========================================================================
    // INV-DT-3 headline branches, path-level (G2 correction W7a)
    // =========================================================================

    private fun unmodelledRateInfo() = DsdStreamInfo(
        sampleRateHz = 3_072_000L, channelCount = 2, sampleCountPerChannel = 0L, dsdRate = null,
        durationMs = 0L, blockSizePerChannel = 4096, dataOffset = 92L, dataSize = 8192L,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL, bitOrder = DsdBitOrder.LSB_FIRST,
    )

    /** The payload builder, as [QueueEventBridgeGateCCompressedDsdHttpGuardTest] reaches it. */
    private val buildDsdStreamPayloadMethod: Method by lazy {
        QueueEventBridge::class.java.getDeclaredMethod(
            "buildDsdStreamPayload",
            String::class.java,
            DsdStreamInfo::class.java,
            Int::class.javaPrimitiveType,
            NetworkOpenGuard::class.java,
            String::class.java,
            String::class.java,
            Boolean::class.javaPrimitiveType,
            // Rite of the Doubted Tongue, G2B: the required failureSink parameter.
            Function1::class.java,
            com.voxmachinaaudio.player.common.WideOutputTarget::class.java,
        ).also { it.isAccessible = true }
    }

    /**
     * TA1 (what tested): Invokes the bridge's DSD payload builder for a local `.dsf` whose
     *   parsed info carries a null DSD rate (3.072 MHz, outside the modelled table); asserts
     *   it returns null and the cold-start failure field equals the typed unmodelled-rate
     *   refusal built from the reviewed constant. A second run with a latched (superseded)
     *   open guard and a pre-seeded field asserts the field is left exactly as seeded.
     *   The null-rate return precedes every URI parse and open, so the test does no IO.
     * TA2 (user-observable): A DSD file at a rate the Engine does not support is refused
     *   with a plain reason on the error band instead of being quietly played down-converted
     *   as ordinary audio; a track the listener already skipped past cannot overwrite the
     *   verdict of the track that replaced it.
     * TA3 (semantics): INV-DT-3 / R5 of `campaign_rite_of_the_doubted_tongue.md` (an
     *   unmodelled rate is a typed refusal, never a silent PCM fallback — the P-DT-COLD-RATE
     *   finding) and the G7-P1 guard-gated writer.
     */
    @Test
    fun `an unmodelled DSD rate is stamped as a typed refusal before any IO, and only by a live lane`() {
        val bridge = bareBridge()
        val result = buildDsdStreamPayloadMethod.invoke(
            bridge, "file:///m/a.dsf", unmodelledRateInfo(), 2_822_400, null, null, null, false,
            coldStartSink(bridge), com.voxmachinaaudio.player.common.WideOutputTarget.AUTO,
        )
        assertNull("an unmodelled rate yields no payload", result)
        assertEquals(
            ProbeFailureReason.UnsupportedContainerVariant(QueueEventBridge.DSD_RATE_UNMODELLED_COPY),
            failureField(bridge),
        )

        val superseded = bareBridge()
        seedFailure(superseded, staleNetworkFailure)
        val latched = NetworkOpenGuard().also { it.cancel() }
        val again = buildDsdStreamPayloadMethod.invoke(
            superseded, "file:///m/a.dsf", unmodelledRateInfo(), 2_822_400, latched, null, null, false,
            coldStartSink(superseded, latched), com.voxmachinaaudio.player.common.WideOutputTarget.AUTO,
        )
        assertNull(again)
        assertSame("a superseded lane must not stamp over the successor", staleNetworkFailure, failureField(superseded))
    }

    /**
     * TA1 (what tested): Reads the bridge source and asserts all three typed-reason refusal
     *   doors (cold-start parse-failure, cold-start build-failure, and the StartTrack
     *   re-probe's probe-failed door) compute their code once from the keyed-on-reason
     *   selector applied to the typed reason and use it for both the code and the summary
     *   suffix; that no door body contains a hard-coded network or track-rejection code
     *   literal, and the probe-failed door in particular carries no network-code literal; that
     *   the selector takes a reason and never consults the URI; that the failure field is
     *   only cleared through the guarded clear; that the shared probe helper checks
     *   cancellation before each of its throws; and that the prewarm builder holds no
     *   run-blocking bridge and no retired ensure-active holder.
     * TA2 (user-observable): The error band names the right code on every refusal path for
     *   files from either source - a DSD file the Engine refused never reads as a network
     *   failure, wherever in the start sequence it was refused. It also holds the source-level
     *   guards that let a skip cancel a background preparation without leaving a stale failure
     *   showing; that cancellation is proven by the behavioural tests in this file, not by this
     *   textual pin.
     * TA3 (semantics): R3 as amended at G2 (keyed on the reason), INV-DT-3, D6-A and S-R5 of
     *   `campaign_rite_of_the_doubted_tongue.md`, and S-R11 (the probe-failed door joins the
     *   selector); the source-structure pin idiom of the Teaching-Copy door pin.
     */
    @Test
    fun `source pin -- all three typed-reason doors key their code on the reason, the clear is guarded, the helper checks cancellation, prewarm has no runBlocking`() {
        val src = bridgeSource()
        assertEquals(
            "exactly three refusal doors take their code from the selector applied to the typed reason",
            3,
            Regex("""val refusalCode = dsdRefusalErrorCode\((dsdParseFailure|buildFailure|probeResult\.reason)\)""").findAll(src).count(),
        )
        assertEquals("all three doors use the computed code", 3, Regex("""code = refusalCode,""").findAll(src).count())
        assertEquals("all three doors suffix the summary with the computed code", 3, Regex("""\[\${'$'}refusalCode\]""").findAll(src).count())
        // S-R11: the probe-failed door inside the StartTrack body keys on the reason too.
        val startTrackStart = src.indexOf("private fun executeQueueStartTrack(")
        assertTrue("executeQueueStartTrack must exist", startTrackStart >= 0)
        val failedArm = src.indexOf("is ProbeOutcome.Failed ->", startTrackStart)
        assertTrue("the StartTrack probe-failed door must exist", failedArm > startTrackStart)
        val failedDoor = src.substring(failedArm, src.indexOf("else ->", failedArm))
        assertFalse(
            "the probe-failed door must not hard-code the network code (S-R11)",
            failedDoor.contains("code = ErrorCode.NETWORK_PROBE_FAILED"),
        )
        assertFalse(
            "the probe-failed door must not hard-code the track-rejection code",
            failedDoor.contains("ErrorCode.SKIP_DSD_CONTAINER_REFUSED"),
        )
        assertTrue(
            "the probe-failed door must key its code on the typed reason",
            failedDoor.contains("val refusalCode = dsdRefusalErrorCode(probeResult.reason)"),
        )
        for ((anchor, label) in listOf(
            "if (!isDsdPrewarm && command.payload == null && coldDsdStreamInfo == null && dsdParseFailure != null) {" to "parse-failure door",
            "val buildFailure = lastDsdParseFailure" to "build-failure door",
        )) {
            val start = src.indexOf(anchor)
            assertTrue("$label anchor must exist", start >= 0)
            val end = src.indexOf("return@launch", start)
            assertTrue("$label must end in return@launch", end > start)
            val door = src.substring(start, end)
            assertFalse("$label must not hard-code the network code (Logis P2-4)", door.contains("ErrorCode.NETWORK_PROBE_FAILED"))
            assertFalse("$label must not hard-code the track-rejection code", door.contains("ErrorCode.SKIP_DSD_CONTAINER_REFUSED"))
            assertTrue("$label must mint from the computed code", door.contains("code = refusalCode,"))
        }
        assertTrue(
            "the selector is keyed on the typed reason",
            src.contains("internal fun dsdRefusalErrorCode(reason: ProbeFailureReason): String"),
        )
        val selectorStart = src.indexOf("internal fun dsdRefusalErrorCode(")
        val selectorEnd = src.indexOf("internal val queueManager = QueueManager(emptyList())", selectorStart)
        assertTrue(selectorStart in 0 until selectorEnd)
        assertFalse("the selector must never consult the URI scheme", src.substring(selectorStart, selectorEnd).contains("startsWith(\"http"))
        assertEquals(
            "the failure field is cleared in exactly one place - the guarded writer, called with null",
            1,
            Regex("""recordDsdParseFailure\(null, openGuard\)""").findAll(src).count(),
        )
        assertEquals(
            "no direct clear of the cold-start-owned field may remain",
            0,
            Regex("""lastDsdParseFailure = null""").findAll(src).count(),
        )
        assertFalse("the retired prewarm ensure-active holder must be gone", src.contains("pendingPrewarmEnsureActive"))
        val start = src.indexOf("private suspend fun buildPipelineForPrewarm(")
        val end = src.indexOf("private fun buildDsdPrewarmPayload(")
        assertTrue(start in 0 until end)
        val body = src.substring(start, end).lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")
        assertFalse(
            "NEVER bridge the prewarm builder with runBlocking",
            Regex("""runBlocking\s*[({]""").containsMatchIn(body),
        )

        // S-R5: the shared probe helper surfaces cancellation BEFORE each of its throws, so a
        // guard-cancelled header open never becomes a stale Failed over a fresh Idle.
        val helperStart = src.indexOf("private suspend fun probeDsdHeaderOrRefuse(")
        assertTrue("the shared probe helper must exist before the prewarm builder", helperStart in 0 until start)
        val helperLines = src.substring(helperStart, start).lines()
            .map { it.trim() }
            .filterNot { it.startsWith("//") || it.startsWith("*") || it.startsWith("/**") || it.isEmpty() }
        val throwIndices = helperLines.withIndex().filter { it.value.contains("throw IllegalStateException(") }.map { it.index }
        assertEquals("the helper has exactly two refusal throws", 2, throwIndices.size)
        for (i in throwIndices) {
            val preceding = helperLines.subList(maxOf(0, i - 3), i)
            assertTrue(
                "each throw must be preceded by currentCoroutineContext().ensureActive() — found $preceding",
                preceding.any { it.contains("currentCoroutineContext().ensureActive()") },
            )
        }
        assertEquals(
            "exactly one ensureActive per throw in the helper",
            2,
            helperLines.count { it.contains("currentCoroutineContext().ensureActive()") },
        )
    }

    // =========================================================================
    // G2B (b) - the payload builder's refusals are routed through a named sink
    // =========================================================================

    /** The cold-start-owned sink, obtained from the bridge itself (the lane that owns the field). */
    @Suppress("UNCHECKED_CAST")
    private fun coldStartSink(bridge: QueueEventBridge, openGuard: NetworkOpenGuard? = null): (ProbeFailureReason) -> Unit =
        QueueEventBridge::class.java.getDeclaredMethod("coldStartFailureSink", NetworkOpenGuard::class.java)
            .also { it.isAccessible = true }.invoke(bridge, openGuard) as (ProbeFailureReason) -> Unit

    private fun modelledDsd64Info() = DsdStreamInfo(
        sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 0L, dsdRate = DsdRate.DSD64,
        durationMs = 0L, blockSizePerChannel = 4096, dataOffset = 92L, dataSize = 8192L,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL, bitOrder = DsdBitOrder.LSB_FIRST,
    )

    private fun enqueueServerErrors(count: Int) = repeat(count) {
        server.enqueue(MockResponse().setResponseCode(503).setBody("busy"))
    }

    /**
     * TA1 (what tested): Serves HTTP 503 and invokes the payload builder for a modelled DSD64
     *   network track with the COLD-START sink; asserts it returns null, the cold-start
     *   failure field holds a typed open-failed reason carrying code 503, and that the refusal
     *   door's selector maps that reason to the network-link code (E15), with a non-empty
     *   collapsed summary.
     * TA2 (user-observable): When the server fails while a DSD track the listener started is
     *   being opened, the error band names that track's real failure - the server's refusal -
     *   and the queue moves on, instead of the track silently playing as ordinary audio.
     * TA3 (semantics): INV-DT-3 of `campaign_rite_of_the_doubted_tongue.md` at G2B item (b):
     *   cold start remains the one lane that stamps the cold-start-owned field (G7-P1). The
     *   door body itself is undrivable here and is pinned by the source-structure test below.
     */
    @Test
    fun `the cold-start sink stamps a 503 on the DSD payload open and the door maps it to the network code`() {
        enqueueServerErrors(10)
        val bridge = bareBridge()
        val result = buildDsdStreamPayloadMethod.invoke(
            bridge, server.url("/track.dsf").toString(), modelledDsd64Info(), 2_822_400, null, null, null, false,
            coldStartSink(bridge), com.voxmachinaaudio.player.common.WideOutputTarget.AUTO,
        )
        assertNull("a refused open yields no payload", result)
        val stamped = failureField(bridge)
        assertTrue("expected an open-failed reason, was $stamped", stamped is ProbeFailureReason.NetworkOpenFailed)
        assertEquals(503, (stamped as ProbeFailureReason.NetworkOpenFailed).httpCode)
        assertEquals(ErrorCode.NETWORK_PROBE_FAILED, QueueEventBridge.dsdRefusalErrorCode(stamped))
        assertTrue("the collapsed card must say something", stamped.collapsedSummaryLine().isNotBlank())
    }

    /**
     * TA1 (what tested): Pre-seeds the cold-start failure field with nothing, invokes the
     *   payload builder for a DSD file at an unmodelled rate with a CAPTURING sink, and asserts
     *   the sink received exactly one typed unsupported-container reason (the reviewed
     *   unmodelled-rate copy) while the cold-start field stays null.
     * TA2 (user-observable): A background or skip-to-track preparation of an unsupported-rate
     *   DSD file can never write onto the error band of the track the listener is actually
     *   starting; its refusal travels only to the lane that asked for it.
     * TA3 (semantics): INV-DT-3 of `campaign_rite_of_the_doubted_tongue.md` at G2B item (b) and
     *   G7-P1 (the field is cold-start-owned): the builder holds no direct write to it.
     */
    @Test
    fun `a capturing sink receives the unmodelled-rate refusal and the cold-start field stays null`() {
        val bridge = bareBridge()
        val captured = mutableListOf<ProbeFailureReason>()
        val sink: (ProbeFailureReason) -> Unit = { captured += it }
        val result = buildDsdStreamPayloadMethod.invoke(
            bridge, "file:///m/a.dsf", unmodelledRateInfo(), 2_822_400, null, null, null, false, sink, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO,
        )
        assertNull(result)
        assertEquals(
            listOf<ProbeFailureReason>(
                ProbeFailureReason.UnsupportedContainerVariant(QueueEventBridge.DSD_RATE_UNMODELLED_COPY),
            ),
            captured,
        )
        assertNull("the capturing lane must not stamp the cold-start field", failureField(bridge))
    }

    private fun prewarmPayloadMethod(): Method =
        QueueEventBridge::class.java.getDeclaredMethod(
            "buildDsdPrewarmPayload",
            OneFilePlaybackRequest::class.java,
            com.voxmachinaaudio.player.audio.StreamSpec::class.java,
            DsdStreamInfo::class.java,
            NetworkOpenGuard::class.java,
            String::class.java,
            Function0::class.java,
            com.voxmachinaaudio.player.common.WideOutputTarget::class.java,
            java.lang.Boolean.TYPE,   // G2-B: joinPermitted
        ).also { it.isAccessible = true }

    /**
     * TA1 (what tested): Serves HTTP 503 for every request and invokes the prewarm DSD payload
     *   helper for a modelled DSD64 network track on the prewarm lane, with the failure field
     *   pre-seeded. First the shared builder alone (counting the requests one open costs), then
     *   the helper; asserts the helper throws a refusal naming its lane and carrying the typed
     *   open-failed copy, the cold-start field keeps its seeded value, and the helper made no
     *   more requests than the single open (no decimator retry of the refused open).
     * TA2 (user-observable): A server error while the next DSD track is being prepared hands
     *   the track to the normal start path, which shows its own refusal; the track already
     *   playing is undisturbed and the failed open is not retried behind the listener's back.
     * TA3 (semantics): INV-DT-3 and G7-P1 of `campaign_rite_of_the_doubted_tongue.md` at G2B
     *   item (b): a refusal the DoP/Native builder reports is thrown (the
     *   `probeDsdHeaderOrRefuse` idiom), never stamped on the shared field and never taken as
     *   the "no DoP/Native route" fallback.
     */
    @Test
    fun `the prewarm payload helper throws the builder's refusal, stamps nothing, and does not retry the open as a decimator`() {
        enqueueServerErrors(20)
        val bridge = bareBridge { false }
        val url = server.url("/track.dsf").toString()
        val builderRefusals = mutableListOf<ProbeFailureReason>()
        buildDsdStreamPayloadMethod.invoke(
            bridge, url, modelledDsd64Info(), 2_822_400, null, null, null, false,
            { reason: ProbeFailureReason -> builderRefusals += reason }, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO,
        )
        val requestsForOneOpen = server.requestCount
        assertTrue("sanity: one builder open reached the server", requestsForOneOpen >= 1)

        seedFailure(bridge, staleNetworkFailure)
        try {
            prewarmPayloadMethod().invoke(
                bridge,
                OneFilePlaybackRequest(uriString = url, displayName = "t", mimeType = "audio/x-dsf"),
                testSpec, modelledDsd64Info(), null, "DSD prewarm", { }, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO, false,
            )
            fail("the helper must throw the builder's refusal")
        } catch (e: InvocationTargetException) {
            val cause = e.targetException
            assertTrue("expected IllegalStateException, got $cause", cause is IllegalStateException)
            assertTrue(cause.message!!, cause.message!!.contains("DSD prewarm: DSD payload refused"))
            val openFailed = builderRefusals.single()
            assertTrue("expected an open-failed reason, was $openFailed", openFailed is ProbeFailureReason.NetworkOpenFailed)
            assertTrue(
                "the thrown message must carry the typed open-failed copy: ${cause.message}",
                cause.message!!.contains(openFailed.userVisibleCopy()),
            )
        }
        assertSame("the prewarm lane must not touch the cold-start field", staleNetworkFailure, failureField(bridge))
        assertEquals(
            "a refused open must not be retried as a decimator build",
            requestsForOneOpen * 2,
            server.requestCount,
        )
    }

    // =========================================================================
    // G2B correction wave - S-R11 chain, F2 payload release, N1-2 cancellation precedence
    // =========================================================================

    /**
     * TA1 (what tested): Drives the pure session-error humaniser - the second half of the
     *   probe-failed door's chain - with a pipeline-open failure carrying an unsupported-container
     *   reason (the decoded-DSD refusal the resolver raises) and, for contrast, one carrying a
     *   network I/O reason; asserts the container case yields the track-rejection code E35
     *   with an E35 summary suffix and the reviewed copy in the detail, is fold-exempt by
     *   range, and the network case still yields E15 with an E15 suffix.
     * TA2 (user-observable): A stream that turns out to be DSD only once decoding begins is
     *   reported on the error band as a refused track (E35) that is skipped without counting as
     *   a link outage, while a genuinely failed network open still reads as a network failure
     *   (E15); the listener is never told their connection failed because a DSD file was refused.
     * TA3 (semantics): S-R11 of `campaign_rite_of_the_doubted_tongue.md` (the probe-failed door and
     *   its session-error twin key the code on the reason) and R3 as amended at G2; `ErrorCode`
     *   track-rejection range E20-E39 (fold-exempt). The StartTrack body itself is not drivable on
     *   the JVM (declared G2 limit) and is pinned by the source pin above.
     */
    @Test
    fun `the probe-door chain gives an unsupported-container reason E35 and fold-exempt, a network reason E15`() {
        val copy = QueueEventBridge.DSD_CONTAINER_REFUSED_COPY
        val refused = SessionCreationDispatcher.humanizeSessionError(
            NetworkPipelineOpenException(ProbeFailureReason.UnsupportedContainerVariant(copy)),
        )
        assertEquals(ErrorCode.SKIP_DSD_CONTAINER_REFUSED, refused.code)
        assertTrue("summary suffix names E35: ${refused.summary}", refused.summary.endsWith("[${ErrorCode.SKIP_DSD_CONTAINER_REFUSED}]"))
        assertEquals("the detail carries the whole reviewed copy", copy, refused.detail)
        assertTrue("fold-exempt track rejection", ErrorCode.isTrackRejection(refused.code))

        val linkFailure = SessionCreationDispatcher.humanizeSessionError(
            NetworkPipelineOpenException(ProbeFailureReason.NetworkError(IOException("connection reset"))),
        )
        assertEquals(ErrorCode.NETWORK_PROBE_FAILED, linkFailure.code)
        assertTrue("summary suffix names E15: ${linkFailure.summary}", linkFailure.summary.endsWith("[${ErrorCode.NETWORK_PROBE_FAILED}]"))
        assertFalse("a link failure is not a track rejection", ErrorCode.isTrackRejection(linkFailure.code))
    }

    /** The brace-balanced block opening at the first `{` after [anchor], comment lines removed. */
    private fun braceBalancedBlock(src: String, anchor: String): String {
        val anchorAt = src.indexOf(anchor)
        assertTrue("anchor must exist: $anchor", anchorAt >= 0)
        val open = src.indexOf('{', anchorAt)
        var depth = 0
        var i = open
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) break
                }
            }
            i++
        }
        assertEquals("the block must close", 0, depth)
        return src.substring(open, i + 1).lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")
    }

    /**
     * TA1 (what tested): Reads the bridge source and asserts, in the StartTrack re-probe
     *   branch, that the tolerance for an expected re-probe failure is keyed on BOTH a
     *   cold-detected DSD stream and a carried sovereign-decimator payload; that every early
     *   return inside the "probe was not Ready" block is preceded in that block by a release of
     *   the carried payload; and that the quiet-abort return for a superseded start releases
     *   it too.
     * TA2 (user-observable): A gapless network DSD track already prepared for a PCM-only DAC
     *   is not turned away with a refusal card when it starts, and when a start is refused or
     *   superseded the background preparation of that track is torn down instead of left
     *   running (no stuck audio thread, no battery cost behind a skipped track).
     * TA3 (semantics): Logis F2 of the G2B Veritas on `campaign_rite_of_the_doubted_tongue.md`
     *   (a prewarmed decimator payload is a recognised DSD the Engine decimates itself); Rite of
     *   the Single Lifecycle B5 (one owner per payload, released exactly once); StartTrack
     *   body undrivable on the JVM (declared G2 limit), hence a source-structure pin.
     */
    @Test
    fun `source pin -- the re-probe tolerance covers a prewarmed decimator payload and every refusal return releases the carried payload`() {
        val src = bridgeSource()
        val startTrack = src.substring(src.indexOf("private fun executeQueueStartTrack("))
        val toleranceAt = startTrack.indexOf("coldDsdStreamInfo != null ||")
        assertTrue("the tolerance condition must exist", toleranceAt >= 0)
        // G2-B: the condition now spans lines and also names the join form (released by the dispatcher, built cold).
        val toleranceLine = startTrack.substring(toleranceAt, startTrack.indexOf("{", toleranceAt))
        assertTrue(toleranceLine, toleranceLine.contains("coldDsdStreamInfo != null"))
        assertTrue(toleranceLine, toleranceLine.contains("is SessionPayload.DsdPcmFloatPayload"))
        assertTrue(toleranceLine, toleranceLine.contains("is SessionPayload.DsdJoinPayload"))

        val block = braceBalancedBlock(startTrack, "if (probeResult !is ProbeOutcome.Ready)")
        val returns = Regex("""return@launch""").findAll(block).map { it.range.first }.toList()
        assertTrue("the refusal block must contain at least one return", returns.isNotEmpty())
        var previous = 0
        for (at in returns) {
            val segment = block.substring(previous, at)
            assertTrue(
                "every return inside the not-Ready block must be preceded by a release of the carried payload",
                segment.contains("command.payload?.release()"),
            )
            previous = at + "return@launch".length
        }

        val quietAbort = startTrack.indexOf("probe superseded by a newer start")
        assertTrue("the superseded-probe quiet abort must exist", quietAbort >= 0)
        val quietReturn = startTrack.indexOf("return@launch", quietAbort)
        assertTrue(
            "the quiet abort must release the carried payload before it returns",
            startTrack.substring(quietAbort, quietReturn).contains("command.payload?.release()"),
        )
    }

    /**
     * TA1 (what tested): Serves HTTP 503 and invokes the prewarm DSD payload helper with an
     *   ensure-active check that THROWS a cancellation, the failure field pre-seeded; asserts the
     *   helper throws the cancellation (not the refusal), and the field keeps its seeded value.
     * TA2 (user-observable): When the listener skips away while the next DSD track is being
     *   prepared and the server happens to be failing, the preparation simply stops; no stale
     *   error card for the track they have already left.
     * TA3 (semantics): S-R5 / Noosphericus P1-2 of the G2B Veritas on
     *   `campaign_rite_of_the_doubted_tongue.md` (cancellation takes precedence over a
     *   refusal thrown by the helper); INV-DT-3 (nothing is stamped on the cold-start-owned field).
     */
    @Test
    fun `the prewarm payload helper surfaces cancellation ahead of the builder's refusal`() {
        enqueueServerErrors(20)
        val bridge = bareBridge { false }
        val url = server.url("/track.dsf").toString()
        seedFailure(bridge, staleNetworkFailure)
        try {
            prewarmPayloadMethod().invoke(
                bridge,
                OneFilePlaybackRequest(uriString = url, displayName = "t", mimeType = "audio/x-dsf"),
                testSpec, modelledDsd64Info(), null, "DSD prewarm",
                { throw kotlinx.coroutines.CancellationException("test") }, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO, false,
            )
            fail("the helper must throw the cancellation")
        } catch (e: InvocationTargetException) {
            val cause = e.targetException
            assertTrue("expected CancellationException, got $cause", cause is kotlinx.coroutines.CancellationException)
            // CancellationException IS-A IllegalStateException on the JVM, so the type alone cannot
            // tell the two apart: the refusal's own message must be absent.
            assertFalse(
                "cancellation must win over the refusal: ${cause.message}",
                cause.message.orEmpty().contains("DSD payload refused"),
            )
        }
        assertSame("a cancelled preparation must not touch the cold-start field", staleNetworkFailure, failureField(bridge))
    }

    /**
     * TA1 (what tested): Reads the bridge source and counts the two call sites of the prewarm
     *   DSD payload helper and the lines that hand it the calling coroutine's cancellation check;
     *   asserts the counts are equal (and two).
     * TA2 (user-observable): Both ways a DSD track can be prepared in the background - ahead of
     *   a gapless change and for a skip straight to a track - carry the means to stop when the
     *   listener moves on; removing that at either one would let a stale preparation continue
     *   unnoticed.
     * TA3 (semantics): S-R5 / Noosphericus P1-2 of the G2B Veritas on
     *   `campaign_rite_of_the_doubted_tongue.md`: deleting the cancellation hand-off at either
     *   call site must fail a test.
     */
    @Test
    fun `source pin -- both prewarm payload helper call sites pass the caller's cancellation check`() {
        val src = bridgeSource()
        val callSites = Regex("""return buildDsdPrewarmPayload\(""").findAll(src).count()
        val handOffs = Regex("""ensureActive = \{ callerContext\.ensureActive\(\) \}""").findAll(src).count()
        assertEquals("the helper has exactly two call sites", 2, callSites)
        assertEquals("every call site passes the caller's cancellation check", callSites, handOffs)
    }

    private fun bridgeSource(): String {
        val relative = "src/main/java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt"
        val file = listOf(File(relative), File("app/$relative")).firstOrNull { it.exists() }
            ?: throw AssertionError("$relative not found from ${File(".").absolutePath}")
        return file.readText()
    }
}
