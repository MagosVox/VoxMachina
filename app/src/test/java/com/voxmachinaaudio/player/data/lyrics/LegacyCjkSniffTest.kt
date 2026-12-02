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

import com.voxmachinaaudio.player.audio.metadata.CueSheetParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

/**
 * [LegacyCjkSniff] — the sidecar's bounded legacy-CJK sniff (PL-17 amended by the Regent
 * 2026-10-20 at the device leg, D15; scoring amended on the fresh Logis reads, 2026-10-21). Pure
 * JVM. Every legacy-code-page sample is built in the test from its source string, so the
 * expected text IS the source and no fixture file is needed; the one committed fixture used is
 * the Windows-1252 French `.lrc`. Each row prints the per-candidate verdict table (`thrown` =
 * strict decode disqualified it; otherwise `refused:<rule>` or `qualifies`, with the bucket
 * counts and the share) and whether the byte-range gate refused the bytes before any decode.
 *
 * **Not covered beyond the rows here:** EUC-JP is accepted-not-cured (one documenting row pins
 * the `GB18030` misread); the tables are the JVM's (`Shift_JIS` = JIS X 0208 only, `Big5`
 * without HKSCS) and Android's ICU decoders may map more; a Cyrillic, Greek or Hebrew file
 * whose every non-ASCII byte is ≥ 0xC0 is refused by the byte-range gate, but one that carries
 * a byte in 0x80–0xBF (cp1251 `Ђ`–`ї` live there) is NOT — the even-run tail is pinned only for
 * the three samples below.
 */
class LegacyCjkSniffTest {

    private fun bytesOf(text: String, charset: String): ByteArray {
        val cs = Charset.forName(charset)
        assertTrue("$charset must encode every character of the sample, or the sample is not what it claims", cs.newEncoder().canEncode(text))
        return text.toByteArray(cs)
    }

    /** Each candidate's verdict on [bytes] under its own bucket policy: `null` when its strict decode threw. */
    private fun verdicts(label: String, bytes: ByteArray): Map<String, LegacyCjkSniff.Verdict?> {
        val table = LegacyCjkSniff.candidates.associate { c ->
            c.name to LegacyCjkSniff.decodeStrictOrNull(bytes, c.charset)?.let { LegacyCjkSniff.verdict(it, c.hanIsCore) }
        }
        println(
            "LegacyCjkSniff verdicts [$label]: byteRangeRefused=${LegacyCjkSniff.refusedByByteRange(bytes)} " +
                table.entries.joinToString { "${it.key}=${it.value ?: "thrown"}" },
        )
        return table
    }

    /** The candidate whose strict decode of [bytes] is [text] — the one that won. */
    private fun winner(bytes: ByteArray, text: String): String {
        val name = LegacyCjkSniff.candidates.first { LegacyCjkSniff.decodeStrictOrNull(bytes, it.charset) == text }.name
        println("LegacyCjkSniff winner: $name")
        return name
    }

    private fun decodeUnder(bytes: ByteArray, charset: String): String =
        LegacyCjkSniff.decodeStrictOrNull(bytes, Charset.forName(charset)) ?: error("$charset threw")

    private fun assertNoneQualifies(table: Map<String, LegacyCjkSniff.Verdict?>) {
        for ((name, verdict) in table) assertTrue("$name: $verdict", verdict == null || !verdict.qualifies)
    }

    private fun assertRefusedBy(rule: String, name: String, table: Map<String, LegacyCjkSniff.Verdict?>) {
        val verdict = table[name]
        assertTrue("$name must decode cleanly here (it is the rule, not a throw, that refuses it)", verdict != null)
        assertEquals("$name refused by", rule, verdict!!.refusedBy)
    }

    private fun containsHan(text: String): Boolean = text.codePoints().anyMatch { it in 0x4E00..0x9FFF || it in 0xF900..0xFAFF }

    // ---------------------------------------------------------------- the three scripts

    /**
     * TA1 (what tested): the Shift-JIS bytes of a Japanese synced `.lrc` (two stamped lines,
     * kana, kanji and an ideographic comma; asserted not valid UTF-8) decode through
     * `decodeOrNull` to exactly the source string; the winner is `Shift_JIS`.
     *
     * TA2 (user-observable): a Japanese `.lrc` saved by a Windows editor in its legacy code
     * page shows its own words beside the track, not mojibake.
     *
     * TA3 (semantics): preserves PL-17 as amended (D15): the sniff is bounded to four named
     * candidates in a fixed order, strict decoding, CORE ≥ 4, share ≥ 0.9, CORE ≥ letters,
     * first qualifier wins.
     */
    @Test
    fun shift_jis_japanese_decodes_to_its_source() {
        val source = "[00:02.00]鍛冶場の火は灯り、線は温かい\n[00:05.50]歯車は闇に回る\n"
        val bytes = bytesOf(source, "Shift_JIS")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        verdicts("Shift_JIS Japanese", bytes)
        assertEquals(source, LegacyCjkSniff.decodeOrNull(bytes))
        assertEquals("Shift_JIS", winner(bytes, source))
    }

