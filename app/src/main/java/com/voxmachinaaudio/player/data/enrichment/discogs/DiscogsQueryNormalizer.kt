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

package com.voxmachinaaudio.player.data.enrichment.discogs

/**
 * Outbound-query normalizer for [com.voxmachinaaudio.player.data.enrichment.network.DiscogsApiClient.search]'s
 * mandatory `artist=`/`release_title=` structured params.
 *
 * **A SEPARATE mechanism from [DiscogsTextSimilarity.normalize] — deliberately,
 * never a shared or edited-in-place function.**
 * [DiscogsTextSimilarity.normalize] is load-bearing for
 * COMPARISON-time scoring ([DiscogsMatchEngine.scoreCandidates]) and its
 * `[^a-z0-9\s]` regex strips ALL non-ASCII, which would accent-fold
 * `"Beyoncé"` -> `"beyonc"` — fine for a same-normalization-on-both-sides
 * local comparison, but corrupting if it ever reached an OUTBOUND query
 * against Discogs' own index, which itself carries diacritics. This object
 * **preserves diacritics/non-ASCII entirely** — it strips only
 * matching-neutral noise: featuring credits, a leading `"The "`, `&`
 * folded to `"and"`, Discogs' own numeric disambiguation suffix
 * (`"Artist (2)"`), disc/volume artifacts (`"(Disc 1)"`/`"Disk B"`), and a
 * small set of ASCII punctuation that carries no matching signal.
 *
 * **Symbol-only/over-strip guard.**
 * If normalizing EITHER [normalizeArtist] OR [normalizeAlbum]
 * would strip a non-blank input down to nothing (a genuinely symbol-only
 * name, e.g. `"!!!"`, or an over-eager regex chewing a whole short album
 * title like `"(Disc 1)"`/`"Vol. 2"` to nothing), the RAW, trimmed input
 * string is returned instead — NEITHER function may ever return blank for a
 * non-blank [raw]. A blank return would silently drop the mandatory
 * `artist=`/`release_title=` param at [DiscogsApiClient.search]'s own
 * call site, whose blank-guard then short-circuits to a permanent
 * [DiscogsSearchResult.NoMatch] with **zero network call** — a song that
 * genuinely HAS a searchable tag would be dropped because this normalizer
 * manufactured the blank, not because Discogs was ever asked and came back
 * empty. The mandatory-primary-search gate must never be silently
 * widened to `release_title`-only (or vice versa) by this failure mode.
 */
internal object DiscogsQueryNormalizer {

    /**
     * Parenthesized/bracketed featuring clause — `"Artist (feat. Other)"`,
     * `"Greatest Hits [ft. Someone]"` — stripped ENTIRELY, brackets
     * included, regardless of position in the string (a bracketed clause is
     * an unambiguous credit signal on its own, no positional guard needed).
     */
    private val FEATURING_BRACKET_REGEX = Regex("""(?i)\s*[\(\[]\s*(?:feat\.?|ft\.?|featuring)\b[^)\]]*[)\]]""")

    /**
     * **Delimited inline featuring clause — tightened from a bare
     * `\b(?:feat\.?|ft\.?|featuring)\b` word-boundary match that
     * over-matched titular words.** Requires:
     *
     *  - a NON-EMPTY preceding segment (`\s+` prefix — never matches at the
     *    very start of the string, so `"Ft. Lauderdale"` is never treated as
     *    "nothing ft. Lauderdale"; it is left for [NEUTRAL_PUNCTUATION_REGEX]
     *    to fold the bare period, yielding `"Ft Lauderdale"` intact);
     *  - for the ABBREVIATED forms (`feat.`/`ft.`), a literal trailing
     *    PERIOD is mandatory — a bare `"Ft"`/`"feat"` token with no period
     *    (e.g. `"Live in Ft Worth"`) is never treated as a featuring credit,
     *    only `"featuring"` (the unambiguous full word) needs no period;
     *  - at least one further token after the clause (`\S.*$` — the actual
     *    credited artist name), so a trailing bare `"feat."` with nothing
     *    after it is left alone rather than silently vanishing.
     *
     * "When in doubt, don't strip" — the
     * [normalizeArtist]/[normalizeAlbum] raw-fallback guard above is the
     * final safety net for the total-blank case; THIS regex's own job is
     * preventing non-blank titular corruption (`"Live in Ft Worth"` ->
     * `"Live in"`), which the fallback alone cannot catch.
     */
    private val FEATURING_INLINE_REGEX = Regex("""(?i)\s+(?:feat\.|ft\.|featuring)\s+\S.*$""")

    /** Discogs' own numeric disambiguation suffix, e.g. `"Artist (2)"` —
     *  distinguishes same-named artists on Discogs' own index, never a
     *  signal a locally-tagged artist string carries. */
    private val DISAMBIGUATION_SUFFIX_REGEX = Regex("""\s*\(\d+\)\s*$""")

    /** Disc/volume artifacts, parenthesized or bare — `"(Disc 1)"`,
     *  `"Disk B"`, `"[Vol. 2]"`. */
    private val DISC_VOLUME_REGEX = Regex("""(?i)\s*[\(\[]?\b(?:disc|disk|cd|volume|vol)\.?\s*\w{1,3}\b[\)\]]?""")

