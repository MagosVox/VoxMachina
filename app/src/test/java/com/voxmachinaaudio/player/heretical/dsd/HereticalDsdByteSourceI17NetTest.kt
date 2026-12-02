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

package com.voxmachinaaudio.player.heretical.dsd

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream

/**
 * Gate D — Wayward Fold: I17 container-shape cross-check tests for heretical [DsdByteSource].
 *
 * Covers Gate-D deliverable (f):
 *   - Direct construction with a [ByteArrayInputStream] containing a synthetic FRM8 +
 *     DST-chunk DFF body → assert construction THROWS (fail-closed).
 *   - Direct construction with a raw DSD body (non-FRM8 magic) → assert NO throw
 *     (no false-positive on legitimate DSF/DFF raw-DSD streams).
 *   - Direct construction from a mark-unsupported stream → assert NO throw
 *     (production ContentResolver path: markSupported()==false → early return).
 *
 * The I17 guard fires only when `this::class == DsdByteSource::class` AND the stream
 * supports mark()/reset() AND the stream begins with FRM8 magic AND a DST top-level
 * chunk is encountered in the envelope walk. All three conditions are tested.
 *
 * Mirrors the main-line audio/dsd I17 hardening test. All streams are synthetic
 * [ByteArrayInputStream] values — no native code, no ContentResolver required.
 */
