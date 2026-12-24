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

package com.voxmachinaaudio.player.data.dedup

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.MusicRepository
import com.voxmachinaaudio.player.data.LibrarySyncManager
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import com.voxmachinaaudio.player.data.Song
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
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.CleanupPreviewEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Clean Up Duplicates preview, composed by the PRODUCTION [CleanupPreviewComposer] (Rite of the Culled
 * Echo, Gate 1, B3; formerly a private mirror of `PlaybackViewModel.computeCleanupPreview`, now retired, so
 * these cases exercise the code the app runs). The canonical-copy comparator is the production
 * `MusicRepository.canonicalComparator`, built over a stub DAO as before.
 *
 * Each test carries its own TA1/TA2/TA3. Origin: Rite of Collation Gate 3 (scope item 8); the guarantee that
 * same-songId repeats are invisible to cleanup was reversed by the Regent's amendment of 2026-11-05.
 */
class CleanupPreviewSemanticsTest {

    private fun makeRepo(): MusicRepository {
        val storeFile = createTempFile("cleanup_preview_upgrade", ".preferences_pb").also { it.deleteOnExit() }
        val ds = PreferenceDataStoreFactory.create(produceFile = { storeFile })
        // Granted Tree Gate 2: LibrarySyncManager constructor param renamed ctx (was context).
        val syncMgr = LibrarySyncManager(
            ctx = null,
            songDao = StubSongDao(),
            upgradeStateStore = LibraryUpgradeStateStore(ds),
        )
        return MusicRepository(syncMgr, null)
    }

    private fun s(id: Long, bitDepth: Int? = 16, dateModified: Long = id, fileSize: Long? = id) = Song(
        id = id, title = "T", artist = "A", album = "Alb", albumId = 0L,
        durationMs = 200_000L, uri = "content://s/$id", albumArtUri = null,
        folderPath = "/m", dateAdded = dateModified, bitDepth = bitDepth,
        sampleRate = null, embeddedArtPath = null, mimeType = "audio/flac",
        isDsd = false, trackNumber = 1, discNumber = 1, albumArtist = null,
        mbid = null, fileName = "$id.flac", dateModified = dateModified,
        fileSize = fileSize,
    )

    private fun member(songId: Long, group: Long) = SongLogicalMembershipEntity(songId = songId, logicalSongId = group)

    private fun compose(
        entries: List<PlaylistEntry>,
        songs: Map<Long, Song> = emptyMap(),
        memberships: List<SongLogicalMembershipEntity> = emptyList(),
        overrides: List<UserDedupOverrideEntity> = emptyList(),
        preference: CanonicalPreference = CanonicalPreference.HighestBitDepth,
    ): CleanupPreview = CleanupPreviewComposer.compose(
        entries = entries,
        memberships = memberships,
        songsById = songs,
        overrides = overrides,
        comparator = makeRepo().canonicalComparator(preference),
    )

    /**
     * TA1 (what tested): `CleanupPreviewComposer.compose` over `[Resolved(1), Resolved(2)]`, both members of
     *   logical group 100, song 1 at 24-bit and song 2 at 16-bit, preference HighestBitDepth: one group,
     *   canonical 1, removeIds `[2]`, and no repeats.
     * TA2 (user-observable): a listener whose playlist holds two files of the same track is told to keep the
     *   higher-fidelity copy and to remove the other.
     * TA3 (semantics): Rite of Collation Gate 3 preview-equals-action (the group logic moved verbatim into the
     *   composer; campaign doc B3 / test 9) and library.L1 (named before Apply).
     */
    @Test
    fun `preview shows correct entries -- canonical kept, non-canonical removed`() {
        val preview = compose(
            entries = listOf(PlaylistEntry.Resolved(1L), PlaylistEntry.Resolved(2L)),
            songs = mapOf(1L to s(1L, bitDepth = 24), 2L to s(2L, bitDepth = 16)),
            memberships = listOf(member(1L, 100L), member(2L, 100L)),
        )
        assertEquals(listOf(CleanupPreviewEntry(100L, 1L, listOf(2L))), preview.groups)
        assertTrue(preview.repeats.isEmpty())
    }

