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

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

// Internal: also accessed by VoxMachinaApplication.launchFirstCriticalPhase reconciler.
internal val Context.playlistDataStore by preferencesDataStore(name = "playlists")

/**
 * Persisted manual playlists. Each playlist is a named, ordered list of entries.
 * Stored as JSON in DataStore. Lightweight — no Room needed at this scale.
 *
 * Identity is by [Playlist.id] (UUID), not name. Name is display-only.
 *
 * Entries are polymorphic — [PlaylistEntry.Resolved]
 * for songs in the library, [PlaylistEntry.Ghost] for M3U imports or deleted tracks.
 * Backward-compatible with the old `"ids"` JSON format — old playlists auto-migrate
 * on first save.
 */
class PlaylistRepository(private val context: Context) {

    /**
     * A single entry in a playlist. Either a resolved library song or a ghost
     * referencing a track that could not be matched / has been deleted.
     */
    sealed interface PlaylistEntry {
        /** Song exists in the library. [songId] is a library ID (positive MediaStore or negative synthetic filesystem). */
        data class Resolved(val songId: Long) : PlaylistEntry

        /** Track could not be resolved — M3U import miss or deleted file. */
        data class Ghost(
            val originalPath: String,
            val displayTitle: String?,
            val displayArtist: String?,
        ) : PlaylistEntry
    }

    data class Playlist(
        val id: String = UUID.randomUUID().toString(),
        val name: String,
        val entries: List<PlaylistEntry>,
    ) {
        /** Convenience — resolved song IDs only. For existing callsites. */
        val songIds: List<Long> get() = entries.filterIsInstance<PlaylistEntry.Resolved>().map { it.songId }

        /** Count of ghost entries. */
        val ghostCount: Int get() = entries.count { it is PlaylistEntry.Ghost }
    }

    private val KEY_PLAYLISTS = stringPreferencesKey("manual_playlists")

    /** All manual playlists, reactive. */
    val playlists: Flow<List<Playlist>> = context.playlistDataStore.data.map { prefs ->
        val json = prefs[KEY_PLAYLISTS] ?: "[]"
        parsePlaylistsJson(json)
    }

    /** Create a new empty playlist. Rejects duplicate names. */
    suspend fun createPlaylist(name: String) {
        context.playlistDataStore.edit { prefs ->
            val current = parsePlaylistsJson(prefs[KEY_PLAYLISTS] ?: "[]").toMutableList()
            if (current.any { it.name == name }) return@edit
            current.add(Playlist(name = name, entries = emptyList()))
            prefs[KEY_PLAYLISTS] = serializePlaylistsJson(current)
        }
    }

    /** Delete a playlist by ID. */
    suspend fun deletePlaylist(id: String) {
        context.playlistDataStore.edit { prefs ->
            val current = parsePlaylistsJson(prefs[KEY_PLAYLISTS] ?: "[]").toMutableList()
            current.removeAll { it.id == id }
            prefs[KEY_PLAYLISTS] = serializePlaylistsJson(current)
        }
    }

    /** Add songs to a playlist by ID. Wraps each ID as [PlaylistEntry.Resolved]. */
    suspend fun addSongs(playlistId: String, songIds: List<Long>) {
        context.playlistDataStore.edit { prefs ->
            val current = parsePlaylistsJson(prefs[KEY_PLAYLISTS] ?: "[]").toMutableList()
            val idx = current.indexOfFirst { it.id == playlistId }
            if (idx >= 0) {
                val existing = current[idx]
                val newEntries = songIds.map { PlaylistEntry.Resolved(it) }
                current[idx] = existing.copy(entries = existing.entries + newEntries)
            }
            prefs[KEY_PLAYLISTS] = serializePlaylistsJson(current)
        }
    }

