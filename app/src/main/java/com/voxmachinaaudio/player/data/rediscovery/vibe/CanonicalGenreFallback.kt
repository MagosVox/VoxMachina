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

package com.voxmachinaaudio.player.data.rediscovery.vibe

import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy

/**
 * Canonical genre fallback map for the_genre_codex title rendering.
 *
 * The verbatim publisher genre string is the DEFAULT display (verbatim primary).
 * Canonical fallback triggers ONLY when:
 *  (a) string length > 30 chars, OR
 *  (b) string contains any of the delimiter characters: '/', ';', ',', '|'
 *
 * Match rules (priority order):
 *  1. Exact case-sensitive match against [CANONICAL_MAP] keys.
 *  2. Case-insensitive match against [CANONICAL_MAP] keys.
 *  3. Tokenized-substring match: split the genre string on whitespace/delimiters and check
 *     if any token is a key (case-insensitive) in [CANONICAL_MAP]. The highest-priority
 *     (earliest in [CANONICAL_MAP] iteration order) matching token wins.
 *  4. Terminal fallback: "Music" (NOT an engine-invented name).
 *
 * Note: [CANONICAL_MAP] is ordered (LinkedHashMap) so that iteration order is deterministic
 * and the tokenized-substring match priority is stable across JVM versions.
 *
 * This object is referenced by [VibeScoring] for dimension match and by the the_genre_codex
 * card title rendering. It is also the consumer of the verbatim discipline —
 * [SongEntity.genre] is never normalised at the publisher; collapse happens here only.
 */
public object CanonicalGenreFallback {

    /**
     * Terminal fallback — accessed via RediscoveryAuguryCopy.Ceremonial.GENRE_TERMINAL_FALLBACK
     * (editorial copy stays out of engine code). "Music" is NOT engine-invented.
     * The string itself lives in the copy module; this reference is the single consumption seam.
     */
    private val TERMINAL_FALLBACK: String
        get() = RediscoveryAuguryCopy.Ceremonial.GENRE_TERMINAL_FALLBACK

    /**
     * Delimiter characters that trigger fallback regardless of string length.
     */
    private val DELIMITER_CHARS: Set<Char> = setOf('/', ';', ',', '|')

    /**
     * Maximum verbatim length before canonical fallback triggers.
     */
    private const val MAX_VERBATIM_LENGTH: Int = 30

    /**
     * Canonical map: (key string → canonical display name).
     *
     * Keys are the verbatim or near-verbatim strings that should collapse to the canonical form.
     * Multiple keys may map to the same canonical. Exact-match lookup is case-sensitive;
     * case-insensitive and tokenized-substring matches use lowercased keys.
     *
     * Match rules: exact first, then case-insensitive, then tokenised.
     */
    @Suppress("BooleanLiteralArgument")
    public val CANONICAL_MAP: Map<String, String> = buildOrderedMap {
        put("Pop", "Pop")
        put("pop", "Pop")
        put("Synth Pop", "Pop")
        put("Synthpop", "Pop")
        put("Dream Pop", "Pop")
        put("Indie Pop", "Pop")
        put("Art Pop", "Pop")
        put("Power Pop", "Pop")
        put("Bubblegum Pop", "Pop")
        put("Electropop", "Pop")

        put("Jazz", "Jazz")
        put("jazz", "Jazz")
        put("Bebop", "Jazz")
        put("Cool Jazz", "Jazz")
        put("Vocal Jazz", "Jazz")
        put("Smooth Jazz", "Jazz")
        put("Jazz Fusion", "Jazz")
        put("Contemporary Jazz", "Jazz")
        put("Acid Jazz", "Jazz")

        put("Rock", "Rock")
        put("Classic Rock", "Rock")
        put("Hard Rock", "Rock")
        put("Southern Rock", "Rock")
        put("Heartland Rock", "Rock")
        put("Progressive Rock", "Rock")
        put("Arena Rock", "Rock")
        put("Album-Oriented Rock", "Rock")

        put("Indie", "Indie")
        put("Indie Rock", "Indie Rock")
        put("Alternative", "Alternative")
        put("Alternative Rock", "Alternative Rock")
        put("Indie Pop", "Indie Pop")
        put("Indie Folk", "Indie Folk")

        put("Electronic", "Electronic")
        put("Electronica", "Electronic")
        put("House", "House")
        put("Techno", "Techno")
        put("Ambient", "Ambient")
        put("Downtempo", "Downtempo")
        put("Trip-Hop", "Trip-Hop")
        put("IDM", "IDM")
        put("Synthwave", "Synthwave")
        put("Darksynth", "Synthwave")
        put("Coldwave", "Coldwave")
        put("Drone", "Drone")

        put("Classical", "Classical")
        put("Chamber Music", "Classical")
        put("Orchestral", "Classical")
        put("Minimalism", "Minimalism")
        put("Contemporary Classical", "Classical")
        put("Modern Classical", "Classical")

        put("Metal", "Metal")
        put("Heavy Metal", "Metal")
        put("Death Metal", "Metal")
        put("Doom Metal", "Metal")
        put("Black Metal", "Metal")
        put("Sludge Metal", "Metal")
        put("Power Metal", "Metal")
        put("Post-Metal", "Metal")

        put("Folk", "Folk")
        put("Americana", "Americana")
        put("Country", "Country")
        put("Alt-Country", "Country")
        put("Bluegrass", "Bluegrass")

        put("Funk", "Funk")
        put("Soul", "Soul")
        put("R&B", "R&B")
        put("Rhythm and Blues", "R&B")
        put("Neo-Soul", "Soul")
        put("Gospel", "Gospel")

        put("Hip-Hop", "Hip-Hop")
        put("Hip Hop", "Hip-Hop")
        put("Rap", "Hip-Hop")
        put("Boom Bap", "Hip-Hop")
        put("Trap", "Hip-Hop")

        put("Blues", "Blues")
        put("Electric Blues", "Blues")
        put("Delta Blues", "Blues")
        put("Rhythm & Blues", "R&B")

        put("Post-Rock", "Post-Rock")
        put("Krautrock", "Krautrock")
        put("Motorik", "Krautrock")
        put("Post Rock", "Post-Rock")
    }

