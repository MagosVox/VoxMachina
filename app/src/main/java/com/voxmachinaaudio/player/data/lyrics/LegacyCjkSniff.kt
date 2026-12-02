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

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * The bounded legacy-CJK charset sniff of the lyric sidecar — and of nothing else.
 *
 * Offered to a BOM-less `.lrc` whose bytes are not strict UTF-8, between the Unicode half of
 * the Engine's one charset chain ([com.voxmachinaaudio.player.audio.metadata.CueSheetParser.decodeUnicodeOrNull])
 * and its Windows-1252 floor. The sidecar alone is given this sniff: a Japanese, Korean or Chinese `.lrc`
 * saved in its legacy code page is common, and read as Windows-1252 it is mojibake end to end.
 * The `.cue` chain is NOT given this sniff.
 *
 * **Bounded, by construction:** four candidates in a fixed order — `Shift_JIS`, `EUC-KR`,
 * `GB18030`, `Big5` (an unsupported one is skipped). Each decodes strictly: a malformed or
 * unmappable sequence disqualifies it. Every decoded code point then falls into exactly one
 * bucket ([Verdict]):
 * - **CORE** — the only thing that counts FOR a candidate: kana U+3040–30FF, CJK Unified
 *   U+4E00–9FFF and Extension A U+3400–4DBF, hangul syllables U+AC00–D7AF, CJK compatibility
 *   ideographs U+F900–FAFF. Words of a song in one of the three scripts.
 * - **NEUTRAL** — in neither numerator nor denominator: ASCII other than letters (stamps,
 *   spaces, punctuation); CJK symbols and punctuation U+3000–303F; fullwidth forms U+FF01–FF60
 *   and U+FFE0–FFEF; Latin-1 symbols U+00A0–00BF; General Punctuation U+2000–206F; U+2100–2BFF
 *   (letterlike, arrows, mathematical and miscellaneous symbols — `♪` U+266A among them).
 *   Exists because one stray symbol must not penalise the TRUE charset: Japanese with a `♪`
 *   scored 0.955 under `Shift_JIS` against a garbage 1.0 under `GB18030`, and GBK with `…`
 *   0.947 against Big5's 1.0, before this bucket existed.
 * - **LETTER** — ASCII `A–Z` `a–z`, counted on its own for the density rule.
 * - **FOREIGN** — every other code point above U+007F: half-width katakana U+FF61–FF9F
 *   (deliberately NOT core — single bytes 0xA1–0xDF read as `Shift_JIS` are the tell of a
 *   Western or short Chinese/Korean file misread: `¡Ay! ¿Quien?`, `ÉCOLE À`, and the five
 *   Big5 bytes of `我愛你的心` all become half-width katakana), Latin letters with accents,
 *   private-use and supplementary code points.
 * - **Script purity, per candidate ([Candidate.hanIsCore]):** for `EUC-KR` ONLY, han
 *   ideographs (U+4E00–9FFF, U+F900–FAFF) are FOREIGN, not CORE. Real Korean lyrics are
 *   hangul; hanja is the tell of a misread. Exists because EUC-KR, standing before `GB18030`,
 *   decodes STRICTLY almost any simplified-Chinese text that has no 0xC9 lead (every KS X 1001
 *   cell is assigned — hangul rows 0xB0–0xC8, hanja rows 0xCA–0xFD, trails 0xA1–0xFE) and,
 *   with hanja as CORE, qualified at share 1.0 as `루黛裂빈悧삔唐꽈븀` for `风雨之后总会有彩虹`
 *   (46 % of uniform 30-hanzi texts, 74 % at 8). With hanja FOREIGN that decode is
 *   5 hangul against 4 hanja, share 0.556, refused. **Residual, measured** (the production
 *   class on the JVM over natural corpora of 346 hanzi each, plus
 *   synthetic draws): a GBK file whose hanzi ALL carry leads 0xB0–0xC8 decodes as pure hangul
 *   (the KS X 1001 hangul rows are fully assigned) and qualifies; per hanzi, P(lead ≤ 0xC8) =
 *   0.555 on modern text, so the wrong pick on natural simplified text is 8.2 % at 4 hanzi,
 *   3.5 % at 5, 0.9 % at 6 and 0 of 339 windows at 8. The sniff runs on the whole file, so the
 *   exposed cohort is a sidecar of ≤ ~8 hanzi; the placeholders `纯音乐，请欣赏` / `暂无歌词` /
 *   `没有歌词` read right. No bounded discriminator exists: real Korean also decodes han-only at
 *   1.0 under `GB18030`, and a floor of 8 would cost correct 4–7-character reads.
 *
 * A candidate QUALIFIES only when (1) CORE ≥ 4, (2) share = CORE / (CORE + FOREIGN) ≥ 0.9, and
 * (3) density: CORE ≥ LETTER — CJK is at least half of the letter-like content. Density exists
 * because a Western file whose every non-ASCII byte precedes an ASCII letter decodes STRICTLY
 * as `Shift_JIS` (`[0x81–0xFC][letter]` pairs are valid kanji) at share 1.0: an English lyric
 * with four curly apostrophes (`I’m … it’s … Don’t … we’re`, 0x92 in Windows-1252) became four
 * kanji against forty letters; a Japanese song with a romaji chorus whose CJK still outnumbers
 * the letters passes.
 *
 * **The pick is the FIRST qualifier in candidate order** — not the best share. A later
 * candidate reading the same bytes as garbage CJK routinely scores a perfect 1.0 (`GB18030`
 * decodes nearly any two-byte stream as hanzi), so "best share" let a Korean or Japanese file
 * with one stray `α` or `㈱` (FOREIGN under its own charset: 0.95) lose to `GB18030` at 1.0.
 * No qualifier → `null` and the caller takes Windows-1252 — today's behaviour.
 *
 * **Byte-range refusal, before any decode:** when NO non-ASCII input byte lies in 0x80–0xBF
 * the sniff answers `null` at once. Cyrillic (cp1251), Greek (cp1253), Hebrew (cp1255) and
 * Western accented letters all live in 0xC0–0xFF, and an even run of them decodes under
 * `GB18030` or `Big5` as a few perfectly valid hanzi (`Мы вместе` → four hanzi at 1.0;
 * `ÀÉ ÀÉ ÀÉ ÀÉ` → `郎 郎 郎 郎`). A CJK text carries a byte in 0x80–0xBF — a trail in 0xA1–0xBF,
 * or a `Shift_JIS` lead in 0x81–0x9F — almost always from 6 characters up (measured):
 * per hanzi P(no byte in 0x80–0xBF) = 0.468, so the files with none are 3.2 % at
 * 4 GBK hanzi, 0.3 % at 6, 0 of 339 at 8; Big5 1.4e-5 at 4; EUC-KR 0.8 % at 4 syllables, 0 at
 * 8; any kana (0x82/0x83 lead) or full-width mark (`，` A3AC, `。` A1A3) saves a file. The
 * dropped cohort is ≤ 6 hanzi: its sub-4 part the floor of 4 already sends to Windows-1252, and
 * the 4–6-hanzi remainder (3.2 % to 0.3 % of such files) is the gate's own cost.
 * The gate does NOT catch non-Latin legacy text that carries any byte in 0x80–0xBF: legacy Thai
 * cp874 single lines read as hanzi 6 of 12 (`ฉันจะรอเธอตลอดไป` → `┭龚忻袜竿蹬痛浠`), 0 of 10 at
 * three lines; cp1251/cp1253 random short words 2–7 % at 1–2 words, 0 of 41 natural lines.
 * None is a regression: every such file is mojibake today.
 *
 * **Why `GB18030` stands before `Big5`:**
 * every GB2312 hanzi pair (lead 0xB0–0xF7, trail 0xA1–0xFE) is also a syntactically valid Big5
 * pair, so a simplified-Chinese file MAY score 1.0 under BOTH (unassigned Big5 cells reject
 * some texts) and then only the order decides — the tie must fall to `GB18030`. The reverse
 * does not hold at length (measured): tiny Big5 files fall to `GB18030`
 * at share 1.0 (`暫無歌詞` = `BC C8 B5 4C BA 71 B5 FC` → `既礚簈迭`), and on natural traditional
 * text the wrong pick is 4.1 % at 4 hanzi, 3.5 % at 5, 1.8 % at 6, 0.3 % at 8–10 and 0 at ≥ 12.
 * The order stands: every GB2312 pair MAY be a valid Big5 pair, the reverse does not hold at length.
 *
 * **Accepted, not cured — EUC-JP:** not a candidate. Its kana pairs (rows 0xA4/0xA5) decode as
 * the RIGHT kana under `GB18030` by accident — GB2312 rows 4 and 5 copy JIS X 0208's — while
 * its kanji become `GB18030` hanzi, so the whole file qualifies at share 1.0 and `GB18030` wins
 * (`鍛冶場の火は灯り` → `妹剃眷の残は鹏り`). No bounded discriminator between EUC-JP kanji and GBK
 * hanzi exists in this shape; `LegacyCjkSniffTest` pins the misread so a change is seen.
 *
 * **Runtime note (JVM versus Android ICU):** the JVM's `Shift_JIS` is JIS X 0208 only, so
 * `①㈱～㎏` (NEC/IBM extensions) are unmappable and the decode throws; Android's ICU decoder is a
 * CP932 superset and likely maps them — `①` and `㈱` fall into NEUTRAL (U+2100–2BFF), `～` into
 * FOREIGN. ICU also maps the 0xF0–0xFC leads to private-use code points (FOREIGN here) where
 * the JVM throws, and the JVM's `Big5` lacks HKSCS. The direction of every rule is conservative
 * under both: a candidate that does not qualify falls through to Windows-1252. Pure: no I/O.
 */