    /**
     * TA1 (what tested): `compose` over `[42,42,42,99]` with 42 and 99 each alone in its own logical group
     *   (no cross-songId group exists), and again with no memberships at all: groups are empty and the repeat
     *   list holds exactly `RepeatPreviewEntry(42, extraCopies = 2)`. This inverts the Rite of Collation
     *   Gate 3 test, which asserted the preview was empty.
     * TA2 (user-observable): a listener who added the same track three times opens Clean Up Duplicates and is
     *   shown that track, with two later copies to remove; the dialog no longer claims there is nothing to
     *   do (the field report, Play Store 2026-11-05).
     * TA3 (semantics): campaign doc Cause 1 and B3 (repeats computed independently of the group path and its
     *   early returns); reverses `crusade_rite_of_collation` :159 per the amendment; library.L1 (named before
     *   Apply).
     */
    @Test
    fun `same-songId repeats are listed by the cleanup preview`() {
        val entries: List<PlaylistEntry> = listOf(
            PlaylistEntry.Resolved(42L), PlaylistEntry.Resolved(42L), PlaylistEntry.Resolved(42L),
            PlaylistEntry.Resolved(99L),
        )
        val songs = mapOf(42L to s(42L), 99L to s(99L))
        val singletons = listOf(member(42L, 100L), member(99L, 200L))

        val withMemberships = compose(entries, songs, singletons)
        assertTrue("no cross-songId group exists", withMemberships.groups.isEmpty())
        assertEquals(listOf(RepeatPreviewEntry(42L, 2)), withMemberships.repeats)

        val noMemberships = compose(entries, songs)
        assertTrue(noMemberships.groups.isEmpty())
        assertEquals(listOf(RepeatPreviewEntry(42L, 2)), noMemberships.repeats)
    }

    /**
     * TA1 (what tested): `compose` over a playlist holding repeats of two songs and a cross-copy group at once
     *   (`[1,2,1,7,7]`, songs 1 and 2 in group 100 with 2 non-canonical, song 7 ungrouped): both lists are
     *   populated: the group `{keep 1, remove [2]}` and the repeats `[RepeatPreviewEntry(1, 1),
     *   RepeatPreviewEntry(7, 1)]`; the repeat of the canonical (1) is listed.
     * TA2 (user-observable): when a playlist has both kinds of duplicate the listener is shown both in one
     *   Apply, and a repeat of the kept copy is not hidden behind the cross-file cleanup.
     * TA3 (semantics): campaign doc B3 ("repeats of a canonical or of an ungrouped song are listed"; both
     *   lists).
     */
    @Test
    fun `groups and repeats are both composed, a repeat of the canonical is listed`() {
        val preview = compose(
            entries = listOf(1L, 2L, 1L, 7L, 7L).map { PlaylistEntry.Resolved(it) },
            songs = mapOf(1L to s(1L, bitDepth = 24), 2L to s(2L, bitDepth = 16), 7L to s(7L)),
            memberships = listOf(member(1L, 100L), member(2L, 100L)),
        )
        assertEquals(listOf(CleanupPreviewEntry(100L, 1L, listOf(2L))), preview.groups)
        assertEquals(listOf(RepeatPreviewEntry(1L, 1), RepeatPreviewEntry(7L, 1)), preview.repeats)
    }