    /**
     * TA1 (what tested): the GBK bytes of a simplified-Chinese synced `.lrc` (asserted not valid
     * UTF-8) decode through `decodeOrNull` to exactly the source string and the winner is
     * `GB18030`. The printed table is asserted to show `Big5` ALSO qualifying at share 1.0 —
     * every GB2312 hanzi pair is a syntactically valid Big5 pair and this sample's all land on
     * assigned cells — so on this sample only the candidate order decides, and the order is
     * asserted (`GB18030` before `Big5`). `EUC-KR` throws on this sample (it holds a 0xC9 lead —
     * the EUC-KR collision on samples WITHOUT one is `gbk_without_a_0xc9_lead_is_not_stolen_by_euc_kr`).
     * In the same row the other three samples are re-checked: Japanese Shift-JIS bytes still
     * pick `Shift_JIS`, EUC-KR hangul still picks `EUC-KR`, and the Big5 sample still picks
     * `Big5` with `GB18030` refused on it by the share rule (not by order).
     *
     * TA2 (user-observable): a simplified-Chinese `.lrc` in GBK shows its own words, timed —
     * not the traditional-looking garbage the Big5 reading of the same bytes would be; the
     * Japanese, Korean and traditional-Chinese files still show their own words.
     *
     * TA3 (semantics): preserves PL-17 as amended (D15) with the order amended by the Archmagos
     * at the seal fixup (2026-10-21): `Shift_JIS`, `EUC-KR`, `GB18030`, `Big5`; first qualifier
     * wins. NOT covered: a Big5 text that happens to reach share ≥ 0.9 under `GB18030` would
     * be taken by `GB18030` on the order — the Big5 sample here scored 0.667 under `GB18030`,
     * the observed margin, and no wider survey of Big5 texts was made.
     */
    @Test
    fun gbk_simplified_chinese_decodes_to_its_source_gb18030_before_big5() {
        val source = "[00:01.00]机器的歌声在夜里回响\n[00:03.00]锻造厂的火光温暖\n"
        val bytes = bytesOf(source, "GBK")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        assertTrue("this witness holds a 0xC9 lead", bytes.any { (it.toInt() and 0xFF) == 0xC9 })
        val table = verdicts("GBK Chinese", bytes)
        assertTrue(table["GB18030"]!!.qualifies && table["GB18030"]!!.share == 1.0)
        assertTrue("Big5 also qualifies on this sample at 1.0 — only the order decides", table["Big5"]!!.qualifies && table["Big5"]!!.share == 1.0)
        assertNull("EUC-KR throws on this sample", table["EUC-KR"])
        assertTrue(
            "GB18030 must precede Big5",
            LegacyCjkSniff.candidates.map { it.name }.let { it.indexOf("GB18030") < it.indexOf("Big5") },
        )
        assertEquals(source, LegacyCjkSniff.decodeOrNull(bytes))
        assertEquals("GB18030", winner(bytes, source))

        // The other three samples under the amended order.
        val japanese = "[00:02.00]鍛冶場の火は灯り、線は温かい\n[00:05.50]歯車は闇に回る\n"
        val sjis = bytesOf(japanese, "Shift_JIS")
        verdicts("re-check Shift_JIS Japanese", sjis)
        assertEquals(japanese, LegacyCjkSniff.decodeOrNull(sjis))
        assertEquals("Shift_JIS", winner(sjis, japanese))

        val korean = "[00:01.00]기계의 노래가 밤에 울린다\n[00:04.00]대장간의 불은 따뜻하다\n"
        val eucKr = bytesOf(korean, "EUC-KR")
        verdicts("re-check EUC-KR hangul", eucKr)
        assertEquals(korean, LegacyCjkSniff.decodeOrNull(eucKr))
        assertEquals("EUC-KR", winner(eucKr, korean))

        val traditional = "[00:01.00]機械的歌聲在夜裡迴響\n[00:03.00]鍛造廠的火光溫暖\n"
        val big5 = bytesOf(traditional, "Big5")
        val big5Table = verdicts("re-check Big5 traditional Chinese", big5)
        assertRefusedBy("share<0.9", "GB18030", big5Table)
        assertEquals(traditional, LegacyCjkSniff.decodeOrNull(big5))
        assertEquals("Big5", winner(big5, traditional))
    }

    /**
     * TA1 (what tested): Logis P1-1. The GBK bytes of `风雨之后总会有彩虹` (`B7 E7 D3 EA D6 AE BA F3
     * D7 DC BB E1 D3 D0 B2 CA BA E7`, no 0xC9 lead) decode to the source with winner `GB18030`.
     * `EUC-KR` is asserted to decode the bytes CLEANLY, its decode to CONTAIN han ideographs
     * (`루黛裂빈悧삔唐꽈븀`), and its verdict to be `refused:share<0.9` — under the `EUC-KR`
     * policy those hanja are FOREIGN (5 hangul against 4 hanja, 0.556). With hanja as CORE it
     * would qualify at 1.0 and, standing before `GB18030`, win.
     *
     * TA2 (user-observable): a simplified-Chinese `.lrc` whose bytes happen to avoid the one
     * unassigned EUC-KR lead shows as Chinese, not as a Korean-looking salad of hangul and hanja.
     *
     * TA3 (semantics): preserves rule (1) of the third figure (2026-10-21): `EUC-KR` before
     * `GB18030` is safe ONLY with hanja FOREIGN for `EUC-KR` — every KS X 1001 cell is
     * assigned, so EUC-KR decodes strictly almost any GBK text without a 0xC9 lead (Logis:
     * 46 % of uniform 30-hanzi texts, 74 % at 8). NOT covered: the all-low-lead residual
     * (D-SNIFF-RESIDUAL) — a GBK file whose hanzi ALL carry leads 0xB0–0xC8 decodes as pure
     * hangul and is stolen by `EUC-KR`; measured (third Logis, 2026-10-21) as a wrong pick on
     * 8.2 % of natural simplified text at 4 hanzi, 0 of 339 windows at 8; no bounded
     * discriminator exists (real Korean also decodes han-only at 1.0 under `GB18030`).
     */
    @Test
    fun gbk_without_a_0xc9_lead_is_not_stolen_by_euc_kr() {
        val source = "[00:01.00]风雨之后总会有彩虹\n"
        val bytes = bytesOf(source, "GBK")
        assertEquals(
            listOf(0xB7, 0xE7, 0xD3, 0xEA, 0xD6, 0xAE, 0xBA, 0xF3, 0xD7, 0xDC, 0xBB, 0xE1, 0xD3, 0xD0, 0xB2, 0xCA, 0xBA, 0xE7),
            bytes.drop(10).dropLast(1).map { it.toInt() and 0xFF },
        )
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("GBK without a 0xC9 lead", bytes)
        val asKorean = decodeUnder(bytes, "EUC-KR")
        assertTrue("EUC-KR's decode contains hanja: $asKorean", containsHan(asKorean))
        assertRefusedBy("share<0.9", "EUC-KR", table)
        assertTrue("with hanja as CORE it would have qualified", LegacyCjkSniff.verdict(asKorean, hanIsCore = true).qualifies)
        assertEquals(source, LegacyCjkSniff.decodeOrNull(bytes))
        assertEquals("GB18030", winner(bytes, source))
    }

