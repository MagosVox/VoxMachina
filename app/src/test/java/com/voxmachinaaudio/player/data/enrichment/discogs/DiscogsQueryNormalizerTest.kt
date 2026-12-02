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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [DiscogsQueryNormalizer] — Rite of the Faithful Concordance, Gate 1
 * ("Faithful Search"). `memory/proposed/
 * campaign_rite_of_the_faithful_concordance.md` §4 G1, §5 FC-3.
 */
class DiscogsQueryNormalizerTest {

    // =========================================================================
    // Featuring credits
    // =========================================================================

    @Test
    fun `feat dot is stripped from an artist string`() {
        assertEquals("Artist", DiscogsQueryNormalizer.normalizeArtist("Artist feat. Other"))
    }

    @Test
    fun `ft dot is stripped from an artist string`() {
        assertEquals("Artist", DiscogsQueryNormalizer.normalizeArtist("Artist ft. Other"))
    }

    @Test
    fun `featuring is stripped from an artist string`() {
        assertEquals("Artist", DiscogsQueryNormalizer.normalizeArtist("Artist featuring Other"))
    }

    @Test
    fun `a parenthesized feat clause is stripped`() {
        assertEquals("Artist", DiscogsQueryNormalizer.normalizeArtist("Artist (feat. Other)"))
    }

    // =========================================================================
    // G1 gate-close remediation (Noosphericus [P1]) — the featuring regex
    // must not over-match a bare inline "Ft"/"feat" token that is genuinely
    // part of the title, never a credit separator. RED against the
    // pre-fix `\b(?:feat\.?|ft\.?|featuring)\b.*$` regex: that pattern
    // matched "Ft." at position 0 of "Ft. Lauderdale" and consumed the
    // entire string via `.*$`, producing "" (not merely "Ft."); it also
    // matched bare "Ft" (no period) inside "Live in Ft Worth" and truncated
    // to "Live in". Both are GREEN against the new
    // FEATURING_BRACKET_REGEX/FEATURING_INLINE_REGEX pair.
    // =========================================================================

    @Test
    fun `Ft dot Lauderdale is never stripped to empty or to just Ft -- a bare leading Ft is not a featuring separator`() {
        val result = DiscogsQueryNormalizer.normalizeAlbum("Ft. Lauderdale")
        assertTrue("must never be empty", result.isNotBlank())
        assertTrue("must keep Lauderdale, not truncate to just Ft.", result.contains("Lauderdale"))
        assertTrue("must never degenerate to just Ft", result.trim() != "Ft" && result.trim() != "Ft.")
    }

    @Test
    fun `Live in Ft Worth keeps Worth -- a bare unperiodedFt token mid-string is never treated as a featuring credit`() {
        assertEquals("Live in Ft Worth", DiscogsQueryNormalizer.normalizeAlbum("Live in Ft Worth"))
    }

    @Test
    fun `a genuine featuring credit with diacritics is still stripped -- Beyonce feat Jay-Z`() {
        assertEquals("Beyoncé", DiscogsQueryNormalizer.normalizeArtist("Beyoncé feat. Jay-Z"))
    }

    @Test
    fun `a parenthesized featuring clause is stripped from an album string`() {
        assertEquals("Greatest Hits", DiscogsQueryNormalizer.normalizeAlbum("Greatest Hits (feat. Various)"))
    }

    // =========================================================================
    // Leading "The "
    // =========================================================================

    @Test
    fun `a leading The is stripped`() {
        assertEquals("Beatles", DiscogsQueryNormalizer.normalizeArtist("The Beatles"))
    }

    @Test
    fun `a leading The is case-insensitive`() {
        assertEquals("Beatles", DiscogsQueryNormalizer.normalizeArtist("the Beatles"))
    }

    @Test
    fun `The embedded mid-string is never stripped, only a LEADING The`() {
        assertEquals("Attractions and The Beat", DiscogsQueryNormalizer.normalizeArtist("Attractions and The Beat"))
    }

