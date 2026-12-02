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

import com.voxmachinaaudio.player.audio.diagnostics.LibraryResolutionDiagnostics
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity
import com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [LibraryPlaybackResolver] — the graceful-fallback library
 * resolver primitive (Rite of Collation Gate 2 commit D).
 *
 * **HISTORICAL — Rite of Excision Gate B (2026-05-15) retired the resolver
 * from the playback path.** The class under test is now unreachable from
 * any production caller; this test file is retained alongside the class as
 * compile-scaffolding until a janitorial follow-up rite deletes both
 * together. The historical contract described below is preserved for the
 * audit trail — it no longer describes runtime behavior.
 *
 * ---
 *
 * **TA1** — Resolver behavior across five named cases:
 *  - non-grouped alive original → pass-through (no libraryResolution).
 *  - grouped alive original → pass-through.
 *  - grouped dead original with surviving sibling → substitute + diagnostic.
 *  - grouped dead original with no survivors → null (skip-before-dispatch).
 *  - cache invalidation across scanGeneration increments.
 *
 * **TA2 (HISTORICAL)** — Pre-Excision contract: a Listener whose canonical
 * copy was deleted between scans heard the surviving copy without an error
 * toast or playback gap. A Listener whose entire logical group was deleted
 * did not see a playback error or stuck queue — the unplayable track was
 * skipped before dispatch with an honest toast, the rest of the batch
 * played. **Post-Excision: substitution is struck; dead URIs fail at engine
 * and surface as error cards via the standard pipeline; auto-advance via
 * `SessionOutcome.SKIPPED`.**
 *
 * **TA3 (HISTORICAL)** — Pre-Excision: graceful-fallback at the playback
 * layer (`diag.X1` Silence Is Data); skip-before-dispatch invariant for
 * zero-survivor groups; cache-key-includes-generation invariant for
 * sync-driven invalidation. **Post-Excision: none of these invariants
 * govern the playback path — they only describe the now-orphaned resolver
 * class's internal behavior.**
 *
 * Rite of Collation — Gate 2 (commit E). Retired by Rite of Excision Gate B
 * (2026-05-15).
 *
 * Structural note (HISTORICAL): the resolver's blocking primitive
 * ([LibraryPlaybackResolver.probeAlive]) was historically called only inside
 * the ViewModel's `withContext(Dispatchers.IO) { ... }` block in
 * `PlaybackViewModel.resolveBatch` (since deleted by Excision Gate B); the
 * engine pacing thread observed only the resolved [OneFilePlaybackRequest]
 * list. The non-suspend public funnel `resolveBatch` could not be called
 * from within the engine's session-build / pacing path because the ViewModel
 * did not export it to engine code. Charter D1 + §I.6 preservation.
 */
class LibraryPlaybackResolverTest {

    private val aliveSet = mutableSetOf<String>()

    private fun resolverWithAliveUris(
        cache: MutableMap<LibraryPlaybackResolver.CacheKey, OneFilePlaybackRequest?> = HashMap(),
    ): LibraryPlaybackResolver = object : LibraryPlaybackResolver(context = null, cache = cache) {
        override fun probeAlive(uriString: String): Boolean = uriString in aliveSet
    }

    private fun song(
        id: Long,
        title: String = "T",
        artist: String = "A",
        album: String = "Alb",
        durationMs: Long = 200_000L,
        mimeType: String? = "audio/flac",
        bitDepth: Int? = 16,
        dateAdded: Long = 100L,
    ): Song = Song(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumId = 0L,
        durationMs = durationMs,
        uri = "content://stub/$id",
        albumArtUri = null,
        folderPath = "/m",
        dateAdded = dateAdded,
        bitDepth = bitDepth,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = mimeType,
        isDsd = false,
        trackNumber = 1,
        discNumber = 1,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
    )

    private fun req(id: Long, uri: String = "content://stub/$id"): OneFilePlaybackRequest =
        OneFilePlaybackRequest(id = id, uriString = uri, displayName = "Track $id")

