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

package com.voxmachinaaudio.player.data

import com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.DecodeEndWitness
import com.voxmachinaaudio.player.common.ffmpegTableCodecName
import com.voxmachinaaudio.player.common.WITNESSED_FAMILY_FORMAT_KEYS
import com.voxmachinaaudio.player.data.db.formatKeyOf
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.decodeEndedAtShapeChangeNotice
import com.voxmachinaaudio.player.engine.session.SessionLifecycleManagerFixture
import com.voxmachinaaudio.player.heretical.decode.HereticalDecodeResolver
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecClass
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecOracle
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalSourceTruthFactory
import com.voxmachinaaudio.player.heretical.source.MediaExtractorPcmSource
import com.voxmachinaaudio.player.ui.util.formatLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Witnessed Family, G2 ("The Decoder's Word"): the JVM half of the proof.
 *  - I6: the naming function per DTS profile, and through its call sites (the library probe's
 *    stored name, both oracles, both readout label maps; the scanner's and the resolvers' calls are
 *    pinned in source).
 *  - The readout labels in the engine's `codecNameFromMime` and the three heretical MIME maps.
 *  - The one family table and the three readers of it.
 *  - The decode-failure notice: once per ended track on the engine lane (SLM), pinned at the
 *    drain-swap commits and on the heretical lane.
 *  - The JNI lockstep signature of BOTH stream-info classes, read from the C++ constant.
 *  - I4: options reach `avcodec_open2` only through the table; its only `downmix` keys are TrueHD
 *    and MLP, each only above two declared channels (G3).
 *
 * TA1: each mapping, label, table entry, notice path and signature. TA2: a DTS-HD MA file that
 * classed LOSSY, a readout that said "DCA" or "PCM" for DTS, a second hand-kept family list, a
 * notice raised twice or never, or a stream-info class whose constructor drifted from the JNI
 * string (an abort at load) are each a listener-visible fault. TA3: the campaign's §3.2.3-5,
 * §3.3.1-3, §5, §8 (I4, I6).
 */
class WitnessedFamilyDecoderWordTest {

    private val main = File(System.getProperty("user.dir")!!).let { dir ->
        listOf(File(dir, "src/main"), File(dir, "app/src/main")).first { it.isDirectory }
    }

    private fun source(path: String): String = File(main, path).readText()

    // ── I6: the naming function ──────────────────────────────────────────────────

    @Test
    fun `dca with a Master Audio profile is dts_hd_ma, every other dca is dts, other names are unchanged`() {
        for (p in listOf(60, 61, 62)) assertEquals("dts_hd_ma", ffmpegTableCodecName("dca", p))
        for (p in listOf(-99, 0, 1, 2, 3, 4, 59, 63)) assertEquals("dts", ffmpegTableCodecName("dca", p))
        for (n in listOf("ac3", "eac3", "truehd", "mlp", "flac", "aac", "dts", "")) assertEquals(n, ffmpegTableCodecName(n, 60))
    }

    @Test
    fun `through its call sites DTS-HD MA is stored, classed LOSSLESS and labelled, core DTS LOSSY`() {
        assertEquals("dts_hd_ma", SourceFidelityProbe.sanitizeFfmpegCodecName(ffmpegTableCodecName("dca", 60)))
        assertEquals("dts", SourceFidelityProbe.sanitizeFfmpegCodecName(ffmpegTableCodecName("dca", -99)))
        assertEquals(CodecClass.LOSSLESS, LosslessContainerOracle.classifyCodec("dts_hd_ma"))
        assertEquals(CodecClass.LOSSY, LosslessContainerOracle.classifyCodec("dts"))
        assertEquals(HereticalCodecClass.LOSSLESS, HereticalCodecOracle.classifyCodec("dts_hd_ma"))
        assertEquals(HereticalCodecClass.LOSSY, HereticalCodecOracle.classifyCodec("dts"))

        val ma = HereticalSourceTruthFactory.forFfmpeg("dca", 24, 0, "dts", null, profile = 60)
        assertEquals("DTS-HD MA", ma.codecLabel)
        assertEquals(HereticalCodecClass.LOSSLESS, ma.codecClass)
        assertEquals(24, ma.bitDepth)
        val core = HereticalSourceTruthFactory.forFfmpeg("dca", 0, 1_509_000, "dts", null, profile = -99)
        assertEquals("DTS", core.codecLabel)
        assertEquals(HereticalCodecClass.LOSSY, core.codecClass)
        assertEquals(1_509, core.bitrateKbps)

        // The bit-perfect scanner and both engine readout sites name the stream through the function.
        assertTrue(source("java/com/voxmachinaaudio/player/data/BitPerfectScanner.kt")
            .contains("ffmpegTableCodecName(info.codecName, info.profile)"))
        assertTrue(source("java/com/voxmachinaaudio/player/engine/workflow/AndroidPlaybackSourceResolver.kt")
            .contains("ffmpegTableCodecName(ffmpegSource.codecName, ffmpegSource.profile)"))
        assertTrue(source("java/com/voxmachinaaudio/player/engine/workflow/OneFilePlaybackOrchestrator.kt")
            .contains("ffmpegTableCodecName(httpSrc.codecName, httpSrc.profile)"))
        assertTrue(source("java/com/voxmachinaaudio/player/data/SourceFidelityProbe.kt")
            .contains("ffmpegTableCodecName(info.codecName, info.profile)"))
        assertFalse("the dca rename left the probe's table", source("java/com/voxmachinaaudio/player/data/SourceFidelityProbe.kt")
            .contains("\"dca\" to"))
    }

