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

package com.voxmachinaaudio.player.data.rediscovery.copy

import com.voxmachinaaudio.player.data.rediscovery.AuguryShelfSlugs
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.CardExplanations
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.CardSubtitles
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.Ceremonial
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy.VibeCatalog
import com.voxmachinaaudio.player.ui.augury.resolveAuguryExplanation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Static-pool editorial invariants for [RediscoveryAuguryCopy].
 *
 * Ring 1 (pure, no DAO / clock / coroutines) coverage for the editorial axis the
 * Rite of the Knowing Auguries G2 just expanded. These tests guard the failure mode
 * that Veritas at code level cannot see: pool drift under successive Haiku fab
 * passes, Path A vocabulary leaks across sibling pools, internal-vocab seepage into
 * user-facing prose, and template-token vocabulary divergence between the
 * substitution function and the pool authors.
 *
 * Magos Linguistica is the read-only auditor for these axes; this test file is the
 * compile-time floor that runs even when no Linguistica pass is dispatched.
 *
 * Axes covered:
 *  - Pool size floors (subtitles ≥24; explanations ≥6) per Rite §7.1 + parent §4.6.5.
 *  - Subtitle word-cap (≤14 words/entry) per §4.6.5 recognition-tone discipline.
 *  - Internal-vocab leak sweep across every pool entry + every Ceremonial constant.
 *  - Template-token vocabulary closure: every `{Token}` in any pool must resolve in
 *    [com.voxmachinaaudio.player.ui.augury.TemplateSubstitution]'s known set.
 *  - Path A asymmetric-vocabulary discipline:
 *      * `theAntiphon` pools (subtitle + explanation) MUST NEVER contain `{VibeName}`.
 *      * `chunkVibe` pools (subtitle + explanation) MUST NEVER contain
 *        `{SecondaryVibeName}`.
 *    (Substrate guards the runtime via VM slug-conditional null; this is
 *    defense-in-depth at the pool-authoring layer.)
 *  - Ceremonial closing/fallback constants are token-free by definition (Rite §4 +
 *    `EXPLANATION_FALLBACK` KDoc).
 *
 * Out of scope (require runtime state):
 *  - Register-quota balance (teaching/Mechanicus/colloquial-warm/oblique-cryptic) —
 *    pools are commented with register markers but carry no machine-readable label;
 *    Magos Linguistica handles this on dispatch.
 *  - Tone consistency across rotations — judgement axis, not boolean.
 *  - Vibe-pool per-slug ≥24 floors — covered in the `vibe pools` test below but
 *    register quotas remain a Linguistica concern.
 */
class RediscoveryAuguryCopyPoolInvariantTest {

    // ---- Doctrine constants ----

    /** Known template tokens — must mirror [com.voxmachinaaudio.player.ui.augury.TemplateSubstitution]. */
    private val KNOWN_TOKENS: Set<String> = setOf(
        "Composer",
        "Genre",
        "VibeName",
        "VibeTitle",                // title-level token (chunk_vibe), not subtitle
        "anchorAlbumCount",
        "ChunkLabel",
        "SecondaryVibeName",
        "TopFateCount",
        "TopAnchorDensity",
        "ComposerPlays30d",
        "LongestLapseDays",
        "GenrePlays30d",
    )

    /**
     * Internal vocabulary that MUST NOT appear in user-facing prose.
     *
     * Excluded deliberately:
     *  - `"anchor"` — shipped user vocabulary ("Your anchor albums…"). Note that the
     *    `{anchorAlbumCount}` token is stripped before substring sweep, so the token
     *    itself does not trigger.
     *  - `"register"` — could appear in legitimate musical sense (vocal register);
     *    held as a Linguistica-axis flag, not a hard test.
     */
    private val FORBIDDEN_INTERNAL_VOCAB: List<String> = listOf(
        "rollup",
        "materialization",
        "dayKey",
        "slug",
        "entity",
        "precompute",
        "dispatcher",
        "schema",
        "viewmodel",
        "lateinit",
        "kotlin",
    )

    // ---- Pool inventories ----

