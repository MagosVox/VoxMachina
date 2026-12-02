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

package com.voxmachinaaudio.player.ui.verse

import com.voxmachinaaudio.player.data.lyrics.LyricCarrier
import com.voxmachinaaudio.player.data.lyrics.LyricLine
import com.voxmachinaaudio.player.data.lyrics.LyricRead
import com.voxmachinaaudio.player.data.lyrics.Lyrics

/**
 * The adversarial `Lyrics` fixtures the verse harness renders, as plain Kotlin
 * instances.
 *
 * **Where it lives, and why.** There is no `app/src/debug` source set in this project and none is
 * created. These fixtures sit in MAIN source behind the same
 * structural gate as the harness: they are referenced only by [VerseHarnessFrame], which composes
 * only when [VerseDebugConfig.HARNESS] is true. In a release build [VerseDebugConfig.HARNESS] is
 * always false, so this object is never loaded and the constants are dead code. The JVM tests
 * under `app/src/test` reference it directly.
 *
 * Every line below is invented for these fixtures; none is quoted from any song or
 * poem, and none has provenance to attest.
 *
 * Every fixture honours the `Lyrics` contract of the shared type: a `Synced` text carries
 * a stamp on every line, stably sorted ascending by effective time, with at least two distinct
 * stamps; an `Unsynced` text carries none.
 */
internal object VerseFixtures {

    /** One harness fixture: the read record, a parked "mid-song" position, and the clock's length. */
    data class Fixture(
        val id: String,
        val label: String,
        val read: LyricRead,
        val parkedPositionMs: Long,
        val durationMs: Long,
    )


    /** Exactly 15 characters. */
    const val LINE_15 = "Light on water."

    /** Exactly 40 characters. */
    const val LINE_40 = "The river keeps the shape of every stone"

    /** Exactly 70 characters. */
    const val LINE_70 = "A long road bends past the hills and carries every word we left behind"

    /** One line far taller than the 69.6dp band at any measure (417 characters, a dozen visual lines on Compact). */
    const val LINE_TALL =
        "This is a single lyric line that runs on far past what any one band can hold at rest, " +
            "wandering through a long description of the road, the rain, the river and the lamps along " +
            "the quay, the way a verse sometimes will when its author refuses to break the line, until " +
            "it is many times taller than the keyhole it must be read through, and still it goes on, " +
            "and still it must be reachable from its first word to its last."

    /**
     * One CJK line: the Engine's typeface is Outfit (Latin only), so this falls to a system font
     * whose metrics the pitch must hold. ("At the edge of the harbour a small light watches over
     * the night.") Invented for this fixture; no provenance.
     */
    const val LINE_CJK = "波止場の端で、小さな灯りが夜を見守っている"

    /**
     * One RTL (Arabic) line, same fallback concern, plus direction. ("At the end of the quay a
     * lamp keeps watch over the night.") Invented for this fixture; no provenance.
     */
    const val LINE_RTL = "عند آخر الرصيف مصباح يسهر على الليل"

    /**
     * An original and its translation, sharing ONE stamp (both lit together, the group centred on
     * the first). Invented for this fixture; no provenance.
     */
    const val LINE_ORIGINAL = "Une lampe veille au bout du quai"
    const val LINE_TRANSLATION = "A lamp keeps watch at the end of the quay"

    private fun timed(vararg stamped: Pair<Long, String>): List<LyricLine> =
        stamped.map { (t, text) -> LyricLine(timeMs = t, text = text) }

    private fun untimed(vararg texts: String): List<LyricLine> = texts.map { LyricLine(timeMs = null, text = it) }

    /** The synced adversarial set: 15/40/70-character lines, CJK, RTL, the tall line, an original + translation pair, a blank gap. */
    val SYNCED_ADVERSARIAL: Lyrics.Synced = Lyrics.Synced(
        lines = timed(
            0L to LINE_15,
            4_000L to LINE_40,
            8_000L to LINE_70,
            12_000L to LINE_CJK,
            16_000L to LINE_RTL,
            20_000L to LINE_ORIGINAL,
            20_000L to LINE_TRANSLATION,
            26_000L to "",
            28_000L to LINE_TALL,
            38_000L to LINE_15,
            42_000L to LINE_40,
            46_000L to LINE_70,
            50_000L to "Last light on the quay.",
        ),
        offsetMs = 0L,
    )

