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

import com.voxmachinaaudio.player.data.rediscovery.Chunk
import com.voxmachinaaudio.player.data.rediscovery.vibe.AxisWeights
import com.voxmachinaaudio.player.data.rediscovery.vibe.BaseGenreFamily
import com.voxmachinaaudio.player.data.rediscovery.vibe.KeyCluster
import com.voxmachinaaudio.player.data.rediscovery.vibe.Vibe
import com.voxmachinaaudio.player.data.rediscovery.vibe.VibeDetector
import com.voxmachinaaudio.player.data.rediscovery.vibe.VibeKind

/**
 * All editorial content for the Rediscovery Augury surface.
 *
 * ALL editorial content lives in this dedicated copy module,
 * NEVER inline in engine code. Engine code references typed accessors only (e.g.
 * RediscoveryAuguryCopy.Ceremonial.DEFAULT_CLOSING). EngineInlineStringTest enforces
 * this via regex sweep of the engine package excluding this subpackage.
 *
 * Editorial discipline:
 *  - Recognition tone; ≤14 words per subtitle; no gamification; no "you" as accusation;
 *    no second-person plural; ≥24 variants per subtitle pool; ≥6 per explanation pool.
 *  - Register mix: ~6 teaching + 3 ceremonial (HARD CAP — absolute across pool) +
 *    ≥7 colloquial-warm + ≥7 oblique-cryptic per ≥24-variant pool.
 */
public object RediscoveryAuguryCopy {

    /**
     * Ceremonial constants. They are referenced by engine/UI code via typed accessor — never inlined.
     */
    public object Ceremonial {
        /** Closing line — every card, every render. Never modified, never rotated. */
        public const val DEFAULT_CLOSING: String =
            "The Engine presents a curation of candidates for consideration."

        /** Pre-threshold footer below BitPerfectCard. */
        public const val SUB_THRESHOLD_FOOTER: String =
            "The Engine watches as you listen. New rites unlock with time."

        /** Toast text on threshold crossing. */
        public const val UNLOCK_TOAST: String =
            "The Engine has watched enough. The Augury is open."

        /** Disclosure-card title for the Auguries containment row. */
        public const val AUGURIES_DISCLOSURE_TITLE: String = "The Auguries"

        /** Disclosure-card subtitle — single canonical Forge-authored greeting. */
        public const val AUGURIES_DISCLOSURE_SUBTITLE: String =
            "The Forge's selections, tailored in accordance with your taste and histories."

        /** Continuous affordance text — fires when materialized set is 100% uniform spec. */
        public const val CONTINUOUS_AFFORDANCE: String = "One spec, edge to edge."

        // All user-visible card titles live here per the editorial-separation rule.
        // chunk_vibe title is resolved dynamically from the matched vibe slug (no static constant).
        // the_antiphon title already declared as THE_ANTIPHON_TITLE above.

        /** Fallback title for chunk_vibe when the matched vibe slug is not yet in the catalog. */
        public const val CHUNK_VIBE_TITLE_PLACEHOLDER: String = "Tonight's Sound"

        public const val THE_FATED_TITLE: String = "The Fated"
        public const val FROM_SAME_SHELF_TITLE: String = "From the Same Shelf"
        /** Prefix for by_the_same_hand; ViewModel appends ": {Composer}" when composer is known. */
        public const val BY_THE_SAME_HAND_TITLE: String = "By the Same Hand"
        public const val LAPSED_BELOVEDS_TITLE: String = "Lapsed Beloveds"
        public const val THE_FORGES_WAGER_TITLE: String = "The Forge's Wager"
        /** Template prefix for the_genre_codex; ViewModel appends genre then [THE_GENRE_CODEX_TITLE_SUFFIX]. */
        public const val THE_GENRE_CODEX_TITLE_PREFIX: String = "The "

        /** Suffix appended to genre name for the_genre_codex title. */
        public const val THE_GENRE_CODEX_TITLE_SUFFIX: String = " Codex"

        /**
         * Terminal fallback for CanonicalGenreFallback when no canonical entry matches
         * and the verbatim string fails the length/delimiter test ("Music" is not an engine-invented name).
         *
         * Lives here: all user-facing strings live in the copy module.
         */
        public const val GENRE_TERMINAL_FALLBACK: String = "Music"

        /**
         * Stale-card badge label rendered when [AuguryCardRenderState.isStale] is true.
         *
         * Displayed via MarkerPill. Extracted from inline string for editorial separation.
         */
        public const val STALE_BADGE_LABEL: String = "Engine reading"

        /**
         * Static fallback title for the_genre_codex when [AuguryShelfViewModel.resolveTitle]
         * receives a null [genreForTitle].
         *
         * Do not assemble the fallback as
         *   THE_GENRE_CODEX_TITLE_PREFIX + GENRE_TERMINAL_FALLBACK + THE_GENRE_CODEX_TITLE_SUFFIX
         *   = "The " + "Music" + " Codex" = "The Music Codex":
         * GENRE_TERMINAL_FALLBACK is a CanonicalGenreFallback classification constant, not a
         * card-title fallback. The correct static fallback is "The Genre Codex".
         *
         * Lives in [Ceremonial] per the editorial-separation rule.
         */
        public const val THE_GENRE_CODEX_FALLBACK_TITLE: String = "The Genre Codex"

        /**
         * Ceremonial explanation fallback — returned by [AuguryExplanationResolver] when the
         * filtered explanation pool is empty (all entries contain unresolvable tokens) or when
         * the teaching-period variant 0 contains an unresolvable token.
         *
         * Token-free by definition — must never contain `{Composer}`, `{Genre}`, `{VibeName}`,
         * or `{anchorAlbumCount}`. Closing-line voice register.
         *
         * Lives in [Ceremonial] per the editorial-separation rule; engine code references
         * via typed accessor only.
         */
        public const val EXPLANATION_FALLBACK: String =
            "The Engine offers what you keep returning to."

        /**
         * Static title for the_antiphon card.
         *
         * Unlike chunk_vibe (which uses a "{VibeTitle}" sentinel substituted at render time),
         * the_antiphon's title is stable and does not encode the secondary vibe name at the
         * rule level. The render layer interpolates vibe information via subtitle pools.
         *
         * Lives here per the editorial-separation rule.
         */
        public const val THE_ANTIPHON_TITLE: String = "The Antiphon"

        /**
         * Editorial chunk label for the `{ChunkLabel}` token. Maps the five chunk-name vocabulary
         * (`DAWN` / `MORNING` / `DAY` / `EVENING` / `LATE`) to an
         * editorial-acceptable phrase. Returns null for anything outside the 5-key set —
         * in particular the empty-string `CHUNK_SENTINEL_DAILY` carried by DAILY rows
         * (`ShelfMaterializationEntity.chunk = ""`). A null return causes
         * [com.voxmachinaaudio.player.ui.augury.TemplateSubstitution] to filter pool
         * entries carrying `{ChunkLabel}` out of the candidate set per its null-on-unresolved
         * contract.
         *
         * Explicit `when` over the 5 keys with `else -> null`.
         * Do NOT introduce an exhaustive fallback string — DAILY rows must filter out
         * `{ChunkLabel}`-bearing entries, not render a generic phrase.
         *
         * Editorial placeholders (exact wording not pinned).
         */
        public fun chunkLabelFor(chunk: String): String? = when (chunk) {
            "DAWN" -> "these dawn hours"
            "MORNING" -> "the morning's first hours"
            "DAY" -> "this afternoon"
            "EVENING" -> "the evening"
            "LATE" -> "these late hours"
            else -> null
        }
    }

    /**
     * Card subtitle pools.
     *
     * Each list must contain ≥24 variants per pool.
     * The engine selects via dayKey-seeded index:
     *   subtitleIdx = (dayKey.hashCode() + slug.hashCode() + "subtitle".hashCode())
     *                 and Int.MAX_VALUE % subtitlePool.size
     * (per-surface salt).
     */
    public object CardSubtitles {
        public val chunkVibe: List<String> = listOf(
            // Teaching — 4 variants
            "Right now, {VibeName} claims the hours.",
            "{VibeName} suits these hours.",
            "In these hours, your shelf turns to {VibeName}.",
            "This hour wants {VibeName}.",
            // Ceremonial — 3 variants (HARD CAP)
            "The Engine observes: {VibeName} resonates.",
            "Vibe designation: {VibeName}, affirmed.",
            "In these canonical hours: {VibeName}.",
            // Colloquial-warm — 5 variants
            "{VibeName} is the sound right now.",
            "Deep in {VibeName} this moment.",
            "The {VibeName} hours.",
            "{VibeName} tonight.",
            "When {VibeName} is the answer.",
            // Oblique-cryptic — 4 variants
            "The hour wears {VibeName}.",
            "This listening: {VibeName}.",
            "{VibeName} — your hour-marker, the shape drawn.",
            "The texture of this stretch: {VibeName}.",
            // 2 use {ChunkLabel} + {VibeName}; 6 use {VibeName} alone.
            // Teaching (2)
            "{ChunkLabel}, and the sound becomes {VibeName}.",
            "What the hour suits: {VibeName}.",
            // Colloquial-warm (3)
            "{VibeName} is what these {ChunkLabel} hold.",
            "Lean into {VibeName}.",
            "{VibeName} suits the hour you are in.",
            // Oblique-cryptic (3)
            "{VibeName} — what these rooms answer to.",
            "The light has changed; {VibeName} arrives.",
            "{VibeName} fills the hour without asking.",
        )

        // theAntiphon pool.
        // Path A vocabulary discipline: NEVER {VibeName}. {SecondaryVibeName} and
        // {ChunkLabel} are the allowed tokens. Substrate guard enforces null; this
        // pool's discipline is defense-in-depth.
        //
        // Coexistence math (sums to 24 exactly):
        //   10 entries use {SecondaryVibeName} ONLY
        //    2 entries use {ChunkLabel} ONLY
        //    4 entries use BOTH {ChunkLabel} + {SecondaryVibeName}
        //    8 entries use NEITHER (address bimodality generically)
        //
        // Register quotas across all 24 (ceremonial HARD CAP 3):
        //   ~6 teaching + 3 ceremonial + ~7 colloquial-warm + ~8 oblique-cryptic.
        public val theAntiphon: List<String> = listOf(
            // ---- NEITHER (8 entries; structural-commentary voice) ----
            // Teaching — generic
            "Two moods alternate in rotation.",
            "Listening splits two ways.",
            // Ceremonial — 3 variants (HARD CAP across the full pool)
            "Antiphonal duality confirmed by Engine observation.",
            "Two frequencies maintain equal standing.",
            "The secondary resonance, rendered manifest.",
            // Colloquial-warm — generic
            "A backup mood holds steady.",
            // Oblique-cryptic — generic
            "Parallel threads in the same rope.",
            "Two doors, both open.",
            // ---- {SecondaryVibeName} ONLY (10 entries — named-vibe register) ----
            // Teaching
            "Beneath the first mood, {SecondaryVibeName} runs steady.",
            "When the day-sound shifts, {SecondaryVibeName} answers.",
            "{SecondaryVibeName} carries the second pulse.",
            // Colloquial-warm
            "{SecondaryVibeName} is the second favorite.",
            "Underneath, {SecondaryVibeName} waits its turn.",
            "{SecondaryVibeName} holds equal hours.",
            "If the first mood goes quiet, {SecondaryVibeName} is there.",
            // Oblique-cryptic
            "The countermelody: {SecondaryVibeName}.",
            "{SecondaryVibeName} — the second door, open.",
            "{SecondaryVibeName} sings underneath the dominant line.",
            // ---- {ChunkLabel} ONLY (2 entries) ----
            "The bimodal shape of {ChunkLabel}.",
            "Across {ChunkLabel}, two moods compete for the room.",
            // ---- BOTH {ChunkLabel} + {SecondaryVibeName} (4 entries) ----
            // Teaching
            "Across {ChunkLabel}, {SecondaryVibeName} holds the second seat.",
            // Colloquial-warm
            "In {ChunkLabel}, {SecondaryVibeName} waits beneath.",
            // Oblique-cryptic
            "{ChunkLabel} — the second voice, {SecondaryVibeName}.",
            "When the {ChunkLabel} pull shifts, {SecondaryVibeName} answers.",
        )

