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

package com.voxmachinaaudio.player.data.resolver

import android.content.Context
import android.net.Uri
import com.voxmachinaaudio.player.audio.diagnostics.LibraryResolutionDiagnostics
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity
import com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity
import com.voxmachinaaudio.player.data.preferences.CanonicalPreference
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import java.io.FileNotFoundException

/**
 * **DEPRECATED.** This class is no longer reachable from any playback dispatch path. It is
 * **retained as test-compile scaffolding only** so the live test file
 * [LibraryPlaybackResolverTest] continues to compile. Do not call this class from new code.
 *
 * Graceful-fallback library-resolution primitive. Stateless, dispatcher-agnostic, pure-Kotlin
 * except for a single Android edge: the file-existence probe via
 * [Context.contentResolver].
 *
 *  - When a request's `songId` pointed at a dead physical file but the file's logical group had a
 *    surviving member, the surviving member was dispatched and the substitution was surfaced via
 *    [LibraryResolutionDiagnostics].
 *  - Zero surviving members → null result.
 *  - Cache invalidation: keyed on `(songId, scanGeneration)`.
 *
 * Threading: [resolveBatch] is a regular function, intended to be invoked from a
 * `withContext(Dispatchers.IO) { ... }` block.
 */
open class LibraryPlaybackResolver(
    private val context: Context?,
    /**
     * Cache of `(songId, scanGeneration, canonicalPreference)` → resolved
     * request (or null when zero surviving members). Owned by the caller
     * (ViewModel) so the cache survives across resolver invocations within
     * the same scan generation AND the same Canonical Preference.
     *
     * **Preference component:**
     * a preference change must invalidate the fallback cache or Library
     * shows recency-canonical while the resolver substitutes a
     * bitDepth-canonical when the canonical is dead — the Listener hears
     * a different copy than displayed. Including the preference ordinal
     * in the cache key produces clean invalidation: a tap on a different
     * pill produces fresh keys, and the previous-preference entries
     * remain harmlessly untouched until cache-pruning by scanGeneration
     * naturally evicts them.
     */
    private val cache: MutableMap<CacheKey, OneFilePlaybackRequest?>,
) {

    /**
     * Cache key — `songId × scanGeneration × canonicalPreferenceOrdinal`.
     * Ordinal (not enum reference) keeps the key Comparable / Hashable
     * with no enum-reflection cost in tight loops.
     */
    data class CacheKey(
        val songId: Long,
        val scanGeneration: Long,
        val preferenceOrdinal: Int,
    )

    /**
     * Evict every cache entry whose `scanGeneration` is strictly less than
     * [currentGeneration].
     *
     * Retained for test compile only; production code never reaches it.
     *
     * Bounds cache growth after each `LibrarySyncManager.sync()` completion (at 50k songs ×
     * 10 scans × 3 preferences the cache would otherwise accumulate ~1.5M dead entries).
     */
    fun evictStaleGenerations(currentGeneration: Long) {
        val it = cache.entries.iterator()
        while (it.hasNext()) {
            if (it.next().key.scanGeneration < currentGeneration) it.remove()
        }
    }

    /**
     * Result of resolving a batch of requests.
     *
     * **DEPRECATED:** `skippedCount` and `survivedOriginalIndices` no longer have callers in
     * the playback path.
     *
     * @param resolved                    Resolved + alive requests in the
     *                                    same relative order as the input:
     *                                    requests whose original
     *                                    songId either had no membership row,
     *                                    was alive on disk, or had a
     *                                    substituted alive sibling.
     * @param skippedCount                Count of input requests
     *                                    skipped (zero-survivor groups). No longer used.
     * @param survivedOriginalIndices     Parallel to [resolved]
     *                                    — index into the original input list
     *                                    that produced each survivor. Length
     *                                    equals `resolved.size`. No longer used.
     */
    data class BatchResult(
        val resolved: List<OneFilePlaybackRequest>,
        val skippedCount: Int,
        val survivedOriginalIndices: List<Int>,
    )

    /**
     * Resolve a batch of [requests] against the current library snapshot.
     *
     * @param songs           Current physical-song snapshot (e.g.
     *                        `allSongsUnfiltered.value`). Used to resolve
     *                        sibling URIs.
     * @param memberships     Current `song_logical_membership` snapshot.
     * @param overrides       Current `user_dedup_overrides` snapshot.
     * @param scanGeneration  Current generation token from
     *                        [com.voxmachinaaudio.player.data.LibrarySyncManager.scanGeneration].
     *                        Combined with songId for cache keying.
     */
    fun resolveBatch(
        requests: List<OneFilePlaybackRequest>,
        songs: List<Song>,
        memberships: List<SongLogicalMembershipEntity>,
        overrides: List<UserDedupOverrideEntity>,
        scanGeneration: Long,
        canonicalPreference: CanonicalPreference = CanonicalPreference.HighestBitDepth,
    ): BatchResult {
        if (requests.isEmpty()) return BatchResult(emptyList(), 0, emptyList())

        val songById: Map<Long, Song> = songs.associateBy { it.id }
        val groupBySong: Map<Long, Long> = memberships.associate { it.songId to it.logicalSongId }
        val membersByGroup: Map<Long, List<Long>> =
            memberships.groupBy({ it.logicalSongId }, { it.songId })
        val overrideByFingerprint: Map<String, UserDedupOverrideEntity> =
            overrides.associateBy { it.fingerprint }
        val comparator = canonicalComparator(canonicalPreference)

        val resolved = ArrayList<OneFilePlaybackRequest>(requests.size)
        val survivedIndices = ArrayList<Int>(requests.size)
        var skipped = 0

        for ((index, request) in requests.withIndex()) {
            val key = CacheKey(request.id, scanGeneration, canonicalPreference.ordinal)
            val cached: OneFilePlaybackRequest? = if (cache.containsKey(key)) cache[key] else null
            val cacheHit = cache.containsKey(key)

            val out: OneFilePlaybackRequest? = if (cacheHit) {
                cached
            } else {
                val resolvedRequest = resolveSingle(
                    request, songById, groupBySong, membersByGroup, overrideByFingerprint, comparator,
                )
                cache[key] = resolvedRequest
                resolvedRequest
            }

            if (out == null) {
                skipped += 1
            } else {
                resolved.add(out)
                survivedIndices.add(index)
            }
        }

        return BatchResult(resolved, skipped, survivedIndices)
    }

    /**
     * Canonical-selection comparator — MUST agree with
     * [com.voxmachinaaudio.player.data.MusicRepository.canonicalComparator]
     * (without alignment, the
     * Listener hears a different copy than displayed when the canonical
     * is dead). Inlined here (rather than calling MusicRepository) because
     * the resolver is stateless / repository-agnostic by design and held
     * in the ViewModel scope alongside the cache.
     */
    private fun canonicalComparator(preference: CanonicalPreference): Comparator<Song> {
        val byBitDepth: Comparator<Song> =
            compareByDescending { it.bitDepth ?: Int.MIN_VALUE }
        // byDateModified routes through
        // [com.voxmachinaaudio.player.data.recencyWitness] with SortToBottom
        // semantics. The `.thenByDescending { dateAdded }` tail is
        // intentionally dropped. `nowSec` is hoisted once per invocation.
        // Must remain in lockstep with MusicRepository.canonicalComparator
        // (same canonical for same input).
        val nowSec = System.currentTimeMillis() / 1000
        val byDateModified: Comparator<Song> =
            compareByDescending {
                com.voxmachinaaudio.player.data.recencyWitness(
                    it, nowSec, com.voxmachinaaudio.player.data.FallbackPolicy.SortToBottom,
                )
            }
        val byFileSize: Comparator<Song> =
            compareByDescending { it.fileSize ?: Long.MIN_VALUE }

        val composed: Comparator<Song> = when (preference) {
            CanonicalPreference.HighestBitDepth ->
                byBitDepth.then(byDateModified).then(byFileSize)
            CanonicalPreference.MostRecent ->
                byDateModified.then(byBitDepth).then(byFileSize)
            CanonicalPreference.LargestFile ->
                byFileSize.then(byBitDepth).then(byDateModified)
        }
        return composed.thenBy { it.id }
    }

    private fun resolveSingle(
        request: OneFilePlaybackRequest,
        songById: Map<Long, Song>,
        groupBySong: Map<Long, Long>,
        membersByGroup: Map<Long, List<Long>>,
        overrideByFingerprint: Map<String, UserDedupOverrideEntity>,
        comparator: Comparator<Song>,
    ): OneFilePlaybackRequest? {
        val originalId = request.id

        // Path 1: songId not in any logical group → use original verbatim.
        // Probe the original URI; if alive, dispatch as-is. If dead AND the
        // song has no membership, no surviving sibling exists by definition
        // — return null (skip-before-dispatch).
        val groupId = groupBySong[originalId]
        if (groupId == null) {
            return if (probeAlive(request.uriString)) request else null
        }

        // Path 2: in a logical group. Probe original first; if alive, no
        // substitution needed — return verbatim WITHOUT a libraryResolution
        // diagnostic (null on non-substitution).
        if (probeAlive(request.uriString)) return request

        // Path 3: original is dead. Pick a surviving sibling per the
        // canonical-copy policy (group-membership-validated). Single filter
        // structurally excludes the dead original AND probes liveness exactly
        // once per remaining member.
        val memberIds = membersByGroup[groupId] ?: return null
        val aliveMembers: List<Song> = memberIds
            .mapNotNull { songById[it] }
            .filter { it.id != originalId && probeAlive(it.uri) }

        if (aliveMembers.isEmpty()) return null

        // Apply canonical-copy policy — must agree with MusicRepository's
        // policy projection so the resolver fallback matches the Library
        // view.
        //   (a) override (validated against group membership)
        //   (b) primary tiebreaker per CanonicalPreference
        //   (c) secondary fixed sequence skipping primary
        //   (d) lowest songId
        val firstMember = songById[memberIds.first()] ?: aliveMembers.first()
        val fp = fingerprintFromSong(firstMember)
        val override = overrideByFingerprint[fp]
        val overrideId = override?.canonicalSongId

        val canonical: Song = run {
            if (overrideId != null && overrideId in memberIds) {
                aliveMembers.firstOrNull { it.id == overrideId }
            } else null
        } ?: aliveMembers.sortedWith(comparator).first()

        return request.copy(
            id = canonical.id,
            uriString = canonical.uri,
            displayName = canonical.title.ifBlank { request.displayName },
            artist = canonical.artist,
            album = canonical.album,
            albumArtUri = canonical.albumArtUri,
            mimeType = canonical.mimeType,
            // Scrobble metadata stays attached to the original intent —
            // the user wanted to play the song, not the file. Carry as-is.
            scrobbleMetadata = request.scrobbleMetadata,
            libraryResolution = LibraryResolutionDiagnostics(
                originalSongId = originalId,
                playedSongId = canonical.id,
                logicalSongId = groupId,
            ),
        )
    }

    /**
     * Test-friendly: subclasses (test fakes) override [openInputStreamOrNull]
     * to bypass the real [Context]; production uses ContentResolver.
     */
    protected open fun probeAlive(uriString: String): Boolean {
        if (uriString.isBlank()) return false
        return try {
            openInputStreamOrNull(uriString)?.close()
            true
        } catch (_: FileNotFoundException) {
            false
        } catch (_: SecurityException) {
            // Permission revoked since the URI was indexed — treated as dead
            // for resolver purposes (the user cannot play it either).
            false
        } catch (_: Exception) {
            // Any other failure is also "cannot play" from the engine's
            // perspective; substitution is preferable to dispatch-then-fail.
            false
        }
    }

    /**
     * Extension point — open the URI via [Context.contentResolver] in
     * production. Tests inject a [MutableMap] cache pre-populated with
     * known resolutions to bypass file probing entirely.
     */
    protected open fun openInputStreamOrNull(uriString: String): java.io.InputStream? {
        val ctx = context ?: return null
        return runCatching {
            ctx.contentResolver.openInputStream(Uri.parse(uriString))
        }.getOrNull()
    }

    /** Domain-side adapter that delegates to `dedup.fingerprintOf` (single source of truth). */
    private fun fingerprintFromSong(song: Song): String =
        com.voxmachinaaudio.player.data.dedup.fingerprintOf(
            title = song.title,
            artist = song.artist,
            durationMs = song.durationMs,
        )
}
