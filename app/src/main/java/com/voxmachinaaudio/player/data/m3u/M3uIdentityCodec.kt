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

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * The lossless codec for the `#VOX-UNAVAILABLE:<identity>` value. Pure Kotlin — JVM-testable.
 *
 * **Why an identity is encoded.** [M3uParser] trims every line, so a raw identity with edge
 * whitespace, an NBSP, a control or a backslash would not survive the round trip (the parser
 * also rewrites `\` to `/` on path lines). The identity is opaque and never displayed, so the
 * file carries it percent-encoded and the parser decodes it on read.
 *
 * **What is escaped.** `%`, `\`, every [Char.isWhitespace] character (the same predicate as
 * the parser's `trim()`, NBSP included), and the framing classes of [M3uFraming] (C0 controls,
 * DEL, C1 controls, U+2028, U+2029) are written as `%XX` over their UTF-8 bytes, uppercase hex.
 * Everything else — including non-ASCII letters — passes through, so an encoded value holds no
 * whitespace and `trim()` cannot change it.
 *
 * **Scope.** Only `#VOX-UNAVAILABLE:` values pass through here. The legacy
 * `# UNAVAILABLE:` form is never encoded and never decoded.
 *
 * **Declared limit.** A lone UTF-16 surrogate has no UTF-8 form and cannot be carried by a
 * UTF-8 file at all, so an identity holding one is not carried.
 */
object M3uIdentityCodec {

    private const val HEX = "0123456789ABCDEF"

    /** Percent-encodes [identity] per the class contract. The empty identity encodes to `""`. */
    fun encode(identity: String): String {
        val out = StringBuilder(identity.length)
        var i = 0
        while (i < identity.length) {
            val cp = identity.codePointAt(i)
            val width = Character.charCount(cp)
            if (needsEscape(cp)) {
                for (b in String(Character.toChars(cp)).toByteArray(StandardCharsets.UTF_8)) {
                    val v = b.toInt() and 0xFF
                    out.append('%').append(HEX[v ushr 4]).append(HEX[v and 0x0F])
                }
            } else {
                out.appendCodePoint(cp)
            }
            i += width
        }
        return out.toString()
    }

    /**
     * Reverses [encode]. A `%` not followed by two hex digits is kept literally (a foreign or
     * hand-edited file must not crash the read); escaped bytes that do not form valid UTF-8
     * decode to U+FFFD.
     */
    fun decode(encoded: String): String {
        if (encoded.indexOf('%') < 0) return encoded
        val out = StringBuilder(encoded.length)
        val pending = ByteArrayOutputStream()
        fun flush() {
            if (pending.size() > 0) {
                out.append(String(pending.toByteArray(), StandardCharsets.UTF_8))
                pending.reset()
            }
        }
        var i = 0
        while (i < encoded.length) {
            val c = encoded[i]
            if (c == '%' && i + 2 < encoded.length && hexValue(encoded[i + 1]) >= 0 && hexValue(encoded[i + 2]) >= 0) {
                pending.write(hexValue(encoded[i + 1]) * 16 + hexValue(encoded[i + 2]))
                i += 3
            } else {
                flush()
                out.append(c)
                i++
            }
        }
        flush()
        return out.toString()
    }

    private fun needsEscape(cp: Int): Boolean {
        if (cp == '%'.code || cp == '\\'.code) return true
        if (cp > 0xFFFF) return false
        val ch = cp.toChar()
        return ch.isWhitespace() || M3uFraming.isFramingChar(ch)
    }

    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'A'..'F' -> c - 'A' + 10
        in 'a'..'f' -> c - 'a' + 10
        else -> -1
    }
}
