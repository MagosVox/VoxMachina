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

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.ApicLocator
import com.voxmachinaaudio.player.data.db.ArtUpdate
import com.voxmachinaaudio.player.data.db.FallbackCandidateRow
import com.voxmachinaaudio.player.data.db.ScanDirCacheEntity
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.SongListRow
import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity
import com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic
import com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity
import com.voxmachinaaudio.player.data.preferences.CanonicalPreference
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.resolver.LibraryPlaybackResolver
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.ui.components.albumLookup
import com.voxmachinaaudio.player.ui.components.resolveContextMenuAlbumSongs
import com.voxmachinaaudio.player.ui.screens.folderTrackComparator
import com.voxmachinaaudio.player.ui.screens.groupTracksByDisc
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Witnessed Calendar (2026-05-21) — unit tests for [recencyWitness]
 * and the four canonical-election seams that route through it.
 *
 * Nine cases:
 *  1. Within-leg MS — seconds, newer wins.
 *  2. Within-leg SAF — millis, newer wins.
 *  3. Cross-leg same epoch — SAF (raw millis) does not out-rank MS (raw seconds).
 *  4. Cross-leg MS genuinely newer — MS wins over older SAF.
 *  5. DateAddedOnZero fallback (display-sort) — `dateModified=0` falls back to
 *     `dateAdded`.
 *  6. SortToBottom fallback (canonical-election) — `dateModified=0` returns 0L.
 *  7. Future-dated clamp — clamped row does not out-rank an honest peer; ties
 *     preserve insertion order.
 *  8. canonicalComparator drop-`thenByDescending`-`dateAdded` lock — comparator
 *     must drop to `fileSize`, NOT `dateAdded` (I7).
 *  9. Resolver/repository canonical agreement under MostRecent (Magos Juris P1
 *     v7 contract — both seams elect the same canonical for the same input).
 */
class MusicRepositoryTest {

    private fun song(
        id: Long,
        dateAdded: Long = 0L,
        dateModified: Long = 0L,
        bitDepth: Int? = 16,
        fileSize: Long? = 0L,
        title: String = "T",
        artist: String = "A",
        album: String = "Alb",
        durationMs: Long = 200_000L,
        mimeType: String? = "audio/flac",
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
        dateModified = dateModified,
        fileSize = fileSize,
    )

    private fun makeRepo(): MusicRepository {
        val f = createTempFile("witnessed_calendar_test", ".preferences_pb").also { it.deleteOnExit() }
        val syncMgr = LibrarySyncManager(
            ctx = null,
            songDao = StubSongDao(),
            upgradeStateStore = LibraryUpgradeStateStore(
                PreferenceDataStoreFactory.create(produceFile = { f })
            ),
        )
        return MusicRepository(syncManager = syncMgr, logicalSongDao = null)
    }

    // ----- 1: within-leg MS -------------------------------------------------
    @Test
    fun `sort_recent_within-leg MS - newer dateModified wins`() {
        val repo = makeRepo()
        val nowSec = System.currentTimeMillis() / 1000
        val older = song(id = 1, dateModified = nowSec - 10_000)
        val newer = song(id = 2, dateModified = nowSec - 100)
        val sorted = repo.sorted(listOf(older, newer), SortMode.RECENT)
        assertEquals(listOf(newer, older), sorted)
    }

    // ----- 2: within-leg SAF (millis) ---------------------------------------
    @Test
    fun `sort_recent_within-leg SAF - newer millis dateModified wins`() {
        val repo = makeRepo()
        val nowMs = System.currentTimeMillis()
        val older = song(id = 1, dateModified = nowMs - 10_000_000L)
        val newer = song(id = 2, dateModified = nowMs - 100_000L)
        val sorted = repo.sorted(listOf(older, newer), SortMode.RECENT)
        assertEquals(listOf(newer, older), sorted)
    }

    // ----- 3: cross-leg same epoch — SAF does NOT out-rank MS by magnitude ---
    @Test
    fun `sort_recent_cross-leg same epoch - SAF does not out-rank MS by raw magnitude`() {
        val repo = makeRepo()
        val nowSec = System.currentTimeMillis() / 1000
        val ms = song(id = 1, dateModified = nowSec - 1000)                  // seconds
        val saf = song(id = 2, dateModified = (nowSec - 1000) * 1000L)       // millis at same wall-time
        val sorted = repo.sorted(listOf(ms, saf), SortMode.RECENT)
        // Same wall-time → ties on witness; sortedByDescending is stable in Kotlin/JVM —
        // insertion order preserved.
        assertEquals(listOf(ms, saf), sorted)
    }

    // ----- OLDEST, the ascending twin of RECENT ---
    @Test
    fun `sort_oldest - ascending by witness`() {
        val repo = makeRepo()
        val nowSec = System.currentTimeMillis() / 1000
        val a = song(id = 1, dateModified = nowSec - 100)
        val b = song(id = 2, dateModified = nowSec - 10_000)
        val c = song(id = 3, dateModified = nowSec - 1_000)
        assertEquals(listOf(b, c, a), repo.sorted(listOf(a, b, c), SortMode.OLDEST))
    }

