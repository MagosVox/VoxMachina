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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline
import com.voxmachinaaudio.player.audio.source.PcmByteBuffer
import com.voxmachinaaudio.player.audio.source.PcmByteSource
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rite of the Concordant Postures, G1 (C3 + C2): the BUILD ARM `SessionCreationDispatcher.buildInteger` driven by reflection on the
 * [WideDispatcherShell]'s real dispatcher, with a hand-assembled `SessionCreationContext` (Unsafe-allocated, the fields the arm reads
 * set by name). The arm's admission is the first half of the method; what follows it is the session assembly, which needs an Android
 * `Context` (the wake lock). The gate is therefore observed at its boundary: a REFUSAL returns `IntegerOutcome.NotPossible`; an
 * ADMISSION runs on into `acquireSessionWakeLock` and fails there on the shell's null context. Every test asserts the stack names
 * `acquireSessionWakeLock`, so an admission is positively identified rather than inferred from "not NotPossible". DECLARED fakes (TA3):
 * [WideDispatcherShell]'s allocated shells and seam lambdas, the allocated context, the fake byte pipeline (no producer thread, zero bytes).
 */
class IntegerBypassAdoptionTest {

    private val unsafe: Unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
    private var shell: WideDispatcherShell? = null

    @After fun tearDown() { shell?.scope?.cancel() }

    private fun stereoSpec(rate: Int = 44_100, depth: Int = 16, channels: Int = 2) = StreamSpec(
        sampleRateHz = rate, channelCount = channels, subslotSize = depth / 8, bitResolution = depth,
        payloadFormat = PayloadFormat.S16_LE, endpointAddress = 0x01, feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 512,
    )

    private fun payload(channels: Int, rate: Int = 44_100, depth: Int = 16): SessionPayload.IntegerPayload {
        val bytesPerSample = depth / 8
        val src = object : PcmByteSource {
            override val sampleRateHz = rate
            override val channelCount = channels
            override val bitDepth = depth
            override val bytesPerSample = bytesPerSample
            override val isExhausted = false
            override fun readBytes(target: ByteArray, requestedFrames: Int) = 0
            override fun close() {}
        }
        return SessionPayload.IntegerPayload(
            BufferedByteSourcePipeline.Pipeline(
                source = src, producerThread = Thread {}, format = SourceFormat(rate, channels, depth),
                readyLatch = CountDownLatch(0), stopFlag = AtomicBoolean(false), upstream = src,
                buffer = PcmByteBuffer(bytesPerFrame = channels * bytesPerSample, capacityFrames = 480),
                bytesPerFrame = channels * bytesPerSample,
            ),
        )
    }

    private fun meta(channels: Int, rate: Int = 44_100, depth: Int = 16) = SourceMetadata(
        codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = rate, bitDepth = depth, channelCount = channels,
        durationMs = null, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )

