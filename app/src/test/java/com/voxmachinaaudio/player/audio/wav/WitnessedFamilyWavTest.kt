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

package com.voxmachinaaudio.player.audio.wav

import com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle
import com.voxmachinaaudio.player.common.CodecClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Rite of the Witnessed Family — G1, campaign §3.2.2: the new route into the WAV reader's
 * existing non-PCM branch (an EXTENSIBLE `fmt ` whose sub-format is present and is neither PCM
 * nor IEEE float), and the routes that must not move. A PCM-tagged WAV is read at scan exactly
 * as at base (ruling "Ask FFmpeg": the background pass asks FFmpeg what it is).
 *
 * These tests drive the functions [WavExtractor.extract] calls after the open:
 * [RiffChunkWalker.walk], [WavExtractor.parseFmt] and [WavExtractor.codecName], with the stored
 * codec as `codecName(fmt) ?: probeCodec`. The real [WavExtractor.extract] with a probe is driven
 * in `WitnessedFamilyPatientWitnessTest`.
 */
class WitnessedFamilyWavTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ── Fixtures ─────────────────────────────────────────────────────────────────────────────

    private fun u32Le(n: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun chunk(id: String, body: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(id.toByteArray(Charsets.US_ASCII))
        write(u32Le(body.size))
        write(body)
        if ((body.size and 1) == 1) write(0)
    }.toByteArray()

    private fun wav(vararg chunks: ByteArray): File {
        val payload = ByteArrayOutputStream().apply { chunks.forEach { write(it) } }.toByteArray()
        val out = ByteArrayOutputStream().apply {
            write("RIFF".toByteArray(Charsets.US_ASCII))
            write(u32Le(4 + payload.size))
            write("WAVE".toByteArray(Charsets.US_ASCII))
            write(payload)
        }
        return tmp.newFile().also { it.writeBytes(out.toByteArray()) }
    }

    /** A plain `fmt ` body (16 bytes) with the given tag and width, 2 ch, 44.1 kHz. */
    private fun plainFmt(tag: Int, bits: Int = 16): ByteArray = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        .putShort(tag.toShort()).putShort(2).putInt(44_100).putInt(44_100 * 2 * (bits / 8).coerceAtLeast(1))
        .putShort((2 * (bits / 8).coerceAtLeast(1)).toShort()).putShort(bits.toShort()).array()

    /** An EXTENSIBLE `fmt ` body (40 bytes): container [bits], valid bits 24, sub-format [subFormat]. */
    private fun extensibleFmt(subFormat: Int, bits: Int = 32): ByteArray = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
        .putShort(0xFFFE.toShort()).putShort(2).putInt(44_100).putInt(352_800).putShort(8).putShort(bits.toShort())
        .putShort(22).putShort(24).putInt(3)
        .putShort(subFormat.toShort()).put(byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x10, 0x00, 0x80.toByte(), 0x00, 0x00, 0xAA.toByte(), 0x00, 0x38, 0x9B.toByte(), 0x71))
        .array()

    /** The four DTS sync forms: 16-bit BE, 16-bit LE, 14-bit BE, 14-bit LE. */
    private val syncForms: List<ByteArray> = listOf(
        byteArrayOf(0x7F, 0xFE.toByte(), 0x80.toByte(), 0x01),
        byteArrayOf(0xFE.toByte(), 0x7F, 0x01, 0x80.toByte()),
        byteArrayOf(0x1F, 0xFF.toByte(), 0xE8.toByte(), 0x00),
        byteArrayOf(0xFF.toByte(), 0x1F, 0x00, 0xE8.toByte()),
    )

    private fun dtsData(sync: ByteArray): ByteArray = sync + ByteArray(4_092) { (it * 7).toByte() }

    /** What the reader stores, as production computes it after the open. */
    private data class Read(val pcmRead: Boolean, val codec: String?, val fmtDepth: Int?)

    private fun read(file: File, probeCodec: String?): Read {
        RandomAccessFile(file, "r").use { raf ->
            val walk = RiffChunkWalker.walk(raf.channel, file.length())!!
            val fmt = walk.fmtChunk?.let { WavExtractor.parseFmt(it) }!!
            return Read(
                pcmRead = fmt.isPcmFamily,
                // The scan's PCM read names PCM; otherwise the table's name, else the probe's.
                codec = WavExtractor.codecName(fmt) ?: if (fmt.isPcmFamily) null else probeCodec,
                fmtDepth = fmt.bitDepth,
            )
        }
    }

    // ── A PCM-tagged WAV: read as at base ───────────────────────────────────────────────────

    /**
     * TA1 (what tested): a 16-bit PCM-tagged WAV whose `data` begins with each of the four DTS
     *   sync forms, one with silence, and a float-tagged and an EXTENSIBLE-PCM WAV whose data
     *   begins with a sync word; asserts each takes the PCM read, its `pcm_*` name and its `fmt `
     *   depth, whatever a probe would say.
     * TA2 (user-observable): the folder scan reads every PCM WAV exactly as before this rite; a
     *   DTS-CD is named by the background pass, which asks FFmpeg (ruling "Ask FFmpeg";
     *   `WitnessedFamilyPatientWitnessTest`).
     * TA3 (semantics): I3 for PCM-tagged files at scan; the 4-byte DTS check is deleted.
     */
    @Test
    fun `a PCM WAV is read at scan exactly as at base`() {
        for (head in syncForms + listOf(ByteArray(4))) {
            val file = wav(chunk("fmt ", plainFmt(0x0001)), chunk("data", dtsData(head)))
            assertEquals(Read(true, "pcm_s16le", 16), read(file, probeCodec = "dts"))
        }
        assertEquals(Read(true, "pcm_f32le", 32), read(wav(chunk("fmt ", plainFmt(0x0003, 32)), chunk("data", dtsData(syncForms[0]))), "dts"))
        assertEquals(Read(true, "pcm_s32le", 24), read(wav(chunk("fmt ", extensibleFmt(0x0001)), chunk("data", dtsData(syncForms[0]))), "dts"))
    }

    /**
     * TA1 (what tested): reads `LibrarySyncManager.kt` and asserts the Patient Witness write
     *   cascades the codec as `result.codec ?: candidate.codec`.
     * TA2 (user-observable): a null read on the background pass keeps the codec the scan stored.
     * TA3 (semantics): Kept Witness §3.3 cascade, relied on by I2.
     */
    @Test
    fun `the Patient Witness write cascades the stored codec`() {
        val rel = "src/main/java/com/voxmachinaaudio/player/data/LibrarySyncManager.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var source: String? = null
        while (dir != null && source == null) {
            source = listOf(File(dir, "app/$rel"), File(dir, rel)).firstOrNull { it.exists() }?.readText()
            dir = dir.parentFile
        }
        assertTrue(source!!.contains("codec = result.codec ?: candidate.codec,"))
    }

    // ── (a) EXTENSIBLE sub-format neither PCM nor float ──────────────────────────────────────

    /**
     * TA1 (what tested): EXTENSIBLE `fmt ` bodies whose sub-format tag is DTS (0x0008), AC-3
     *   (0x2000), μ-law (0x0007) or zero; asserts `parseFmt` gives `isPcmFamily = false` and no
     *   depth, the reader takes the probe branch, and the stored codec is the probe's alone (`dts`
     *   with a probe, null with none, never `pcm_*` or the plain-tag table's name).
     * TA2 (user-observable): a WAV that declares DTS (or any other codec) in its EXTENSIBLE header,
     *   scanned on a path that runs the FFmpeg probe, files as the codec the probe names and stops
     *   showing a PCM bit depth; the background pass stores the same name
     *   (`WitnessedFamilyPatientWitnessTest`).
     * TA3 (semantics): I2 for §3.2.2 (a); "the reader never writes `dts` itself".
     */
    @Test
    fun `an EXTENSIBLE WAV whose sub-format is neither PCM nor float takes the probe branch`() {
        for (sub in listOf(0x0008, 0x2000, 0x0007, 0x0000)) {
            val fmt = WavExtractor.parseFmt(extensibleFmt(sub, bits = 16))!!
            assertFalse("sub-format 0x${sub.toString(16)}", fmt.isPcmFamily)
            assertNull(fmt.bitDepth)
            assertNull(fmt.pcmSampleFormat)
            assertNull(WavExtractor.codecName(fmt))
            val file = wav(chunk("fmt ", extensibleFmt(sub, bits = 16)), chunk("data", dtsData(syncForms[1])))
            assertEquals(Read(false, "dts", null), read(file, probeCodec = "dts"))
            assertEquals(Read(false, null, null), read(file, probeCodec = null))
        }
    }

    /**
     * TA1 (what tested): EXTENSIBLE bodies of 18, 22 and 25 bytes (too short to carry the
     *   sub-format's tag at offset 24); asserts PCM family, the depth as before (wBitsPerSample
     *   under 20 bytes, wValidBitsPerSample from 20) and no codec name. EXTENSIBLE PCM and float
     *   sub-formats keep their PCM names.
     * TA2 (user-observable): a WAV with a truncated EXTENSIBLE header keeps the class and depth it
     *   shows today; 24-in-32 PCM and float WAVs are unchanged.
     * TA3 (semantics): I3 ("An EXTENSIBLE body too short to carry a sub-format stays PCM family as
     *   today", G1 brief, deliverable 8; campaign §8).
     */
    @Test
    fun `a short EXTENSIBLE body stays PCM family and PCM or float sub-formats are unchanged`() {
        val full = extensibleFmt(0x0008, bits = 32)
        assertEquals(Triple(true, 32, null), short(full.copyOf(18)))
        assertEquals(Triple(true, 24, null), short(full.copyOf(22)))
        assertEquals(Triple(true, 24, null), short(full.copyOf(25)))
        assertEquals("pcm_s32le", WavExtractor.codecName(WavExtractor.parseFmt(extensibleFmt(0x0001))))
        assertEquals("pcm_f32le", WavExtractor.codecName(WavExtractor.parseFmt(extensibleFmt(0x0003))))
        assertTrue(WavExtractor.parseFmt(extensibleFmt(0x0001))!!.isPcmFamily)
    }

    private fun short(body: ByteArray): Triple<Boolean, Int?, String?> {
        val fmt = WavExtractor.parseFmt(body)!!
        return Triple(fmt.isPcmFamily, fmt.bitDepth, WavExtractor.codecName(fmt))
    }

    /**
     * TA1 (what tested): plain non-PCM tags (ADPCM, A-law, μ-law, IMA ADPCM, an unlisted tag) whose
     *   data begins with a sync word; asserts the non-PCM route and the stored codec exactly as at
     *   base: the table's name, else the probe's.
     * TA2 (user-observable): compressed WAVs keep the codec, class and depth they show today.
     * TA3 (semantics): I3; Kept Witness `NON_PCM_CODEC_NAMES` precedence (`codecName(fmt) ?:
     *   probeCodec`).
     */
    @Test
    fun `plain non-PCM tags keep their existing route and name`() {
        val expected = mapOf(0x0002 to "adpcm_ms", 0x0006 to "pcm_alaw", 0x0007 to "pcm_mulaw", 0x0011 to "adpcm_ima_wav")
        for ((tag, name) in expected) {
            val file = wav(chunk("fmt ", plainFmt(tag, 8)), chunk("data", dtsData(syncForms[0])))
            assertEquals(Read(false, name, null), read(file, probeCodec = "dts"))
        }
        val unlisted = wav(chunk("fmt ", plainFmt(0x0055, 8)), chunk("data", ByteArray(8)))
        assertEquals(Read(false, "mp3", null), read(unlisted, probeCodec = "mp3"))
        assertEquals(Read(false, null, null), read(unlisted, probeCodec = null))
    }
}
