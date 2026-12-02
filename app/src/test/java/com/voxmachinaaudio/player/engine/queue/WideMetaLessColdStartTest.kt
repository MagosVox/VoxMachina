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

import org.robolectric.RuntimeEnvironment
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline
import com.voxmachinaaudio.player.audio.dsd.ScriptedPcmSource
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TransportSourceKind
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.session.WideDispatcherShell
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Second Coda of the Wide Measure, W9: the bridge's meta-less branch of the cold start. A carried decimator payload
 * (a recognised-DSD payload the Engine itself decimates, whose orchestrator probe failure the door tolerates) with no
 * prewarm source metadata, no parsable DSD header and an orchestrator whose probe was refused (an HTTP source declared
 * transcoded: refused before any I/O) reaches `sourceMeta == null && dsdStreamInfo == null`. Real: the cold-start body,
 * the real orchestrator probe refusal, the header probe's failed network open (a closed loopback port). DECLARED
 * fakes (TA3): the Unsafe-allocated bridge; the payload's pipeline (never started); the Robolectric application
 * context. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WideMetaLessColdStartTest {
    private val scope = CoroutineScope(SupervisorJob())
    private var shell: WideDispatcherShell? = null
    @After fun tearDown() { shell?.scope?.cancel(); scope.cancel() }

    /**
     * TA1 (what tested): Seeds the engine's selection cell with the PREVIOUS track's Selected regime (carrying a stale
     *   Wide snapshot 48k/16) and its override spec, then runs the real cold start for a track with no source metadata.
     *   Requires the selection cell to be cleared to null and the override spec to be null once the branch has run.
     * TA2 (user-observable): A track that starts with no readable source information is not played in the format that
     *   the Wide choice had on the track before it; the pair captured for it is the listener's current choice.
     * TA3 (semantics): Second Coda W9 (the meta-less branch drops the previous track's selection, beside its sibling
     *   override-spec reset) and I3 (the per-attempt snapshot is never inherited from a previous attempt).
     */
    @Test
    fun `a start with no source metadata drops the previous track's selection`() {
        val profiles: List<DescriptorProfile> = listOf(TestProfiles.alt1S16().copy(sampleRates = setOf(48_000, 96_000)))
        val baseline = RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2, policy = FidelityPolicy.WIDE,
            sourceFormat = SourceFormat(48_000, 2, 24), codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected
        val s = WideDispatcherShell(
            profiles = profiles,
            scanner = ScannerResult(profiles = profiles, logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = baseline.streamSpec, live = WideOutputTarget(96_000, 16),
        ).also { shell = it }
        s.regime = baseline.copy(wideOutputTargetSnapshot = WideOutputTarget(48_000, 16))
        s.overrideSpec = baseline.streamSpec

        val cleared = CountDownLatch(1)
        val bridge = WideBridgeRig.bridgeOver(
            s, scope, WideOutputTarget(96_000, 16),
            onSelectionWrite = { if (it == null) cleared.countDown() },
            appContext = RuntimeEnvironment.getApplication(),
        )
        val decoder = ScriptedPcmSource(sampleRateHz = 48_000, channelCount = 2, totalFrames = 1_000L)
        val pipeline = BufferedDsdPcmPipeline.Pipeline(
            source = decoder, producerThread = Thread { }, readyLatch = CountDownLatch(1), stopFlag = AtomicBoolean(false),
            upstream = decoder, buffer = PcmFloatBuffer(2, 1024),
        )
        val command = QueueCommand.StartTrack(
            request = OneFilePlaybackRequest(
                id = 1, uriString = "http://127.0.0.1:9/a.dsf", displayName = "A",
                mimeType = "audio/dsf", serverDeclaredTranscode = true,
            ),
            payload = SessionPayload.DsdPcmFloatPayload(pipeline, SourceFormat(48_000, 2, 24), 1_000L),
            generation = 99L, // stale on purpose: the cold start discards after the classify step
        )
        QueueEventBridge::class.java.getDeclaredMethod("executeQueueStartTrack", QueueCommand.StartTrack::class.java)
            .also { it.isAccessible = true }.invoke(bridge, command)
        assertTrue("the meta-less branch ran", cleared.await(20, TimeUnit.SECONDS))
        assertNull("the previous track's selection is dropped", s.regime)
        assertNull("and its override spec", s.overrideSpec)
    }

    /**
     * TA1 (what tested): Under the MODULATED_DSD creed, seeds the engine's selection cell with the PREVIOUS track's
     *   MODULATED_PCM regime (`ModulatedBuilderHarness.regime`), proves by the dispatcher's own family decision
     *   (`SessionCreationDispatcher.usesModulatedFamily`, read by reflection over a context with no prewarm payload)
     *   that the seeded cell WOULD route the next launch to the modulated builder, then runs the real cold start for a
     *   track with no source metadata and asks the same decision again. Requires true before, null cell after, false
     *   after. Guards `setCurrentRegimeSelection(null)` in the meta-less branch of `executeQueueStartTrack`
     *   (QueueEventBridge.kt, beside `setSessionOverrideSpec(null)`).
     * TA2 (user-observable): A PCM track that begins with no readable source information, on the track after a
     *   modulated one, is not pushed down the modulated (DSD) path by the previous track's leftover regime; it takes
     *   the scan-time PCM build.
     * TA3 (semantics): Second Coda W9 and the creed's family rule (`usesModulatedFamily`: the regime's sourceKind decides
     *   when no prewarm payload is carried). NOT exercised: the PCM build itself that follows the decision; the rig
     *   stops at the family decision. DECLARED fakes: the SessionCreationContext (Unsafe-allocated; only
     *   `prewarmPayload` = null is read by the decision), plus the rig fakes named on the class.
     */
    @Test
    fun `a metadata-less cold start under the creed does not inherit the previous modulated family`() {
        val profiles: List<DescriptorProfile> = listOf(TestProfiles.alt1S16().copy(sampleRates = setOf(48_000, 96_000)))
        val baseline = RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2, policy = FidelityPolicy.WIDE,
            sourceFormat = SourceFormat(48_000, 2, 24), codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected
        val s = WideDispatcherShell(
            profiles = profiles,
            scanner = ScannerResult(profiles = profiles, logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = baseline.streamSpec, live = WideOutputTarget.AUTO, policy = FidelityPolicy.MODULATED_DSD,
        ).also { shell = it }
        s.regime = baseline.copy(regime = ModulatedBuilderHarness.regime)
        assertTrue(s.regime.let { (it as RegimeSelection.Selected).regime.sourceKind == TransportSourceKind.MODULATED_PCM })

        val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as sun.misc.Unsafe
        val decision = SessionCreationDispatcher::class.java.declaredMethods.single { it.name == "usesModulatedFamily" }
            .also { it.isAccessible = true }
        fun usesModulatedFamily(): Boolean =
            decision.invoke(s.dispatcher, unsafe.allocateInstance(decision.parameterTypes[0])) as Boolean
        assertTrue("control: the stale MODULATED_PCM cell routes to the modulated builder", usesModulatedFamily())

        val cleared = CountDownLatch(1)
        val bridge = WideBridgeRig.bridgeOver(
            s, scope, WideOutputTarget.AUTO,
            onSelectionWrite = { if (it == null) cleared.countDown() },
            appContext = RuntimeEnvironment.getApplication(),
        )
        val decoder = ScriptedPcmSource(sampleRateHz = 48_000, channelCount = 2, totalFrames = 1_000L)
        val pipeline = BufferedDsdPcmPipeline.Pipeline(
            source = decoder, producerThread = Thread { }, readyLatch = CountDownLatch(1), stopFlag = AtomicBoolean(false),
            upstream = decoder, buffer = PcmFloatBuffer(2, 1024),
        )
        val command = QueueCommand.StartTrack(
            request = OneFilePlaybackRequest(
                id = 1, uriString = "http://127.0.0.1:9/a.flac", displayName = "A",
                mimeType = "audio/flac", serverDeclaredTranscode = true,
            ),
            payload = SessionPayload.DsdPcmFloatPayload(pipeline, SourceFormat(48_000, 2, 24), 1_000L),
            generation = 99L,
        )
        QueueEventBridge::class.java.getDeclaredMethod("executeQueueStartTrack", QueueCommand.StartTrack::class.java)
            .also { it.isAccessible = true }.invoke(bridge, command)
        assertTrue("the meta-less branch ran", cleared.await(20, TimeUnit.SECONDS))
        assertNull("the previous track's modulated selection is dropped", s.regime)
        assertFalse("so the launch no longer routes to the modulated builder", usesModulatedFamily())
    }
}