    // ── The readout labels ──────────────────────────────────────────────────────

    private val codecLabels = mapOf(
        "ac3" to "AC-3", "eac3" to "E-AC-3", "dts" to "DTS", "dts_hd_ma" to "DTS-HD MA", "truehd" to "TrueHD", "mlp" to "MLP",
    )
    private val mimeLabels = mapOf(
        "audio/ac3" to "AC-3", "audio/eac3" to "E-AC-3", "audio/vnd.dts" to "DTS", "audio/vnd.dts.hd" to "DTS-HD",
        "audio/true-hd" to "TrueHD", "audio/x-mlp" to "MLP",
    )

    @Test
    fun `the readout names the family in both lanes, codec and MIME maps alike`() {
        for ((codec, label) in codecLabels) {
            assertEquals(label, SourceMetadataFactory.ffmpegCodecToEngineName(codec))
            assertEquals(label, HereticalSourceTruthFactory.ffmpegCodecToEngineName(codec))
        }
        for ((mime, label) in mimeLabels) {
            assertEquals(mime, label, SourceMetadataFactory.codecNameFromMime(mime))
            assertEquals(mime, label, HereticalDecodeResolver.mimeToCodecLabel(mime))
            assertEquals(mime, label, MediaExtractorPcmSource.mimeToCodecLabel(mime))
            assertEquals(mime, label, HereticalSourceTruthFactory.forMediaCodec(mime, 0, 0).codecLabel)
        }
        // Android's audio/vnd.dts.hd also names DTS-HD High Resolution (lossy): the MIME label is "DTS-HD" and no
        // MIME map classes it LOSSLESS; only the profile-backed codec name dts_hd_ma reads "DTS-HD MA".
        val hd = HereticalSourceTruthFactory.forMediaCodec("audio/vnd.dts.hd", 0, 0)
        assertTrue(hd.codecClass != HereticalCodecClass.LOSSLESS)
        assertTrue(com.voxmachinaaudio.player.common.classifyMime("audio/vnd.dts.hd", isDsd = false) !=
            com.voxmachinaaudio.player.common.CodecClass.LOSSLESS)
        // The heretical fallback named DTS "PCM"; it is now classed and named.
        val dts = HereticalSourceTruthFactory.forMediaCodec("audio/vnd.dts", 0, 768_000)
        assertEquals("DTS", dts.codecLabel)
        assertEquals(HereticalCodecClass.LOSSY, dts.codecClass)
    }

    // ── The one family table ────────────────────────────────────────────────────

