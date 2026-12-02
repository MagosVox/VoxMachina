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

package com.voxmachinaaudio.player.data.rediscovery

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.rediscovery.vibe.CanonicalGenreFallback
import com.voxmachinaaudio.player.data.rediscovery.vibe.KeyCluster

/**
 * Typed predicate DSL for shelf candidate selection.
 *
 * Engine code constructs predicates via the builder functions below; the DSL
 * compiles to a SQL WHERE fragment at the persistence seam via [toSql]. No
 * inline SQL strings appear in engine code per the editorial-separation doctrine
 * (EngineInlineStringTest enforcement).
 *
 * Predicate algebra:
 *  - Leaf predicates (WholeTrackCountOp, GenreEquals, ComposerEquals, AlbumIdIn,
 *    ChunkEquals, AlwaysTrue)
 *  - Combinators (And, Or, Not)
 *
 * The [toSql] method on each node renders the WHERE fragment. Parameter binding
 * (e.g. actual genre strings) is handled at the persistence seam so SQL strings
 * never appear in engine package source.
 *
 * The persistence consumer will call [toSql] and bind parameters through Room's
 * RawQuery or SupportSQLiteDatabase.
 *
 * [evaluate] is the in-memory evaluation path. Every leaf and combinator implements both [toSql]
 * (persistence seam) and [evaluate] (scoring engine seam). The two paths must remain
 * semantically equivalent — [toSql] is the SQL form; [evaluate] is the JVM form.
 */
public sealed interface Predicate {

    /** Compile this predicate to a SQL WHERE fragment (no trailing semicolon). */
    public fun toSql(): String

    /**
     * Evaluate this predicate against [song] in the given [ctx].
     *
     * Returns true if the song satisfies the predicate. Used by [RediscoveryScoringEngine]
     * as a pre-filter step before component scoring.
     *
     * All implementations must be pure (invariant 8). No I/O outside [RediscoveryContext].
     */
    public fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean

    /** Selects all rows — no WHERE restriction. */
    public object AlwaysTrue : Predicate {
        override fun toSql(): String = "1=1"
        override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean = true
    }

    /**
     * Filter by wholeTrackCount relative to a threshold.
     *
     * wholeTrackCount is derived at query time from the shelf_appearances table
     * (count of distinct dayKeys where songId appears) — the persistence seam
     * resolves this to a subquery or a pre-computed join. The predicate declares
     * intent; the seam translates it to SQL idiom.
     *
     * In-memory [evaluate]: reads from [RediscoveryContext.rollups.wholeTrackCountAllTime].
     * [windowDays] is ignored for in-memory evaluation — the allTime map is used for all
     * comparisons. The SQL path is the authoritative form for persistence.
     *
     * [comparator]: one of GT, GTE, EQ, LTE, LT.
     * [value]: integer threshold.
     * [windowDays]: null = all-time; non-null = restrict to last N days (SQL path only).
     */
    public data class WholeTrackCountOp(
        val comparator: Comparator,
        val value: Int,
        val windowDays: Int? = null,
    ) : Predicate {
        override fun toSql(): String {
            val window = if (windowDays != null) ", last_${windowDays}d" else ""
            return "wholeTrackCount${window} ${comparator.sql} $value"
        }

        override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean {
            val count = ctx.rollups.wholeTrackCountAllTime?.get(song.id) ?: 0
            return comparator.matches(count, value)
        }
    }

    /**
     * Filter by exact genre match (publisher-verbatim vocabulary discipline).
     * The actual genre string is bound as a query parameter at the persistence seam;
     * the predicate carries the column reference only.
     * In-memory [evaluate]: always returns true (no bound parameter; use [GenreCanonicalMatches]).
     */
    public object GenreEquals : Predicate {
        override fun toSql(): String = "genre = :targetGenre"
        override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean = true
    }

    /** Filter by exact composer match. Parameter bound at persistence seam. In-memory: always true. */
    public object ComposerEquals : Predicate {
        override fun toSql(): String = "composer = :targetComposer"
        override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean = true
    }

    /** Filter restricting to a set of albumIds (from_same_shelf anchor albums). */
    public data class AlbumIdIn(val placeholder: String = ":anchorAlbumIds") : Predicate {
        override fun toSql(): String = "albumId IN ($placeholder)"
        override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean = true
    }

    /** Filter for a specific chunk (chunk-anchored cards). */
    public data class ChunkEquals(val chunk: Chunk) : Predicate {
        override fun toSql(): String = "chunk = '${chunk.name}'"
        override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean =
            ctx.chunk == chunk
    }

    /** Logical AND over two predicates. */
    public data class And(val left: Predicate, val right: Predicate) : Predicate {
        override fun toSql(): String = "(${left.toSql()} AND ${right.toSql()})"
        override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean =
            left.evaluate(song, ctx) && right.evaluate(song, ctx)
    }