    /** Leading `"The "` — Discogs' own release-title convention frequently
     *  drops it, and a tagged artist/album carrying it should not be
     *  penalized against a Discogs index entry that doesn't. Matching is
     *  anchored (`^`) — [stripLeadingThe] is the guarded caller that decides
     *  whether to actually apply this match (never a bare `.replace`, see
     *  its own KDoc — a degenerate-remainder guard, e.g. `"The The"`, lives
     *  there). */
    private val LEADING_THE_REGEX = Regex("""(?i)^the\s+""")

    /** `"&"` folded to `" and "` — the two forms are matching-equivalent;
     *  neither survives [NEUTRAL_PUNCTUATION_REGEX] unmolested (`&` would
     *  otherwise just vanish, silently gluing two words together). */
    private val AMPERSAND_REGEX = Regex("""\s*&\s*""")

    /** Matching-neutral ASCII punctuation — deliberately narrow (never a
     *  blanket `[^a-z0-9]` strip like [DiscogsTextSimilarity.normalize]'s
     *  own comparison-time regex): every character here carries no query
     *  signal, and none of them are diacritics/non-ASCII letters. */
    private val NEUTRAL_PUNCTUATION_REGEX = Regex("""[,.:;!?'"/\\_]""")

    private val WHITESPACE_REGEX = Regex("""\s+""")

    /**
     * **Album-only edition/reissue-packaging suffix.**
     * Trailing-anchored (`…[)\]]\s*$`), unlike
     * [FEATURING_BRACKET_REGEX] which matches anywhere — an edition suffix is
     * conventionally terminal, so anchoring avoids amputating a titular
     * mid-string parenthetical. Applied ONLY in [normalizeAlbum]'s own body,
     * NEVER in [normalizeCore] (which [normalizeArtist] also calls) —
     * edition qualifiers are an album-tag phenomenon, not an artist one.
     *
     * Whitelist-DRIVEN: a trailing bracket clause
     * strips ONLY when its content — after an optional leading
     * numeric/ordinal token (`"2004 "`, `"30th "`) — begins with one of the
     * PACKAGING/REISSUE heads below: `deluxe`, `super deluxe`,
     * `deluxe edition`, `remaster(ed)`, `expanded (edition)`,
     * `special edition`, `anniversary edition`, `collector's edition`,
     * `bonus track(s) version`. Longer alternatives are ordered before their
     * shorter prefixes (`"deluxe edition"` before `"deluxe"`, etc.) since
     * regex alternation is first-match, not longest-match.
     *
     * **The `collector` alternative tolerates a SPACE
     * between `collector` and `s`, not only a bare apostrophe or its total
     * absence.** [normalizeCore] (which this regex's caller,
     * [stripEditionSuffix], always runs downstream of) runs
     * [NEUTRAL_PUNCTUATION_REGEX] BEFORE this regex ever sees the string —
     * that regex folds `'` to a bare space, so `"Collector's Edition"`
     * reaches here as `"Collector s Edition"` by the time [normalizeAlbum]
     * calls [stripEditionSuffix]. A `collector'?s\s+edition` shape
     * would require `s` to sit immediately after `collector` (optionally preceded
     * by a literal apostrophe), which cannot match across that
     * punctuation-normalized space — `"Nevermind (Collector's Edition)"`
     * would silently fail to strip. `collector'?\s*s\s+edition` matches all three
     * reachable forms: the space-folded `"collector s edition"` (what this
     * pipeline actually produces), the untouched `"collectors edition"`, and
     * a raw `"collector's edition"` should this function ever be called on
     * unnormalized input directly.
     *
     * Deliberately EXCLUDES performance/mix qualifiers that denote a
     * DIFFERENT recording — `live`, `acoustic`, `instrumental`, `demo`,
     * `remix`, `extended mix`, `radio edit`, `single version`, `mono`,
     * `stereo`, `explicit`, `clean`, `karaoke` — these are simply absent
     * from the alternation, so a trailing `"(Live)"` never matches.
     */
    private val EDITION_SUFFIX_REGEX = Regex(
        """(?i)\s*[\(\[]\s*(?:\d{1,4}\s*(?:st|nd|rd|th)?\s+)?""" +
            """(?:super\s+deluxe|deluxe\s+edition|deluxe|remastered|remaster|""" +
            """expanded\s+edition|expanded|special\s+edition|anniversary\s+edition|""" +
            """collector'?\s*s\s+edition|bonus\s+tracks?\s+version)\b[^)\]]*[)\]]\s*$""",
    )

    /** Normalizes [raw] for the mandatory `artist=` param — class KDoc's
     *  own symbol-only-artist guard: falls back to the raw, trimmed string
     *  rather than ever returning blank. */
    fun normalizeArtist(raw: String): String {
        val trimmed = raw.trim()
        val normalized = normalizeCore(trimmed)
        return normalized.ifEmpty { trimmed }
    }

