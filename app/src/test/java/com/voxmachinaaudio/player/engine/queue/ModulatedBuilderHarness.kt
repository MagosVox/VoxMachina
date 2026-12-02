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
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorFactory
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.ScriptedModulatorUnit
import com.voxmachinaaudio.player.audio.dsd.ScriptedPcmSource
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.doctrine.ModulatedRenderFixtures
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.regime.TransportSourceKind
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackState
import sun.misc.Unsafe
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rite of the Shaped Bit, Gate 2-A fixup: the shared harness that runs the REAL modulated payload
 * builder (`QueueEventBridge.buildModulatedPrewarmResult`, the one builder the prewarm lane and the
 * immediate-cut lane both return) over an orchestrator that holds a never-started prepared pipeline.
 *
 * What is real: the bridge's builder code, the orchestrator's `claimPreparedPipeline` and
 * `snapshot`, `ModulatedPayloadFactory`, `ModulatingDsdByteReader`. What is DECLARED fake (TA3): the
 * bridge shell (Unsafe-allocated, no Android Context), the orchestrator shell (Unsafe-allocated with
 * its prepared pipeline reflection-seeded - the real `buildPipeline` needs the native FLAC / FFmpeg
 * decoders), the decoder ([ScriptedPcmSource]) and the modulating unit ([ScriptedModulatorUnit]).
 */
internal object ModulatedBuilderHarness {

    private val unsafe: Unsafe by lazy {
        Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
    }

    /** The regime a DSD64 creed track classifies to: 2 822 400 / 8 / 4 = 88 200 packed frames per second. */
    val regime = TransportRegime(
        alternateSetting = 4, sampleRateHz = 88_200, channelCount = 2, bitResolution = 32, subslotSize = 4,
        payloadFormat = PayloadFormat.DSD_RAW, descriptorBitDepth = 32, realizedCase = AdmissionCase.NATIVE,
        sourceKind = TransportSourceKind.MODULATED_PCM,
    )

    val description = DsdModulatorBridge.Description(
        headroomDb = -6.02, loopOrder = 7, rationalFrontEnd = false, rationalP = 0, rationalQ = 0, stageCount = 6,
        groupDelayFrames = 55.0, groupDelayMs = 1.2, leadingDelayTrimmed = true, tailFlushFrames = 0,
    )

    fun meta(): SourceMetadata = ModulatedRenderFixtures.source()

    /** A never-started float pipeline over [decoder]: the shape the orchestrator holds after `buildPipeline`. */
    fun pipelineOver(decoder: ScriptedPcmSource): BufferedSourcePipeline.Pipeline = BufferedSourcePipeline.Pipeline(
        source = decoder,
        producerThread = Thread { },
        format = SourceFormat(decoder.sampleRateHz, decoder.channelCount, 16),
        readyLatch = CountDownLatch(1),
        stopFlag = AtomicBoolean(false),
        upstream = decoder,
        buffer = PcmFloatBuffer(decoder.channelCount, 1024),
    )

    /** An orchestrator (no constructor run) holding [pipeline] as its prepared FLAC-arm pipeline. */
    fun orchestratorHolding(
        pipeline: BufferedSourcePipeline.Pipeline,
        sourceMetadata: SourceMetadata,
        targetFrames: Long,
    ): OneFilePlaybackOrchestrator {
        val orch = unsafe.allocateInstance(OneFilePlaybackOrchestrator::class.java) as OneFilePlaybackOrchestrator
        fun set(name: String, value: Any?) {
            OneFilePlaybackOrchestrator::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(orch, value)
        }
        val flac = Class.forName("com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator\$PreparedPipeline\$Flac")
            .getDeclaredConstructor(BufferedSourcePipeline.Pipeline::class.java)
            .also { it.isAccessible = true }
            .newInstance(pipeline)
        set("preparedPipeline", flac)
        set("sourceMetadata", sourceMetadata)
        set("targetFrames", targetFrames)
        set("state", OneFilePlaybackState.PIPELINE_READY)
        return orch
    }

    /** A bridge shell whose live creed target is DSD64. */
    fun bridge(target: DsdRate = DsdRate.DSD64): QueueEventBridge {
        val b = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        QueueEventBridge::class.java.getDeclaredField("getModulatedTargetDsdRateEffective").also { it.isAccessible = true }
            .set(b, { _: Int? -> target })
        QueueEventBridge::class.java.getDeclaredField("passagePublishLock").also { it.isAccessible = true }.set(b, Any())
        // The drain-swap commits hand the outgoing pipeline to the decode-end notice (Witnessed Family G2); a shell has none.
        QueueEventBridge::class.java.getDeclaredField("noticeDecodeEndOf").also { it.isAccessible = true }.set(b, { _: Any? -> })
        return b
    }

    /**
     * Coda of the Even Interval, F5 (as amended by the Second Coda of the Wide Measure): the shell factory for the
     * `Unsafe`-allocated bridge classes. An allocated shell never receives constructor-DEFAULT fields; the bridge's
     * one Wide default is `getWideOutputTargetLive` (the provider read that every capture site uses, now that the
     * reservation and its suspending capture are retired). This sets exactly that field, to [target] (default
     * [com.voxmachinaaudio.player.common.WideOutputTarget.AUTO], no Wide target), and nothing else.
     * Reflection and assertions stay with each caller. DECLARED fake (TA3): the allocated shell itself.
     */
    fun wideShell(
        target: com.voxmachinaaudio.player.common.WideOutputTarget = com.voxmachinaaudio.player.common.WideOutputTarget.AUTO,
    ): QueueEventBridge {
        val b = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        val live: () -> com.voxmachinaaudio.player.common.WideOutputTarget = { target }
        QueueEventBridge::class.java.getDeclaredField("getWideOutputTargetLive").also { it.isAccessible = true }.set(b, live)
        // An Unsafe shell runs no initializers: the Passage publish monitor (the A4 cure) must be handed in.
        QueueEventBridge::class.java.getDeclaredField("passagePublishLock").also { it.isAccessible = true }.set(b, Any())
        // The drain-swap commits hand the outgoing pipeline to the decode-end notice (Witnessed Family G2); a shell has none.
        QueueEventBridge::class.java.getDeclaredField("noticeDecodeEndOf").also { it.isAccessible = true }.set(b, { _: Any? -> })
        return b
    }

    /** The shell with no Wide target: [wideShell] at Auto. Kept under its Even Interval name for its callers. */
    fun wideAutoShell(): QueueEventBridge = wideShell()

    /**
     * Runs the real shared builder over [orch] with the scripted unit and description injected, exactly
     * as the prewarm lane and the cut lane call it. Unwraps reflection exceptions.
     */
    fun runBuilder(
        bridge: QueueEventBridge,
        orch: OneFilePlaybackOrchestrator,
        meta: SourceMetadata = meta(),
        regime: TransportRegime = ModulatedBuilderHarness.regime,
    ): PrewarmController.PipelineBuildResult {
        val method = QueueEventBridge::class.java.declaredMethods.single { it.name == "buildModulatedPrewarmResult" }
            .also { it.isAccessible = true }
        val factory = DsdModulatorFactory { _, _, _ -> ScriptedModulatorUnit(channels = 2) }
        val describe: (Int, Int) -> DsdModulatorBridge.Description = { _, _ -> description }
        try {
            return method.invoke(bridge, orch, meta, regime, false, factory, describe) as PrewarmController.PipelineBuildResult
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException
        }
    }
}
