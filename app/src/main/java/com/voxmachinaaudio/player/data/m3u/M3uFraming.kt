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

/**
 * Framing — the one declared transformation a written display field undergoes. Pure Kotlin.
 *
 * In every written **display** field (title, artist, playlist name, display text) each
 * character of these classes is replaced by a single space:
 *  - C0 controls (U+0000–U+001F);
 *  - DEL (U+007F);
 *  - C1 controls (U+0080–U+009F);
 *  - U+2028 and U+2029.
 *
 * This is **framing, not folding**: it exists so a title can never end a line or open a
 * directive in the file, and it touches nothing else — case, accents and whitespace outside
 * these classes are left exactly as stored
 * ([com.voxmachinaaudio.player.common.foldForIdentity]'s contract, `IdentityFold.kt`).
 * Nothing is trimmed here; the parser's own `trim()` is the parser's concern.
 */
object M3uFraming {

    /** True for a character of the framing classes. */
    fun isFramingChar(ch: Char): Boolean =
        ch.code <= 0x1F || ch.code in 0x7F..0x9F || ch == '\u2028' || ch == '\u2029'

    /** True when [text] holds at least one framing-class character. */
    fun containsFramingChar(text: String): Boolean = text.any(::isFramingChar)

    /** [text] with every framing-class character replaced by a space. */
    fun frame(text: String): String =
        if (!containsFramingChar(text)) text else String(CharArray(text.length) { i ->
            val ch = text[i]
            if (isFramingChar(ch)) ' ' else ch
        })
}
