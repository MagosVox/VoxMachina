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

package com.voxmachinaaudio.player.data.lyrics

import java.io.ByteArrayOutputStream

/**
 * Byte builders for ID3v2 tags carrying lyric frames — shared by the G2 decoder, reach and
 * output-identity tests (Rite of the Inscribed Verse). Every fixture is synthesised; no
 * binary file is committed.
 */
internal object Id3TestTags {

    const val ISO_8859_1 = 0
    const val UTF16_BOM = 1
    const val UTF16_BE = 2
    const val UTF8 = 3

    fun synchsafe4(n: Int): ByteArray = byteArrayOf(
        ((n shr 21) and 0x7F).toByte(), ((n shr 14) and 0x7F).toByte(),
        ((n shr 7) and 0x7F).toByte(), (n and 0x7F).toByte(),
    )

    fun be4(n: Int): ByteArray = byteArrayOf(
        ((n shr 24) and 0xFF).toByte(), ((n shr 16) and 0xFF).toByte(),
        ((n shr 8) and 0xFF).toByte(), (n and 0xFF).toByte(),
    )

    private fun be3(n: Int): ByteArray =
        byteArrayOf(((n shr 16) and 0xFF).toByte(), ((n shr 8) and 0xFF).toByte(), (n and 0xFF).toByte())

    fun cat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    /**
     * One ID3v2.3 frame: id(4) + big-endian size + 2 flag bytes + body. [formatFlags] is the
     * second flag byte (`ijk00000`: `0x80` compression, `0x40` encryption, `0x20` grouping).
     */
    fun frame23(id: String, body: ByteArray, formatFlags: Int = 0): ByteArray =
        cat(id.toByteArray(Charsets.ISO_8859_1), be4(body.size), byteArrayOf(0, formatFlags.toByte()), body)

    /** [data] as a zlib stream (the compression ID3v2.3 §3.3.1 and ID3v2.4 §4.1.2 name). */
    fun zlib(data: ByteArray): ByteArray {
        val deflater = java.util.zip.Deflater()
        deflater.setInput(data)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!deflater.finished()) out.write(buf, 0, deflater.deflate(buf))
        deflater.end()
        return out.toByteArray()
    }

    /**
     * One ID3v2.4 frame: id(4) + synchsafe size + 2 flag bytes + body. [formatFlags] is the
     * second flag byte (`0h00kmnp`: `0x40` grouping, `0x08` compression, `0x04` encryption,
     * `0x02` unsynchronisation, `0x01` data length indicator).
     */
    fun frame24(id: String, body: ByteArray, formatFlags: Int = 0): ByteArray =
        cat(id.toByteArray(Charsets.ISO_8859_1), synchsafe4(body.size), byteArrayOf(0, formatFlags.toByte()), body)

    /** One ID3v2.2 frame: id(3) + 3-byte size + body (no flags). */
    fun frame22(id: String, body: ByteArray): ByteArray =
        cat(id.toByteArray(Charsets.ISO_8859_1), be3(body.size), body)

    /** A complete tag: "ID3" + version + flags + synchsafe size + [frames]. */
    fun tag(majorVersion: Int, frames: ByteArray, flags: Int = 0): ByteArray =
        cat(
            "ID3".toByteArray(Charsets.ISO_8859_1), byteArrayOf(majorVersion.toByte(), 0, flags.toByte()),
            synchsafe4(frames.size), frames,
        )

    /** Latin-1 text-frame body (`TIT2` and kin). */
    fun textBody(s: String): ByteArray = byteArrayOf(0) + s.toByteArray(Charsets.ISO_8859_1)

    /** [s] in [encoding]; UTF-16 with a BOM only for [UTF16_BOM] (little-endian) and when [bom]. */
    fun encode(encoding: Int, s: String, bom: Boolean = true): ByteArray = when (encoding) {
        ISO_8859_1 -> s.toByteArray(Charsets.ISO_8859_1)
        UTF16_BOM -> (if (bom) byteArrayOf(0xFF.toByte(), 0xFE.toByte()) else byteArrayOf()) +
            s.toByteArray(Charsets.UTF_16LE)
        UTF16_BE -> s.toByteArray(Charsets.UTF_16BE)
        UTF8 -> s.toByteArray(Charsets.UTF_8)
        else -> error("encoding $encoding")
    }

    fun terminator(encoding: Int): ByteArray =
        if (encoding == UTF16_BOM || encoding == UTF16_BE) byteArrayOf(0, 0) else byteArrayOf(0)

    /** `USLT` / `ULT` body: encoding + language + content descriptor + terminator + text. */
    fun usltBody(encoding: Int, text: String, descriptor: String = "", bomOnText: Boolean = true): ByteArray =
        cat(
            byteArrayOf(encoding.toByte()), "eng".toByteArray(Charsets.ISO_8859_1),
            encode(encoding, descriptor), terminator(encoding),
            encode(encoding, text, bomOnText),
        )

    /**
     * `SYLT` / `SLT` body: encoding + language + timestamp format + content type + descriptor
     * + terminator, then per unit `(text, terminator, 4-byte big-endian time)`.
     * [bomPerUnit] controls whether each UTF-16 unit repeats the BOM.
     */
    fun syltBody(
        encoding: Int,
        timestampFormat: Int,
        contentType: Int,
        units: List<Pair<String, Long>>,
        bomPerUnit: Boolean = true,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(encoding.toByte()))
        out.write("eng".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(timestampFormat.toByte(), contentType.toByte()))
        out.write(encode(encoding, "")); out.write(terminator(encoding))
        units.forEachIndexed { i, (text, timeMs) ->
            out.write(encode(encoding, text, bom = bomPerUnit || i == 0))
            out.write(terminator(encoding))
            out.write(be4(timeMs.toInt()))
        }
        return out.toByteArray()
    }
}