    // ---- Pass-through cases ---------------------------------------------

    /**
     * Original is alive AND not in any logical group → pass-through, no
     * libraryResolution diagnostic.
     */
    @Test
    fun `non-grouped alive request passes through with null libraryResolution`() {
        aliveSet += "content://stub/1"
        val r = resolverWithAliveUris()
        val out = r.resolveBatch(
            requests = listOf(req(1)),
            songs = listOf(song(1)),
            memberships = emptyList(),
            overrides = emptyList(),
            scanGeneration = 0L,
        )
        assertEquals(1, out.resolved.size)
        assertEquals(0, out.skippedCount)
        assertNull(out.resolved.first().libraryResolution)
    }

    /**
     * Original is alive AND a member of a logical group → pass-through, no
     * libraryResolution diagnostic. The substitution path only fires when
     * the original is dead.
     */
    @Test
    fun `grouped alive request passes through with null libraryResolution`() {
        aliveSet += "content://stub/1"
        val r = resolverWithAliveUris()
        val ms = listOf(SongLogicalMembershipEntity(songId = 1L, logicalSongId = 10L))
        val out = r.resolveBatch(
            requests = listOf(req(1)),
            songs = listOf(song(1)),
            memberships = ms,
            overrides = emptyList(),
            scanGeneration = 0L,
        )
        assertEquals(1, out.resolved.size)
        assertNull(out.resolved.first().libraryResolution)
    }

    // ---- Substitution case ----------------------------------------------