    @Test
    fun `sort_oldest - distinct dates are exactly the reverse of RECENT`() {
        val repo = makeRepo()
        val nowSec = System.currentTimeMillis() / 1000
        val songs = listOf(
            song(id = 1, dateModified = nowSec - 100),
            song(id = 2, dateModified = (nowSec - 5_000) * 1000L),       // SAF millis
            song(id = 3, dateModified = 0L, dateAdded = nowSec - 700),   // fallback
            song(id = 4, dateModified = nowSec - 9_000),
        )
        assertEquals(
            repo.sorted(songs, SortMode.RECENT).reversed(),
            repo.sorted(songs, SortMode.OLDEST),
        )
    }

    @Test
    fun `sort_recent and sort_oldest - tied dates keep input order in both directions`() {
        val repo = makeRepo()
        val nowSec = System.currentTimeMillis() / 1000
        val t1 = song(id = 7, dateModified = nowSec - 500)
        val t2 = song(id = 3, dateModified = nowSec - 500)
        val t3 = song(id = 5, dateModified = nowSec - 500)
        assertEquals(listOf(t1, t2, t3), repo.sorted(listOf(t1, t2, t3), SortMode.RECENT))
        assertEquals(listOf(t1, t2, t3), repo.sorted(listOf(t1, t2, t3), SortMode.OLDEST))
    }

    @Test
    fun `sort_oldest - future dates clamp and tie, keeping input order`() {
        val repo = makeRepo()
        val nowSec = System.currentTimeMillis() / 1000
        val futureA = song(id = 10, dateModified = nowSec + 100_000)
        val futureB = song(id = 11, dateModified = nowSec + 200_000)
        assertEquals(listOf(futureA, futureB), repo.sorted(listOf(futureA, futureB), SortMode.OLDEST))
        assertEquals(listOf(futureB, futureA), repo.sorted(listOf(futureB, futureA), SortMode.OLDEST))
    }

    // ----- Rite of the Reunified Annal — P2: tracksByAlbum disc-0 sort --------
    // The disc sort key folds `discNumber?.takeIf { it > 0 } ?: 1`, mirroring
    // groupTracksByDisc EXACTLY so a DISCNUMBER=0 track sorts INTO the disc-1 run
    // it will also group into — never before disc 1 as a stray "disc 0".

    private fun discSong(id: Long, disc: Int?, track: Int?): Song = Song(
        id = id,
        title = "T$id",
        artist = "A",
        album = "Alb",
        albumId = 7L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        folderPath = "/m",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = "audio/flac",
        isDsd = false,
        trackNumber = track,
        discNumber = disc,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
        dateModified = 0L,
        fileSize = 0L,
    )

    @Test
    fun `tracksByAlbum sorts disc-0 into the disc-1 run not before it`() {
        val repo = makeRepo()
        // disc-0/track-2 and disc-1/track-1 both belong to physical disc 1. The disc-0 track
        // must NOT sort ahead of the whole disc-1 run; both fold to disc 1, then track number
        // orders them: track 1 before track 2. Disc-2 tracks follow.
        val songs = listOf(
            discSong(id = 3L, disc = 2, track = 1),
            discSong(id = 2L, disc = 0, track = 2),  // "unknown" disc → disc 1
            discSong(id = 1L, disc = 1, track = 1),
            discSong(id = 4L, disc = 2, track = 2),
        )
        val sorted = repo.tracksByAlbum(songs, albumId = 7L)
        assertEquals(
            "disc-0 folds to disc 1 and orders by track within it; disc 2 follows",
            listOf(1L, 2L, 3L, 4L),
            sorted.map { it.id },
        )
    }

    @Test
    fun `tracksByAlbum folds negative discNumber to disc 1`() {
        val repo = makeRepo()
        val songs = listOf(
            discSong(id = 2L, disc = 2, track = 1),
            discSong(id = 1L, disc = -1, track = 1),  // negative → disc 1, sorts first
        )
        val sorted = repo.tracksByAlbum(songs, albumId = 7L)
        assertEquals(listOf(1L, 2L), sorted.map { it.id })
    }

    // ----- Rite of the Reunified Annal — newly-folded sorted() arms ----------
    // SortMode.ALBUM and SortMode.TRACK_NUMBER formerly used a raw `discNumber ?: 1`
    // fold that did NOT coerce disc-0/negative. Now both route the shared
    // [normalizedDiscNumber] helper, so a DISCNUMBER=0 track sorts INTO the disc-1 run
    // uniformly with tracksByAlbum / groupTracksByDisc (cross-surface consistency).

    @Test
    fun `sorted ALBUM folds disc-0 into the disc-1 run not before it`() {
        val repo = makeRepo()
        // All same album; disc-0/track-2 must not lead disc-1/track-1 — both fold to disc 1.
        val songs = listOf(
            discSong(id = 3L, disc = 2, track = 1),
            discSong(id = 2L, disc = 0, track = 2),  // "unknown" disc → disc 1
            discSong(id = 1L, disc = 1, track = 1),
            discSong(id = 4L, disc = 2, track = 2),
        )
        val sorted = repo.sorted(songs, SortMode.ALBUM)
        assertEquals(
            "SortMode.ALBUM: disc-0 folds to disc 1, track-ordered within; disc 2 follows",
            listOf(1L, 2L, 3L, 4L),
            sorted.map { it.id },
        )
    }