    /**
     * TA1 (what tested): a second GBK line, `让我们荡起双桨` (`C8 C3 CE D2 C3 C7 B5 B4 C6 F0 CB AB
     * BD B0`, no 0xC9 lead), decodes to the source with winner `GB18030`; `EUC-KR` decodes it
     * cleanly and is refused (hanja FOREIGN); `Big5` throws on it (an unassigned cell).
     *
     * TA2 (user-observable): the children's song line shows as Chinese.
     *
     * TA3 (semantics): preserves rule (1) of the third figure on a second sample; also a
     * witness that "every GB2312 pair is a valid Big5 pair" is a MAY, not an always.
     */
    @Test
    fun gbk_second_line_without_a_0xc9_lead_picks_gb18030() {
        val source = "[00:03.00]让我们荡起双桨\n"
        val bytes = bytesOf(source, "GBK")
        assertEquals(
            listOf(0xC8, 0xC3, 0xCE, 0xD2, 0xC3, 0xC7, 0xB5, 0xB4, 0xC6, 0xF0, 0xCB, 0xAB, 0xBD, 0xB0),
            bytes.drop(10).dropLast(1).map { it.toInt() and 0xFF },
        )
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("GBK second line", bytes)
        assertTrue("EUC-KR's decode contains hanja", containsHan(decodeUnder(bytes, "EUC-KR")))
        assertRefusedBy("share<0.9", "EUC-KR", table)
        assertEquals(source, LegacyCjkSniff.decodeOrNull(bytes))
        assertEquals("GB18030", winner(bytes, source))
    }

    /**
     * TA1 (what tested): the EUC-KR bytes of a hangul synced `.lrc` (syllables separated by
     * ASCII spaces) decode to exactly the source string; the winner is `EUC-KR`.
     *
     * TA2 (user-observable): a Korean `.lrc` in EUC-KR shows its own words, timed.
     *
     * TA3 (semantics): preserves PL-17 as amended (D15); hangul syllables (U+AC00–D7AF) are
     * CORE for `EUC-KR` (rule (1) makes hanja, and hanja only, FOREIGN for it).
     */
    @Test
    fun euc_kr_hangul_decodes_to_its_source() {
        val source = "[00:01.00]기계의 노래가 밤에 울린다\n[00:04.00]대장간의 불은 따뜻하다\n"
        val bytes = bytesOf(source, "EUC-KR")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("EUC-KR hangul", bytes)
        assertTrue(table["EUC-KR"]!!.qualifies)
        assertEquals(source, LegacyCjkSniff.decodeOrNull(bytes))
        assertEquals("EUC-KR", winner(bytes, source))
    }

    /**
     * TA1 (what tested): the Big5 bytes of a traditional-Chinese synced `.lrc` decode to exactly
     * the source string; the winner is `Big5`. The printed table shows what `GB18030` — the
     * earlier candidate — scored on the same bytes: `Big5` wins only because `GB18030` is refused
     * by the share rule on it (0.667 observed), never by order.
     *
     * TA2 (user-observable): a traditional-Chinese `.lrc` in Big5 shows its own words, timed.
     *
     * TA3 (semantics): preserves PL-17 as amended (D15): fixed order `Shift_JIS`, `EUC-KR`,
     * `GB18030`, `Big5`; the share rule, not the order, keeps a Big5 file from `GB18030`. NOT
     * covered: a Big5 text that reaches share ≥ 0.9 under `GB18030` (D-SNIFF-RESIDUAL) —
     * measured (third Logis, 2026-10-21) as a wrong pick on 4.1 % of natural traditional text
     * at 4 hanzi, 3.5 % at 5, 1.8 % at 6, 0.3 % at 8–10, 0 at ≥ 12, and on tiny files at share
     * 1.0 (`暫無歌詞` → `既礚簈迭`).
     */
    @Test
    fun big5_traditional_chinese_decodes_to_its_source() {
        val source = "[00:01.00]機械的歌聲在夜裡迴響\n[00:03.00]鍛造廠的火光溫暖\n"
        val bytes = bytesOf(source, "Big5")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("Big5 traditional Chinese", bytes)
        assertRefusedBy("share<0.9", "GB18030", table)
        assertEquals(source, LegacyCjkSniff.decodeOrNull(bytes))
        assertEquals("Big5", winner(bytes, source))
    }