    /**
     * TA1 (what tested): `compose` over `[1,2,2,2]` where group 100 = {1, 2} and song 1 is canonical (24-bit):
     *   song 2 is a group non-canonical that also repeats; asserts the group lists `removeIds [2]` and the
     *   repeat list does NOT contain song 2 (no double listing); `removedEntryCount` is 3 (all three
     *   occurrences of song 2), and applying the preview's `dropSongIds`/`collapseSongIds` to the entries
     *   through the production `PlaylistRepository.cullDuplicates` leaves `[1]`, i.e. exactly 3 entries went.
     * TA2 (user-observable): a lesser copy that appears several times is shown once, as removed wholesale, and
     *   the count line states exactly the number of entries Apply removes (three here), neither more nor
     *   fewer.
     * TA3 (semantics): campaign doc B3 "no double-listing" and Veritas R1 (truthful count); library.L1
     *   (the named removal is the whole removal).
     */
    @Test
    fun `a repeat of a group non-canonical is not listed twice and the count is exact`() {
        val preview = compose(
            entries = listOf(1L, 2L, 2L, 2L).map { PlaylistEntry.Resolved(it) },
            songs = mapOf(1L to s(1L, bitDepth = 24), 2L to s(2L, bitDepth = 16)),
            memberships = listOf(member(1L, 100L), member(2L, 100L)),
        )
        assertEquals(listOf(CleanupPreviewEntry(100L, 1L, listOf(2L))), preview.groups)
        assertTrue("song 2 is removed wholesale by the group", preview.repeats.isEmpty())
        assertEquals(3, preview.removedEntryCount)
        assertEquals(entriesOf(1L), applyPreview(listOf(1L, 2L, 2L, 2L), preview))
    }

    private fun entriesOf(vararg ids: Long): List<PlaylistEntry> = ids.map { PlaylistEntry.Resolved(it) }

    /** Applies [preview] to [ids] exactly as `applyCleanupDuplicates` does, through production `cullDuplicates`. */
    private fun applyPreview(ids: List<Long>, preview: CleanupPreview): List<PlaylistEntry> =
        com.voxmachinaaudio.player.data.PlaylistRepository.cullDuplicates(
            entriesOf(*ids.toLongArray()), preview.dropSongIds, preview.collapseSongIds,
        )

    /**
     * TA1 (what tested): over `[1,2,2,1,7,7,7,G]` (group 100 = {1,2}, canonical 1; song 7 ungrouped; a Ghost),
     *   asserts `removedEntryCount` (2 for song 2 + 1 for the repeat of 1 + 2 for song 7 = 5) equals
     *   `entries.size - cullDuplicates(entries, dropSongIds, collapseSongIds).size` computed through the
     *   production transform.
     * TA2 (user-observable): the "N entries would be removed" line always equals the number of rows that
     *   actually disappear from the playlist when the listener taps Apply.
     * TA3 (semantics): Veritas R1; library.L1 (preview equals action).
     */
    @Test
    fun `the preview count equals the entries Apply removes`() {
        val ghost = PlaylistEntry.Ghost("/g.flac", "G", null)
        val entries: List<PlaylistEntry> = entriesOf(1L, 2L, 2L, 1L, 7L, 7L, 7L) + ghost
        val preview = CleanupPreviewComposer.compose(
            entries = entries,
            memberships = listOf(member(1L, 100L), member(2L, 100L)),
            songsById = mapOf(1L to s(1L, bitDepth = 24), 2L to s(2L, bitDepth = 16), 7L to s(7L)),
            overrides = emptyList(),
            comparator = makeRepo().canonicalComparator(CanonicalPreference.HighestBitDepth),
        )
        val after = com.voxmachinaaudio.player.data.PlaylistRepository.cullDuplicates(
            entries, preview.dropSongIds, preview.collapseSongIds,
        )
        assertEquals(5, preview.removedEntryCount)
        assertEquals(entries.size - after.size, preview.removedEntryCount)
        assertEquals(listOf(PlaylistEntry.Resolved(1L), PlaylistEntry.Resolved(7L), ghost), after)
    }