internal object LegacyCjkSniff {

    private const val MIN_CORE = 4
    private const val MIN_SHARE = 0.9

    /** One candidate charset and its bucket policy: whether han ideographs count as CORE for it. */
    internal class Candidate(val charset: Charset, val hanIsCore: Boolean) {
        val name: String get() = charset.name()
    }

    /** The candidates in precedence order, those the runtime supports. */
    internal val candidates: List<Candidate> =
        listOf("Shift_JIS" to true, "EUC-KR" to false, "GB18030" to true, "Big5" to true)
            .filter { (name, _) -> Charset.isSupported(name) }
            .map { (name, hanIsCore) -> Candidate(Charset.forName(name), hanIsCore) }

    /** [bytes] under the first qualifying candidate, or `null` when none qualifies. */
    fun decodeOrNull(bytes: ByteArray): String? {
        if (refusedByByteRange(bytes)) return null
        for (candidate in candidates) {
            val text = decodeStrictOrNull(bytes, candidate.charset) ?: continue
            if (verdict(text, candidate.hanIsCore).qualifies) return text
        }
        return null
    }

    /** True when no non-ASCII byte of [bytes] lies in 0x80–0xBF — the Western / Cyrillic / Greek / Hebrew shape. */
    internal fun refusedByByteRange(bytes: ByteArray): Boolean =
        bytes.none { (it.toInt() and 0xFF) in 0x80..0xBF }