    /**
     * **ResolverDeadCanonicalSubstitutionTest** — original songId is dead,
     * but a surviving sibling within the logical group exists. The resolver
     * substitutes the sibling and surfaces the substitution in the
     * libraryResolution diagnostic carrier.
     *
     * TA2: Listener whose canonical was deleted between scans hears the
     * surviving copy without error or gap; the diagnostic export records
     * the substitution honestly.
     * TA3: graceful-fallback at the playback layer (`diag.X1` Silence Is
     * Data — substitution surfaces in export, which is what makes it lawful).
     */
    @Test
    fun `dead original with surviving sibling — resolver substitutes with diagnostic`() {
        // Songs 1 and 2 in the same logical group; song-1 is dead, song-2 alive.
        aliveSet += "content://stub/2"
        val r = resolverWithAliveUris()
        val ms = listOf(
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 10L),
        )
        val out = r.resolveBatch(
            requests = listOf(req(1)),
            songs = listOf(song(1, bitDepth = 16), song(2, bitDepth = 16, dateAdded = 200L)),
            memberships = ms,
            overrides = emptyList(),
            scanGeneration = 0L,
        )
        assertEquals(1, out.resolved.size)
        val resolved = out.resolved.first()
        assertEquals(2L, resolved.id)
        assertEquals("content://stub/2", resolved.uriString)
        val diag = assertNotNull("libraryResolution must be populated on substitution", resolved.libraryResolution)
        // Smart-cast — assertNotNull does not narrow Kotlin nullability;
        // re-read defensively.
        val ld: LibraryResolutionDiagnostics = resolved.libraryResolution!!
        assertEquals(1L, ld.originalSongId)
        assertEquals(2L, ld.playedSongId)
        assertEquals(10L, ld.logicalSongId)
    }

    // ---- Zero-survivor case --------------------------------------------

    /**
     * **ResolverZeroSurvivorsSkipBeforeDispatchTest (singular)** — entire
     * logical group is dead. Resolver returns null result for the request;
     * caller filters out and surfaces the singular toast.
     */
    @Test
    fun `dead original with no surviving sibling — resolver returns null and increments skipped`() {
        // Group with two members; both dead.
        val r = resolverWithAliveUris()
        val ms = listOf(
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 10L),
        )
        val out = r.resolveBatch(
            requests = listOf(req(1)),
            songs = listOf(song(1), song(2)),
            memberships = ms,
            overrides = emptyList(),
            scanGeneration = 0L,
        )
        assertEquals(0, out.resolved.size)
        assertEquals(1, out.skippedCount)
    }

    /**
     * **ResolverZeroSurvivorsSkipBeforeDispatchTest (plural batch)** — three
     * dead requests + two alive in the same batch. Resolved list contains
     * exactly the alive requests; skippedCount = 3 (plural toast).
     */
    @Test
    fun `mixed batch — alive requests pass and dead-with-no-survivor requests are filtered`() {
        aliveSet += "content://stub/3"
        aliveSet += "content://stub/5"
        val r = resolverWithAliveUris()
        // Songs 1, 2 dead with no surviving group siblings; song 3 alive solo;
        // song 4 dead with no group; song 5 alive solo.
        val ms = listOf(
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 11L),
            // 3, 4, 5 are not grouped.
        )
        val out = r.resolveBatch(
            requests = listOf(req(1), req(2), req(3), req(4), req(5)),
            songs = (1L..5L).map { song(it) },
            memberships = ms,
            overrides = emptyList(),
            scanGeneration = 0L,
        )
        assertEquals(2, out.resolved.size)
        assertEquals(3, out.skippedCount)
        assertTrue(out.resolved.any { it.id == 3L })
        assertTrue(out.resolved.any { it.id == 5L })
    }

    /** Empty batch is the no-op identity. */
    @Test
    fun `empty batch returns empty result`() {
        val r = resolverWithAliveUris()
        val out = r.resolveBatch(emptyList(), emptyList(), emptyList(), emptyList(), 0L)
        assertEquals(0, out.resolved.size)
        assertEquals(0, out.skippedCount)
        assertEquals(0, out.survivedOriginalIndices.size)
    }

    // ---- Survived-original-indices mapping (Regent P1 2026-04-30 regression) -------

    /**
     * **BatchResultSurvivedIndices regression test** — `BatchResult` exposes
     * a parallel index mapping so callers can remap a queue start-index
     * after filtering. Without this, the original startIndex shifts when
     * any earlier track is skipped — the user taps a song, but Vox starts
     * playback on a *later* track. Same bug for `startBitPerfectPlayback`.
     *
     * TA1: pure-function correctness of `survivedOriginalIndices`.
     * TA2: a Listener whose third song was skipped due to a dead group
     * still hears playback start on the song they actually tapped — never
     * on the song that happened to slide forward into that index.
     * TA3: original-index-preservation invariant of the resolver's
     * batch-filter operation.
     */
    @Test
    fun `survivedOriginalIndices preserves original positions across filtering`() {
        // 1 alive, 2 dead with no surviving sibling, 3-5 alive.
        aliveSet += "content://stub/1"
        aliveSet += "content://stub/3"
        aliveSet += "content://stub/4"
        aliveSet += "content://stub/5"
        val r = resolverWithAliveUris()
        // Song 2 is in a logical group with itself only, all dead — zero survivors.
        val ms = listOf(SongLogicalMembershipEntity(songId = 2L, logicalSongId = 99L))
        val out = r.resolveBatch(
            requests = listOf(req(1), req(2), req(3), req(4), req(5)),
            songs = (1L..5L).map { song(it) },
            memberships = ms,
            overrides = emptyList(),
            scanGeneration = 0L,
        )
        assertEquals(4, out.resolved.size)
        assertEquals(1, out.skippedCount)
        // Survived indices must be the original positions of [1, 3, 4, 5] →
        // 0, 2, 3, 4 in the input list. The skipped song 2 was at index 1.
        assertEquals(listOf(0, 2, 3, 4), out.survivedOriginalIndices)
    }

    /**
     * **BatchResult emits empty survivedOriginalIndices when batch is
     * non-empty but all skipped** — caller defensive path test.
     */
    @Test
    fun `survivedOriginalIndices is empty when every request is skipped`() {
        // No songs alive. Every request hits a zero-survivor logical group.
        val r = resolverWithAliveUris()
        val ms = listOf(
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 11L),
        )
        val out = r.resolveBatch(
            requests = listOf(req(1), req(2)),
            songs = (1L..2L).map { song(it) },
            memberships = ms,
            overrides = emptyList(),
            scanGeneration = 0L,
        )
        assertEquals(0, out.resolved.size)
        assertEquals(2, out.skippedCount)
        assertEquals(0, out.survivedOriginalIndices.size)
    }

    // ---- Cache eviction across generations (Scrutator P2 v8.1 regression) ----

    /**
     * **Cache eviction regression** — the resolver cache must not grow
     * unbounded across `scanGeneration` bumps. Without eviction, a
     * library re-sync (which always bumps generation) leaves the prior
     * generation's entries in the map permanently — with 50k songs × 10
     * scans × 3 preferences this accumulates ~1.5M dead entries.
     *
     * TA1: `evictStaleGenerations(currentGeneration)` removes every
     * cache entry whose `scanGeneration < currentGeneration`, leaving
     * entries at the current generation untouched.
     * TA2: a Listener whose library re-syncs many times across a long
     * session does not see the resolver's memory grow unboundedly.
     * TA3: cache-bounded-by-current-generation invariant.
     */
    @Test
    fun `evictStaleGenerations removes prior-generation entries only`() {
        val cache = HashMap<LibraryPlaybackResolver.CacheKey, OneFilePlaybackRequest?>()
        // Seed cache with three generations × two preferences.
        for (gen in listOf(0L, 1L, 2L)) {
            for (pref in listOf(0, 1)) {
                cache[LibraryPlaybackResolver.CacheKey(songId = 100L, scanGeneration = gen, preferenceOrdinal = pref)] = req(100)
            }
        }
        assertEquals(6, cache.size)

        val r = resolverWithAliveUris(cache)
        // Bump to generation 2 — entries at gen 0 and gen 1 must drop.
        r.evictStaleGenerations(currentGeneration = 2L)

        assertEquals(2, cache.size)
        assertTrue(cache.keys.all { it.scanGeneration == 2L })
    }

    /** Eviction is a no-op when nothing is stale. */
    @Test
    fun `evictStaleGenerations is no-op when all entries match current generation`() {
        val cache = HashMap<LibraryPlaybackResolver.CacheKey, OneFilePlaybackRequest?>()
        cache[LibraryPlaybackResolver.CacheKey(songId = 1L, scanGeneration = 5L, preferenceOrdinal = 0)] = req(1)
        cache[LibraryPlaybackResolver.CacheKey(songId = 2L, scanGeneration = 5L, preferenceOrdinal = 1)] = req(2)
        val r = resolverWithAliveUris(cache)
        r.evictStaleGenerations(currentGeneration = 5L)
        assertEquals(2, cache.size)
    }

    /**
     * **survivedOriginalIndices mirrors a substituted-but-survived
     * resolution** — substitution preserves the original index because the
     * substituted request was emitted at the same input position.
     */
    @Test
    fun `survivedOriginalIndices includes substituted-via-canonical-fallback rows`() {
        // Original songId=1 dead; surviving sibling songId=2 alive in the same group.
        aliveSet += "content://stub/2"
        val r = resolverWithAliveUris()
        val ms = listOf(
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 10L),
        )
        val out = r.resolveBatch(
            requests = listOf(req(1)),
            songs = listOf(song(1, bitDepth = 16), song(2, bitDepth = 24)),
            memberships = ms,
            overrides = emptyList(),
            scanGeneration = 0L,
        )
        assertEquals(1, out.resolved.size)
        assertEquals(0, out.skippedCount)
        assertEquals(listOf(0), out.survivedOriginalIndices)
    }

    // ---- Cache invalidation --------------------------------------------

    /**
     * **ScanGenerationCacheInvalidationTest** — a fresh-deleted canonical
     * does not resolve to a stale URI from cache after rescan. The cache
     * key includes the generation; an increment makes prior entries
     * unreachable, forcing a fresh probe + recomputation.
     *
     * TA2: after a library rescan, the resolver does not dispatch a stale
     * URI to the engine.
     * TA3: cache-key-includes-generation invariant.
     */
    @Test
    fun `cache invalidation — generation bump forces re-probe`() {
        aliveSet += "content://stub/1"
        val cache = HashMap<LibraryPlaybackResolver.CacheKey, OneFilePlaybackRequest?>()
        val r = resolverWithAliveUris(cache)
        // Generation 0: alive → cached as alive.
        run {
            val out = r.resolveBatch(
                requests = listOf(req(1)),
                songs = listOf(song(1)),
                memberships = emptyList(),
                overrides = emptyList(),
                scanGeneration = 0L,
            )
            assertEquals(1, out.resolved.size)
        }
        // Now uri 1 dies. Generation NOT bumped — cache should still report alive.
        aliveSet -= "content://stub/1"
        run {
            val out = r.resolveBatch(
                requests = listOf(req(1)),
                songs = listOf(song(1)),
                memberships = emptyList(),
                overrides = emptyList(),
                scanGeneration = 0L,
            )
            // Stale cache hit returns the prior resolution.
            assertEquals(1, out.resolved.size)
        }
        // Bump generation — cache miss, fresh probe, dead → null result, skipped.
        run {
            val out = r.resolveBatch(
                requests = listOf(req(1)),
                songs = listOf(song(1)),
                memberships = emptyList(),
                overrides = emptyList(),
                scanGeneration = 1L,
            )
            assertEquals(0, out.resolved.size)
            assertEquals(1, out.skippedCount)
        }
    }

    // ---- Diagnostic-carrier invariants ----------------------------------

    /**
     * **PlaybackDiagnosticsLibraryResolutionPopulatedTest (per-request)** —
     * substitution writes a non-null carrier on the resolved request;
     * non-substitution writes null. The static-tier overwrite semantics
     * (verbatim INCLUDING null, never OR-ed) at session-build time is the
     * engine-side test in `EngineDiagnosticsPublisher` / `setStaticTier`
     * — already exercised by the existing exporter test post-commit-A; here
     * we cover the upstream invariant.
     */
    @Test
    fun `non-substituted carries null libraryResolution and substituted carries non-null`() {
        // Track A: dead, sibling alive → substituted (non-null).
        // Track B: alive, ungrouped → pass-through (null).
        aliveSet += "content://stub/2"
        aliveSet += "content://stub/3"
        val r = resolverWithAliveUris()
        val ms = listOf(
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 10L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 10L),
        )
        val out = r.resolveBatch(
            requests = listOf(req(1), req(3)),
            songs = listOf(song(1), song(2), song(3)),
            memberships = ms,
            overrides = emptyList(),
            scanGeneration = 0L,
        )
        assertEquals(2, out.resolved.size)
        // Substituted (originalId=1 → playedId=2): carrier present.
        val substituted = out.resolved.first { it.libraryResolution != null }
        assertEquals(2L, substituted.id)
        assertEquals(1L, substituted.libraryResolution!!.originalSongId)
        // Non-substituted (id=3): carrier null.
        val passthrough = out.resolved.first { it.libraryResolution == null }
        assertEquals(3L, passthrough.id)
    }

    // ---- Regent-ruling cold-start / adoption cases ---------------------
    //
    // The three Regent-ruling test cases (substituted cold start, normal cold
    // start, mid-session transition to non-substituted) verify the static-tier
    // overwrite semantics declared at the carrier level: each new request's
    // libraryResolution overwrites the engine's published value verbatim
    // INCLUDING null. The engine surface (EngineDiagnosticsPublisher.setStaticTier
    // + updateLibraryResolution) was wired in commit A and verified by the
    // existing DiagnosticsTextExporterTest field-coverage assertion. The
    // resolver's output is the upstream input to those publish seams; the
    // following three tests assert the resolver produces the correct upstream
    // value for each scenario, completing the end-to-end overwrite invariant.

    /**
     * **Regent ruling case 1** — Cold-start substituted track A → resolved
     * request carries a non-null libraryResolution diagnostic. Downstream
     * pipeline: `OneFilePlaybackRequest.libraryResolution` is forwarded
     * verbatim by the bridge-storage + SessionCreationDispatcher supplier
     * into `setStaticTier(... libraryResolution = non-null)`. The first
     * substituted track on cold start publishes the substitution.
     */
    @Test
    fun `Regent ruling — cold-start substituted track yields non-null libraryResolution`() {
        // Substituted cold start: original songId=1 dead, sibling=2 alive.
        aliveSet += "content://stub/2"
        val r = resolverWithAliveUris()
        val ms = listOf(
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 42L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 42L),
        )
        val out = r.resolveBatch(
            requests = listOf(req(1)),
            songs = listOf(song(1), song(2)),
            memberships = ms,
            overrides = emptyList(),
            scanGeneration = 0L,
        )
        assertEquals(1, out.resolved.size)
        val resolved = out.resolved.first()
        val ld = resolved.libraryResolution
        assertNotNull("cold-start substituted track must carry non-null libraryResolution", ld)
        assertEquals(1L, ld!!.originalSongId)
        assertEquals(2L, ld.playedSongId)
        assertEquals(42L, ld.logicalSongId)
    }

    /**
     * **Regent ruling case 2** — Normal track B cold-starts after a
     * substituted track A. The normal track's request carries null
     * libraryResolution; the engine's setStaticTier overwrite (verbatim
     * INCLUDING null per commit-A wiring) clears the prior session's
     * non-null value rather than retaining it.
     */
    @Test
    fun `Regent ruling — normal cold-start carries null libraryResolution`() {
        aliveSet += "content://stub/3"
        val r = resolverWithAliveUris()
        // Track 3: alive, ungrouped → pass-through with null libraryResolution.
        val out = r.resolveBatch(
            requests = listOf(req(3)),
            songs = listOf(song(3)),
            memberships = emptyList(),
            overrides = emptyList(),
            scanGeneration = 0L,
        )
        assertEquals(1, out.resolved.size)
        assertNull(
            "normal (non-substituted) cold-start must carry null libraryResolution — overwrite, not preserve",
            out.resolved.first().libraryResolution,
        )
    }

    /**
     * **Regent ruling case 3** — Mid-session transition from substituted A
     * to normal B: the second resolveBatch call (representing track B's
     * dispatch) returns null on the carrier even though A's call returned
     * non-null. The QueueEventBridge's bridge-storage write at every
     * StartTrack rewrites the field including null; the resolver does not
     * "remember" the prior substitution.
     */
    @Test
    fun `Regent ruling — substituted-then-normal sequence yields null on second batch`() {
        aliveSet += "content://stub/2"
        aliveSet += "content://stub/3"
        val cache = HashMap<LibraryPlaybackResolver.CacheKey, OneFilePlaybackRequest?>()
        val r = resolverWithAliveUris(cache)
        val ms = listOf(
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 42L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 42L),
        )

        // First batch: substituted.
        val firstBatch = r.resolveBatch(
            requests = listOf(req(1)),
            songs = listOf(song(1), song(2), song(3)),
            memberships = ms,
            overrides = emptyList(),
            scanGeneration = 0L,
        )
        assertNotNull(firstBatch.resolved.first().libraryResolution)

        // Second batch (later in same session): normal track.
        val secondBatch = r.resolveBatch(
            requests = listOf(req(3)),
            songs = listOf(song(1), song(2), song(3)),
            memberships = ms,
            overrides = emptyList(),
            scanGeneration = 0L,
        )
        assertNull(
            "non-substituted track following a substituted track must carry null — bridge-storage overwrite semantics",
            secondBatch.resolved.first().libraryResolution,
        )
    }
}
