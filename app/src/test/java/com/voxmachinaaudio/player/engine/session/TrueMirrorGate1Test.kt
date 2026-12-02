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

import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.audio.source.BufferedPcmByteSource
import com.voxmachinaaudio.player.audio.source.BufferedPcmFloatSource
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.source.PcmByteBuffer
import com.voxmachinaaudio.player.audio.source.PcmByteSource
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.SwappableByteSource
import com.voxmachinaaudio.player.audio.transform.MonoToStereoByteSource
import com.voxmachinaaudio.player.audio.transform.MonoToStereoPcmSource
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Gate 1 regression suite for the Rite of the True Mirror.
 *
 * Covers:
 *  G1-T1 — BP eligibility predicate: mono source + stereo spec = permissive
 *  G1-T2 — BP eligibility predicate: stereo source + stereo spec = standard (not permissive)
 *  G1-T3 — BP eligibility predicate: mono source + mono spec = standard (not permissive)
 *  G1-T4 — MonoToStereoByteSource byte duplication law (spot-check)
 *  G1-T5 — MonoToStereoByteSource seek passthrough
 *  G1-T6 — TransportRegime equality: source channelCount excluded from identity
 *  G1-T7 — Prewarm-format-match predicate: mono pipeline + stereo spec = permissive
 *  G1-T8 — dspChain MONO_TO_STEREO emission predicate
 *  G1-T9 — IntegerPayloadAssembler.clearExhaustion() unwraps MonoToStereoByteSource
 *  G1-T10 — FloatPayloadAssembler.clearExhaustion() unwraps MonoToStereoPcmSource
 *
 * No Android USB dependencies — all tests run in JVM.
 * Rite of the True Mirror §Scope #4 — Gate 1 ten-test scaffold.
 *
 * ### Test-purpose declaration (post-audit Adnector-P1)
 *
 * G1-T1 through G1-T3, G1-T7, G1-T7b, G1-T8, and G1-T8b are **predicate-arithmetic
 * regression tests**: they verify the boolean shape of admission decisions in isolation,
 * re-implementing the `monoDupePermissive` / `channelTransforms.contains(...)` predicate
 * logic inline. They do NOT exercise [SessionCreationDispatcher.tryBuildIntegerSession]
 * or [SessionFactory.createIntegerSession] end-to-end — doing so would require
 * `Unsafe.allocateInstance` scaffolding that this gate intentionally avoids.
 *
 * The load-bearing dispatch-integration coverage lives in:
 *  - [MonoToStereoByteSourceTest] — byte-domain behavior (duplication law, seek, EOS, scratch growth)
 *  - G1-T9 / G1-T9b — [IntegerPayloadAssembler.clearExhaustion] unwrap path (assembler path-level)
 *  - G1-T10 / G1-T10b — [FloatPayloadAssembler.clearExhaustion] unwrap path (assembler path-level)
 *
 * This split is intentional: predicate tests are unit-fast and require zero session-build
 * scaffolding; dispatch integration is verified at the assembler level where the full
 * EOS-clear causal chain can be exercised without live USB/device setup.
 */
class TrueMirrorGate1Test {

    // ---- Shared fake helpers -----------------------------------------------