    /**
     * TA1 (what tested): `CleanupPreview.dropSongIds` is the union of every group's `removeIds`;
     *   `collapseSongIds` is the set of repeat songIds; both are empty for an empty preview; and `isEmpty`
     *   is false when only repeats (or only groups) exist.
     * TA2 (user-observable): Apply removes exactly the songs the dialog named, no more: the sets handed to the
     *   write come straight from the previewed rows.
     * TA3 (semantics): Veritas R2 (set derivation in the pure type, the VM-link proof); library.L1 (only
     *   previewed songIds are touched).
     */
    @Test
    fun `the preview derives the drop and collapse sets`() {
        val groupA = CleanupPreviewEntry(100L, 1L, listOf(2L, 3L))
        val groupB = CleanupPreviewEntry(200L, 10L, listOf(11L))
        val both = CleanupPreview(listOf(groupA, groupB), listOf(RepeatPreviewEntry(7L, 2), RepeatPreviewEntry(8L, 1)), removedEntryCount = 6)
        assertEquals(setOf(2L, 3L, 11L), both.dropSongIds)
        assertEquals(setOf(7L, 8L), both.collapseSongIds)
        assertTrue(!both.isEmpty)

        val empty = CleanupPreview(emptyList(), emptyList(), removedEntryCount = 0)
        assertTrue(empty.dropSongIds.isEmpty())
        assertTrue(empty.collapseSongIds.isEmpty())
        assertTrue(empty.isEmpty)

        assertTrue(!CleanupPreview(emptyList(), listOf(RepeatPreviewEntry(7L, 1)), 1).isEmpty)
        assertTrue(!CleanupPreview(listOf(groupA), emptyList(), 2).isEmpty)
    }

    /**
     * TA1 (what tested): over `[5,5,6,6]` with only song 5 present in `songsById` (6 is gone from the
     *   library), `compose` lists the repeat of 5 and does NOT list 6; the sets and count follow (collapse
     *   {5}, count 1).
     * TA2 (user-observable): a track whose file has left the library, shown as unavailable, is treated like
     *   an unavailable entry: cleanup neither lists nor collapses its repeats, while playable repeats in the
     *   same playlist are still offered.
     * TA3 (semantics): Regent ruling F7 (2026-11-05) and Ruling F2 (unavailable entries are out of scope).
     */
    @Test
    fun `a repeat of a song absent from the library is not listed`() {
        val preview = compose(
            entries = entriesOf(5L, 5L, 6L, 6L),
            songs = mapOf(5L to s(5L)),
        )
        assertEquals(listOf(RepeatPreviewEntry(5L, 1)), preview.repeats)
        assertEquals(setOf(5L), preview.collapseSongIds)
        assertEquals(1, preview.removedEntryCount)
        assertEquals(entriesOf(5L, 6L, 6L), applyPreview(listOf(5L, 5L, 6L, 6L), preview))
    }

    /**
     * TA1 (what tested): `compose` over empty, single-entry, all-identical-Ghost and distinct-songs playlists:
     *   asserts the preview is empty in each (`groups` and `repeats` both empty, `isEmpty` true).
     * TA2 (user-observable): a playlist with nothing to clean (no repeats, or only unavailable entries) shows
     *   the empty-state line and no Apply, rather than offering to remove something.
     * TA3 (semantics): campaign doc Ruling F2 (Ghosts out of scope) and B3 ("an empty CleanupPreview is a
     *   value").
     */
    @Test
    fun `nothing to clean yields an empty preview, and Ghosts never count`() {
        val ghost = PlaylistEntry.Ghost("/old/x.flac", "X", "Y")
        for (entries in listOf(
            emptyList<PlaylistEntry>(),
            listOf(PlaylistEntry.Resolved(5L)),
            listOf(ghost, ghost, ghost),
            listOf(PlaylistEntry.Resolved(5L), PlaylistEntry.Resolved(6L)),
        )) {
            val preview = compose(entries, mapOf(5L to s(5L), 6L to s(6L)))
            assertTrue("groups must be empty for $entries", preview.groups.isEmpty())
            assertTrue("repeats must be empty for $entries", preview.repeats.isEmpty())
            assertTrue(preview.isEmpty)
        }
    }