    // ---------------------------------------------------------------- the NEUTRAL bucket (P1-B)

    /**
     * TA1 (what tested): the same Japanese `.lrc` with a `♪` (U+266A, in Shift-JIS at 0x81F4;
     * encodability asserted) at the head of one line and the foot of the other decodes to the
     * source; the winner is `Shift_JIS`; its verdict has `foreign == 0` (the note is NEUTRAL,
     * not FOREIGN) and share 1.0.
     *
     * TA2 (user-observable): a Japanese `.lrc` decorated with music notes still shows as
     * Japanese, not as the Chinese garbage a stray symbol once let `GB18030` win with.
     *
     * TA3 (semantics): preserves the NEUTRAL bucket (U+2100–2BFF) of the amended scoring
     * (Logis P1-B, 2026-10-21): one stray symbol never penalises the true charset.
     */
    @Test
    fun japanese_with_a_music_note_still_picks_shift_jis() {
        val source = "[00:02.00]♪鍛冶場の火は灯り、線は温かい\n[00:05.50]歯車は闇に回る♪\n"
        val bytes = bytesOf(source, "Shift_JIS")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("Shift_JIS Japanese + ♪", bytes)
        assertEquals(0, table["Shift_JIS"]!!.foreign)
        assertEquals(1.0, table["Shift_JIS"]!!.share, 0.0)
        assertEquals(source, LegacyCjkSniff.decodeOrNull(bytes))
        assertEquals("Shift_JIS", winner(bytes, source))
    }

    /**
     * TA1 (what tested): the hangul `.lrc` with a `♪` on each line (EUC-KR encodes it; asserted)
     * decodes to the source; the winner is `EUC-KR`; its verdict has `foreign == 0`.
     *
     * TA2 (user-observable): a Korean `.lrc` with music notes shows as Korean.
     *
     * TA3 (semantics): preserves the NEUTRAL bucket (Logis P1-B).
     */
    @Test
    fun korean_with_a_music_note_still_picks_euc_kr() {
        val source = "[00:01.00]♪기계의 노래가 밤에 울린다\n[00:04.00]대장간의 불은 따뜻하다♪\n"
        val bytes = bytesOf(source, "EUC-KR")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("EUC-KR hangul + ♪", bytes)
        assertEquals(0, table["EUC-KR"]!!.foreign)
        assertEquals(source, LegacyCjkSniff.decodeOrNull(bytes))
        assertEquals("EUC-KR", winner(bytes, source))
    }

    /**
     * TA1 (what tested): the GBK `.lrc` with an ellipsis `…` (U+2026; GBK encodes it; asserted)
     * ending each line decodes to the source; the winner is `GB18030`; its verdict has
     * `foreign == 0` (General Punctuation is NEUTRAL).
     *
     * TA2 (user-observable): a simplified-Chinese `.lrc` with trailing ellipses shows as
     * simplified Chinese, not as the Big5 garbage the ellipsis once let win.
     *
     * TA3 (semantics): preserves the NEUTRAL bucket (U+2000–206F) of the amended scoring
     * (Logis P1-B).
     */
    @Test
    fun gbk_with_an_ellipsis_still_picks_gb18030() {
        val source = "[00:01.00]机器的歌声在夜里回响…\n[00:03.00]锻造厂的火光温暖…\n"
        val bytes = bytesOf(source, "GBK")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("GBK Chinese + …", bytes)
        assertEquals(0, table["GB18030"]!!.foreign)
        assertEquals(source, LegacyCjkSniff.decodeOrNull(bytes))
        assertEquals("GB18030", winner(bytes, source))
    }

    /**
     * TA1 (what tested): the three NEUTRAL subranges unbound until now, in one Japanese line:
     * fullwidth `！？` (U+FF01, U+FF1F — U+FF01–FF60), the degree sign `°` (U+00B0 — U+00A0–00BF)
     * and the fullwidth yen `￥` (U+FFE5 — U+FFE0–FFEF), all encodable in Shift-JIS (asserted);
     * the file decodes to the source with winner `Shift_JIS` and `foreign == 0`.
     *
     * TA2 (user-observable): Japanese lyrics with fullwidth punctuation, a temperature and a
     * price still show as Japanese.
     *
     * TA3 (semantics): preserves the NEUTRAL subranges U+FF01–FF60, U+00A0–00BF, U+FFE0–FFEF
     * (Logis P1-B; bound on the second fresh read).
     */
    @Test
    fun japanese_with_fullwidth_marks_a_degree_and_a_yen_still_picks_shift_jis() {
        val source = "[00:02.00]鍛冶場の火は灯り！？ 20° ￥100\n[00:05.50]歯車は闇に回る\n"
        val bytes = bytesOf(source, "Shift_JIS")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("Shift_JIS Japanese + ！？ ° ￥", bytes)
        assertEquals(0, table["Shift_JIS"]!!.foreign)
        assertEquals(source, LegacyCjkSniff.decodeOrNull(bytes))
        assertEquals("Shift_JIS", winner(bytes, source))
    }

    // ---------------------------------------------------------------- first qualifier, not best share (rule 2)

