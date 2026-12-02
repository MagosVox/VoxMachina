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

package com.voxmachinaaudio.player.audio.mp3

import com.voxmachinaaudio.player.data.ApeV2FrameDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Rite of the Coherent Tier — I-CT-3 regression guard.
 *
 * Behavioral proof that [ApeV2FrameDecoder.decodeWalker] is immune to inherited
 * OS-level file-descriptor cursor state. This mirrors the Part D cross-borrow
 * context in [Mp3Extractor.extract]: `peekApeV2ForBpmAndKey` is invoked as a
 * SECOND borrow-block on the same PFD already consumed by `readHeadAndTail`,
 * inheriting the kernel position left by the first block.
 *
 * The invariant holds because all five read sites inside
 * [ApeV2FrameDecoder.decodeWalker] route through `readChannelAt` which uses
 * the two-argument positional form `channel.read(buf, offset + totalRead)` —
 * no sequential (position-mutating) read is issued anywhere in the decoder.
 *
 * Test shape:
 *  - Phase 1: channel at offset 0 → decode → capture result.
 *  - Phase 2: same channel repositioned to offset 10_010 → decode → capture result.
 *  - Assert byte-identical tag fields between Phase 1 and Phase 2.
 *
 * Fixture-builder helpers are transcribed verbatim from [ApeV2FrameDecoderWalkerTest].
 */
class Mp3ExtractorCursorImmunityTest {

    // ─────────────────────────────────────────────────────────────────────────
    // Fixture builders — transcribed from ApeV2FrameDecoderWalkerTest
    // ─────────────────────────────────────────────────────────────────────────

    private fun u32Le(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun textItem(key: String, value: String): ByteArray {
        val v = value.toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().apply {
            write(u32Le(v.size))
            write(u32Le(0))                                // text type
            write(key.toByteArray(Charsets.US_ASCII))
            write(0)
            write(v)
        }.toByteArray()
    }

    /** Build a complete APEv2 footer block (items + footer). */
    private fun apeFooter(items: List<ByteArray>): ByteArray {
        val itemsBytes = ByteArrayOutputStream().apply { items.forEach { write(it) } }.toByteArray()
        val tagSize = itemsBytes.size + 32
        return ByteArrayOutputStream().apply {
            write(itemsBytes)
            write("APETAGEX".toByteArray(Charsets.US_ASCII))
            write(u32Le(2000))
            write(u32Le(tagSize))
            write(u32Le(items.size))
            write(u32Le(0))
            write(ByteArray(8))
        }.toByteArray()
    }

    /** Build a file payload = audio data padding + APEv2 footer. */
    private fun fileBytes(audioPaddingSize: Int, ape: ByteArray): ByteArray =
        ByteArray(audioPaddingSize) { 0x55 } + ape

    // ─────────────────────────────────────────────────────────────────────────
    // Test
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * I-CT-3: walker output is byte-identical regardless of the channel's inherited
     * cursor position. Pre-positions the channel to offset 10_010 for Phase 2 to
     * simulate the cursor state left by `readHeadAndTail` in the Part D cross-borrow
     * context (a realistic post-ID3v2-header cursor position).
     */
    @Test
    fun walker_output_identical_under_pre_positioned_channel_per_I_CT_3() {
        val ape = apeFooter(
            listOf(
                textItem("Title", "CursorImmunity"),
                textItem("Artist", "Walker"),
                textItem("Album", "Positional"),
                textItem("Year", "2026"),
                textItem("Genre", "Electronic"),
                textItem("Album Artist", "WalkerArtist"),
            ),
        )
        // audioPaddingSize = 15_000 ensures the file is longer than 10_010 bytes
        // so Phase 2's pre-positioned offset (10_010) falls within the audio padding
        // and does not overlap the APEv2 footer region.
        val fileData = fileBytes(audioPaddingSize = 15_000, ape = ape)

        val temp = java.io.File.createTempFile("cursor-immunity-test", ".bin").apply { deleteOnExit() }
        try {
            temp.writeBytes(fileData)

            RandomAccessFile(temp, "r").use { raf ->
                val fileSize = raf.length()

                // Phase 1: channel at position 0 (natural start state).
                raf.channel.position(0L)
                val phase1 = ApeV2FrameDecoder.decodeWalker(raf.channel, fileSize)

                // Phase 2: channel pre-positioned to offset 10_010 — simulates an inherited
                // cursor from a preceding borrow-block (e.g. readHeadAndTail's ID3v2 read).
                raf.channel.position(10_010L)
                val phase2 = ApeV2FrameDecoder.decodeWalker(raf.channel, fileSize)

                assertNotNull("Phase 1 must decode successfully", phase1)
                assertNotNull(
                    "Phase 2 must decode successfully — decodeWalker is immune to pre-positioned cursor",
                    phase2,
                )

                assertEquals(
                    "I-CT-3: title must be byte-identical across phase1 and phase2",
                    phase1!!.title, phase2!!.title,
                )
                assertEquals(
                    "I-CT-3: artist must be byte-identical across phase1 and phase2",
                    phase1.artist, phase2.artist,
                )
                assertEquals(
                    "I-CT-3: album must be byte-identical across phase1 and phase2",
                    phase1.album, phase2.album,
                )
                assertEquals(
                    "I-CT-3: year must be byte-identical across phase1 and phase2",
                    phase1.year, phase2.year,
                )
                assertEquals(
                    "I-CT-3: genre must be byte-identical across phase1 and phase2",
                    phase1.genre, phase2.genre,
                )
                assertEquals(
                    "I-CT-3: albumArtist must be byte-identical across phase1 and phase2",
                    phase1.albumArtist, phase2.albumArtist,
                )
            }
        } finally {
            temp.delete()
        }
    }
}
