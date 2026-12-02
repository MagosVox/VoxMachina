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

/**
 * The LRC reader and the structural classifier — a pure object, no I/O, no Android.
 *
 * [parse] turns one lyric text (an LRC file, a `USLT` body, a Vorbis `LYRICS` value, an
 * APEv2 `Lyrics` item ...) into a [Lyrics], or `null` when the text yields no non-empty
 * line. Every candidate's text goes through here, so LRC text inside `USLT` is honoured
 * as synced.
 *
 * ## Grammar
 * - **Terminators:** CRLF, LF and bare CR; a leading U+FEFF is dropped.
 * - **Time stamps** are read from the *start* of a line only: `[mm:ss]`, `[mm:ss.x]`,
 *   `[mm:ss.xx]`, `[mm:ss.xxx]` and the colon-fraction form `[mm:ss:xx]`. Minutes are any
 *   run of 1-5 digits (minutes > 59 are accepted); seconds are two digits at most and
 *   ≤ 59. The fraction is read as a decimal fraction of a second (`.5` = 500 ms, `.50` =
 *   500 ms, `.05` = 50 ms, `.123` = 123 ms). A bracket group that is not a stamp is
 *   literal text.
 * - **Multi-stamp lines** (`[a][b]text`) are one event per stamp.
 * - **Inline word tags** `<mm:ss.xx>` are stripped wherever they stand in the text, the
 *   words kept (word-level highlighting is out of scope). The line's own leading stamps
 *   are stripped as well.
 * - **ID tags** — a line that is *wholly* `[key:value]` with `key` one of `ar al ti au by
 *   length re tool ve la id offset` (case-insensitive) — are ignored, except `offset`.
 *   `[Chorus: x2]` and the like are not on that list and stay text.
 * - **`[offset:±ms]`:** the last well-formed tag wins; a malformed one is ignored.
 * - **Edges of the grammar, by design.** The leading run of stamps ends at the first
 *   character that is not a stamp, a space included: `[00:01.00] [00:02.00]text` is ONE stamp, and the
 *   reader sees `[00:02.00]text` as literal words. A line that is wholly `[key:value]` with a listed
 *   key is an ID tag and vanishes from a plain `USLT` sheet as well as from a timed one. A line that
 *   begins with a listed ID key and ends in `]` is read as that ID tag in its entirety, so
 *   `[ti:T][00:01.00]` (the tag on the same line as a stamp) is swallowed together with the stamp: the
 *   reader sees neither. These are the grammar's boundaries, not oversights; widening them would
 *   guess at what a writer meant.
 * - **Continuations:** a non-blank line carrying no stamp in a timed text belongs to the
 *   stamped line before it (same time, every stamp of a multi-stamp line); before any
 *   stamped line it joins the first stamped line's time. A blank unstamped line in a timed
 *   text is layout, not words, and is dropped. Nothing with words is ever dropped.
 * - **Text** is trimmed at both ends; otherwise verbatim.
 *
 * ## Classification (structural only — no duration input exists)
 * - **Absent** (`null`): no line with a non-blank text.
 * - **[Lyrics.Synced]** iff the stamped lines hold **at least two distinct effective
 *   times** (`max(0, stamp + offsetMs)`), and at least one of them has words. Lines carry
 *   their stamps *as written*, **stably** sorted by effective time; the offset rides
 *   [Lyrics.Synced.offsetMs] and is never folded into a line (the effective-time contract
 *   on [Lyrics.Synced]). Stamps the grammar cannot read never contribute.
 * - **[Lyrics.Unsynced]** otherwise: every physical line once, stamps and tags removed,
 *   `timeMs = null`; interior blank lines are kept (stanza breaks), leading and trailing
 *   blank lines are trimmed. Unreadable timing is shown static, never refused.
 *
 * ## `[offset:]` sign
 * A positive `[offset:]` makes the lines appear **sooner**: `shown = stamp - offset`. The
 * public references SPLIT (positive = later: `weirongxu/lrc-kit`, `doakey3/pylrc`,
 * `frank-deng/js-lyrics`; positive = sooner: the English Wikipedia article "LRC (file
 * format)" — "+ causing lyrics to appear sooner" — and `lyswhut/lrc-file-parser`, which
 * starts its clock at `now - offset`); positive = sooner was chosen because files are authored
 * against players and the authoring reference says plus means sooner. The sign is applied at exactly one place,
 * [appliedOffsetMs]: [Lyrics.Synced.offsetMs] stays "the applied offset" (`-tag`), so
 * [effectiveTimeMs] (`max(0, timeMs + offsetMs)`) is unchanged.
 */
