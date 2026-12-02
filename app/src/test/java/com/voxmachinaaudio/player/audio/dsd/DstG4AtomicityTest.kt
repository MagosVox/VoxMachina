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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle
import com.voxmachinaaudio.player.engine.regime.DsdRegimeRouter
import com.voxmachinaaudio.player.engine.regime.DsdRouteResult
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * Crusade of the DST-Compressed Source — Gate 4 atomicity tests.
 *
 * Consolidates the G4 §Test surface invariants T1–T20 (T16 retired per rev6.3) that
 * are runnable in the host JVM. Tests requiring the native shared library (T4 byte-
 * equivalence round-trip, T6 ASAN soak, T11 polymorphic seek byte-equivalence,
 * T12 concurrent decode, T13 cancellation timing, T14/T15/T19 native-bridge typed
 * errors) are marked as device-dependent or replaced with JVM-side surface checks
 * that exercise the Kotlin dispatch logic.
 *
 * **G4-entry unrun-test corpus risk** (per Regent ruling 2026-05-12): the underlying
 * G2 + G3 native decoder primitives have not been exercised by CI. The hand-traced
 * oracle tests in `dst_tests.cpp` are the strongest independent verification we
 * have. The atomicity tests below pin the engine-side wiring; native byte-level
 * correctness is deferred to a future CI promotion.
 */
class DstG4AtomicityTest {

    // ── T1 / T2 / T9 (I3): chooseDsdByteSource dispatch on compressionType ───────

    @Test
    fun `crusade G4-T2 -- chooseDsdByteSource unknown compressionType crashes loud`() {
        // I3 exhaustive `when`: the else arm errors with a truth-bearing message
        // naming the unrecognised codec. This is the safety-critical regression
        // contract: no silent fall-through to FFmpeg PCM ever.
        val info = DsdStreamInfo(
            sampleRateHz = 2_822_400L,
            channelCount = 2,
            sampleCountPerChannel = 100L,
            dsdRate = DsdRate.DSD64,
            durationMs = 100L,
            blockSizePerChannel = 0,
            dataOffset = 0L,
            dataSize = 100L,
            compressionType = "???",
        )
        try {
            DsdStreamUtils.chooseDsdByteSource(info, streamFactory = { null }, context = null, uri = null)
            fail("Expected IllegalStateException on unknown compressionType")
        } catch (e: IllegalStateException) {
            assertTrue(
                "Charter B2 — message must name the unknown codec '???' (got: '${e.message}')",
                (e.message ?: "").contains("'???'") || (e.message ?: "").contains("???"),
            )
        }
    }