        public val theFated: List<String> = listOf(
            // Teaching — 4 variants
            "Two attempts, then this track held.",
            "After passing twice, stopped here.",
            "What broke the pattern of skips.",
            "The one that caught the ear.",
            // Ceremonial — 3 variants
            "Survival signature: tracks chosen post-rejection.",
            "The fated candidate subset, curated.",
            "Terminal selection state following initial bypass.",
            // Colloquial-warm — 5 variants
            "This track held.",
            "The track that earned the stay.",
            "What finally landed.",
            "Persistence rendered as music.",
            "When the skip stopped.",
            // Oblique-cryptic — 4 variants
            "The third time's evidence.",
            "Survival written in listening.",
            "What stopped the restlessness.",
            "The track that halted motion.",
            // 3 of 8 carry {TopFateCount} (count-bearing; recognition-without-accusation).
            // Teaching (2)
            // Pre-authored anchor — count-bearing #1
            "Across your library, the deepest survival has been {TopFateCount} attempts. These are among the fated.",
            "Some tracks were refused before they were kept.",
            // Colloquial-warm (3)
            "Survival has a number, and the deepest is {TopFateCount}.", // count-bearing #2
            "The shelf holds tracks that came back after passing.",
            "These were skipped, then chosen.",
            // Oblique-cryptic (3)
            "{TopFateCount} refusals, then consent.", // count-bearing #3
            "Survival without statistics — but with witnesses.",
            "What returns after being set aside.",
        )

        public val fromSameShelf: List<String> = listOf(
            "Six albums hold your rotation. Here's what else they contain.",
            "The tracks replayed — and the ones beside them.",
            "These albums hold more. Explore their other rooms.",
            "The shelf remembers the albums favored here.",
            "The Engine has counted the returns.",
            "Adjacent to what holds. From the same shelves.",
            "These anchor returning listeners. There is more there.",
            "Album-siblings of the tracks that claimed ears.",
            "The records worn in. Sides that aren't.",
            "Beside the songs that captured stay.",
            "{anchorAlbumCount} albums hold fast. Here's what else lives there.",
            "Neighbors of the albums that keep listeners.",
            "Same spines, different grooves.",
            "What lives next to the keepers.",
            "The deeper shelves of what holds the ear.",
            "Unplayed siblings of albums that anchor.",
            // {TopAnchorDensity} in 4 entries; 2 of those also carry {anchorAlbumCount} (both-counts-in-line).
            // Teaching (2)
            "{anchorAlbumCount} albums hold rotation; the densest carries {TopAnchorDensity} anchor tracks.", // BOTH #1
            "The densest album carries {TopAnchorDensity} keepers. Here's the rest of the shelf.", // {TopAnchorDensity} only #1
            // Colloquial-warm (3)
            "One album alone holds {TopAnchorDensity} of your keepers. Same shelf, more.", // {TopAnchorDensity} only #2
            "Albums worn in. Sides yet untouched.",
            "The records replayed — beside the ones that wait.",
            // Oblique-cryptic (3)
            "The densest spine, {TopAnchorDensity}-deep, and {anchorAlbumCount} more beside.", // BOTH #2
            "The shelf remembers more than the play history.",
            "Anchor and adjacency: the same room, different doors.",
        )

        public val byTheSameHand: List<String> = listOf(
            // Teaching — 4 variants
            "{Composer} shapes recent listening.",
            "One hand wrote what claimed ears.",
            "{Composer} — the current maker.",
            "This composer claims these hours.",
            // Ceremonial — 3 variants
            "Authorial signature confirmed; further instances obtained.",
            "{Composer}: hand-witnessed across listening history.",
            "Maker continuity affirmed; additional works in catalogue.",
            // Colloquial-warm — 5 variants
            "{Composer} appeals to listening here. Here's more.",
            "{Composer} has been the answer. Still is.",
            "If {Composer} resonates, try this.",
            "{Composer} claims attention. Has this been heard?",
            "The same hand, different work.",
            // Oblique-cryptic — 4 variants
            "{Composer}'s fingerprint runs deeper.",
            "Where one voice leads, it continues.",
            "The maker extends; the listening follows.",
            "From the same hand, a path not yet walked.",
            // {Composer} appears in all 24 (existing discipline). {ComposerPlays30d} in 3 of 24;
            // all 3 also carry {Composer} (count needs named hand).
            // Trap: recognition-without-accusation — "{Composer} has claimed" not "you've played".
            // Teaching (2)
            "{Composer} has claimed {ComposerPlays30d} of your last-month plays. Other works wait.", // count-bearing #1
            "{Composer}, the recent dominant hand. The catalog runs wider.",
            // Colloquial-warm (3)
            "{ComposerPlays30d} plays in a month, one hand: {Composer}.", // count-bearing #2
            "{Composer} keeps showing up. There is more from the same hand.",
            "The hand of {Composer} extends further than the rotation.",
            // Oblique-cryptic (3)
            "{Composer} — {ComposerPlays30d} plays witnessed, more rooms unentered.", // count-bearing #3
            "{Composer}'s unwalked corridors.",
            "Where {Composer} has been heard, more of {Composer} waits.",
        )

        public val lapsedBeloveds: List<String> = listOf(
            "Some old loves have been waiting.",
            "The Engine has counted the silence.",
            "Played before. The shelf remembers.",
            "Lapsed favorites, due back.",
            "The Engine notes a pattern of return cycles.",
            "Familiar but distant.",
            "Once-loved, now quiet.",
            "Worth revisiting.",
            "These were near at hand. Then they weren't.",
            "Old habits, freshly remembered.",
            "The longest quiets among keepers.",
            "Tracks that time forgot to play.",
            "The shelf's patient waits.",
            "Affection in standby.",
            "Reunion music — songs that held before.",
            "When love gets quiet, not gone.",
            // {LongestLapseDays} in 5 of 24 (the card's anchor enrichment is duration).
            // Rendered numerically (lapses ≥30 by predicate floor).
            // Teaching (2)
            // Pre-authored anchor — count-bearing #1
            "The longest quiet here is {LongestLapseDays} days. Old loves, due back.",
            "{LongestLapseDays} days at the top — these were once close.", // count-bearing #2
            // Colloquial-warm (3)
            "{LongestLapseDays} days of quiet on this one.", // count-bearing #3 — shelf-property framing
            "Some songs slipped out of rotation. Time to bring them back.",
            "The longest gap on the shelf: {LongestLapseDays} days.", // count-bearing #4
            // Oblique-cryptic (3)
            "Silence, measured: {LongestLapseDays} days at the top.", // count-bearing #5
            "Distant favorites, ranked by depth of quiet.",
            "What the shelf set down, the shelf still remembers.",
        )

        // Mode A/B accessor split. The renderer accesses theForgesWagerModeA or theForgesWagerModeB directly;
        // no offset-by-mode arithmetic in engine code.

        /** Mode A (same composer, different genre). */
        public val theForgesWagerModeA: List<String> = listOf(
            // Anchor is in active-recognition form (recognition-without-accusation); the framing
            // `You've stayed with {Composer}. The hand goes elsewhere too.` violates it.
            "{Composer} has been the recent hand. It goes elsewhere too.",
            "{Composer} shifts genres; here's where.",
            "One maker, unexpected territory.",
            "{Composer} steps across the line into new sound.",
            "The familiar hand in unfamiliar rooms.",
            "{Composer} untethered from the expected.",
            "Same artist, genre-adjacent wager.",
            "What {Composer} sounds like when the rules change.",
            // Teaching
            "{Composer} steps outside the expected hand. The Forge has wagered the rooms next door.",
            // Colloquial-warm
            "{Composer} crosses into nearby territory.",
            "Known hand, less-known room: {Composer}, edge-ward.",
            // Oblique-cryptic
            "{Composer} where {Composer} is not expected.",
        )

        /**
         * Mode B (different composer, same tempo/key).
         *
         * Mode B[0] anchor uses the neutral-noun possessive "in your rotation": the "claiming you"
         * framing (`"Beside what's been claiming you — same gait, different maker."`) is
         * Mode-A-specific and is not used for Mode B.
         */
        public val theForgesWagerModeB: List<String> = listOf(
            "Beside what's been in your rotation — same gait, different maker.",
            "Unheard, but kin to what holds listening.",
            "Neighbor makers in the same tempo's groove.",
            "Not the composer, but the tempo's cousin.",
            "Same time signature; different hand.",
            "The adjacent maker at the same pace.",
            "Different voice, identical heartbeat.",
            "If this tempo claims, meet its twins.",
            // Gentle metaphors only (gait/heartbeat/pulse); never "tempo"/"BPM"/"key" raw.
            // Teaching
            "Same heartbeat, different voice. The Forge has chosen by gait.",
            // Colloquial-warm
            "Music that walks at the same pace, by other hands.",
            "Different makers, same pulse underneath.",
            // Oblique-cryptic
            "Strangers, gaited identically.",
        )

        public val theGenreCodex: List<String> = listOf(
            "The Engine has been counting. Return here.",
            "The deepest cohort, sampled.",
            "The {Genre} played — and the {Genre} unheard.",
            "The shelf is dense here.",
            "{Genre} claims this listening. The Engine has confirmed.",
            "Wide is the {Genre} shelf. Here is a turn through it.",
            "Representative and discoverable, in {Genre}.",
            "The Engine offers {Genre}, well-worn and unworn.",
            "The {Genre} cohort, with discovery seeded in.",
            "The {Genre} listening, sampled and extended.",
            "{Genre} is where attention lingers longest.",
            "The {Genre} category, well-evidenced.",
            "{Genre} keeps appearing here. More waits.",
            "Deep in {Genre}, the shelf runs wide.",
            "Known {Genre} and its hidden kin.",
            "The {Genre} canon, sampled and beyond.",
            // {Genre} in all 24 (existing discipline). {GenrePlays30d} in 4 of 24; all 4 also carry {Genre}.
            // Trap: "{Genre}, N plays last month" — NOT "You've returned N times".
            // Teaching (2)
            "{Genre}, {GenrePlays30d} plays last month. The cohort that keeps surfacing, sampled.", // count-bearing #1
            "{Genre} runs through last month's listening — {GenrePlays30d} plays in total.", // count-bearing #2
            // Colloquial-warm (3)
            "{GenrePlays30d} plays in {Genre} across the month. Here's where it goes deeper.", // count-bearing #3
            "{Genre} keeps surfacing. The shelf has more.",
            "Deeper into {Genre}, where the catalog stretches.",
            // Oblique-cryptic (3)
            "{Genre}, counted at {GenrePlays30d}. The shelf reaches farther.", // count-bearing #4
            "{Genre} repeats. {Genre} extends.",
            "What {Genre} holds beyond the played.",
        )
    }