    @Test
    fun `sorted ALBUM folds negative discNumber to disc 1`() {
        val repo = makeRepo()
        val songs = listOf(
            discSong(id = 2L, disc = 2, track = 1),
            discSong(id = 1L, disc = -1, track = 1),  // negative → disc 1, sorts first
        )
        val sorted = repo.sorted(songs, SortMode.ALBUM)
        assertEquals(listOf(1L, 2L), sorted.map { it.id })
    }

    @Test
    fun `sorted TRACK_NUMBER folds disc-0 into the disc-1 run not before it`() {
        val repo = makeRepo()
        val songs = listOf(
            discSong(id = 3L, disc = 2, track = 1),
            discSong(id = 2L, disc = 0, track = 2),  // "unknown" disc → disc 1
            discSong(id = 1L, disc = 1, track = 1),
            discSong(id = 4L, disc = 2, track = 2),
        )
        val sorted = repo.sorted(songs, SortMode.TRACK_NUMBER)
        assertEquals(
            "SortMode.TRACK_NUMBER: disc-0 folds to disc 1; disc 2 follows",
            listOf(1L, 2L, 3L, 4L),
            sorted.map { it.id },
        )
    }

    @Test
    fun `sorted TRACK_NUMBER folds negative discNumber to disc 1`() {
        val repo = makeRepo()
        val songs = listOf(
            discSong(id = 2L, disc = 2, track = 1),
            discSong(id = 1L, disc = -1, track = 1),  // negative → disc 1, sorts first
        )
        val sorted = repo.sorted(songs, SortMode.TRACK_NUMBER)
        assertEquals(listOf(1L, 2L), sorted.map { it.id })
    }

    // ----- Rite of the Reunified Annal — cross-surface consistency ----------
    /**
     * All reachable disc-sort / disc-group surfaces now route the single shared
     * [normalizedDiscNumber] fold, so they must AGREE on the ordering of one album whose
     * order is distinguishable ONLY by the disc-0/null fold. Proves the whack-a-mole is
     * closed: a `DISCNUMBER=0` track lands INSIDE the disc-1 run at every site, not before it.
     *
     * Reachable surfaces: [MusicRepository.tracksByAlbum], [MusicRepository.sorted]
     * (ALBUM + TRACK_NUMBER), [groupTracksByDisc], [albumLookup], [folderTrackComparator].
     * `NowPlayingScreen.tracksForAlbum` is `private` (not importable) but is byte-identical
     * to [albumLookup]'s comparator by construction, so it is covered transitively.
     *
     * **Rite of the Ordained Sequence (S1–S4) addendum:** the gate converges
     * `resolveContextMenuAlbumSongs` (ui/components/TrackContextMenu.kt) and
     * [sortSongsByAlbumThenTrack] (playlist ALBUM sort chip) onto the same
     * [albumTrackComparator] derivation point, so both join this net too — eight
     * surfaces now, not six.
     */
    @Test
    fun `all disc-sort surfaces agree on the same disc-folded album ordering`() {
        val repo = makeRepo()
        val collator = java.text.Collator.getInstance(java.util.Locale.getDefault()).apply {
            strength = java.text.Collator.SECONDARY
        }
        // disc-0/track-2 (id 2) + disc-null/track-3 (id 5) both fold into disc 1 alongside
        // disc-1/track-1 (id 1); disc-2 tracks (3, 4) follow. The ONE correct order: 1,2,5,3,4.
        val album = listOf(
            discSong(id = 3L, disc = 2, track = 1),
            discSong(id = 2L, disc = 0, track = 2),     // "unknown" disc → disc 1
            discSong(id = 5L, disc = null, track = 3),  // absent disc → disc 1
            discSong(id = 1L, disc = 1, track = 1),
            discSong(id = 4L, disc = 2, track = 2),
        )
        val expected = listOf(1L, 2L, 5L, 3L, 4L)

        val tracksByAlbum = repo.tracksByAlbum(album, albumId = 7L).map { it.id }
        val sortedAlbum = repo.sorted(album, SortMode.ALBUM).map { it.id }
        val sortedTrackNum = repo.sorted(album, SortMode.TRACK_NUMBER).map { it.id }
        val grouped = groupTracksByDisc(repo.tracksByAlbum(album, albumId = 7L))
            .flatMap { it.tracks }.map { it.id }
        val cantor = albumLookup(album.first { it.id == 1L }, album)!!.map { it.id }
        val folder = album.sortedWith(folderTrackComparator(collator)).map { it.id }
        val contextMenu = resolveContextMenuAlbumSongs(album, albumId = 7L)!!.map { it.id }
        val playlistAlbumChip = sortSongsByAlbumThenTrack(album, collator).map { it.id }

        assertEquals("tracksByAlbum", expected, tracksByAlbum)
        assertEquals("sorted(ALBUM)", expected, sortedAlbum)
        assertEquals("sorted(TRACK_NUMBER)", expected, sortedTrackNum)
        assertEquals("groupTracksByDisc(tracksByAlbum)", expected, grouped)
        assertEquals("albumLookup (== NowPlaying.tracksForAlbum)", expected, cantor)
        assertEquals("folderTrackComparator", expected, folder)
        assertEquals("resolveContextMenuAlbumSongs", expected, contextMenu)
        assertEquals("sortSongsByAlbumThenTrack", expected, playlistAlbumChip)

        // Blunt cross-surface identity: every surface equals every other.
        assertTrue(
            "every disc-sort surface must agree on the disc-folded ordering",
            listOf(
                tracksByAlbum, sortedAlbum, sortedTrackNum, grouped, cantor, folder,
                contextMenu, playlistAlbumChip,
            ).all { it == expected },
        )
    }