    @Test
    fun `one family table feeds the Format key, the family filter and the Lossy stamp keys`() {
        assertEquals(
            mapOf(
                "truehd" to "audio/true-hd", "mlp" to "audio/x-mlp", "ac3" to "audio/ac3", "eac3" to "audio/eac3",
                "dts" to "audio/vnd.dts", "dts_hd_ma" to "audio/x-dts-hd-ma",
            ),
            WITNESSED_FAMILY_FORMAT_KEYS,
        )
        for ((codec, key) in WITNESSED_FAMILY_FORMAT_KEYS) {
            assertEquals(key, formatKeyOf("audio/x-matroska", codec))
            assertTrue(FilesystemScanPolicy.isWitnessedFamilyCodec(codec))
            assertTrue("every key has a named Format row", formatLabel(key) != key)
            assertTrue("every family codec is inside the codec table",
                LosslessContainerOracle.classifyCodec(codec) != CodecClass.UNKNOWN)
        }
        assertEquals("DTS-HD MA", formatLabel("audio/x-dts-hd-ma"))
        assertEquals("a raw DTS-HD MIME names no layer", "DTS-HD", formatLabel("audio/vnd.dts.hd"))
        assertEquals(setOf("audio/ac3", "audio/eac3", "audio/vnd.dts"), AlbumFidelityClassifier.CODEC_NAMED_LOSSY_KEYS)
        assertFalse(FilesystemScanPolicy.isWitnessedFamilyCodec("aac"))
        assertEquals("audio/alac", formatKeyOf("audio/mp4", "alac"))
        assertEquals("audio/mp4", formatKeyOf("audio/mp4", "aac"))
        for (name in listOf("a.dts", "a.dtshd", "a.ac3", "a.eac3", "a.ec3", "a.thd", "a.mlp", "a.wma", "a.mka", "a.webm")) {
            assertTrue("$name: the background pass reads its codec", MediaAnnalist.needsFfmpegCodecWitness(name))
        }
        assertFalse(MediaAnnalist.needsFfmpegCodecWitness("a.flac"))
    }

    // ── The decode-failure notice ───────────────────────────────────────────────

    private fun witness(ended: Boolean) = object : DecodeEndWitness { override val endedAtShapeChange = ended }

    @Test
    fun `the engine lane raises the notice once per track that ended at a change of shape`() {
        var notices = 0
        val slm = SessionLifecycleManagerFixture.build(onDecodeEndedAtShapeChange = { notices++ })
        slm.noticeDecodeEndOf(witness(true))
        assertEquals(1, notices)
        slm.noticeDecodeEndOf(witness(false))
        slm.noticeDecodeEndOf("not a decoder source")
        slm.noticeDecodeEndOf(null)
        assertEquals(1, notices)

        val notice = decodeEndedAtShapeChangeNotice(7L)
        assertEquals(ErrorCode.TRANSPORT_ERROR, notice.code)
        assertEquals("File could not be decoded [E03]", notice.summary)
        assertEquals("the same text as a failed decoder open", null, notice.detail)
    }

    @Test
    fun `the notice is read at a completed session, at each drain-swap commit, and on the heretical lane`() {
        val slm = source("java/com/voxmachinaaudio/player/engine/session/SessionLifecycleManager.kt")
        assertTrue(Regex("""if \(outcome == SessionOutcome\.COMPLETED\) \{\s+noticeDecodeEndOf\(activeSessionPipeline\?\.upstream\)\s+noticeDecodeEndOf\(activeByteSessionPipeline\?\.upstream\)\s+noticeDecodeEndOf\(activeDsdPipeline\?\.upstream\)""")
            .containsMatchIn(slm))
        val engine = source("java/com/voxmachinaaudio/player/engine/PlaybackEngine.kt")
        assertTrue(engine.contains("onDecodeEndedAtShapeChange = { coordinator.addError(decodeEndedAtShapeChangeNotice(System.nanoTime())) }"))
        assertTrue(engine.contains("noticeDecodeEndOf = sessionLifecycleManager::noticeDecodeEndOf"))
        val qeb = source("java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt")
        // The float, DSD-to-PCM and integer drain-swap commits read the OUTGOING pipeline before installing the new one.
        assertEquals(2, Regex("""noticeDecodeEndOf\(getActiveSessionPipeline\(\)\?\.upstream\)""").findAll(qeb).count())
        assertTrue(Regex("""noticeDecodeEndOf\(getActiveByteSessionPipeline\(\)\?\.upstream\)(?:\s+//[^\n]*)*\s+getActiveByteSessionPipeline\(\)\?\.requestStop\(\)""").containsMatchIn(qeb))
        assertTrue(Regex("""noticeDecodeEndOf\(getActiveSessionPipeline\(\)\?\.upstream\)(?:\s+//[^\n]*)*\s+setActiveSessionPipeline\(pendingPipeline\)""").containsMatchIn(qeb))
        // The modulated-DSD drain-swap commit reads the outgoing DSD pipeline before stopping and replacing it.
        assertTrue(Regex("""noticeDecodeEndOf\(getActiveDsdPipeline\(\)\?\.upstream\)\s+getActiveDsdPipeline\(\)\?\.requestStop\(\)\s+setActiveDsdPipeline\(newDsdPipeline\)""").containsMatchIn(qeb))

        val hlm = source("java/com/voxmachinaaudio/player/heretical/HereticalLifecycleManager.kt")
        assertEquals(2, Regex("""SessionCompleted\(0L, endedAtShapeChange = session\.endedAtShapeChange\)""").findAll(hlm).count())
        val service = source("java/com/voxmachinaaudio/player/service/PlaybackService.kt")
        assertTrue(Regex("""if \(event\.endedAtShapeChange\) \{\s+engine\.addError\(decodeEndedAtShapeChangeNotice\(System\.nanoTime\(\)\)\)""")
            .containsMatchIn(service))
    }

