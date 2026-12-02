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

import com.voxmachinaaudio.player.common.foldForIdentity
import com.voxmachinaaudio.player.data.db.LogicalSongDao
import com.voxmachinaaudio.player.data.db.isLosslessClass
import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity
import com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity
import com.voxmachinaaudio.player.data.preferences.CanonicalPreference
import com.voxmachinaaudio.player.ui.components.DateAddedBucket
import com.voxmachinaaudio.player.ui.components.DurationBucket
import com.voxmachinaaudio.player.ui.components.FilterState
import com.voxmachinaaudio.player.ui.components.LossyLossless
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.Collator
import java.util.Locale

/**
 * Music repository — public API for library access. Android-edge (Charter §I.6).
 *
 * Delegates song retrieval to [LibrarySyncManager] (Room-backed cache with diff sync).
 * Retains sort and search as pure in-memory operations on the cached list.
 * Locale-aware sorting via [Collator].
 *
 * Invariant: no re-query on sort/search change. ContentObserver triggers
 * diff-based sync only on media database changes (new/deleted files).
 *
 * **Two-flow architecture:**
 *  - [allSongsPhysical] — every cached song, unfiltered. Consumed by
 *    playlist-entry resolution / M3U import / `Playlist.songIds` lookups.
 *    Toggle does NOT affect this flow.
 *  - [librarySongsLogicalFlow] — toggle-aware deduplicated feed for every
 *    Library-derived surface (main list, Albums, Artists, Folders, Search,
 *    detail screens). When the toggle preference is OFF the flow is identity
 *    — same set as [allSongsPhysical]; when ON, the canonical-copy policy
 *    is projected over each logical group.
 */