    /**
     * Normalizes [raw] for the mandatory `release_title=` param.
     *
     * **Raw-fallback guard.** This normalizer's own regexes (disc/volume, the
     * featuring strip) can themselves manufacture a blank from a genuinely
     * non-blank album, e.g. `"(Disc 1)"` or `"Vol. 2"` — an ENTIRE short
     * album title that is nothing BUT a disc/volume artifact. The
     * upstream-handled case ([DiscogsApiClient.search]'s own blank-guard)
     * only ever covers a song whose `album` tag was ALREADY blank before
     * this function ever ran; it does nothing for a normalizer-manufactured
     * blank. Mirrors [normalizeArtist]'s own `ifEmpty { trimmed }` guard —
     * [normalizeAlbum] must never return blank for a non-blank [raw],
     * exactly like [normalizeArtist].
     */
    fun normalizeAlbum(raw: String): String {
        val trimmed = raw.trim()
        val normalized = stripEditionSuffix(normalizeCore(trimmed))
        return normalized.ifEmpty { trimmed }
    }

    /** A trailing BARE numeric parenthetical —
     *  `"(2004)"`, never a qualifier-bearing clause like `"(2004 Remaster)"`,
     *  which [EDITION_SUFFIX_REGEX] already owns — left over once a sibling
     *  edition clause strips out from beside it, e.g. `"Atmosphere (2004)
     *  (Deluxe Edition)"` -> [EDITION_SUFFIX_REGEX] alone strips only the
     *  trailing `"(Deluxe Edition)"`, leaving a residual `"Atmosphere
     *  (2004)"`. Mirrors [DISAMBIGUATION_SUFFIX_REGEX]'s own shape
     *  (`\s*\(\d+\)\s*$`) — bare-year stripping is benign-to-helpful
     *  here — but is its OWN regex, not a reuse of that
     *  one: [DISAMBIGUATION_SUFFIX_REGEX] runs once, in [normalizeCore],
     *  BEFORE [stripEditionSuffix] ever sees the string, so it never gets a
     *  second pass at a year clause a LATER edition-suffix strip newly
     *  exposes as trailing. Album-only (this regex is referenced ONLY from
     *  [stripEditionSuffix], never from [normalizeCore], exactly like
     *  [EDITION_SUFFIX_REGEX] itself). */
    private val TRAILING_BARE_YEAR_REGEX = Regex("""\s*\(\d+\)\s*$""")

    /**
     * Bounded loop over [EDITION_SUFFIX_REGEX] and [TRAILING_BARE_YEAR_REGEX]
     * — a single `$`-anchored `replace` matches at most one trailing
     * clause per call, so a stacked qualifier like `"Rumours (2004 Remaster)
     * [Deluxe Edition]"`, or a year-then-edition pair like `"Atmosphere
     * (2004) (Deluxe Edition)"`/`"X (Deluxe) (2019)"` in EITHER order, would
     * leave residue after only one pass. Runs until neither regex matches a
     * trailing clause; each pass strictly shortens the string (either regex
     * matching guarantees a shorter result, and a pass that matches neither
     * exits immediately), guaranteeing termination.
     */
    private fun stripEditionSuffix(value: String): String {
        var s = value
        while (true) {
            var stripped = EDITION_SUFFIX_REGEX.replace(s, "").trim()
            stripped = TRAILING_BARE_YEAR_REGEX.replace(stripped, "").trim()
            if (stripped == s) return s
            s = stripped
        }
    }

    private fun normalizeCore(value: String): String {
        var s = value
        s = FEATURING_BRACKET_REGEX.replace(s, "")
        s = FEATURING_INLINE_REGEX.replace(s, "")
        s = DISAMBIGUATION_SUFFIX_REGEX.replace(s, "")
        s = DISC_VOLUME_REGEX.replace(s, " ")
        s = stripLeadingThe(s)
        s = AMPERSAND_REGEX.replace(s, " and ")
        s = NEUTRAL_PUNCTUATION_REGEX.replace(s, " ")
        s = WHITESPACE_REGEX.replace(s, " ").trim()
        return s
    }

    /**
     * **Leading-"The" guard — [LEADING_THE_REGEX] applied as a bare `.replace` would
     * degenerate `"The The"` (a real band name) down to `"The"`, an
     * over-strip identical in kind to the featuring-clause over-match.**
     * Strips the leading `"The "` ONLY when the
     * remainder is neither blank nor ITSELF the bare stopword `"the"`
     * (case-insensitive) — `"The The"`'s remainder after stripping one
     * `"The "` is `"The"`, which is exactly that degenerate case, so the
     * ORIGINAL string is returned unchanged rather than losing a titular
     * word. `"The Beatles"` -> remainder `"Beatles"`, neither blank nor
     * `"the"` -> strips normally.
     */
    private fun stripLeadingThe(s: String): String {
        val match = LEADING_THE_REGEX.find(s) ?: return s
        val remainder = s.substring(match.value.length)
        val remainderTrimmed = remainder.trim()
        return if (remainderTrimmed.isEmpty() || remainderTrimmed.equals("the", ignoreCase = true)) {
            s
        } else {
            remainder
        }
    }
}