    /**
     * Removes ALL resolved entries matching [songId] from the playlist.
     *
     * **songId-scoped, NOT index-scoped.**
     * If the user added the same songId twice into [playlistId] (e.g. "*play
     * this track twice in a row*"), both occurrences are removed together.
     * The per-playlist Clean Up Duplicates action does not call this; it
     * writes through [cullDuplicates].
     *
     * Occurrence-scoped removal of ONE position duplicate lives at
     * [removeResolvedAtomic] / [removeResolvedEntry],
     * used by the swipe-remove path. This songId-scoped remove-all contract is unchanged.
     */
    suspend fun removeSong(playlistId: String, songId: Long) {
        context.playlistDataStore.edit { prefs ->
            val current = parsePlaylistsJson(prefs[KEY_PLAYLISTS] ?: "[]").toMutableList()
            val idx = current.indexOfFirst { it.id == playlistId }
            if (idx >= 0) {
                val existing = current[idx]
                current[idx] = existing.copy(
                    entries = existing.entries.filterNot {
                        it is PlaylistEntry.Resolved && it.songId == songId
                    },
                )
            }
            prefs[KEY_PLAYLISTS] = serializePlaylistsJson(current)
        }
    }

    /**
     * Per-playlist Clean Up Duplicates write: one DataStore `edit` over the
     * pure companion [cullDuplicates]. Drops every resolved entry whose songId is in [dropSongIds]
     * (cross-copy group non-canonicals) and keeps only the first resolved entry of each songId in
     * [collapseSongIds]; Ghosts and everything else stay in place. The write is skipped when nothing
     * changes. Failure handling follows [reorderPlaylists]: cancellation is rethrown, any other
     * exception is logged and answered as [CullResult.Failed] — none escapes to the caller.
     */
    suspend fun cullDuplicates(
        playlistId: String,
        dropSongIds: Set<Long>,
        collapseSongIds: Set<Long>,
    ): CullResult {
        var result: CullResult = CullResult.Unchanged
        try {
            context.playlistDataStore.edit { prefs ->
                val current = parsePlaylistsJson(prefs[KEY_PLAYLISTS] ?: "[]").toMutableList()
                val idx = current.indexOfFirst { it.id == playlistId }
                if (idx < 0) return@edit
                val existing = current[idx]
                val newEntries = PlaylistRepository.cullDuplicates(existing.entries, dropSongIds, collapseSongIds)
                // Same reference means nothing changed — skip the write (no spurious re-emission).
                if (newEntries === existing.entries) return@edit
                current[idx] = existing.copy(entries = newEntries)
                prefs[KEY_PLAYLISTS] = serializePlaylistsJson(current)
                result = CullResult.Applied
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Playlist duplicate cleanup failed: ${e.message}")
            result = CullResult.Failed
        }
        return result
    }

    /** Outcome of [cullDuplicates]. */
    sealed interface CullResult {
        /** Entries were removed and persisted. */
        data object Applied : CullResult

        /** Nothing to remove (or unknown playlist); nothing was written. */
        data object Unchanged : CullResult

        /** The store threw; nothing was written. */
        data object Failed : CullResult
    }

    /**
     * Removes the single [PlaylistEntry.Ghost] at [index] of playlist [playlistId]'s FULL entry
     * list — one DataStore `edit` over the pure companion [removeGhostAt]. Compare-and-remove: it deletes only when the entry there is still a
     * Ghost equal to [expected]; a stale or out-of-range index, an unknown playlist, or a
     * different entry now at [index] refuses, writes nothing, and returns false. [expected] is the
     * STORED Ghost with its raw nullable fields — never one rebuilt from a display projection, or a
     * null-title Ghost would never match.
     *
     * Several Ghosts can share an empty path after an import, so a removal by path (which could only
     * take the first match) cannot say which row the listener swiped; this one addresses the row.
     *
     * @return true when a Ghost was removed.
     */
    suspend fun removeGhostAt(playlistId: String, index: Int, expected: PlaylistEntry.Ghost): Boolean {
        var removed = false
        context.playlistDataStore.edit { prefs ->
            val current = parsePlaylistsJson(prefs[KEY_PLAYLISTS] ?: "[]").toMutableList()
            val idx = current.indexOfFirst { it.id == playlistId }
            if (idx >= 0) {
                val existing = current[idx]
                val newEntries = PlaylistRepository.removeGhostAt(existing.entries, index, expected)
                // The companion returns the same list reference on every refusal — skip the
                // write, as removeResolvedAtomic does, to avoid a spurious Flow re-emission.
                if (newEntries !== existing.entries) {
                    current[idx] = existing.copy(entries = newEntries)
                    prefs[KEY_PLAYLISTS] = serializePlaylistsJson(current)
                    removed = true
                }
            }
        }
        return removed
    }

    /** Remove all ghost entries from a playlist. Also removes Resolved entries
     *  whose song IDs are in [deletedSongIds] (songs deleted from device). */
    suspend fun removeAllGhosts(playlistId: String, deletedSongIds: Set<Long> = emptySet()) {
        context.playlistDataStore.edit { prefs ->
            val current = parsePlaylistsJson(prefs[KEY_PLAYLISTS] ?: "[]").toMutableList()
            val idx = current.indexOfFirst { it.id == playlistId }
            if (idx >= 0) {
                val existing = current[idx]
                current[idx] = existing.copy(
                    entries = existing.entries.filter { entry ->
                        when (entry) {
                            is PlaylistEntry.Ghost -> false
                            is PlaylistEntry.Resolved -> entry.songId !in deletedSongIds
                        }
                    },
                )
            }
            prefs[KEY_PLAYLISTS] = serializePlaylistsJson(current)
        }
    }

    /**
     * Import a playlist with pre-resolved entries (from M3U import). Returns the created
     * [Playlist] — the id the write itself produced and the name it finally carries after
     * de-duplication, captured out of the DataStore `edit` lambda, so a caller never has to
     * look the result up by name. The name de-duplication and
     * the append are [appendImported].
     */
    suspend fun importPlaylist(name: String, entries: List<PlaylistEntry>): Playlist {
        var created: Playlist? = null
        context.playlistDataStore.edit { prefs ->
            val current = parsePlaylistsJson(prefs[KEY_PLAYLISTS] ?: "[]")
            val (updated, appended) = appendImported(current, name, entries)
            created = appended
            prefs[KEY_PLAYLISTS] = serializePlaylistsJson(updated)
        }
        return checkNotNull(created) { "importPlaylist: the DataStore edit block did not run" }
    }

    /** Rename a playlist by ID. Rejects duplicate names. */
    suspend fun renamePlaylist(playlistId: String, newName: String) {
        context.playlistDataStore.edit { prefs ->
            val current = parsePlaylistsJson(prefs[KEY_PLAYLISTS] ?: "[]").toMutableList()
            if (current.any { it.name == newName && it.id != playlistId }) return@edit
            val idx = current.indexOfFirst { it.id == playlistId }
            if (idx >= 0) {
                current[idx] = current[idx].copy(name = newName)
            }
            prefs[KEY_PLAYLISTS] = serializePlaylistsJson(current)
        }
    }

    /**
     * Reorder entries in a playlist by ID. Caller provides the full new entry list.
     *
     * Full-list-replace write path. Kept for general reorder needs. For
     * resolved-track index-based moves, prefer [moveResolvedAtomic] which
     * collapses the read+compute+write into a single DataStore `edit` block
     * to prevent read-modify-write races under rapid sequential calls.
     */
    suspend fun reorderEntries(playlistId: String, newEntries: List<PlaylistEntry>) {
        context.playlistDataStore.edit { prefs ->
            val current = parsePlaylistsJson(prefs[KEY_PLAYLISTS] ?: "[]").toMutableList()
            val idx = current.indexOfFirst { it.id == playlistId }
            if (idx >= 0) {
                current[idx] = current[idx].copy(entries = newEntries)
            }
            prefs[KEY_PLAYLISTS] = serializePlaylistsJson(current)
        }
    }

    /**
     * Atomically move a resolved track entry from [fromResolvedIdx] to
     * [toResolvedIdx] in resolved-list space (Ghost-preserving via the
     * [moveResolvedEntry] companion helper). Read + compute + write happen
     * inside a single [androidx.datastore.preferences.core.edit] block —
     * DataStore's internal mutex guarantees sequential calls each see the
     * previous call's persisted result.
     *
     * Reading via `playlists.first()` and then writing via [reorderEntries] across two
     * separate touches would be a read-modify-write race on rapid sequential calls —
     * multiple concurrently-launched coroutines would all collect the same stale Flow
     * snapshot before any of them had written, each compute a move
     * against that stale baseline, the writes serialize through the
     * mutex but every computation is against the wrong state, and the
     * final persisted order diverges from the listener's intent (a fast drag
     * jumbles the intermediate tracks). This atomic
     * variant collapses the read into the same mutex hold as the write,
     * so each call sees the previous call's effect.
     *
     * Invariant 6 (sole reorder write path) is preserved: this method IS
     * the canonical move-write-path for resolved-index moves of a manual
     * playlist's TRACKS (the order of the playlist cards on the Playlists
     * tab is a different order, written only by [reorderPlaylists]); the bare [reorderEntries] full-list-replace
     * variant remains available for future callers that need batch-style
     * replacement.
     */
    suspend fun moveResolvedAtomic(
        playlistId: String,
        fromResolvedIdx: Int,
        toResolvedIdx: Int,
    ) {
        if (fromResolvedIdx == toResolvedIdx) return
        context.playlistDataStore.edit { prefs ->
            val current = parsePlaylistsJson(prefs[KEY_PLAYLISTS] ?: "[]").toMutableList()
            val idx = current.indexOfFirst { it.id == playlistId }
            if (idx >= 0) {
                val existing = current[idx]
                val newEntries = moveResolvedEntry(
                    existing.entries,
                    fromResolvedIdx,
                    toResolvedIdx,
                )
                // moveResolvedEntry returns the same list reference if the
                // move was a no-op (out-of-bounds, equal-index, or empty).
                // Skip the write in that case to avoid Flow re-emission.
                if (newEntries !== existing.entries) {
                    current[idx] = existing.copy(entries = newEntries)
                    prefs[KEY_PLAYLISTS] = serializePlaylistsJson(current)
                }
            }
        }
    }

    /**
     * Puts the listener's settled order of the manual cards into the slots those playlists already occupy.
     * [orderedIds] are playlist ids in the order the listener left them.
     * One DataStore `edit`: parse, [ShelfOrder.permute], and serialize ONLY if the order changed (the
     * skip-unchanged idiom of [moveResolvedAtomic]), so a drag that nets no change writes nothing. A playlist
     * created by a concurrent edit, or one the settled order did not name, keeps its slot. Only the array order
     * changes; the write is no more lossy than any other manual write, since it shares their parse and
     * serializer (an unknown entry type is dropped by that parse, and an element with no id is given the one
     * the parse minted; both are persisted only when the reorder writes, i.e. answers [ShelfOrderResult.Applied],
     * as in every manual write). [ShelfOrderResult.Applied] holds the full id
     * order as it will be read back.
     *
     * A store whose text cannot be parsed parses to an empty list, so it answers [ShelfOrderResult.Unchanged]
     * with NO write: the only thing between a corrupt store and a wipe. An exception from the store is
     * [ShelfOrderResult.Failed], never swallowed into `Unchanged`.
     */
    suspend fun reorderPlaylists(orderedIds: List<String>): ShelfOrderResult {
        var result: ShelfOrderResult = ShelfOrderResult.Unchanged
        try {
            context.playlistDataStore.edit { prefs ->
                val current = parsePlaylistsJson(prefs[KEY_PLAYLISTS] ?: "[]")
                val sources = ShelfOrder.permute(current.map { it.id }, orderedIds) ?: return@edit
                val reordered = sources.map { current[it] }
                prefs[KEY_PLAYLISTS] = serializePlaylistsJson(reordered)
                result = ShelfOrderResult.Applied(reordered.map { it.id })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Manual playlist reorder failed: ${e.message}")
            result = ShelfOrderResult.Failed
        }
        return result
    }

    /**
     * Atomically remove the resolved-track entry at [resolvedIdx] in resolved-list space
     * (Ghost-preserving via [removeResolvedEntry]). Read + compute + write collapse into a
     * single [androidx.datastore.preferences.core.edit] block — mirrors [moveResolvedAtomic].
     *
     * **Occurrence-scoped:** removes exactly ONE entry at a resolved position, NOT all
     * occurrences of its songId. Contrast [removeSong] (songId-scoped remove-all) — that
     * contract is untouched.
     *
     * The swipe-remove write path for manual playlists, so
     * removing one visible duplicate row does not silently remove both occurrences.
     */
    suspend fun removeResolvedAtomic(
        playlistId: String,
        resolvedIdx: Int,
        expectedSongId: Long,
    ) {
        context.playlistDataStore.edit { prefs ->
            val current = parsePlaylistsJson(prefs[KEY_PLAYLISTS] ?: "[]").toMutableList()
            val idx = current.indexOfFirst { it.id == playlistId }
            if (idx >= 0) {
                val existing = current[idx]
                val newEntries = removeResolvedEntry(existing.entries, resolvedIdx, expectedSongId)
                // removeResolvedEntry returns the same list reference on an out-of-bounds
                // no-op — skip the write to avoid a spurious Flow re-emission.
                if (newEntries !== existing.entries) {
                    current[idx] = existing.copy(entries = newEntries)
                    prefs[KEY_PLAYLISTS] = serializePlaylistsJson(current)
                }
            }
        }
    }

    /**
     * Removes ALL resolved entries whose songId is in [songIds] (plural form of
     * [removeSong]). songId-scoped, NOT index-scoped — same songId-scoped doctrine
     * as [removeSong] at `:130`.
     *
     * Bulk-remove path from
     * [PlaylistSelectionHeader]. Empty [songIds] is a no-op (no DataStore touch).
     *
     * @see filterResolvedNotInSet — pure companion helper that implements the
     * filter; unit-tested in `PlaylistRepositoryTest` (JVM-only, per the
     * established `PlaylistRepositoryRemoveSongSemanticsTest` pattern).
     */
    suspend fun removeSongs(playlistId: String, songIds: List<Long>) {
        if (songIds.isEmpty()) return
        val songIdSet = songIds.toSet()
        context.playlistDataStore.edit { prefs ->
            val current = parsePlaylistsJson(prefs[KEY_PLAYLISTS] ?: "[]").toMutableList()
            val idx = current.indexOfFirst { it.id == playlistId }
            if (idx >= 0) {
                val existing = current[idx]
                current[idx] = existing.copy(
                    entries = filterResolvedNotInSet(existing.entries, songIdSet),
                )
            }
            prefs[KEY_PLAYLISTS] = serializePlaylistsJson(current)
        }
    }

    companion object {
        private const val TAG = "PlaylistRepository"

        /**
         * Exposed for unit testing only. Parse [json] into a list of [Playlist] objects.
         *
         * This is the same implementation as the private [parsePlaylistsJson] instance method.
         * The companion delegation avoids Android Context dependency in JVM tests.
         *
         * @see parsePlaylistsJson
         */
        internal fun parseForTest(json: String): List<Playlist> = parsePlaylistsJsonStatic(json)

        /**
         * Pure filter implementing the [removeSongs] semantic. Removes every
         * [PlaylistEntry.Resolved] whose songId is in [songIds]; Ghosts and
         * non-matching Resolved entries pass through unchanged.
         *
         * Extracted for JVM-only unit testing.
         */
        fun filterResolvedNotInSet(
            entries: List<PlaylistEntry>,
            songIds: Set<Long>,
        ): List<PlaylistEntry> = entries.filterNot {
            it is PlaylistEntry.Resolved && it.songId in songIds
        }

        /**
         * Pure helper that moves a [PlaylistEntry.Resolved] from [fromResolvedIdx]
         * to [toResolvedIdx] in *resolved-list space* (counting only Resolved
         * entries; Ghosts are not addressable). Ghost positions in the original
         * entries list are preserved unchanged.
         *
         * Worked example: `entries = [G, R(a), G, R(b), R(c)]`, move resolved
         * 0 → 2 → `[G, R(b), G, R(c), R(a)]`. The Ghosts at original indices 0
         * and 2 stay put; the Resolved entries at original indices 1, 3, 4 are
         * the three positions the new resolved order is stamped into.
         *
         * Returns [entries] unchanged if any of: `fromResolvedIdx` out of
         * resolved-list bounds, `toResolvedIdx` out of resolved-list bounds,
         * `fromResolvedIdx == toResolvedIdx`. The defensive early-returns are
         * belt-and-suspenders for callers that bypass the UI gate (`null` guard
         * in `rememberReorderableLazyListState` onMove).
         *
         * **Reference-equality contract**: on every no-op path the returned
         * value is the [entries] parameter by reference (`===`); on every
         * successful-move path the returned value is a freshly-allocated
         * `List<PlaylistEntry>` distinct from [entries] (`!==`). The VM-side
         * caller at `PlaybackViewModel.moveTrackInPlaylist` relies on this
         * structural contract for its `if (newEntries !== playlist.entries)`
         * write-skip optimization — do NOT break this when refactoring.
         *
         * Pure helper, no DataStore, no
         * coroutine; unit-tested in `PlaylistRepositoryTest`.
         */
        fun moveResolvedEntry(
            entries: List<PlaylistEntry>,
            fromResolvedIdx: Int,
            toResolvedIdx: Int,
        ): List<PlaylistEntry> {
            // Map: position in resolved-list → original index in entries.
            val resolvedOriginalIndices = entries.withIndex()
                .filter { it.value is PlaylistEntry.Resolved }
                .map { it.index }
            val resolvedList = resolvedOriginalIndices.map { entries[it] }.toMutableList()
            if (fromResolvedIdx !in resolvedList.indices) return entries
            if (toResolvedIdx !in resolvedList.indices) return entries
            if (fromResolvedIdx == toResolvedIdx) return entries
            val moved = resolvedList.removeAt(fromResolvedIdx)
            resolvedList.add(toResolvedIdx, moved)
            // Stamp the new resolved order back into the original positions.
            val result = entries.toMutableList()
            for ((i, originalIdx) in resolvedOriginalIndices.withIndex()) {
                result[originalIdx] = resolvedList[i]
            }
            // `result` is a freshly-allocated MutableList owned by this call;
            // return it directly (no defensive .toList() copy needed — caller
            // never receives the same instance as `entries` on the success path,
            // upholding the reference-equality contract above).
            return result
        }

        /**
         * Pure helper: remove the single
         * [PlaylistEntry.Resolved] at [resolvedIdx] in *resolved-list space* (counting only
         * Resolved entries; Ghosts are not addressable and are preserved at their original
         * positions). The returned list is one entry shorter on success.
         *
         * Worked example: `entries = [G, R(a), G, R(b), R(c)]`, remove resolved 1 (R(b)) →
         * `[G, R(a), G, R(c)]` — the Ghosts stay put; only R(b) is excised.
         *
         * **Reference-equality contract** (identical to [moveResolvedEntry], relied on by
         * [removeResolvedAtomic]'s write-skip): returns [entries] unchanged (`===`) when
         * [resolvedIdx] is out of resolved-list bounds; returns a freshly-allocated list
         * (`!==`) on a successful removal.
         *
         * Occurrence-scoped — the sibling of [moveResolvedEntry]; contrast [removeSong]
         * (songId-scoped, removes ALL occurrences). Unit-tested in `PlaylistRepositoryTest`.
         */
        fun removeResolvedEntry(
            entries: List<PlaylistEntry>,
            resolvedIdx: Int,
            expectedSongId: Long,
        ): List<PlaylistEntry> {
            val resolvedOriginalIndices = entries.withIndex()
                .filter { it.value is PlaylistEntry.Resolved }
                .map { it.index }
            if (resolvedIdx !in resolvedOriginalIndices.indices) return entries
            val originalIdx = resolvedOriginalIndices[resolvedIdx]
            // Identity guard: only remove if the entry at the
            // resolved position STILL has the songId the user swiped. If a concurrent external
            // write (e.g. Clean Up Duplicates) shifted the list so this index now points at a
            // different song, this is a no-op (===) — never a wrong-entry delete.
            if ((entries[originalIdx] as? PlaylistEntry.Resolved)?.songId != expectedSongId) return entries
            val result = entries.toMutableList()
            result.removeAt(originalIdx)
            return result
        }

        /**
         * Pure core of [importPlaylist]: appends a new playlist named
         * [name] (de-duplicated against [current] by appending " (2)", " (3)", and so on) holding
         * [entries], and returns the new list **and the created playlist** — so the caller reads
         * the new id off the write, never by name. Existing playlists are carried over
         * untouched: import creates, it never modifies. Extracted after the
         * [filterResolvedNotInSet] precedent, for JVM-only unit testing.
         */
        fun appendImported(
            current: List<Playlist>,
            name: String,
            entries: List<PlaylistEntry>,
        ): Pair<List<Playlist>, Playlist> {
            var finalName = name
            var suffix = 2
            while (current.any { it.name == finalName }) {
                finalName = "$name ($suffix)"
                suffix++
            }
            val created = Playlist(name = finalName, entries = entries)
            return (current + created) to created
        }

        /**
         * Pure core of [cullDuplicates]: one pass with a seen-set.
         * Drops every [PlaylistEntry.Resolved] whose songId is in [dropSongIds]; for songIds in
         * [collapseSongIds] keeps the FIRST resolved entry and drops later ones. Ghosts and every
         * other entry stay, in order. A songId in both sets is dropped.
         *
         * **Reference-equality contract** (as [removeResolvedEntry]): returns [entries] itself
         * (`===`) when nothing is removed; a freshly-allocated list otherwise.
         */
        fun cullDuplicates(
            entries: List<PlaylistEntry>,
            dropSongIds: Set<Long>,
            collapseSongIds: Set<Long>,
        ): List<PlaylistEntry> {
            if (dropSongIds.isEmpty() && collapseSongIds.isEmpty()) return entries
            val seen = HashSet<Long>()
            val kept = ArrayList<PlaylistEntry>(entries.size)
            for (entry in entries) {
                if (entry is PlaylistEntry.Resolved) {
                    if (entry.songId in dropSongIds) continue
                    if (entry.songId in collapseSongIds && !seen.add(entry.songId)) continue
                }
                kept.add(entry)
            }
            return if (kept.size == entries.size) entries else kept
        }

        /**
         * Pure compare-and-remove of the single [PlaylistEntry.Ghost] at [index] in the full
         * entry list; the DataStore edit over it is the
         * instance [removeGhostAt]. Removes only when the entry at [index]
         * is still a Ghost equal to [expected]; otherwise — stale or out-of-range index, a
         * different entry now there — returns [entries] unchanged (`===`), never a wrong-entry
         * delete. Imports can produce several Ghosts with an empty path, so a removal by path
         * (the first match) could delete a different row than
         * the one the listener swiped; this one addresses the row itself.
         *
         * **Reference-equality contract** (as [removeResolvedEntry]): `===` on every refusal; a
         * freshly-allocated list, one entry shorter, on success.
         */
        fun removeGhostAt(
            entries: List<PlaylistEntry>,
            index: Int,
            expected: PlaylistEntry.Ghost,
        ): List<PlaylistEntry> {
            if (index !in entries.indices) return entries
            if (entries[index] != expected) return entries
            val result = entries.toMutableList()
            result.removeAt(index)
            return result
        }

        /**
         * Serialize playlists to JSON. Always writes the new `"entries"` format.
         * On first save after reading an old-format playlist, this auto-migrates it.
         *
         * A companion `internal` pure function so a golden test can pin the exact bytes.
         */
        internal fun serializePlaylistsJson(playlists: List<Playlist>): String {
            val arr = JSONArray()
            playlists.forEach { pl ->
                val obj = JSONObject()
                obj.put("id", pl.id)
                obj.put("name", pl.name)

                val entriesArr = JSONArray()
                pl.entries.forEach { entry ->
                    val entryObj = JSONObject()
                    when (entry) {
                        is PlaylistEntry.Resolved -> {
                            entryObj.put("type", "resolved")
                            entryObj.put("id", entry.songId)
                        }
                        is PlaylistEntry.Ghost -> {
                            entryObj.put("type", "ghost")
                            entryObj.put("path", entry.originalPath)
                            entry.displayTitle?.let { entryObj.put("title", it) }
                            entry.displayArtist?.let { entryObj.put("artist", it) }
                        }
                    }
                    entriesArr.put(entryObj)
                }
                obj.put("entries", entriesArr)

                arr.put(obj)
            }
            return arr.toString()
        }
    }


    /**
     * Deserialize playlists from JSON. Supports two formats:
     * - **Old format** (`"ids": [1,2,3]`): wraps each Long as [PlaylistEntry.Resolved].
     * - **New format** (`"entries": [...]`): polymorphic array with type discriminator.
     *
     * Old-format read code stays forever as a backward-compatibility fallback.
     *
     * **Forward-compat:**
     * Unknown entry type values are skipped with a log warning rather than throwing
     * [org.json.JSONException]. An unknown `"type"` falling into the
     * `else` branch would attempt `entryObj.getLong("id")` — throwing [JSONException] if
     * the field was absent, which the outer catch would swallow as `emptyList()`,
     * silently destroying the entire playlist file. Future entry types (e.g. `"pending"`)
     * are forward-compatible: they are dropped gracefully from
     * the deserialized result and the rest of the playlist is preserved.
     */
    private fun parsePlaylistsJson(json: String): List<Playlist> =
        parsePlaylistsJsonStatic(json)
}

// Package-internal JSON parsing — exposed for unit testing via PlaylistRepository.parseForTest

/**
 * Pure JSON deserializer shared by the [PlaylistRepository] instance method and the
 * companion test hook ([PlaylistRepository.parseForTest]).
 *
 * Extracted as a package-private top-level function so JVM unit tests can invoke
 * deserialization without an Android [Context] or DataStore scaffolding.
 *
 * **Forward-compat:**
 * Unknown entry type values are skipped with a log warning rather than throwing
 * [org.json.JSONException]. The outer catch-all still guards against malformed JSON at
 * the playlist level — a corrupt playlist block returns [emptyList] rather than
 * propagating the exception to DataStore's reactive flow.
 */
internal fun parsePlaylistsJsonStatic(json: String): List<PlaylistRepository.Playlist> {
    return try {
        val arr = JSONArray(json)
        (0 until arr.length()).map { i ->
            val obj = arr.getJSONObject(i)
            val name = obj.getString("name")
            val id = obj.optString("id").ifEmpty { UUID.randomUUID().toString() }

            val entries = if (obj.has("entries")) {
                // New format — polymorphic entries
                val entriesArr = obj.getJSONArray("entries")
                (0 until entriesArr.length()).mapNotNull { j ->
                    val entryObj = entriesArr.getJSONObject(j)
                    val entryType = entryObj.optString("type")
                    when (entryType) {
                        "resolved" -> PlaylistRepository.PlaylistEntry.Resolved(entryObj.getLong("id"))
                        "ghost" -> PlaylistRepository.PlaylistEntry.Ghost(
                            originalPath = entryObj.getString("path"),
                            displayTitle = entryObj.optString("title").ifEmpty { null },
                            displayArtist = entryObj.optString("artist").ifEmpty { null },
                        )
                        else -> {
                            // Forward-compat: unknown entry types (e.g. "pending")
                            // are skipped rather than throwing.
                            Log.w("PlaylistRepository", "Unknown PlaylistEntry type '$entryType' — skipping (forward-compat)")
                            null
                        }
                    }
                }
            } else {
                // Old format — plain Long array, wrap as Resolved
                val idsArr = obj.getJSONArray("ids")
                (0 until idsArr.length()).map { j ->
                    PlaylistRepository.PlaylistEntry.Resolved(idsArr.getLong(j))
                }
            }

            PlaylistRepository.Playlist(id, name, entries)
        }
    } catch (e: Exception) {
        emptyList()
    }
}
