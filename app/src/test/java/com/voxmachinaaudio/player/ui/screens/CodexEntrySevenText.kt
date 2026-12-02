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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.doctrine.ShapedBitSources

/**
 * The shared reader of Codex Entry VII ("On DSD Transport") for the Rite of the Unfolded Descent's G3 tests
 * ([CodexDecimatorFigurePinTest], [com.voxmachinaaudio.player.doctrine.DecimatorTruthPhraseScanTest]), so the
 * figure pin and the phrase-scan cannot disagree about what Entry VII says.
 *
 * Entry VII's body is a plain concatenation of string literals in one `CodexEntry("VII. On DSD Transport", ...)`
 * call (not an `append` function, unlike `CodexBodyCreed`). The call is located by its title, its literals taken
 * (comment-only lines blanked first), the Kotlin escapes decoded, U+2212 normalised to "-".
 */
internal object CodexEntrySevenText {

    private const val TITLE = "VII. On DSD Transport"

    /** The decimator passage opens at this phrase (the "PCM decimation:" paragraph) and runs to the end of the entry. */
    const val DECIMATOR_PASSAGE_MARKER = "PCM decimation"

    private val callOpen = Regex("""CodexEntry\(\s*"VII\. On DSD Transport",""")

    /**
     * The entry body of a Codex source text: every literal after the Entry VII title, concatenated and decoded.
     * Takes the source as a parameter so a fixture can be run through the REAL extractor (the extractor-bite test).
     */
    fun extractEntry(source: String): String {
        val src = source.replace("\r\n", "\n")
        val opens = callOpen.findAll(src).toList()
        check(opens.size == 1) { "expected exactly one CodexEntry(\"$TITLE\", ...) call, found ${opens.size}" }
        val from = opens.single().range.last + 1
        val end = src.indexOf("\n        )", from)
        check(end > from) { "the end of the Entry VII call was not found" }
        val code = ShapedBitSources.code(src.substring(from, end))
        val literal = Regex(""""((?:[^"\\]|\\.)*)"""")
        return literal.findAll(code).joinToString("") { decode(it.groupValues[1]) }.replace("\u2212", "-")
    }

    /** The decimator passage of an entry body: from [DECIMATOR_PASSAGE_MARKER] to the end. */
    fun passageOf(entryText: String): String {
        val at = entryText.indexOf(DECIMATOR_PASSAGE_MARKER)
        check(at >= 0) { "the decimator passage marker '$DECIMATOR_PASSAGE_MARKER' is absent from Entry VII" }
        return entryText.substring(at)
    }

    /** The whole entry body of the real `CodexScreen.kt`. */
    val entry: String by lazy {
        val joined = extractEntry(ShapedBitSources.source("ui/screens/CodexScreen.kt"))
        check(joined.length > 1500) { "the Entry VII extraction found almost no text (${joined.length} chars)" }
        joined
    }

    /** The decimator passage: from [DECIMATOR_PASSAGE_MARKER] to the end of the entry. */
    val decimatorPassage: String by lazy { passageOf(entry) }

    /**
     * The Kotlin string-literal escapes (unicode, newline, quote, backslash, dollar, apostrophe) decoded; any other escape throws. THE one decoder of the Codex source pins
     * ([CodexCreedFigurePinTest] and the phrase scan use it too; it was written twice before the close of the Unfolded Descent).
     */
    fun decode(literal: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < literal.length) {
            val c = literal[i]
            if (c != '\\') {
                out.append(c)
                i++
                continue
            }
            when (val e = literal[i + 1]) {
                'u' -> {
                    out.append(literal.substring(i + 2, i + 6).toInt(16).toChar())
                    i += 6
                }
                'n' -> { out.append('\n'); i += 2 }
                '"', '\\', '$', '\'' -> { out.append(e); i += 2 }
                else -> throw AssertionError("an escape the reader does not decode: \\$e")
            }
        }
        return out.toString()
    }
}
