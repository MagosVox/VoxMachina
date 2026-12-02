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
import com.voxmachinaaudio.player.network.credential.CredentialProvider
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.credential.RefreshOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicInteger

/**
 * Gate B carry cure — Rite of the First Tongue §4 "DECLARED GATE B CARRIES"
 * (`memory/proposed/campaign_rite_of_the_first_tongue.md`).
 *
 * Proves that [QueueEventBridge]'s DSD cold-start/prewarm HTTP arms now thread
 * the calling [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.sourceServerId]
 * into [com.voxmachinaaudio.player.network.stream.NetworkInputStream.open]'s
 * `serverId` parameter, rather than defaulting it to `null` on every call as
 * the carry declared.
 *
 * ## Testing approach
 *
 * [QueueEventBridge] cannot be constructed in a JVM unit test (requires a real
 * `android.content.Context` — documented in [QueueEventBridgeTest] and
 * [ImmediateCutDsdPipelineTeardownTest]). This file reuses that file's
 * `sun.misc.Unsafe.allocateInstance` + reflection idiom, injecting only the
 * `scope` field (a plain [CoroutineScope], no Android dependency) needed by
 * the suspend HTTP header probe.
 *
 * The proof mechanism mirrors [com.voxmachinaaudio.player.network.stream.NetworkInputStreamDecorateUrlTest]:
 * a [CredentialProvider] registered under a serverId in
 * [CredentialProviderRegistry] records how many times [CredentialProvider.decorateUrl]
 * fires. `decorateUrl` fires at request-materialization time — BEFORE the
 * response is known — so a 404 (or any) response from the local [MockWebServer]
 * is sufficient to observe whether the serverId reached [NetworkInputStream.open]
 * without needing the downstream DSD parse/positioning machinery (which pulls
 * in unrelated lambda-field dependencies not relevant to this carry).
 *
 * ## Coverage
 *
 * - [QueueEventBridge.buildDsdStreamPayload] (private; reflection-invoked) —
 *   the shared helper behind BOTH the cold-start DSD-payload site
 *   (`executeQueueStartTrack`, command.request.uriString) and the DSD-prewarm
 *   DoP/Native site (`buildDsdPrewarmPayload`, request.uriString).
 * - [QueueEventBridge.tryParseDsdHeaderSuspending] / its sole private helper
 *   [QueueEventBridge.openHttpDsdHeaderStream] (both `internal`/`private suspend`,
 *   called directly — no reflection needed for the internal member) — the
 *   header-probe HTTP arm reached from all three of its cold-start/prewarm/
 *   immediate-cut call sites.
 *
 * ## Documented test-gap (NOT covered here)
 *
 * [QueueEventBridge.tryBuildIntegerPipelineForPrewarm]'s HTTP arm and
 * [QueueEventBridge.buildDsdPrewarmPayload]'s own direct DSD→PCM-fallback
 * `NetworkInputStream.open` call both require a live `appContext.applicationContext`
 * (`tryBuildIntegerPipelineForPrewarm`) or a `getDigitalVolumeEnabledLive()`
 * lambda field read before any network code runs (`buildDsdPrewarmPayload`'s
 * own arm) — neither is reachable from a bare Unsafe-allocated instance without
 * standing up a fake `android.content.Context`/`VoxMachinaApplication`, which would cross
 * into "new integration harness" territory the campaign doc rules out. Both
 * sites carry the IDENTICAL one-line `serverId = request.sourceServerId` shape
 * proven here for [buildDsdStreamPayload] — verified by source inspection.
 * [SessionCreationDispatcher]'s two sites are likewise untested at the instance
 * level: [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcherTest]
 * establishes house precedent that only that class's pure companion-object
 * methods are JVM-testable (same Context constraint), so its two carries
 * (`req.sourceServerId` direct read; `activeTrackServerId()` lambda mirroring
 * `activeTrackUriString()`) are also source-verified only.
 *
 * **Coda of the Even Interval, F5 (attestation refresh).** Wide Measure appended `wideOutputTargetSnapshot` to the payload builders and gave the bridge two
 * constructor-default fields an `Unsafe` shell never receives. Repair, shell and reflection only: shell via ModulatedBuilderHarness.wideAutoShell(); buildDsdStreamPayload looked up and invoked with the trailing WideOutputTarget (AUTO). Every assertion is unchanged.
 * TA1/TA2/TA3 of each test below stand as written; the TA3 declared fake is the allocated shell, which carries NO Wide target (AUTO)
 * and exercises none: Wide-target behaviour stays covered by Wide Measure's own tests.
 */