    // ----- 4: cross-leg, MS genuinely newer ---------------------------------
    @Test
    fun `sort_recent_cross-leg - MS genuinely newer beats older SAF`() {
        val repo = makeRepo()
        val nowSec = System.currentTimeMillis() / 1000
        val ms = song(id = 1, dateModified = nowSec - 100)                      // 100s ago, seconds
        val saf = song(id = 2, dateModified = (nowSec - 1000L) * 1000L)         // 1000s ago, millis
        val sorted = repo.sorted(listOf(saf, ms), SortMode.RECENT)
        assertEquals(listOf(ms, saf), sorted)
    }

    // ----- 5: DateAddedOnZero fallback (display) ----------------------------
    @Test
    fun `recencyWitness_DateAddedOnZero - zero dateModified falls back to dateAdded`() {
        val nowSec = System.currentTimeMillis() / 1000
        // Fallback row: dateModified=0, dateAdded=high. Peer: dateModified<dateAdded.
        val fallback = song(id = 1, dateModified = 0L, dateAdded = nowSec - 100)
        val peer = song(id = 2, dateModified = nowSec - 1000, dateAdded = 0L)
        val repo = makeRepo()
        val sorted = repo.sorted(listOf(peer, fallback), SortMode.RECENT)
        // fallback uses dateAdded=nowSec-100; peer uses dateModified=nowSec-1000 → fallback newer.
        assertEquals(listOf(fallback, peer), sorted)
        // Direct helper assertion:
        val wFallback = recencyWitness(fallback, nowSec, FallbackPolicy.DateAddedOnZero)
        assertEquals(nowSec - 100, wFallback)
    }

    // ----- 6: SortToBottom fallback (canonical) -----------------------------
    @Test
    fun `recencyWitness_SortToBottom - zero dateModified returns 0L, not dateAdded`() {
        val nowSec = System.currentTimeMillis() / 1000
        val zero = song(id = 1, dateModified = 0L, dateAdded = nowSec)
        val one = song(id = 2, dateModified = 1L, dateAdded = 0L)
        val w0 = recencyWitness(zero, nowSec, FallbackPolicy.SortToBottom)
        val w1 = recencyWitness(one, nowSec, FallbackPolicy.SortToBottom)
        assertEquals(0L, w0)
        assertEquals(1L, w1)
        // Therefore under canonical election the row with dateModified=1 BEATS
        // the row with dateModified=0 + dateAdded=now — fallback must NOT smuggle
        // dateAdded into canonical election.
        assertTrue("SortToBottom witness for zero-modified row must be < witness for any positive-modified row", w0 < w1)
    }

    // ----- 7: future-dated clamp --------------------------------------------
    @Test
    fun `recencyWitness_future-dated witness is clamped to nowSec`() {
        val nowSec = System.currentTimeMillis() / 1000
        val future = song(id = 1, dateModified = nowSec + 86_400)        // 1 day future, seconds
        val almostNow = song(id = 2, dateModified = nowSec - 1)
        val wFuture = recencyWitness(future, nowSec, FallbackPolicy.SortToBottom)
        val wPeer = recencyWitness(almostNow, nowSec, FallbackPolicy.SortToBottom)
        assertEquals(nowSec, wFuture)             // clamped
        assertTrue("clamped future witness must not exceed peer witness < nowSec",
            wFuture >= wPeer)                     // clamp ties at nowSec (>= almostNow)
        // Stable-sort: two future-clamped rows tie at nowSec → insertion order preserved.
        val repo = makeRepo()
        val futureA = song(id = 10, dateModified = nowSec + 100_000)
        val futureB = song(id = 11, dateModified = nowSec + 200_000)
        val sortedFutures = repo.sorted(listOf(futureA, futureB), SortMode.RECENT)
        assertEquals(listOf(futureA, futureB), sortedFutures)
    }

    // ----- 8: canonicalComparator drop-thenByDescending-dateAdded lock ------
    @Test
    fun `canonical_MostRecent drops to fileSize - not dateAdded - on dateModified tie`() {
        val repo = makeRepo()
        val nowSec = System.currentTimeMillis() / 1000
        // Both rows: identical positive dateModified (tied on byDateModified), identical
        // bitDepth, differing fileSize, differing dateAdded. Pre-rite would have tie-broken
        // on dateAdded inside byDateModified; post-rite drops to byFileSize.
        val highDateAddedSmallFile = song(
            id = 1, dateModified = nowSec - 100, dateAdded = nowSec, bitDepth = 16, fileSize = 100L,
        )
        val lowDateAddedBigFile = song(
            id = 2, dateModified = nowSec - 100, dateAdded = 0L, bitDepth = 16, fileSize = 9_999L,
        )
        val comparator = repo.canonicalComparator(CanonicalPreference.MostRecent)
        val canonical = listOf(highDateAddedSmallFile, lowDateAddedBigFile).sortedWith(comparator).first()
        // I7: bigger fileSize wins, NOT higher dateAdded.
        assertEquals(lowDateAddedBigFile, canonical)
    }