    /**
     * Card explanation pools.
     *
     * Each list must contain ≥6 variants per pool.
     * dayKey-seeded selection (per-surface salt applies: "explanation").
     * Single-variant active first 30 days post-unlock; rotation activates day 31
     * (firstRenderDayKey gates the teaching period).
     */
    public object CardExplanations {
        public val chunkVibe: List<String> = listOf(
            // Anchor (variant 1)
            "In these hours you favor {VibeName} — the Engine has watched. Here are tracks that match, both heard and unheard.",
            // Variant 2: different angle
            "The {VibeName} signature marks your listening right now. The Engine has gathered matches across heard and unheard territory.",
            // Variant 3: process-oriented
            "Your recent hours trace a {VibeName} pattern. Here are tracks that fit, spanning what you know and what you don't.",
            // Variant 4: recognition-focused
            "{VibeName} is where your listening lives in these hours. The Engine offers candidates — some familiar, some new to you.",
            // Variant 5: shelf-centric angle
            "These hours of your shelf turn toward {VibeName}. Here are matches the Engine has gathered, some known to you, some not.",
            // Variant 6: temporal-witness angle
            "The Engine has watched {VibeName} fit this stretch of the day. The selection draws from heard and unheard alike.",
        )

        public val theAntiphon: List<String> = listOf(
            // Anchor (variant 1)
            "Two moods claim you in these hours. The Engine has counted both — here is the second.",
            // Variant 2: structural angle
            "Your listening holds two competing frequencies. Here's the secondary one, weighted equal to the first.",
            // Variant 3: temporal angle
            "When your primary mood shifts, this secondary pattern fills the space. The Engine has surfaced it.",
            // Variant 4: observational
            "The Engine notes a dual pattern in your recent hours. This is the counterpoint to your dominant listening.",
            // Variant 5: named-secondary angle (Path A — {SecondaryVibeName} allowed; NEVER {VibeName})
            "{SecondaryVibeName} runs as the second mood in your recent rotation. The Engine has surfaced matches to that thread.",
            // Variant 6: chunk-anchored bimodality angle
            "Across {ChunkLabel}, two moods hold equal claim. The Engine offers the second one, with {SecondaryVibeName} at its center.",
        )

        public val theFated: List<String> = listOf(
            // Anchor (variant 1)
            "Two were passed, then this one held. The Engine has counted the survivors.",
            // Variant 2: behavioral angle
            "Out of every attempted run, certain tracks were the ones that stayed. The Engine has marked them.",
            // Variant 3: observational
            "The Engine watched for moments when attempted tracks finally stopped you. These are the ones that won.",
            // Variant 4: subtle mechanism
            "After skipping twice, certain tracks anchored on replay. The Engine has gathered those survivors.",
            // Variant 5: library-scale angle (uses {TopFateCount} — count-bearing)
            "The deepest survival in your library has been {TopFateCount} attempts before consent. The Engine has gathered the fated.",
            // Variant 6: process angle
            "Patterns of skip-then-stay leave a signature. The Engine has read it and offers the tracks that crossed over.",
        )

        public val fromSameShelf: List<String> = listOf(
            // Anchor (variant 1)
            "Ten albums hold you. Here are tracks beside the ones you keep returning to.",
            // Variant 2: coarser framing
            "Your anchor albums contain more than the tracks you circle back to. The Engine offers deeper cuts from the same spines.",
            // Variant 3: adjacency emphasis
            "The albums that own your rotation hold untouched neighbors. Here's what else lives there.",
            // Variant 4: library-centric
            "Your keepsake albums branch wider than your replay tracks. Here are paths you haven't walked.",
            // Variant 5: density angle (uses {TopAnchorDensity} + {anchorAlbumCount})
            "Among the {anchorAlbumCount} albums that anchor your rotation, one alone carries {TopAnchorDensity} of your keepers. The Engine offers the shelf around them.",
            // Variant 6: spatial angle
            "Your anchor albums sit next to records you have not yet entered. The Engine has gathered the neighbors.",
        )

        public val byTheSameHand: List<String> = listOf(
            // Anchor (variant 1)
            "{Composer} claims your listening of late. The Engine has gathered works by the same hand you haven't yet met.",
            // Variant 2: discovery angle
            "Your rotation centers on {Composer}'s voice. These are other compositions from the same artist, unheard by you.",
            // Variant 3: catalog angle
            "{Composer}'s larger catalog spreads beyond what you've found. The Engine offers the rest of the hand.",
            // Variant 4: recognition (active voice)
            "{Composer} has held the rotation. Here are further works by the same artist waiting on your shelf.",
            // Variant 5: counted-recognition angle (uses {ComposerPlays30d}; recognition-without-accusation)
            "{Composer} has claimed {ComposerPlays30d} of your last-month plays. The Engine has gathered other works by the same hand.",
            // Variant 6: catalog-extension angle
            "Beyond what your rotation has held by {Composer}, the catalog reaches further. The Engine offers the rest.",
        )

        public val lapsedBeloveds: List<String> = listOf(
            // Anchor (variant 1)
            "These are old loves, set down for at least thirty days. The Engine ranks the longest silences first.",
            // Variant 2: reacquaintance angle
            "Tracks you once played frequently have gone quiet. The Engine surfaces those with the longest waits.",
            // Variant 3: pattern recognition (active-verb behavioral)
            "Your rotation history shows songs once played frequently, since gone quiet. Here they are, ordered by silence length.",
            // Variant 4: gentle resurrection
            "Time has passed for certain favorites. The Engine offers them back, starting with those you've missed longest.",
            // Variant 5: anchor-of-quiet angle (uses {LongestLapseDays}; numeric rendering)
            "The longest quiet on the shelf here is {LongestLapseDays} days. The Engine surfaces the deepest silences first.",
            // Variant 6: shelf-memory angle
            "The shelf has held these once, then set them down. The Engine has measured the silences and ranked them.",
        )

        public val theForgesWager: List<String> = listOf(
            // Anchor (variant 1)
            "The Engine watches what's rising in your listening. The Forge wagers these unheard tracks will fit.",
            // Variant 2: adjacency angle (paraphrase register)
            "The Forge weighs the unheard against the rising. These are its picks.",
            // Variant 3: synthesis angle
            "The tracks that have caught you shape a signature. The Engine wagers these untouched tracks share it.",
            // Variant 4: discovery angle (analytics register)
            "What's claiming your listening has a shape. The Engine offers tracks that share it.",
            // Variant 5: wager-framing angle
            "The Forge has wagered: these unheard tracks share the signature of what's been rising. Here are its picks.",
            // Variant 6: adjacency-extension angle
            "Beside the music that's been claiming your rotation, kin awaits. The Engine has gathered the closest matches.",
        )

        public val theGenreCodex: List<String> = listOf(
            // Anchor (variant 1)
            "Your top genres rotate by day. Today, {Genre} — the cohort you return to, sampled heard and unheard.",
            // Variant 2: rotation angle
            "The {Genre} category dominates your current listening phase. Here are known works and untouched candidates in that cohort.",
            // Variant 3: abundance angle
            "The {Genre} shelf is deep in your library. The Engine samples across what you've played and what remains.",
            // Variant 4: affinity angle
            "{Genre} is your listening focus today. The Engine offers the {Genre} you know, plus {Genre} waiting to be found.",
            // Variant 5: counted-cohort angle (uses {GenrePlays30d} + {Genre}; numeric rendering)
            "{Genre} has run through {GenrePlays30d} of your last-month plays. The Engine samples across the played and the unplayed in that cohort.",
            // Variant 6: rotation angle
            "Each day the Engine rotates among your deepest genres. Today is {Genre}, sampled known and unknown.",
        )
    }

    /**
     * Vibe catalog — engine Vibe descriptors and subtitle pools.
     *
     * [VibeMatcher] returns VibeMatchResult(null, null) on an empty catalog (honest absence).
     *
     * Slug constants below are the stable engine identities for the ~30 vibes at launch.
     * They exist here so the matcher can reference them without string literals in engine
     * code (EngineInlineStringTest). Title strings for these slugs live in the
     * [com.voxmachinaaudio.player.data.rediscovery.copy] package only.
     *
     * @see com.voxmachinaaudio.player.data.rediscovery.vibe.VibeMatcher
     * @see com.voxmachinaaudio.player.data.rediscovery.vibe.Vibe
     */
    public object VibeCatalog {

        // Dawn
        public const val SLUG_FIRST_LIGHT_FOLK: String = "first_light_folk"
        public const val SLUG_SUNRISE_STRINGS: String = "sunrise_strings"
        public const val SLUG_COFFEE_JAZZ: String = "coffee_jazz"
        public const val SLUG_SLOW_BURN_AMBIENT: String = "slow_burn_ambient"
        // Morning
        public const val SLUG_DRIVING_INDIE_MORNING: String = "driving_indie_morning"
        public const val SLUG_POCKET_FUNK_MORNING: String = "pocket_funk_morning"
        // Day
        public const val SLUG_HIGHWAY_ROCK: String = "highway_rock"
        public const val SLUG_THE_MOTORIK: String = "the_motorik"
        public const val SLUG_POCKET_FUNK_DAY: String = "pocket_funk_day"
        public const val SLUG_DRIVING_INDIE_DAY: String = "driving_indie_day"
        // Evening
        public const val SLUG_SMOKY_JAZZ: String = "smoky_jazz"
        public const val SLUG_THE_LONESOME_HOUR: String = "the_lonesome_hour"
        public const val SLUG_THE_SLOW_HEAT: String = "the_slow_heat"
        public const val SLUG_DIM_ROOM_ELECTRONIC: String = "dim_room_electronic"
        // Late
        public const val SLUG_LATE_NIGHT_LOFI: String = "late_night_lofi"
        public const val SLUG_COLD_SYNTHWAVE: String = "cold_synthwave"
        public const val SLUG_THE_BLACK_HOUR: String = "the_black_hour"
        // Cross-chunk
        public const val SLUG_THE_LIBRARY_HOUR: String = "the_library_hour"
        public const val SLUG_HI_FI_DEVOTIONAL: String = "hi_fi_devotional"