    // =========================================================================
    // G1 gate-close remediation (Noosphericus [P1]) — "The The" is a real
    // band name; a bare `LEADING_THE_REGEX.replace` degenerates it to just
    // "The". RED against the pre-fix bare-replace shape (would return
    // "The"); GREEN against the new guarded stripLeadingThe, which refuses
    // to strip when the remainder is itself the bare stopword "the".
    // =========================================================================

    @Test
    fun `The The is never degenerated to just The -- the guard refuses to strip when the remainder is itself the bare stopword`() {
        assertEquals("The The", DiscogsQueryNormalizer.normalizeArtist("The The"))
    }

    // =========================================================================
    // Ampersand <-> and
    // =========================================================================

    @Test
    fun `ampersand folds to and`() {
        assertEquals("Simon and Garfunkel", DiscogsQueryNormalizer.normalizeArtist("Simon & Garfunkel"))
    }

    // =========================================================================
    // Discogs disambiguation suffix
    // =========================================================================

    @Test
    fun `a trailing numeric disambiguation suffix is stripped`() {
        assertEquals("Artist", DiscogsQueryNormalizer.normalizeArtist("Artist (2)"))
    }

    // =========================================================================
    // Disc/volume artifacts (album side)
    // =========================================================================

    @Test
    fun `a parenthesized disc number is stripped from an album string`() {
        assertEquals("Geogaddi", DiscogsQueryNormalizer.normalizeAlbum("Geogaddi (Disc 1)"))
    }

    @Test
    fun `a bare disk letter is stripped from an album string`() {
        assertEquals("Album", DiscogsQueryNormalizer.normalizeAlbum("Album Disk B"))
    }

    @Test
    fun `a bracketed volume number is stripped from an album string`() {
        assertEquals("Album", DiscogsQueryNormalizer.normalizeAlbum("Album [Vol. 2]"))
    }

    // =========================================================================
    // Diacritics preserved — FC-3, the entire reason this is a SEPARATE
    // normalizer from DiscogsTextSimilarity.normalize.
    // =========================================================================

    @Test
    fun `diacritics are preserved on the artist side -- Beyonce keeps its accent, never accent-folded`() {
        assertEquals("Beyoncé", DiscogsQueryNormalizer.normalizeArtist("Beyoncé"))
    }

    @Test
    fun `diacritics are preserved on the album side`() {
        assertEquals("Déjà Vu", DiscogsQueryNormalizer.normalizeAlbum("Déjà Vu"))
    }

    @Test
    fun `DiscogsTextSimilarity normalize would have stripped the SAME diacritic -- proving these are genuinely separate mechanisms`() {
        val accented = "Beyoncé"
        assertTrue(
            "sanity check -- the comparison-time normalizer strips non-ASCII",
            DiscogsTextSimilarity.normalize(accented) == "beyonc",
        )
        assertEquals(accented, DiscogsQueryNormalizer.normalizeArtist(accented))
    }

    // =========================================================================
    // Symbol-only-artist guard — Noosphericus [P2]
    // =========================================================================

    @Test
    fun `a symbol-only artist falls back to the RAW string rather than ever returning blank`() {
        assertEquals("!!!", DiscogsQueryNormalizer.normalizeArtist("!!!"))
    }

    @Test
    fun `a symbol-only artist never empties out the artist param -- normalizeArtist output is never blank for a non-blank input`() {
        val result = DiscogsQueryNormalizer.normalizeArtist("!!!")
        assertTrue("normalizeArtist must never return blank for a non-blank raw artist", result.isNotBlank())
    }

    // =========================================================================
    // G1 gate-close remediation (Noosphericus [P1]) — normalizeAlbum now
    // carries the SAME raw-fallback guard normalizeArtist already had. RED
    // against the pre-fix normalizeAlbum (no `ifEmpty` guard at all — both
    // cases below would normalize to `""`, which then feeds
    // DiscogsApiClient.search's own blank-guard into a silent, zero-network
    // permanent NoMatch even though the song genuinely HAD a searchable
    // album tag). GREEN against the new `ifEmpty { trimmed }` guard.
    // =========================================================================

    @Test
    fun `a parenthesized disc artifact that IS the entire album falls back to the RAW string rather than ever returning blank`() {
        assertEquals("(Disc 1)", DiscogsQueryNormalizer.normalizeAlbum("(Disc 1)"))
    }