    // ----- 9: resolver/repository canonical agreement -----------------------
    @Test
    fun `canonical_resolver and repository elect same canonical under MostRecent`() {
        val nowSec = System.currentTimeMillis() / 1000
        // Group of two alive members: MS-leg + SAF-leg, differing dateModified
        // (with the cross-leg unit asymmetry).
        val msMember = song(
            id = 1, dateModified = nowSec - 1000, dateAdded = nowSec - 1000,
            bitDepth = 16, fileSize = 500L,
        )
        val safMember = song(
            id = 2, dateModified = (nowSec - 100L) * 1000L, dateAdded = nowSec - 100,
            bitDepth = 16, fileSize = 700L,
        )
        val songs = listOf(msMember, safMember)
        val memberships = listOf(
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 99L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 99L),
        )

        // ----- Repository canonical (via applyCanonicalCopyPolicy under MostRecent) -----
        val repo = makeRepo()
        val repoResult = repo.applyCanonicalCopyPolicy(
            songs, memberships, emptyList<UserDedupOverrideEntity>(), CanonicalPreference.MostRecent,
        )
        assertEquals(1, repoResult.size)
        val repoCanonical = repoResult.first()

        // ----- Resolver canonical (via resolveBatch — original dead, sibling alive) -----
        val aliveSet = mutableSetOf("content://stub/1", "content://stub/2")
        // Force the originally-requested URI dead so the resolver runs its sibling-pick path.
        // Make the MS member "dead" — resolver should then elect the canonical sibling from
        // the surviving alive members. To make this a fair canonical-agreement test, route
        // through with BOTH alive (no death) but request a non-grouped probe-alive original
        // first — actually, the resolver's Path 2 (alive original in group) returns the
        // original verbatim without comparator running. To exercise the comparator on the
        // resolver side, we must mark the requested URI dead.
        aliveSet.remove("content://stub/1")  // request original (id=1) is dead
        val resolver = object : LibraryPlaybackResolver(
            context = null,
            cache = HashMap(),
        ) {
            override fun probeAlive(uriString: String): Boolean = uriString in aliveSet
        }
        val request = OneFilePlaybackRequest(
            id = 1, uriString = "content://stub/1", displayName = "Track 1",
        )
        val batch = resolver.resolveBatch(
            requests = listOf(request),
            songs = songs,
            memberships = memberships,
            overrides = emptyList(),
            scanGeneration = 1L,
            canonicalPreference = CanonicalPreference.MostRecent,
        )
        assertEquals(1, batch.resolved.size)
        val resolverCanonicalId = batch.resolved.first().id