        // Jazz family
        public const val SLUG_MIDDAY_JAZZ: String = "midday_jazz"
        public const val SLUG_LATE_JAZZ: String = "late_jazz"
        // Indie rock family
        public const val SLUG_EVENING_INDIE: String = "evening_indie"
        public const val SLUG_LATE_INDIE: String = "late_indie"
        // Classical family
        public const val SLUG_MORNING_CLASSICAL: String = "morning_classical"
        public const val SLUG_AFTERNOON_CLASSICAL: String = "afternoon_classical"
        public const val SLUG_EVENING_CLASSICAL: String = "evening_classical"
        // Electronic family
        public const val SLUG_MORNING_ELECTRONIC: String = "morning_electronic"
        public const val SLUG_DAYTIME_ELECTRONIC: String = "daytime_electronic"
        public const val SLUG_LATE_ELECTRONIC: String = "late_electronic"
        // Metal family
        public const val SLUG_MORNING_METAL: String = "morning_metal"
        public const val SLUG_DAYTIME_METAL: String = "daytime_metal"
        public const val SLUG_EVENING_METAL: String = "evening_metal"
        public const val SLUG_LATE_METAL: String = "late_metal"
        // Folk family
        public const val SLUG_AFTERNOON_FOLK: String = "afternoon_folk"
        public const val SLUG_EVENING_FOLK: String = "evening_folk"
        public const val SLUG_LATE_FOLK: String = "late_folk"
        // Funk family
        public const val SLUG_EVENING_FUNK: String = "evening_funk"
        public const val SLUG_LATE_FUNK: String = "late_funk"
        // Ambient family
        public const val SLUG_MIDDAY_AMBIENT: String = "midday_ambient"
        public const val SLUG_EVENING_AMBIENT: String = "evening_ambient"
        public const val SLUG_LATE_AMBIENT: String = "late_ambient"
        // Hip-hop family
        public const val SLUG_MORNING_HIPHOP: String = "morning_hiphop"
        public const val SLUG_AFTERNOON_HIPHOP: String = "afternoon_hiphop"
        public const val SLUG_EVENING_HIPHOP: String = "evening_hiphop"
        public const val SLUG_LATE_HIPHOP: String = "late_hiphop"
        // Blues family
        public const val SLUG_MORNING_BLUES: String = "morning_blues"
        public const val SLUG_AFTERNOON_BLUES: String = "afternoon_blues"
        public const val SLUG_LATE_BLUES: String = "late_blues"

        // Base-genre slugs follow the pattern resolved by BaseGenreChunkTitle.resolveSlug()
        // These prefix constants are not used for matching — they document the family slug roots.
        public const val SLUG_BASE_JAZZ_PREFIX: String = "base_jazz"
        public const val SLUG_BASE_INDIE_ROCK_PREFIX: String = "base_indie_rock"
        public const val SLUG_BASE_CLASSICAL_PREFIX: String = "base_classical"
        public const val SLUG_BASE_ELECTRONIC_PREFIX: String = "base_electronic"
        public const val SLUG_BASE_METAL_PREFIX: String = "base_metal"
        public const val SLUG_BASE_FOLK_PREFIX: String = "base_folk"
        public const val SLUG_BASE_FUNK_PREFIX: String = "base_funk"
        public const val SLUG_BASE_AMBIENT_PREFIX: String = "base_ambient"
        public const val SLUG_BASE_HIPHOP_PREFIX: String = "base_hiphop"
        public const val SLUG_BASE_BLUES_PREFIX: String = "base_blues"