    /**
     * TA1 (what tested): the hangul `.lrc` with one stray Greek `α` (U+03B1, FOREIGN under
     * `EUC-KR`; KS X 1001 encodes it, asserted) decodes to the source with winner `EUC-KR` —
     * the FIRST qualifier; its share is asserted below 1.0 and `GB18030`'s verdict on the same
     * bytes is asserted to qualify at 1.0 (garbage hanzi), so "best share" would have picked
     * `GB18030`.
     *
     * TA2 (user-observable): a Korean `.lrc` with a stray Greek letter shows as Korean, not as
     * Chinese garbage.
     *
     * TA3 (semantics): preserves rule (2) of the third figure (2026-10-21): the first qualifier
     * in candidate order wins; share is a bar, not a race.
     */
    @Test
    fun korean_with_a_stray_greek_letter_still_picks_euc_kr() {
        val source = "[00:01.00]기계의 노래가 밤에 울린다 α\n[00:04.00]대장간의 불은 따뜻하다\n"
        val bytes = bytesOf(source, "EUC-KR")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("EUC-KR hangul + α", bytes)
        assertTrue(table["EUC-KR"]!!.qualifies && table["EUC-KR"]!!.share < 1.0)
        assertTrue("GB18030 also qualifies at 1.0 here: ${table["GB18030"]}", table["GB18030"]!!.qualifies && table["GB18030"]!!.share == 1.0)
        assertEquals(source, LegacyCjkSniff.decodeOrNull(bytes))
        assertEquals("EUC-KR", winner(bytes, source))
    }

    /**
     * TA1 (what tested): the Japanese `.lrc` with one stray `α` (JIS X 0208 row 6; asserted
     * encodable) decodes to the source with winner `Shift_JIS` (first qualifier, share < 1.0)
     * while `GB18030` qualifies at 1.0 on the same bytes.
     *
     * TA2 (user-observable): a Japanese `.lrc` with a stray Greek letter shows as Japanese.
     *
     * TA3 (semantics): preserves rule (2) of the third figure: first qualifier wins.
     */
    @Test
    fun japanese_with_a_stray_symbol_still_picks_shift_jis() {
        val source = "[00:02.00]鍛冶場の火は灯り、線は温かい α\n[00:05.50]歯車は闇に回る\n"
        val bytes = bytesOf(source, "Shift_JIS")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("Shift_JIS Japanese + α", bytes)
        assertTrue(table["Shift_JIS"]!!.qualifies && table["Shift_JIS"]!!.share < 1.0)
        assertTrue("GB18030 also qualifies at 1.0 here: ${table["GB18030"]}", table["GB18030"]!!.qualifies && table["GB18030"]!!.share == 1.0)
        assertEquals(source, LegacyCjkSniff.decodeOrNull(bytes))
        assertEquals("Shift_JIS", winner(bytes, source))
    }

    // ---------------------------------------------------------------- the byte-range gate (rule 3)

    /**
     * TA1 (what tested): cp1251 Cyrillic `Мы вместе` (`CC FB 20 E2 EC E5 F1 F2 E5` after the
     * stamp — every non-ASCII byte ≥ 0xC0) is refused by `refusedByByteRange` BEFORE any decode
     * and `decodeOrNull` is `null`. The printed table shows what the gate prevents: `GB18030`
     * (and `Big5`) decode the even run of Cyrillic bytes cleanly as four hanzi and would
     * qualify at 1.0.
     *
     * TA2 (user-observable): a Russian `.lrc` in cp1251 is never shown as four Chinese
     * characters; it falls through to the Windows-1252 floor as before.
     *
     * TA3 (semantics): preserves rule (3) of the third figure (2026-10-21): no non-ASCII byte
     * in 0x80–0xBF → no signal. NOT covered (D-SNIFF-RESIDUAL): the gate's limit — ANY byte in
     * 0x80–0xBF defeats it, so legacy Thai cp874 single lines read as hanzi 6 of 12
     * (`ฉันจะรอเธอตลอดไป` → `┭龚忻袜竿蹬痛浠`; 0 of 10 at three lines) and random short cp1251 /
     * cp1253 words 2–7 % at 1–2 words, 0 of 41 natural lines (measured, third Logis, 2026-10-21;
     * every such file is mojibake today, so none is a regression). The gate's bounds 0x80 and
     * 0xBF are unbound mutants, accepted by the docket: no row pins them.
     */
    @Test
    fun cyrillic_cp1251_even_runs_are_refused_by_the_byte_range() {
        val source = "[00:01.00]Мы вместе\n"
        val bytes = bytesOf(source, "windows-1251")
        assertEquals(listOf(0xCC, 0xFB, 0x20, 0xE2, 0xEC, 0xE5, 0xF1, 0xF2, 0xE5), bytes.drop(10).dropLast(1).map { it.toInt() and 0xFF })
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("Cyrillic cp1251", bytes)
        assertTrue("without the gate GB18030 would qualify: ${table["GB18030"]}", table["GB18030"]!!.qualifies)
        assertTrue(LegacyCjkSniff.refusedByByteRange(bytes))
        assertNull(LegacyCjkSniff.decodeOrNull(bytes))
    }

    /**
     * TA1 (what tested): cp1255 Hebrew `שלום עולם` (every non-ASCII byte in 0xE0–0xFA) is
     * refused by `refusedByByteRange` and `decodeOrNull` is `null`; the table is printed (on
     * this sample no candidate qualifies even without the gate — the gate is the stated
     * reason, belt and braces).
     *
     * TA2 (user-observable): a Hebrew `.lrc` in cp1255 is never shown as CJK.
     *
     * TA3 (semantics): preserves rule (3) of the third figure.
     */
    @Test
    fun hebrew_cp1255_is_refused_by_the_byte_range() {
        val source = "[00:01.00]שלום עולם\n"
        val bytes = bytesOf(source, "windows-1255")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        verdicts("Hebrew cp1255", bytes)
        assertTrue(LegacyCjkSniff.refusedByByteRange(bytes))
        assertNull(LegacyCjkSniff.decodeOrNull(bytes))
    }