        // Both seams must elect the same canonical song.
        // Note: the resolver excludes the dead original (id=1) from candidate set; for this
        // test, the repository's canonical may BE id=1 (if MS witness > SAF witness — but
        // here SAF is newer at nowSec-100 vs MS at nowSec-1000, so SAF/id=2 wins under
        // MostRecent on both sides). Assert both pick id=2.
        assertEquals("Repository canonical must match resolver canonical (Magos Juris P1 v7)",
            safMember.id, repoCanonical.id)
        assertEquals("Resolver canonical must match repository canonical (Magos Juris P1 v7)",
            safMember.id, resolverCanonicalId)
        assertEquals(repoCanonical.id, resolverCanonicalId)
    }

    // ----- 10: resolver comparator FIRES on multi-alive siblings ------------
    /**
     * Logis post-audit follow-up: Test 9 forces the resolver to Path 3 with only
     * ONE alive sibling, so `aliveMembers.sortedWith(comparator).first()` returns
     * that sole element regardless of comparator implementation — the resolver
     * comparator is structurally not exercised. Errant P2-2 sibling note: Test 9
     * also doesn't lock the resolver's `FallbackPolicy` choice because no member
     * has `dateModified=0`.
     *
     * Test 10 constructs a 3-member group with the request original dead and
     * TWO siblings alive, one of which has `dateModified=0` + high `dateAdded`.
     * The resolver comparator therefore both fires AND its FallbackPolicy choice
     * is load-bearing: under `SortToBottom` (correct) the positive-`dateModified`
     * sibling wins; if it were silently swapped to `DateAddedOnZero` the
     * zero-`dateModified` sibling would win on its high `dateAdded`.
     */
    @Test
    fun `canonical_resolver comparator FIRES on multi-alive siblings - FallbackPolicy locked`() {
        val nowSec = System.currentTimeMillis() / 1000
        // Three logical-group members. id=1 is the request original (dead); id=2 and id=3
        // are alive siblings the resolver's comparator must rank.
        val deadOriginal = song(
            id = 1, dateModified = nowSec - 10_000, dateAdded = nowSec - 10_000,
            bitDepth = 16, fileSize = 400L,
        )
        val positiveModifiedSibling = song(
            id = 2, dateModified = nowSec - 100, dateAdded = 0L,
            bitDepth = 16, fileSize = 500L,
        )
        val zeroModifiedHighDateAddedSibling = song(
            id = 3, dateModified = 0L, dateAdded = nowSec,
            bitDepth = 16, fileSize = 600L,
        )
        val songs = listOf(deadOriginal, positiveModifiedSibling, zeroModifiedHighDateAddedSibling)
        val memberships = listOf(
            SongLogicalMembershipEntity(songId = 1L, logicalSongId = 99L),
            SongLogicalMembershipEntity(songId = 2L, logicalSongId = 99L),
            SongLogicalMembershipEntity(songId = 3L, logicalSongId = 99L),
        )

        // ----- Repository canonical (all 3 members; comparator only, no liveness) -----
        val repo = makeRepo()
        val repoResult = repo.applyCanonicalCopyPolicy(
            songs, memberships, emptyList<UserDedupOverrideEntity>(), CanonicalPreference.MostRecent,
        )
        assertEquals(1, repoResult.size)
        val repoCanonical = repoResult.first()

        // ----- Resolver canonical — original dead, TWO siblings alive ------------------
        val aliveSet = mutableSetOf("content://stub/2", "content://stub/3") // id=1 dead
        val resolver = object : LibraryPlaybackResolver(
            context = null,
            cache = HashMap(),
        ) {
            override fun probeAlive(uriString: String): Boolean = uriString in aliveSet
        }
        val request = OneFilePlaybackRequest(
            id = 1, uriString = "content://stub/1", displayName = "Track 1",
        )
        val batch = resolver.resolveBatch(
            requests = listOf(request),
            songs = songs,
            memberships = memberships,
            overrides = emptyList(),
            scanGeneration = 1L,
            canonicalPreference = CanonicalPreference.MostRecent,
        )
        assertEquals(1, batch.resolved.size)
        val resolverCanonicalId = batch.resolved.first().id

        // Under SortToBottom (correct):
        //   - id=2 witness = nowSec-100 (positive dateModified, normalized)
        //   - id=3 witness = 0L          (zero dateModified, NOT dateAdded)
        //   → id=2 wins on byDateModified.
        // If resolver were silently flipped to DateAddedOnZero:
        //   - id=3 witness = nowSec      (dateAdded fallback)
        //   - id=2 witness = nowSec-100
        //   → id=3 would win.
        // Asserting id=2 locks both that the comparator FIRED and that SortToBottom is
        // the active policy.
        assertEquals(
            "Resolver comparator must elect positive-dateModified sibling (SortToBottom locked)",
            positiveModifiedSibling.id, resolverCanonicalId,
        )
        // Magos Juris P1 v7: both seams elect the same canonical.
        assertEquals(
            "Repository and resolver must elect the same canonical (v7 contract)",
            repoCanonical.id, resolverCanonicalId,
        )
        assertEquals(positiveModifiedSibling.id, repoCanonical.id)
    }

    // =========================================================================
    // Rite of the Renewed Ikon, exemplar-art regression (Veritas [P0]
    // remediation, Logis + Juris) — [MusicRepository.artists]/[MusicRepository.albumArtists]
    // must select their exemplar cover PER-ALBUM-GROUP (first album in
    // first-encounter order that yields art), not FLAT across every track a
    // multi-album artist owns — see [exemplarAlbumArtUri]'s own KDoc for the
    // full split between flat (single-album) and grouped (multi-album)
    // callers this fix restores.
    // =========================================================================

    @Test
    fun `artists selects the FIRST ALBUM's exemplar cover, not the flat first-track-with-art`() {
        val repo = makeRepo()
        // Same artist across two albums, tracks interleaved: album A (id=100)
        // is encountered FIRST via track id=1 (no art), album B (id=200) is
        // encountered SECOND via track id=2 (has art), then a THIRD track
        // (id=3) belongs back to album A and carries art. A flat scan
        // (firstNotNullOfOrNull over the whole cohort in id order) would pick
        // album B's art (the first track WITH art, encountered at id=2). The
        // grouped fix must pick album A's art instead — album A is the first
        // ALBUM (by first-encounter order) that has ANY art among its own
        // tracks.
        val songs = listOf(
            song(id = 1, artist = "Boards of Canada").copy(albumId = 100L, albumArtUri = null),
            song(id = 2, artist = "Boards of Canada").copy(albumId = 200L, albumArtUri = "content://art/albumB"),
            song(id = 3, artist = "Boards of Canada").copy(albumId = 100L, albumArtUri = "content://art/albumA"),
        )

        val artistsResult = repo.artists(songs)
        assertEquals(1, artistsResult.size)
        assertEquals(
            "artists() must select album A's (first-encountered) exemplar, never album B's flat-first-with-art",
            "content://art/albumA",
            artistsResult.single().albumArtUri,
        )

        val albumArtistsResult = repo.albumArtists(songs)
        assertEquals(1, albumArtistsResult.size)
        assertEquals(
            "albumArtists() must mirror artists()'s own grouped selection",
            "content://art/albumA",
            albumArtistsResult.single().albumArtUri,
        )
    }

    @Test
    fun `artists prefers embedded art over albumArtUri WITHIN the chosen album group`() {
        val repo = makeRepo()
        // Both tracks belong to the SAME album (id=100) so the grouped
        // selection above has already settled on this one group; within it,
        // exemplarAlbumArtUri's own embedded-art preference must still win —
        // the track carrying only a raw albumArtUri must not shadow the
        // sibling track's baked embeddedArtPath.
        val songs = listOf(
            song(id = 1, artist = "Aphex Twin").copy(albumId = 100L, albumArtUri = "content://art/raw-mediastore"),
            song(id = 2, artist = "Aphex Twin").copy(albumId = 100L, albumArtUri = null, embeddedArtPath = "/cache/art/baked.jpg"),
        )

        val artistsResult = repo.artists(songs)
        assertEquals(1, artistsResult.size)
        assertEquals(
            "the baked embeddedArtPath must win over the sibling's raw albumArtUri within the same album group",
            "/cache/art/baked.jpg",
            artistsResult.single().albumArtUri,
        )
    }

    // ---- Minimal test stubs (mirrors MusicRepositoryLogicalViewTest) -------

    private class StubSongDao : SongDao {
    override suspend fun hasSplitOverride(songId: Long): Boolean = false
    override suspend fun insertSplitOverrideIfAbsent(songId: Long) {}
    override suspend fun hasPendingEnrichment(songId: Long): Boolean = false
    override suspend fun copyPendingEnrichment(oldId: Long, newId: Long) {}
    override suspend fun moveEnrichmentCandidates(oldId: Long, newId: Long) {}
    override suspend fun deletePendingEnrichment(songId: Long) {}
        override fun allSongs(): Flow<List<SongListRow>> = emptyFlow()
        override suspend fun availableSongsPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.SongDao.RootKeyedRow> = emptyList()
        override fun songsChangeTicker(): kotlinx.coroutines.flow.Flow<Long> = kotlinx.coroutines.flow.emptyFlow()
        override fun allSongsForRediscovery(): Flow<List<SongEntity>> = emptyFlow()
        override suspend fun allIds(): List<Long> = emptyList()
        override suspend fun allMediaStoreIdsWithModified(): List<SongDao.IdModified> = emptyList()
        override suspend fun allMediaStoreCanonicalLocationAndFileNames(): List<SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalLocationAndFileNames(): List<SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalProjection(): List<SongDao.SafCanonicalProjection> = emptyList()
        override suspend fun allFilesystemDirKeys(): List<SongDao.IdDirKey> = emptyList()
    override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
    override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
        override suspend fun allFilesystemIdsAndDateAdded(): List<SongDao.IdDateAdded> = emptyList()
        override suspend fun upsert(songs: List<SongEntity>) = Unit
        override suspend fun deleteMediaStoreSongsByIds(ids: List<Long>) = Unit
        override suspend fun deleteMediaStoreById(id: Long): Int = 0
        override suspend fun deleteFilesystemByIds(ids: List<Long>) = Unit
        override suspend fun updateArt(id: Long, path: String?) = Unit
        override suspend fun nullifyAlbumArt(id: Long) = Unit
        override fun updateArtSync(id: Long, path: String?) = Unit
        override fun updateArtWithApicSync(id: Long, path: String?, apicOffset: Long?, apicSize: Int?) {}
        override fun updateArtBackSync(id: Long, path: String?) {}
        override fun updateArtWithApicBackSync(id: Long, path: String?, apicOffsetBack: Long?, apicSizeBack: Int?) {}
        override suspend fun versoCarrier(id: Long): com.voxmachinaaudio.player.data.db.VersoCarrier? = null
        override fun nullifyAlbumArtSync(id: Long) = Unit
        override fun batchUpdateArt(updates: List<ArtUpdate>) = Unit
        override suspend fun deleteAll() = Unit
        override suspend fun allScanDirCache(): List<ScanDirCacheEntity> = emptyList()
        override suspend fun allScanDirCacheKeys(): List<SongDao.DirCacheKey> = emptyList()
        override suspend fun upsertDirCache(entries: List<ScanDirCacheEntity>) = Unit
        override suspend fun deleteAllScanDirCache() = Unit
        override suspend fun deleteScanDirCacheByTreePrefix(treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String) = Unit
        override suspend fun apicLocatorsByIds(ids: List<Long>): List<ApicLocator> = emptyList()
        override suspend fun fallbackCandidates(): List<FallbackCandidateRow> = emptyList()
        override suspend fun zeroDateModifiedByIds(ids: List<Long>) = Unit
        override suspend fun unresolvedArtPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic> = emptyList()
        override suspend fun unresolvedArtCount(): Int = 0
        override suspend fun allIdsPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun identityRecomputeCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun scanDirCachePage(afterAuthority: String, afterDocId: String, limit: Int) = emptyList<Nothing>()
        override suspend fun scanDirCacheKeysPage(afterAuthority: String, afterDocId: String, limit: Int) = emptyList<Nothing>()
        override suspend fun albumArtUriToAlbumIdPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allFilesystemIdsAndDateAddedPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun fallbackCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun staleDsdDecimatorCandidatesPage(cutoffMs: Long, dsdMimeTypes: Collection<String>, dsdCompressionTypes: Collection<String>, afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allMediaStoreIdsWithModifiedPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allMediaStoreCanonicalLocationAndFileNamesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allFilesystemCanonicalLocationAndFileNamesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allFilesystemCanonicalProjectionPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allFilesystemDirKeysPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun resolvedArtForLivenessSweepPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun getSourceFilesystemRowsWithZeroAlbumIdPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun tagEnrichmentCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun backfillCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun staleTruePeakCandidatesPage(cutoffMs: Long, afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun lowBandUnmeasuredCandidatesPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun loudnessAnchorScanRowsPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allSongsPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun allSongsForRediscoveryPage(afterId: Long, limit: Int) = emptyList<Nothing>()
        override suspend fun resolvedArtForLivenessSweep(): List<com.voxmachinaaudio.player.data.db.ArtLivenessCandidate> = emptyList()
        override suspend fun rearmArtForLivenessSweep(ids: List<Long>) {}
        override suspend fun canonicalLocationById(id: Long): String? = null
        override suspend fun findRowByCanonicalLocation(canonicalLocation: String, fileName: String): Long? = null
        override suspend fun findAnyRowHoldingCanonicalKey(canonicalLocation: String, fileName: String, excludeId: Long): SongDao.CanonicalKeyHolder? = null
        override suspend fun migrateFsRowToMediaStore(fsRowId: Long, msEntity: SongEntity) {}
        override suspend fun getSourceFilesystemRowsWithZeroAlbumId(): List<SongEntity> = emptyList()
        override suspend fun backfillFilesystemAlbumIds(rows: List<SongEntity>) = upsert(rows)
        override suspend fun deleteByTreeAuthority(treeAuthority: String) = Unit
        override suspend fun deleteScanDirCacheByTreeAuthority(treeAuthority: String) = Unit
        override suspend fun deleteByTreeAndPrefix(treeAuthority: String, rootDocId: String, rangeLow: String, rangeHigh: String) = Unit
        override suspend fun deletePlaylistRowsByMime(playlistMimes: Set<String>): Int = 0
        override suspend fun deletePlaylistRowsBySuffix(suffixPattern: String): Int = 0
        override suspend fun countAll(): Long = 0L
        override suspend fun countLossless(): Long = 0L
        override suspend fun losslessCensusRows(): List<com.voxmachinaaudio.player.data.db.SongDao.CodecCensusRow> = emptyList()
        override suspend fun countDsd(): Long = 0L
        override suspend fun findSongById(id: Long): SongEntity? = null
        override suspend fun chartaProvenance(id: Long): com.voxmachinaaudio.player.data.db.ChartaProvenance? = null
        override suspend fun findFirstSongByNormalizedAlbum(normalizedAlbumId: String): SongEntity? = null
        override suspend fun findFirstSongByNormalizedArtist(normalizedArtistId: String): SongEntity? = null
        override suspend fun findFirstSongByAlbumId(albumId: Long): SongEntity? = null
        override suspend fun albumArtUriToAlbumId(): List<com.voxmachinaaudio.player.data.db.AlbumArtUriAlbumIdRow> = emptyList()
        override suspend fun tagEnrichmentCandidates(): List<SongDao.TagEnrichmentCandidate> = emptyList()
        // Rite of the Kept Witness — G1.
        override fun updateCodecEnrichmentSync(songId: Long, codec: String?, lastEnrichedDateModified: Long) = Unit
        override fun updateTagEnrichmentSync(songId: Long, albumArtist: String?, genre: String?, composer: String?, compilation: Boolean?, bpm: Int?, initialKey: String?, albumMbid: String?, albumMedia: String?, albumVersion: String?, albumCatalogNumber: String?, albumBarcode: String?, recordLabel: String?, isrc: String?, releaseDate: String?, style: String?, country: String?, producer: String?, engineer: String?, mixer: String?, codec: String?, lastEnrichedDateModified: Long) = Unit
        override suspend fun identityRecomputeCandidates(): List<SongDao.IdentityRecomputeCandidate> = emptyList()
        override fun updateAlbumIdSync(songId: Long, albumId: Long) = Unit
        // Rite of the Unbidden Level — Gate 3.
        override suspend fun songIdsByAlbum(albumId: Long): List<Long> = emptyList()
        override suspend fun songIdsByNormalizedArtist(normalizedArtist: String): List<Long> = emptyList()
        override suspend fun songIdsByCanonicalLocation(canonicalLocation: String): List<Long> = emptyList()
        override suspend fun backfillCandidates(): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun staleTruePeakCandidates(cutoffMs: Long): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun staleDsdDecimatorCandidates(cutoffMs: Long, dsdMimeTypes: Collection<String>, dsdCompressionTypes: Collection<String>): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun lowBandUnmeasuredCandidates(): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun countLowBandUnmeasured(): Int = 0
        override suspend fun tempoUnmeasuredCandidatesPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun countTempoUnmeasured(): Int = 0
        override suspend fun countLowBandReady(): Int = 0
        override suspend fun countStaleTruePeak(cutoffMs: Long): Int = 0
        override suspend fun countStaleDsdDecimator(cutoffMs: Long, dsdMimeTypes: Collection<String>, dsdCompressionTypes: Collection<String>): Int = 0
        override suspend fun loudnessAnchorScanRows(): List<com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow> = emptyList()
        // Rite of the Album Charta — Gate A.
        override suspend fun albumChartaProvenance(albumId: Long): List<com.voxmachinaaudio.player.data.db.AlbumChartaProvenanceRow> = emptyList()
    }
}