    /** A synced text whose ONE active event is a group of three long lines: an active group taller than the 69.6dp window. */
    val SYNCED_TALL_GROUP: Lyrics.Synced = Lyrics.Synced(
        lines = timed(
            0L to LINE_15,
            6_000L to LINE_70,
            6_000L to LINE_40,
            6_000L to LINE_70,
            14_000L to LINE_40,
            20_000L to LINE_15,
        ),
        offsetMs = 0L,
    )

    /** Forty lines, UNSYNCED and long (the fling bound at N logical lines; no extent cue). */
    val UNSYNCED_LONG: Lyrics.Unsynced = Lyrics.Unsynced(
        lines = untimed(
            *Array(40) { i ->
                when (i % 5) {
                    0 -> "Verse ${i / 5 + 1}: $LINE_40"
                    1 -> LINE_15
                    2 -> LINE_70
                    3 -> if (i % 10 == 3) LINE_CJK else LINE_40
                    else -> ""
                }
            },
        ),
    )

    /** Three lines, UNSYNCED and short. */
    val UNSYNCED_SHORT: Lyrics.Unsynced = Lyrics.Unsynced(untimed(LINE_15, LINE_40, LINE_70))

    /**
     * Two short lines, UNSYNCED: a text that stands whole inside every window at rest,
     * so a drag on it leaves no place of the listener's to keep and a later shrink must re-settle it whole.
     */
    val UNSYNCED_TWO: Lyrics.Unsynced = Lyrics.Unsynced(untimed(LINE_15, "Rain on the sill."))

    /**
     * The embedded "Tag" alternate of a primary: the same structure, every line marked, so the
     * swap is visible on the glass. (A real alternate is the file's own text; the harness only
     * needs the two to differ.)
     */
    fun alternateOf(primary: Lyrics): Lyrics = when (primary) {
        is Lyrics.Synced -> primary.copy(lines = primary.lines.map { it.copy(text = if (it.text.isBlank()) it.text else "~ ${it.text}") })
        is Lyrics.Unsynced -> primary.copy(lines = primary.lines.map { it.copy(text = if (it.text.isBlank()) it.text else "~ ${it.text}") })
    }

    private fun read(primary: Lyrics, alternate: Lyrics? = alternateOf(primary)) = LyricRead(
        primary = primary,
        primaryCarrier = LyricCarrier.SIDECAR_LRC,
        alternate = alternate,
        alternateCarrier = if (alternate != null) LyricCarrier.ID3_USLT else null,
    )

    /** The harness's fixture list, in selector order. */
    val ALL: List<Fixture> = listOf(
        Fixture("synced-adversarial", "Synced - adversarial", read(SYNCED_ADVERSARIAL), parkedPositionMs = 21_000L, durationMs = 60_000L),
        Fixture("synced-tall-group", "Synced - tall active group (Q10)", read(SYNCED_TALL_GROUP), parkedPositionMs = 7_000L, durationMs = 30_000L),
        Fixture("unsynced-long", "Unsynced - long (40 lines)", read(UNSYNCED_LONG), parkedPositionMs = 0L, durationMs = 60_000L),
        Fixture("unsynced-short", "Unsynced - short (3 lines)", read(UNSYNCED_SHORT), parkedPositionMs = 0L, durationMs = 60_000L),
        Fixture(
            "unsynced-then-synced",
            "Unsynced primary, synced alternate",
            read(UNSYNCED_SHORT, alternate = alternateOf(SYNCED_ADVERSARIAL)),
            parkedPositionMs = 21_000L,
            durationMs = 60_000L,
        ),
        Fixture("unsynced-two", "Unsynced - two lines (P2-2)", read(UNSYNCED_TWO), parkedPositionMs = 0L, durationMs = 60_000L),
    )
}