    /** [bytes] under [charset] with every malformed or unmappable sequence reported; `null` when disqualified. */
    internal fun decodeStrictOrNull(bytes: ByteArray, charset: Charset): String? = try {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

    /**
     * The bucket counts of one strict decode and the first rule, if any, that refuses it:
     * `core<4`, `share<0.9`, `density` — or `null` when the candidate qualifies.
     */
    internal data class Verdict(val core: Int, val foreign: Int, val letters: Int) {
        val share: Double = if (core + foreign == 0) 0.0 else core.toDouble() / (core + foreign)
        val refusedBy: String? = when {
            core < MIN_CORE -> "core<$MIN_CORE"
            share < MIN_SHARE -> "share<$MIN_SHARE"
            core < letters -> "density"
            else -> null
        }
        val qualifies: Boolean get() = refusedBy == null

        override fun toString(): String =
            (refusedBy?.let { "refused:$it" } ?: "qualifies") +
                "(core=$core,foreign=$foreign,letters=$letters,share=${"%.3f".format(share)})"
    }

    /** The [Verdict] of [text]; with [hanIsCore] false, han ideographs are FOREIGN (the `EUC-KR` policy). */
    internal fun verdict(text: String, hanIsCore: Boolean = true): Verdict {
        var core = 0
        var foreign = 0
        var letters = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            when {
                cp <= 0x7F -> if ((cp in 'A'.code..'Z'.code) || (cp in 'a'.code..'z'.code)) letters++
                isCore(cp) -> if (!hanIsCore && isHan(cp)) foreign++ else core++
                isNeutral(cp) -> Unit
                else -> foreign++
            }
        }
        return Verdict(core, foreign, letters)
    }

    private fun isCore(cp: Int): Boolean =
        cp in 0x3040..0x30FF || // hiragana, katakana
            cp in 0x3400..0x4DBF || // CJK unified ideographs extension A
            cp in 0x4E00..0x9FFF || // CJK unified ideographs
            cp in 0xAC00..0xD7AF || // hangul syllables
            cp in 0xF900..0xFAFF // CJK compatibility ideographs

    /** Han ideographs — FOREIGN for a candidate whose script is not han ([Candidate.hanIsCore] false). */
    private fun isHan(cp: Int): Boolean =
        cp in 0x4E00..0x9FFF || cp in 0xF900..0xFAFF

    private fun isNeutral(cp: Int): Boolean =
        cp in 0x3000..0x303F || // CJK symbols and punctuation
            cp in 0xFF01..0xFF60 || // fullwidth forms
            cp in 0xFFE0..0xFFEF || // fullwidth signs
            cp in 0x00A0..0x00BF || // Latin-1 symbols
            cp in 0x2000..0x206F || // general punctuation
            cp in 0x2100..0x2BFF // letterlike, arrows, mathematical and miscellaneous symbols
}