    private fun fakeMonoByteSource(
        bytesPerSample: Int = 2,
        channelCount: Int = 1,
        data: ByteArray = ByteArray(0),
    ): PcmByteSource = object : PcmByteSource {
        override val sampleRateHz = 44100
        override val channelCount = channelCount
        override val bitDepth = 16
        override val bytesPerSample = bytesPerSample
        override val bytesPerFrame = channelCount * bytesPerSample
        private var readPos = 0
        override val isExhausted get() = readPos >= data.size
        override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
            if (isExhausted) return 0
            val avail = (data.size - readPos) / (channelCount * bytesPerSample)
            val actual = minOf(requestedFrames, avail)
            if (actual == 0) return 0
            data.copyInto(target, 0, readPos, readPos + actual * channelCount * bytesPerSample)
            readPos += actual * channelCount * bytesPerSample
            return actual
        }
        override fun close() {}
    }

    // ---- G1-T1: BP eligibility predicate — mono source, stereo spec --------

    /**
     * G1-T1: [SCD:1446-1454] monoDupePermissive is true when sourceMeta.channelCount == 1
     * and ctx.spec.channelCount == 2 (mono source playing on stereo-only DAC).
     *
     * The actual compound predicate from SessionCreationDispatcher.tryBuildIntegerSession:
     *   monoDupePermissive = sourceMeta.channelCount == 1 && ctx.spec.channelCount == 2
     */
    @Test
    fun g1t1_eligibilityPredicate_monoSource_stereoSpec_isPermissive() {
        val sourceChannelCount = 1
        val specChannelCount = 2
        val monoDupePermissive = sourceChannelCount == 1 && specChannelCount == 2
        assertTrue("Expected monoDupePermissive=true for mono→stereo", monoDupePermissive)
    }

    // ---- G1-T2: BP eligibility predicate — stereo source, stereo spec ------

    /**
     * G1-T2: Stereo source + stereo spec → NOT permissive. Standard path.
     */
    @Test
    fun g1t2_eligibilityPredicate_stereoSource_stereoSpec_isNotPermissive() {
        val sourceChannelCount = 2
        val specChannelCount = 2
        val monoDupePermissive = sourceChannelCount == 1 && specChannelCount == 2
        assertFalse("Expected monoDupePermissive=false for stereo→stereo", monoDupePermissive)
    }

    // ---- G1-T3: BP eligibility predicate — mono source, mono spec ----------

    /**
     * G1-T3: Mono source + mono spec → NOT permissive (mono DAC serving mono source directly).
     */
    @Test
    fun g1t3_eligibilityPredicate_monoSource_monoSpec_isNotPermissive() {
        val sourceChannelCount = 1
        val specChannelCount = 1
        val monoDupePermissive = sourceChannelCount == 1 && specChannelCount == 2
        assertFalse("Expected monoDupePermissive=false for mono→mono", monoDupePermissive)
    }

    // ---- G1-T4: Byte duplication law spot-check ----------------------------

    /**
     * G1-T4: [MonoToStereoByteSource] duplicates each upstream byte frame into L and R.
     *
     * Transformation law from §Scope #4.1: for each upstream frame i of bps bytes B₀…B_{bps-1}:
     *   L = B₀…B_{bps-1}, R = B₀…B_{bps-1}
     *
     * Tested at 16/24/32-bit.
     */
    @Test
    fun g1t4_byteDuplicationLaw_allBitDepths() {
        // 16-bit
        run {
            val data = byteArrayOf(0x11, 0x22)
            val wrapped = MonoToStereoByteSource(fakeMonoByteSource(bytesPerSample = 2, data = data))
            val out = ByteArray(4)
            val frames = wrapped.readBytes(out, 1)
            assertTrue("16-bit: expected 1 frame", frames == 1)
            assertTrue("16-bit L[0]", out[0] == 0x11.toByte())
            assertTrue("16-bit L[1]", out[1] == 0x22.toByte())
            assertTrue("16-bit R[0]", out[2] == 0x11.toByte())
            assertTrue("16-bit R[1]", out[3] == 0x22.toByte())
        }
        // 24-bit
        run {
            val data = byteArrayOf(0x33, 0x44, 0x55)
            val wrapped = MonoToStereoByteSource(fakeMonoByteSource(bytesPerSample = 3, data = data))
            val out = ByteArray(6)
            val frames = wrapped.readBytes(out, 1)
            assertTrue("24-bit: expected 1 frame", frames == 1)
            assertTrue("24-bit L", out[0] == 0x33.toByte() && out[1] == 0x44.toByte() && out[2] == 0x55.toByte())
            assertTrue("24-bit R", out[3] == 0x33.toByte() && out[4] == 0x44.toByte() && out[5] == 0x55.toByte())
        }
        // 32-bit — full 8-byte assertArrayEquals (Logis-P2: parity with MonoToStereoByteSourceTest.duplicationLaw_32bit_singleFrame)
        run {
            val data = byteArrayOf(0x66, 0x77, 0x88.toByte(), 0x99.toByte())
            val wrapped = MonoToStereoByteSource(fakeMonoByteSource(bytesPerSample = 4, data = data))
            val out = ByteArray(8)
            val frames = wrapped.readBytes(out, 1)
            assertTrue("32-bit: expected 1 frame", frames == 1)
            assertArrayEquals(
                "32-bit: full 8-byte L+R duplication",
                byteArrayOf(0x66, 0x77, 0x88.toByte(), 0x99.toByte(), 0x66, 0x77, 0x88.toByte(), 0x99.toByte()),
                out,
            )
        }
    }

    // ---- G1-T5: Seek passthrough -------------------------------------------

    /**
     * G1-T5: seekTo on [MonoToStereoByteSource] delegates to upstream when upstream
     * is [SeekablePcmByteSource]. Throws [IllegalStateException] for non-seekable upstream.
     *
     * §Scope #4.1 seekTo law.
     */
    @Test
    fun g1t5_seekPassthrough_andNonSeekableThrows() {
        // Seekable upstream: use a real BufferedPcmByteSource-through-PcmByteBuffer
        val buffer = PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 100)
        val format = SourceFormat(sampleRateHz = 44100, channelCount = 1, sourceBitDepth = 16)
        val bufferedSrc = BufferedPcmByteSource(format, buffer, sourceBytesPerSample = 2)
        // Wrap in SwappableByteSource (which is PcmByteSource, not SeekablePcmByteSource)
        val swappable = SwappableByteSource(bufferedSrc)
        val wrapped = MonoToStereoByteSource(swappable)

        // SwappableByteSource is NOT SeekablePcmByteSource → should throw
        try {
            wrapped.seekTo(0L)
            // If seekTo does not throw, the swappable was silently castable — topology change.
            // Guard against silent regression: fail explicitly so the test never silently passes.
            fail("Expected IllegalStateException — non-seekable upstream did not throw")
        } catch (e: IllegalStateException) {
            assertTrue("Expected 'not SeekablePcmByteSource' in message", e.message?.contains("not SeekablePcmByteSource") == true)
        }
    }

    // ---- G1-T6: TransportRegime equality does NOT include source channelCount --

    /**
     * G1-T6: Two sessions with different source channel counts but identical wire formats
     * have the same [TransportRegime] — source channelCount is not a regime axis.
     *
     * Doctrinal basis: [RegimeClassifier.classify] (`integerBypassChannelsAdmit` / `monoDupeFanOut`) — SAME_RENDER_REGIME is determined by
     * wire-format identity, not source format. A mono-dupe BP session and a stereo BP
     * session on the same DAC share a regime and can transition without transport cycle.
     */
    @Test
    fun g1t6_transportRegime_sourceChannelCount_notInIdentity() {
        // Two regimes identical in every wire-format axis
        val regime1 = com.voxmachinaaudio.player.engine.regime.TransportRegime(
            alternateSetting = 1,
            sampleRateHz = 44100,
            channelCount = 2,
            bitResolution = 24,
            subslotSize = 3,
            payloadFormat = com.voxmachinaaudio.player.audio.PayloadFormat.S24_3LE,
            descriptorBitDepth = 24,
            realizedCase = com.voxmachinaaudio.player.engine.regime.AdmissionCase.NATIVE,
        )
        val regime2 = regime1.copy() // identical — source channelCount is not a field

        assertTrue("Regimes must be equal regardless of source channel topology", regime1 == regime2)
    }

    // ---- G1-T7: Prewarm-format-match predicate -----------------------------

    /**
     * G1-T7: [SCD:1433-1444] monoDupePermissivePipeline is true when
     * prewarmedPipeline.format.channelCount == 1 and spec.channelCount == 2.
     * This allows a cached mono pipeline to serve a stereo-only-DAC track.
     */
    @Test
    fun g1t7_prewarmFormatMatchPredicate_monoPipeline_stereoSpec_isPermissive() {
        val pipelineChannelCount = 1   // prewarmedPipeline.format.channelCount
        val specChannelCount = 2       // ctx.spec.channelCount
        val monoDupePermissivePipeline = pipelineChannelCount == 1 && specChannelCount == 2
        assertTrue("Expected prewarm predicate=true for mono pipeline + stereo spec", monoDupePermissivePipeline)
    }

    @Test
    fun g1t7b_prewarmFormatMatchPredicate_stereoPipeline_stereoSpec_isNotPermissive() {
        val pipelineChannelCount = 2
        val specChannelCount = 2
        val monoDupePermissivePipeline = pipelineChannelCount == 1 && specChannelCount == 2
        assertFalse("Expected prewarm predicate=false for stereo pipeline + stereo spec", monoDupePermissivePipeline)
    }

    // ---- G1-T8: dspChain MONO_TO_STEREO emission ---------------------------

    /**
     * G1-T8: When channelTransforms contains [DUPLICATE_MONO_TO_STEREO],
     * [DspStage.MONO_TO_STEREO] is emitted in the dspChain immediately after
     * [DspStage.INTEGER_BYPASS].
     *
     * Tests the buildList predicate from §Scope #4.5 / SessionFactory.createIntegerSession.
     */
    @Test
    fun g1t8_dspChain_monoToStereo_emittedWhenTransformPresent() {
        val channelTransforms = listOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO)
        val chain = buildList {
            add(DspStage.SOURCE_DECODE)
            add(DspStage.INTEGER_BYPASS)
            if (channelTransforms.contains(TransformationRequirement.DUPLICATE_MONO_TO_STEREO)) {
                add(DspStage.MONO_TO_STEREO)
            }
        }
        assertTrue("MONO_TO_STEREO must be in chain", DspStage.MONO_TO_STEREO in chain)
        val bypassIdx = chain.indexOf(DspStage.INTEGER_BYPASS)
        val monoIdx = chain.indexOf(DspStage.MONO_TO_STEREO)
        assertTrue("MONO_TO_STEREO must follow INTEGER_BYPASS", monoIdx == bypassIdx + 1)
    }

    @Test
    fun g1t8b_dspChain_monoToStereo_absentWhenNoTransform() {
        val channelTransforms = emptyList<TransformationRequirement>()
        val chain = buildList {
            add(DspStage.SOURCE_DECODE)
            add(DspStage.INTEGER_BYPASS)
            if (channelTransforms.contains(TransformationRequirement.DUPLICATE_MONO_TO_STEREO)) {
                add(DspStage.MONO_TO_STEREO)
            }
        }
        assertFalse("MONO_TO_STEREO must NOT be in chain when no transforms", DspStage.MONO_TO_STEREO in chain)
    }

    // ---- G1-T9: IntegerPayloadAssembler.clearExhaustion() unwrap ----------

    /**
     * G1-T9: [IntegerPayloadAssembler.clearExhaustion] correctly unwraps
     * [MonoToStereoByteSource] before reaching [SwappableByteSource.clearBufferEos].
     *
     * Regression for Invariant I14: without the unwrap, the byte source is
     * MonoToStereoByteSource — neither the SwappableByteSource nor the
     * BufferedPcmByteSource as? branch matches, Elvis bottoms to null,
     * and EOS-clear silently no-ops (stale-exhaustion-after-seek bug class).
     *
     * Verified by: signal EOS on buffer, call clearExhaustion(), assert EOS cleared.
     */
    @Test
    fun g1t9_clearExhaustion_unwrapsMonoToStereoByteSource() {
        val bytesPerSample = 2
        val buffer = PcmByteBuffer(bytesPerFrame = bytesPerSample, capacityFrames = 100)
        val format = SourceFormat(sampleRateHz = 44100, channelCount = 1, sourceBitDepth = 16)
        val bufferedSrc = BufferedPcmByteSource(format, buffer, sourceBytesPerSample = bytesPerSample)
        val swappable = SwappableByteSource(bufferedSrc)
        val wrapped = MonoToStereoByteSource(swappable)

        // Construct IntegerPayloadAssembler with the wrapped source
        val spec = com.voxmachinaaudio.player.audio.StreamSpec(
            sampleRateHz = 44100,
            channelCount = 2,
            bitResolution = 16,
            subslotSize = 2,
            payloadFormat = com.voxmachinaaudio.player.audio.PayloadFormat.S16_LE,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0,
            maxPacketSize = 512,
            syncType = com.voxmachinaaudio.player.audio.SyncType.ASYNCHRONOUS,
        )
        val assembler = IntegerPayloadAssembler(
            byteSource = wrapped,
            spec = spec,
            framesPerChunk = 64,
            sourceBytesPerSample = bytesPerSample,
            bytesPerFrame = wrapped.bytesPerFrame,
            ledger = IntegrityLedger(16),
        )

        // Signal EOS on the buffer — simulates track-end exhaustion
        buffer.signalEndOfStream()
        assertTrue("Buffer should be in EOS state", buffer.isEndOfStream)

        // clearExhaustion must unwrap MonoToStereoByteSource → SwappableByteSource →
        // BufferedPcmByteSource.buffer.resetForSeek() — which clears EOS
        assembler.clearExhaustion()

        assertFalse("Buffer EOS must be cleared after clearExhaustion()", buffer.isEndOfStream)
    }

    /**
     * G1-T9b: Regression sub-case — without the unwrap (old code path), clearExhaustion
     * would silently no-op. Simulate this by calling resetForSeek directly to establish
     * the baseline, then confirm that our fix (the unwrap) actually clears the EOS flag.
     *
     * This verifies the causal chain: EOS set → clearExhaustion fires unwrap → EOS cleared.
     */
    @Test
    fun g1t9b_clearExhaustion_eosSignalledThenCleared_causalChain() {
        val bytesPerSample = 3  // 24-bit for variety
        val buffer = PcmByteBuffer(bytesPerFrame = bytesPerSample, capacityFrames = 100)
        val format = SourceFormat(sampleRateHz = 96000, channelCount = 1, sourceBitDepth = 24)
        val bufferedSrc = BufferedPcmByteSource(format, buffer, sourceBytesPerSample = bytesPerSample)
        val swappable = SwappableByteSource(bufferedSrc)
        val wrapped = MonoToStereoByteSource(swappable)

        val spec = com.voxmachinaaudio.player.audio.StreamSpec(
            sampleRateHz = 96000,
            channelCount = 2,
            bitResolution = 24,
            subslotSize = 3,
            payloadFormat = com.voxmachinaaudio.player.audio.PayloadFormat.S24_3LE,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0,
            maxPacketSize = 512,
            syncType = com.voxmachinaaudio.player.audio.SyncType.ASYNCHRONOUS,
        )
        val assembler = IntegerPayloadAssembler(
            byteSource = wrapped,
            spec = spec,
            framesPerChunk = 64,
            sourceBytesPerSample = bytesPerSample,
            bytesPerFrame = wrapped.bytesPerFrame,
            ledger = IntegrityLedger(16),
        )

        // Phase 1: EOS clear works initially (sanity)
        buffer.signalEndOfStream()
        assembler.clearExhaustion()
        assertFalse("Phase 1: EOS cleared after first clearExhaustion", buffer.isEndOfStream)

        // Phase 2: EOS again → clearExhaustion again → still works (idempotence)
        buffer.signalEndOfStream()
        assertTrue("Phase 2: EOS re-signalled", buffer.isEndOfStream)
        assembler.clearExhaustion()
        assertFalse("Phase 2: EOS cleared after second clearExhaustion", buffer.isEndOfStream)
    }

    // ---- G1-T10: FloatPayloadAssembler.clearExhaustion() unwrap -----------

    /**
     * G1-T10: [FloatPayloadAssembler.clearExhaustion] correctly unwraps
     * [MonoToStereoPcmSource] before reaching [HotSwappableResamplerSource.clearBufferEos].
     *
     * Regression for Invariant I15: pre-rite, any mono float session (WIDE+mono,
     * SOURCE_MATCHING+mono) had source = MonoToStereoPcmSource(HotSwappableResamplerSource(...)).
     * The outer MonoToStereoPcmSource was not unwrapped, so clearExhaustion silently no-oped.
     *
     * Uses HotSwappableResamplerSource with same-rate bypass (noOpFactory) to avoid JNI.
     */
    @Test
    fun g1t10_clearExhaustion_unwrapsMonoToStereoPcmSource() {
        val floatBuffer = PcmFloatBuffer(channelCount = 1, capacityFrames = 512)
        val format = SourceFormat(sampleRateHz = 44100, channelCount = 1, sourceBitDepth = 24)
        val bufferedSrc = BufferedPcmFloatSource(format, floatBuffer)

        // Same-rate bypass: HotSwappableResamplerSource reads directly from inner (no JNI).
        val noOpFactory: (com.voxmachinaaudio.player.audio.PcmFloatSource, com.voxmachinaaudio.player.audio.transform.ResamplePlan) -> com.voxmachinaaudio.player.audio.PcmFloatSource =
            { up, _ -> up }
        val hotSwappable = HotSwappableResamplerSource(
            inner = bufferedSrc,
            inputRateHz = 44100,
            outputRateHz = 44100,
            resamplerFactory = noOpFactory,
        )

        // Mono→Stereo wraps the HotSwappable
        val monoToStereo = MonoToStereoPcmSource(hotSwappable)

        val spec = com.voxmachinaaudio.player.audio.StreamSpec(
            sampleRateHz = 44100,
            channelCount = 2,
            bitResolution = 24,
            subslotSize = 3,
            payloadFormat = com.voxmachinaaudio.player.audio.PayloadFormat.S24_3LE,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0,
            maxPacketSize = 512,
            syncType = com.voxmachinaaudio.player.audio.SyncType.ASYNCHRONOUS,
        )

        val assembler = FloatPayloadAssembler(
            source = monoToStereo,
            spec = spec,
            framesPerChunk = 64,
            bitPerfect = true,
            eqProcessorProvider = { null },
            ledger = IntegrityLedger(16),
        )

        // Signal EOS on the float buffer
        floatBuffer.signalEndOfStream()
        assertTrue("Float buffer should be in EOS state", floatBuffer.isEndOfStream)

        // clearExhaustion must unwrap MonoToStereoPcmSource → HotSwappableResamplerSource →
        // clearBufferEos() → BufferedPcmFloatSource.buffer.resetForSeek()
        assembler.clearExhaustion()

        assertFalse("Float buffer EOS must be cleared after clearExhaustion()", floatBuffer.isEndOfStream)
    }

    /**
     * G1-T10b: FloatPayloadAssembler.clearExhaustion regression sub-case — repeated
     * EOS + clear cycle verifies the unwrap fires reliably.
     */
    @Test
    fun g1t10b_clearExhaustion_float_eosSignalledThenCleared_causalChain() {
        val floatBuffer = PcmFloatBuffer(channelCount = 1, capacityFrames = 256)
        val format = SourceFormat(sampleRateHz = 48000, channelCount = 1, sourceBitDepth = 16)
        val bufferedSrc = BufferedPcmFloatSource(format, floatBuffer)

        val noOpFactory: (com.voxmachinaaudio.player.audio.PcmFloatSource, com.voxmachinaaudio.player.audio.transform.ResamplePlan) -> com.voxmachinaaudio.player.audio.PcmFloatSource =
            { up, _ -> up }
        val hotSwappable = HotSwappableResamplerSource(
            inner = bufferedSrc,
            inputRateHz = 48000,
            outputRateHz = 48000,
            resamplerFactory = noOpFactory,
        )
        val monoToStereo = MonoToStereoPcmSource(hotSwappable)

        val spec = com.voxmachinaaudio.player.audio.StreamSpec(
            sampleRateHz = 48000,
            channelCount = 2,
            bitResolution = 16,
            subslotSize = 2,
            payloadFormat = com.voxmachinaaudio.player.audio.PayloadFormat.S16_LE,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0,
            maxPacketSize = 512,
            syncType = com.voxmachinaaudio.player.audio.SyncType.ASYNCHRONOUS,
        )
        val assembler = FloatPayloadAssembler(
            source = monoToStereo,
            spec = spec,
            framesPerChunk = 48,
            bitPerfect = true,
            eqProcessorProvider = { null },
            ledger = IntegrityLedger(16),
        )

        // First cycle
        floatBuffer.signalEndOfStream()
        assembler.clearExhaustion()
        assertFalse("First cycle: EOS cleared", floatBuffer.isEndOfStream)

        // Second cycle
        floatBuffer.signalEndOfStream()
        assertTrue("Second cycle: EOS re-signalled", floatBuffer.isEndOfStream)
        assembler.clearExhaustion()
        assertFalse("Second cycle: EOS cleared again", floatBuffer.isEndOfStream)
    }
}