    /** Logical OR over two predicates. */
    public data class Or(val left: Predicate, val right: Predicate) : Predicate {
        override fun toSql(): String = "(${left.toSql()} OR ${right.toSql()})"
        override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean =
            left.evaluate(song, ctx) || right.evaluate(song, ctx)
    }

    /** Logical NOT over a predicate. */
    public data class Not(val inner: Predicate) : Predicate {
        override fun toSql(): String = "NOT (${inner.toSql()})"
        override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean =
            !inner.evaluate(song, ctx)
    }
}

/** SQL comparison operators for [Predicate.WholeTrackCountOp]. */
public enum class Comparator(public val sql: String) {
    GT(">"),
    GTE(">="),
    EQ("="),
    LTE("<="),
    LT("<");

    /** Evaluate this comparator against [actual] and [threshold] for in-memory predicate evaluation. */
    internal fun matches(actual: Int, threshold: Int): Boolean = when (this) {
        GT -> actual > threshold
        GTE -> actual >= threshold
        EQ -> actual == threshold
        LTE -> actual <= threshold
        LT -> actual < threshold
    }
}

/** wholeTrackCount = 0 (all-time) — discovery filter. */
public fun wholeTrackZero(): Predicate =
    Predicate.WholeTrackCountOp(Comparator.EQ, 0)

/** wholeTrackCount > 0 (all-time) — representative filter. */
public fun wholeTrackPositive(): Predicate =
    Predicate.WholeTrackCountOp(Comparator.GT, 0)

/** wholeTrackCount >= [n] (all-time). */
public fun wholeTrackAtLeast(n: Int): Predicate =
    Predicate.WholeTrackCountOp(Comparator.GTE, n)

/** wholeTrackCount >= [n] within the last [days] days. */
public fun wholeTrackAtLeastInWindow(n: Int, days: Int): Predicate =
    Predicate.WholeTrackCountOp(Comparator.GTE, n, days)

/**
 * genre = :targetGenre AND wholeTrackCount > 0 — the_genre_codex representative filter.
 *
 * NOTE: wraps [Predicate.GenreEquals] whose
 * `evaluate()` returns true for all songs — the in-memory path is always-true.
 * For in-memory candidate filtering, use [GenreCanonicalMatches] instead.
 * SQL persistence seam is the authoritative form here.
 */
public fun genreMatchRepresentative(): Predicate =
    Predicate.And(Predicate.GenreEquals, wholeTrackPositive())

/**
 * genre = :targetGenre AND wholeTrackCount = 0 — the_genre_codex discovery filter.
 *
 * NOTE: wraps [Predicate.GenreEquals] whose
 * `evaluate()` returns true for all songs — the in-memory path is always-true.
 * For in-memory candidate filtering, use [GenreCanonicalMatches] instead.
 * SQL persistence seam is the authoritative form here.
 */
public fun genreMatchDiscovery(): Predicate =
    Predicate.And(Predicate.GenreEquals, wholeTrackZero())

/** wholeTrackCount = [value] (all-time) — used in lapsed_beloveds, the_forges_wager, by_the_same_hand predicates. */
public fun wholeTrackCountEquals(value: Int): Predicate =
    Predicate.WholeTrackCountOp(Comparator.EQ, value)

/** wholeTrackCount >= [value] (all-time). */
public fun wholeTrackCountGreaterEqual(value: Int): Predicate =
    Predicate.WholeTrackCountOp(Comparator.GTE, value)

/**
 * daysSinceLastWholeTrack >= [days].
 *
 * This predicate declares intent; the persistence seam resolves against the DaysSinceLastWholeTrack
 * rollup or a subquery on the sanctum_events table.
 */
public data class DaysSinceLastWholeTrackGte(val days: Int) : Predicate {
    override fun toSql(): String = "daysSinceLastWholeTrack >= $days"

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean {
        val daysSince = ctx.rollups.daysSinceLastWholeTrack?.get(song.id) ?: Int.MAX_VALUE
        return daysSince >= days
    }
}

/**
 * maxDensityPast30dWindow >= [value] — used in lapsed_beloveds predicate.
 *
 * In-memory evaluation: computes max count of whole_track events in any 30-day window
 * from [RediscoveryContext.rollups.recencyReplayIndex].
 */
public data class MaxDensityPast30dGte(val value: Int) : Predicate {
    override fun toSql(): String = "maxDensityPast30dWindow >= $value"

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean {
        val daysList = ctx.rollups.recencyReplayIndex?.get(song.id) ?: return false
        if (daysList.isEmpty()) return false
        val maxDensity = computeMaxDensity(daysList)
        return maxDensity >= value
    }

    private fun computeMaxDensity(daysList: List<Int>): Int {
        var maxCount = 0
        for (anchor in daysList) {
            val count = daysList.count { it in anchor..(anchor + WINDOW_DAYS) }
            if (count > maxCount) maxCount = count
        }
        return maxCount
    }

    private companion object {
        private const val WINDOW_DAYS: Int = 30
    }
}

