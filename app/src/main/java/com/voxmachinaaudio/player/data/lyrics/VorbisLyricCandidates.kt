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

import com.voxmachinaaudio.player.data.VorbisCommentDecoder

/**
 * The lyric candidates a Vorbis comment block carries — read from
 * [VorbisCommentDecoder.VorbisCommentResult.raw] (which keeps every key verbatim, lower-cased),
 * so the decoder itself is untouched. `LYRICS` first, then `UNSYNCEDLYRICS`; each key
 * yields at most one candidate (its first non-blank value). Shared by the FLAC, Ogg Vorbis and
 * Opus extractors, which all project the same block.
 */
internal fun VorbisCommentDecoder.VorbisCommentResult?.lyricCandidates(): List<LyricCandidate> {
    if (this == null) return emptyList()
    return listOfNotNull(
        raw.firstOrNull { it.first == "lyrics" && it.second.isNotBlank() }
            ?.let { LyricCandidate(LyricCarrier.VORBIS_LYRICS, it.second) },
        raw.firstOrNull { it.first == "unsyncedlyrics" && it.second.isNotBlank() }
            ?.let { LyricCandidate(LyricCarrier.VORBIS_UNSYNCEDLYRICS, it.second) },
    )
}