    @Test
    fun `a bare volume artifact that IS the entire album falls back to the RAW string rather than ever returning blank`() {
        assertEquals("Vol. 2", DiscogsQueryNormalizer.normalizeAlbum("Vol. 2"))
    }

    @Test
    fun `normalizeAlbum output is never blank for a non-blank input -- mirrors normalizeArtist own guard`() {
        assertTrue(DiscogsQueryNormalizer.normalizeAlbum("(Disc 1)").isNotBlank())
        assertTrue(DiscogsQueryNormalizer.normalizeAlbum("Vol. 2").isNotBlank())
    }

    // =========================================================================
    // Neutral punctuation + whitespace collapse
    // =========================================================================

    @Test
    fun `neutral punctuation is stripped and whitespace collapsed`() {
        assertEquals("Artist Name", DiscogsQueryNormalizer.normalizeArtist("Artist,  Name!"))
    }

    @Test
    fun `a genuinely blank album input still normalizes to blank -- the raw-fallback trims to blank too, since there is nothing to fall back to`() {
        assertEquals("", DiscogsQueryNormalizer.normalizeAlbum("   "))
    }

    // =========================================================================
    // Rite of the Legible Concordance, Component A -- album-only edition/
    // reissue-packaging suffix strip. LC-1..LC-3, LC-9.
    // =========================================================================

    @Test
    fun `a bare deluxe suffix is stripped from an album string`() {
        assertEquals("Atmosphere", DiscogsQueryNormalizer.normalizeAlbum("Atmosphere (Deluxe)"))
    }

    @Test
    fun `a deluxe edition suffix is stripped from an album string`() {
        assertEquals("X", DiscogsQueryNormalizer.normalizeAlbum("X (Deluxe Edition)"))
    }

    @Test
    fun `a leading-year remaster suffix is stripped from an album string`() {
        assertEquals("Y", DiscogsQueryNormalizer.normalizeAlbum("Y (2004 Remaster)"))
    }

    @Test
    fun `a leading-ordinal anniversary edition suffix is stripped from an album string`() {
        assertEquals("Z", DiscogsQueryNormalizer.normalizeAlbum("Z (30th Anniversary Edition)"))
    }

    @Test
    fun `a bonus tracks version suffix is stripped from an album string`() {
        assertEquals("W", DiscogsQueryNormalizer.normalizeAlbum("W (Bonus Tracks Version)"))
    }

    @Test
    fun `a live qualifier is a DIFFERENT recording and is never stripped -- ruled-out blocklist`() {
        assertEquals("MTV Unplugged (Live)", DiscogsQueryNormalizer.normalizeAlbum("MTV Unplugged (Live)"))
    }

    @Test
    fun `an acoustic qualifier is never stripped -- ruled-out blocklist`() {
        assertEquals("Song (Acoustic)", DiscogsQueryNormalizer.normalizeAlbum("Song (Acoustic)"))
    }

    @Test
    fun `a remix qualifier is never stripped -- ruled-out blocklist`() {
        assertEquals("Track (Remix)", DiscogsQueryNormalizer.normalizeAlbum("Track (Remix)"))
    }

    @Test
    fun `an instrumental qualifier is never stripped -- ruled-out blocklist`() {
        assertEquals("A (Instrumental)", DiscogsQueryNormalizer.normalizeAlbum("A (Instrumental)"))
    }

    @Test
    fun `stacked trailing edition qualifiers are fully stripped in a bounded loop -- LC-9`() {
        assertEquals(
            "Rumours",
            DiscogsQueryNormalizer.normalizeAlbum("Rumours (2004 Remaster) [Deluxe Edition]"),
        )
    }

    // =========================================================================
    // Gate-close remediation [P0, Logis] — the Collector's-Edition strip
    // (regex-ordering bug). NEUTRAL_PUNCTUATION_REGEX (which folds an
    // apostrophe to a bare space) runs, inside normalizeCore, BEFORE
    // stripEditionSuffix ever sees the string, so by the time the edition
    // regex runs, "Collector's Edition" has already become "Collector s
    // Edition" -- the pre-fix `collector'?s\s+edition` shape could never
    // match across that space. RED against the pre-fix regex (would leave
    // "Nevermind (Collector s Edition)" entirely unstripped); GREEN against
    // the fixed `collector'?\s*s\s+edition` shape.
    // =========================================================================