    /**
     * TA1 (what tested): adjacent accented capitals `ÀÉ ÀÉ ÀÉ ÀÉ` in Windows-1252 (pairs
     * `C0 C9`, every non-ASCII byte ≥ 0xC0) are refused by `refusedByByteRange` and
     * `decodeOrNull` is `null`; the table shows `EUC-KR`, `GB18030` and `Big5` each decoding the
     * four pairs cleanly as four CORE characters at 1.0 — what the gate prevents.
     *
     * TA2 (user-observable): a French title line of adjacent accented capitals keeps its
     * accents instead of becoming `읠 읠 읠 읠` or `郎 郎 郎 郎`.
     *
     * TA3 (semantics): preserves rule (3) of the third figure; the single-accent-then-space
     * shape is the sibling row `capital_accents_are_no_signal`.
     */
    @Test
    fun adjacent_accented_capitals_are_refused_by_the_byte_range() {
        val source = "[00:01.00]ÀÉ ÀÉ ÀÉ ÀÉ\n"
        val bytes = bytesOf(source, "windows-1252")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("adjacent accented capitals, cp1252", bytes)
        assertTrue("without the gate GB18030 would qualify: ${table["GB18030"]}", table["GB18030"]!!.qualifies)
        assertTrue(LegacyCjkSniff.refusedByByteRange(bytes))
        assertNull(LegacyCjkSniff.decodeOrNull(bytes))
    }

    // ---------------------------------------------------------------- accepted, not cured

    /**
     * TA1 (what tested): DOCUMENTING ROW — pins an ACCEPTED misread, not a desired outcome, so
     * a later change is seen. EUC-JP bytes of `鍛冶場の火は灯り` (`C3 C3 CC EA BE EC A4 CE B2 D0 A4
     * CF C5 F4 A4 EA`) are NOT refused by the byte-range gate; `GB18030` qualifies (its kana
     * come out right by accident — GB2312 rows 4/5 copy JIS X 0208's — and its kanji become
     * hanzi) and WINS; `decodeOrNull` is therefore non-null and is NOT the source.
     *
     * TA2 (user-observable): TODAY an EUC-JP `.lrc` (rare; Shift-JIS is the Windows legacy
     * form) shows its kana right and its kanji as the wrong hanzi.
     *
     * TA3 (semantics): preserves the third figure's declared bound: EUC-JP is accepted-not-
     * cured — no bounded discriminator between EUC-JP kanji and GBK hanzi exists in this shape.
     */
    @Test
    fun euc_jp_kanji_is_an_accepted_misread() {
        val source = "[00:02.00]鍛冶場の火は灯り\n"
        val bytes = bytesOf(source, "EUC-JP")
        assertEquals(
            listOf(0xC3, 0xC3, 0xCC, 0xEA, 0xBE, 0xEC, 0xA4, 0xCE, 0xB2, 0xD0, 0xA4, 0xCF, 0xC5, 0xF4, 0xA4, 0xEA),
            bytes.drop(10).dropLast(1).map { it.toInt() and 0xFF },
        )
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("EUC-JP Japanese", bytes)
        assertFalse(LegacyCjkSniff.refusedByByteRange(bytes))
        assertTrue(table["GB18030"]!!.qualifies)
        val picked = LegacyCjkSniff.decodeOrNull(bytes)
        assertEquals(decodeUnder(bytes, "GB18030"), picked)
        assertTrue("the accepted misread: not the source", picked != source)
        assertTrue("kana survive the misread", picked!!.contains("の") && picked.contains("は") && picked.contains("り"))
    }

    // ---------------------------------------------------------------- half-width katakana are FOREIGN (P2-C)

    /**
     * TA1 (what tested): the five Big5 hanzi `我愛你的心` alone (bytes A7DA B7A7 AABA A4DF ...,
     * every byte in 0xA1–0xDF) decode to the source with winner `Big5`; `Shift_JIS` decodes the
     * same bytes cleanly as half-width katakana and is refused with CORE 0 (`core<4`) — the
     * katakana are FOREIGN under the amended buckets.
     *
     * TA2 (user-observable): a one-line Chinese `.lrc` shows as Chinese, not as a row of
     * half-width katakana.
     *
     * TA3 (semantics): preserves the FOREIGN classification of U+FF61–FF9F (Logis P2-C,
     * 2026-10-21): half-width katakana are the tell of a misread, never CORE.
     */
    @Test
    fun short_big5_is_not_read_as_half_width_katakana() {
        val source = "我愛你的心"
        val bytes = bytesOf(source, "Big5")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("short Big5", bytes)
        assertRefusedBy("core<4", "Shift_JIS", table)
        assertEquals(0, table["Shift_JIS"]!!.core)
        assertEquals(source, LegacyCjkSniff.decodeOrNull(bytes))
        assertEquals("Big5", winner(bytes, source))
    }

    // ---------------------------------------------------------------- the density rule (P1-A)