object LrcParser {

    /** ID-tag keys that make a whole-line `[key:value]` metadata rather than text. */
    private val ID_TAG_KEYS: Set<String> =
        setOf("ar", "al", "ti", "au", "by", "length", "re", "tool", "ve", "la", "id", "offset")

    private const val MAX_MINUTE_DIGITS = 5

    /**
     * A line's effective shown time: `max(0, timeMs + offsetMs)`. The ≥2-distinct rule, event
     * grouping and the active-line search all evaluate on this, never on the raw stamp.
     */
    fun effectiveTimeMs(timeMs: Long, offsetMs: Long): Long = maxOf(0L, timeMs + offsetMs)

    /**
     * The offset to carry on [Lyrics.Synced.offsetMs] for an `[offset:]` tag written as
     * [tagMs]. **The single sign decision:** a positive tag shows the lines
     * SOONER, so the applied offset is `-tagMs`.
     */
    internal fun appliedOffsetMs(tagMs: Long): Long = -tagMs

    /** Parses [text]; `null` when it yields no non-empty line. See the class KDoc. */
    fun parse(text: String): Lyrics? {
        val source = if (text.startsWith('﻿')) text.substring(1) else text

        // One `(stamp, words)` event of a timed text, in file order.
        val events = ArrayList<Pair<Long, String>>()
        val plain = ArrayList<String>()
        var tagOffsetMs: Long? = null

        var lastStamps: List<Long> = emptyList()
        val leading = ArrayList<String>() // words seen before the first stamped line

        for (raw in splitLines(source)) {
            val line = raw.trim()
            val idTag = idTagOf(line)
            if (idTag != null) {
                if (idTag.first == "offset") offsetOf(idTag.second)?.let { tagOffsetMs = it }
                continue
            }

            val stamps = ArrayList<Long>(1)
            var pos = 0
            while (pos < line.length && line[pos] == '[') {
                val stamp = stampAt(line, pos) ?: break
                stamps += stamp.first
                pos = stamp.second
            }
            val words = stripWordTags(line.substring(pos)).trim()
            plain += words

            if (stamps.isNotEmpty()) {
                if (lastStamps.isEmpty() && leading.isNotEmpty()) {
                    // Words that preceded the first stamp ride that stamp's time, in file order.
                    for (lead in leading) for (s in stamps) events += s to lead
                    leading.clear()
                }
                for (s in stamps) events += s to words
                lastStamps = stamps
            } else if (words.isNotEmpty()) {
                if (lastStamps.isEmpty()) leading += words
                else for (s in lastStamps) events += s to words
            }
            // A blank unstamped line contributes to [plain] only.
        }

        if (plain.none { it.isNotEmpty() }) return null

        return timed(events, appliedOffsetMs(tagOffsetMs ?: 0L)) ?: unsynced(plain)
    }

    /**
     * **The one structural classification rule** ([parse] and
     * `LyricAssembly.classify` both call it — the `≥ 2 distinct effective times` rule has one
     * home). [events] are `(stamp, words)` pairs in file order; the result is [Lyrics.Synced]
     * iff they hold at least two distinct effective times ([effectiveTimeMs] at [offsetMs])
     * and at least one has words, else `null` (the caller shows its words static). Lines
     * carry their stamps as written, **stably** sorted by effective time; the offset rides
     * [Lyrics.Synced.offsetMs] and is never folded in.
     */
    internal fun timed(events: List<Pair<Long, String>>, offsetMs: Long): Lyrics.Synced? {
        val distinct = events.mapTo(HashSet()) { effectiveTimeMs(it.first, offsetMs) }
        if (distinct.size < 2 || events.none { it.second.isNotEmpty() }) return null
        val sorted = events.sortedBy { effectiveTimeMs(it.first, offsetMs) } // stable
        return Lyrics.Synced(sorted.map { LyricLine(it.first, it.second) }, offsetMs)
    }

