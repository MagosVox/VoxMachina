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

package com.voxmachinaaudio.player.data.m3u

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Pure Kotlin bytes-to-text decoder for a playlist file. No Android dependencies —
 * JVM-testable.
 *
 * Order of decision:
 *  1. A UTF-16 BOM (`FF FE` little-endian, `FE FF` big-endian) means UTF-16; the BOM is
 *     consumed.
 *  2. A UTF-8 BOM (`EF BB BF`) is stripped and the rest is UTF-8.
 *  3. Otherwise a **strict** UTF-8 decode ([CodingErrorAction.REPORT]); on any malformed
 *     input the whole file is read as Windows-1252 instead.
 *
 * The encoding actually used is reported so the import summary can say so whenever it is not
 * UTF-8 — a legacy file read as Windows-1252 is a guess the listener should be told about.
 */
object M3uTextDecoder {

    /** The encoding a file was read as. */
    enum class Encoding { UTF_8, UTF_16LE, UTF_16BE, WINDOWS_1252 }

    /** The decoded [text] and the [encoding] it was read as. */
    data class Decoded(val text: String, val encoding: Encoding)

    private val WINDOWS_1252: Charset = Charset.forName("windows-1252")

    fun decode(bytes: ByteArray): Decoded {
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) {
                return Decoded(String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE), Encoding.UTF_16LE)
            }
            if (b0 == 0xFE && b1 == 0xFF) {
                return Decoded(String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE), Encoding.UTF_16BE)
            }
        }
        val hasUtf8Bom = bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        val offset = if (hasUtf8Bom) 3 else 0
        return try {
            val text = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset))
                .toString()
            Decoded(text, Encoding.UTF_8)
        } catch (_: CharacterCodingException) {
            // The body is not UTF-8, so the whole file is legacy text. Any UTF-8 BOM is still
            // framing, not content: skip it rather than let "ï»¿" prefix the first line.
            Decoded(String(bytes, offset, bytes.size - offset, WINDOWS_1252), Encoding.WINDOWS_1252)
        }
    }
}