    /**
     * TA1 (what tested): an English lyric in Windows-1252 with four curly apostrophes (0x92),
     * each followed by an ASCII letter so that `Shift_JIS` decodes it STRICTLY (each pair a
     * kanji) at share 1.0 with CORE 4, yields `null`; `Shift_JIS` is asserted refused by
     * `density` (four CORE against some thirty letters); the other candidates are printed.
     * (0x92 is below 0xC0, so the byte-range gate does not apply — asserted.)
     *
     * TA2 (user-observable): an English `.lrc` typed with smart quotes keeps its words and its
     * apostrophes (Windows-1252) instead of showing four kanji in their place.
     *
     * TA3 (semantics): preserves the density rule CORE ≥ LETTER of the amended scoring (Logis
     * P1-A, 2026-10-21).
     */
    @Test
    fun english_curly_apostrophes_are_refused_by_density() {
        val source = "[00:01.00]I’m gonna say it’s fine\n[00:03.00]Don’t you know we’re done\n"
        val bytes = bytesOf(source, "windows-1252")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        assertFalse(LegacyCjkSniff.refusedByByteRange(bytes))
        val table = verdicts("English + curly apostrophes, cp1252", bytes)
        assertRefusedBy("density", "Shift_JIS", table)
        assertEquals(4, table["Shift_JIS"]!!.core)
        assertEquals(1.0, table["Shift_JIS"]!!.share, 0.0)
        assertNoneQualifies(table)
        assertNull(LegacyCjkSniff.decodeOrNull(bytes))
    }

    /**
     * TA1 (what tested): a Japanese `.lrc` with a romaji line (`kikai no uta`, ten letters)
     * between two CJK lines whose CORE (20) still outnumbers the letters decodes to the source
     * with winner `Shift_JIS` — the positive side of the density rule.
     *
     * TA2 (user-observable): a Japanese song with a romaji chorus still shows as Japanese.
     *
     * TA3 (semantics): preserves the density rule as a floor on CJK-versus-letters, not a ban
     * on Latin letters (Logis P1-A).
     */
    @Test
    fun japanese_with_a_romaji_line_passes_density() {
        val source = "[00:02.00]鍛冶場の火は灯り、線は温かい\n[00:05.50]kikai no uta\n[00:08.00]歯車は闇に回る\n"
        val bytes = bytesOf(source, "Shift_JIS")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("Shift_JIS Japanese + romaji line", bytes)
        assertEquals(10, table["Shift_JIS"]!!.letters)
        assertTrue(table["Shift_JIS"]!!.core >= 10)
        assertEquals(source, LegacyCjkSniff.decodeOrNull(bytes))
        assertEquals("Shift_JIS", winner(bytes, source))
    }

    // ---------------------------------------------------------------- the West falls through (P1-A)

    /**
     * TA1 (what tested): a German lyric in Windows-1252 (`ß` 0xDF once, `ä` 0xE4 four times,
     * each `ä` followed by an ASCII letter) yields `null`; `Shift_JIS` is asserted to decode it
     * CLEANLY (0xDF alone is a half-width katakana, FOREIGN; each `ä`+letter pair a kanji, CORE
     * 4) and to be refused — by the share rule (4 CORE against 1 FOREIGN is 0.8) — before
     * density would also refuse it; no candidate qualifies; the others are printed. Every
     * non-ASCII byte here (0xDF, 0xE4) is ≥ 0xC0, so the byte-range gate ALSO refuses this
     * sample (asserted); the verdict table is the share rule's witness independent of the gate.
     *
     * TA2 (user-observable): a German `.lrc` in the old Western code page keeps its umlauts
     * and its ß.
     *
     * TA3 (semantics): preserves the Windows-1252 floor for the West under the amended scoring
     * (Logis P1-A). Honesty: `ö` (0xF6) and `ü` (0xFC) were deliberately left OUT of this
     * sample — 0xF6/0xFC are not `Shift_JIS` leads on the JVM, so with them every candidate
     * threw and the row witnessed nothing; without them `Shift_JIS` decodes cleanly and it is
     * the share rule, not a throw, that refuses.
     */
    @Test
    fun german_umlauts_and_eszett_are_no_signal() {
        val source = "[00:01.00]Fuß und Hände werden wärmer\n[00:03.00]Später und härter als die Nacht\n"
        val bytes = bytesOf(source, "windows-1252")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        assertTrue("every non-ASCII byte here is ≥ 0xC0 — the gate refuses it too; the verdict table is the rule's witness", LegacyCjkSniff.refusedByByteRange(bytes))
        val table = verdicts("German, cp1252", bytes)
        assertRefusedBy("share<0.9", "Shift_JIS", table)
        assertEquals(4, table["Shift_JIS"]!!.core)
        assertEquals(1, table["Shift_JIS"]!!.foreign)
        assertNoneQualifies(table)
        assertNull(LegacyCjkSniff.decodeOrNull(bytes))
    }

    /**
     * TA1 (what tested): a Spanish lyric in Windows-1252 with `¡` (0xA1) and `¿` (0xBF) — bytes
     * that are single half-width katakana under `Shift_JIS` and lie in 0x80–0xBF, so the
     * byte-range gate does NOT apply (asserted) — yields `null`; `Shift_JIS` is asserted to
     * decode cleanly with CORE 0 (refused `core<4`); no candidate qualifies.
     *
     * TA2 (user-observable): a Spanish `.lrc` keeps its inverted marks.
     *
     * TA3 (semantics): preserves the FOREIGN classification of half-width katakana (Logis
     * P1-A / P2-C).
     */
    @Test
    fun spanish_inverted_marks_are_no_signal() {
        val source = "[00:01.00]¡Ay! ¿Quien sabe donde esta?\n[00:02.00]¡Que calor! ¿Por que no?\n"
        val bytes = bytesOf(source, "windows-1252")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        assertFalse(LegacyCjkSniff.refusedByByteRange(bytes))
        val table = verdicts("Spanish, cp1252", bytes)
        assertRefusedBy("core<4", "Shift_JIS", table)
        assertEquals(0, table["Shift_JIS"]!!.core)
        assertNoneQualifies(table)
        assertNull(LegacyCjkSniff.decodeOrNull(bytes))
    }

