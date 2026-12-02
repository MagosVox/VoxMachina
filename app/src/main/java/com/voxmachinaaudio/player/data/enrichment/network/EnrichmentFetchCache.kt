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

package com.voxmachinaaudio.player.data.enrichment.network

import androidx.collection.LruCache

/**
 * Album-cluster dedup + response cache (query layer; response caching).
 *
 * **A process-wide `object`, deliberately** — the payoff this exists for is
 * a many-tracks-same-release album: a dozen songs on one album typically
 * resolve to a dozen DIFFERENT AcoustID recordings but the SAME MusicBrainz
 * release. Without this cache, [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]
 * would issue one Cover Art Archive fetch PER TRACK for art that is
 * identical across the whole album — wasteful of both the shared rate-limit
 * budget ([EnrichmentHostRateLimiter]) and the remote host's goodwill. A
 * process-wide cache (rather than one scoped to a single [EnrichmentFetchWorker]
 * pass) also dedups ACROSS passes — a release resolved in one pass is never
 * re-fetched in the next.
 *
 * **Tri-state caching, not a bare nullable map.** A release genuinely
 * carrying no art ([ArtResolution] with `artLocator = null`) must be
 * distinguishable from "never looked up" — a plain `Map<String, String?>`
 * cannot express that distinction (a `null` value and a missing key look
 * identical to `get`). Wrapping every cached outcome in its own data class
 * and checking key PRESENCE (not value nullness) is the fix.
 *
 * Bounded by [MAX_ENTRIES] per cache via [LruCache] — eldest-entry eviction
 * once the bound is exceeded, never grows unbounded across a long-running
 * process; library scale makes an unbounded map a real long-session memory
 * concern.
 *
 * **Eldest-eviction, not full-flush.** A bare
 * `ConcurrentHashMap` that called `.clear()` on reaching [MAX_ENTRIES] would
 * drop the ENTIRE cache on every cap-crossing put, including the hot
 * album-cluster entries this class's own class KDoc exists to preserve. The
 * maps are backed by [LruCache] (`androidx.collection`) — the SAME capped,
 * internally-synchronized, evict-eldest-in-process cache
 * [com.voxmachinaaudio.player.data.BitPerfectScanner] already uses for
 * its own file-spec memorial (`BitPerfectScanner.kt:179,283`).
 * `LruCache` is internally synchronized (a single lock per instance), so the
 * maps are thread-safe without extra locking.
 *
 * **[ReleaseResolution] carries the five fetched field-level
 * values** — the SAME album-cluster payoff this class already
 * exists for applies to the fetched fields: a dozen tracks sharing one
 * release must reuse that release's title/artist/album/albumArtist/year
 * without each track re-fetching them from MusicBrainz.
 *
 * **[ReleaseResolution.candidates]** is an additive field, populated from
 * [com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzRecordingResult.Resolved.releaseCandidates].
 *
 * **Discogs BOTH-LEG request coalescing.**
 * Same album-cluster payoff this class already exists for: a 12-track
 * album would otherwise issue 12 `/database/search` + 12 `/releases/{id}` calls (one
 * per row) even though every track on the album shares the SAME search key
 * and, for the common case, the SAME resolved release. The Discogs maps live in this
 * `object` rather than in a second cache.
 *
 * **[discogsSearchByQuery]** — keyed by a normalized, case-folded
 * `(artist, album)` [Pair]. `null` from [cachedDiscogsSearch] means "never
 * looked up" (cache miss, caller must search); a present [DiscogsSearchResolution]
 * with an empty [DiscogsSearchResolution.candidates] means "looked up,
 * genuinely zero results" (a cached [DiscogsSearchResult.NoMatch]). **ONLY
 * [DiscogsSearchResult.Matched] and a genuine [DiscogsSearchResult.NoMatch]
 * ever populate this map** — [DiscogsSearchResult.RateLimited]/[DiscogsSearchResult.Error]/
 * [DiscogsSearchResult.FeatureFatal] and a raw `IOException`/`RuntimeException`
 * are NEVER cached: caching any transient outcome as "empty" would
 * permanently mask a later-fixable album across every sibling track for the
 * whole process lifetime — worse than per-track independent retry.
 * The candidate list cached is the RAW, unbounded set
 * [DiscogsApiClient.search] returned — `DiscogsFetchPass.MAX_CANDIDATES`
 * bounding and `DiscogsMatchEngine.scoreCandidates` re-scoring both still
 * happen PER ROW against this same cached set (each sibling carries its own
 * `catno`/`year` tags), exactly as they would against a fresh response.
 *
 * **[discogsReleaseById]** — keyed by the exact numeric `discogsReleaseId`
 * (no fold/normalization risk — the easier, safer half; a natural sibling to
 * [artByRelease]'s own release-keyed dedup). Same tri-state-via-emptiness
 * shape: [DiscogsReleaseResolution.resolved] `null` means a cached
 * [DiscogsResourceResult.NotFound] (a genuine, deterministic absence — the
 * search-stage summary fields still stand); non-null means a cached
 * [DiscogsResourceResult.Resolved]. The same discipline applies —
 * [DiscogsResourceResult.RateLimited]/[DiscogsResourceResult.Error]/
 * [DiscogsResourceResult.FeatureFatal] are NEVER cached.
 */
