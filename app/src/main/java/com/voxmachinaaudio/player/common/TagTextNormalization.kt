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

package com.voxmachinaaudio.player.common

/**
 * Single derivation point for identity-text-field tag normalization.
 *
 * Applied at each **identity-text-field assignment**
 * across the tag decoders (ID3v2, APEv2, Vorbis Comment, MP4 `ilst`) — title, artist, album,
 * album artist, genre, composer, and the discriminator fields (MBID / MEDIA / VERSION /
 * CATALOGNUMBER / INITIALKEY). **Not** applied at the shared `decodeString`/`decodeUtf8`
 * primitives, which also carry `cueSheetRaw` / APIC descriptions / TXXX descriptions —
 * legitimately multi-line or NUL-joined-for-a-different-reason payloads that must not be
 * collapsed by this per-field discipline.
 *
 * Two-step normalization:
 *  1. [splitFirstNonBlank] — some tag conventions NUL-join multiple candidate values into one
 *     raw string (ID3v2.4 multi-value text frames, occasional non-conformant APE/Vorbis
 *     writers). First non-blank NUL-delimited segment wins.
 *  2. Strip control bytes (`< 0x20`) from the winning segment, then trim and blank-fold.
 *
 * **Sentinel order:** this normalizer runs *before* the Placeholder/Watermark sentinel
 * wrappers at every non-ID3 site — sentinels judge the already-normalized text.
 *
 * **Forward-only:** no backfill. New and re-witnessed rows are correct at decode time;
 * existing rows correct on natural re-witness (Force Rescan / dir-visible change).
 */

private const val NUL_CHAR = '\u0000'

/**
 * Splits [raw] on NUL and returns the first non-blank segment, or `null` if [raw] is `null`
 * or every segment is blank.
 */
fun splitFirstNonBlank(raw: String?): String? {
    if (raw == null) return null
    return raw.split(NUL_CHAR).firstOrNull { it.isNotBlank() }
}

/**
 * Strips ASCII control bytes (`< 0x20`) from the receiver, leaving all other characters
 * (including non-ASCII / multi-byte UTF-8 sequences) untouched.
 */
fun String.stripControlBytes(): String =
    filter { it.code >= 0x20 }

/**
 * The single derivation point: [splitFirstNonBlank] then [stripControlBytes], trimmed and
 * blank-folded to `null`. Apply at each identity-text-field assignment site — never at the
 * shared string-decode primitives (see file KDoc).
 */
fun normalizeTagText(raw: String?): String? =
    splitFirstNonBlank(raw)?.stripControlBytes()?.trim()?.ifBlank { null }