    /** The static form of [plainLines]: untimed, outer blank lines trimmed, `null` if none has words. */
    internal fun unsynced(plainLines: List<String>): Lyrics.Unsynced? {
        val first = plainLines.indexOfFirst { it.isNotEmpty() }
        if (first < 0) return null
        val last = plainLines.indexOfLast { it.isNotEmpty() }
        return Lyrics.Unsynced(plainLines.subList(first, last + 1).map { LyricLine(null, it) })
    }

    private fun splitLines(s: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\n' || c == '\r') {
                out += s.substring(start, i)
                if (c == '\r' && i + 1 < s.length && s[i + 1] == '\n') i++
                start = i + 1
            }
            i++
        }
        if (start < s.length) out += s.substring(start)
        return out
    }

    /** `(key, value)` when [line] is wholly a known-key ID tag, else `null`. */
    private fun idTagOf(line: String): Pair<String, String>? {
        if (line.length < 4 || line[0] != '[' || line[line.length - 1] != ']') return null
        val colon = line.indexOf(':')
        if (colon < 2) return null
        val key = line.substring(1, colon).trim().lowercase()
        if (key !in ID_TAG_KEYS) return null
        return key to line.substring(colon + 1, line.length - 1)
    }

    /** The signed millisecond value of an `[offset:]` tag, or `null` when malformed. */
    private fun offsetOf(value: String): Long? {
        val v = value.trim()
        val digits = if (v.startsWith('+') || v.startsWith('-')) v.substring(1) else v
        if (digits.isEmpty() || digits.length > 9 || !digits.all { it in '0'..'9' }) return null
        val magnitude = digits.toLong()
        return if (v.startsWith('-')) -magnitude else magnitude
    }

    /**
     * Reads one stamp whose `[` is at [at]: `(timeMs, indexAfterClosingBracket)`, or `null`
     * when the group is not a stamp this grammar reads.
     */
    private fun stampAt(s: String, at: Int): Pair<Long, Int>? {
        var i = at + 1
        val minStart = i
        while (i < s.length && s[i] in '0'..'9') i++
        val minDigits = i - minStart
        if (minDigits !in 1..MAX_MINUTE_DIGITS || i >= s.length || s[i] != ':') return null
        val minutes = s.substring(minStart, i).toLong()
        i++
        val secStart = i
        while (i < s.length && s[i] in '0'..'9') i++
        val secDigits = i - secStart
        if (secDigits !in 1..2) return null
        val seconds = s.substring(secStart, i).toLong()
        if (seconds > 59) return null
        var millis = 0L
        if (i < s.length && (s[i] == '.' || s[i] == ':')) {
            i++
            val fracStart = i
            while (i < s.length && s[i] in '0'..'9') i++
            val fracDigits = i - fracStart
            if (fracDigits !in 1..3) return null
            millis = s.substring(fracStart, i).padEnd(3, '0').toLong()
        }
        if (i >= s.length || s[i] != ']') return null
        return (minutes * 60_000L + seconds * 1_000L + millis) to (i + 1)
    }

    /** Removes every `<mm:ss.xx>` inline word tag, keeping the words. */
    private fun stripWordTags(s: String): String {
        if (s.indexOf('<') < 0) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '<') {
                val end = wordTagEnd(s, i)
                if (end > 0) { i = end; continue }
            }
            out.append(s[i])
            i++
        }
        return out.toString()
    }

    /** Index after a well-formed `<mm:ss[.:]xx>` starting at [at], or `-1`. */
    private fun wordTagEnd(s: String, at: Int): Int {
        // Reuse the stamp grammar by reading it with angle brackets.
        var i = at + 1
        val minStart = i
        while (i < s.length && s[i] in '0'..'9') i++
        if (i - minStart !in 1..MAX_MINUTE_DIGITS || i >= s.length || s[i] != ':') return -1
        i++
        val secStart = i
        while (i < s.length && s[i] in '0'..'9') i++
        if (i - secStart !in 1..2) return -1
        if (i < s.length && (s[i] == '.' || s[i] == ':')) {
            i++
            val fracStart = i
            while (i < s.length && s[i] in '0'..'9') i++
            if (i - fracStart !in 1..3) return -1
        }
        return if (i < s.length && s[i] == '>') i + 1 else -1
    }
}
