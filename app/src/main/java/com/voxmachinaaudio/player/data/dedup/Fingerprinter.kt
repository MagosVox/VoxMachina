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

package com.voxmachinaaudio.player.data.dedup

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.SongForGrouping

/**
 * Deterministic tag-based fingerprint. Pure function of stable tag/duration
 * fields only — no audio content, no filesystem state, no clock dependency,
 * and no extraction-derived axes.
 *
 * Format (load-bearing for reproducibility — DO NOT change without a schema
 * bump and a regrouping pass on existing libraries):
 *
 *   "{title}|{artist}|{durationBucket30ms}"
 *
 * - All fields are lowercased and trimmed for normalization where reasonable;
 *   the case-/whitespace-mangled forms two devices may produce for the same
 *   tag should still collide.
 * - `durationMs` is rounded down to the nearest 30ms bucket. Wide enough to
 *   absorb MP3 frame-quantization jitter (~26ms/frame) and AAC frame-quant
 *   (~23ms/frame) so cross-format transcodes of the same source collide.
 *   Tight enough to discriminate masters/remasters of the same title (which
 *   typically differ by 30+ ms in mastering edits, fade lengths, silence
 *   trim).
 * - Separator `|` is a literal pipe; tag content containing `|` is left as-is
 *   (tag-injected ambiguity is exceedingly rare and lawful — fingerprint is
 *   advisory, the user can split via `SongSplitOverrideEntity`).
 *
 * Excluded axes:
 *  - `mimeType` and `bitDepth` are extraction-derived and not part of the key.
 *  - `album` is not an axis. MediaStore on at least one OEM-ROM populates FLAC
 *    `album` from the parent folder name (a single physical file copy-pasted
 *    into two genre folders surfaced as two rows with album="House" and
 *    album="After Midnight"). Album is the most fragile tag axis and the most
 *    common false-split source; the 30ms duration bucket supplies the
 *    discrimination instead.
 */
internal fun fingerprintOf(
    title: String,
    artist: String,
    durationMs: Long,
): String {
    val t = title.trim().lowercase()
    val a = artist.trim().lowercase()
    val bucket = (durationMs / 30L) * 30L
    return "$t|$a|$bucket"
}

/**
 * Whether [fingerprint] was built for a track of [durationMs]: its duration bucket alone, so a title or artist edit does
 * not count.
 */
internal fun fingerprintHasDuration(fingerprint: String, durationMs: Long): Boolean =
    fingerprint.substringAfterLast('|') == fingerprintOf("", "", durationMs).substringAfterLast('|')

internal fun computeFingerprint(song: SongEntity): String =
    fingerprintOf(song.title, song.artist, song.durationMs)

/**
 * [SongForGrouping] overload.
 *
 * Sibling of the [SongEntity] overload; same fingerprint contract. Bound to the
 * narrow grouping projection consumed by [com.voxmachinaaudio.player.data.db.LogicalSongDao.rebuildMemberships].
 */
internal fun computeFingerprint(song: SongForGrouping): String =
    fingerprintOf(song.title, song.artist, song.durationMs)