    /**
     * TA1 (what tested): capital accented letters in Windows-1252 (`É` 0xC9, `À` 0xC0, `Ñ` 0xD1,
     * `Ú` 0xDA, `Ç` 0xC7, `Ù` 0xD9 — all single half-width katakana under `Shift_JIS`), eight
     * of them each followed by a space or newline, against four ASCII letters so that density
     * alone would NOT refuse them, yield `null`; `Shift_JIS` decodes cleanly with CORE 0 and is
     * refused `core<4` (the katakana are FOREIGN); no candidate qualifies. (The hand mutation
     * that makes half-width katakana CORE again makes this row fail.)
     *
     * TA2 (user-observable): a French title line in capitals keeps its accents instead of
     * turning into half-width katakana.
     *
     * TA3 (semantics): preserves the FOREIGN classification of U+FF61–FF9F (Logis P1-A / P2-C).
     * Every non-ASCII byte here is ≥ 0xC0, so the byte-range gate ALSO refuses this sample;
     * the ADJACENT-pair shape (`ÀÉ ÀÉ`) is the gate's own row,
     * `adjacent_accented_capitals_are_refused_by_the_byte_range`; this row's verdict table is
     * the katakana rule's witness independent of the gate.
     */
    @Test
    fun capital_accents_are_no_signal() {
        val source = "[00:01.00]ÉCOLE À Ñ Ú\n[00:02.00]Ç À É Ù\n"
        val bytes = bytesOf(source, "windows-1252")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("capital accents, cp1252", bytes)
        assertRefusedBy("core<4", "Shift_JIS", table)
        assertEquals(0, table["Shift_JIS"]!!.core)
        assertEquals(4, table["Shift_JIS"]!!.letters)
        assertNoneQualifies(table)
        assertNull(LegacyCjkSniff.decodeOrNull(bytes))
    }

    /**
     * TA1 (what tested): the committed Windows-1252 French fixture (`synced_windows1252.lrc`,
     * eleven non-ASCII bytes, invalid UTF-8) yields `null` from `decodeOrNull`; every candidate
     * in the printed table is `thrown` or does not qualify.
     *
     * TA2 (user-observable): THIS fixture — French with word-final accents before newlines —
     * keeps its accents through the Windows-1252 floor. It is one file, refused by a throw;
     * the class of Western files that decode cleanly is covered by the English, German,
     * Spanish and capital-accent rows above and the byte-range rows.
     *
     * TA3 (semantics): preserves PL-17 as amended (D15): the Windows-1252 floor remains the
     * answer for the West.
     */
    @Test
    fun windows1252_french_fixture_is_no_signal() {
        val bytes = LyricFixtures.bytes("synced_windows1252.lrc")
        assertNull(CueSheetParser.decodeUnicodeOrNull(bytes))
        val table = verdicts("Windows-1252 French fixture", bytes)
        assertNoneQualifies(table)
        assertNull(LegacyCjkSniff.decodeOrNull(bytes))
    }

    /**
     * TA1 (what tested): pure ASCII bytes (a stamped line) yield `null`; every candidate decodes
     * cleanly and is refused `core<4` with CORE 0 (the byte-range gate also refuses: no byte in
     * 0x80–0xBF at all).
     *
     * TA2 (user-observable): an English `.lrc` is never touched by the sniff.
     *
     * TA3 (semantics): preserves PL-17 as amended (D15): fewer than four CORE code points is no
     * signal.
     */
    @Test
    fun pure_ascii_is_no_signal() {
        val bytes = "[00:01.00]plain ascii words\n[00:02.00]and more\n".toByteArray(Charsets.US_ASCII)
        val table = verdicts("pure ASCII", bytes)
        assertNull(LegacyCjkSniff.decodeOrNull(bytes))
        for (name in table.keys) assertRefusedBy("core<4", name, table)
    }

    /**
     * TA1 (what tested): the CORE floor. A Windows-1252 text with THREE non-ASCII bytes, each
     * followed by an ASCII letter so that at least one candidate decodes it cleanly as three
     * CJK code points (asserted), yields `null` — refused `core<4`, not by a throw.
     *
     * TA2 (user-observable): a short Western `.lrc` with a few accented letters is never turned
     * into a few kanji by a lucky byte pairing.
     *
     * TA3 (semantics): preserves PL-17 as amended (D15): "at least four CORE code points, else
     * no signal".
     */
    @Test
    fun under_four_core_code_points_is_no_signal() {
        val bytes = "cafés réservés\n".toByteArray(Charset.forName("windows-1252"))
        assertEquals(3, bytes.count { (it.toInt() and 0xFF) > 0x7F })
        val table = verdicts("three accented letters, cp1252", bytes)
        assertTrue("some candidate must decode cleanly with three CORE: $table", table.values.any { it != null && it.core == 3 })
        assertNull(LegacyCjkSniff.decodeOrNull(bytes))
    }
}