object EnrichmentFetchCache {

    private const val MAX_ENTRIES = 20_000

    /**
     * A cached RELEASE-stage resolution — [releaseMbid] plus the five
     * MusicBrainz field-level values
     * [com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzRecordingResult.Resolved]
     * carried alongside it (see class KDoc). All fetched fields are
     * nullable, mirroring the honest-absence semantics of
     * [MusicBrainzRecordingResult.Resolved]'s own fields; a sibling track
     * reusing a cached [ReleaseResolution] with `releaseMbid = null` also
     * correctly reuses `fetchedAlbum = null` / `fetchedAlbumArtist = null`
     * (both are properties of a resolved release, per
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity.fetchedAlbum]'s
     * own KDoc).
     */
    data class ReleaseResolution(
        val releaseMbid: String?,
        val fetchedTitle: String? = null,
        val fetchedArtist: String? = null,
        val fetchedAlbum: String? = null,
        val fetchedAlbumArtist: String? = null,
        val fetchedYear: String? = null,
        /** The full candidate set behind
         *  [releaseMbid] — mirrors
         *  [MusicBrainzRecordingResult.Resolved.releaseCandidates]. Defaults
         *  empty. Populated live ([com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass.processReleaseStage]
         *  wires `result.releaseCandidates`/`cached.candidates` through on
         *  every RELEASE-stage write, both the fresh-resolve and
         *  cached-sibling branches) — an empty [candidates] IS
         *  a genuine signal that MusicBrainz
         *  returned only one (or zero) editions for that recording, not an
         *  unpopulated placeholder. */
        val candidates: List<ReleaseCandidate> = emptyList(),
        /** Mirrors
         *  [MusicBrainzRecordingResult.Resolved.fetchedGenre]/`fetchedIsrc`/
         *  `fetchedComposer`; a sibling track reusing a cached
         *  [ReleaseResolution] reuses these too, same album-cluster dedup
         *  payoff this class's own KDoc documents for the release fields. */
        val fetchedGenre: String? = null,
        val fetchedIsrc: String? = null,
        val fetchedComposer: String? = null,
        /** Mirrors
         *  [MusicBrainzRecordingResult.Resolved.fetchedProducer]/
         *  `fetchedMixer`/`fetchedEngineer`; a sibling track reusing a
         *  cached [ReleaseResolution] reuses these three recording-grain
         *  credits too, same album-cluster dedup payoff as the fields
         *  immediately above. */
        val fetchedProducer: String? = null,
        val fetchedMixer: String? = null,
        val fetchedEngineer: String? = null,
    )
    data class ArtResolution(val artLocator: String?)

    /**
     * **Search leg.** A cached `/database/search` outcome for one
     * normalized `(artist, album)` composite. [candidates] is the RAW,
     * unbounded candidate set [DiscogsApiClient.search] returned — empty
     * means a cached, genuine [DiscogsSearchResult.NoMatch]; non-empty means
     * a cached [DiscogsSearchResult.Matched]. See class KDoc
     * ([discogsSearchByQuery]) for the tri-state discipline and the
     * never-cache-a-transient-outcome rule.
     */
    data class DiscogsSearchResolution(val candidates: List<DiscogsSearchCandidate>)