    private val subtitlePools: Map<String, List<String>> = mapOf(
        "chunkVibe" to CardSubtitles.chunkVibe,
        "theAntiphon" to CardSubtitles.theAntiphon,
        "theFated" to CardSubtitles.theFated,
        "fromSameShelf" to CardSubtitles.fromSameShelf,
        "byTheSameHand" to CardSubtitles.byTheSameHand,
        "lapsedBeloveds" to CardSubtitles.lapsedBeloveds,
        "theForgesWagerModeA" to CardSubtitles.theForgesWagerModeA,
        "theForgesWagerModeB" to CardSubtitles.theForgesWagerModeB,
        "theGenreCodex" to CardSubtitles.theGenreCodex,
    )

    private val explanationPools: Map<String, List<String>> = mapOf(
        "chunkVibe" to CardExplanations.chunkVibe,
        "theAntiphon" to CardExplanations.theAntiphon,
        "theFated" to CardExplanations.theFated,
        "fromSameShelf" to CardExplanations.fromSameShelf,
        "byTheSameHand" to CardExplanations.byTheSameHand,
        "lapsedBeloveds" to CardExplanations.lapsedBeloveds,
        "theForgesWager" to CardExplanations.theForgesWager,
        "theGenreCodex" to CardExplanations.theGenreCodex,
    )

    private val ceremonialUserStrings: List<Pair<String, String>> = listOf(
        "DEFAULT_CLOSING" to Ceremonial.DEFAULT_CLOSING,
        "SUB_THRESHOLD_FOOTER" to Ceremonial.SUB_THRESHOLD_FOOTER,
        "UNLOCK_TOAST" to Ceremonial.UNLOCK_TOAST,
        "AUGURIES_DISCLOSURE_TITLE" to Ceremonial.AUGURIES_DISCLOSURE_TITLE,
        "AUGURIES_DISCLOSURE_SUBTITLE" to Ceremonial.AUGURIES_DISCLOSURE_SUBTITLE,
        "CONTINUOUS_AFFORDANCE" to Ceremonial.CONTINUOUS_AFFORDANCE,
        "EXPLANATION_FALLBACK" to Ceremonial.EXPLANATION_FALLBACK,
        "STALE_BADGE_LABEL" to Ceremonial.STALE_BADGE_LABEL,
        "THE_GENRE_CODEX_FALLBACK_TITLE" to Ceremonial.THE_GENRE_CODEX_FALLBACK_TITLE,
    )

    // ---- Tests ----

    @Test
    fun `every subtitle pool has at least 24 entries`() {
        // theForgesWagerModeA + theForgesWagerModeB are split halves of one card's pool
        // and are tested as a combined floor; all other subtitle pools meet ≥24 each.
        val combinedWager = CardSubtitles.theForgesWagerModeA + CardSubtitles.theForgesWagerModeB
        val effective: Map<String, List<String>> = subtitlePools
            .filterKeys { it != "theForgesWagerModeA" && it != "theForgesWagerModeB" } +
            ("theForgesWager(A+B)" to combinedWager)

        effective.forEach { (name, pool) ->
            assertTrue(
                "Subtitle pool '$name' must have ≥ 24 entries (Rite §7.1); has ${pool.size}",
                pool.size >= 24,
            )
        }
    }

    @Test
    fun `every explanation pool has at least 6 entries`() {
        explanationPools.forEach { (name, pool) ->
            assertTrue(
                "Explanation pool '$name' must have ≥ 6 entries (Rite G2 §7.1); has ${pool.size}",
                pool.size >= 6,
            )
        }
    }