    private val lowercaseMap: Map<String, String> by lazy {
        CANONICAL_MAP.entries.associate { (k, v) -> k.lowercase() to v }
    }

    /**
     * Resolve [genre] through the canonical fallback chain.
     *
     * If the verbatim string passes the length/delimiter test, it is returned as-is
     * (verbatim primary rule). If it fails, the canonical map is searched in priority
     * order. Terminal fallback is "Music".
     */
    public fun resolve(genre: String): String {
        if (!requiresFallback(genre)) return genre
        return canonicalFor(genre) ?: TERMINAL_FALLBACK
    }

    /**
     * Resolve [genre] for use in the vibe-matching genre dimension.
     *
     * Always passes through the canonical map — this normalises both the vibe's
     * declared genre tokens and the song's genre to the same canonical form before
     * comparing. This allows "Cool Jazz" to match a vibe declaring "Jazz".
     *
     * Different from [resolve]: [resolve] preserves verbatim when the string is
     * short and undelimited (display purpose); [resolveForMatching] always collapses
     * to canonical for comparison equality (match purpose).
     */
    public fun resolveForMatching(genre: String): String =
        canonicalFor(genre) ?: genre

    /**
     * Returns true if [genre] fails the verbatim-primary test and requires fallback.
     *
     * Failure conditions:
     *  - String length > [MAX_VERBATIM_LENGTH] (30), OR
     *  - String contains any delimiter in [DELIMITER_CHARS] ('/', ';', ',', '|')
     */
    public fun requiresFallback(genre: String): Boolean =
        genre.length > MAX_VERBATIM_LENGTH || genre.any { it in DELIMITER_CHARS }

    /**
     * Looks up the canonical display name for [genre] via the three-step match chain
     * Returns null if no match is found (caller applies terminal fallback).
     *
     * Step 1: Exact case-sensitive match.
     * Step 2: Case-insensitive match.
     * Step 3: Tokenised-substring match — split on whitespace/delimiters, check each token.
     */
    public fun canonicalFor(genre: String): String? =
        exactMatch(genre) ?: caseInsensitiveMatch(genre) ?: tokenizedMatch(genre)

    private fun exactMatch(genre: String): String? = CANONICAL_MAP[genre]

    private fun caseInsensitiveMatch(genre: String): String? =
        lowercaseMap[genre.lowercase()]

    private fun tokenizedMatch(genre: String): String? {
        val tokens = genre.split(Regex("[\\s/;,|]+")).map { it.trim() }.filter { it.isNotEmpty() }
        for (token in tokens) {
            val match = lowercaseMap[token.lowercase()]
            if (match != null) return match
        }
        return null
    }

    private fun buildOrderedMap(block: LinkedHashMap<String, String>.() -> Unit): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map.block()
        return map
    }
}