/**
 * Typed predicate extension for canonical genre matching.
 *
 * Matches if song.genre equals [targetGenre] verbatim OR if its canonical resolution matches
 * [targetGenre]'s canonical resolution. The parameter is bound at the persistence seam.
 *
 * In-memory [evaluate]: uses [CanonicalGenreFallback.resolveForMatching] for both sides.
 */
public data class GenreCanonicalMatches(val targetGenre: String) : Predicate {
    override fun toSql(): String = "genre = :targetGenre"

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean {
        if (targetGenre.isEmpty()) return false
        val songGenre = song.genre ?: return false
        if (songGenre == targetGenre) return true
        val songCanonical = CanonicalGenreFallback.resolveForMatching(songGenre)
        val targetCanonical = CanonicalGenreFallback.resolveForMatching(targetGenre)
        return songCanonical == targetCanonical
    }
}

/**
 * Typed predicate for composer exact match.
 *
 * Case-insensitive at the persistence seam. Declared as a standalone predicate so the
 * scoring engine can construct it independently of the Predicate.ComposerEquals singleton.
 */
public data class ComposerMatchesPredicate(val targetComposer: String) : Predicate {
    override fun toSql(): String = "composer = :targetComposer COLLATE NOCASE"

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean {
        if (targetComposer.isEmpty()) return false
        return song.composer?.equals(targetComposer, ignoreCase = true) == true
    }
}

/**
 * Album id set filter for from_same_shelf predicate construction.
 *
 * [albumIds] is the live top-10 anchor album set. The persistence seam interpolates
 * the ids as a comma-separated IN list. Declared separately from [Predicate.AlbumIdIn]
 * so callers can pass a concrete set rather than a placeholder string.
 */
public data class AlbumIdInSet(val albumIds: Collection<Long>) : Predicate {
    override fun toSql(): String {
        if (albumIds.isEmpty()) return "0=1"
        return "albumId IN (${albumIds.joinToString(separator = ",")})"
    }

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean =
        song.albumId in albumIds
}

/**
 * the_forges_wager cross-genre guard predicate.
 *
 * Structural description only for SQL — toSql() emits "1=1" because this multi-dimensional
 * guard cannot be expressed as a simple SQL predicate.
 *
 * SEPARATION NOTE: the cross-genre filter (IF composer is one of the matched
 * dimensions, the OTHER must be tempo-band OR key-cluster, NOT genre) is applied at the
 * shelf predicate evaluation layer (here), not inside AdjacencyOverlapSignal itself.
 * AdjacencyOverlapSignal returns the raw overlap count; the guard filters whether that
 * overlap satisfies the cross-genre constraint. This preserves signal purity (invariant 1).
 *
 * In-memory [evaluate]: for each rising signature, compute
 * the set of matched dimensions over {genre, keyCluster, tempoBand, composer}. For the
 * BEST-overlap signature:
 *  - Require >= 2 dimensions match.
 *  - IF composer is among the matched dims, the OTHER matched dim must be tempo OR key (NOT genre).
 * Song passes iff at least one signature satisfies both conditions.
 *
 * @param risingSignatures The top-3 rising song signatures to test against.
 */
public data class WagerCrossGenreGuard(
    val risingSignatures: List<com.voxmachinaaudio.player.data.rediscovery.rollups.RisingSongSignature>,
) : Predicate {
    override fun toSql(): String = "1=1"

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext): Boolean {
        if (risingSignatures.isEmpty()) return true

        val songGenreCanonical = song.genre?.let { CanonicalGenreFallback.resolveForMatching(it) }
        val songKeyCluster = song.initialKey?.let { key ->
            val camelot = KeyCluster.toCamelotPosition(key) ?: return@let null
            KeyCluster.all.firstOrNull { cluster -> camelot in cluster.camelotPositions }
        }
        val songTempoBand = song.bpm?.let { (it / 20) * 20 }
        val songComposer = song.composer

        for (sig in risingSignatures) {
            val matched = mutableListOf<String>()

            if (songGenreCanonical != null && sig.genre != null) {
                val sigCanonical = CanonicalGenreFallback.resolveForMatching(sig.genre)
                if (songGenreCanonical == sigCanonical) matched.add("genre")
            }
            if (songKeyCluster != null && sig.keyCluster != null && songKeyCluster == sig.keyCluster) {
                matched.add("key")
            }
            if (songTempoBand != null && sig.tempoBand != null && songTempoBand == sig.tempoBand) {
                matched.add("tempo")
            }
            if (songComposer != null && sig.composer != null &&
                songComposer.equals(sig.composer, ignoreCase = true)
            ) {
                matched.add("composer")
            }

            if (matched.size < 2) continue

            if ("composer" in matched) {
                val otherDims = matched - "composer"
                val hasTempoOrKey = "tempo" in otherDims || "key" in otherDims
                if (!hasTempoOrKey) continue
            }

            return true
        }
        return false
    }
}
