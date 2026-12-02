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

package com.voxmachinaaudio.player.audio.wavpack

import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-JVM unit tests for [WavpackHeaderProbe]. Exercises the 32-byte WavPack 5 block-
 * header parse logic against hand-crafted byte arrays — no fixture files required.
 *
 * Crusade of the Folded Cadence — Gate 1 (closes Logis post-audit P0 finding "no
 * path-level proof artifact for `WavpackHeaderProbe.parseFromStream`").
 *
 * Test surface:
 *  - [parseFromStream_dsd64_stereo_returns_correct_streamInfo] — happy path I1
 *  - [parseFromStream_dsd128_stereo_returns_correct_streamInfo] — DSD128 rate mapping
 *  - [parseFromStream_pcm_wavpack_returns_null] — I2 (PCM falls through to FFmpeg)
 *  - [parseFromStream_magic_mismatch_throws_WavpackParseException] — I3 + Errant E-P2-SAF
 *  - [parseFromStream_truncated_header_throws_WavpackParseException] — defensive
 *  - [parseFromStream_zero_byte_stream_throws] — degenerate input
 *  - [parseFromStream_signature_only_truncation_throws] — defensive
 *  - [parseFromStream_non_standard_srate_throws] — out-of-G1-scope branch
 *  - [parseFromStream_mono_dsd64_returns_single_channel] — MONO_FLAG handling
 *  - [parseFromStream_dsd_zero_total_samples_admits_with_zero_duration] — degenerate
 *    but well-formed-header fixture
 */
class WavpackHeaderProbeTest {

    // ---- Header-byte synthesis helpers ----

    /**
     * Build a 32-byte WavPack 5 block header. All fields little-endian.
     *
     * Layout per WavPack 5 §1 — corrected under Rite of the Named Ceiling G1 (defect 1):
     *   0..3   "wvpk" magic
     *   4..7   ck_size (block size - 8)
     *   8..9   version (0x0410 = WavPack 4/5 default; lawful range [0x402,0x410] inclusive)
     *   10     block_index's bits 32-39 (high byte)
     *   11     total_samples's bits 32-39 (high byte)
     *   12..15 total_samples bits 0-31 (LE32)
     *   16..19 block_index bits 0-31 (LE32)
     *   20..23 block_samples (LE32) — defaults to 1 so every fixture that does not
     *          explicitly test the defect-3 metadata-only-block skip is, by default,
     *          its own format-authoritative block
     *   24..27 flags
     *   28..31 crc
     */
    private fun makeHeader(
        magic: String = "wvpk",
        ckSize: Int = 1024,
        version: Int = 0x0410,
        blockIndexHi: Int = 0,
        blockIndexLo: Long = 0L,
        totalSamplesHi: Int = 0,
        totalSamplesLo: Long = 0L,
        blockSamples: Int = 1,
        flags: Int = 0,
    ): ByteArray {
        val buf = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        val magicBytes = magic.toByteArray(Charsets.US_ASCII)
        // Pad / truncate magic to exactly 4 bytes (defensive — empty magic = zeros).
        for (i in 0 until 4) {
            buf.put(if (i < magicBytes.size) magicBytes[i] else 0)
        }
        buf.putInt(ckSize)
        buf.putShort(version.toShort())
        buf.put(blockIndexHi.toByte())
        buf.put(totalSamplesHi.toByte())
        buf.putInt(totalSamplesLo.toInt())  // low 32 bits
        buf.putInt(blockIndexLo.toInt())    // low 32 bits
        buf.putInt(blockSamples)
        buf.putInt(flags)
        buf.putInt(0)  // crc (probe does not validate)
        return buf.array()
    }

    /** Flag constants mirroring WavpackHeaderProbe internals (private there). */
    private val DSD_FLAG = -0x80000000  // 0x80000000 — bit 31
    private val MONO_FLAG = 0x4         // bit 2
    private val HYBRID_FLAG = 0x8       // bit 3
    private fun srate(idx: Int) = idx shl 23  // SRATE_LSB = 23

    // ---- Tests ----

    /**
     * Minimal ID_DSD_BLOCK sub-block carrying one data byte = dsd_rate_shift.
     * Function id 0x0E + ID_ODD_SIZE(0x40) = 0x4E. size_words=1 → 2 raw bytes, minus 1 pad = 1 data byte.
     * Layout: [id_byte=0x4E, size_byte=0x01, shift, pad].
     */
    private fun idDsdBlock(shift: Int): ByteArray =
        byteArrayOf(0x4E, 0x01, shift.toByte(), 0)

    @Test
    fun parseFromStream_sacd_rip_DSD64_via_sample_rate_sub_block_resolves_to_DSD64() {
        // Real SACD-rip convention: DSD64 (decimated PCM-equivalent rate 352800 Hz) is
        // NOT in the 15-entry SRATE table, so it arrives with SRATE=15 (non-standard
        // sentinel) and the actual rate sits in an ID_SAMPLE_RATE sub-block. The DSD
        // rate multiplier (shift) comes from byte 0 of ID_DSD_BLOCK. For SACD-rip files
        // encoded with PCM-equivalent rate of 352800 Hz, shift=0 → DSD bit rate =
        // 352800 × 8 × 1 = 2_822_400 Hz = DSD64.
        //
        // ID_SAMPLE_RATE: id=0x67 (ID_SAMPLE_RATE_FUNC | ID_OPTIONAL_DATA | ID_ODD_SIZE),
        //   size_words=2 → 4 raw bytes minus 1 pad = 3 data bytes.
        // ID_DSD_BLOCK: minimal 1-byte payload (shift only) per [idDsdBlock].
        val rateBytes = byteArrayOf(
            (352800 and 0xFF).toByte(),
            ((352800 ushr 8) and 0xFF).toByte(),
            ((352800 ushr 16) and 0xFF).toByte(),
        )
        val srBlock = byteArrayOf(
            0x67,              // ID_SAMPLE_RATE(0x07) | ID_OPTIONAL_DATA(0x20) | ID_ODD_SIZE(0x40)
            0x02,              // size_words = 2
            rateBytes[0], rateBytes[1], rateBytes[2],
            0,                 // pad
        )
        val dsdBlock = idDsdBlock(shift = 0)
        val body = srBlock + dsdBlock
        // ck_size = (header(32) + body) − 8. body_len = ck_size − 24.
        val ckSize = 32 + body.size - 8
        val headerBytes = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 88_200L * 60L,
            flags = DSD_FLAG or srate(15),
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(headerBytes + body), fileSize = -1L)
        assertTrue("SRATE=15 + ID_SAMPLE_RATE + ID_DSD_BLOCK must resolve", info != null)
        info!!
        assertEquals("PCM rate 352800 × 8 × 1 = 2_822_400 Hz DSD64 bit-rate", 2_822_400L, info.sampleRateHz)
        assertEquals("DsdRate.DSD64 resolves cleanly from bit-rate", DsdRate.DSD64, info.dsdRate)
        assertEquals("compressionType pinned to WVDSD", "WVDSD", info.compressionType)
    }

    @Test
    fun parseFromStream_sacd_rip_DSD64_via_standard_srate_with_shift_resolves_to_DSD64() {
        // Alternate SACD-rip encoding: SRATE=12 (88200 Hz PCM-equivalent) with
        // dsd_rate_shift=2 in ID_DSD_BLOCK. DSD bit rate = 88200 × 8 × 4 = 2_822_400 Hz.
        // This is the convention found in the field — recovering DSD64 without the
        // shift would mis-compute the bit rate as 705_600 Hz (NPE downstream).
        // Regression guard for the original Whitney Houston Folded Cadence field log.
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 88_200L * 60L,
            flags = DSD_FLAG or srate(12),
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertTrue("SRATE=12 + dsd_rate_shift=2 must resolve to DSD64", info != null)
        info!!
        assertEquals("DSD bit-rate = 88200 × 8 × 4", 2_822_400L, info.sampleRateHz)
        assertEquals("DsdRate.DSD64", DsdRate.DSD64, info.dsdRate)
        assertEquals("compressionType", "WVDSD", info.compressionType)
        assertEquals("Stereo channel default", 2, info.channelCount)
        assertEquals("blockSizePerChannel pinned at 4096", 4096, info.blockSizePerChannel)
        assertEquals("MSB-first bit order", DsdBitOrder.MSB_FIRST, info.bitOrder)
        assertEquals("Block-per-channel interleave", DsdInterleaveMode.BLOCK_PER_CHANNEL, info.interleaveMode)
        assertEquals("dataOffset is owned by the bridge", 0L, info.dataOffset)
    }

    @Test
    fun parseFromStream_resolves_full_dsd_ladder_rate_agnostic() {
        // The probe formula dsdBitRateHz = pcmRateHz × 8 × (1 shl shift) must resolve
        // every supported DSD rate across plausible (pcm, shift) encodings. This guards
        // against regressions that would couple the probe to a specific encoder convention
        // (e.g., admitting only the SACD-rip pcm=88200+shift=2 shape).
        data class Case(val srateIdx: Int, val pcmHz: Int, val shift: Int, val expected: DsdRate)
        val cases = listOf(
            // DSD64 = 2,822,400 Hz — three lawful encodings.
            Case(srateIdx = 9,  pcmHz = 44_100,  shift = 3, expected = DsdRate.DSD64),
            Case(srateIdx = 12, pcmHz = 88_200,  shift = 2, expected = DsdRate.DSD64),
            // DSD128 = 5,644,800 Hz
            Case(srateIdx = 12, pcmHz = 88_200,  shift = 3, expected = DsdRate.DSD128),
            // DSD256 = 11,289,600 Hz
            Case(srateIdx = 12, pcmHz = 88_200,  shift = 4, expected = DsdRate.DSD256),
            // DSD512 = 22,579,200 Hz
            Case(srateIdx = 12, pcmHz = 88_200,  shift = 5, expected = DsdRate.DSD512),
            // DSD1024 = 45,158,400 Hz
            Case(srateIdx = 12, pcmHz = 88_200,  shift = 6, expected = DsdRate.DSD1024),
            // DSD2048 = 90,316,800 Hz — shift=7 is reachable; bound check must permit it.
            Case(srateIdx = 12, pcmHz = 88_200,  shift = 7, expected = DsdRate.DSD2048),
        )
        for (c in cases) {
            val body = idDsdBlock(shift = c.shift)
            val ckSize = 32 + body.size - 8
            val header = makeHeader(
                ckSize = ckSize,
                totalSamplesLo = c.pcmHz.toLong() * (1L shl c.shift),  // ~1 second of audio
                flags = DSD_FLAG or srate(c.srateIdx),
            )
            val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
                ?: error("Probe returned null for ${c.expected.displayName} (pcm=${c.pcmHz}, shift=${c.shift})")
            assertEquals(
                "Probe must resolve ${c.expected.displayName} from pcm=${c.pcmHz} × 8 × (1 shl ${c.shift})",
                c.expected,
                info.dsdRate,
            )
            assertEquals(
                "sampleRateHz matches ${c.expected.displayName} bit rate",
                c.expected.bitRateHz,
                info.sampleRateHz,
            )
        }
    }

    @Test
    fun parseFromStream_dsd_block_missing_throws_SubBlockMalformed() {
        // Without ID_DSD_BLOCK the probe cannot determine the rate multiplier and refuses
        // to admit. Refuse-rather-than-admit closes the QueueEventBridge NPE pathway that
        // arose when admitting with null dsdRate.
        val header = makeHeader(
            ckSize = 24,  // empty body
            totalSamplesLo = 88_200L * 60L,
            flags = DSD_FLAG or srate(12),
        )
        val ex = assertThrows(WavpackParseException::class.java) {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header), fileSize = -1L)
        }
        assertTrue(
            "Missing ID_DSD_BLOCK must throw, not silently admit with null dsdRate",
            ex.message!!.contains("ID_DSD_BLOCK"),
        )
    }

    @Test
    fun parseFromStream_unrecognized_dsd_rate_throws() {
        // SRATE=11 (64000 Hz) with shift=0 → DSD bit rate 64000 × 8 = 512_000 Hz, not in
        // the DsdRate enum. Probe refuses rather than admitting with null dsdRate.
        val body = idDsdBlock(shift = 0)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 64_000L,
            flags = DSD_FLAG or srate(11),
        )
        val ex = assertThrows(WavpackParseException::class.java) {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        }
        assertTrue(
            "Unrecognized DSD bit-rate must throw rather than emit null dsdRate",
            ex.message!!.contains("not a recognized rate"),
        )
    }

    @Test
    fun parseFromStream_pcm_wavpack_returns_null() {
        // DSD_FLAG clear → PCM WavPack → probe returns null (caller falls through to FFmpeg).
        val header = makeHeader(
            totalSamplesLo = 1_000_000L,
            flags = srate(9),  // PCM 44100, no DSD bit
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header), fileSize = 4096L)
        assertNull("PCM-WavPack must return null so MediaAnnalist falls through to FFmpeg path", info)
    }

    @Test
    fun parseFromStream_magic_mismatch_throws_WavpackParseException() {
        // Errant E-P2-SAF: third-party SAF provider returning stream at non-zero offset.
        val header = makeHeader(magic = "junk", flags = DSD_FLAG or srate(9))
        val ex = assertThrows(WavpackParseException::class.java) {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header), fileSize = 100L)
        }
        assertTrue(
            "Exception message must name the magic-byte mismatch class for MediaAnnalist's discriminator",
            ex.message!!.contains("magic-byte mismatch"),
        )
    }

    @Test
    fun parseFromStream_truncated_header_throws_WavpackParseException() {
        val truncated = makeHeader(flags = DSD_FLAG or srate(9)).copyOf(16)
        val ex = assertThrows(WavpackParseException::class.java) {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(truncated), fileSize = 16L)
        }
        assertTrue(ex.message!!.contains("truncated"))
    }

    @Test
    fun parseFromStream_zero_byte_stream_throws() {
        val ex = assertThrows(WavpackParseException::class.java) {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(ByteArray(0)), fileSize = 0L)
        }
        assertTrue(ex.message!!.contains("truncated"))
    }

    @Test
    fun parseFromStream_signature_only_truncation_throws() {
        val magicOnly = "wvpk".toByteArray(Charsets.US_ASCII)
        val ex = assertThrows(WavpackParseException::class.java) {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(magicOnly), fileSize = 4L)
        }
        assertTrue(ex.message!!.contains("truncated"))
    }

    @Test
    fun parseFromStream_non_standard_srate_without_sub_block_throws() {
        // SRATE = 15 sentinel but no body provided (ck_size=24 → body_len=0). With sub-block
        // walking enabled, the probe should now produce a clear "ID_SAMPLE_RATE not found"
        // diagnostic rather than the older "out of G1 scope" rejection.
        val header = makeHeader(
            ckSize = 24,  // body_len = ck_size - 24 = 0
            totalSamplesLo = 100_000L,
            flags = DSD_FLAG or srate(15),
        )
        val ex = assertThrows(WavpackParseException::class.java) {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header), fileSize = 1024L)
        }
        assertTrue(
            "SRATE=15 without ID_SAMPLE_RATE sub-block must throw, not silent mis-rate",
            ex.message!!.contains("ID_SAMPLE_RATE"),
        )
    }

    @Test
    fun parseFromStream_mono_dsd_returns_single_channel() {
        // SRATE=12 (88200) + shift=2 = DSD64 mono.
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 88_200L,
            flags = DSD_FLAG or srate(12) or MONO_FLAG,
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertTrue(info != null)
        assertEquals("MONO_FLAG must yield channelCount=1", 1, info!!.channelCount)
    }

    @Test
    fun parseFromStream_duration_matches_whitney_houston_field_rip() {
        // Scrutator P1-2 closure — verify totalSamples unit assumption (bytes-per-channel,
        // one "sample" = one byte of packed DSD = 8 DSD bits) against the field-observed
        // Whitney Houston SACD-rip 2026-05-12:
        //   Track: 3:50 actual wall-clock duration.
        //   Encoding: SRATE=12 (pcm-eq 88200 Hz) + shift=2 → DSD64 = 2_822_400 Hz bit-rate.
        //   byteRatePerChannel = 88200 × 4 = 352_800 bytes/sec/channel.
        //   totalSamples = 81_360_384 bytes/channel → 81_360_384 ÷ 352_800 = 230.613... sec
        //     = 230_613 ms (3:50.613). Probe's split-form arithmetic
        //     `(n/r)*1000 + (n%r)*1000/r` = (230 × 1000) + (216_384 × 1000 / 352_800)
        //     = 230_000 + 613 = 230_613 ms. Identical to `n*1000/r` for these inputs.
        //     The formula is correct iff totalSamples is bytes-per-channel.
        //   If totalSamples were bits-per-channel, computed duration would be 8× larger
        //     (≈ 30:42) — a previous defect cycle reported 15:22 (different unit shift),
        //     confirming the unit story is "bytes per channel × 8 = bits per channel."
        val totalSamples = 81_360_384L  // bytes-per-channel for ~3:50 of DSD64
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = totalSamples,
            flags = DSD_FLAG or srate(12),
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertTrue("Whitney-shaped DSD64 admission", info != null)
        info!!
        // 81_360_384 bytes/channel ÷ 352_800 bytes/sec/channel = 230.613... sec = 230_613 ms.
        val expectedMs = 81_360_384L * 1000L / 352_800L
        assertEquals(
            "duration formula must yield ~3:50 (got ${info.durationMs} ms, expected $expectedMs ms)",
            expectedMs, info.durationMs,
        )
        assertTrue(
            "duration must be in the 3:48..3:52 window for Whitney-shaped DSD64",
            info.durationMs in 228_000L..232_000L,
        )
        // Bit-count derivation must match: bytes-per-channel × 8.
        assertEquals(
            "sampleCountPerChannel = totalSamples × 8 (bits-per-channel from bytes-per-channel)",
            totalSamples * 8L, info.sampleCountPerChannel,
        )
    }

    @Test
    fun parseFromStream_id_sample_rate_after_id_dsd_block_detects_divergence() {
        // External-audit P1-NEW-2 regression guard. Files where ID_SAMPLE_RATE appears
        // AFTER ID_DSD_BLOCK are spec-lawful (writer-order is convention, not contract).
        // Pre-fix the walker hard-broke on ID_DSD_BLOCK and missed the trailing
        // ID_SAMPLE_RATE → probe admitted at SRATE-table rate, native engine would have
        // used id_srate_hz → silent rate divergence between admission and decode.
        //
        // Construct: SRATE=12 (88200), shift=2 → probe-computed DSD64. After ID_DSD_BLOCK,
        // append ID_SAMPLE_RATE=96000 (deliberate disagreement). Probe MUST detect and
        // throw SubBlockMalformed.
        val dsdBlock = idDsdBlock(shift = 2)
        // ID_SAMPLE_RATE id=0x67 (FUNC | OPTIONAL_DATA | ODD_SIZE), size_words=2 → 4 raw, 1 pad, 3 data.
        val rateBytes = byteArrayOf(
            (96000 and 0xFF).toByte(),
            ((96000 ushr 8) and 0xFF).toByte(),
            ((96000 ushr 16) and 0xFF).toByte(),
        )
        val srBlock = byteArrayOf(0x67, 0x02, rateBytes[0], rateBytes[1], rateBytes[2], 0)
        val body = dsdBlock + srBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 88_200L * 60L,
            flags = DSD_FLAG or srate(12),
        )
        try {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
            fail("Expected SubBlockMalformed for SRATE-table / ID_SAMPLE_RATE divergence (post-ID_DSD_BLOCK)")
        } catch (e: WavpackParseException.SubBlockMalformed) {
            assertTrue(
                "error names the divergence (table=88200 vs sub-block=96000)",
                e.message?.contains("88200") == true && e.message?.contains("96000") == true,
            )
        }
    }

    @Test
    fun parseFromStream_id_channel_info_after_id_dsd_block_admits_multichannel_at_ceiling() {
        // Rite of the Named Ceiling G6 (defect 10) rewrite of the pre-G6 census contract:
        // ID_CHANNEL_INFO=6 (5.1 multichannel) appearing AFTER ID_DSD_BLOCK is now
        // ADMITTED — the ceiling was lifted from 2 to WavpackDsdNativeBridge.MAX_CHANNELS
        // (= 6). This is the sharpest single proof that the census membership delta is
        // real: pre-G6 this exact fixture threw SubBlockMalformed and the file was routed
        // to uriFallback with no DSD identity. External-audit P1-NEW-2's regression guard
        // (walker must still SEE ID_CHANNEL_INFO after ID_DSD_BLOCK) is preserved — only
        // the threshold changed.
        val dsdBlock = idDsdBlock(shift = 2)
        // ID_CHANNEL_INFO id=0x4D (FUNC=0x0D | ODD_SIZE), size_words=1 → 2 raw, 1 pad, 1 data.
        val chBlock = byteArrayOf(0x4D, 0x01, 0x06, 0)
        val body = dsdBlock + chBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 88_200L * 60L,
            flags = DSD_FLAG or srate(12),
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertNotNull("6-channel WavPack-DSD must be admitted at the new ceiling", info)
        assertTrue(
            "channelCount must be 6 (ID_CHANNEL_INFO short-form raw byte)",
            info!!.channelCount == 6,
        )
        assertEquals("WVDSD", info.compressionType)
    }

    @Test
    fun parseFromStream_id_channel_info_exceeding_ceiling_rejects() {
        // The ceiling itself is still enforced — a value ABOVE
        // WavpackDsdNativeBridge.MAX_CHANNELS (6) is refused at admission. Ceiling+1 = 7.
        val dsdBlock = idDsdBlock(shift = 2)
        // ID_CHANNEL_INFO id=0x4D, size_words=1 → 1 data byte = 7.
        val chBlock = byteArrayOf(0x4D, 0x01, 0x07, 0)
        val body = dsdBlock + chBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 88_200L * 60L,
            flags = DSD_FLAG or srate(12),
        )
        try {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
            fail("Expected SubBlockMalformed for ID_CHANNEL_INFO=7 (exceeds the 6-channel ceiling)")
        } catch (e: WavpackParseException.SubBlockMalformed) {
            assertTrue(
                "error names the channel count and the ceiling",
                e.message?.contains("7 channels") == true && e.message?.contains("6-channel ceiling") == true,
            )
        }
    }

    @Test
    fun parseFromStream_id_channel_info_overrides_mono_flag_to_stereo() {
        // Post-audit P1 closure: native engine applies ID_CHANNEL_INFO byte 0 (when 1..2)
        // as an override on top of MONO_FLAG-derived channels. Probe MUST mirror or
        // admission and decode disagree on channelCount → corrupt playback layout.
        //
        // File: flags say MONO (1 channel) but ID_CHANNEL_INFO=2. Native would emit
        // 2-channel layout; probe must report channelCount=2 to match.
        val dsdBlock = idDsdBlock(shift = 2)
        // ID_CHANNEL_INFO id=0x4D (FUNC=0x0D | ODD_SIZE), size_words=1 → 2 raw, 1 pad, 1 data byte = 2.
        val chBlock = byteArrayOf(0x4D, 0x01, 0x02, 0)
        val body = dsdBlock + chBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 88_200L * 60L,
            flags = DSD_FLAG or srate(12) or MONO_FLAG,  // flag says mono
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertNotNull("probe must admit", info)
        assertEquals(
            "ID_CHANNEL_INFO=2 must override MONO_FLAG=1 to match native engine's precedence",
            2, info!!.channelCount,
        )
    }

    @Test
    fun parseFromStream_id_channel_info_overrides_stereo_flag_to_mono() {
        // Symmetric: flags say stereo (MONO_FLAG clear) but ID_CHANNEL_INFO=1. Native
        // would emit 1-channel layout; probe must report channelCount=1 to match.
        val dsdBlock = idDsdBlock(shift = 2)
        val chBlock = byteArrayOf(0x4D, 0x01, 0x01, 0)  // ID_CHANNEL_INFO byte 0 = 1
        val body = dsdBlock + chBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 88_200L * 60L,
            flags = DSD_FLAG or srate(12),  // flag says stereo (MONO_FLAG clear)
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertNotNull("probe must admit", info)
        assertEquals(
            "ID_CHANNEL_INFO=1 must override absent-MONO_FLAG to match native engine's precedence",
            1, info!!.channelCount,
        )
    }

    @Test
    fun parseFromStream_dsd_zero_total_samples_admits_with_zero_duration() {
        // Well-formed DSD header with totalSamples=0 (encoder omitted the count for high-rate files).
        // SRATE=12 (88200) + shift=2 → DSD64 = 2_822_400 Hz.
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 0L,
            flags = DSD_FLAG or srate(12),
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = 4096L)
        assertTrue("DSD admission must not depend on non-zero totalSamples", info != null)
        info!!
        assertEquals("Zero samples → zero duration (honest)", 0L, info.durationMs)
        assertEquals("Zero samples → zero per-channel byte count", 0L, info.sampleCountPerChannel)
        assertEquals("DSD bit-rate from SRATE=12 + shift=2 = DSD64", 2_822_400L, info.sampleRateHz)
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Six Closures HC-1 — first-block `total_samples = 0xFFFFFFFF` sentinel
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * G1-T1 — sentinel `total_samples = 0xFFFFFFFF` admits the stream with unknown
     * duration (0L) rather than computing a bogus ~34 G-sample count.
     */
    @Test
    fun parseFromStream_recognizesUnknownDurationSentinel_emitsZeroDuration() {
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 0xFFFFFFFFL,  // sentinel — written as low 32 bits
            flags = DSD_FLAG or srate(12),
        )
        val info = WavpackHeaderProbe.parseFromStream(
            ByteArrayInputStream(header + body),
            fileSize = 1_000_000L,
        )
        assertNotNull("Sentinel-bearing header must still admit DSD payload", info)
        info!!
        assertEquals("Sentinel → durationMs = 0L (unknown)", 0L, info.durationMs)
        assertEquals(
            "Sentinel → sampleCountPerChannel = 0L (unknown)",
            0L,
            info.sampleCountPerChannel,
        )
        assertEquals(
            "Sentinel → dataSize = 0L (native engine reads to EOF)",
            0L,
            info.dataSize,
        )
    }

    /**
     * G1-T2 — non-sentinel `totalSamples` is computed unchanged (no regression).
     */
    @Test
    fun parseFromStream_nonSentinelTotalSamples_unchanged() {
        val totalSamples = 1_000_000L
        val body = idDsdBlock(shift = 3)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = totalSamples,
            flags = DSD_FLAG or srate(9),  // SRATE idx 9 = 44100; shift=3 → 44100 × 8 × 8 = 2_822_400 Hz = DSD64
        )
        val info = WavpackHeaderProbe.parseFromStream(
            ByteArrayInputStream(header + body),
            fileSize = 1_000_000L,
        )
        assertNotNull(info)
        info!!
        // byteRatePerChannel = 44100 * (1 shl 3) = 352_800 bytes/sec
        // durationMs = 1_000_000 * 1000 / 352_800 ≈ 2834
        val expectedByteRate = 44100L * 8L
        val expectedMs = (totalSamples / expectedByteRate) * 1000L +
            (totalSamples % expectedByteRate) * 1000L / expectedByteRate
        assertEquals(expectedMs, info.durationMs)
        assertEquals(totalSamples * 8L, info.sampleCountPerChannel)
    }

    /**
     * G1-T3 — `totalSamples = 0` continues to emit `durationMs = 0` (degenerate, not
     * sentinel). Pinned alongside the new sentinel branch so the two zero-producing
     * paths remain distinguishable in audit.
     */
    @Test
    fun parseFromStream_zeroTotalSamples_unchanged() {
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 0L,
            flags = DSD_FLAG or srate(12),
        )
        val info = WavpackHeaderProbe.parseFromStream(
            ByteArrayInputStream(header + body),
            fileSize = 4096L,
        )
        assertNotNull(info)
        info!!
        assertEquals("Zero totalSamples → durationMs = 0L", 0L, info.durationMs)
        assertEquals(
            "Zero totalSamples → sampleCountPerChannel = 0L",
            0L,
            info.sampleCountPerChannel,
        )
        // dataSize comes from fileSize (not the sentinel branch).
        assertEquals(
            "Zero (non-sentinel) totalSamples → dataSize from fileSize",
            4096L,
            info.dataSize,
        )
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Rite of the Named Ceiling — Gate 1 (Kotlin half)
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Defect 1 — a 40-bit `total_samples` value genuinely above 2³² (byte 11 nonzero)
     * must be read in full, not truncated to its low 32 bits. Mirrors the campaign §9
     * empirical finding: `byte11=0x01` paired with a low-word wrap is a real >2³² file,
     * not the unknown-length sentinel (whose high byte reads 0x00).
     */
    @Test
    fun parseFromStream_totalSamples40Bit_above2pow32_readsFullWidth() {
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val totalSamplesLo = 1_000_000_000L // low 32 bits — well below 0xFFFFFFFF, not the sentinel
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesHi = 1, // byte 11 = 0x01 → +2^32
            totalSamplesLo = totalSamplesLo,
            flags = DSD_FLAG or srate(12), // pcm=88200, shift=2 → byteRate = 352_800
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertNotNull("40-bit total_samples above 2^32 must still admit", info)
        info!!
        val totalSamples40Bit = (1L shl 32) or totalSamplesLo
        assertEquals(
            "sampleCountPerChannel must reflect the full 40-bit total, not the truncated low 32 bits",
            totalSamples40Bit * 8L,
            info.sampleCountPerChannel,
        )
        val byteRate = 88_200L * 4L
        val expectedMs = (totalSamples40Bit / byteRate) * 1000L + (totalSamples40Bit % byteRate) * 1000L / byteRate
        assertEquals("durationMs must be computed from the full 40-bit total", expectedMs, info.durationMs)
    }

    /**
     * The sentinel is defined on the LOW 32 bits only (spec §2.0) and must NOT be
     * widened to a 40-bit comparison. A header whose low word is 0xFFFFFFFF is treated
     * as the unknown-length sentinel EVEN IF the high byte is nonzero — the two cases
     * are indistinguishable by the spec's own definition, and the sentinel wins.
     */
    @Test
    fun parseFromStream_sentinelLowWordWins_evenWithNonzeroHighByte() {
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesHi = 1, // nonzero high byte — would suggest a real 40-bit value
            totalSamplesLo = 0xFFFFFFFFL, // but the low word is the sentinel pattern
            flags = DSD_FLAG or srate(12),
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = 1_000_000L)
        assertNotNull(info)
        info!!
        assertEquals("Sentinel (low word) must win regardless of high byte → durationMs = 0", 0L, info.durationMs)
        assertEquals(
            "Sentinel (low word) must win regardless of high byte → sampleCountPerChannel = 0",
            0L,
            info.sampleCountPerChannel,
        )
        assertEquals("Sentinel → dataSize = 0 (native reads to EOF)", 0L, info.dataSize)
    }

    /**
     * Defect 4 — `total_samples` is adopted only when `block_index == 0`. A cut or
     * pipe-created file's first surviving block may carry a nonzero `block_index` and a
     * stale/meaningless `total_samples` that must not be fabricated into a duration.
     */
    @Test
    fun parseFromStream_nonzeroBlockIndex_suppressesTotalSamplesAdoption() {
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            blockIndexLo = 5L, // nonzero block_index — not the file's first block
            totalSamplesLo = 1_000_000L, // otherwise-plausible, non-sentinel total
            flags = DSD_FLAG or srate(12),
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = 4096L)
        assertNotNull("block_index != 0 must not prevent admission", info)
        info!!
        assertEquals("block_index != 0 → total_samples not adopted → durationMs = 0", 0L, info.durationMs)
        assertEquals(
            "block_index != 0 → total_samples not adopted → sampleCountPerChannel = 0",
            0L,
            info.sampleCountPerChannel,
        )
        assertEquals("block_index != 0 → total_samples not adopted → dataSize = 0", 0L, info.dataSize)
    }

    /** Regression guard: block_index == 0 (the default) continues to adopt normally. */
    @Test
    fun parseFromStream_zeroBlockIndex_adoptsTotalSamplesNormally() {
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            blockIndexLo = 0L,
            totalSamplesLo = 1_000_000L,
            flags = DSD_FLAG or srate(12),
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = 4096L)
        assertNotNull(info)
        info!!
        assertTrue("block_index == 0 must adopt total_samples → nonzero duration", info.durationMs > 0L)
        assertEquals(1_000_000L * 8L, info.sampleCountPerChannel)
        assertEquals(4096L, info.dataSize)
    }

    /**
     * Defect 6 — the sub-block function id is a 6-bit space. A raw `0x07` id byte
     * (ID_SHAPING_WEIGHTS, no ID_OPTIONAL_DATA bit) must NOT alias `0x27`
     * (ID_SAMPLE_RATE) under the old 5-bit mask. Its payload is deliberately shaped as a
     * value that would corrupt/diverge the resolved rate if misread as ID_SAMPLE_RATE —
     * under the fixed 6-bit mask it is skipped as an uninteresting sub-block instead.
     */
    @Test
    fun parseFromStream_id0x07_doesNotAliasId0x27_sampleRate() {
        // id=0x07 (ID_SHAPING_WEIGHTS, no ID_OPTIONAL_DATA/ID_ODD_SIZE/ID_LARGE_BLOCK bits),
        // size_words=2 → 4 raw data bytes, no pad. Payload chosen so that, misread as an
        // LE sample-rate value, it would produce a rate wildly diverging from the
        // SRATE-table value (88200) and trip the P1-1 divergence throw.
        val fakeShapingWeights = byteArrayOf(0x07, 0x02, 0x11.toByte(), 0x22.toByte(), 0x33.toByte(), 0x44.toByte())
        val dsdBlock = idDsdBlock(shift = 2)
        val body = fakeShapingWeights + dsdBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 88_200L * 60L,
            flags = DSD_FLAG or srate(12), // SRATE-table rate = 88200
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertNotNull(
            "id=0x07 (ID_SHAPING_WEIGHTS) must not be misread as ID_SAMPLE_RATE and must not throw",
            info,
        )
        info!!
        assertEquals(
            "SRATE-table rate (88200) must be used unmolested — id=0x07 correctly ignored",
            2_822_400L, // 88200 * 8 * (1 shl 2)
            info.sampleRateHz,
        )
    }

    /**
     * Defect 6, complementary direction — a bare `0x27` id byte (ID_SAMPLE_RATE, no
     * ID_ODD_SIZE/ID_LARGE_BLOCK bits set) must be correctly recognized under the 6-bit
     * mask, independent of the ID_OPTIONAL_DATA-bearing encodings already covered
     * elsewhere in this file.
     */
    @Test
    fun parseFromStream_bareId0x27_recognizedAsSampleRate() {
        // id=0x27 (ID_SAMPLE_RATE_FUNC | ID_OPTIONAL_DATA, no odd/large), size_words=2 →
        // 4 raw data bytes, no pad. SRATE=15 sentinel forces reliance on this sub-block.
        val rateBytes = byteArrayOf(
            (352800 and 0xFF).toByte(),
            ((352800 ushr 8) and 0xFF).toByte(),
            ((352800 ushr 16) and 0xFF).toByte(),
            0,
        )
        val srBlock = byteArrayOf(0x27, 0x02, rateBytes[0], rateBytes[1], rateBytes[2], rateBytes[3])
        val dsdBlock = idDsdBlock(shift = 0)
        val body = srBlock + dsdBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 88_200L * 60L,
            flags = DSD_FLAG or srate(15),
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertNotNull("bare id=0x27 must resolve ID_SAMPLE_RATE under the 6-bit mask", info)
        info!!
        assertEquals(2_822_400L, info.sampleRateHz)
        assertEquals(DsdRate.DSD64, info.dsdRate)
    }

    /** Defect 5 — version 0x410 (the reference encoder's own stamp) must be accepted. */
    @Test
    fun parseFromStream_version0x410_accepted() {
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(ckSize = ckSize, version = 0x0410, totalSamplesLo = 88_200L * 60L, flags = DSD_FLAG or srate(12))
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertNotNull("version 0x410 (ceiling, inclusive) must be accepted", info)
    }

    /** Defect 5 — version 0x411, one past the spec ceiling, must be refused. */
    @Test
    fun parseFromStream_version0x411_refused() {
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(ckSize = ckSize, version = 0x0411, totalSamplesLo = 88_200L * 60L, flags = DSD_FLAG or srate(12))
        val ex = assertThrows(WavpackParseException.VersionUnsupported::class.java) {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        }
        assertTrue(ex.message!!.contains("version"))
    }

    /** Defect 5 — version 0x402 (the spec floor) must be accepted. */
    @Test
    fun parseFromStream_version0x402_accepted() {
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(ckSize = ckSize, version = 0x0402, totalSamplesLo = 88_200L * 60L, flags = DSD_FLAG or srate(12))
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertNotNull("version 0x402 (floor, inclusive) must be accepted", info)
    }

    /** Defect 5 — version 0x401, one below the spec floor, must be refused. */
    @Test
    fun parseFromStream_version0x401_refused() {
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(ckSize = ckSize, version = 0x0401, totalSamplesLo = 88_200L * 60L, flags = DSD_FLAG or srate(12))
        val ex = assertThrows(WavpackParseException.VersionUnsupported::class.java) {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        }
        assertTrue(ex.message!!.contains("version"))
    }

    /**
     * Defect 7 — a block declaring both DSD_FLAG and HYBRID_FLAG is a format-lawful but
     * decoder-unsupported combination (the format permits it; the reference encoder
     * never emits it; a hostile/future file might). Must be refused, not silently
     * processed by a decoder that assumes lossless-only DSD blocks.
     */
    @Test
    fun parseFromStream_hybridPlusDsd_refused() {
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 88_200L * 60L,
            flags = DSD_FLAG or HYBRID_FLAG or srate(12),
        )
        val ex = assertThrows(WavpackParseException.UnsupportedFlags::class.java) {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        }
        assertTrue(ex.message!!.contains("hybrid"))
    }

    /**
     * Defect 3 — a metadata-only leading block (`block_samples == 0`, e.g. a large
     * embedded cover-art block, DSD_FLAG clear because it carries no audio) must be
     * skipped rather than causing the file to be misclassified as PCM. The genuine DSD
     * audio block that follows must be found and correctly parsed.
     */
    @Test
    fun parseFromStream_metadataOnlyLeadingBlock_skippedToFindAudioBlock() {
        // Leading metadata-only block: block_samples = 0, a filler body (standing in for
        // embedded cover art), DSD_FLAG clear (irrelevant — it's metadata, not audio).
        val fillerBody = ByteArray(64) { 0x5A }
        val metadataCkSize = 32 + fillerBody.size - 8
        val metadataHeader = makeHeader(
            ckSize = metadataCkSize,
            blockSamples = 0,
            flags = 0, // no DSD flag — would have misclassified as PCM pre-fix
        )

        // Genuine DSD audio block follows.
        val dsdBody = idDsdBlock(shift = 2)
        val dsdCkSize = 32 + dsdBody.size - 8
        val dsdHeader = makeHeader(
            ckSize = dsdCkSize,
            blockSamples = 4096,
            totalSamplesLo = 88_200L * 60L,
            flags = DSD_FLAG or srate(12),
        )

        val stream = ByteArrayInputStream(metadataHeader + fillerBody + dsdHeader + dsdBody)
        val info = WavpackHeaderProbe.parseFromStream(stream, fileSize = -1L)
        assertNotNull(
            "a metadata-only leading block must not cause the file to be misclassified as PCM (null)",
            info,
        )
        info!!
        assertEquals("DSD64 resolved from the genuine audio block, not the metadata block", 2_822_400L, info.sampleRateHz)
        assertEquals(2, info.channelCount)
    }

    /**
     * Defect 3 — the leading-metadata-block skip is bounded (mirrors native
     * `kMaxLeadingMetadataBlocks = 256`). A hostile stream of endless zero-sample blocks
     * must be refused, not spin the probe forever.
     */
    @Test
    fun parseFromStream_tooManyLeadingMetadataBlocks_refused() {
        val stream = java.io.ByteArrayOutputStream()
        // 256 metadata-only blocks (empty body) — one more than the search is willing to
        // traverse without finding an audio-bearing block.
        repeat(256) {
            stream.write(makeHeader(ckSize = 24, blockSamples = 0, flags = 0))
        }
        val ex = assertThrows(WavpackParseException.Generic::class.java) {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(stream.toByteArray()), fileSize = -1L)
        }
        assertTrue(ex.message!!.contains("leading metadata-only"))
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Pre-Merge Fixup Fix 1 — PCM cohort regression guard
    //
    // Between Rite of the Named Ceiling G1 and this fixup, the version-range check ran
    // unconditionally on every block header (readRawBlockHeader), including PCM WavPack
    // blocks whose DSD_FLAG is clear. A legitimate old PCM `.wv` file (version 0x0400/
    // 0x0401, plays fine via FFmpeg today) tripped VersionUnsupported instead of the
    // probe's own return-null-and-let-FFmpeg-have-it contract, and WavpackExtractor
    // routed it to uriFallback — a permanently mis-typed row for a cohort this campaign
    // was never scoped to touch. These four tests pin the fix: DSD_FLAG discrimination
    // must run BEFORE the version-range (defect 5) and hybrid+DSD (defect 7) refusals.
    // ──────────────────────────────────────────────────────────────────────────

    /** Regression guard — PCM WavPack at version 0x0401 (below VERSION_MIN) returns null, does not throw. */
    @Test
    fun parseFromStream_pcmWavpack_version0x0401_returnsNull_doesNotThrow() {
        val header = makeHeader(
            version = 0x0401,
            totalSamplesLo = 1_000_000L,
            flags = srate(9),  // PCM, DSD_FLAG clear
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header), fileSize = 4096L)
        assertNull(
            "PCM WavPack at a pre-VERSION_MIN version must fall through to FFmpeg (null), not throw",
            info,
        )
    }

    /** Regression guard — PCM WavPack at version 0x0410 (a version above the DSD-scoped floor) also returns null. */
    @Test
    fun parseFromStream_pcmWavpack_version0x0410_returnsNull_doesNotThrow() {
        val header = makeHeader(
            version = 0x0410,
            totalSamplesLo = 1_000_000L,
            flags = srate(9),  // PCM, DSD_FLAG clear
        )
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header), fileSize = 4096L)
        assertNull("PCM WavPack at version 0x0410 must also fall through to FFmpeg (null)", info)
    }

    /** Defect 5 not regressed — a DSD block at version 0x0411 (above VERSION_MAX) still throws. */
    @Test
    fun parseFromStream_dsdWavpack_version0x0411_stillThrowsVersionUnsupported() {
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            version = 0x0411,
            totalSamplesLo = 88_200L * 60L,
            flags = DSD_FLAG or srate(12),
        )
        val ex = assertThrows(WavpackParseException.VersionUnsupported::class.java) {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        }
        assertTrue(ex.message!!.contains("version"))
    }

    /** Defect 7 not regressed — a DSD block with HYBRID_FLAG also set still throws. */
    @Test
    fun parseFromStream_dsdWavpack_hybridPlusDsd_stillThrowsUnsupportedFlags() {
        val body = idDsdBlock(shift = 2)
        val ckSize = 32 + body.size - 8
        val header = makeHeader(
            ckSize = ckSize,
            totalSamplesLo = 88_200L * 60L,
            flags = DSD_FLAG or HYBRID_FLAG or srate(12),
        )
        val ex = assertThrows(WavpackParseException.UnsupportedFlags::class.java) {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        }
        assertTrue(ex.message!!.contains("hybrid"))
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Rite of the Faithful Mirror — Gate 1: ID_CHANNEL_INFO long/short form parse
    //
    // All payloads below are real WavPack 5.9.0 reference-encoder output, measured
    // 2026-07-29 (campaign §6), not invented bytes. Short form (dataLen 1-5) stores
    // the channel count raw in byte 0; long form (dataLen >= 6) stores count-1.
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Build an `ID_CHANNEL_INFO` sub-block from a raw data payload, choosing
     * odd/even framing (ID_ODD_SIZE + pad byte) automatically so `dataLen` comes
     * out equal to `payload.size` — mirrors the walker's `dataLen = rawBytes -
     * padBytes` arithmetic used to select short vs. long form.
     */
    private fun idChannelInfoBlock(payload: ByteArray): ByteArray {
        val odd = payload.size % 2 != 0
        val rawBytes = if (odd) payload.size + 1 else payload.size
        val sizeWords = rawBytes / 2
        val idByte = if (odd) 0x4D else 0x0D  // ID_CHANNEL_INFO_FUNC(0x0D) [| ID_ODD_SIZE(0x40)]
        return byteArrayOf(idByte.toByte(), sizeWords.toByte()) + payload + (if (odd) byteArrayOf(0) else byteArrayOf())
    }

    /** I-G1.1 regression guard — 6-channel short form (`06 3f`, dataLen=2) unchanged. */
    @Test
    fun parseFromStream_channelInfo_shortForm_6ch_twoByte_parsesRaw() {
        val dsdBlock = idDsdBlock(shift = 2)
        val chBlock = idChannelInfoBlock(byteArrayOf(0x06, 0x3f))
        val body = dsdBlock + chBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(ckSize = ckSize, totalSamplesLo = 88_200L * 60L, flags = DSD_FLAG or srate(12))
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertNotNull("6-channel short-form (2-byte payload) must admit", info)
        assertEquals("short form reads byte 0 raw — unchanged by the fix", 6, info!!.channelCount)
    }

    /** I-G1.1 regression guard — 6-channel short form, all channels unassigned (`06`, dataLen=1) unchanged. */
    @Test
    fun parseFromStream_channelInfo_shortForm_6ch_oneByte_parsesRaw() {
        val dsdBlock = idDsdBlock(shift = 2)
        val chBlock = idChannelInfoBlock(byteArrayOf(0x06))
        val body = dsdBlock + chBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(ckSize = ckSize, totalSamplesLo = 88_200L * 60L, flags = DSD_FLAG or srate(12))
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertNotNull("6-channel short-form (1-byte, fully unassigned) must admit", info)
        assertEquals("short form reads byte 0 raw — unchanged by the fix", 6, info!!.channelCount)
    }

    /** I-G1.1 regression guard — 10-channel short form (`0a ff 03`, dataLen=3) unchanged. */
    @Test
    fun parseFromStream_channelInfo_shortForm_10ch_threeByte_parsesRaw_thenRejectedAtCeiling() {
        val dsdBlock = idDsdBlock(shift = 2)
        val chBlock = idChannelInfoBlock(byteArrayOf(0x0a, 0xff.toByte(), 0x03))
        val body = dsdBlock + chBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(ckSize = ckSize, totalSamplesLo = 88_200L * 60L, flags = DSD_FLAG or srate(12))
        try {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
            fail("10-channel short-form must be refused (exceeds 6-channel ceiling)")
        } catch (e: WavpackParseException.SubBlockMalformed) {
            assertTrue(
                "short form reads byte 0 raw (10), unchanged by the fix",
                e.message?.contains("10 channels") == true,
            )
        }
    }

    /** Long form (16ch, `0f 0b 00 ff ff 00`, dataLen=6) decodes to the true count via +1. */
    @Test
    fun parseFromStream_channelInfo_longForm_16ch_parsesTrueCount_thenRejectedAtCeiling() {
        val dsdBlock = idDsdBlock(shift = 2)
        val chBlock = idChannelInfoBlock(byteArrayOf(0x0f, 0x0b, 0x00, 0xff.toByte(), 0xff.toByte(), 0x00))
        val body = dsdBlock + chBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(ckSize = ckSize, totalSamplesLo = 88_200L * 60L, flags = DSD_FLAG or srate(12))
        try {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
            fail("16-channel long-form must be refused (exceeds 6-channel ceiling)")
        } catch (e: WavpackParseException.SubBlockMalformed) {
            assertTrue(
                "long form must decode byte0(0x0f=15)+1 = 16, not 15 (I-G1.4)",
                e.message?.contains("16 channels") == true,
            )
            assertTrue(
                "must NOT report the pre-fix under-count of 15",
                e.message?.contains("15 channels") != true,
            )
        }
    }

    /** Long form (24ch, `17 13 00 ff ff ff`, dataLen=6) decodes to the true count via +1. */
    @Test
    fun parseFromStream_channelInfo_longForm_24ch_parsesTrueCount() {
        val dsdBlock = idDsdBlock(shift = 2)
        val chBlock = idChannelInfoBlock(byteArrayOf(0x17, 0x13, 0x00, 0xff.toByte(), 0xff.toByte(), 0xff.toByte()))
        val body = dsdBlock + chBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(ckSize = ckSize, totalSamplesLo = 88_200L * 60L, flags = DSD_FLAG or srate(12))
        try {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
            fail("24-channel long-form must be refused (exceeds 6-channel ceiling)")
        } catch (e: WavpackParseException.SubBlockMalformed) {
            assertTrue(
                "long form must decode byte0(0x17=23)+1 = 24",
                e.message?.contains("24 channels") == true,
            )
        }
    }

    /** Long form (32ch, `1f 1a 00 ff ff ff ff`, dataLen=7) decodes to the true count via +1. */
    @Test
    fun parseFromStream_channelInfo_longForm_32ch_parsesTrueCount() {
        val dsdBlock = idDsdBlock(shift = 2)
        val chBlock = idChannelInfoBlock(
            byteArrayOf(0x1f, 0x1a, 0x00, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte()),
        )
        val body = dsdBlock + chBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(ckSize = ckSize, totalSamplesLo = 88_200L * 60L, flags = DSD_FLAG or srate(12))
        try {
            WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
            fail("32-channel long-form must be refused (exceeds 6-channel ceiling)")
        } catch (e: WavpackParseException.SubBlockMalformed) {
            assertTrue(
                "long form must decode byte0(0x1f=31)+1 = 32",
                e.message?.contains("32 channels") == true,
            )
        }
    }

    /**
     * I-G1.3 boundary — dataLen=5 is still short form (raw byte 0 = count). Contrived
     * (not encoder-observed) payload chosen purely to sit exactly on the boundary.
     */
    @Test
    fun parseFromStream_channelInfo_dataLen5_isShortForm_readsRaw() {
        val dsdBlock = idDsdBlock(shift = 2)
        val chBlock = idChannelInfoBlock(byteArrayOf(0x05, 0, 0, 0, 0))
        val body = dsdBlock + chBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(ckSize = ckSize, totalSamplesLo = 88_200L * 60L, flags = DSD_FLAG or srate(12))
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertNotNull("dataLen=5 (short form) must admit at 5 channels", info)
        assertEquals("dataLen=5 is short form — byte 0 read raw, no +1", 5, info!!.channelCount)
    }

    /**
     * I-G1.3 boundary — dataLen=6 is long form (raw byte 0 = count - 1). Contrived
     * payload chosen purely to sit exactly on the boundary; byte 0 = 5 decodes to 6.
     */
    @Test
    fun parseFromStream_channelInfo_dataLen6_isLongForm_readsPlusOne() {
        val dsdBlock = idDsdBlock(shift = 2)
        val chBlock = idChannelInfoBlock(byteArrayOf(0x05, 0, 0, 0, 0, 0))
        val body = dsdBlock + chBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(ckSize = ckSize, totalSamplesLo = 88_200L * 60L, flags = DSD_FLAG or srate(12))
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertNotNull("dataLen=6 (long form) must admit at 6 channels", info)
        assertEquals("dataLen=6 is long form — byte 0 (5) + 1 = 6, at the ceiling exactly", 6, info!!.channelCount)
    }

    /**
     * Logis [P2] closure — dataLen=20 sits outside native's accepted [1,7] range
     * (wv_file_engine.cpp:428: `data_len == 0 || data_len > 7` -> malformed) and must
     * NOT populate channelInfo. With no ID_CHANNEL_INFO recognized, admission falls
     * back to MONO_FLAG derivation (absent here -> stereo), not a fabricated count.
     */
    @Test
    fun parseFromStream_channelInfo_dataLen20_exceedsAcceptedRange_doesNotPopulate() {
        val dsdBlock = idDsdBlock(shift = 2)
        val chBlock = idChannelInfoBlock(ByteArray(20) { 0x05 })
        val body = dsdBlock + chBlock
        val ckSize = 32 + body.size - 8
        val header = makeHeader(ckSize = ckSize, totalSamplesLo = 88_200L * 60L, flags = DSD_FLAG or srate(12))
        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(header + body), fileSize = -1L)
        assertNotNull("out-of-range ID_CHANNEL_INFO must not block admission", info)
        assertEquals(
            "dataLen=20 must not populate channelInfo; falls back to MONO_FLAG-absent default (stereo)",
            2,
            info!!.channelCount,
        )
    }
}