        /**
         * ICONIC vibe list (19 instances).
         *
         * Each entry: slug matching a SLUG_* constant, kind=ICONIC, chunks, detect,
         * axisWeights, minDimensionFloor, bpmRange (non-null when bpm weight > 0.0),
         * keyCluster (non-null when key weight > 0.0), genreTokens, priority.
         * No editorial strings — those live in [subtitlePoolsBySlug] keyed by slug.
         *
         * Non-default axis weight choices are documented inline.
         */
        public val iconic: List<Vibe> = listOf(


            Vibe(
                slug = SLUG_FIRST_LIGHT_FOLK,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.DAWN),
                detect = VibeDetector { sig ->
                    val folkFraction = sig.topGenres?.let { genres ->
                        val folkCount = genres.filter { g ->
                            g.genre.contains("Folk", ignoreCase = true) ||
                                g.genre.contains("Americana", ignoreCase = true) ||
                                g.genre.contains("Acoustic", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else folkCount.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (folkFraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
                minDimensionFloor = 1,
                bpmRange = 60..100,
                keyCluster = KeyCluster.OpenFolk,
                genreTokens = setOf("Folk", "Americana", "Acoustic"),
                priority = 20,
            ),

            Vibe(
                slug = SLUG_SUNRISE_STRINGS,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.DAWN),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Classical", ignoreCase = true) ||
                                g.genre.contains("Chamber", ignoreCase = true) ||
                                g.genre.contains("Orchestral", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
                minDimensionFloor = 1,
                bpmRange = 40..80,
                //  suits chamber/classical modal tonality
                keyCluster = KeyCluster.ModalJazz,
                genreTokens = setOf("Classical", "Chamber Music", "Orchestral"),
                priority = 20,
            ),

            // coffee_jazz: cross-chunk DAWN+MORNING — single instance
            Vibe(
                slug = SLUG_COFFEE_JAZZ,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.DAWN, Chunk.MORNING),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Jazz", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                // key doesn't strongly bind jazz; mild key weight with ModalJazz cluster
                axisWeights = AxisWeights(genre = 0.6, bpm = 0.3, key = 0.1),
                minDimensionFloor = 1,
                bpmRange = 85..130,
                keyCluster = KeyCluster.ModalJazz,
                genreTokens = setOf("Jazz", "Bebop", "Cool Jazz"),
                priority = 20,
            ),

            Vibe(
                slug = SLUG_SLOW_BURN_AMBIENT,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.DAWN),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Ambient", ignoreCase = true) ||
                                g.genre.contains("Drone", ignoreCase = true) ||
                                g.genre.contains("New Age", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                // BPM unreliable for ambient/drone; bpm weight reduced, key raised
                axisWeights = AxisWeights(genre = 0.6, bpm = 0.1, key = 0.3),
                minDimensionFloor = 1,
                bpmRange = 30..80,
                keyCluster = KeyCluster.DenseMinor,
                genreTokens = setOf("Ambient", "Drone"),
                priority = 20,
            ),


            Vibe(
                slug = SLUG_DRIVING_INDIE_MORNING,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.MORNING),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Indie", ignoreCase = true) ||
                                g.genre.contains("Alternative", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
                minDimensionFloor = 1,
                bpmRange = 110..140,
                keyCluster = KeyCluster.BrightMajor,
                genreTokens = setOf("Indie Rock", "Alternative Rock", "Indie"),
                priority = 20,
            ),

            Vibe(
                slug = SLUG_POCKET_FUNK_MORNING,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.MORNING),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Funk", ignoreCase = true) ||
                                g.genre.contains("Soul", ignoreCase = true) ||
                                g.genre.contains("R&B", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
                minDimensionFloor = 1,
                bpmRange = 95..115,
                keyCluster = KeyCluster.WarmMajor,
                genreTokens = setOf("Funk", "Soul", "R&B"),
                priority = 20,
            ),


            Vibe(
                slug = SLUG_HIGHWAY_ROCK,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.DAY),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Rock", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                // key doesn't strongly bind rock; mild key weight with BrightMajor bias
                axisWeights = AxisWeights(genre = 0.6, bpm = 0.3, key = 0.1),
                minDimensionFloor = 1,
                bpmRange = 120..160,
                keyCluster = KeyCluster.BrightMajor,
                genreTokens = setOf("Rock", "Classic Rock", "Southern Rock", "Heartland Rock"),
                priority = 20,
            ),

            Vibe(
                slug = SLUG_THE_MOTORIK,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.DAY),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Krautrock", ignoreCase = true) ||
                                g.genre.contains("Motorik", ignoreCase = true) ||
                                g.genre.contains("Post-Rock", ignoreCase = true) ||
                                g.genre.contains("Post Rock", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                // /krautrock; mild key weight
                axisWeights = AxisWeights(genre = 0.6, bpm = 0.3, key = 0.1),
                minDimensionFloor = 1,
                bpmRange = 115..145,
                keyCluster = KeyCluster.ModalJazz,
                genreTokens = setOf("Krautrock", "Post-Rock", "Motorik"),
                priority = 20,
            ),

            Vibe(
                slug = SLUG_POCKET_FUNK_DAY,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.DAY),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Funk", ignoreCase = true) ||
                                g.genre.contains("Soul", ignoreCase = true) ||
                                g.genre.contains("R&B", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
                minDimensionFloor = 1,
                bpmRange = 95..115,
                keyCluster = KeyCluster.WarmMajor,
                genreTokens = setOf("Funk", "Soul", "R&B"),
                priority = 20,
            ),

            Vibe(
                slug = SLUG_DRIVING_INDIE_DAY,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.DAY),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Indie", ignoreCase = true) ||
                                g.genre.contains("Alternative", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
                minDimensionFloor = 1,
                bpmRange = 110..140,
                keyCluster = KeyCluster.BrightMajor,
                genreTokens = setOf("Indie Rock", "Alternative Rock", "Indie"),
                priority = 20,
            ),


            Vibe(
                slug = SLUG_SMOKY_JAZZ,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.EVENING),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Jazz", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
                minDimensionFloor = 1,
                bpmRange = 65..100,
                keyCluster = KeyCluster.DarkMinor,
                genreTokens = setOf("Jazz", "Vocal Jazz", "Cool Jazz"),
                priority = 10,
            ),

            Vibe(
                slug = SLUG_THE_LONESOME_HOUR,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.EVENING),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Country", ignoreCase = true) ||
                                g.genre.contains("Americana", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
                minDimensionFloor = 1,
                bpmRange = 55..90,
                keyCluster = KeyCluster.MelancholicMinor,
                genreTokens = setOf("Country", "Americana", "Alt-Country"),
                priority = 10,
            ),

            Vibe(
                slug = SLUG_THE_SLOW_HEAT,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.EVENING),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Soul", ignoreCase = true) ||
                                g.genre.contains("Blues", ignoreCase = true) ||
                                g.genre.contains("Gospel", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
                minDimensionFloor = 1,
                bpmRange = 55..90,
                keyCluster = KeyCluster.MelancholicMinor,
                genreTokens = setOf("Soul", "Blues", "Gospel"),
                priority = 10,
            ),

            Vibe(
                slug = SLUG_DIM_ROOM_ELECTRONIC,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.EVENING),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Downtempo", ignoreCase = true) ||
                                g.genre.contains("Trip", ignoreCase = true) ||
                                g.genre.contains("IDM", ignoreCase = true) ||
                                g.genre.contains("Electronic", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
                minDimensionFloor = 1,
                bpmRange = 70..100,
                keyCluster = KeyCluster.DarkMinor,
                genreTokens = setOf("Downtempo", "Trip-Hop", "IDM", "Electronic"),
                priority = 20,
            ),


            Vibe(
                slug = SLUG_LATE_NIGHT_LOFI,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.LATE),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Hip-Hop", ignoreCase = true) ||
                                g.genre.contains("Hip Hop", ignoreCase = true) ||
                                g.genre.contains("Downtempo", ignoreCase = true) ||
                                g.genre.contains("Electronic", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
                // late_night_lofi must not match ambient-only with no BPM
                minDimensionFloor = 2,
                bpmRange = 70..95,
                keyCluster = KeyCluster.DarkMinor,
                genreTokens = setOf("Hip-Hop", "Downtempo", "Electronic"),
                priority = 10,
            ),

            Vibe(
                slug = SLUG_COLD_SYNTHWAVE,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.LATE),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Synthwave", ignoreCase = true) ||
                                g.genre.contains("Coldwave", ignoreCase = true) ||
                                g.genre.contains("Darksynth", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.5, bpm = 0.3, key = 0.2),
                minDimensionFloor = 1,
                bpmRange = 90..110,
                keyCluster = KeyCluster.DarkMinor,
                genreTokens = setOf("Synthwave", "Coldwave", "Darksynth"),
                priority = 20,
            ),

            Vibe(
                slug = SLUG_THE_BLACK_HOUR,
                kind = VibeKind.ICONIC,
                chunks = setOf(Chunk.LATE),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Drone", ignoreCase = true) ||
                                g.genre.contains("Ambient", ignoreCase = true) ||
                                g.genre.contains("Black Metal", ignoreCase = true) ||
                                g.genre.contains("Metal", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                // /drone; bpm weight reduced, key raised
                axisWeights = AxisWeights(genre = 0.6, bpm = 0.1, key = 0.3),
                minDimensionFloor = 1,
                bpmRange = 30..75,
                keyCluster = KeyCluster.DenseMinor,
                genreTokens = setOf("Drone", "Ambient", "Black Metal", "Metal"),
                priority = 10,
            ),


            Vibe(
                slug = SLUG_THE_LIBRARY_HOUR,
                kind = VibeKind.ICONIC,
                chunks = emptySet(),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Minimalism", ignoreCase = true) ||
                                g.genre.contains("Minimalist", ignoreCase = true) ||
                                g.genre.contains("Classical", ignoreCase = true) ||
                                g.genre.contains("Contemporary Classical", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                //  (Glass/Reich/Riley/Pärt span wide tempi)
                axisWeights = AxisWeights(genre = 0.6, bpm = 0.1, key = 0.3),
                minDimensionFloor = 1,
                bpmRange = 40..100,
                keyCluster = KeyCluster.ModalJazz,
                genreTokens = setOf("Minimalism", "Classical"),
                priority = 5,
            ),

            Vibe(
                slug = SLUG_HI_FI_DEVOTIONAL,
                kind = VibeKind.ICONIC,
                chunks = emptySet(),
                detect = VibeDetector { sig ->
                    // DAC-presence signal is not implemented.
                    // Detector gates on audiophile-associated genres as a proxy.
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Classical", ignoreCase = true) ||
                                g.genre.contains("Jazz", ignoreCase = true) ||
                                g.genre.contains("Folk", ignoreCase = true) ||
                                g.genre.contains("Ambient", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.4).coerceIn(0.0, 1.0)
                },
                //  matches on genre only; BPM and key excluded (genre-dominant)
                axisWeights = AxisWeights(genre = 0.5, bpm = 0.0, key = 0.0),
                minDimensionFloor = 1,
                bpmRange = null,
                keyCluster = null,
                genreTokens = setOf("Classical", "Jazz", "Folk", "Ambient"),
                priority = 5,
            ),
        )

        /**
         * BASE_GENRE vibe list (10 instances, one per [BaseGenreFamily]).
         *
         * All BASE_GENRE vibes: chunks=all (Chunk.entries.toSet()), axisWeights genre-dominant
         * (0.8/0.1/0.1), bpmRange null (genre-only detection), keyCluster null,
         * minDimensionFloor=1, priority=50. One entry per [BaseGenreFamily] enum entry.
         */
        public val baseGenres: List<Vibe> = listOf(

            Vibe(
                slug = SLUG_BASE_JAZZ_PREFIX,
                kind = VibeKind.BASE_GENRE,
                chunks = Chunk.entries.toSet(),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Jazz", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.8, bpm = 0.1, key = 0.1),
                minDimensionFloor = 1,
                bpmRange = 60..160,
                keyCluster = KeyCluster.ModalJazz,
                genreTokens = setOf("Jazz", "Bebop", "Cool Jazz", "Vocal Jazz", "Jazz Fusion"),
                priority = 50,
                baseGenreFamily = BaseGenreFamily.BASE_JAZZ,
            ),

            Vibe(
                slug = SLUG_BASE_INDIE_ROCK_PREFIX,
                kind = VibeKind.BASE_GENRE,
                chunks = Chunk.entries.toSet(),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Indie", ignoreCase = true) ||
                                g.genre.contains("Alternative", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.8, bpm = 0.1, key = 0.1),
                minDimensionFloor = 1,
                bpmRange = 80..160,
                keyCluster = KeyCluster.BrightMajor,
                genreTokens = setOf("Indie Rock", "Alternative Rock", "Indie", "Alternative"),
                priority = 50,
                baseGenreFamily = BaseGenreFamily.BASE_INDIE_ROCK,
            ),

            Vibe(
                slug = SLUG_BASE_CLASSICAL_PREFIX,
                kind = VibeKind.BASE_GENRE,
                chunks = Chunk.entries.toSet(),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Classical", ignoreCase = true) ||
                                g.genre.contains("Orchestral", ignoreCase = true) ||
                                g.genre.contains("Chamber", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.8, bpm = 0.1, key = 0.1),
                minDimensionFloor = 1,
                bpmRange = 40..160,
                keyCluster = KeyCluster.ModalJazz,
                genreTokens = setOf("Classical", "Chamber Music", "Orchestral"),
                priority = 50,
                baseGenreFamily = BaseGenreFamily.BASE_CLASSICAL,
            ),

            Vibe(
                slug = SLUG_BASE_ELECTRONIC_PREFIX,
                kind = VibeKind.BASE_GENRE,
                chunks = Chunk.entries.toSet(),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Electronic", ignoreCase = true) ||
                                g.genre.contains("House", ignoreCase = true) ||
                                g.genre.contains("Techno", ignoreCase = true) ||
                                g.genre.contains("Synth", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.8, bpm = 0.1, key = 0.1),
                minDimensionFloor = 1,
                bpmRange = 60..160,
                keyCluster = KeyCluster.DarkMinor,
                genreTokens = setOf("Electronic", "House", "Techno", "Synthwave"),
                priority = 50,
                baseGenreFamily = BaseGenreFamily.BASE_ELECTRONIC,
            ),

            Vibe(
                slug = SLUG_BASE_METAL_PREFIX,
                kind = VibeKind.BASE_GENRE,
                chunks = Chunk.entries.toSet(),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Metal", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.8, bpm = 0.1, key = 0.1),
                minDimensionFloor = 1,
                bpmRange = 60..200,
                keyCluster = KeyCluster.DenseMinor,
                genreTokens = setOf("Metal", "Heavy Metal", "Death Metal", "Black Metal", "Doom Metal"),
                priority = 50,
                baseGenreFamily = BaseGenreFamily.BASE_METAL,
            ),

            Vibe(
                slug = SLUG_BASE_FOLK_PREFIX,
                kind = VibeKind.BASE_GENRE,
                chunks = Chunk.entries.toSet(),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Folk", ignoreCase = true) ||
                                g.genre.contains("Americana", ignoreCase = true) ||
                                g.genre.contains("Country", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.8, bpm = 0.1, key = 0.1),
                minDimensionFloor = 1,
                bpmRange = 50..130,
                keyCluster = KeyCluster.OpenFolk,
                genreTokens = setOf("Folk", "Americana", "Country"),
                priority = 50,
                baseGenreFamily = BaseGenreFamily.BASE_FOLK,
            ),

            Vibe(
                slug = SLUG_BASE_FUNK_PREFIX,
                kind = VibeKind.BASE_GENRE,
                chunks = Chunk.entries.toSet(),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Funk", ignoreCase = true) ||
                                g.genre.contains("Soul", ignoreCase = true) ||
                                g.genre.contains("R&B", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.8, bpm = 0.1, key = 0.1),
                minDimensionFloor = 1,
                bpmRange = 80..130,
                keyCluster = KeyCluster.WarmMajor,
                genreTokens = setOf("Funk", "Soul", "R&B"),
                priority = 50,
                baseGenreFamily = BaseGenreFamily.BASE_FUNK,
            ),

            Vibe(
                slug = SLUG_BASE_AMBIENT_PREFIX,
                kind = VibeKind.BASE_GENRE,
                chunks = Chunk.entries.toSet(),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Ambient", ignoreCase = true) ||
                                g.genre.contains("Drone", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.8, bpm = 0.1, key = 0.1),
                minDimensionFloor = 1,
                bpmRange = 30..120,
                keyCluster = KeyCluster.DenseMinor,
                genreTokens = setOf("Ambient", "Drone"),
                priority = 50,
                baseGenreFamily = BaseGenreFamily.BASE_AMBIENT,
            ),

            Vibe(
                slug = SLUG_BASE_HIPHOP_PREFIX,
                kind = VibeKind.BASE_GENRE,
                chunks = Chunk.entries.toSet(),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Hip-Hop", ignoreCase = true) ||
                                g.genre.contains("Hip Hop", ignoreCase = true) ||
                                g.genre.contains("Rap", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.8, bpm = 0.1, key = 0.1),
                minDimensionFloor = 1,
                bpmRange = 60..110,
                keyCluster = KeyCluster.MelancholicMinor,
                genreTokens = setOf("Hip-Hop", "Rap", "Boom Bap", "Trap"),
                priority = 50,
                baseGenreFamily = BaseGenreFamily.BASE_HIPHOP,
            ),

            Vibe(
                slug = SLUG_BASE_BLUES_PREFIX,
                kind = VibeKind.BASE_GENRE,
                chunks = Chunk.entries.toSet(),
                detect = VibeDetector { sig ->
                    val fraction = sig.topGenres?.let { genres ->
                        val count = genres.filter { g ->
                            g.genre.contains("Blues", ignoreCase = true)
                        }.sumOf { it.count }
                        if (sig.totalTrackCount == 0) 0.0
                        else count.toDouble() / sig.totalTrackCount
                    } ?: 0.0
                    (fraction / 0.3).coerceIn(0.0, 1.0)
                },
                axisWeights = AxisWeights(genre = 0.8, bpm = 0.1, key = 0.1),
                minDimensionFloor = 1,
                bpmRange = 50..120,
                keyCluster = KeyCluster.MelancholicMinor,
                genreTokens = setOf("Blues", "Electric Blues", "Delta Blues"),
                priority = 50,
                baseGenreFamily = BaseGenreFamily.BASE_BLUES,
            ),
        )

        /**
         * Returns all vibes (iconic + base-genre) as a single list, for use by [VibeMatcher].
         *
         * The ordering is iconic first (specific), then base-genre (fallback). [VibeMatcher]
         * re-orders ICONIC vibes by priority internally.
         */
        public val all: List<Vibe>
            get() = iconic + baseGenres

        /**
         * Display title for a vibe slug — keyed by slug.
         *
         * ICONIC vibes carry evocative fixed titles ("Late Night Lo-Fi", "Smoky Jazz").
         * BASE_GENRE vibes carry chunk-modifier-templated titles derived from their family.
         * The chunk_vibe card title is resolved from the matched primary vibe's slug here.
         *
         * All 19 ICONIC slugs + BASE_GENRE families are declared.
         * The ViewModel falls back to the slug itself (formatted) if a slug is missing —
         * honest absence rather than blank/crash during catalog evolution.
         */
        public val titlesBySlug: Map<String, String> = mapOf(
            // DAWN
            SLUG_FIRST_LIGHT_FOLK to "First Light Folk",
            SLUG_SUNRISE_STRINGS to "Sunrise Strings",
            SLUG_COFFEE_JAZZ to "Coffee Jazz",
            SLUG_SLOW_BURN_AMBIENT to "Slow Burn Ambient",
            // MORNING
            SLUG_DRIVING_INDIE_MORNING to "Driving Indie",
            SLUG_POCKET_FUNK_MORNING to "Pocket Funk",
            // DAY
            SLUG_HIGHWAY_ROCK to "Highway Rock",
            SLUG_THE_MOTORIK to "The Motorik",
            SLUG_POCKET_FUNK_DAY to "Pocket Funk",
            SLUG_DRIVING_INDIE_DAY to "Driving Indie",
            // EVENING
            SLUG_SMOKY_JAZZ to "Smoky Jazz",
            SLUG_THE_LONESOME_HOUR to "The Lonesome Hour",
            SLUG_THE_SLOW_HEAT to "The Slow Heat",
            SLUG_DIM_ROOM_ELECTRONIC to "Dim Room Electronic",
            // LATE
            SLUG_LATE_NIGHT_LOFI to "Late Night Lo-Fi",
            SLUG_COLD_SYNTHWAVE to "Cold Synthwave",
            SLUG_THE_BLACK_HOUR to "The Black Hour",
            // CROSS-CHUNK
            SLUG_THE_LIBRARY_HOUR to "The Library Hour",
            SLUG_HI_FI_DEVOTIONAL to "Hi-Fi Devotional",
            // BASE_GENRE resolved chunk-title slugs
            SLUG_MIDDAY_JAZZ to "Midday Jazz",
            SLUG_LATE_JAZZ to "Late Jazz",
            SLUG_EVENING_INDIE to "Evening Indie",
            SLUG_LATE_INDIE to "Late Indie",
            SLUG_MORNING_CLASSICAL to "Morning Classical",
            SLUG_AFTERNOON_CLASSICAL to "Afternoon Classical",
            SLUG_EVENING_CLASSICAL to "Evening Classical",
            SLUG_MORNING_ELECTRONIC to "Morning Electronic",
            SLUG_DAYTIME_ELECTRONIC to "Daytime Electronic",
            SLUG_LATE_ELECTRONIC to "Late Electronic",
            SLUG_MORNING_METAL to "Morning Metal",
            SLUG_DAYTIME_METAL to "Daytime Metal",
            SLUG_EVENING_METAL to "Evening Metal",
            SLUG_LATE_METAL to "Late Metal",
            SLUG_AFTERNOON_FOLK to "Afternoon Folk",
            SLUG_EVENING_FOLK to "Evening Folk",
            SLUG_LATE_FOLK to "Late Folk",
            SLUG_EVENING_FUNK to "Evening Funk",
            SLUG_LATE_FUNK to "Late Funk",
            SLUG_MIDDAY_AMBIENT to "Midday Ambient",
            SLUG_EVENING_AMBIENT to "Evening Ambient",
            SLUG_LATE_AMBIENT to "Late Ambient",
            SLUG_MORNING_HIPHOP to "Morning Hip-Hop",
            SLUG_AFTERNOON_HIPHOP to "Afternoon Hip-Hop",
            SLUG_EVENING_HIPHOP to "Evening Hip-Hop",
            SLUG_LATE_HIPHOP to "Late Hip-Hop",
            SLUG_MORNING_BLUES to "Morning Blues",
            SLUG_AFTERNOON_BLUES to "Afternoon Blues",
            SLUG_LATE_BLUES to "Late Blues",
        )

        /**
         * Returns the resolved display title for a vibe [slug], or null when [slug] is null
         * OR when [slug] is not present in [titlesBySlug].
         *
         * **Strict-null contract:** returns null for ANY unrecognized slug, not just null slugs.
         * An Elvis fallback (`?: slug.formatted()`) would surface
         * poorly-named or catalog-evolution slugs (e.g. "Electronic Ish") without editorial
         * review, subverting honest-absence doctrine. Returning null instead causes the
         * chunk_vibe card to hide cleanly, which is the correct honest-absence behavior.
         *
         * Null-slug contract: a null slug signals no vibe was matched; returns null so the
         * caller hides the card (honest-absence).
         * Not-in-catalog contract: an unrecognized slug also returns null — the card hides
         * until the slug is added to [titlesBySlug] with an editorial-reviewed title.
         */
        public fun titleForSlug(slug: String?): String? {
            if (slug == null) return null
            return titlesBySlug[slug]
        }

        /** Subtitle pool for a vibe slug — keyed by slug. */
        public val subtitlePoolsBySlug: Map<String, List<String>> = mapOf(
            // DAWN — 4 vibes
            SLUG_FIRST_LIGHT_FOLK to listOf(
                "Your mornings ask for guitars and patience.",
                "Soft starts, slow voices.",
                "The day begins with strings.",
                "Morning music for slow rooms.",
                "Quiet hands, slow songs.",
                "The Engine has noticed: your mornings want voice and wood.",
                "Before the day takes hold.",
                "Acoustic mornings, your custom.",
                "Fingerpicked starts to the day.",
                "Folk arrives when the house is still.",
                "Wood tones at first light.",
                "Unhurried mornings, sung.",
                "Your coffee hour in Americana.",
                "Slow voices for slow coffee.",
                "Guitar and patience, morning shape.",
                "The day's soft opening, voiced.",
                "Acoustic guitars at the day's first edge.",
                "Slow folk for slow waking.",
                "Voice and string for the dawn shelf.",
                "Americana before the noise begins.",
                "Folk songs for the unhurried hour.",
                "The dawn's quiet wood and breath.",
                "Fingerpicked patience as the day starts.",
                "Folk holds the room until the sun does.",
            ),
            SLUG_SUNRISE_STRINGS to listOf(
                "Your mornings have ceremony.",
                "Quiet rooms before the day.",
                "First light, then violins.",
                "The morning asks for chamber music.",
                "You begin with strings.",
                "Slow breath, slow bow.",
                "The Engine notes: your mornings are deliberate.",
                "Stillness, then sound.",
                "Strings arranged for early hours.",
                "Chamber music as morning ritual.",
                "Violin and patience.",
                "The dawn for those who listen first.",
                "Formal mornings, softly played.",
                "Classical ceremony before noon.",
                "Bowed instruments, morning hours.",
                "Deliberate strings at the day's edge.",
                "Quartet music to start a careful day.",
                "Bowed strings for the day's first quiet.",
                "Chamber pieces for the dawn shelf.",
                "Morning's strings unfold slowly.",
                "Concert hush at first light.",
                "Sunrise written in chamber form.",
                "The early hours, scored for strings.",
                "Solemn morning, sung by violins.",
            ),
            SLUG_COFFEE_JAZZ to listOf(
                "Your mornings swing.",
                "Brass before noon.",
                "The kettle and the snare.",
                "Coffee, and the changes.",
                "Your day opens in 4/4.",
                "The Engine notes: your mornings are mid-tempo.",
                "Light brass for early hours.",
                "Mornings of cool jazz, your habit.",
                "Swing time, morning's best hours.",
                "Jazz changes to wake up to.",
                "Afternoon tempos at dawn.",
                "The morning's smart arrangement.",
                "Bebop for breakfast.",
                "Mid-tempo hours, cool.",
                "Brass at first light.",
                "Jazz is what your mornings know.",
                "Coffee, kettle, and the cool changes.",
                "Cool jazz at the day's wake-up.",
                "Morning's smart standards.",
                "Light bebop for the early hour.",
                "Brass, gentle, before the day's noise.",
                "Mornings spent in jazz time.",
                "Cool horn for the slow coffee.",
                "The day's first changes, brushed in.",
            ),
            SLUG_SLOW_BURN_AMBIENT to listOf(
                "You start the world quietly.",
                "Long tones, slow weather.",
                "Sound that asks nothing.",
                "The room before sound.",
                "Air-shaped music for early hours.",
                "Your mornings are wide.",
                "The Engine has noticed the quiet you keep.",
                "Slow tides for early rooms.",
                "Ambient air as morning begins.",
                "Drones that hold the dawn.",
                "The wide quiet of first hours.",
                "Suspension, no hurry.",
                "Sound for open ears.",
                "Space before the day fills.",
                "Ambient stillness, your start.",
                "Nothing asks of you here.",
                "Drone holds the dawn open.",
                "Sound the room can wear lightly.",
                "Long tones for the long start.",
                "Ambient depth at first light.",
                "Slow weather, sung.",
                "The room and the drone, together.",
                "Stillness, scored as sound.",
                "The dawn breathes through the speakers.",
            ),
            // MORNING — 2 scaffolded vibes, plus coffee_jazz shared
            SLUG_DRIVING_INDIE_MORNING to listOf(
                "Indie rock wakes you with motion.",
                "Mid-tempo guitars, morning energy.",
                "Your mornings have forward motion.",
                "The Engine notes: your mornings drive.",
                "Indie guitars for going places.",
                "Major chords, forward pace.",
                "The morning tempo of discovery.",
                "Driving into the day ahead.",
                "Indie mornings, restless in the good way.",
                "When the day arrives with guitars.",
                "Motion that feels like progress.",
                "Bright indie, morning's chosen speed.",
                "Guitars for mornings that move.",
                "Alt-rock for the early push.",
                "The propulsive morning, indie-shaped.",
                "Indie drives the hours open.",
                "Mornings that move on indie strings.",
                "Bright indie for the day's beginning.",
                "Guitars for getting going.",
                "Indie rock as morning fuel.",
                "Alt-rock, mid-tempo, well-aimed.",
                "Indie at first commute speed.",
                "The morning's forward push, in major keys.",
                "Indie guitars opening the day.",
            ),
            SLUG_POCKET_FUNK_MORNING to listOf(
                "Funk grooves start your morning.",
                "Rhythm that wakes the body.",
                "Soul grooves for early hours.",
                "Your mornings have pocket rhythm.",
                "The Engine notes: your mornings swing in.",
                "R&B pocket, morning's clean beat.",
                "Funk arrives when you need motion.",
                "Groove that makes the day move.",
                "Soulful funk for morning play.",
                "Rhythm and pocket, your start.",
                "The morning's tight groove.",
                "Funk keeps the coffee company.",
                "Bass and pocket, morning sound.",
                "When funk opens the day.",
                "Soul rhythm for morning hours.",
                "The pocket that holds your morning.",
                "The morning's bass-line, locked.",
                "Funk that makes the kettle dance.",
                "Soul keeps the morning honest.",
                "Pocket grooves for the new hour.",
                "R&B at the coffee's first pour.",
                "Funk before noon, your habit.",
                "Bass and warmth for the early shelf.",
                "The morning's groove, set in pocket.",
            ),
            // DAY — 4 vibes
            SLUG_HIGHWAY_ROCK to listOf(
                "Your day wants open road.",
                "Big amps, blue sky.",
                "Distance music.",
                "The afternoon for engines.",
                "Wide chords for wide hours.",
                "Your days are forward motion.",
                "The Engine notes: your afternoons want guitar.",
                "Rock for the long hours.",
                "The highway holds your daytime.",
                "Big rock for wide open.",
                "Afternoon amps and distance.",
                "Rock that goes somewhere.",
                "Wide sky, wider chords.",
                "The afternoon's fearless guitar.",
                "Southern rock for the long day.",
                "Open road music, daytime shape.",
                "Big guitar for big hours.",
                "Rock the afternoon can lean into.",
                "Classic rock for the long stretch.",
                "Wide sound for wide daylight.",
                "Afternoon, distorted in major keys.",
                "Rock that holds the highway.",
                "Loud guitar for the sunlit hour.",
                "The day asks for big amps and gets them.",
            ),
            SLUG_THE_MOTORIK to listOf(
                "Your afternoons run on rhythm.",
                "The motorik holds the hours.",
                "Steady beat, long lines.",
                "Your day keeps time with itself.",
                "Repetition as devotion.",
                "The Engine notes: your afternoons are metronomic.",
                "4/4 for the long shift.",
                "The pattern is the point.",
                "Motorik pulse, afternoon steady.",
                "Repetition is your rhythm.",
                "The day's hypnotic forward.",
                "Pattern and endurance, daylight.",
                "Krautrock for staying power.",
                "Mechanical pulse of afternoon.",
                "The steady onward motion.",
                "Rhythm that outlasts the day.",
                "Motorik for the afternoon's endurance.",
                "Repetition, but the listening doesn't tire.",
                "The daylight's metronome.",
                "Steady pulse for the long shift.",
                "Krautrock as afternoon's spine.",
                "The pattern that carries the hour.",
                "Forward motion, unbroken.",
                "Daylight in 4/4, sustained.",
            ),
            SLUG_POCKET_FUNK_DAY to listOf(
                // Teaching — 4 variants
                "Funk for the second half of the day.",
                "Soul-edged rhythm, post-noon hours.",
                "Mid-afternoon, the pocket finds you.",
                "Daytime funk, low-stakes.",
                // Ceremonial — 3 variants
                "The Engine notes: afternoon pulse, locked in.",
                "Catalogued: funk for the long shift.",
                "The Forge marks the day's pocket-time.",
                // Colloquial-warm — 5 variants
                "The afternoon finds its pocket.",
                "Bass underneath the long hours.",
                "Funk for the second wind.",
                "Groove for the slower hours.",
                "The shelf's afternoon rhythm.",
                // Oblique-cryptic — 4 variants
                "Wax and warmth in the same measure.",
                "Where rhythm sits down for a while.",
                "The day's middle, in 4/4.",
                "Heat and pocket, in alternation.",
                // Teaching
                "Pocket funk for the long second half.",
                "Daytime soul, steady through the hours.",
                // Colloquial-warm
                "Bass that holds the afternoon together.",
                "Funk for the working hour.",
                "Soul grooves for daylight stretch.",
                // Oblique-cryptic
                "The afternoon, walked at funk-pace.",
                "Bass in the middle, daylight on top.",
                "The day's pocket, kept warm.",
            ),
            SLUG_DRIVING_INDIE_DAY to listOf(
                // Teaching — 4 variants
                "Indie rock for the afternoon's length.",
                "Daytime guitar, propulsion-favored.",
                "Mid-tempo indie for the long stretch.",
                "The catalog's daytime rock shelf.",
                // Ceremonial — 3 variants
                "The Engine notes: indie rock claims your afternoons.",
                "Catalogued: forward-motion guitar, mid-day.",
                "The Forge presents the daytime rock register.",
                // Colloquial-warm — 5 variants
                "Guitar for the long afternoon.",
                "Indie that holds the workday.",
                "Major-key indie, broad daylight.",
                "Sustains the second half of the day.",
                "The bright-sound indie shelf.",
                // Oblique-cryptic — 4 variants
                "Open chords for open hours.",
                "The afternoon, distorted just so.",
                "Daylight makes the guitars taller.",
                "Forward, in major keys.",
                // Teaching
                "Mid-tempo indie for the day's broad middle.",
                "Daytime indie rock, propulsion-favored.",
                // Colloquial-warm
                "Guitars that keep the workday open.",
                "Indie chords for the long stretch.",
                "Alt-rock, bright, daylit.",
                // Oblique-cryptic
                "Indie at the day's broadest point.",
                "Open guitar in the afternoon's room.",
                "Sustained chords, sustained hours.",
            ),
            // EVENING — 3 vibes + 1 scaffolded
            SLUG_SMOKY_JAZZ to listOf(
                "Your nights ask for brass.",
                "Late saxophone.",
                "The hour for jazz clubs that no longer exist.",
                "Cigarettes you don't smoke, music you do.",
                "Slow horn, low light.",
                "Your evenings have a key signature.",
                "The Engine notes: evenings are when the brass returns.",
                "Vocal jazz for dim rooms.",
                "The evening's intimate horns.",
                "Jazz that remembers what was.",
                "Slow saxophone at dusk.",
                "Cool jazz in dim light.",
                "Horn sounds, evening's old hours.",
                "The night when brass returns.",
                "Vocal jazz for room's quiet.",
                "Smoke, memory, and slow horn.",
                "Evening's slow saxophone, lit low.",
                "The horn at dusk, patient.",
                "Brass for rooms gone quiet.",
                "Cool jazz for the day's slow end.",
                "Vocal jazz when the lights drop.",
                "Smoke-room standards, sustained.",
                "The evening's blue-note hour.",
                "Slow swing for low light.",
            ),
            SLUG_THE_LONESOME_HOUR to listOf(
                "Your nights remember things.",
                "Slow steel, long ache.",
                "The lonesome hour, your habit.",
                "Country for the quiet of the day's end.",
                "Pedal steel and weather.",
                "Your evenings keep distance.",
                "The Engine notes: you choose songs that hurt slowly.",
                "Country for nights that know.",
                "The evening's lonesome stretch.",
                "Slow steel for evening ache.",
                "Country at the day's worn end.",
                "Distance music for dusk.",
                "The quiet that country holds.",
                "Americana for solitary evening.",
                "Long evening, slow songs.",
                "The evening's slow country.",
                "The lonesome hour holds steel and ache.",
                "Country at the end of the long day.",
                "Pedal steel for the room's quiet.",
                "Americana when the light is gone.",
                "Slow songs for the slow evening.",
                "Country that remembers absence.",
                "Steel and patience for evening hours.",
                "The evening's worn-in country.",
            ),
            SLUG_THE_SLOW_HEAT to listOf(
                "Your nights smolder.",
                "Voice, organ, patience.",
                "The slow heat hour.",
                "Soul for the long evening.",
                "Slow Hammond, slow burn.",
                "Your evenings are warm and dark.",
                "The Engine notes: the slow heat is your evening signal.",
                "Gospel-edged, blue-toned.",
                "The evening's warm hold.",
                "Soul that sustains the dark.",
                "Hammond organ at dusk.",
                "Gospel heat, evening rise.",
                "Voice and warmth at night.",
                "The evening's slow soul.",
                "Blues for the evening's keep.",
                "Gospel organs and slow burn.",
                "Hammond holds the dusk steady.",
                "Soul-blues for the long warm evening.",
                "Voice over slow organ at night.",
                "The evening's slow rise of soul.",
                "Gospel chords at low light.",
                "Blues that hold the room warm.",
                "The dusk written in soul.",
                "Slow heat, sustained into night.",
            ),
            SLUG_DIM_ROOM_ELECTRONIC to listOf(
                "Machines on low, room on low.",
                "Downtempo for dim light.",
                "Your evenings flow in beats.",
                "The Engine notes: your evenings are electronic.",
                "Trip-hop for the fade.",
                "IDM for thoughtful dusk.",
                "The evening's quiet machine.",
                "Electronic textures in low light.",
                "Downtempo holds the dark.",
                "Beats that fall with evening.",
                "The evening's electronic pulse.",
                "Minimal beat, maximum room.",
                "Trip-hop for evening hours.",
                "Ambient electronics as dusk.",
                "The evening when machines dream.",
                "Electronic air for dim rooms.",
                "Downtempo electronics for low-lit hours.",
                "Trip-hop for the evening's slow fall.",
                "IDM in the room's dim corner.",
                "Electronic textures as dusk arrives.",
                "Machines on quiet, room on quieter.",
                "Beats that fall with the light.",
                "Evening synth and slow breath.",
                "The room dims; the beat slows.",
            ),
            // LATE — 3 vibes
            SLUG_LATE_NIGHT_LOFI to listOf(
                "Your nights are contemplative.",
                "After dark, you slow down.",
                "Quiet hours, quiet sound.",
                "The shelf goes hushed after midnight.",
                "Tonight asks for less.",
                "The Engine has noticed: late, you turn down.",
                "Slow beats, low light.",
                "You return to this when the day ends.",
                "Lo-fi for late and thoughtful.",
                "The night when beats drop away.",
                "Chilled hours, lo-fi ease.",
                "Quiet after the world sleeps.",
                "The late hour's gentle beat.",
                "Lo-fi wraps the night.",
                "When noise falls away, lo-fi waits.",
                "The night's soft repetition.",
                "Lo-fi for nights spent listening, not striving.",
                "The late hour's hushed beat.",
                "Quiet hip-hop for quieter rooms.",
                "After-midnight beats, gently held.",
                "The night dissolves into soft drums.",
                "Slow tempo for the night's far edge.",
                "Lo-fi as the last hour's company.",
                "The room and the beat, both down low.",
            ),
            SLUG_COLD_SYNTHWAVE to listOf(
                "Your nights are neon.",
                "Cold light, warm bass.",
                "After hours in a city that doesn't exist.",
                "Your evenings prefer machines.",
                "Synth for the late corridor.",
                "The Engine notes: your night is in cyan and magenta.",
                "Drum machines for late hours.",
                "Coldwave for warm rooms.",
                "The night's electric distance.",
                "Synthwave at the city's edge.",
                "Neon-tinted late hours.",
                "Synth runs through the night.",
                "The cold light of machines.",
                "Coldwave in your dark room.",
                "When night becomes electronic.",
                "The late hour's synth dream.",
                "Neon-lit synth for the dark hour.",
                "Darksynth for the late corridor.",
                "Cold-light machines for late rooms.",
                "Synth pulses through the empty hour.",
                "After-hours coldwave, sustained.",
                "Drum machines as midnight company.",
                "The synth that holds the late dark.",
                "Cold beat, warm room, late hour.",
            ),
            SLUG_THE_BLACK_HOUR to listOf(
                "Darkness has its own sound.",
                "The black hour draws dark music.",
                "Your nights are ambient, slow.",
                "The Engine notes: your late is minimal.",
                "Dark ambient for deep night.",
                "Drone holds the black hours.",
                "The night when sound dissolves.",
                "Minimal textures, late hour.",
                "The black hour's slow opening.",
                "Ambient darkness at the edge.",
                "Drone unfolds through the night.",
                "When night becomes sound alone.",
                "The dark hour's patient pulse.",
                "The hour the room turns inward.",
                "Drone and distance, late and deep.",
                "The hour when nothing rushes.",
                "Black-hour ambient holds the dark.",
                "Drone for the room gone fully still.",
                "Late minimal, slow drift.",
                "Dark sound for the dark hour.",
                "Ambient depth at the night's far end.",
                "Slow tones as the hour goes deep.",
                "The night dissolves into long sound.",
                "The black hour, sustained on drone.",
            ),
            // CROSS-CHUNK — 2 vibes
            SLUG_THE_LIBRARY_HOUR to listOf(
                "You return to the same forms.",
                "Patterns inside patterns.",
                "Minimalism for the long room.",
                "Repetition, but never quite.",
                "Your shelf keeps returning here.",
                "The Engine notes the patterns.",
                "Phase music for slow attention.",
                "The form is the content.",
                "Glass and Reich in your hours.",
                "Minimalism makes the long stretch.",
                "Pattern as meditation, music.",
                "The library moment, anytime.",
                "Repetition that never settles.",
                "Minimal forms, infinite depth.",
                "Phase music, patient listening.",
                "The room where patterns live.",
                "Minimalism, the long room's signature.",
                "Phasing patterns for sustained focus.",
                "Glass and Reich for considered hours.",
                "Repetition holds the long quiet.",
                "Minimal forms across any hour.",
                "Pattern music for deep attention.",
                "Riley and Pärt as habit.",
                "The library hour, anywhere on the clock.",
            ),
            SLUG_HI_FI_DEVOTIONAL to listOf(
                "The Engine notes the DAC.",
                "Tonight you are listening carefully.",
                "Equipment matters.",
                "The chain is hot. The Engine offers accordingly.",
                "Reference-grade listening, your habit.",
                "The Engine has marked this as a careful session.",
                "Headphones on, world quiet.",
                "The signal is clean tonight.",
                "The hi-fi hour is yours.",
                "Care in every track selection.",
                "When listening becomes ritual.",
                "The signal path is clear.",
                "Reference listening, your evening.",
                "Each note arrives uncompromised.",
                "The devotion to clean sound.",
                "Equipment and attention, aligned.",
                "The chain is hot, the room is quiet.",
                "Hi-fi listening, your evening's habit.",
                "Each track surveyed with care.",
                "The signal path is uncompromised.",
                "Reference-grade hours, sustained.",
                "Listening as discipline tonight.",
                "Clean sound and patient ears.",
                "The DAC is warm, the music is honest.",
            ),


            SLUG_BASE_JAZZ_PREFIX to listOf(
                "Jazz holds a corner of every hour.",
                "The changes keep returning.",
                "Whatever the hour, the jazz shelf waits.",
                "Brass, swing, and the spaces between.",
                "The Engine notes: your jazz runs deep.",
                "Jazz on the clock face, any position.",
                "Chord changes for any hour.",
                "The jazz shelf, surveyed.",
                "Swing for when the time is right.",
                "Jazz doesn't clock out.",
                "The full range of the jazz catalog.",
                "From bebop to cool, any time.",
                "Jazz: the default hour.",
                "What the brass section holds.",
                "Swing and its children, anytime.",
                "The jazz shelf, all hours.",
                "Jazz makes a home at any hour.",
                "The brass-and-changes catalog, surveyed.",
                "Jazz, for whenever the room wants it.",
                "From standards to fusion, the full reach.",
                "Jazz: the catalog's deep middle.",
                "Swing-time, anytime.",
                "The jazz shelf knows no closing.",
                "Jazz across the day's clock.",
            ),

            SLUG_BASE_INDIE_ROCK_PREFIX to listOf(
                "Indie rock for any hour.",
                "Guitars and independence, the full shelf.",
                "Your indie catalog, any time.",
                "The Engine notes: indie claims your listening.",
                "Alternative guitars, no clock required.",
                "The indie shelf, surveyed.",
                "From alt-rock to indie pop, any hour.",
                "Independent music for independent hours.",
                "Guitars for when the hour allows.",
                "The indie canon, yours to browse.",
                "Alt-rock across the day.",
                "Indie rock: a shelf without hours.",
                "The Engine offers the full indie catalog.",
                "Guitars and the day's open hours.",
                "Indie runs through all the hours.",
                "The alternative shelf, always open.",
                "Independent guitar at every hour.",
                "Indie and alternative, the deep shelf.",
                "Guitars and DIY, anytime.",
                "The indie catalog, all hours admitted.",
                "Alt-rock for whenever the listening wants it.",
                "Indie rock across the clock face.",
                "From lo-fi indie to alt-pop, the spread.",
                "The independent shelf, fully surveyed.",
            ),

            SLUG_BASE_CLASSICAL_PREFIX to listOf(
                "Classical for the listening mind.",
                "The orchestral shelf, any hour.",
                "Chamber and concert, whenever needed.",
                "The Engine notes: your classical shelf runs deep.",
                "Strings and silence, any time.",
                "Classical music for attentive hours.",
                "Orchestral depth, surveyed.",
                "Concert hall and chamber, your catalog.",
                "The classical canon, any hour.",
                "From solo to symphony, no clock.",
                "Classical: the shelf that holds.",
                "Scored music for considered listening.",
                "The Engine offers the classical catalog.",
                "Orchestral and chamber, all hours.",
                "The full classical shelf, whenever.",
                "Concert music for any hour.",
                "Concert hall and salon, surveyed across hours.",
                "Classical works for considered listening, anytime.",
                "Symphonic and chamber, the full reach.",
                "Scored music across the day's clock.",
                "From baroque to contemporary, the catalog.",
                "Classical: the shelf without hours.",
                "Strings, brass, voice — anytime.",
                "The classical canon, broadly sampled.",
            ),

            SLUG_BASE_ELECTRONIC_PREFIX to listOf(
                "Electronic music for any hour.",
                "Machines, any time of day.",
                "The electronic shelf, surveyed.",
                "The Engine notes: your electronic catalog is wide.",
                "From house to ambient electronic, any hour.",
                "Synthesized sound for any listening.",
                "The circuit board, any time.",
                "Electronic for when the hour wants it.",
                "House, techno, and the rest: your catalog.",
                "The electronic shelf, no hours attached.",
                "Machines run all day.",
                "From dancefloor to bedroom, electronic.",
                "The Engine offers the electronic catalog.",
                "Synthesized sound across all hours.",
                "Electronic music: the full shelf.",
                "Any hour is electronic hour.",
                "Synth and sample, surveyed across the day.",
                "Electronic music for any room, any hour.",
                "From techno to ambient, the spread.",
                "Machines as instrument, any time.",
                "Electronic forms across the catalog.",
                "Synthesized sound, the full reach.",
                "Beats and atmosphere, anytime.",
                "Electronic: the catalog's wide center.",
            ),

            SLUG_BASE_METAL_PREFIX to listOf(
                "Metal holds its ground any hour.",
                "The heavy shelf, any time.",
                "Distortion and heaviness, the full catalog.",
                "The Engine notes: your metal shelf runs deep.",
                "From doom to death, any hour.",
                "Heavy music for heavy hours.",
                "The metal shelf, surveyed.",
                "Riffs and weight, any time.",
                "Metal runs through any hour.",
                "The full spectrum of heavy.",
                "From power to black, the catalog.",
                "Metal: no clock needed.",
                "The Engine offers the heavy catalog.",
                "Heaviness across the day.",
                "The metal shelf, always open.",
                "Weight and riffs for any hour.",
                "Heavy guitar across the day's full reach.",
                "Distortion and weight, anytime.",
                "Metal in all its forms, surveyed.",
                "From thrash to doom, the catalog.",
                "Riffs that hold any hour.",
                "Heavy music for heavy ears, anytime.",
                "Metal: the catalog's heaviest shelf.",
                "Weight and pulse, any time of day.",
            ),

            SLUG_BASE_FOLK_PREFIX to listOf(
                "Folk music for any hour.",
                "Acoustic strings, any time.",
                "The folk and Americana shelf, surveyed.",
                "The Engine notes: your folk catalog is well-worn.",
                "Voice and guitar, no hour required.",
                "Americana and folk, the full shelf.",
                "Folk for when the hour is quiet.",
                "Acoustic music for any listening.",
                "The folk shelf, any time of day.",
                "Strings and voice: the full catalog.",
                "From folk to Americana, any hour.",
                "The acoustic shelf, always available.",
                "The Engine offers the folk catalog.",
                "Folk runs through all the hours.",
                "Voice, strings, and any hour.",
                "The folk and Americana catalog.",
                "Acoustic music across all the hours.",
                "Folk and Americana, surveyed widely.",
                "Voice and wood for any time.",
                "From traditional to contemporary folk, the spread.",
                "Folk songs across the day's clock.",
                "The folk shelf: deep and patient.",
                "Acoustic forms, anytime.",
                "Folk holds its quiet in any room.",
            ),

            SLUG_BASE_FUNK_PREFIX to listOf(
                "Funk holds the pocket any hour.",
                "Groove for any time of day.",
                "The funk and soul shelf, surveyed.",
                "The Engine notes: your funk catalog grooves.",
                "Soul and R&B, any hour.",
                "The pocket, whenever you need it.",
                "Funk music for any listening.",
                "Groove runs through all the hours.",
                "From funk to soul, the full catalog.",
                "The funk shelf, no clock required.",
                "R&B and soul, any time.",
                "Pocket rhythm for any hour.",
                "The Engine offers the funk and soul catalog.",
                "Groove across all the hours.",
                "The soul shelf, always open.",
                "Funk and soul for any occasion.",
                "Groove music across the full day.",
                "Funk, soul, and R&B — anytime.",
                "Bass and pocket, surveyed widely.",
                "From classic soul to modern funk, the spread.",
                "The funk shelf, always grooving.",
                "Rhythm and warmth, any hour.",
                "Soul forms across the day's clock.",
                "Funk: the catalog's pocket-shelf.",
            ),

            SLUG_BASE_AMBIENT_PREFIX to listOf(
                "Ambient sound for any hour.",
                "Long tones, any time.",
                "The ambient shelf, surveyed.",
                "The Engine notes: your ambient catalog runs wide.",
                "Drone and atmosphere, no clock.",
                "Ambient music for open listening.",
                "Space and tone, any hour.",
                "The ambient shelf, always available.",
                "Drone and ambient, the full catalog.",
                "Wide sound for wide hours.",
                "From drone to atmosphere, any time.",
                "The Engine offers the ambient catalog.",
                "Ambient: no hour is wrong.",
                "Long tones across all hours.",
                "The drone and ambient shelf.",
                "Atmosphere for any listening.",
                "Drone and ambient across the day's hours.",
                "Long tones, surveyed widely.",
                "Atmosphere for any time, any room.",
                "From dark ambient to new age, the spread.",
                "Ambient: the catalog's open shelf.",
                "Slow sound for any hour.",
                "Drone forms across the clock face.",
                "Ambient holds its quiet at all hours.",
            ),

            SLUG_BASE_HIPHOP_PREFIX to listOf(
                "Hip-hop for any hour.",
                "Beats and rhymes, any time.",
                "The hip-hop shelf, surveyed.",
                "The Engine notes: your hip-hop catalog is deep.",
                "From boom bap to trap, any hour.",
                "Rap and rhythm, the full catalog.",
                "Hip-hop runs through any hour.",
                "Beats for when the hour asks.",
                "The hip-hop shelf, no clock required.",
                "Rap and production, any time.",
                "From old school to new, the catalog.",
                "The Engine offers the hip-hop catalog.",
                "Hip-hop across all the hours.",
                "Beats and bars for any occasion.",
                "The rap shelf, always open.",
                "Hip-hop: any hour, any form.",
                "Beats and rhyme across the day's hours.",
                "Hip-hop in all its forms, surveyed.",
                "Production and verse, any time.",
                "From boom-bap to underground, the spread.",
                "Hip-hop: the catalog's wide shelf.",
                "Rap and beats, anytime.",
                "Lyric and pocket, surveyed widely.",
                "The hip-hop shelf, deep and broad.",
            ),

            SLUG_BASE_BLUES_PREFIX to listOf(
                "Blues for any hour.",
                "The blues shelf, any time.",
                "Twelve bars and beyond, the full catalog.",
                "The Engine notes: your blues catalog runs honest.",
                "From delta to electric, any hour.",
                "Blues music for any listening.",
                "The blues shelf, surveyed.",
                "Slide and steel, any time.",
                "Blues runs through all the hours.",
                "From acoustic to electric, the catalog.",
                "The twelve-bar tradition, any hour.",
                "The Engine offers the blues catalog.",
                "Blues: no hour is wrong.",
                "Honest blues for any occasion.",
                "The blues shelf, always open.",
                "Delta and electric, any time.",
                "Blues across the day's full reach.",
                "Twelve bars and more, surveyed widely.",
                "From delta blues to British electric, the spread.",
                "Slide and steel, anytime.",
                "The blues shelf: deep and honest.",
                "Blues forms across the clock face.",
                "Acoustic and amplified, any hour.",
                "Blues holds its testimony at any time.",
            ),
        )
    }
}
