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
 * Joins the `(timeMs, text)` units of an ID3v2 `SYLT` frame into display lines.
 *
 * Two readings, chosen by the tag's own shape:
 *
 * **The syllable reading (ID3v2.3 §4.10, ID3v2.4 §4.9).** A `SYLT` text unit is "typically a
 * syllable"; the spec's newline (`$0A`) inside a unit marks a line break. The join is therefore:
 * concatenate the units' text verbatim (spaces, where a writer put them, live inside the units),
 * start a new line at every `\n`, and stamp a line with the time of the unit its first word came
 * from. A newline may lead or trail a unit; both conventions are in the wild and both are read.
 * Lines holding no text are not emitted (a `SYLT` blank line carries no words to show).
 *
 * **The line-per-unit reading.** When the
 * frame holds at least two units and NO unit's text carries a newline, each unit is one line,
 * stamped with its own time (blank units dropped, frame order kept). Such a tag was written one
 * line per unit — mutagen-script and several Chinese taggers do — and read as syllables it would collapse to a single unbroken run under a
 * single time: one line of song is absurd, a line-per-unit tag is common. A spec-shaped tag
 * always carries newlines and keeps the syllable reading; a single newline-less unit is one line
 * under either reading.
 *
 * The candidate's `text` is these lines joined by `\n`; the classifier re-derives the timed
 * lines from `preSplit` through this same function, so the two cannot disagree.
 */
internal object SyltLines {

    /**
     * The timed lines of [units] in frame order; each line's time is its first unit's (the
     * syllable reading) or its own (the line-per-unit reading) — see the object KDoc. The
     * `>= 2` is documentary: a single unit reads the same either way.
     */
    fun join(units: List<Pair<Long, String>>): List<Pair<Long, String>> {
        if (units.size >= 2 && units.none { (_, text) -> '\n' in text || '\r' in text }) {
            return units.mapNotNull { (timeMs, text) ->
                text.trim().takeIf { it.isNotEmpty() }?.let { timeMs to it }
            }
        }
        val lines = ArrayList<Pair<Long, String>>()
        val current = StringBuilder()
        var currentTimeMs = 0L
        var haveTime = false

        fun flush() {
            if (current.isNotEmpty() && current.isNotBlank()) {
                lines += currentTimeMs to current.toString().trim()
            }
            current.setLength(0)
            haveTime = false
        }

        for ((timeMs, text) in units) {
            val segments = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            segments.forEachIndexed { index, segment ->
                if (index > 0) flush()
                if (segment.isNotEmpty()) {
                    if (!haveTime) {
                        currentTimeMs = timeMs
                        haveTime = true
                    }
                    current.append(segment)
                }
            }
        }
        flush()
        return lines
    }

    /** [join]'s lines as one `\n`-joined text — the `text` of a `SYLT` candidate. */
    fun toText(units: List<Pair<Long, String>>): String =
        join(units).joinToString("\n") { it.second }
}