class MusicRepository(
    private val syncManager: LibrarySyncManager,
    /**
     * DAO for logical-song / membership / override tables. Optional for
     * tests that don't exercise the logical-view feed; production wires
     * the real DAO from [com.voxmachinaaudio.player.data.db.AppDatabase].
     */
    private val logicalSongDao: LogicalSongDao? = null,
) {

    /**
     * Serialization lock guarding all writers that mutate the
     * `song_logical_membership` / `song_split_override` /
     * `user_dedup_overrides` surface.
     *
     * The membership rebuild ([LogicalSongDao.rebuildMemberships], dispatched
     * single-coroutine on `Dispatchers.IO`) runs in a DEFERRED-isolation
     * transaction, which alone would suffice for one writer. Two user-driven
     * writers also exist — per-group canonical override (`user_dedup_overrides`)
     * and per-member split (`song_split_override`) — fired from UI taps in the
     * Manage Duplicates screen. Without serialization, a UI-tap write
     * concurrent with a Run Dedup rebuild can produce a torn membership
     * snapshot (the rebuild reads `song_split_override` after the UI tap
     * has inserted/deleted; or the UI tap inserts after the rebuild has
     * read but before it has written, leaving the new override unreflected
     * until the next rebuild).
     *
     * **Mechanism choice — Mutex over BEGIN IMMEDIATE.**
     * `BEGIN IMMEDIATE` raises `SQLiteException: database is locked` on
     * contention, which would force a retry/backoff loop at every UI
     * write site — the retry semantics (silently swallow vs. surface error
     * vs. retry how many times?) are a defect surface the spec would have
     * to pin. A Mutex blocks the UI write coroutine cleanly until the
     * rebuild transaction completes (typically <1s on real libraries),
     * giving back-pressure with no retry logic.
     *
     * Writers serialized on this lock:
     *  - [runDedupSerialized] — wraps [LogicalSongDao.rebuildMemberships].
     *    The Manage Duplicates Run Dedup button and any debug trigger MUST
     *    go through this entry point, never call `rebuildMemberships`
     *    directly.
     *  - [writeSplitOverrideSerialized] — UI per-member Split action.
     *  - [writeUserDedupOverrideSerialized] — UI per-group Override action.
     *
     * Read flows ([allMembershipsFlow], [allUserDedupOverridesFlow]) are
     * reactive Room queries and DO NOT take this lock — Room already
     * handles read-during-write coherence at the SQLite level.
     */
    private val dedupWriteMutex = Mutex()

    /**
     * Serialized entry point for the clear-and-rebuild grouping pass. All
     * Run Dedup callers (Manage Duplicates UI button, debug triggers, the
     * one-shot cold-start adoption seam) MUST use this — direct calls to
     * [LogicalSongDao.rebuildMemberships] bypass [dedupWriteMutex] and
     * race with UI override / split writers.
     */
    suspend fun runDedupSerialized(onProgress: ((current: Int, total: Int) -> Unit)? = null) {
        val dao = logicalSongDao ?: return
        dedupWriteMutex.withLock { dao.rebuildMemberships(onProgress) }
    }

    /**
     * Serialized "Reset to default" sledgehammer — drops every user-applied
     * dedup marker (canonical declarations + split overrides) and rebuilds
     * memberships so split-isolated singletons fold back into their
     * fingerprint groups. After this returns, the dedup state is exactly
     * what a fresh Scan would produce on a never-touched library.
     *
     * Paired with the dedup-view toggle being flipped OFF by the caller,
     * this puts the Library back to "every physical file visible, no
     * canonicals pinned, no splits applied."
     *
     * Confirmation-gated at the UI layer (Manage Duplicates Reset
     * Groupings dialog) — the Listener has per-row Rejoin / Prefer
     * affordances for one-off mistakes; this method exists for the
     * "start fresh" intent.
     */
    suspend fun clearAllUserDedupMarkersSerialized() {
        val dao = logicalSongDao ?: return
        dedupWriteMutex.withLock {
            dao.deleteAllUserDedupOverrides()
            dao.deleteAllSplitOverrides()
            dao.rebuildMemberships()
        }
    }

    /**
     * Serialized writer for `song_split_override` rows. UI Split-member
     * action calls this. Per the retention model, rows
     * are RETAINED across rebuilds — this writer never deletes.
     *
     * **Instant-split semantic:** after writing the split-override row,
     * the rebuild fires inside the
     * same Mutex critical section so the membership table immediately
     * reflects the split. The Listener sees the song extracted into its
     * own singleton group as soon as the tap completes — no Run Dedup
     * gating. The split-override row remains as the user's standing
     * "always isolate" intent for future rebuilds.
     */
    suspend fun writeSplitOverrideSerialized(songId: Long) {
        val dao = logicalSongDao ?: return
        dedupWriteMutex.withLock {
            dao.insertSplitOverride(
                com.voxmachinaaudio.player.data.db.SongSplitOverrideEntity(songId = songId)
            )
            // Instant-split: rebuild immediately so memberships catch up.
            dao.rebuildMemberships()
        }
    }

    /**
     * Serialized "Rejoin" — deletes one `song_split_override` row and
     * rebuilds memberships so the song falls back into its fingerprint
     * bucket alongside its peers. The inverse of
     * [writeSplitOverrideSerialized] for the user's accidental-split
     * recovery path on the Manage Duplicates screen.
     *
     * Symmetric semantics: instant — Manage Duplicates surfaces the
     * member without the [SPLIT] marker as soon as the rebuild lands.
     */
    suspend fun clearSplitOverrideSerialized(songId: Long) {
        val dao = logicalSongDao ?: return
        dedupWriteMutex.withLock {
            dao.deleteSplitOverride(songId)
            dao.rebuildMemberships()
        }
    }

    /**
     * Serialized writer for `user_dedup_overrides` rows. UI Override-canonical
     * action calls this with the chosen canonical songId for the group's
     * fingerprint.
     */
    suspend fun writeUserDedupOverrideSerialized(fingerprint: String, canonicalSongId: Long) {
        val dao = logicalSongDao ?: return
        dedupWriteMutex.withLock {
            dao.insertUserDedupOverride(
                com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity(
                    fingerprint = fingerprint,
                    canonicalSongId = canonicalSongId,
                )
            )
        }
    }

    /**
     * All audio tracks, reactive. Backed by Room cache.
     * Emits new list on sync mutations and art resolution updates.
     *
     * Alias retained for source compatibility.
     */
    fun allSongs(): Flow<List<Song>> = syncManager.songs

    /**
     * **Always physical** view — every cached song, no dedup. Used by
     * playlist-entry resolution / M3U import / `Playlist.songIds` lookups.
     * Toggle-immune by design.
     */
    fun allSongsPhysical(): Flow<List<Song>> = syncManager.songs

    /**
     * Toggle-aware logical-view feed. When [toggleEnabled] is false, emits
     * the identity of [allSongsPhysical]; when true, emits the deduplicated
     * list per the canonical-copy policy below.
     *
     * **Reactive contract — locked:** the [canonicalPreference] flow is the
     * **fourth source** of the `combine()` so a preference change alone
     * retriggers emission (live re-projection invariant). It is NEVER read as
     * a snapshot inside the policy lambda.
     *
     * **Canonical-copy policy — four-rung ladder (group-membership-validated):**
     *  1. **(a)** `user_dedup_overrides.canonicalSongId` if set AND alive
     *     AND a member of the current logical group — wins outright.
     *  2. **(b)** Primary tiebreaker — the field selected by the global
     *     [CanonicalPreference]: highest `bitDepth`, most recent
     *     `dateModified`, or largest `fileSize`.
     *  3. **(c)** Secondary tiebreaker — fixed sequence
     *     `bitDepth → dateModified → fileSize`, **skipping whichever field
     *     is the primary**. All three primaries produce a total order.
     *  4. **(d)** Lowest `songId` for full determinism.
     *
     * **Policy-time vs grouping-time separation:**
     * `song_split_override` is a grouping-time input (read by
     * [LogicalSongDao.rebuildMemberships]); the policy projection here
     * does NOT consult it. Pending splits are surfaced via
     * [LogicalSongDao.pendingSplitsCountFlow] until the next Run Dedup.
     *
     * Songs not in any membership row appear as themselves under both
     * views — they are their own logical group of size 1.
     */
    fun librarySongsLogicalFlow(
        toggleEnabled: Flow<Boolean>,
        canonicalPreference: Flow<CanonicalPreference> = flowOf(CanonicalPreference.HighestBitDepth),
    ): Flow<List<Song>> {
        val dao = logicalSongDao
        if (dao == null) {
            // No logical surface available — toggle is effectively a no-op.
            return syncManager.songs
        }
        return combine(
            syncManager.songs,
            dao.allMembershipsFlow(),
            dao.allUserDedupOverridesFlow(),
            toggleEnabled,
            canonicalPreference,
        ) { args ->
            @Suppress("UNCHECKED_CAST")
            val songs = args[0] as List<Song>
            @Suppress("UNCHECKED_CAST")
            val memberships = args[1] as List<SongLogicalMembershipEntity>
            @Suppress("UNCHECKED_CAST")
            val overrides = args[2] as List<UserDedupOverrideEntity>
            val enabled = args[3] as Boolean
            val preference = args[4] as CanonicalPreference
            if (!enabled) songs else applyCanonicalCopyPolicy(songs, memberships, overrides, preference)
        }
    }

    /**
     * Pure dedup projection. Internal-visibility for unit tests. Stateless;
     * given identical inputs produces identical outputs.
     *
     * Backward-compat overload (signature: 3 positional args). Defaults
     * [CanonicalPreference.HighestBitDepth] — this matches the fixed ordering
     * (bitDepth desc → dateAdded desc → songId asc) when the dateModified/fileSize
     * fields are unset, e.g. on test fixtures.
     */
    internal fun applyCanonicalCopyPolicy(
        songs: List<Song>,
        memberships: List<SongLogicalMembershipEntity>,
        overrides: List<UserDedupOverrideEntity>,
    ): List<Song> = applyCanonicalCopyPolicy(
        songs, memberships, overrides, CanonicalPreference.HighestBitDepth,
    )

    /**
     * Pure dedup projection — four-rung ladder. Stateless; given
     * identical inputs produces identical outputs.
     *
     * Ladder:
     *  - **(a)** validated `user_dedup_overrides.canonicalSongId` (per-group)
     *  - **(b)** primary tiebreaker per [canonicalPreference]
     *  - **(c)** secondary tiebreaker — fixed sequence
     *    `bitDepth → dateModified → fileSize` skipping whichever field is
     *    primary (produces a total order for every primary)
     *  - **(d)** lowest `songId` for full determinism
     *
     * NULL handling: a missing `bitDepth` / `fileSize` / `dateModified == 0`
     * sorts to the BOTTOM of "highest first" comparisons (treated as
     * smallest / oldest). Never fabricated — `charter.D2` "nullable for
     * absent/meaningless" applies here.
     */
    internal fun applyCanonicalCopyPolicy(
        songs: List<Song>,
        memberships: List<SongLogicalMembershipEntity>,
        overrides: List<UserDedupOverrideEntity>,
        canonicalPreference: CanonicalPreference,
    ): List<Song> {
        if (memberships.isEmpty()) return songs

        val songById: Map<Long, Song> = songs.associateBy { it.id }
        val groupBySong: Map<Long, Long> = memberships.associate { it.songId to it.logicalSongId }
        val membersByGroup: Map<Long, List<Long>> = memberships.groupBy({ it.logicalSongId }, { it.songId })
        val overrideByFingerprint: Map<String, UserDedupOverrideEntity> = overrides.associateBy { it.fingerprint }

        val comparator = canonicalComparator(canonicalPreference)

        val canonicalIdByGroup = HashMap<Long, Long>(membersByGroup.size)
        for ((groupId, memberIds) in membersByGroup) {
            val aliveMembers: List<Song> = memberIds.mapNotNull { songById[it] }
            if (aliveMembers.isEmpty()) continue

            // Rule (a): override — keyed by fingerprint, validated against group membership.
            val fp = fingerprintFromSong(aliveMembers.first())
            val override = overrideByFingerprint[fp]
            val overrideId = override?.canonicalSongId
            if (overrideId != null && overrideId in memberIds && songById.containsKey(overrideId)) {
                canonicalIdByGroup[groupId] = overrideId
                continue
            }

            // Rules (b)+(c)+(d).
            val canonical = aliveMembers.sortedWith(comparator).first()
            canonicalIdByGroup[groupId] = canonical.id
        }

        return songs.filter { song ->
            val groupId = groupBySong[song.id] ?: return@filter true
            canonicalIdByGroup[groupId] == song.id
        }
    }

    /**
     * Build a [Comparator] over [Song] implementing rules (b)+(c)+(d) of
     * the four-rung ladder for the given [preference]. Public-internal for
     * the resolver fallback path which must agree with the Library view
     * (without alignment, the Listener hears a different copy than
     * displayed).
     */
    internal fun canonicalComparator(preference: CanonicalPreference): Comparator<Song> {
        // Three primitive comparators, "highest first, null/zero last".
        val byBitDepth: Comparator<Song> =
            compareByDescending { it.bitDepth ?: Int.MIN_VALUE }
        // byDateModified routes through [recencyWitness] with SortToBottom fallback
        // semantics. There is deliberately no `.thenByDescending { dateAdded }` tail —
        // canonical election must not tie-break on the wall-clock-stamped
        // `dateAdded` for SAF rows. `nowSec` is hoisted once per
        // canonicalComparator() invocation — fresh enough; avoids any
        // TimSort comparison-contract risk from per-key wall-clock reads.
        val nowSec = System.currentTimeMillis() / 1000
        val byDateModified: Comparator<Song> =
            compareByDescending { recencyWitness(it, nowSec, FallbackPolicy.SortToBottom) }
        val byFileSize: Comparator<Song> =
            compareByDescending { it.fileSize ?: Long.MIN_VALUE }

        // Composition per preference; secondary sequence is the fixed order
        // bitDepth → dateModified → fileSize **skipping primary**.
        val composed: Comparator<Song> = when (preference) {
            CanonicalPreference.HighestBitDepth ->
                byBitDepth.then(byDateModified).then(byFileSize)
            CanonicalPreference.MostRecent ->
                byDateModified.then(byBitDepth).then(byFileSize)
            CanonicalPreference.LargestFile ->
                byFileSize.then(byBitDepth).then(byDateModified)
        }
        // Rule (d): lowest songId for full determinism.
        return composed.thenBy { it.id }
    }

    /**
     * Sort songs in-memory using locale-aware [Collator].
     * Unknown artist/album sorts to bottom. Article-aware on the ARTIST axis when
     * [stripArticleOnArtistSort] is true.
     *
     * @param stripArticleOnArtistSort When true, strips a leading "The " from the artist sort
     * key via [articleAwareSortKey]. Applies ONLY to the [SortMode.ARTIST] branch. All other
     * sort modes (TITLE/ALBUM/ALBUM_ARTIST/FOLDER/RECENT/FILENAME) pass through untouched —
     * single-axis discipline. The helper strips ONLY "The ".
     * Default false preserves all existing callers byte-for-byte.
     */
    fun sorted(
        songs: List<Song>,
        mode: SortMode,
        stripArticleOnArtistSort: Boolean = false,
    ): List<Song> {
        val collator = Collator.getInstance(Locale.getDefault()).apply {
            strength = Collator.SECONDARY
        }

        return when (mode) {
            SortMode.TITLE -> songs.sortedWith(compareBy(collator) { it.title })
            SortMode.ARTIST -> songs.sortedWith(
                compareBy<Song> { isUnknown(it.artist) }
                    .thenBy(collator) { articleAwareSortKey(it.artist, stripArticleOnArtistSort) }
                    .thenBy(collator) { it.title }
            )
            SortMode.ALBUM -> songs.sortedWith(
                compareBy<Song> { isUnknown(it.album) }
                    .thenBy(collator) { it.album }
                    .thenBy { normalizedDiscNumber(it.discNumber) }
                    .thenBy { it.trackNumber ?: Int.MAX_VALUE }
                    .thenBy(collator) { it.title }
            )
            SortMode.ALBUM_ARTIST -> songs.sortedWith(
                compareBy<Song> { isUnknown(it.effectiveAlbumArtist()) }
                    .thenBy(collator) { it.effectiveAlbumArtist() }
                    .thenBy(collator) { it.title }
            )
            SortMode.FOLDER -> songs.sortedWith(
                compareBy<Song, String>(collator) { it.folderPath }
                    .thenBy(collator) { it.title }
            )
            SortMode.RECENT -> {
                // Per-row recency witness via [recencyWitness] with DateAddedOnZero fallback.
                // `nowSec` captured once per sort invocation.
                val nowSec = System.currentTimeMillis() / 1000
                songs.sortedByDescending { recencyWitness(it, nowSec, FallbackPolicy.DateAddedOnZero) }
            }
            SortMode.FILENAME -> songs.sortedWith(
                compareBy<Song, String>(collator) { it.fileName }
                    .thenBy(collator) { it.title }
            )
            // Folder-browser-only value (mirrors FILENAME's scope); never reaches this
            // Tracks-tab path via libraryFeed (trackSortModes excludes it) — arm exists
            // solely to keep this exhaustive `when` compiling. Its actual shape is
            // disc -> track number -> collated title — NOT the FILENAME arm's shape
            // (fileName -> collated title) above; it is instead identical to
            // AlbumOrdering.albumTrackComparator, but is not converged onto that
            // shared comparator.
            SortMode.TRACK_NUMBER -> songs.sortedWith(
                compareBy<Song> { normalizedDiscNumber(it.discNumber) }
                    .thenBy { it.trackNumber ?: Int.MAX_VALUE }
                    .thenBy(collator) { it.title }
            )
        }
    }

    /** Filter songs by query string (case-insensitive contains on title/artist/album). */
    fun search(songs: List<Song>, query: String): List<Song> {
        if (query.isBlank()) return songs
        val lower = query.lowercase()
        return songs.filter {
            it.title.lowercase().contains(lower) ||
                it.artist.lowercase().contains(lower) ||
                it.album.lowercase().contains(lower)
        }
    }

    /**
     * Distinct artists with album/track counts, sorted alphabetically by article-stripped key
     * when `stripArticle=true`, or raw name otherwise. Unknown sorts last.
     *
     * **Artist-string normalization contract:**
     * - **Aggregation identity** — the `groupBy` key is `it.artist.foldKey()` → [foldForIdentity]
     *   (`trim().lowercase(Locale.ROOT)` + NFD-strip of combining diacritics). Mirrors the
     *   sibling normalizer [FilesystemScanPolicy.syntheticAlbumId] (same field, same shared
     *   fold). Collapses
     *   case-variant (`"Madonna"`/`"madonna"`), whitespace-asymmetric (`" Radiohead"`/
     *   `"Radiohead"`), AND diacritic-variant (`"Tiësto"`/`"Tiesto"`) cohorts into a single map
     *   entry. Locale-invariant so `"Istanbul"` folds identically on
     *   `tr-TR` and `en-US` devices.
     * - **Display selector** — [ArtistSummary.name] is populated via [foldedExemplar]
     *   (the shape shared with
     *   [albumArtists]/[majorityArtist]/[albums]) on the cohort's members; the primary path
     *   is neither the lowercased key nor first-occurrence. The structurally-unreachable
     *   defense-in-depth fallback within [foldedExemplar] falls back to
     *   `tracks.first().artist.trim()` (case-preserved first-occurrence) rather than the
     *   lowercase key, to avoid a lowercased display name if a
     *   future refactor breaks the non-empty-cohort contract. The display field is never
     *   assigned the lowercased key. Mirrors
     *   [db.SongDao.findFirstSongByNormalizedArtist] at the identity/display split, differing
     *   only in the display selector (first-by-DAO-order vs most-frequent-within-cohort).
     * - **Declared asymmetry** with [sanctum.normalizeArtistId]: that function uses
     *   `Locale.getDefault()` + inner-whitespace-run collapse (load-bearing for refrain
     *   reverse-lookup against tag-variant noise; persisted into `sanctum_events.artistId`).
     *   The Library cohort keys live transiently in `Map<String, List<Song>>` and never
     *   compare against Sanctum keys, so divergence is consequence-free.
     * - **External-surface exports** (MediaSession, notification, scrobble, M3U export,
     *   Sanctum share-card / signed JSON) are unaffected — they consume
     *   [Song.artist] directly, never through [ArtistSummary]. Case is preserved end-to-end
     *   on those surfaces.
     * - **Cantor panel header** ([ui.screens.NowPlayingScreen] :2344/:2441/:2642) reads
     *   `currentSong.artist` raw and may disagree with the Library cohort display when the
     *   playing track's tag-case differs from the cohort's most-frequent case. This is the
     *   acceptable header≠body pattern (header = "what's playing"; body = "library cohort").
     * @param stripArticle When `true`, artists are sorted alphabetically by article-stripped key
     *   (leading "The " removed from the comparator input); when `false`, sorted by raw name.
     *   Affects ONLY the final `sortedWith` comparator output. Aggregation
     *   identity (`groupBy { it.artist.foldKey() }` → [foldForIdentity]), display selector ([ArtistSummary.name]),
     *   Sanctum asymmetry, external-surface exports (MediaSession / notification / scrobble /
     *   M3U / share-card), and the Cantor panel header — ALL FIVE contracts remain untouched.
     *   Default `false` preserves all existing callers byte-for-byte.
     */
    fun artists(
        songs: List<Song>,
        stripArticle: Boolean = false,
    ): List<ArtistSummary> {
        val collator = Collator.getInstance(Locale.getDefault()).apply {
            strength = Collator.SECONDARY
        }
        return songs.groupBy { it.artist.foldKey() }
            .map { (artist, tracks) ->
                ArtistSummary(
                    name = tracks.foldedExemplar({ it.artist }, fallbackKey = artist),
                    trackCount = tracks.size,
                    albumCount = tracks.distinctBy { it.albumId }.size,
                    // Per-album-grouped exemplar pick — [exemplarAlbumArtUri]'s own KDoc: applied
                    // FLAT here would silently pick whichever TRACK (not album) happens to be first
                    // with art, which a multi-album artist tile must not do. Grouping by albumId
                    // first, then taking the first album (first-encounter order) that has art,
                    // layers the embedded-art preference WITHIN the chosen album
                    // (exemplarAlbumArtUri's own contract).
                    albumArtUri = tracks.groupBy { it.albumId }.values.firstNotNullOfOrNull { exemplarAlbumArtUri(it) },
                )
            }
            .sortedWith(
                compareBy<ArtistSummary> { isUnknown(it.name) }
                    .thenBy(collator) { articleAwareSortKey(it.name, stripArticle) }
            )
    }

    /**
     * All album-artists, sorted alphabetically.
     *
     * Mirrors [artists] exactly, save for the grouping/display selector: aggregation
     * key is `it.effectiveAlbumArtist().foldKey()` (→ [foldForIdentity]: case + diacritic) and the display
     * name is elected via [foldedExemplar] parameterized on
     * [Song.effectiveAlbumArtist] (NOT raw [Song.artist]) — see [mostFrequentCasing]
     * KDoc for the selector contract.
     *
     * [Song.effectiveAlbumArtist] decodes a blank `albumArtist` tag as "same as track
     * artist" (ID3/Vorbis/iTunes convention) rather than synthesizing an "Unknown Album
     * Artist" bucket. This is a display/sort-
     * scoped helper only; no identity-tier (dedup/refrain-key) consumption.
     *
     * Both facets coexist; [artists] is unchanged.
     *
     * @param stripArticle Same contract as [artists]'s `stripArticle` — affects only the
     *   final `sortedWith` comparator output.
     */
    fun albumArtists(
        songs: List<Song>,
        stripArticle: Boolean = false,
    ): List<ArtistSummary> {
        val collator = Collator.getInstance(Locale.getDefault()).apply {
            strength = Collator.SECONDARY
        }
        return songs.groupBy { it.effectiveAlbumArtist().foldKey() }
            .map { (albumArtistKey, tracks) ->
                ArtistSummary(
                    name = tracks.foldedExemplar({ it.effectiveAlbumArtist() }, fallbackKey = albumArtistKey),
                    trackCount = tracks.size,
                    albumCount = tracks.distinctBy { it.albumId }.size,
                    // Per-album-grouped exemplar pick — see [artists]'s own identical pick
                    // immediately above for the full account.
                    albumArtUri = tracks.groupBy { it.albumId }.values.firstNotNullOfOrNull { exemplarAlbumArtUri(it) },
                )
            }
            .sortedWith(
                compareBy<ArtistSummary> { isUnknown(it.name) }
                    .thenBy(collator) { articleAwareSortKey(it.name, stripArticle) }
            )
    }

    /**
     * All albums with art and metadata, sorted alphabetically. Unknown sorts last.
     *
     * Note: [AlbumSummary.year] is not populated here (defaults to null) because the
     * album-browse path does not consume it. Consumers requiring year metadata should
     * use [albumsByArtist] (which calls through here after filtering) or extend this
     * path explicitly to read the year field from the song cohort.
     *
     * **Album identity.** The groupBy key below (`it.album.foldKey() to it.albumId`)
     * inherits correctness from whatever [Song.albumId] already holds. [Song.albumId] is
     * always sourced from [com.voxmachinaaudio.player.data.db.SongEntity.albumId]
     * (see `SongEntity.toSong()` / `SongListRow.toSong()` / `RootKeyedRow.toSong()`),
     * which is populated via
     * [FilesystemScanPolicy.syntheticAlbumId] for BOTH ingest paths — never a raw
     * MediaStore `ALBUM_ID` read at this domain layer. No live grouping path in
     * `data/` or `ui/` reads a raw OS album id; the only raw-OS-id consumer is
     * `LibrarySyncManager`'s `albumArtUri` derivation, which is deliberately decoupled
     * (Android's MediaProvider content:// art scheme is keyed on ITS OWN id) — see that
     * call site's KDoc.
     *
     * @param artistSelector Selector passed through to [majorityArtist] for electing
     *   [AlbumSummary.artistName]. [albumsByAlbumArtist] and the top-level Albums tab
     *   ([PlaybackViewModel.albums]) bind `{ it.effectiveAlbumArtist() }`, so
     *   the flat Albums-tab row/search/detail-header surfaces elect the credited album
     *   artist rather than the raw-track-artist plurality. Only [albumsByArtist] binds
     *   the default `{ it.artist }` (its own artist-scoped drill-in has no
     *   album-artist analogue to elect against).
     *
     * **Folded album key.** The key is the compound `(fold(album), albumId)` pairing
     * shared with [foldedExemplar]/[foldKey] — required (not albumId-alone) because
     * albumId-only collides the `0L` synthetic cohort. The string half is folded
     * because the same album ripped twice converges to ONE `albumId` (via
     * [FilesystemScanPolicy.syntheticAlbumId]) but the raw album-title string can differ
     * by a diacritic (`"…Tiësto…"` vs `"…Tiesto…"`), which would otherwise split one
     * album into two tiles. The key is `it.album.foldKey() to it.albumId`, symmetric
     * with [artists]/[albumArtists]. `albumId` STAYS in the key — it is the sole
     * correctness-bearing identity component; folding it away would merge genuinely
     * distinct albums that happen to share a folded title (e.g. two different self-titled
     * releases). The display name is elected via [foldedExemplar] against `{ it.album }`
     * (most-frequent raw form within the group, accents/case preserved) rather than the
     * folded key — mirroring exactly how [artists] elects [ArtistSummary.name].
     */
    fun albums(songs: List<Song>, artistSelector: (Song) -> String = { it.artist }): List<AlbumSummary> {
        val collator = Collator.getInstance(Locale.getDefault()).apply {
            strength = Collator.SECONDARY
        }
        return songs.groupBy { it.album.foldKey() to it.albumId }
            .map { (key, tracks) ->
                val (foldedAlbumName, albumId) = key
                AlbumSummary(
                    albumName = tracks.foldedExemplar({ it.album }, fallbackKey = foldedAlbumName),
                    albumId = albumId,
                    artistName = tracks.majorityArtist(artistSelector),
                    albumArtUri = exemplarAlbumArtUri(tracks),
                    trackCount = tracks.size,
                    totalDurationMs = tracks.sumOf { it.durationMs },
                    fidelity = AlbumFidelityClassifier.aggregate(tracks),
                )
            }
            .sortedWith(
                compareBy<AlbumSummary> { isUnknown(it.albumName) }
                    .thenBy(collator) { it.albumName }
            )
    }

    /**
     * Albums by a specific artist, sorted alphabetically.
     *
     * The filter delegates to [matchesArtist] (see `data/ArtistMatching.kt`), which folds both
     * operands via `foldForIdentity` (trim + case + diacritic) before comparing. This is the
     * single canonical predicate consumed at all
     * consumer boundary sites — see [artists] KDoc above for the full artist-normalization
     * contract governing identity vs display.
     *
     * The [artist] argument here is typically the case-preserved [ArtistSummary.name]
     * exemplar lifted by [mostFrequentCasing]; `matchesArtist` ignores that case anyway,
     * so the filter is robust against any case variant supplied by the caller.
     */
    fun albumsByArtist(songs: List<Song>, artist: String): List<AlbumSummary> {
        val artistSongs = songs.filter { matchesArtist(it.artist, artist) }
        return albums(artistSongs)
    }

    /**
     * Albums by a specific album-artist, sorted alphabetically. Mirrors
     * [albumsByArtist] exactly, save for the selector:
     * filters on [Song.effectiveAlbumArtist] rather than raw [Song.artist], via the
     * same canonical [matchesArtist] predicate.
     *
     * Also passes `{ it.effectiveAlbumArtist() }` through to [albums] as the
     * `artistSelector`, so [AlbumSummary.artistName] on the returned rows is elected
     * from the album-artist cohort rather than the raw-artist plurality — the same
     * album-artist election applied to [albumArtists]/[mostFrequentCasing], for
     * internal coherence.
     */
    fun albumsByAlbumArtist(songs: List<Song>, artist: String): List<AlbumSummary> {
        val artistSongs = songs.filter { matchesArtist(it.effectiveAlbumArtist(), artist) }
        return albums(artistSongs, artistSelector = { it.effectiveAlbumArtist() })
    }

    /**
     * Tracks for a specific album, sorted by disc -> track number -> title.
     *
     * Delegates to the shared [albumTracksInOrder] /
     * [albumTrackComparator] derivation point (`data/AlbumOrdering.kt`), which also carries
     * the mechanism KDoc (disc-fold rationale, `groupTracksByDisc` agreement).
     */
    fun tracksByAlbum(songs: List<Song>, albumId: Long): List<Song> =
        albumTracksInOrder(songs, albumId)

    private fun isUnknown(value: String): Boolean =
        value == "<unknown>" || value.equals("unknown", ignoreCase = true)

    /**
     * The single fold-key derivation. Delegates to the shared [foldForIdentity]
     * (`trim().lowercase(Locale.ROOT)` + NFD-strip of combining diacritics) so the
     * artist-tab cohort key collapses `"Tiësto"`/`"Tiesto"` as well as case-variants.
     * Locale-invariant. The paired predicate [matchesArtist] uses the SAME fold so the
     * detail-view / play-all filters agree with this aggregation (else the merged row
     * would undercount).
     */
    private fun String.foldKey(): String = foldForIdentity()

    /**
     * Most common artist in a track list (handles compilations), keyed by [selector].
     *
     * Cohort election is keyed on
     * `selector(it).foldKey()` (→ [foldForIdentity]: `trim().lowercase(Locale.ROOT)` + diacritic
     * NFD-strip, matching [artists] aggregation identity when bound to the default selector),
     * then the case-and-accent-preserved display
     * exemplar is lifted from the winning cohort's members via [foldedExemplar]
     * (itself passed the same [selector]). Collapses case-variants (`"Madonna"` × N vs
     * `"madonna"` × M) into a single cohort for the election, then returns the
     * most-frequent exact casing within that winning cohort for display.
     *
     * The exemplar election + two-stage fallback
     * (`mostFrequentCasing` → first-occurrence trimmed → fold key) is [foldedExemplar],
     * shared verbatim with [artists]'/[albumArtists]'s inline `.map` bodies. [albums] calls
     * THIS function ([majorityArtist]) for its artist-name election against its own
     * compound `(fold(album), albumId)` groupBy key — see [albums] KDoc for why the
     * `albumId` half of that key stays unfolded (correctness-bearing identity) while the
     * `album` half is folded. See
     * [foldedExemplar] KDoc for the fallback-chain rationale.
     *
     * **Selector parameterization:** [albums] passes
     * through its own `artistSelector` param, which [albumsByAlbumArtist] and the top-level
     * [albums] call (sourced by `PlaybackViewModel.albums`) bind to
     * `{ it.effectiveAlbumArtist() }` so [AlbumSummary.artistName] is elected from the
     * album-artist cohort rather than the raw-artist plurality.
     * `AlbumDetailRoute` / `album_detail` reads that same global, facet-independent
     * [albums] StateFlow by `albumId`, so the detail header moves in lockstep with the
     * Albums-tab row. Only [albumsByArtist] uses the default `selector = { it.artist }`.
     */
    private fun List<Song>.majorityArtist(selector: (Song) -> String = { it.artist }): String {
        val winningKey = groupingBy { selector(it).foldKey() }
            .eachCount().maxByOrNull { it.value }?.key ?: return "<unknown>"
        val winningTracks = filter { selector(it).foldKey() == winningKey }
        return winningTracks.foldedExemplar(selector, fallbackKey = winningKey)
    }

    /**
     * Most-frequent exact-cased trimmed string within this cohort, keyed by [selector].
     *
     * Display selector — paired with the
     * `foldKey()` (→ [foldForIdentity]) aggregation key used by [artists] and
     * [majorityArtist] (both bind the default `selector = { it.artist }`). The exemplar is
     * lifted from RAW member strings, so the folded key never leaks into display — the shown
     * name keeps its case AND accents. Ties resolved by `groupingBy`
     * first-encounter (insertion order of the source list). Returns null only on
     * empty input; callers construct cohorts that are non-empty by
     * construction, so the null branch is a defense-in-depth fallback.
     *
     * **Selector parameterization:**
     * [albumArtists] passes `selector = { it.effectiveAlbumArtist() }` so the
     * display exemplar is elected from the *album-artist* cohort, not the raw-artist
     * plurality. Without this, a cohort keyed on a shared `albumArtist` (e.g. "2Pac")
     * but dominated by one raw-`artist` casing (e.g. "2Pac feat. Dr. Dre") would
     * mislabel itself with the raw-artist plurality string, AND the drill-in predicate
     * (which filters on [Song.effectiveAlbumArtist]) would then resolve to zero songs
     * against that mislabeled name.
     * See `TwinnedRosterTest` assertion #6.
     *
     * Accessor-generic; [foldedExemplar] is the caller-facing wrapper built atop it.
     */
    private fun List<Song>.mostFrequentCasing(selector: (Song) -> String = { it.artist }): String? =
        groupingBy { selector(it).trim() }.eachCount().maxByOrNull { it.value }?.key

    /**
     * Case-preserved display exemplar for a cohort of tracks known to share one fold-key,
     * keyed by [selector]. Single derivation point for the shape shared by
     * [artists], [albumArtists], and [majorityArtist].
     *
     * Two-stage fallback:
     *  1. [mostFrequentCasing] — most-frequent exact-cased trimmed string in the cohort.
     *  2. First-occurrence case-preserved exemplar (`firstOrNull()?.let(selector)?.trim()`)
     *     — structurally unreachable defense-in-depth (only fires if [mostFrequentCasing]
     *     returns null, which cohorts constructed from a non-empty `groupBy` never trigger).
     *
     * [fallbackKey] is the ultimate fallback — the fold key each caller already computed
     * for this cohort ([artists]/[albumArtists] pass the `groupBy` key; [majorityArtist]
     * passes its `winningKey`) — reached only if BOTH stages above return null, provably
     * unreachable under current call sites (a `groupBy`/`groupingBy` value list is never
     * empty).
     */
    private fun List<Song>.foldedExemplar(selector: (Song) -> String, fallbackKey: String): String =
        mostFrequentCasing(selector)
            ?: firstOrNull()?.let(selector)?.trim()
            ?: fallbackKey

    /**
     * Filter songs in-memory against a [FilterState]. Returns input unchanged when the
     * state is empty (identity). AND across facets, OR within facet.
     *
     * Honor-or-refuse posture (charter §I.1): tracks with null in a faceted field are
     * **excluded** (never fabricated) when that facet has any selection. E.g., a track with
     * [Song.bitDepth] = null is excluded from results when [FilterState.bitDepths] is non-empty.
     */
    fun applyFilter(songs: List<Song>, state: FilterState): List<Song> {
        if (state.isEmpty()) return songs
        val nowEpochSec = System.currentTimeMillis() / 1000L
        return songs.filter { song ->
            // AND across facets, OR within facet.
            (state.formats.isEmpty() || song.formatKey?.let { it in state.formats } == true) &&
            (state.lossyLossless.isEmpty() || classifyLossyLossless(song) in state.lossyLossless) &&
            (state.bitDepths.isEmpty() || (song.bitDepth != null && song.bitDepth in state.bitDepths)) &&
            (state.sampleRates.isEmpty() || (song.sampleRate != null && song.sampleRate in state.sampleRates)) &&
            (state.durationBuckets.isEmpty() || classifyDurationBucket(song.durationMs) in state.durationBuckets) &&
            (state.decades.isEmpty() || (song.releaseYear != null && (song.releaseYear / 10) * 10 in state.decades)) &&
            (state.dateAddedBuckets.isEmpty() || classifyDateAddedBucket(song.dateAdded, nowEpochSec) in state.dateAddedBuckets)
        }
    }

    /** Domain-side adapter that delegates to `dedup.fingerprintOf` (single source of truth). */
    private fun fingerprintFromSong(song: Song): String =
        com.voxmachinaaudio.player.data.dedup.fingerprintOf(
            title = song.title,
            artist = song.artist,
            durationMs = song.durationMs,
        )
}