    /**
     * TA1 (what tested): `compose` with no comparator (`null`, the music repository unavailable) over a
     *   playlist with a cross-copy group and a repeat: groups are empty yet the repeat is still listed; and
     *   with the group's songs absent from `songsById`, the canonical falls back to the group's first playlist
     *   songId.
     * TA2 (user-observable): when song details cannot be loaded the dialog still offers the repeat removal and
     *   names the rows by their ids rather than failing or going blank.
     * TA3 (semantics): campaign doc B3 (repeats independent of the group path's early returns, e.g. the
     *   `musicRepo ?: return` branch) and the moved-verbatim group fallback (`ids.first()`).
     */
    @Test
    fun `repeats survive an unavailable comparator, and absent songs fall back to the first id`() {
        val entries = listOf(1L, 2L, 2L).map { PlaylistEntry.Resolved(it) }
        val memberships = listOf(member(1L, 100L), member(2L, 100L))
        val present = mapOf(1L to s(1L), 2L to s(2L))
        val noComparator = CleanupPreviewComposer.compose(entries, memberships, present, emptyList(), null)
        assertTrue(noComparator.groups.isEmpty())
        assertEquals(listOf(RepeatPreviewEntry(2L, 1)), noComparator.repeats)

        val absent = compose(entries, emptyMap(), memberships)
        assertEquals(listOf(CleanupPreviewEntry(100L, 1L, listOf(2L))), absent.groups)
    }