    // ── JNI lockstep: both stream-info classes ──────────────────────────────────

    private fun descriptor(c: Class<*>): String = when (c) {
        java.lang.Integer.TYPE -> "I"
        java.lang.Long.TYPE -> "J"
        java.lang.Float.TYPE -> "F"
        java.lang.Boolean.TYPE -> "Z"
        else -> "L" + c.name.replace('.', '/') + ";"
    }

    @Test
    fun `both FfmpegNativeSourceInfo constructors match the one JNI signature`() {
        val cpp = source("cpp/ffmpeg_decoder_jni.cpp")
        val sig = Regex("""kSourceInfoCtorSignature =\s+"([^"]+)"\s+"([^"]+)";""").find(cpp)!!.let { it.groupValues[1] + it.groupValues[2] }
        assertTrue(sig.endsWith("Ljava/lang/Integer;I)V"))
        for (cls in listOf(
            com.voxmachinaaudio.player.audio.decode.FfmpegNativeSourceInfo::class.java,
            com.voxmachinaaudio.player.heretical.decode.FfmpegNativeSourceInfo::class.java,
        )) {
            val ctors = cls.constructors.map { ctor -> "(" + ctor.parameterTypes.joinToString("") { descriptor(it) } + ")V" }
            assertTrue("${cls.name}: $ctors lacks $sig", sig in ctors)
            assertTrue("JNI_OnLoad checks ${cls.name}", cpp.contains("\"" + cls.name.replace('.', '/') + "\""))
        }
    }

    // ── I4: the option table ────────────────────────────────────────────────────

    @Test
    fun `options reach avcodec_open2 only through the table, whose only downmix keys are TrueHD and MLP above two channels`() {
        val wrapper = source("cpp/third_party/codecs/ffmpeg/wrapper/ffmpeg_decoder_wrapper.cpp")
        assertEquals("one avcodec_open2 call", 1, Regex("""avcodec_open2\(""").findAll(wrapper).count())
        val table = Regex("""kDecoderOptions\[\] = \{(.*?)\n\};""", RegexOption.DOT_MATCHES_ALL).find(wrapper)!!.groupValues[1]
        val entries = Regex("""\{(AV_CODEC_ID_\w+),\s*"(\w+)",\s*"(\w+)",\s*(-?\d+)\}""").findAll(table)
            .map { listOf(it.groupValues[1], it.groupValues[2], it.groupValues[3], it.groupValues[4]) }.toList()
        assertEquals(
            listOf(
                listOf("AV_CODEC_ID_AC3", "drc_scale", "0", "-1"),
                listOf("AV_CODEC_ID_EAC3", "drc_scale", "0", "-1"),
                listOf("AV_CODEC_ID_TRUEHD", "downmix", "stereo", "2"),
                listOf("AV_CODEC_ID_MLP", "downmix", "stereo", "2"),
            ),
            entries,
        )
        // The structural bar (re-hearing §IV.1): "downmix" appears in the wrapper only as those two keys.
        assertEquals(2, Regex(""""downmix"""").findAll(wrapper).count())
        // The condition reads the stream's declared channel count, held by the context before the open.
        assertTrue(wrapper.contains("const int declared_channels = ctx->ch_layout.nb_channels;"))
        assertTrue(wrapper.contains("if (declared_channels <= option.above_declared_channels) continue;"))
        assertTrue("an unconsumed option fails the open", wrapper.contains("av_dict_count"))
        // No other wrapper call sets a decoder option: av_opt_set appears only on the resampler.
        assertTrue(Regex("""av_opt_set\w*\((?!s->swr_ctx)""").findAll(wrapper).none())
    }
}