class HereticalDsdByteSourceI17NetTest {

    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * Build a [DsdStreamInfo] for a direct raw-DSD source (compressionType = "DSD ").
     * blockSizePerChannel = 4096 for DSF BLOCK_PER_CHANNEL layout.
     */
    private fun rawDsdStreamInfo(channels: Int = 2): DsdStreamInfo = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = channels,
        sampleCountPerChannel = 1_000_000L,
        dsdRate = DsdRate.DSD64,
        durationMs = 1000L,
        blockSizePerChannel = 4096,
        dataOffset = 0L,
        dataSize = 0L,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
        compressionType = "DSD ",
    )

    /**
     * Build a [ByteArrayInputStream] that support mark()/reset() (it does by default).
     * Wrapping in [BufferedInputStream] also supports mark.
     */
    private fun markableStream(bytes: ByteArray): ByteArrayInputStream = ByteArrayInputStream(bytes)

    // ═══════════════════════════════════════════════════════════════════════════
    // (f) Fail-closed: FRM8 + DST chunk → construction refuses
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * A synthetic FRM8 DSDIFF with CMPR='DST ' inside PROP and a DST top-level chunk.
     * [DsdByteSource] declares compressionType="DSD " but the body is DST — the I17
     * guard must detect the DST top-level chunk and throw.
     */
    @Test
    fun `FRM8 body containing DST chunk throws on direct construction`() {
        val dffBytes = HereticalDstDffSyntheticBuilder.build(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            omitCmpr = false, // CMPR='DST ' present — pure discriminator-corruption case
        )
        val stream = markableStream(dffBytes)
        val info = rawDsdStreamInfo().copy(compressionType = "DSD ")

        try {
            val src = DsdByteSource(stream = stream, streamInfo = info)
            src.close()
            fail(
                "Direct DsdByteSource construction with FRM8+DST body must throw " +
                    "IllegalArgumentException (I17 guard fail-closed)"
            )
        } catch (e: IllegalArgumentException) {
            assertNotNull(e)
            // Message must name the DST chunk or the correct dispatch path.
            assertTrue(
                "I17 guard message must reference DST or chooseDsdByteSource (got '${e.message}')",
                (e.message?.contains("DST") == true) || (e.message?.contains("chooseDsdByteSource") == true),
            )
        }
    }

    /**
     * Variant: CMPR absent from PROP (omitCmpr=true) — the CMPR-absent DST shape that
     * would appear to the parser as compressionType="DSD " until reclassified. The I17
     * guard must still detect the DST top-level chunk and refuse.
     */
    @Test
    fun `FRM8 body with omitted CMPR but DST top-level chunk still refuses`() {
        val dffBytes = HereticalDstDffSyntheticBuilder.build(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            omitCmpr = true, // CMPR absent — parser default "DSD "; body is still DST
        )
        val stream = markableStream(dffBytes)
        val info = rawDsdStreamInfo().copy(compressionType = "DSD ")

        try {
            val src = DsdByteSource(stream = stream, streamInfo = info)
            src.close()
            fail(
                "FRM8+omitCmpr+DST body must throw on direct construction — I17 guard must not pass through"
            )
        } catch (e: IllegalArgumentException) {
            assertNotNull(e)
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // (f) No false-positive: non-FRM8 / raw-DSD streams must construct cleanly
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * A stream whose first 4 bytes are the DSF magic "DSD " (not FRM8) — the I17 guard
     * passes through immediately (non-FRM8 passthrough). Construction must succeed.
     */
    @Test
    fun `DSF DSD magic stream passes I17 guard without false-positive`() {
        // Minimal DSF-like stream: "DSD " followed by zeros.
        val bytes = ByteArray(128)
        bytes[0] = 'D'.code.toByte()
        bytes[1] = 'S'.code.toByte()
        bytes[2] = 'D'.code.toByte()
        bytes[3] = ' '.code.toByte()
        // Remaining bytes: all zeros — stream won't produce real audio but must construct.

        val stream = markableStream(bytes)
        val info = rawDsdStreamInfo().copy(compressionType = "DSD ")

        val src = DsdByteSource(stream = stream, streamInfo = info)
        assertNotNull("DSF stream must construct cleanly — no false-positive", src)
        src.close()
    }

    /**
     * A stream whose first 4 bytes are arbitrary non-FRM8 data — passthrough.
     * Construction must succeed (no false-positive).
     */
    @Test
    fun `arbitrary non-FRM8 stream passes I17 guard without false-positive`() {
        val bytes = ByteArray(32) { 0xFF.toByte() } // nothing FRM8-shaped
        val stream = markableStream(bytes)
        val info = rawDsdStreamInfo().copy(compressionType = "DSD ")

        val src = DsdByteSource(stream = stream, streamInfo = info)
        assertNotNull(src)
        src.close()
    }

    /**
     * Empty stream (zero bytes) — [readFully] returns 0, guard passes through.
     */
    @Test
    fun `empty stream passes I17 guard without false-positive`() {
        val stream = markableStream(ByteArray(0))
        val info = rawDsdStreamInfo().copy(compressionType = "DSD ")

        val src = DsdByteSource(stream = stream, streamInfo = info)
        assertNotNull(src)
        src.close()
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // (f) mark-unsupported stream → guard early-returns (production ContentResolver path)
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * A stream that returns markSupported()==false — the I17 guard early-returns
     * immediately. Even if the body is FRM8+DST, no throw occurs (production path:
     * ContentResolver streams are not markable; the parser reclassifies before this
     * base class is constructed).
     */
    @Test
    fun `markUnsupported stream skips I17 guard even with FRM8-DST body`() {
        val dffBytes = HereticalDstDffSyntheticBuilder.build(channelCount = 2)
        // Wrap in a custom stream that reports markSupported()==false.
        val nonMarkableStream = object : java.io.InputStream() {
            private val delegate = ByteArrayInputStream(dffBytes)
            override fun read(): Int = delegate.read()
            override fun read(b: ByteArray, off: Int, len: Int) = delegate.read(b, off, len)
            override fun markSupported(): Boolean = false
        }

        val info = rawDsdStreamInfo().copy(compressionType = "DSD ")

        // Must NOT throw — markSupported()==false → early return.
        val src = DsdByteSource(stream = nonMarkableStream, streamInfo = info)
        assertNotNull("mark-unsupported stream must construct cleanly", src)
        src.close()
    }
}