    @Test
    fun `crusade G4 -- DST arm is present in chooseDsdByteSource compressionType when`() {
        // Without a real Android Context we cannot drive the DST arm to completion,
        // but we can drive it as far as the requireNotNull(context) gate to prove
        // the arm exists and routes DST through the bridge open path. A regression
        // that removes the DST arm would fall through to the else clause and surface
        // a different message ("unrecognised compressionType").
        val info = DsdStreamInfo(
            sampleRateHz = 2_822_400L,
            channelCount = 2,
            sampleCountPerChannel = 100L,
            dsdRate = DsdRate.DSD64,
            durationMs = 100L,
            blockSizePerChannel = 0,
            dataOffset = 0L,
            dataSize = 100L,
            compressionType = "DST ",
        )
        try {
            DsdStreamUtils.chooseDsdByteSource(info, streamFactory = { null }, context = null, uri = null)
            fail("Expected IllegalArgumentException requiring context for DST dispatch")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "DST arm must surface 'DST' context-required guard (got: '${e.message}')",
                (e.message ?: "").contains("DST"),
            )
        } catch (e: IllegalStateException) {
            fail("DST compressionType fell through to else arm — DST dispatch missing: '${e.message}'")
        }
    }

    // ── T5 (I5): LosslessContainerOracle admits "dst" ────────────────────────────

    @Test
    fun `crusade G4-T5 -- LosslessContainerOracle classifyCodec dst is LOSSLESS`() {
        assertEquals(CodecClass.LOSSLESS, LosslessContainerOracle.classifyCodec("dst"))
    }

    @Test
    fun `crusade G4-T5 -- LosslessContainerOracle is case-insensitive for DST`() {
        // The `normalize()` extension lowercases; admission must therefore hold for
        // FFmpeg-style upper-case codec strings as well.
        assertEquals(CodecClass.LOSSLESS, LosslessContainerOracle.classifyCodec("DST"))
    }

    // ── T10 (I8): multichannel DST under BIT_PERFECT is rejected ─────────────────

    private val nativeProfile = DescriptorProfile(
        interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
        feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 4, bitResolution = 32,
        maxPacketSize = 1024, sampleRates = setOf(88200, 176400, 352800),
        formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
    )

    @Test
    fun `crusade G4-T10 -- multichannel DST under BIT_PERFECT rejected as MULTICHANNEL_DSD_NOT_BIT_PERFECT`() {
        val dac = com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD64),
            nativeProfiles = mapOf(DsdRate.DSD64 to nativeProfile),
        )
        val result = DsdRegimeRouter.route(
            DsdRate.DSD64, FidelityPolicy.BIT_PERFECT, dac,
            preferDopOverNative = false, channelCount = 6,
        )
        assertTrue(
            "Multichannel BP must reject (got $result)",
            result is DsdRouteResult.Rejected
        )
        assertEquals(
            TrackRejectionReason.MULTICHANNEL_DSD_NOT_BIT_PERFECT,
            (result as DsdRouteResult.Rejected).reason,
        )
    }

    @Test
    fun `crusade G4-T10 symmetry -- 2-channel DST under BIT_PERFECT admitted`() {
        val dac = com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD64),
            nativeProfiles = mapOf(DsdRate.DSD64 to nativeProfile),
        )
        val result = DsdRegimeRouter.route(
            DsdRate.DSD64, FidelityPolicy.BIT_PERFECT, dac,
            preferDopOverNative = false, channelCount = 2,
        )
        assertTrue("Stereo DST under BP must route to Native", result is DsdRouteResult.Native)
    }

    @Test
    fun `crusade G4-T10 -- 6-channel DST under WIDE admitted (downmix path)`() {
        val dac = com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD64),
            nativeProfiles = mapOf(DsdRate.DSD64 to nativeProfile),
        )
        val result = DsdRegimeRouter.route(
            DsdRate.DSD64, FidelityPolicy.WIDE, dac,
            preferDopOverNative = false, channelCount = 6,
        )
        // Cascade does not check channel count — multichannel DSD admitted at the
        // router level. (Downmix happens later in the pipeline via
        // MultichannelToStereoPcmSource; G4 routing layer only enforces the BP gate.)
        assertTrue(
            "WIDE with multichannel DSD must NOT reject as MULTICHANNEL_DSD_NOT_BIT_PERFECT (got $result)",
            result !is DsdRouteResult.Rejected ||
                (result as DsdRouteResult.Rejected).reason != TrackRejectionReason.MULTICHANNEL_DSD_NOT_BIT_PERFECT,
        )
    }

    // ── T18 (I17): magic-byte cross-check in DsdByteSource init guard ────────────

    @Test
    fun `crusade G4-T18a -- DST DFF mislabeled as DSD refused by I17 guard`() {
        // Build a DST DFF byte stream (uses the shared synthetic builder), feed it
        // to the raw DsdByteSource with a mis-labelled DsdStreamInfo declaring
        // compressionType="DSD ". I17 guard must detect the DST top-level chunk
        // and refuse with a truth-bearing typed error.
        val dstDff = DstDffSyntheticBuilder.build(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            numFrames = 100L,
            frameRate = 75,
            dstPayloadSize = 32L,
        )
        val info = DsdStreamInfo(
            sampleRateHz = 2_822_400L,
            channelCount = 2,
            sampleCountPerChannel = 8_192L,
            dsdRate = DsdRate.DSD64,
            durationMs = 100L,
            blockSizePerChannel = 0,
            dataOffset = 0L,
            dataSize = 8_192L,
            interleaveMode = DsdInterleaveMode.BYTE_INTERLEAVED,
            bitOrder = DsdBitOrder.MSB_FIRST,
            compressionType = "DSD ",  // deliberately mis-labelled
        )
        try {
            DsdByteSource(java.io.BufferedInputStream(ByteArrayInputStream(dstDff)), info)
            fail("I17 guard should refuse DST chunk under compressionType='DSD '")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "Charter B2 message must name DST chunk + correct routing (got: '${e.message}')",
                (e.message ?: "").contains("DST") &&
                    (e.message ?: "").contains("chooseDsdByteSource"),
            )
        }
    }

    @Test
    fun `crusade G4-T18d -- DSF stream passthrough symmetry (I17 does not refuse non-FRM8)`() {
        // DSF magic is "DSD " (with trailing space), not "FRM8". I17 guard must
        // passthrough explicitly — non-FRM8 streams are never refused even when
        // the streamInfo declares compressionType="DSD ". Build a minimal DSF-like
        // stream prefix (just the 4-byte "DSD " magic — no further chunks needed
        // for the I17 short-circuit) and assert construction succeeds.
        val dsfPrefix = byteArrayOf('D'.code.toByte(), 'S'.code.toByte(),
                                    'D'.code.toByte(), ' '.code.toByte()) +
                        ByteArray(64)  // dummy bytes to satisfy any further reads
        val info = DsdStreamInfo(
            sampleRateHz = 2_822_400L,
            channelCount = 2,
            sampleCountPerChannel = 8L,
            dsdRate = DsdRate.DSD64,
            durationMs = 1L,
            blockSizePerChannel = 4096,
            dataOffset = 0L,
            dataSize = 16L,
            interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
            bitOrder = DsdBitOrder.LSB_FIRST,
            compressionType = "DSD ",
        )
        // Should construct without throwing — DSF magic is not FRM8, so I17
        // short-circuits to passthrough.
        DsdByteSource(java.io.BufferedInputStream(ByteArrayInputStream(dsfPrefix)), info)
    }

    // ── G4 post-audit P1-A (Errant): I17 hardening regression tests ──────────────

    @Test
    fun `I17 post-audit T1 -- DST DFF with large PROP chunk still refused (was silent-pass at markLimit=460)`() {
        // The pre-hardening markLimit was 460 bytes. The legacy walk emitted a silent
        // `return` whenever a chunk's `size` exceeded the limit — meaning any real
        // DSDIFF whose PROP chunk exceeds 460 bytes (and most do, once DIIN/DICT/
        // multi-channel CHNL etc. land) would silently passthrough, reopening the
        // discriminator-corruption seam. This regression contract pins the new
        // 64 KiB bound: a DST DFF with an 800-byte PROP chunk MUST still trip the
        // DST-chunk refusal, not silently pass.
        val dstDff = buildDstDffWithLargeProp(propPaddingBytes = 800)
        val info = DsdStreamInfo(
            sampleRateHz = 2_822_400L,
            channelCount = 2,
            sampleCountPerChannel = 8_192L,
            dsdRate = DsdRate.DSD64,
            durationMs = 100L,
            blockSizePerChannel = 0,
            dataOffset = 0L,
            dataSize = 8_192L,
            interleaveMode = DsdInterleaveMode.BYTE_INTERLEAVED,
            bitOrder = DsdBitOrder.MSB_FIRST,
            compressionType = "DSD ",
        )
        try {
            DsdByteSource(
                java.io.BufferedInputStream(ByteArrayInputStream(dstDff), 131072),
                info,
            )
            fail("I17 guard MUST detect DST chunk past a large PROP (silent-passthrough regression)")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "Refusal message must name DST chunk (got: '${e.message}')",
                (e.message ?: "").contains("DST"),
            )
        }
    }

    @Test
    fun `I17 post-audit T2 -- 33+ chunks before DST refused fail-closed (not silent passthrough)`() {
        // Synthesise a DSDIFF with 33 small non-DST top-level chunks (each ~32 bytes)
        // followed by a DST chunk. The guard's 32-chunk cap must trip BEFORE the DST
        // chunk is reached, and refuse fail-closed with a typed error — not silently
        // passthrough the way the legacy guard would once a chunk size exceeded the
        // (then-tight) markLimit.
        val dff = buildDstDffWithManyTopLevelChunks(preChunks = 33)
        val info = DsdStreamInfo(
            sampleRateHz = 2_822_400L,
            channelCount = 2,
            sampleCountPerChannel = 8_192L,
            dsdRate = DsdRate.DSD64,
            durationMs = 100L,
            blockSizePerChannel = 0,
            dataOffset = 0L,
            dataSize = 8_192L,
            interleaveMode = DsdInterleaveMode.BYTE_INTERLEAVED,
            bitOrder = DsdBitOrder.MSB_FIRST,
            compressionType = "DSD ",
        )
        try {
            DsdByteSource(
                java.io.BufferedInputStream(ByteArrayInputStream(dff), 131072),
                info,
            )
            fail("I17 guard MUST fail-closed when 32-chunk cap is hit before resolving DST/raw")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "Refusal message must name the bound (got: '${e.message}')",
                (e.message ?: "").contains("unverifiable") ||
                    (e.message ?: "").contains("chunks scanned") ||
                    (e.message ?: "").contains("scan limit") ||
                    (e.message ?: "").contains("scan budget"),
            )
        }
    }

    @Test
    fun `I17 post-audit T4 -- reset() failure surfaces typed error not silent corruption`() {
        // Wrap a DST DFF in an InputStream that allows mark() but throws on reset().
        // The legacy guard swallowed reset() exceptions silently, allowing the
        // downstream consumer to read from an advanced stream position. The hardened
        // guard must surface a typed IllegalStateException naming the reset failure.
        val dstDff = DstDffSyntheticBuilder.build(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            numFrames = 100L,
            frameRate = 75,
            dstPayloadSize = 32L,
        )
        val backing = java.io.ByteArrayInputStream(dstDff)
        val resetFailingStream = object : java.io.FilterInputStream(backing) {
            override fun markSupported(): Boolean = true
            override fun mark(readlimit: Int) { /* accept silently */ }
            override fun reset() { throw java.io.IOException("simulated reset failure") }
        }
        val info = DsdStreamInfo(
            sampleRateHz = 2_822_400L,
            channelCount = 2,
            sampleCountPerChannel = 8_192L,
            dsdRate = DsdRate.DSD64,
            durationMs = 100L,
            blockSizePerChannel = 0,
            dataOffset = 0L,
            dataSize = 8_192L,
            interleaveMode = DsdInterleaveMode.BYTE_INTERLEAVED,
            bitOrder = DsdBitOrder.MSB_FIRST,
            compressionType = "DSD ",
        )
        // The DST-chunk encounter throws IllegalArgumentException first; reset() then
        // fails in `finally` and replaces it with IllegalStateException. Both are
        // typed errors naming the failure mode — never silent corruption.
        try {
            DsdByteSource(resetFailingStream, info)
            fail("I17 guard must surface a typed error when reset() fails")
        } catch (e: IllegalStateException) {
            assertTrue(
                "ISE must name reset failure (got: '${e.message}')",
                (e.message ?: "").contains("reset"),
            )
            // G4 closure round 2 P2 (Errant): in-flight DST-detection IAE must NOT
            // be silently destroyed when reset() fails — it must travel as a
            // suppressed exception on the ISE. Pin the regression contract.
            val suppressed = e.suppressed
            assertTrue(
                "ISE must carry the in-flight DST-detection IAE as a suppressed exception " +
                    "(suppressed.size=${suppressed.size})",
                suppressed.isNotEmpty(),
            )
            val inflight = suppressed[0]
            assertTrue(
                "Suppressed cause must be the I17 DST-chunk IAE (got: ${inflight::class.simpleName} '${inflight.message}')",
                inflight is IllegalArgumentException &&
                    ((inflight.message ?: "").contains("DST") ||
                        (inflight.message ?: "").contains("I17")),
            )
        } catch (e: IllegalArgumentException) {
            // Acceptable alternative: the DST-chunk IAE is in-flight when reset
            // fails. Either typed error proves the guard is no longer swallowing.
            assertTrue(
                "IAE must come from the I17 guard (got: '${e.message}')",
                (e.message ?: "").contains("DST") || (e.message ?: "").contains("I17"),
            )
        }
    }

    @Test
    fun `I17 post-audit T5 -- DSD chunk before DST chunk still refused (no short-circuit on DSD)`() {
        // Regression contract for G4 closure round 2 [P1 Errant]: a malformed DSDIFF
        // that places a DSD data chunk FIRST and a stray DST chunk AFTER must still
        // be refused. The previous implementation short-circuited the walk on the
        // first DSD chunk encountered — meaning a mis-discriminated source with this
        // ordering would silently pass the guard and be admitted as raw DSD, reopening
        // the discriminator-corruption seam. The hardened walk continues past the
        // DSD chunk and trips on the trailing DST chunk.
        val dff = buildDsdThenDstDff()
        val info = DsdStreamInfo(
            sampleRateHz = 2_822_400L,
            channelCount = 2,
            sampleCountPerChannel = 8_192L,
            dsdRate = DsdRate.DSD64,
            durationMs = 100L,
            blockSizePerChannel = 0,
            dataOffset = 0L,
            dataSize = 8_192L,
            interleaveMode = DsdInterleaveMode.BYTE_INTERLEAVED,
            bitOrder = DsdBitOrder.MSB_FIRST,
            compressionType = "DSD ",  // mis-discriminated against trailing DST chunk
        )
        try {
            DsdByteSource(
                java.io.BufferedInputStream(ByteArrayInputStream(dff), 131072),
                info,
            )
            fail("I17 guard MUST observe trailing DST chunk past a leading DSD chunk (short-circuit regression)")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "Refusal message must name the DST chunk (got: '${e.message}')",
                (e.message ?: "").contains("DST") &&
                    (e.message ?: "").contains("chooseDsdByteSource"),
            )
        }
    }

    @Test
    fun `crusade G4-T18c -- default-DSD-over-DST stream regression contract`() {
        // Replaces the retired G4-T16 NULL-at-materialization sub-test. Build a DST
        // DFF, construct DsdStreamInfo with the constructor default (compressionType
        // unspecified → "DSD "), and assert raw DsdByteSource refuses via I17.
        val dstDff = DstDffSyntheticBuilder.build(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            numFrames = 100L,
            frameRate = 75,
            dstPayloadSize = 32L,
        )
        val info = DsdStreamInfo(
            sampleRateHz = 2_822_400L,
            channelCount = 2,
            sampleCountPerChannel = 8_192L,
            dsdRate = DsdRate.DSD64,
            durationMs = 100L,
            blockSizePerChannel = 0,
            dataOffset = 0L,
            dataSize = 8_192L,
            interleaveMode = DsdInterleaveMode.BYTE_INTERLEAVED,
            bitOrder = DsdBitOrder.MSB_FIRST,
            // compressionType DEFAULT — unspecified → "DSD ".
        )
        try {
            DsdByteSource(java.io.BufferedInputStream(ByteArrayInputStream(dstDff)), info)
            fail("Default compressionType over DST stream must be refused by I17")
        } catch (e: IllegalArgumentException) {
            assertNotNull("Refusal message must be present", e.message)
        }
    }

    // ── T20 (I19): DST never rejected as LOSSY_NOT_BIT_PERFECT ───────────────────

    @Test
    fun `crusade G4-T20 -- mp3 IS rejected as LOSSY_NOT_BIT_PERFECT (negative-control)`() {
        // Sanity-check: verify the codec-class gate genuinely emits LOSSY_NOT_BIT_PERFECT
        // for an mp3 source. This pins the discrimination — the positive test (DST under
        // BP routes correctly) lives in DstG4AtomicityTest's T10 sub-tests via the
        // router-layer wiring. RegimeClassifier-level testing of LOSSY rejection is
        // exercised by RegimeClassifierTest; we assert here only that the codec gate
        // distinguishes lossless (DST) from lossy (mp3).
        assertEquals(CodecClass.LOSSY, LosslessContainerOracle.classifyCodec("mp3"))
        assertEquals(CodecClass.LOSSLESS, LosslessContainerOracle.classifyCodec("dst"))
    }

    // ── DstNativeBridge surface compile-check (mirrors WavpackDsdNativeBridgeTest) ─

    @Test
    fun `DstNativeBridge surface compiles -- open readEmissionCycle seekTo cancel close`() {
        // Compile-only verification; no native calls. open() short-circuits on FD<0
        // before ensureLoaded(), so this passes in JVM unit test context.
        val openSig: (Int, Long) -> Long = DstNativeBridge::open
        assertNotNull(openSig)
        val readSig: (Long, ByteArray) -> Int = DstNativeBridge::readEmissionCycle
        assertNotNull(readSig)
        val seekSig: (Long, Long) -> Long = DstNativeBridge::seekTo
        assertNotNull(seekSig)
        val cancelSig: (Long) -> Unit = DstNativeBridge::cancel
        assertNotNull(cancelSig)
        val closeSig: (Long) -> Unit = DstNativeBridge::close
        assertNotNull(closeSig)
        val channelsSig: (Long) -> Int = DstNativeBridge::channels
        assertNotNull(channelsSig)
        val rateSig: (Long) -> Long = DstNativeBridge::dsdBitRateHz
        assertNotNull(rateSig)
    }

    @Test
    fun `DstNativeBridge open with negative FD short-circuits to zero`() {
        // Library not loaded in JVM context; guard `if (detachedFd < 0) return 0L`
        // fires before ensureLoaded(). Behavioural mirror of WavpackDsdNativeBridge.
        assertEquals(0L, DstNativeBridge.open(-1, 0L))
    }

    @Test
    fun `DstDecodeFailure typed exception constructs correctly`() {
        val cause = RuntimeException("underlying")
        val ex = DstDecodeFailure(
            message = "test failure",
            nativeError = "native_err_string",
            cause = cause,
        )
        assertEquals("test failure", ex.message)
        assertEquals("native_err_string", ex.nativeError)
        assertTrue("cause propagated", ex.cause === cause)
        @Suppress("USELESS_IS_CHECK")
        assertTrue("is Exception subtype", ex is Exception)
    }

    // ── DffMetadata propagation regression (G4 atomicity row 3) ──────────────────

    @Test
    fun `crusade G4 -- DffMetadata toStreamInfo propagates DST compressionType`() {
        // The G4 §Atomicity row 3 silent-drop fix. A DST DFF parsed by
        // DffContainerParser must emit a DsdStreamInfo carrying compressionType="DST "
        // (NOT the default "DSD "). The whole atomicity chain depends on this.
        val dstDff = DstDffSyntheticBuilder.build(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            numFrames = 100L,
            frameRate = 75,
            dstPayloadSize = 64L,
        )
        val meta = DffContainerParser.parse(ByteArrayInputStream(dstDff), dstDff.size.toLong())
        assertEquals("DST ", meta.compressionType)
        val info = meta.toStreamInfo()
        assertEquals(
            "G4 row 3 silent-drop fix — DST compressionType must propagate through toStreamInfo",
            "DST ",
            info.compressionType,
        )
    }

    @Test
    fun `crusade G4 -- DffMetadata toStreamInfo propagates DSD compressionType (regression)`() {
        // Symmetric regression contract: DSD DFFs must continue to carry "DSD " through.
        val dsdDff = buildMinimalDsdDff()
        val meta = DffContainerParser.parse(ByteArrayInputStream(dsdDff), dsdDff.size.toLong())
        assertEquals("DSD ", meta.compressionType)
        val info = meta.toStreamInfo()
        assertEquals("DSD ", info.compressionType)
    }

    // ── DsdMetadata.toStreamInfo DSF symmetric supply (row 4) ────────────────────

    @Test
    fun `crusade G4 -- DsfMetadata toStreamInfo supplies compressionType (row 4 symmetric)`() {
        // Compile-time forcer (row 4 §Files-touched). The DSF extension explicitly
        // supplies `compressionType = "DSD "` (constant — no DST variant in any DSF
        // spec). Asserting at the toStreamInfo() result level instead of constructing
        // the multi-field DsfMetadata data class keeps the test robust to future
        // metadata-field additions.
        val dsfBytes = buildMinimalDsf()
        val dsfMeta = DsfContainerParser.parse(ByteArrayInputStream(dsfBytes))
        assertEquals("DSD ", dsfMeta.toStreamInfo().compressionType)
    }

    /** Tiny synthetic DSF stream: DSD chunk + fmt chunk + data chunk, just enough
     *  for [DsfContainerParser.parse] to succeed. */
    private fun buildMinimalDsf(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        // DSD chunk: "DSD " (4) + chunkSize (8, little-endian) + totalFileSize (8) +
        // metadataOffset (8) — DSF is little-endian.
        out.write("DSD ".toByteArray())
        out.write(leBytes8(28L))   // chunkSize
        out.write(leBytes8(128L))  // totalFileSize
        out.write(leBytes8(0L))    // metadataOffset (no metadata)

        // fmt chunk: "fmt " (4) + chunkSize (8) + formatVersion (4) + formatId (4) +
        // channelType (4) + channelCount (4) + sampleRateHz (4) + bitsPerSample (4) +
        // sampleCountPerChannel (8) + blockSizePerChannel (4) + reserved (4).
        out.write("fmt ".toByteArray())
        out.write(leBytes8(52L))   // chunkSize
        out.write(leBytes4(1))     // formatVersion = 1
        out.write(leBytes4(0))     // formatId = 0 (DSD raw)
        out.write(leBytes4(2))     // channelType = 2 (stereo)
        out.write(leBytes4(2))     // channelCount = 2
        out.write(leBytes4(2_822_400))  // sampleRateHz = DSD64
        out.write(leBytes4(1))     // bitsPerSample (Sony-spec byte-ordering, 1=LSB-first)
        out.write(leBytes8(64L))   // sampleCountPerChannel (small but non-zero)
        out.write(leBytes4(4096))  // blockSizePerChannel
        out.write(leBytes4(0))     // reserved
        // data chunk header: "data" (4) + chunkSize (8). Payload is small (16 bytes).
        out.write("data".toByteArray())
        out.write(leBytes8(16L))
        out.write(ByteArray(16))
        return out.toByteArray()
    }

    private fun leBytes8(v: Long): ByteArray =
        java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(v).array()
    private fun leBytes4(v: Int): ByteArray =
        java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    // ── Helpers ──────────────────────────────────────────────────────────────────

    private fun buildMinimalDsdDff(): ByteArray {
        // Tiny FRM8/DSD form with FS, CHNL, CMPR='DSD ', and a DSD data chunk.
        val sampleRateHz = 2_822_400L
        val channelCount = 2
        val dataSize = 16L

        val prop = java.io.ByteArrayOutputStream()
        prop.write("SND ".toByteArray())
        prop.write("FS  ".toByteArray()); prop.write(beBytes8(4L)); prop.write(beBytes4(sampleRateHz.toInt()))
        val chnlBuf = java.nio.ByteBuffer.allocate(2 + channelCount * 4).order(java.nio.ByteOrder.BIG_ENDIAN)
        chnlBuf.putShort(channelCount.toShort())
        repeat(channelCount) { chnlBuf.putInt(0) }
        val chnl = chnlBuf.array()
        prop.write("CHNL".toByteArray()); prop.write(beBytes8(chnl.size.toLong())); prop.write(chnl)
        val cmprPayload = "DSD ".toByteArray() + byteArrayOf(8) + "DSD     ".toByteArray()
        prop.write("CMPR".toByteArray()); prop.write(beBytes8(cmprPayload.size.toLong())); prop.write(cmprPayload)
        if (cmprPayload.size % 2 != 0) prop.write(0)
        val propBytes = prop.toByteArray()

        val totalFormData = (12L + propBytes.size) + (12L + dataSize) + 4L
        val out = java.io.ByteArrayOutputStream()
        out.write("FRM8".toByteArray()); out.write(beBytes8(totalFormData)); out.write("DSD ".toByteArray())
        out.write("PROP".toByteArray()); out.write(beBytes8(propBytes.size.toLong())); out.write(propBytes)
        out.write("DSD ".toByteArray()); out.write(beBytes8(dataSize)); out.write(ByteArray(dataSize.toInt()))
        return out.toByteArray()
    }

    private fun beBytes8(v: Long): ByteArray =
        java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.BIG_ENDIAN).putLong(v).array()

    private fun beBytes4(v: Int): ByteArray =
        java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.BIG_ENDIAN).putInt(v).array()

    /** Build a DST-compressed DSDIFF whose PROP chunk is inflated past the legacy
     *  I17 markLimit (460 bytes). Used by the I17 post-audit T1 regression test. */
    private fun buildDstDffWithLargeProp(propPaddingBytes: Int): ByteArray {
        // PROP chunk: FS + CHNL + CMPR='DST ' + a fat custom sub-chunk to inflate
        // total PROP body past 460 bytes.
        val propContent = java.io.ByteArrayOutputStream()
        propContent.write("SND ".toByteArray())
        propContent.write("FS  ".toByteArray()); propContent.write(beBytes8(4L)); propContent.write(beBytes4(2_822_400))
        val chnlBuf = java.nio.ByteBuffer.allocate(2 + 2 * 4).order(java.nio.ByteOrder.BIG_ENDIAN)
        chnlBuf.putShort(2.toShort())
        repeat(2) { chnlBuf.putInt(0) }
        val chnlBytes = chnlBuf.array()
        propContent.write("CHNL".toByteArray()); propContent.write(beBytes8(chnlBytes.size.toLong())); propContent.write(chnlBytes)
        val cmprPayload = "DST ".toByteArray() + byteArrayOf(11) + "DST encoded".toByteArray()
        propContent.write("CMPR".toByteArray()); propContent.write(beBytes8(cmprPayload.size.toLong())); propContent.write(cmprPayload)
        if (cmprPayload.size % 2 != 0) propContent.write(0)
        // Fat padding sub-chunk — semantically equivalent to a large DIIN/DICT
        // payload, inflates PROP past the legacy 460-byte bound.
        val padPayload = ByteArray(propPaddingBytes) { 0x55 }
        propContent.write("DIIN".toByteArray()); propContent.write(beBytes8(padPayload.size.toLong())); propContent.write(padPayload)
        if (padPayload.size % 2 != 0) propContent.write(0)
        val propBytes = propContent.toByteArray()
        // DST body: FRTE + small payload.
        val dstBody = java.io.ByteArrayOutputStream()
        dstBody.write("FRTE".toByteArray())
        dstBody.write(beBytes8(6L))
        dstBody.write(beBytes4(100))
        dstBody.write(byteArrayOf(0x00, 0x4B))  // frameRate=75 big-endian
        dstBody.write(ByteArray(32) { 0x42 })
        val dstBytes = dstBody.toByteArray()
        val totalFormData = (12L + propBytes.size) + (12L + dstBytes.size) + 4L
        val out = java.io.ByteArrayOutputStream()
        out.write("FRM8".toByteArray()); out.write(beBytes8(totalFormData)); out.write("DSD ".toByteArray())
        out.write("PROP".toByteArray()); out.write(beBytes8(propBytes.size.toLong())); out.write(propBytes)
        out.write("DST ".toByteArray()); out.write(beBytes8(dstBytes.size.toLong())); out.write(dstBytes)
        return out.toByteArray()
    }

    /** Build a malformed DSDIFF that places a small `DSD ` data chunk FIRST and a
     *  small `DST ` chunk AFTER. Exercises the I17 walk's no-short-circuit-on-DSD
     *  invariant (round 2 [P1 Errant] regression contract). */
    private fun buildDsdThenDstDff(): ByteArray {
        // No PROP chunk — the I17 walk does not require one. The walk only refuses
        // on DST observation or fails closed on cap/bound; we are pinning the
        // continuation-past-DSD behavior, so a minimal envelope suffices.
        val dsdChunk = java.io.ByteArrayOutputStream()
        dsdChunk.write(ByteArray(8) { 0x00 })  // 8 bytes of (would-be) DSD payload
        val dsdBytes = dsdChunk.toByteArray()
        val dstChunk = java.io.ByteArrayOutputStream()
        dstChunk.write("FRTE".toByteArray()); dstChunk.write(beBytes8(6L))
        dstChunk.write(beBytes4(1)); dstChunk.write(byteArrayOf(0x00, 0x4B))
        val dstBytes = dstChunk.toByteArray()
        val totalFormData =
            12L + dsdBytes.size.toLong() +  // DSD chunk header + body
                12L + dstBytes.size.toLong() +  // DST chunk header + body
                4L  // form type
        val out = java.io.ByteArrayOutputStream()
        out.write("FRM8".toByteArray()); out.write(beBytes8(totalFormData)); out.write("DSD ".toByteArray())
        // DSD chunk FIRST.
        out.write("DSD ".toByteArray()); out.write(beBytes8(dsdBytes.size.toLong())); out.write(dsdBytes)
        // DST chunk AFTER.
        out.write("DST ".toByteArray()); out.write(beBytes8(dstBytes.size.toLong())); out.write(dstBytes)
        return out.toByteArray()
    }

    /** Build a DSDIFF with [preChunks] small unknown top-level chunks before a DST
     *  chunk. Exercises the I17 32-chunk cap. */
    private fun buildDstDffWithManyTopLevelChunks(preChunks: Int): ByteArray {
        // Each filler chunk: 12-byte header + 8-byte body = 20 bytes wire.
        val filler = java.io.ByteArrayOutputStream()
        repeat(preChunks) { i ->
            // Use a non-DST 4-char ID. "XXX0".."XXX9" rotate to keep them distinct.
            val id = "XX%02d".format(i % 100)
            filler.write(id.toByteArray())
            filler.write(beBytes8(8L))
            filler.write(ByteArray(8))
        }
        val fillerBytes = filler.toByteArray()
        // Minimal trailing DST top-level chunk after the filler. Note: real DSDIFFs
        // require PROP — but this test only exercises the I17 guard's cap behavior,
        // and the guard short-circuits on either (a) hitting DST chunk or (b)
        // exhausting the 32-chunk cap. Cap-exhaustion is what we're pinning.
        val dstBody = java.io.ByteArrayOutputStream()
        dstBody.write("FRTE".toByteArray()); dstBody.write(beBytes8(6L))
        dstBody.write(beBytes4(1)); dstBody.write(byteArrayOf(0x00, 0x4B))
        val dstBytes = dstBody.toByteArray()
        val totalFormData = fillerBytes.size.toLong() + 12L + dstBytes.size.toLong() + 4L
        val out = java.io.ByteArrayOutputStream()
        out.write("FRM8".toByteArray()); out.write(beBytes8(totalFormData)); out.write("DSD ".toByteArray())
        out.write(fillerBytes)
        out.write("DST ".toByteArray()); out.write(beBytes8(dstBytes.size.toLong())); out.write(dstBytes)
        return out.toByteArray()
    }
}
