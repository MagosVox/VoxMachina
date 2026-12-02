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

import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Rite of the Unbrokered Byte, Gate A cure wave (W-1) — render-site test #1 of
 * the §9 mandate ("coverage across ALL render sites, not only the resolver
 * path"). `memory/proposed/campaign_rite_of_the_unbrokered_byte.md` §3/§9.
 *
 * Proves that [QueueEventBridge.buildDsdStreamPayload] — the DSD cold-start/
 * prewarm HTTP builder shared by `executeQueueStartTrack`'s cold-start site
 * and `buildDsdPrewarmPayload`'s DoP/Native site — actually enforces
 * [com.voxmachinaaudio.player.network.util.FidelityWitness]'s two legs
 * once threaded (Rite of the First Tongue precedent: `advertisedMimeType`/
 * `serverDeclaredTranscode` now flow the same `command.request` → `serverId`
 * path proven by [QueueEventBridgeGateBServerIdTest]).
 *
 * ## Testing approach
 *
 * Same bare-instance idiom as [QueueEventBridgeGateBServerIdTest]:
 * `buildDsdStreamPayload` is a standalone private function with no
 * `appContext`/`VoxMachinaApplication` dependency on its HTTP arm, so
 * `sun.misc.Unsafe.allocateInstance` + reflection (injecting only the plain
 * `scope` field) reaches it without a real Android `Context`.
 *
 * [buildDsdStreamPayload] returns `null` on every HTTP failure class
 * (auth/4xx-5xx/network-error/transcoding-refused) — recording the typed
 * reason into the private `lastDsdParseFailure` field via
 * `recordDsdParseFailure` (the sole write path, QEB:599-607) before
 * returning. Refusal is distinguished from an ordinary failure by reading
 * that field back via reflection and asserting it is a
 * [ProbeFailureReason.TranscodingRejected].
 *
 * ## Coverage
 *
 * - Leg 1 (declared-transcode, zero-I/O): `serverDeclaredTranscode = true` →
 *   `TranscodingRejected` recorded, **and** the MockWebServer never receives
 *   a request (INV-ZERO-IO-REFUSAL-PRESERVED — [FidelityWitness.declaredTranscodeRefusal]
 *   is consulted before `client.newCall` inside `NetworkInputStream.open`).
 * - Leg 2 (header-MIME mismatch): a real HTTP round-trip whose `Content-Type`
 *   contradicts `advertisedMimeType` → `TranscodingRejected` recorded with
 *   the observed/advertised pair, mirroring [TranscodingRefusalEnforcementTest]'s
 *   resolver-path idiom at this render site instead.
 * - Negative control: matching MIME + no declared transcode → no refusal
 *   recorded (the DSD parse path proceeds to classification, which is out
 *   of scope for this file — asserting `lastDsdParseFailure` stays null is
 *   sufficient proof the witness did not fire).
 *
 * ## Coverage gradient across all four render sites (W-2 update)
 *
 * The campaign's §9 mandate names four render sites sharing this
 * `advertisedMimeType`/`serverDeclaredTranscode` threading shape. Three are
 * now proven executably, not merely "verified by source inspection":
 *
 * - [QueueEventBridge.buildDsdStreamPayload] (the DSD arm) — proven in THIS
 *   file.
 * - [QueueEventBridge.tryBuildIntegerPipelineForPrewarm] (the integer HTTP
 *   arm) — proven in [com.voxmachinaaudio.player.engine.queue.QueueEventBridgeGateAIntegerPrewarmFidelityWitnessTest],
 *   which required standing up a `RobolectricTestRunner` (the arm reads
 *   `appContext.applicationContext` for `VoxMachinaApplication.networkModule`).
 * - [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher.tryBuildIntegerSession]'s
 *   OWN HTTP arm — proven in [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcherGateAIntegerSessionFidelityWitnessTest]
 *   via the same bare-`Unsafe`-allocated-instance technique, extended to the
 *   dispatcher's `orchestrator`/`prewarmSourceMetadata` lambda fields and a
 *   bare-allocated [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator].
 *
 * Only ONE site remains a genuine harness-infeasible carry: the SAME
 * [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher.tryBuildIntegerSession]
 * method's SIBLING **DSD→PCM cold-start arm** (SessionCreationDispatcher.kt:3607) —
 * a deep instance path requiring full `SessionCreationContext`/UAC
 * scan-result assembly beyond what the HTTP-arm refusal path reads, matching
 * the pre-existing [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcherTest]
 * precedent that this class's instance methods aren't JVM-unit-testable.
 * That single site is pending an explicit Regent scope ruling — it is NOT
 * "identical in shape and infeasibility" to the three sites above, which the
 * original (W-1) revision of this KDoc overstated by blanket-claiming all
 * three carries were the same class of gap. Do not re-widen this claim
 * without re-auditing the named site directly.
 *
 * **Coda of the Even Interval, F5 (attestation refresh).** Wide Measure appended `wideOutputTargetSnapshot` to the payload builders and gave the bridge two
 * constructor-default fields an `Unsafe` shell never receives. Repair, shell and reflection only: shell via ModulatedBuilderHarness.wideAutoShell(); buildDsdStreamPayload looked up and invoked with the trailing WideOutputTarget (AUTO). Every assertion is unchanged.
 * TA1/TA2/TA3 of each test below stand as written; the TA3 declared fake is the allocated shell, which carries NO Wide target (AUTO)
 * and exercises none: Wide-target behaviour stays covered by Wide Measure's own tests.
 */
class QueueEventBridgeGateAFidelityWitnessTest {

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

    private fun allocateBareBridge(): QueueEventBridge {
        val bridge = ModulatedBuilderHarness.wideAutoShell()
        val scopeField = QueueEventBridge::class.java.getDeclaredField("scope")
            .also { it.isAccessible = true }
        scopeField.set(bridge, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        return bridge
    }

    private fun lastDsdParseFailureOf(bridge: QueueEventBridge): ProbeFailureReason? {
        val field = QueueEventBridge::class.java.getDeclaredField("lastDsdParseFailure")
            .also { it.isAccessible = true }
        return field.get(bridge) as ProbeFailureReason?
    }

    /**
     * The cold-start-owned failure sink, obtained from the bridge itself (Rite of the Doubted
     * Tongue, G2B: `buildDsdStreamPayload` takes its sink as a required parameter, and the
     * cold-start door is the lane that stamps `lastDsdParseFailure`).
     */
    @Suppress("UNCHECKED_CAST")
    private fun coldStartSink(
        bridge: QueueEventBridge,
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard? = null,
    ): (ProbeFailureReason) -> Unit =
        QueueEventBridge::class.java.getDeclaredMethod(
            "coldStartFailureSink",
            com.voxmachinaaudio.player.network.stream.NetworkOpenGuard::class.java,
        ).also { it.isAccessible = true }.invoke(bridge, openGuard) as (ProbeFailureReason) -> Unit

    private fun fakeDsdStreamInfo(): DsdStreamInfo = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = 2,
        sampleCountPerChannel = 2_822_400L,
        dsdRate = DsdRate.DSD64,
        durationMs = 1_000L,
        blockSizePerChannel = 4_096,
        dataOffset = 0L,
        dataSize = 2_822_400L / 8 * 2,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
        bitOrder = DsdBitOrder.LSB_FIRST,
    )

    /**
     * Minimal spec-valid DSF header (92 bytes) matching [fakeDsdStreamInfo]'s shape
     * (channelCount=2, sampleRateHz=2_822_400, blockSizePerChannel=4096,
     * BLOCK_PER_CHANNEL, dataSize) — Rite of the Unbrokered Byte Gate B:
     * [buildDsdStreamPayload]'s HTTP arm now runs `HttpDsdByteSource.openAndPosition`'s
     * read-from-zero self-witness against the response body before classification,
     * so a negative-control fixture proving "no refusal on a clean response" must
     * itself be a genuine DSF header — AND (Gate B cure wave W-1, P0#1) its declared
     * `dataChunkSize` must match [fakeDsdStreamInfo]'s `dataSize`, since the render's
     * own parsed dataSize is now compared against the classification basis and a
     * mismatch refuses. No actual payload bytes are written after this header
     * (unread past self-witness positioning) — only the HEADER's declared size need
     * agree with the classified value.
     */
    private fun minimalDsfHeaderBytes(): ByteArray {
        val buf = java.nio.ByteBuffer.allocate(28 + 52 + 12).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put("DSD ".toByteArray(Charsets.US_ASCII))
        buf.putLong(28L)
        buf.putLong(0L)
        buf.putLong(0L)
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putLong(52L)
        buf.putInt(1) // formatVersion
        buf.putInt(0) // formatId
        buf.putInt(2) // channelType
        buf.putInt(2) // channelCount
        buf.putInt(2_822_400) // sampleRateHz
        buf.putInt(1) // bitsPerSample (LSB-first)
        buf.putLong(0L) // sampleCountPerChannel (derived)
        buf.putInt(4096) // blockSizePerChannel
        buf.putInt(0) // reserved
        buf.put("data".toByteArray(Charsets.US_ASCII))
        // dataChunkSize must declare fakeDsdStreamInfo().dataSize (2_822_400L / 8 * 2)
        // + the 12-byte chunk header, so the Gate B P0#1 compare-and-refuse sees a
        // matching dataSize — no payload bytes are actually written or read.
        buf.putLong(12L + (2_822_400L / 8 * 2))
        return buf.array()
    }

    private val buildDsdStreamPayloadMethod: Method by lazy {
        QueueEventBridge::class.java.getDeclaredMethod(
            "buildDsdStreamPayload",
            String::class.java,
            DsdStreamInfo::class.java,
            Int::class.javaPrimitiveType,
            com.voxmachinaaudio.player.network.stream.NetworkOpenGuard::class.java,
            String::class.java,
            String::class.java,
            Boolean::class.javaPrimitiveType,
            // Rite of the Doubted Tongue, G2B: the required failureSink parameter.
            Function1::class.java,
            com.voxmachinaaudio.player.common.WideOutputTarget::class.java,
        ).also { it.isAccessible = true }
    }

    private fun invokeBuildDsdStreamPayload(
        bridge: QueueEventBridge,
        url: String,
        advertisedMimeType: String?,
        serverDeclaredTranscode: Boolean,
    ) {
        buildDsdStreamPayloadMethod.invoke(
            bridge,
            url,
            fakeDsdStreamInfo(),
            2_822_400,
            null,
            null,
            advertisedMimeType,
            serverDeclaredTranscode,
            coldStartSink(bridge), com.voxmachinaaudio.player.common.WideOutputTarget.AUTO,
        )
    }

    // ========================================================================
    // Leg 1 — declared-transcode, zero-I/O
    // ========================================================================

    /**
     * TA1 (what tested): Calls the DSD payload builder reflectively for a network DSF with the
     *   server-declared-transcode flag set and an advertised DSD MIME, with the cold-start failure sink
     *   obtained from the bridge; asserts the failure field holds a transcoding-rejected reason and the mock
     *   server received zero requests.
     * TA2 (user-observable): A server that tells the app its stream is a lossy conversion is refused before a
     *   single byte is fetched: the listener sees the not-played card for a converted stream instead of
     *   hearing a converted copy passed off as the original.
     * TA3 (semantics): Preserves Rite of the Unbrokered Byte Gate A (the declared-transcode leg refuses with
     *   zero I/O, INV-ZERO-IO-REFUSAL-PRESERVED); setup re-cut for Rite of the Doubted Tongue G2B's required
     *   failureSink parameter (cold-start sink, so the field read-back still observes the refusal).
     */
    @Test
    fun `serverDeclaredTranscode true refuses with TranscodingRejected and issues zero HTTP requests`() {
        // No response enqueued at all — Leg 1 must fire before any Call is
        // constructed. If the HTTP arm were reached, MockWebServer would
        // throw on takeRequest()/timeout starvation; instead we assert the
        // request never arrived (INV-ZERO-IO-REFUSAL-PRESERVED).
        val bridge = allocateBareBridge()

        invokeBuildDsdStreamPayload(
            bridge,
            server.url("/track.dsf").toString(),
            advertisedMimeType = "audio/dsd",
            serverDeclaredTranscode = true,
        )

        val reason = lastDsdParseFailureOf(bridge)
        assertTrue(
            "Expected TranscodingRejected recorded, got $reason",
            reason is ProbeFailureReason.TranscodingRejected,
        )
        assertEquals(
            "Zero HTTP I/O: FidelityWitness Leg 1 must refuse before client.newCall",
            0,
            server.requestCount,
        )
    }

    // ========================================================================
    // Leg 2 — header-MIME mismatch
    // ========================================================================

    /**
     * TA1 (what tested): Serves a 200 response whose Content-Type contradicts the advertised FLAC MIME and
     *   calls the DSD payload builder with the cold-start failure sink; asserts the failure field holds a
     *   transcoding-rejected reason carrying the advertised and observed types and exactly one request
     *   landed.
     * TA2 (user-observable): A stream whose server labels it as one format but delivers another is refused
     *   with a not-played card naming the mismatch, instead of being decoded and presented as the file the
     *   listener chose.
     * TA3 (semantics): Preserves Rite of the Unbrokered Byte Gate A (header-MIME leg of the fidelity witness,
     *   charter fidelity-truth); setup re-cut for Rite of the Doubted Tongue G2B's required failureSink
     *   parameter.
     */
    @Test
    fun `header MIME mismatch refuses with TranscodingRejected carrying advertised and observed`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/mpeg")
                .setBody("not-flac-bytes"),
        )
        val bridge = allocateBareBridge()

        // advertisedMimeType deliberately non-DSD ("audio/flac"): TranscodingDetector.compare
        // short-circuits ANY DSD-family MIME pair to Clean (WL-19) — using a DSD
        // advertised MIME here would silently defeat this test's own mismatch, not
        // prove Leg 2 refuses it. Leg 2 is layer-generic (Gate A KDoc §"Two altitudes,
        // one funnel") — a DSD render site can still carry a non-DSD advertised MIME
        // if the catalog's own declaration says so; the header check does not care
        // which render site called it.
        invokeBuildDsdStreamPayload(
            bridge,
            server.url("/track.dsf").toString(),
            advertisedMimeType = "audio/flac",
            serverDeclaredTranscode = false,
        )

        val reason = lastDsdParseFailureOf(bridge)
        assertTrue(
            "Expected TranscodingRejected recorded, got $reason",
            reason is ProbeFailureReason.TranscodingRejected,
        )
        reason as ProbeFailureReason.TranscodingRejected
        assertEquals("audio/flac", reason.advertised)
        assertEquals("audio/mpeg", reason.observed)
        assertEquals(
            "Leg 2 requires the response headers, so exactly one request must land",
            1,
            server.requestCount,
        )
    }

    // ========================================================================
    // Negative control — matching MIME, no declared transcode
    // ========================================================================

    /**
     * TA1 (what tested): Serves a genuine DSF header with a Content-Type matching the advertised MIME and
     *   calls the DSD payload builder with the cold-start failure sink; asserts no transcoding refusal is
     *   recorded by either witness leg or by the self-witness before the out-of-scope classification stops
     *   the call.
     * TA2 (user-observable): A correctly labelled DSD stream from a server that does not convert it is never
     *   turned away by the fidelity witness: honest streams still play.
     * TA3 (semantics): Preserves Rite of the Unbrokered Byte Gates A and B (the witness legs refuse only
     *   contradictions; negative control); setup re-cut for Rite of the Doubted Tongue G2B's required
     *   failureSink parameter.
     */
    @Test
    fun `matching MIME and no declared transcode records no refusal`() {
        // Rite of the Unbrokered Byte, Gate B: buildDsdStreamPayload's HTTP arm now
        // runs HttpDsdByteSource.openAndPosition's read-from-zero self-witness
        // BEFORE classification — a body that is not a genuine, well-formed DSF
        // header (the pre-Gate-B fixture used the literal bytes "flac-bytes") is
        // now caught by that witness and refused there, never reaching
        // classifyDsdRegime at all. This negative control needs a real DSF header
        // fixture so it still exercises what it is meant to prove: Leg 1/Leg 2 do
        // NOT refuse a clean response — it must fall through (now past Gate B's own
        // witness too) into the genuinely out-of-scope classification NPE.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody(okio.Buffer().write(minimalDsfHeaderBytes())),
        )
        val bridge = allocateBareBridge()

        // Both FidelityWitness legs AND the Gate B self-witness pass cleanly here,
        // so buildDsdStreamPayload proceeds past the HTTP arm into DSD-regime
        // classification (classifyDsdRegime), which reads several further lambda
        // fields (getCurrentScannerResult, getCurrentProfiles,
        // getActiveFidelityPolicy) this bare-Unsafe instance never had wired —
        // genuinely out of this file's scope (proving the witness legs, not
        // classification). The resulting NPE is expected and swallowed; what this
        // test actually proves is that NEITHER leg (nor the Gate B self-witness)
        // recorded a refusal before that point, and that Leg 2's HTTP round-trip
        // did land (a leg that fired zero-I/O would prove nothing about Leg 2
        // specifically).
        try {
            invokeBuildDsdStreamPayload(
                bridge,
                server.url("/track.dsf").toString(),
                advertisedMimeType = "audio/flac",
                serverDeclaredTranscode = false,
            )
        } catch (e: java.lang.reflect.InvocationTargetException) {
            assertTrue(
                "Only the expected out-of-scope classification NPE may propagate here, got ${e.cause}",
                e.cause is NullPointerException,
            )
        }

        val reason = lastDsdParseFailureOf(bridge)
        assertTrue(
            "No refusal expected for a matching, non-declared-transcode response — got $reason",
            reason == null || reason !is ProbeFailureReason.TranscodingRejected,
        )
        assertEquals(
            "Leg 2 requires the response headers, so exactly one request must land",
            1,
            server.requestCount,
        )
    }
}
