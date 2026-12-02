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

package com.voxmachinaaudio.player.data

/**
 * Shared watermark-detection utility for the **album-artist axis** and **genre axis**
 * (same denylist + heuristic reused across both axes).
 *
 * DJ-pool sites (heydj.pro, beatport.com, etc.) stamp their domain into the Vorbis
 * `ALBUMARTIST` / ID3v2 TPE2 / MP4 aART / APEv2 albumartist field as a provenance
 * watermark. Without watermark defense, Sort by Album Artist would cluster such rows
 * under the pool's domain. [albumArtistOrNull] intercepts these values at the decoder
 * boundary and returns null so the downstream `effectiveAlbumArtist()` falls back to
 * per-track artist, preserving correct sort behaviour.
 *
 * The engine refuses to honour the DJ-pool domain as DATA on the album-artist axis,
 * analogous to the way it refuses tagger-supplied placeholder strings. Returning null
 * for a value that exists in the file (a watermark string is real file content) is a
 * deliberate choice.
 *
 * **Three-layer structure:**
 *  1. [KNOWN_VENDOR_WATERMARKS] — curated denylist of known pool domains. Matched after
 *     trim + lowercase. Entries are of two kinds:
 *      - Fully-qualified domain entries (`heydj.pro`, `beatport.com`, etc.) — also
 *        matchable by the heuristic regex; belt-and-braces.
 *      - Partial-domain entries without TLD (`dmcworld`, `crooklynclan`, `digitaldjpool`,
 *        `franchisedjs`) — denylist-only; the heuristic would NOT catch these if they
 *        were unknown. When adding future entries, note which kind you are adding.
 *  2. [NOVEL_DOMAIN_HEURISTIC] — full-match regex `^[a-z0-9-]+\.(pro|com|net|club|dj)$`
 *     catches novel pool domains not yet in the denylist. A legitimate band name literally
 *     named e.g. `awesome.dj` would match — mitigated by [KNOWN_LEGITIMATE_DOMAIN_BAND_NAMES].
 *  3. [KNOWN_LEGITIMATE_DOMAIN_BAND_NAMES] — paired allowlist (empty at initial filing).
 *     Allowlist has precedence: if the normalized value is in this set the value passes
 *     through regardless of denylist or heuristic match. Field-evidence drives additions.
 *
 * **Composition order:** at each of the four decoder sites, the value flows through
 * [PlaceholderSentinels.albumArtistOrNull] FIRST (placeholder defense), then through
 * [WatermarkSentinels.albumArtistOrNull] (watermark defense). Either returning null
 * short-circuits to null for the downstream.
 *
 * **Four decoder consumers (per axis):** `Id3v2FrameDecoder` (TPE2/TP2 + TCON),
 * `VorbisCommentDecoder` (ALBUMARTIST variants + GENRE), `Mp4IlstDecoder`
 * (aART + ©gen), and `ApeV2FrameDecoder` (albumartist + genre) — same four consumers
 * as [PlaceholderSentinels]; both [albumArtistOrNull] and [genreOrNull] entry points
 * are applied at the analogous decoder sites.
 */
internal object WatermarkSentinels {

    /**
     * Curated denylist of known DJ-pool vendor watermarks.
     *
     * Matched after [String.trim] + [String.lowercase]; entries are already canonical
     * lowercased forms. Two entry kinds:
     *  - **Fully-qualified domain entries** (`heydj.pro`, `beatport.com`,
     *    `bpmsupreme.com`, `mastermix.com`) — also caught by [NOVEL_DOMAIN_HEURISTIC];
     *    the denylist membership provides belt-and-braces certainty.
     *  - **Partial-domain entries without TLD** (`dmcworld`, `crooklynclan`,
     *    `digitaldjpool`, `franchisedjs`) — denylist-only; the heuristic cannot
     *    detect these if they are unknown. Future maintainers MUST note which kind
     *    a new entry belongs to.
     */
    val KNOWN_VENDOR_WATERMARKS: Set<String> = setOf(
        "heydj.pro", "beatport.com", "bpmsupreme.com", "mastermix.com",
        "dmcworld", "crooklynclan", "digitaldjpool", "franchisedjs",
    )

    /**
     * Paired hardcoded allowlist for legitimate band names that happen to match
     * a domain pattern (empty at initial filing — no field evidence warrants any entry).
     *
     * Allowlist is checked FIRST — a match here bypasses both [KNOWN_VENDOR_WATERMARKS]
     * and [NOVEL_DOMAIN_HEURISTIC]. Field-evidence drives additions.
     *
     * Same shape as [PlaceholderSentinels.KNOWN_ALBUM_ARTIST].
     */
    val KNOWN_LEGITIMATE_DOMAIN_BAND_NAMES: Set<String> = setOf()

    /**
     * Heuristic regex for novel pool domains not yet in [KNOWN_VENDOR_WATERMARKS].
     *
     * Anchored full-match (not substring) after trim + lowercase: the entire value
     * must be `[a-z0-9-]+.(pro|com|net|club|dj)`. A legitimate band name like
     * "Bring Me The Horizon" does not match because the whole string is not `xxx.tld`.
     * A hypothetical band literally named `awesome.dj` WOULD match — mitigated by
     * [KNOWN_LEGITIMATE_DOMAIN_BAND_NAMES].
     */
    private val NOVEL_DOMAIN_HEURISTIC = Regex("""^[a-z0-9-]+\.(pro|com|net|club|dj)$""")

    /**
     * Returns null if [value], after trim + lowercase, is a known vendor watermark or
     * matches the novel-domain heuristic (unless the allowlist carves it out). Otherwise
     * returns [value] unchanged.
     *
     * **Precedence (left to right):**
     * 1. [KNOWN_LEGITIMATE_DOMAIN_BAND_NAMES] — allowlist wins; value passes through.
     * 2. [KNOWN_VENDOR_WATERMARKS] — explicit denylist; returns null.
     * 3. [NOVEL_DOMAIN_HEURISTIC] — heuristic full-match; returns null.
     * 4. Otherwise — passes through unchanged.
     *
     * Null input passes through as null. Blank-string suppression is the decoder's
     * responsibility (same contract as [PlaceholderSentinels.albumArtistOrNull]).
     */
    fun albumArtistOrNull(value: String?): String? {
        if (value == null) return null
        val normalized = value.trim().lowercase()
        if (normalized in KNOWN_LEGITIMATE_DOMAIN_BAND_NAMES) return value
        if (normalized in KNOWN_VENDOR_WATERMARKS) return null
        if (NOVEL_DOMAIN_HEURISTIC.matches(normalized)) return null
        return value
    }

    /**
     * Sibling entry point for the **genre axis**.
     *
     * Parallel three-layer structure to [albumArtistOrNull]; reuses the same denylist
     * + heuristic + allowlist because the in-the-wild evidence is that DJ-pool watermarks
     * appear in the genre field via the same mechanism (tagger software stamping vendor
     * domain into multiple text fields).
     *
     * Same precedence: allowlist → denylist → heuristic → passthrough. Null in → null out.
     * Blank-suppression is the decoder's responsibility (mirrors [albumArtistOrNull]).
     */
    fun genreOrNull(value: String?): String? {
        if (value == null) return null
        val normalized = value.trim().lowercase()
        if (normalized in KNOWN_LEGITIMATE_DOMAIN_BAND_NAMES) return value
        if (normalized in KNOWN_VENDOR_WATERMARKS) return null
        if (NOVEL_DOMAIN_HEURISTIC.matches(normalized)) return null
        return value
    }
}