// Facet classifier helpers: stateless pure functions used by MusicRepository.applyFilter and FacetQueryHelper.

/**
 * Classify a song as [LossyLossless.LOSSLESS] or [LossyLossless.LOSSY].
 *
 * Reads [Song.codecClass], the class the `toSong` mappers derive once per row through
 * [com.voxmachinaaudio.player.data.db.codecClassOf]: the codec-priority
 * rule over the MIME, the codec our readers stored, and the DSD union. An ALAC `.m4a`,
 * WMA Lossless, or FLAC in Ogg/MP4/Matroska thus files as
 * Lossless; a μ-law or ADPCM WAV as Lossy; a row with no stored codec classifies by its MIME
 * alone. The projection (LOSSLESS | UNCOMPRESSED → LOSSLESS,
 * LOSSY | UNKNOWN → LOSSY) lives once, in [com.voxmachinaaudio.player.data.db.isLosslessClass],
 * which the Sanctum's [com.voxmachinaaudio.player.data.db.SongDao.countLossless] reads too.
 */
internal fun classifyLossyLossless(song: Song): LossyLossless =
    if (isLosslessClass(song.codecClass)) LossyLossless.LOSSLESS else LossyLossless.LOSSY

/**
 * Classify a track's duration into a [DurationBucket].
 *
 * Boundaries: SHORT < 2m, MEDIUM 2–5m, LONG 5–10m, EPIC > 10m.
 * All durations fall into exactly one bucket.
 */
internal fun classifyDurationBucket(durationMs: Long): DurationBucket = when {
    durationMs in DurationBucket.SHORT.rangeMs -> DurationBucket.SHORT
    durationMs in DurationBucket.MEDIUM.rangeMs -> DurationBucket.MEDIUM
    durationMs in DurationBucket.LONG.rangeMs -> DurationBucket.LONG
    else -> DurationBucket.EPIC
}

/**
 * Classify a track's dateAdded (seconds-since-epoch) into a [DateAddedBucket] relative to
 * [nowEpochSec].
 *
 * [DateAddedBucket.OLDER] acts as the catch-all for tracks older than 1 year.
 */
internal fun classifyDateAddedBucket(dateAddedSec: Long, nowEpochSec: Long): DateAddedBucket {
    val diffDays = (nowEpochSec - dateAddedSec) / 86_400L
    return when {
        diffDays <= 7L -> DateAddedBucket.LAST_7_DAYS
        diffDays <= 30L -> DateAddedBucket.LAST_30_DAYS
        diffDays <= 365L -> DateAddedBucket.LAST_YEAR
        else -> DateAddedBucket.OLDER
    }
}
