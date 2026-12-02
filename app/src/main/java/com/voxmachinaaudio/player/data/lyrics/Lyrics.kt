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
 * The carriers a lyric text may arrive by — all local, none network.
 *
 * Declared in reading order: the sidecar first, then the embedded carriers. **Declaration order is
 * documentation, not policy** — the play-time reader ranks candidates explicitly;
 * nothing compares ordinals.
 */
enum class LyricCarrier {
    /** Sibling `<stem>.lrc` beside the track: case-insensitive extension, NFC stem, 256 KiB cap. */
    SIDECAR_LRC,

    /**
     * ID3v2 `SYLT` (v2.2 `SLT`): timestamp format 2 (milliseconds), content type 1 (lyrics). A
     * format-1 (MPEG-frame-timed) `SYLT` also arrives as `ID3_SYLT`, with [LyricCandidate.preSplit]
     * `null` and its text joined, and is therefore shown static.
     */
    ID3_SYLT,

    /** ID3v2 `USLT` (v2.2 `ULT`), verbatim. */
    ID3_USLT,

    /** Vorbis comment `LYRICS` (FLAC, Ogg Vorbis, Opus). */
    VORBIS_LYRICS,

    /** Vorbis comment `UNSYNCEDLYRICS` (FLAC, Ogg Vorbis, Opus). */
    VORBIS_UNSYNCEDLYRICS,

    /** MP4 ilst `©lyr` (M4A / ALAC / AAC), verbatim leaf. */
    MP4_LYR,

    /** APEv2 `Lyrics` (WavPack, Musepack, MP3 APE tail). */
    APE_LYRICS,
}

/**
 * One lyric text exactly as a decoder or the sidecar leg found it — **verbatim, never
 * normalised**. Lyrics ride a passthrough carrier modelled on `cueSheetRaw`, not on the
 * identity-text witnesses: `normalizeTagText` strips the newlines a verse is made of.
 *
 * Decoders append candidates in frame/key order and never choose between them; the reader
 * applies the reading rank over the whole list (a list, not a slot — a file may carry several).
 *
 * @property carrier where the text came from.
 * @property text the carrier's text, verbatim. For `SYLT` it is the line-joined form.
 * @property preSplit for a carrier timed by design (`SYLT`), the `(timeMs, text)` tuples in
 *   frame order; `null` for every text carrier, whose timing — if it has any — is read from
 *   [text] by the LRC parser. A format-1 (MPEG-frame-timed) `SYLT` also arrives as
 *   [LyricCarrier.ID3_SYLT] with `preSplit == null`: its frame times are not milliseconds, so it is
 *   shown static.
 */
data class LyricCandidate(
    val carrier: LyricCarrier,
    val text: String,
    val preSplit: List<Pair<Long, String>>? = null,
)

/**
 * One line of a verse.
 *
 * @property timeMs the line's stamp as the carrier wrote it, in milliseconds, when the text
 *   is timed; `null` in an untimed text. An untimed line inside a timed text is a
 *   *continuation* and carries the preceding stamp. The `[offset:]` tag
 *   is not folded in here — it rides [Lyrics.Synced.offsetMs] and is applied by the
 *   active-line search.
 * @property text the line's text: inline word tags and the line's own leading stamps stripped,
 *   otherwise verbatim.
 */
data class LyricLine(
    val timeMs: Long?,
    val text: String,
)

/**
 * A classified verse.
 *
 * **Classification is structural only.** [Synced] requires at least two distinct stamps in
 * a readable format; nothing is ever judged against the track's duration.
 * What is not readable as timing is shown static as [Unsynced] — never refused. The Engine
 * withholds no file's words on account of their timing.
 */
sealed interface Lyrics {
    /** The lines in display order; at least one non-empty line (a text yielding none is absent). */
    val lines: List<LyricLine>

    /**
     * Timed text. Every line's [LyricLine.timeMs] is non-null and the list is **stably**
     * sorted ascending by effective time — the classifier's guarantee, which lets the
     * active line be a binary search and keeps an original before its translation. Lines
     * sharing one effective time are one event (the original + translation pair).
     *
     * **The effective-time contract:** [lines]
     * carries stamps **as written**; a line's effective shown time is
     * `max(0, timeMs + offsetMs)`; the ≥2-distinct rule, event grouping and the active-line
     * search are all evaluated on effective times, never on raw stamps. The offset is never
     * folded into [lines], so it can never be applied twice.
     *
     * @property offsetMs the applied `[offset:]` tag in milliseconds (last tag wins; `0` when
     *   absent). Sign convention: a positive `[offset:]` tag
     *   is "sooner"; `offsetMs` is the applied offset (`-tag`).
     */
    data class Synced(
        override val lines: List<LyricLine>,
        val offsetMs: Long,
    ) : Lyrics

    /** Untimed text: the column at rest, moved only by the listener's hand. Every line's [LyricLine.timeMs] is `null`. */
    data class Unsynced(
        override val lines: List<LyricLine>,
    ) : Lyrics
}

/**
 * The reader's result for one displayed track — both legs on one pass.
 *
 * @property primary the first candidate in reading rank (sidecar first) that yields at least one
 *   non-empty line; what the verse opens on.
 * @property primaryCarrier where [primary] came from.
 * @property alternate the file's own (embedded) text, carried as lines so the source swap
 *   displays it from this record with no second read; it exists only when [primary] came
 *   from the sidecar `.lrc`, a yielding embedded candidate exists, and it does NOT render
 *   identically to [primary] (see
 *   `LyricAssembly.assemble`). `null` otherwise — then no swap
 *   control and no readout are composed.
 * @property alternateCarrier where [alternate] came from; `null` iff [alternate] is `null`.
 */
data class LyricRead(
    val primary: Lyrics,
    val primaryCarrier: LyricCarrier,
    val alternate: Lyrics?,
    val alternateCarrier: LyricCarrier?,
)

/**
 * What the lyric facade answered for one track, and whether that answer is a FACT or only the best
 * read that could be made now.
 *
 * [read] is the assembled read, or `null` when no source yielded a line. [settled] is true when
 * every leg that could change the answer was actually able to look: the sidecar leg answered
 * (found / absent) within its bound, the library row was read, and the facade had its context. It is
 * false when the sidecar leg could not look (a listing still unanswered at the bound, a throw, a
 * parent that did not resolve), when the row read failed, or when no manager was bound. An
 * unsettled `null` is therefore "not known yet", never "confirmed absent"; an unsettled non-null
 * [read] is the lesser (embedded) text standing in until a settled read replaces it. A consumer
 * caches only a settled answer.
 */
data class LyricReadAnswer(
    val read: LyricRead?,
    val settled: Boolean,
)