    @Test
    fun `a collectors edition suffix is stripped from an album string -- gate-close remediation P0`() {
        assertEquals(
            "Nevermind",
            DiscogsQueryNormalizer.normalizeAlbum("Nevermind (Collector's Edition)"),
        )
    }

    // =========================================================================
    // Gate-close remediation [P2, Noosphericus] — year-then-edition stacked
    // composition. A bare trailing numeric parenthetical is ALSO cleared in
    // stripEditionSuffix's own bounded loop (mirroring
    // DISAMBIGUATION_SUFFIX_REGEX's shape, album-only), so a stacked
    // year+edition pair converges to the bare title in EITHER order.
    // =========================================================================

    @Test
    fun `a year-then-edition stacked suffix fully converges -- gate-close remediation P2`() {
        assertEquals(
            "Atmosphere",
            DiscogsQueryNormalizer.normalizeAlbum("Atmosphere (2004) (Deluxe Edition)"),
        )
    }

    @Test
    fun `an edition-then-year stacked suffix fully converges in the other order -- gate-close remediation P2`() {
        assertEquals(
            "X",
            DiscogsQueryNormalizer.normalizeAlbum("X (Deluxe) (2019)"),
        )
    }

    @Test
    fun `a pure-qualifier album falls back to the RAW string rather than ever returning blank`() {
        assertEquals("(Remastered)", DiscogsQueryNormalizer.normalizeAlbum("(Remastered)"))
    }

    // NOTE: a PURELY-numeric trailing parenthetical, e.g. "Live (1975)", is
    // already stripped by the PRE-EXISTING [DISAMBIGUATION_SUFFIX_REGEX]
    // (`\s*\(\d+\)\s*$`, Discogs' own "Artist (2)" disambiguation strip,
    // shared by both normalizeArtist and normalizeAlbum) BEFORE the new
    // edition regex ever runs -- an existing normalizeCore behavior, out of
    // Component A's scope (it never touches DISAMBIGUATION_SUFFIX_REGEX).
    // This case instead proves the NEW edition regex itself, in isolation,
    // never strips a trailing year clause that is not a whitelist head.
    @Test
    fun `a bare trailing year clause is never stripped by the edition regex -- not a whitelist head`() {
        assertEquals(
            "Live (Recorded 1975)",
            DiscogsQueryNormalizer.normalizeAlbum("Live (Recorded 1975)"),
        )
    }

    @Test
    fun `a mid-string parenthetical is never stripped -- trailing-anchored only`() {
        assertEquals(
            "Title (Deluxe) Extra",
            DiscogsQueryNormalizer.normalizeAlbum("Title (Deluxe) Extra"),
        )
    }

    @Test
    fun `normalizeArtist never strips an edition suffix -- album-only, LC-3`() {
        assertEquals("Band (Deluxe)", DiscogsQueryNormalizer.normalizeArtist("Band (Deluxe)"))
    }

    // =========================================================================
    // Gate-close remediation [P2, Logis] — whitelist coverage. These heads
    // were already in EDITION_SUFFIX_REGEX's own alternation but had no
    // dedicated test -- "Collector's Edition" is the one that would have
    // caught the P0 regex-ordering bug above.
    // =========================================================================

    @Test
    fun `a super deluxe suffix is stripped from an album string -- whitelist coverage P2`() {
        assertEquals("X", DiscogsQueryNormalizer.normalizeAlbum("X (Super Deluxe)"))
    }

    @Test
    fun `an expanded edition suffix is stripped from an album string -- whitelist coverage P2`() {
        assertEquals("Y", DiscogsQueryNormalizer.normalizeAlbum("Y (Expanded Edition)"))
    }

    @Test
    fun `a collectors edition suffix is stripped from an album string -- whitelist coverage P2`() {
        assertEquals("Z", DiscogsQueryNormalizer.normalizeAlbum("Z (Collector's Edition)"))
    }
}