    private fun dispatcher(live: FidelityPolicy): SessionCreationDispatcher {
        val pcm: DescriptorProfile = TestProfiles.alt1S16().copy(sampleRates = setOf(44_100, 48_000))
        val baseline = (RegimeClassifier.classify(
            profiles = listOf(pcm), requestedSampleRateHz = 44_100, requestedChannelCount = 2, policy = FidelityPolicy.WIDE,
            sourceFormat = SourceFormat(44_100, 2, 16), codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected).streamSpec
        val s = WideDispatcherShell(
            profiles = listOf(pcm),
            scanner = ScannerResult(profiles = listOf(pcm), logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = baseline, live = WideOutputTarget.AUTO, policy = live,
        )
        shell = s
        return s.dispatcher
    }

    private fun context(spec: StreamSpec, assembly: FidelityPolicy, payload: SessionPayload?, sourceMeta: SourceMetadata?): Any {
        val cls = Class.forName("com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher\$SessionCreationContext")
        val ctx = unsafe.allocateInstance(cls)
        fun set(name: String, value: Any?) = cls.getDeclaredField(name).also { it.isAccessible = true }.set(ctx, value)
        set("spec", spec)
        set("assemblyPolicy", assembly)
        set("prewarmPayload", payload)
        set("prewarmSourceMetadata", sourceMeta)
        set("prewarmTargetFrames", 0L)
        set("digitalVolumeEnabled", false)
        return ctx
    }

    /** True when [buildInteger] ADMITTED (ran on into the wake-lock acquisition); false when it returned `NotPossible`. */
    private fun admits(d: SessionCreationDispatcher, ctx: Any): Boolean {
        val m = SessionCreationDispatcher::class.java.declaredMethods.single { it.name == "buildInteger" }.also { it.isAccessible = true }
        return try {
            val outcome = m.invoke(d, ctx)
            assertEquals("a refusal is NotPossible", "NotPossible", outcome.javaClass.simpleName)
            false
        } catch (e: InvocationTargetException) {
            val trace = generateSequence<Throwable>(e) { it.cause }.flatMap { it.stackTrace.asSequence() }.map { it.methodName }.toList()
            assertTrue("an admission is observed at the wake lock, not at some other fault: ${e.cause}", trace.any { it.contains("acquireSessionWakeLock") })
            true
        }
    }

    /**
     * TA1 (what tested): the build arm `buildInteger` with a PREWARMED integer pipeline built for a MONO source (44.1k/16, 1ch) against a
     *   STEREO spec (44.1k/16, 2ch) under `assemblyPolicy = BIT_PERFECT`: it must ADMIT (the pipeline path asks the shared shape core, whose
     *   channel rule admits the mono fan-out), and so must the source-metadata path (a mono lossless 44.1k/16 source, no pipeline). Controls
     *   refused with `NotPossible`: a prewarmed STEREO pipeline against a MONO spec (a downmix); a mono pipeline against a stereo spec at
     *   another rate; another bit depth.
     * TA2 (user-observable): a mono file following a mono file, on a DAC that only takes stereo, keeps its gapless, bit-for-bit join (the
     *   prewarmed pipeline is adopted and duplicated, not discarded and rebuilt cold); a stereo file is never squeezed onto a mono wire, and a
     *   file at another rate or depth is never fed to a wire that cannot carry it.
     * TA3 (semantics): Concordant Postures G1 invariant I2 (both build admission paths admit by the one core); Rite of the True Mirror
     *   (mono-dupe-permissive prewarm adoption, byte duplication is Faithful Container Class 0); Rite of the Re-Guarded Seam
     *   I-SOURCE-SHAPE-REVALIDATED.
     */
    @Test
    fun `a prewarmed mono pipeline is adopted onto a stereo spec by the build arm`() {
        val d = dispatcher(FidelityPolicy.BIT_PERFECT)
        val bp = FidelityPolicy.BIT_PERFECT
        assertTrue("mono pipeline + stereo spec", admits(d, context(stereoSpec(), bp, payload(channels = 1), sourceMeta = null)))
        assertTrue("mono source metadata + stereo spec", admits(d, context(stereoSpec(), bp, payload = null, sourceMeta = meta(channels = 1))))
        assertTrue("stereo pipeline + stereo spec", admits(d, context(stereoSpec(), bp, payload(channels = 2), sourceMeta = null)))

        assertEquals("stereo pipeline + mono spec is a downmix", false, admits(d, context(stereoSpec(channels = 1), bp, payload(channels = 2), sourceMeta = null)))
        assertEquals("rate mismatch", false, admits(d, context(stereoSpec(rate = 48_000), bp, payload(channels = 1), sourceMeta = null)))
        assertEquals("depth mismatch", false, admits(d, context(stereoSpec(depth = 24), bp, payload(channels = 1), sourceMeta = null)))
        assertEquals("stereo source metadata + mono spec", false, admits(d, context(stereoSpec(channels = 1), bp, payload = null, sourceMeta = meta(channels = 2))))
    }

    /**
     * TA1 (what tested): the build arm reads the CAPTURED policy, not the live one. The live seam says Source Matching while the context's
     *   `assemblyPolicy` is Bit Perfect: a mono pipeline on a stereo spec ADMITS. The reverse: live Bit Perfect, `assemblyPolicy` Source
     *   Matching: the same pipeline is REFUSED (`NotPossible`).
     * TA2 (user-observable): a listener who changes policy while a track is being prepared has that track built whole under the policy in
     *   force when it began assembling: a track classified as bit-perfect integer is not rebuilt through the float path by a flip, and a
     *   track classified for Source Matching is not stamped bit-perfect by one.
     * TA3 (semantics): Concordant Postures G1 invariants I1 (every build-arm policy read resolves to `assemblyPolicy`) and I2 (the build takes
     *   `assemblyPolicy`, the prewarm side the active policy); C2.
     */
    @Test
    fun `the build arm admits by the captured policy and not the live one`() {
        val liveSm = dispatcher(FidelityPolicy.SOURCE_MATCHING)
        assertTrue("captured BP, live SM", admits(liveSm, context(stereoSpec(), FidelityPolicy.BIT_PERFECT, payload(channels = 1), sourceMeta = null)))
        val liveBp = dispatcher(FidelityPolicy.BIT_PERFECT)
        assertEquals("captured SM, live BP", false, admits(liveBp, context(stereoSpec(), FidelityPolicy.SOURCE_MATCHING, payload(channels = 1), sourceMeta = null)))
    }
}