    /**
     * **Resolve leg.** A cached `/releases/{id}` outcome for one
     * exact `discogsReleaseId`. [resolved] `null` means a cached, genuine
     * [DiscogsResourceResult.NotFound]; non-null means a cached
     * [DiscogsResourceResult.Resolved]. See class KDoc ([discogsReleaseById])
     * for the tri-state discipline and the never-cache-a-transient-outcome rule.
     */
    data class DiscogsReleaseResolution(val resolved: DiscogsResourceResult.Resolved?)

    private val releaseByRecording = LruCache<String, ReleaseResolution>(MAX_ENTRIES)
    private val artByRelease = LruCache<String, ArtResolution>(MAX_ENTRIES)

    /** Search leg — key = normalized, case-folded `(artist, album)`. */
    private val discogsSearchByQuery = LruCache<Pair<String, String>, DiscogsSearchResolution>(MAX_ENTRIES)

    /** Resolve leg — key = exact numeric `discogsReleaseId`. */
    private val discogsReleaseById = LruCache<Long, DiscogsReleaseResolution>(MAX_ENTRIES)

    /** Cached [ReleaseResolution] for [recordingMbid], or null if never
     *  resolved (cache miss — caller must fetch). */
    fun cachedRelease(recordingMbid: String): ReleaseResolution? = releaseByRecording.get(recordingMbid)

    /** [LruCache.put] evicts the LEAST-recently-used entry on its own
     *  once [MAX_ENTRIES] is reached; no manual size check/flush needed
     *  (`LruCache` owns capacity enforcement entirely). */
    fun putRelease(recordingMbid: String, resolution: ReleaseResolution) {
        releaseByRecording.put(recordingMbid, resolution)
    }

    /** Cached [ArtResolution] for [releaseMbid] — the album-cluster dedup
     *  payoff: every track sharing a release hits this cache after the
     *  FIRST track in the cluster resolves it. */
    fun cachedArt(releaseMbid: String): ArtResolution? = artByRelease.get(releaseMbid)

    fun putArt(releaseMbid: String, resolution: ArtResolution) {
        artByRelease.put(releaseMbid, resolution)
    }

    /** Search leg — cached [DiscogsSearchResolution] for [queryKey]
     *  (a normalized, case-folded `(artist, album)` pair), or `null` if never
     *  looked up (cache miss — caller must search). */
    fun cachedDiscogsSearch(queryKey: Pair<String, String>): DiscogsSearchResolution? = discogsSearchByQuery.get(queryKey)

    /** Search leg — caller MUST only pass a [resolution] derived from
     *  a genuine [DiscogsSearchResult.Matched] or [DiscogsSearchResult.NoMatch]
     *  (never a transient outcome). */
    fun putDiscogsSearch(queryKey: Pair<String, String>, resolution: DiscogsSearchResolution) {
        discogsSearchByQuery.put(queryKey, resolution)
    }

    /** Resolve leg — cached [DiscogsReleaseResolution] for
     *  [discogsReleaseId], or `null` if never looked up (cache miss — caller
     *  must fetch `/releases/{id}`). */
    fun cachedDiscogsRelease(discogsReleaseId: Long): DiscogsReleaseResolution? = discogsReleaseById.get(discogsReleaseId)

    /** Resolve leg — caller MUST only pass a [resolution] derived
     *  from a genuine [DiscogsResourceResult.Resolved] or [DiscogsResourceResult.NotFound]
     *  (never a transient outcome). */
    fun putDiscogsRelease(discogsReleaseId: Long, resolution: DiscogsReleaseResolution) {
        discogsReleaseById.put(discogsReleaseId, resolution)
    }

    /** Test-only teardown — clears all four caches so successive test classes
     *  do not inherit state. */
    fun resetForTest() {
        releaseByRecording.evictAll()
        artByRelease.evictAll()
        discogsSearchByQuery.evictAll()
        discogsReleaseById.evictAll()
    }
}