    /**
     * TA1 (what tested): `compose` over `[1,2]` in group 100 (song 1 would win on bit depth) with a
     *   `UserDedupOverrideEntity` whose fingerprint is `fingerprintOf("T","A",200000)` and whose
     *   canonicalSongId is 2: the group's canonical is the overridden 2 and removeIds is `[1]`.
     * TA2 (user-observable): a listener who chose a different copy as the preferred one in Manage Duplicates
     *   is shown that copy kept by cleanup, not the one the automatic comparator would prefer.
     * TA3 (semantics): preview-equals-action invariant of Rite of Collation Gate 3 (override honoured), kept
     *   intact by the move into the composer (campaign doc B3 / test 9).
     */
    @Test
    fun `a user override decides the canonical`() {
        val fp = fingerprintOf(title = "T", artist = "A", durationMs = 200_000L)
        val preview = compose(
            entries = listOf(PlaylistEntry.Resolved(1L), PlaylistEntry.Resolved(2L)),
            songs = mapOf(1L to s(1L, bitDepth = 24), 2L to s(2L, bitDepth = 16)),
            memberships = listOf(member(1L, 100L), member(2L, 100L)),
            overrides = listOf(UserDedupOverrideEntity(fingerprint = fp, canonicalSongId = 2L)),
        )
        assertEquals(listOf(CleanupPreviewEntry(100L, 2L, listOf(1L))), preview.groups)
    }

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
        // Granted Tree Gate 2: renamed from allMediaStoreFolderAndFileNames.
        override suspend fun allMediaStoreCanonicalLocationAndFileNames(): List<SongDao.IdCanonicalLocationFileName> = emptyList()
        // Granted Tree Gate 2: added alongside allMediaStoreCanonicalLocationAndFileNames.
        override suspend fun allFilesystemCanonicalLocationAndFileNames(): List<SongDao.IdCanonicalLocationFileName> = emptyList()
        override suspend fun allFilesystemCanonicalProjection(): List<SongDao.SafCanonicalProjection> = emptyList()
        // Granted Tree Gate 2: added for dateAdded preservation on rescans.
        override suspend fun allFilesystemIdsAndDateAdded(): List<SongDao.IdDateAdded> = emptyList()
        override suspend fun upsert(songs: List<SongEntity>) = Unit
        override suspend fun deleteMediaStoreSongsByIds(ids: List<Long>) = Unit
        // Granted Tree Gate 2: single-row delete variant.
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
        // Granted Tree Gate 2: now returns List<DirCacheKey> (was List<String>).
        override suspend fun allScanDirCacheKeys(): List<SongDao.DirCacheKey> = emptyList()
        override suspend fun upsertDirCache(entries: List<ScanDirCacheEntity>) = Unit
        override suspend fun deleteAllScanDirCache() = Unit
        // Granted Tree Gate 2: replaces deleteScanDirCacheByCanonicals.
        override suspend fun deleteScanDirCacheByTreePrefix(
            treeAuthority: String,
            rootDocId: String,
            rangeLow: String,
            rangeHigh: String,
        ) = Unit
        // Granted Tree Gate 2: SAF dir-key projection.
        override suspend fun allFilesystemDirKeys(): List<SongDao.IdDirKey> = emptyList()
    override suspend fun probeUrisForHierarchicalRoot(treeAuthority: String, rootDocId: String, rootDocIdPrefix: String, limit: Int): List<String> = emptyList()
    override suspend fun probeUrisForOpaqueRoot(treeAuthority: String, limit: Int): List<String> = emptyList()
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
        // Granted Tree Gate 2: renamed from folderPathById.
        override suspend fun canonicalLocationById(id: Long): String? = null
        // Granted Tree Gate 2: replaces old findFilesystemRowByPath(folderPath, fileName).
        override suspend fun findRowByCanonicalLocation(canonicalLocation: String, fileName: String): Long? = null
        override suspend fun findAnyRowHoldingCanonicalKey(canonicalLocation: String, fileName: String, excludeId: Long): SongDao.CanonicalKeyHolder? = null
        override suspend fun migrateFsRowToMediaStore(fsRowId: Long, msEntity: SongEntity) {}
        override suspend fun getSourceFilesystemRowsWithZeroAlbumId(): List<SongEntity> = emptyList()
        override suspend fun backfillFilesystemAlbumIds(rows: List<SongEntity>) = upsert(rows)
        // Granted Tree Gate 2: authority-wide delete for opaque-token providers.
        override suspend fun deleteByTreeAuthority(treeAuthority: String) = Unit
        override suspend fun deleteScanDirCacheByTreeAuthority(treeAuthority: String) = Unit
        override suspend fun deleteAuthorityCascade(treeAuthority: String) = Unit
        override suspend fun deleteByTreeAndPrefix(
            treeAuthority: String,
            rootDocId: String,
            rangeLow: String,
            rangeHigh: String,
        ) = Unit
        // Rite of the Refused Manifest: playlist-contamination cleanup.
        override suspend fun deletePlaylistContamination(
            playlistMimes: Set<String>,
            playlistExtensions: Set<String>,
        ): Int = 0
        override suspend fun deletePlaylistRowsByMime(playlistMimes: Set<String>): Int = 0
        override suspend fun deletePlaylistRowsBySuffix(suffixPattern: String): Int = 0
        // Phase 1b Sanctum side-effects — no-op for test isolation.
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
        override suspend fun countLowBandReady(): Int = 0
        override suspend fun tempoUnmeasuredCandidatesPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.BackfillCandidateRow> = emptyList()
        override suspend fun countTempoUnmeasured(): Int = 0
        override suspend fun countStaleTruePeak(cutoffMs: Long): Int = 0
        override suspend fun countStaleDsdDecimator(cutoffMs: Long, dsdMimeTypes: Collection<String>, dsdCompressionTypes: Collection<String>): Int = 0
        override suspend fun loudnessAnchorScanRows(): List<com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow> = emptyList()
        // Rite of the Album Charta — Gate A.
        override suspend fun albumChartaProvenance(albumId: Long): List<com.voxmachinaaudio.player.data.db.AlbumChartaProvenanceRow> = emptyList()
    }
}
