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

import com.voxmachinaaudio.player.common.asValidYear
import com.voxmachinaaudio.player.common.normalizeTagText
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-Kotlin decoder for a RIFF `LIST INFO` chunk body.
 *
 * Input is the **body** of a `LIST` chunk whose first 4 bytes spell `"INFO"` —
 * the caller (typically [com.voxmachinaaudio.player.audio.wav.RiffChunkWalker])
 * has already stripped the outer chunk header and verified the list type.
 *
 * Walks `[4CC id][u32 LE size][null-terminated text]` sub-chunks, observing
 * even-byte padding on the inner walk (each sub-chunk body is followed by a
 * 0x00 pad byte when `size` is odd).
 *
 * Never throws — outer try/catch wrapper returns null on any structural defect.
 */
object RiffInfoDecoder {

    private val FOUR_DIGIT_YEAR = Regex("""\d{4}""")

    fun decode(infoBody: ByteArray): RiffInfoTags? = try {
        decodeInternal(infoBody)
    } catch (_: Throwable) {
        null
    }

    private fun decodeInternal(body: ByteArray): RiffInfoTags? {
        if (body.isEmpty()) return null

        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var year: Int? = null
        var genre: String? = null
        var trackNumber: Int? = null

        val buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        while (buf.remaining() >= 8) {
            val id = ByteArray(4).also { buf.get(it) }
            val size = buf.int
            if (size < 0 || size > buf.remaining()) return null
            val sub = ByteArray(size).also { buf.get(it) }
            // RIFF chunks are padded to an even length.
            if ((size and 1) == 1 && buf.remaining() >= 1) buf.position(buf.position() + 1)

            val key = String(id, Charsets.US_ASCII)
            val text = decodeNullTerminated(sub)

            // Identity-text sub-chunks route through
            // normalizeTagText (splitFirstNonBlank + control-byte strip). ICRD (year) is a
            // numeric field, already range-guarded via asValidYear below — not text-normalized.
            when (key) {
                "INAM" -> title = normalizeTagText(text)
                "IART" -> artist = normalizeTagText(text)
                "IPRD" -> album = normalizeTagText(text)
                "ICRD" -> year = parseYear(text)
                "IGNR" -> genre = normalizeTagText(text)
                "ITRK" -> trackNumber = parseTrackNumber(text)
                else -> Unit  // ignored sub-chunk
            }
        }

        return RiffInfoTags(
            title = title?.takeIf { it.isNotEmpty() },
            artist = artist?.takeIf { it.isNotEmpty() },
            album = album?.takeIf { it.isNotEmpty() },
            year = year,
            genre = genre?.takeIf { it.isNotEmpty() },
            trackNumber = trackNumber,
        )
    }

    /** Decode ISO-8859-1 text stopping at the first 0x00 or at end-of-buffer. */
    private fun decodeNullTerminated(bytes: ByteArray): String {
        var end = bytes.size
        for (i in bytes.indices) {
            if (bytes[i] == 0.toByte()) { end = i; break }
        }
        return String(bytes, 0, end, Charsets.ISO_8859_1)
    }

    /**
     * Scan for the first 4-digit run in [text] and return as Int; null if none.
     *
     * Range-guarded via [asValidYear]: an implausible run (e.g. `"0042"` → 42)
     * yields null rather than being admitted.
     */
    private fun parseYear(text: String): Int? {
        val match = FOUR_DIGIT_YEAR.find(text) ?: return null
        return match.value.toIntOrNull().asValidYear()
    }

    /** Parse `"5"` or `"5/12"` to 5; non-numeric prefix → null. */
    private fun parseTrackNumber(text: String): Int? {
        val head = text.substringBefore('/').trim()
        return head.toIntOrNull()
    }
}