class QueueEventBridgeGateBServerIdTest {

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private lateinit var server: MockWebServer
    private lateinit var serverId: String

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        serverId = "gate-b-carry-test-${System.nanoTime()}"
    }

    @After
    fun tearDown() {
        server.shutdown()
        CredentialProviderRegistry.unregister(serverId)
    }

    /** Records decorateUrl invocations — proof that a serverId resolved to a registered provider. */
    private class CountingDecoratingProvider : CredentialProvider {
        val decorateUrlCallCount = AtomicInteger(0)
        override fun currentHeaders(): Map<String, String> = emptyMap()
        override fun onAuthRejected(): RefreshOutcome = RefreshOutcome.NotRefreshable
        override fun decorateUrl(baseUrl: String): String {
            decorateUrlCallCount.incrementAndGet()
            return baseUrl
        }
    }

    private fun allocateBareBridge(): QueueEventBridge {
        val bridge = ModulatedBuilderHarness.wideAutoShell()
        val scopeField = QueueEventBridge::class.java.getDeclaredField("scope")
            .also { it.isAccessible = true }
        scopeField.set(bridge, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        return bridge
    }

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

    // ─── buildDsdStreamPayload (private — reflection) ──────────────────────────

    // These tests assert serverId threading, not failure reporting - the sink is a no-op.
    private val ignoredSink: (com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason) -> Unit = { }

    private val buildDsdStreamPayloadMethod: Method by lazy {
        QueueEventBridge::class.java.getDeclaredMethod(
            "buildDsdStreamPayload",
            String::class.java,
            DsdStreamInfo::class.java,
            Int::class.javaPrimitiveType,
            com.voxmachinaaudio.player.network.stream.NetworkOpenGuard::class.java,
            String::class.java,
            // Rite of the Unbrokered Byte, Gate A cure: buildDsdStreamPayload grew
            // two trailing params (advertisedMimeType, serverDeclaredTranscode) —
            // the reflective signature must match the full runtime method exactly
            // or getDeclaredMethod throws NoSuchMethodException.
            String::class.java,
            Boolean::class.javaPrimitiveType,
            // Rite of the Doubted Tongue, G2B: the required failureSink parameter.
            Function1::class.java,
            com.voxmachinaaudio.player.common.WideOutputTarget::class.java,
        ).also { it.isAccessible = true }
    }

    /**
     * TA1 (what tested): Registers a counting credential provider under a server id, calls the DSD payload
     *   builder reflectively with that id against a 404 response and a no-op failure sink; asserts the
     *   provider decorated exactly one URL.
     * TA2 (user-observable): A DSD track on a password-protected server opens with that server's own
     *   credentials, so it plays instead of failing with a sign-in error; another server's credentials are
     *   never used for it.
     * TA3 (semantics): Preserves the Rite of the First Tongue §4 Gate B carry cure (the calling
     *   request's server id threads to the network open); setup re-cut for Rite of the Doubted Tongue
     *   G2B's required failureSink parameter (no-op sink: this test asserts credential threading, not
     *   failure reporting).
     */
    @Test
    fun `buildDsdStreamPayload threads a registered serverId into NetworkInputStream open`() {
        server.enqueue(MockResponse().setResponseCode(404))
        val provider = CountingDecoratingProvider()
        CredentialProviderRegistry.register(serverId, provider)

        val bridge = allocateBareBridge()
        buildDsdStreamPayloadMethod.invoke(
            bridge,
            server.url("/track.dsf").toString(),
            fakeDsdStreamInfo(),
            44_100,
            null,
            serverId,
            null,
            false,
            ignoredSink, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO,
        )

        assertEquals(
            "Gate B carry cure: buildDsdStreamPayload must pass its serverId param " +
                "through to NetworkInputStream.open — decorateUrl should fire once " +
                "for the registered provider even though the mocked response is a 404.",
            1,
            provider.decorateUrlCallCount.get(),
        )
    }

    /**
     * TA1 (what tested): Registers a counting credential provider, calls the DSD payload builder with a null
     *   server id against a 404 response and a no-op failure sink; asserts the provider decorated no URL.
     * TA2 (user-observable): A local or DLNA-served DSD track never carries a streaming server's credentials:
     *   the listener's account details are not sent to a source they do not belong to.
     * TA3 (semantics): Preserves the Rite of the First Tongue §4 Gate B carry cure and NT-I5 (a null
     *   server id resolves through the null registry entry, never a keyed provider); setup re-cut for
     *   Rite of the Doubted Tongue G2B's required failureSink parameter (no-op sink: this test asserts
     *   credential threading, not failure reporting).
     */
    @Test
    fun `buildDsdStreamPayload with a null serverId never touches the registered provider`() {
        server.enqueue(MockResponse().setResponseCode(404))
        val provider = CountingDecoratingProvider()
        CredentialProviderRegistry.register(serverId, provider)

        val bridge = allocateBareBridge()
        buildDsdStreamPayloadMethod.invoke(
            bridge,
            server.url("/track.dsf").toString(),
            fakeDsdStreamInfo(),
            44_100,
            null,
            null,
            null,
            false,
            ignoredSink, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO,
        )

        assertEquals(
            "A null serverId (local/DLNA tracks, NT-I5) must resolve through " +
                "CredentialProviderRegistry.lookup(null) -- never the serverId-keyed " +
                "provider registered for this test's serverId.",
            0,
            provider.decorateUrlCallCount.get(),
        )
    }

    // ─── tryParseDsdHeaderSuspending / openHttpDsdHeaderStream (internal — direct call) ─

    @Test
    fun `tryParseDsdHeaderSuspending threads a registered serverId into the header probe open`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404))
        val provider = CountingDecoratingProvider()
        CredentialProviderRegistry.register(serverId, provider)

        val bridge = allocateBareBridge()
        try {
            bridge.tryParseDsdHeaderSuspending(
                server.url("/track.dsf").toString(),
                "track.dsf",
                null,
                serverId = serverId,
            )
        } catch (e: InvocationTargetException) {
            // Not expected on this arm (openHttpDsdHeaderStream returns a typed
            // Failure result rather than throwing) -- surfaced for diagnosis if wrong.
            throw e
        }

        assertEquals(
            "Gate B carry cure: tryParseDsdHeaderSuspending must thread serverId " +
                "through openHttpDsdHeaderStream into NetworkInputStream.open -- " +
                "decorateUrl should fire once for the registered provider.",
            1,
            provider.decorateUrlCallCount.get(),
        )
    }

    @Test
    fun `tryParseDsdHeaderSuspending with a null serverId never touches the registered provider`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404))
        val provider = CountingDecoratingProvider()
        CredentialProviderRegistry.register(serverId, provider)

        val bridge = allocateBareBridge()
        bridge.tryParseDsdHeaderSuspending(
            server.url("/track.dsf").toString(),
            "track.dsf",
            null,
        )

        assertEquals(
            "A null serverId (local/DLNA tracks, NT-I5) must resolve through " +
                "CredentialProviderRegistry.lookup(null) -- never the serverId-keyed " +
                "provider registered for this test's serverId.",
            0,
            provider.decorateUrlCallCount.get(),
        )
    }
}