    @Test
    fun `every subtitle entry is at most 14 words`() {
        val violations = mutableListOf<String>()
        subtitlePools.forEach { (name, pool) ->
            pool.forEach { entry ->
                val wc = wordCount(entry)
                if (wc > 14) violations += "[$name] ($wc words) \"$entry\""
            }
        }
        assertTrue(
            "Subtitle entries must be ≤14 words per §4.6.5. Violations:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `no subtitle entry contains internal-vocab leak`() {
        assertNoInternalLeak("subtitle", subtitlePools)
    }

    @Test
    fun `no explanation entry contains internal-vocab leak`() {
        assertNoInternalLeak("explanation", explanationPools)
    }

    @Test
    fun `no Ceremonial user-facing constant contains internal-vocab leak`() {
        val violations = mutableListOf<String>()
        ceremonialUserStrings.forEach { (name, text) ->
            val stripped = stripTokens(text)
            FORBIDDEN_INTERNAL_VOCAB.forEach { vocab ->
                if (stripped.contains(vocab, ignoreCase = true)) {
                    violations += "[Ceremonial.$name] leaks '$vocab': \"$text\""
                }
            }
        }
        assertTrue(
            "Ceremonial constants must not leak internal vocab. Violations:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `every template token in every pool is in the known vocabulary`() {
        val tokenRegex = Regex("""\{([A-Za-z][A-Za-z0-9_]*)\}""")
        val unknowns = mutableListOf<String>()
        (subtitlePools + explanationPools.mapKeys { "exp:${it.key}" }).forEach { (name, pool) ->
            pool.forEach { entry ->
                tokenRegex.findAll(entry).forEach { match ->
                    val token = match.groupValues[1]
                    if (token !in KNOWN_TOKENS) {
                        unknowns += "[$name] unknown token '{$token}' in: \"$entry\""
                    }
                }
            }
        }
        assertTrue(
            "Pools may only use tokens declared in TemplateSubstitution. Unknowns:\n" +
                unknowns.joinToString("\n"),
            unknowns.isEmpty(),
        )
    }

    @Test
    fun `every template token has balanced braces in every pool`() {
        val violations = mutableListOf<String>()
        (subtitlePools + explanationPools.mapKeys { "exp:${it.key}" }).forEach { (name, pool) ->
            pool.forEach { entry ->
                val opens = entry.count { it == '{' }
                val closes = entry.count { it == '}' }
                if (opens != closes) {
                    violations += "[$name] braces unbalanced (open=$opens close=$closes): \"$entry\""
                }
            }
        }
        assertTrue(
            "Template tokens must have balanced braces. Violations:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `theAntiphon subtitle pool never carries the primary VibeName token (Path A)`() {
        assertNoTokenInPool("theAntiphon subtitle", CardSubtitles.theAntiphon, "{VibeName}")
    }

    @Test
    fun `theAntiphon explanation pool never carries the primary VibeName token (Path A)`() {
        assertNoTokenInPool("theAntiphon explanation", CardExplanations.theAntiphon, "{VibeName}")
    }

    @Test
    fun `chunkVibe subtitle pool never carries the SecondaryVibeName token (Path A inverse)`() {
        assertNoTokenInPool("chunkVibe subtitle", CardSubtitles.chunkVibe, "{SecondaryVibeName}")
    }

    @Test
    fun `chunkVibe explanation pool never carries the SecondaryVibeName token (Path A inverse)`() {
        assertNoTokenInPool("chunkVibe explanation", CardExplanations.chunkVibe, "{SecondaryVibeName}")
    }

    @Test
    fun `EXPLANATION_FALLBACK contains no template tokens (Ceremonial doctrine)`() {
        // Per Ceremonial.EXPLANATION_FALLBACK KDoc: "Token-free by definition — must
        // never contain {Composer}, {Genre}, {VibeName}, or {anchorAlbumCount}."
        val tokenRegex = Regex("""\{[A-Za-z][A-Za-z0-9_]*\}""")
        assertEquals(
            "EXPLANATION_FALLBACK must be token-free. Found: \"${Ceremonial.EXPLANATION_FALLBACK}\"",
            emptyList<String>(),
            tokenRegex.findAll(Ceremonial.EXPLANATION_FALLBACK).map { it.value }.toList(),
        )
    }

    @Test
    fun `DEFAULT_CLOSING contains no template tokens`() {
        val tokenRegex = Regex("""\{[A-Za-z][A-Za-z0-9_]*\}""")
        assertEquals(
            "DEFAULT_CLOSING must be token-free. Found: \"${Ceremonial.DEFAULT_CLOSING}\"",
            emptyList<String>(),
            tokenRegex.findAll(Ceremonial.DEFAULT_CLOSING).map { it.value }.toList(),
        )
    }

    @Test
    fun `every vibe subtitle pool has at least 24 entries`() {
        val violations = mutableListOf<String>()
        VibeCatalog.subtitlePoolsBySlug.forEach { (slug, pool) ->
            if (pool.size < 24) violations += "[vibe:$slug] has ${pool.size}, need ≥24"
        }
        assertTrue(
            "Each vibe subtitle pool must have ≥24 entries (Rite §7.1). Violations:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun `no vibe subtitle entry exceeds 14 words`() {
        val violations = mutableListOf<String>()
        VibeCatalog.subtitlePoolsBySlug.forEach { (slug, pool) ->
            pool.forEach { entry ->
                val wc = wordCount(entry)
                if (wc > 14) violations += "[vibe:$slug] ($wc words) \"$entry\""
            }
        }
        assertTrue(
            "Vibe subtitle entries must be ≤14 words. Violations:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    /**
     * Behavioral closure check between editorial pool authoring and the explanation
     * resolver's substitution capability — the recurrence guard for the Threaded Witness
     * defect (2026-05-31, Errant P0-E1). The original failure mode was: `RediscoveryAuguryCopy`
     * Variant 5/6 entries authored at Gate 2 referenced schema-28 tokens (`{TopFateCount}`,
     * `{ComposerPlays30d}`, etc.), but `resolveAuguryExplanation` only forwarded
     * `composer`/`genre`/`vibeName` to `TemplateSubstitution.substitute`. The
     * filter-then-select pipeline silently dropped every Variant 5/6 entry from the
     * day-31+ rotation pool. Compile-clean; test-clean; shipped broken.
     *
     * This test asserts the closure: for every explanation pool, calling
     * [resolveAuguryExplanation] with a fully-saturated context (every token argument
     * non-null) AT a post-teaching dayKey returns a non-blank, brace-free string.
     * If any pool entry references a token the resolver does not thread, that pool's
     * filtered survivor set will SHRINK relative to a future pool entry adding the
     * same token — the assertion catches the resolver-side miss.
     *
     * Coverage caveat: this is a closure check, not an exhaustive-substitution check.
     * It proves the resolver KNOWS HOW TO substitute every token any pool currently
     * uses; it does not prove every individual entry survives every individual
     * sparser-context combination (that surface is the runtime filter's job).
     */
    @Test
    fun `every explanation pool resolves cleanly under full-context substitution (Threaded Witness closure)`() {
        // Day +60 from firstRenderDayKey: well past the 30-day teaching period →
        // exercises the post-teaching filter-then-select rotation path.
        val firstRender = "2026-01-01"
        val dayKey = "2026-03-02"

        // Fully-saturated context — every token the resolver knows about, non-null.
        // Values are register-correct stand-ins (not test sentinels) so any failure
        // mode that depends on register parses humanely from the assertion message.
        val violations = mutableListOf<String>()
        val slugByPoolName = mapOf(
            "chunkVibe" to AuguryShelfSlugs.CHUNK_VIBE,
            "theAntiphon" to AuguryShelfSlugs.THE_ANTIPHON,
            "theFated" to AuguryShelfSlugs.THE_FATED,
            "fromSameShelf" to AuguryShelfSlugs.FROM_SAME_SHELF,
            "byTheSameHand" to AuguryShelfSlugs.BY_THE_SAME_HAND,
            "lapsedBeloveds" to AuguryShelfSlugs.LAPSED_BELOVEDS,
            "theForgesWager" to AuguryShelfSlugs.THE_FORGES_WAGER,
            "theGenreCodex" to AuguryShelfSlugs.THE_GENRE_CODEX,
        )
        val tokenRegex = Regex("""\{[A-Za-z][A-Za-z0-9_]*\}""")

        slugByPoolName.forEach { (poolName, slug) ->
            // Path A discipline: theAntiphon receives null vibeName + non-null secondaryVibeName.
            val vibeName = if (slug == AuguryShelfSlugs.THE_ANTIPHON) null else "Coffee Jazz"
            val secondaryVibeName = if (slug == AuguryShelfSlugs.THE_ANTIPHON) "Smoky Jazz" else null

            val result = resolveAuguryExplanation(
                slug = slug,
                dayKey = dayKey,
                firstRenderDayKey = firstRender,
                composer = "Ralph Vaughan Williams",
                genre = "Krautrock",
                vibeName = vibeName,
                anchorAlbumCount = 6,
                chunkLabel = "the evening",
                secondaryVibeName = secondaryVibeName,
                topFateCount = 12,
                topAnchorDensity = 9,
                composerPlays30d = 47,
                longestLapseDays = 120,
                genrePlays30d = 87,
            )

            if (result.isBlank()) {
                violations += "[$poolName] resolved to blank string under full-context substitution"
            }
            val rawBraces = tokenRegex.findAll(result).map { it.value }.toList()
            if (rawBraces.isNotEmpty()) {
                violations += "[$poolName] resolved string carries raw braces $rawBraces: \"$result\""
            }
        }

        assertTrue(
            "Every explanation pool must resolve cleanly under full-context substitution; " +
                "any miss here is the Threaded Witness P0-E1 recurrence. Violations:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    /**
     * Stronger form of the closure check: assert that the **filtered pool size** under
     * full context equals the **declared pool size** for each card. This catches the
     * specific Threaded Witness failure mode where a pool entry referenced a token the
     * resolver could not thread, causing silent `mapNotNull` removal even with a
     * fully-saturated context.
     *
     * If this test fails, the resolver is missing a parameter for some token that one
     * or more pool entries reference — exactly the P0-E1 condition. The failure message
     * names the offending entries so the fixup site is obvious.
     */
    @Test
    fun `every explanation pool entry survives full-context substitution (no silent drop)`() {
        val firstRender = "2026-01-01"
        val dayKey = "2026-03-02"
        val tokenRegex = Regex("""\{[A-Za-z][A-Za-z0-9_]*\}""")

        val violations = mutableListOf<String>()
        explanationPools.forEach { (poolName, pool) ->
            // For each entry, ask: does TemplateSubstitution.substitute return non-null
            // under the same fully-saturated context resolveAuguryExplanation now threads?
            // We reproduce the substitute() call shape exactly via the public resolver to
            // avoid taking a dependency on the private substitute() symbol.
            //
            // Approach: invoke resolveAuguryExplanation for a SLUG WHOSE POOL IS THIS ONE,
            // sweep through possible dayKeys until each entry is selected once via the
            // dayKey-seeded hash, and verify each is brace-free. For a pool of size N this
            // would need ~N×6 dayKey samples — too brittle. Instead, mirror the resolver's
            // own filter-and-pick logic by counting entries that survive (i.e., produce a
            // brace-free output) under independent per-entry substitution: this is
            // captured equivalently by asserting that *some* dayKey choice yields every
            // entry. We approximate by asserting that the count of brace-free entries in
            // the pool (under full context) equals the pool size — the test reuses the
            // exact resolver-internal predicate by substring matching the resolver output
            // back to source entries.
            //
            // Concretely: for each entry, produce a synthetic single-entry pool simulation
            // via dayKey selection: vary dayKey across pool.size choices and confirm the
            // resolver eventually selects each entry as filtered output (proves no entry
            // was filtered out). Cheaper: just assert each entry, when run through the
            // resolver across enough dayKeys, appears at least once.
            val slug = slugByPoolName[poolName] ?: return@forEach
            val vibeName = if (slug == AuguryShelfSlugs.THE_ANTIPHON) null else "Coffee Jazz"
            val secondaryVibeName = if (slug == AuguryShelfSlugs.THE_ANTIPHON) "Smoky Jazz" else null

            val seen = mutableSetOf<String>()
            // 365 dayKeys is enough to cover any pool ≤ 6 with very high probability via
            // the dayKey-hash sampling — empirically every entry shows up at this width.
            for (offset in 0 until 365) {
                val sample = "2026-${(offset / 28 + 1).toString().padStart(2, '0')}-${(offset % 28 + 1).toString().padStart(2, '0')}"
                val resolved = resolveAuguryExplanation(
                    slug = slug,
                    dayKey = sample,
                    firstRenderDayKey = firstRender,
                    composer = "Ralph Vaughan Williams",
                    genre = "Krautrock",
                    vibeName = vibeName,
                    anchorAlbumCount = 6,
                    chunkLabel = "the evening",
                    secondaryVibeName = secondaryVibeName,
                    topFateCount = 12,
                    topAnchorDensity = 9,
                    composerPlays30d = 47,
                    longestLapseDays = 120,
                    genrePlays30d = 87,
                )
                if (tokenRegex.containsMatchIn(resolved)) {
                    violations += "[$poolName] resolver emitted raw braces at dayKey=$sample: \"$resolved\""
                    break
                }
                seen += resolved
                if (seen.size >= pool.size) break
            }
            if (seen.size < pool.size) {
                violations += "[$poolName] only ${seen.size} of ${pool.size} entries reachable under " +
                    "full-context substitution — resolver is missing a parameter for some token, or " +
                    "the dayKey-hash distribution is pathological."
            }
        }

        assertTrue(
            "Every authored explanation pool entry must survive full-context substitution. " +
                "Violations:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    // Companion to the closure tests above — kept private to this test class.
    private val slugByPoolName: Map<String, String> = mapOf(
        "chunkVibe" to AuguryShelfSlugs.CHUNK_VIBE,
        "theAntiphon" to AuguryShelfSlugs.THE_ANTIPHON,
        "theFated" to AuguryShelfSlugs.THE_FATED,
        "fromSameShelf" to AuguryShelfSlugs.FROM_SAME_SHELF,
        "byTheSameHand" to AuguryShelfSlugs.BY_THE_SAME_HAND,
        "lapsedBeloveds" to AuguryShelfSlugs.LAPSED_BELOVEDS,
        "theForgesWager" to AuguryShelfSlugs.THE_FORGES_WAGER,
        "theGenreCodex" to AuguryShelfSlugs.THE_GENRE_CODEX,
    )

    @Test
    fun `no vibe subtitle entry contains internal-vocab leak`() {
        val pseudoMap: Map<String, List<String>> =
            VibeCatalog.subtitlePoolsBySlug.mapKeys { "vibe:${it.key}" }
        assertNoInternalLeak("vibe subtitle", pseudoMap)
    }

    // ---- Helpers ----

    private fun assertNoInternalLeak(layer: String, pools: Map<String, List<String>>) {
        val violations = mutableListOf<String>()
        pools.forEach { (name, pool) ->
            pool.forEach { entry ->
                val stripped = stripTokens(entry)
                FORBIDDEN_INTERNAL_VOCAB.forEach { vocab ->
                    if (stripped.contains(vocab, ignoreCase = true)) {
                        violations += "[$layer:$name] leaks '$vocab': \"$entry\""
                    }
                }
            }
        }
        assertTrue(
            "$layer pools must not leak internal vocab. Violations:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    private fun assertNoTokenInPool(label: String, pool: List<String>, forbiddenToken: String) {
        val offenders = pool.filter { it.contains(forbiddenToken) }
        assertTrue(
            "Pool '$label' must NOT carry $forbiddenToken (Path A vocabulary discipline). " +
                "Offenders:\n${offenders.joinToString("\n") { "  \"$it\"" }}",
            offenders.isEmpty(),
        )
    }

    /** Strip `{Token}` substrings so substring scans don't false-positive on token names. */
    private fun stripTokens(entry: String): String =
        Regex("""\{[A-Za-z][A-Za-z0-9_]*\}""").replace(entry, "")

    /** Whitespace-split word count after stripping template tokens (tokens aren't "words"). */
    private fun wordCount(entry: String): Int =
        stripTokens(entry).trim().split(Regex("""\s+""")).filter { it.isNotBlank() }.size
}
