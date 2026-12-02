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

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.CursorWrapper
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.compose.runtime.mutableStateOf
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.LibraryRootEntity
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.lyrics.LyricCarrier
import com.voxmachinaaudio.player.data.lyrics.LyricContainerFixtures
import com.voxmachinaaudio.player.data.lyrics.LyricLine
import com.voxmachinaaudio.player.data.lyrics.LyricRead
import com.voxmachinaaudio.player.data.lyrics.LyricReadAnswer
import com.voxmachinaaudio.player.data.lyrics.Lyrics
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter
import com.voxmachinaaudio.player.ui.screens.NowPlayingVerseFeed
import com.voxmachinaaudio.player.ui.screens.SeekDisplayState
import com.voxmachinaaudio.player.ui.screens.ViewModelVerseFlagStore
import com.voxmachinaaudio.player.ui.verse.VerseCarrierState
import com.voxmachinaaudio.player.ui.verse.VerseTrackRef
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The production facade [LibrarySyncManager.readLyricCandidatesForSong], end to end through the
 * real chain: song row -> parent-document resolver -> read-side child listing -> stem match ->
 * bounded read -> charset chain -> real `MediaAnnalist.extractLyricCandidates` -> assembly.
 * A plain [ContentProvider] stands in for the storage provider (it answers the children query
 * and serves files by document id); the real provider's cost and grant behaviour are the device
 * leg's (D3, D17, D23). Rite of the Inscribed Verse, G2 (d)/(e)/(f).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibrarySyncManagerReadLyricsTest {

    class FakeDocsProvider : ContentProvider() {
        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            queryCount.incrementAndGet()
            if (listingFails) error("provider died")
            if (nullCursor) return null
            val rows = MatrixCursor(
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                ),
            ).also { c -> docs.forEach { (docId, file) -> c.addRow(arrayOf(docId, file.name)) } }
            if (!iterationFails) return rows
            // The provider dies DURING the walk (S-F1): the `query()` call itself succeeds.
            return object : CursorWrapper(rows) {
                private var moves = 0
                override fun moveToNext(): Boolean {
                    if (++moves == 2) error("provider died mid-iteration")
                    return super.moveToNext()
                }
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            // A document-shaped uri names its file by document id; a MediaStore-shaped row
            // (S-F3 (a)) names it by its last path segment, inside the same fake folder.
            val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
                ?: "primary:Music/${uri.lastPathSegment}"
            onOpen?.invoke(docId)
            val file = docs[docId] ?: throw FileNotFoundException(uri.toString())
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

        companion object {
            @Volatile var docs: Map<String, File> = emptyMap()
            @Volatile var listingFails = false
            @Volatile var iterationFails = false
            @Volatile var nullCursor = false

            /** Called with the document id of every file the provider is asked to open. */
            @Volatile var onOpen: ((String) -> Unit)? = null
            val queryCount = AtomicInteger(0)
        }
    }

    private class FakeSongDao(private val rows: Map<Long, SongEntity>) : NoopSongDao() {
        override suspend fun findSongById(id: Long): SongEntity? = rows[id]
    }

    private val authority = "vm.lyric.docs"
    private val dir = File.createTempFile("g2facade", "").let { it.delete(); it.mkdirs(); it }

    @Before
    fun setUp() {
        Robolectric.setupContentProvider(FakeDocsProvider::class.java, authority)
        FakeDocsProvider.listingFails = false
        FakeDocsProvider.iterationFails = false
        FakeDocsProvider.nullCursor = false
        FakeDocsProvider.onOpen = null
        FakeDocsProvider.queryCount.set(0)
        FakeDocsProvider.docs = emptyMap()
    }

    @After
    fun tearDown() {
        FakeDocsProvider.onOpen = null
        FakeDocsProvider.docs = emptyMap()
        dir.deleteRecursively()
    }

    private fun write(name: String, bytes: ByteArray): File = File(dir, name).apply { writeBytes(bytes) }

    private fun docId(name: String) = "primary:Music/$name"

    private fun safRow(fileName: String = "Song.flac") = SongEntity(
        id = 1L, title = "T", artist = "A", album = "Al", albumId = 0L, durationMs = 1_000L,
        uri = "content://$authority/tree/primary%3AMusic/document/primary%3AMusic%2F${Uri.encode(fileName)}",
        albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "saf:$authority:primary:Music", dateAdded = 1L, bitDepth = null, sampleRate = null,
        fileName = fileName, sourceType = SongEntity.SOURCE_FILESYSTEM,
    )

    private fun manager(rows: List<SongEntity>): LibrarySyncManager {
        val store = LibraryUpgradeStateStore(
            PreferenceDataStoreFactory.create(produceFile = { File(dir, "upgrade_${System.nanoTime()}.preferences_pb") }),
        )
        return LibrarySyncManager(
            ctx = RuntimeEnvironment.getApplication(),
            songDao = FakeSongDao(rows.associateBy { it.id }),
            upgradeStateStore = store,
        )
    }

    private fun manager(row: SongEntity?): LibrarySyncManager = manager(listOfNotNull(row))

    private fun answer(row: SongEntity?): LyricReadAnswer = runBlocking { manager(row).readLyricCandidatesForSong(1L) }

    private fun read(row: SongEntity?): LyricRead? = answer(row).read

    /** A SAF row of the fake folder [folder] ("Music" by default) for `<name>`, with id [id]. */
    private fun safRowIn(id: Long, name: String, folder: String = "Music") = safRow(name).copy(
        id = id,
        uri = "content://$authority/tree/primary%3A$folder/document/primary%3A$folder%2F${Uri.encode(name)}",
        canonicalLocation = "saf:$authority:primary:$folder",
    )

    private val flacWithPlainLyric
        get() = LyricContainerFixtures.flac(listOf("TITLE=T", "LYRICS=embedded plain\nwords"))

    private val syncedSidecar = "[00:01.00]sidecar a\n[00:02.00]sidecar b".toByteArray()

    /**
     * TA1 (what tested): a SAF row whose folder holds `Song.flac` (Vorbis `LYRICS`, plain) and a
     * sibling `SONG.LRC` (synced): the facade returns the sidecar as primary, Synced with its
     * two lines, carrier `SIDECAR_LRC`, and the file's own text as the alternate, Unsynced,
     * carrier `VORBIS_LYRICS`.
     *
     * TA2 (user-observable): a `.lrc` the listener dropped beside a track is the verse shown
     * first, and the file's own words are one tap away.
     *
     * TA3 (semantics): preserves D2 (sidecar first), campaign §4.5.1 (both legs on one pass;
     * alternate carried as lines) and P-I9 (the facade drives the sibling).
     */
    @Test
    fun sidecar_is_primary_and_the_file_text_is_the_alternate() {
        FakeDocsProvider.docs = mapOf(
            docId("Song.flac") to write("Song.flac", flacWithPlainLyric),
            docId("SONG.LRC") to write("SONG.LRC", syncedSidecar),
        )
        val read = read(safRow())!!
        assertEquals(LyricCarrier.SIDECAR_LRC, read.primaryCarrier)
        assertEquals(
            Lyrics.Synced(listOf(LyricLine(1_000L, "sidecar a"), LyricLine(2_000L, "sidecar b")), 0L),
            read.primary,
        )
        assertEquals(LyricCarrier.VORBIS_LYRICS, read.alternateCarrier)
        assertEquals(Lyrics.Unsynced(listOf(LyricLine(null, "embedded plain"), LyricLine(null, "words"))), read.alternate)
    }

    /**
     * TA1 (what tested): the fallbacks. No `.lrc` in the folder; a whitespace-only `.lrc`; a
     * `.lrc` over the 256 KiB cap; a failing folder listing: each yields the file's own lyric
     * as primary with no alternate. A folder with neither a `.lrc` nor an embedded lyric yields
     * `null`; so does a row that no longer exists.
     *
     * TA2 (user-observable): whatever goes wrong with the sidecar (absent, empty, huge, folder
     * unreadable) the track still shows its own lyrics; a lyricless track shows nothing.
     *
     * TA3 (semantics): preserves campaign G2 (f) "a sidecar yielding nothing counts as absent
     * and the embedded candidates are consulted", Logis #23 (over-cap skipped) and F8 (fail
     * closed to the embedded candidates).
     */
    @Test
    fun every_sidecar_failure_falls_back_to_the_embedded_text() {
        val flac = write("Song.flac", flacWithPlainLyric)

        fun assertEmbeddedOnly(label: String) {
            val read = read(safRow())!!
            assertEquals(label, LyricCarrier.VORBIS_LYRICS, read.primaryCarrier)
            assertNull(label, read.alternate)
            assertNull(label, read.alternateCarrier)
        }

        FakeDocsProvider.docs = mapOf(docId("Song.flac") to flac)
        assertEmbeddedOnly("no sidecar")

        FakeDocsProvider.docs = mapOf(docId("Song.flac") to flac, docId("Song.lrc") to write("Song.lrc", "  \n\t".toByteArray()))
        assertEmbeddedOnly("blank sidecar")

        FakeDocsProvider.docs = mapOf(
            docId("Song.flac") to flac,
            docId("Song.lrc") to write("Song.lrc", ByteArray(256 * 1024 + 1) { 'a'.code.toByte() }),
        )
        assertEmbeddedOnly("over-cap sidecar")

        FakeDocsProvider.docs = mapOf(docId("Song.flac") to flac, docId("Song.lrc") to write("Song.lrc", syncedSidecar))
        FakeDocsProvider.listingFails = true
        assertEmbeddedOnly("listing failure")
        FakeDocsProvider.listingFails = false

        FakeDocsProvider.docs = mapOf(docId("Song.flac") to write("Song.flac", LyricContainerFixtures.flac(listOf("TITLE=T"))))
        assertNull("no lyric anywhere", read(safRow()))
        assertNull("row gone", read(null))
    }

    /**
     * TA1 (what tested): a legacy `file://` row whose `.lrc` lies beside the file on disk: the
     * sidecar leg fails closed (no parent document can be derived from a `file://` row with no
     * SAF coordinates), so only the file's own lyric is returned.
     *
     * TA2 (user-observable): on the rare legacy row the Engine does not guess a folder; the
     * track's embedded lyrics still show.
     *
     * TA3 (semantics): preserves campaign PL-3 / §4.2 ("a legacy `file://` row fails closed on
     * the sidecar leg") and the resolver's fail-closed contract.
     */
    @Test
    fun legacy_file_row_fails_closed_on_the_sidecar_leg() {
        val flac = write("Song.flac", flacWithPlainLyric)
        write("Song.lrc", syncedSidecar)
        val row = safRow().copy(uri = flac.toURI().toString())

        val read = read(row)!!
        assertEquals(LyricCarrier.VORBIS_LYRICS, read.primaryCarrier)
        assertNull(read.alternate)
        assertTrue(read.primary is Lyrics.Unsynced)
    }

    /**
     * TA1 (what tested): S-F1. The sidecar leg fails closed on its own. (a) The provider's
     * `query()` succeeds but the children cursor throws part-way through its iteration (the
     * lister's guard answers `null`); (b) the folder-listing seam itself throws a
     * `RuntimeException` that no lister guard sees (the facade's own net): in both, the
     * facade returns the file's embedded lyric as primary, with no alternate and no
     * exception.
     *
     * TA2 (user-observable): a storage provider that dies mid-listing never hides the track's
     * own lyrics and never crashes the screen.
     *
     * TA3 (semantics): preserves S-F1 / F8 (the sidecar leg is wrapped exactly as the embedded
     * leg is: cancellation rethrown, anything else logged and `Undetermined`) and the
     * `Undetermined != Absent` discipline. Complements `every_sidecar_failure_falls_back...`,
     * whose `listingFails` row covers only the `query()` throw.
     */
    @Test
    fun a_provider_that_dies_mid_cursor_or_a_throwing_lister_still_yields_the_embedded_lyric() {
        FakeDocsProvider.docs = mapOf(
            docId("Song.flac") to write("Song.flac", flacWithPlainLyric),
            docId("Song.lrc") to write("Song.lrc", syncedSidecar),
        )

        FakeDocsProvider.iterationFails = true
        val midCursor = read(safRow())!!
        assertEquals(LyricCarrier.VORBIS_LYRICS, midCursor.primaryCarrier)
        assertNull(midCursor.alternate)
        FakeDocsProvider.iterationFails = false

        val manager = manager(safRow())
        manager.sidecarChildLister = { _, _, _ -> throw IllegalStateException("lister exploded") }
        val thrown = runBlocking { manager.readLyricCandidatesForSong(1L).read }!!
        assertEquals(LyricCarrier.VORBIS_LYRICS, thrown.primaryCarrier)
        assertNull(thrown.alternate)
    }

    /**
     * TA1 (what tested): S-F3 (a). A MediaStore-source row (`SOURCE_MEDIASTORE`, a `uri` with
     * no document shape) carrying `(treeAuthority, parentDocId)` coordinates, with a real
     * `library_root` grant row seeded: the parent resolves through the REAL
     * `resolveTreeUriFor` (no fake resolver), the folder is listed, the sibling `Song.lrc` is
     * found and returned as primary, the file's own text as alternate. The same row after the
     * grant is removed (no covering grant) fails closed to the embedded lyric.
     *
     * TA2 (user-observable): a library scanned through MediaStore (not the folder picker)
     * still shows the `.lrc` beside its tracks once a folder grant covers them, and shows the
     * track's own lyrics, not nothing, when the grant is gone.
     *
     * TA3 (semantics): preserves Rite of the Reachable File (MediaStore rows reach their
     * folder through coordinates, one grant matcher), campaign §4.2 (`Undetermined` on an
     * unresolved parent) and the facade chain end to end; closes the Scrutator's S-F3 (a).
     */
    @Test
    fun a_mediastore_row_reaches_its_sidecar_through_the_real_grant_resolver() {
        // a class earlier in this fork may have left the singleton open
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
        val db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
        try {
            runBlocking {
                withContext(Dispatchers.IO) { db.clearAllTables() }
                db.libraryRootDao().add(
                    LibraryRootEntity(
                        treeUri = "content://$authority/tree/${Uri.encode("primary:Music")}",
                        displayName = "Music",
                        authority = authority,
                        grantedAt = 0L,
                    ),
                )
            }
            FakeDocsProvider.docs = mapOf(
                docId("Song.flac") to write("Song.flac", flacWithPlainLyric),
                docId("Song.lrc") to write("Song.lrc", syncedSidecar),
            )
            val msRow = safRow().copy(
                sourceType = SongEntity.SOURCE_MEDIASTORE,
                uri = "content://$authority/audio/Song.flac",
                treeAuthority = authority,
                parentDocId = "primary:Music",
            )

            val granted = read(msRow)!!
            assertEquals(LyricCarrier.SIDECAR_LRC, granted.primaryCarrier)
            assertEquals(LyricCarrier.VORBIS_LYRICS, granted.alternateCarrier)

            runBlocking { withContext(Dispatchers.IO) { db.clearAllTables() } }
            val revoked = read(msRow)!!
            assertEquals(LyricCarrier.VORBIS_LYRICS, revoked.primaryCarrier)
            assertNull(revoked.alternate)
        } finally {
            runBlocking { withContext(Dispatchers.IO) { db.clearAllTables() } }
            AppDatabase.resetForTest()
        }
    }

    /**
     * TA1 (what tested): the one-entry listing slot (campaign §4.8 as folded and amended). Through one
     * manager: two tracks of one folder cost ONE provider listing; a track of a DIFFERENT
     * folder costs a second; returning to the first folder costs a third (the entry is
     * replaced, not accumulated). A listing the provider answered with a null cursor is never
     * cached: the same folder is listed again on the next call, and once the provider
     * recovers the good listing is cached from then on. Every call still returns the right
     * lyric (the `.lrc` beside its own track).
     *
     * TA2 (user-observable): an album of twelve tracks reads its folder once, not twelve
     * times, so skipping through it stays quick on a slow storage provider; a folder that
     * failed once is tried again rather than remembered as empty.
     *
     * TA3 (semantics): preserves campaign §4.8 (cache inside the facade's sidecar leg, LSM
     * lifetime; a `null` listing is never cached) and D23 (staleness = next parent change,
     * declared in the KDoc).
     */
    @Test
    fun the_listing_is_cached_per_parent_and_a_failed_listing_is_never_cached() {
        FakeDocsProvider.docs = mapOf(
            docId("Song.flac") to write("Song.flac", flacWithPlainLyric),
            docId("Song.lrc") to write("Song.lrc", syncedSidecar),
            docId("Two.flac") to write("Two.flac", flacWithPlainLyric),
            "primary:Other/Three.flac" to write("Three.flac", flacWithPlainLyric),
        )
        val manager = manager(
            listOf(
                safRowIn(1L, "Song.flac"),
                safRowIn(2L, "Two.flac"),
                safRowIn(3L, "Three.flac", folder = "Other"),
            ),
        )
        fun readOf(id: Long) = runBlocking { manager.readLyricCandidatesForSong(id).read }!!

        assertEquals(LyricCarrier.SIDECAR_LRC, readOf(1L).primaryCarrier)
        assertEquals(1, FakeDocsProvider.queryCount.get())
        assertEquals("Two.flac has no .lrc but shares the cached folder listing", LyricCarrier.VORBIS_LYRICS, readOf(2L).primaryCarrier)
        assertEquals("same parent -> still one listing", 1, FakeDocsProvider.queryCount.get())

        readOf(3L)
        assertEquals("a different parent -> a second listing", 2, FakeDocsProvider.queryCount.get())
        readOf(1L)
        assertEquals("back to the first parent -> the one entry was replaced", 3, FakeDocsProvider.queryCount.get())
        readOf(1L)
        assertEquals(3, FakeDocsProvider.queryCount.get())

        // A null listing is never cached.
        readOf(3L) // replaces the entry with the "Other" folder; 4 listings so far
        assertEquals(4, FakeDocsProvider.queryCount.get())
        FakeDocsProvider.nullCursor = true
        readOf(1L)
        readOf(1L)
        assertEquals("two null listings of the same folder -> listed twice", 6, FakeDocsProvider.queryCount.get())
        FakeDocsProvider.nullCursor = false
        assertEquals(LyricCarrier.SIDECAR_LRC, readOf(1L).primaryCarrier)
        readOf(1L)
        assertEquals("recovered: listed once more, then cached", 7, FakeDocsProvider.queryCount.get())
    }

    // ── The §4.8 bound, as amended: caller released at the deadline, single-flight per parent,
    //    a late listing populates the slot, the two legs concurrent ───────────────────────────

    private val realLister = com.voxmachinaaudio.player.data.enrichment.writeback.SafChildLister

    /** A manager over [rows] whose sidecar bound is shortened to [boundMs]. */
    private fun boundedManager(boundMs: Long, vararg rows: SongEntity): LibrarySyncManager =
        manager(rows.toList()).also { it.sidecarLegTimeoutMs = boundMs }

    private fun seedFolderMusic() {
        FakeDocsProvider.docs = mapOf(
            docId("Song.flac") to write("Song.flac", flacWithPlainLyric),
            docId("Song.lrc") to write("Song.lrc", syncedSidecar),
            docId("Two.flac") to write("Two.flac", flacWithPlainLyric),
        )
    }

    /** Waits (bounded) for [condition]; the drain of a listing the callers have left. */
    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < until) Thread.sleep(10)
        assertTrue("timed out waiting for: $what", condition())
    }

    /**
     * TA1 (what tested): the caller is released at the deadline. At the 150 ms seam a lister
     * that IGNORES its signal and sleeps 1 500 ms (a signal-blind provider) cannot hold the
     * facade: it returns the embedded lyric as primary (sidecar leg `Undetermined`, no
     * alternate) in under 1 000 ms (the measured elapsed figure is printed, after a warm-up
     * call so class loading is not billed to the bound); the slow listing is left to drain.
     *
     * TA2 (user-observable): a hung storage provider delays the verse by at most the bound and
     * costs the listener nothing but the `.lrc` for that track; the track's own lyrics show.
     *
     * TA3 (semantics): preserves campaign §4.8 as amended ("the bound releases the CALLER at the
     * deadline regardless of provider cooperation" — the listing runs as a deferred on the
     * manager's own scope with a timed `await`) and Juris's bound hazard. Real time, not
     * `runTest` virtual time: the facade hops to `Dispatchers.IO`, which the test scheduler does
     * not control.
     */
    @Test
    fun a_signal_blind_stalled_listing_releases_the_caller_at_the_deadline() {
        seedFolderMusic()
        read(safRow()) // warm-up: class loading and the first provider round trip

        val manager = boundedManager(150L, safRow())
        val finished = CountDownLatch(1)
        manager.sidecarChildLister = { resolver, parent, signal ->
            Thread.sleep(1_500) // blind: never consults the signal
            finished.countDown()
            realLister.list(resolver, parent, signal)
        }

        val start = System.nanoTime()
        val read = runBlocking { manager.readLyricCandidatesForSong(1L).read }!!
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        println("stalled-provider facade return: $elapsedMs ms at a 150 ms bound over a 1500 ms signal-blind stall")

        assertEquals(LyricCarrier.VORBIS_LYRICS, read.primaryCarrier)
        assertNull(read.alternate)
        assertTrue("returned after $elapsedMs ms, expected under 1000 ms", elapsedMs < 1_000)
        assertTrue("the stalled listing was left to drain, not abandoned", finished.await(5, TimeUnit.SECONDS))
    }

    /**
     * TA1 (what tested): single-flight per parent, and the late listing populates the slot. A
     * signal-blind lister stalls 600 ms at the 150 ms seam. Call 1 times out (embedded
     * primary). Call 2, for the same parent while call 1's listing is still draining, JOINS it
     * (the lister has been invoked ONCE, not twice) and also times out. After the drain, call
     * 3 lists ZERO more times and finds the `.lrc`: the late listing is the folder's truth and
     * the slot holds it.
     *
     * TA2 (user-observable): a slow-but-finishing storage provider is not permanently
     * "no sidecar": the first track or two of an album come without the `.lrc`, and the rest
     * have it, with the folder read once.
     *
     * TA3 (semantics): preserves campaign §4.8 as amended ("single-flight per parent ... later
     * calls for the same parent join it under their own deadline, and a LATE listing still
     * populates the parent slot ... only the per-track `Undetermined` result is never cached").
     */
    @Test
    fun a_second_call_joins_the_draining_listing_and_the_late_listing_populates_the_slot() {
        seedFolderMusic()
        val manager = boundedManager(150L, safRowIn(1L, "Song.flac"), safRowIn(2L, "Song.flac"))
        val invocations = AtomicInteger(0)
        val done = CountDownLatch(1)
        manager.sidecarChildLister = { resolver, parent, signal ->
            invocations.incrementAndGet()
            Thread.sleep(600)
            realLister.list(resolver, parent, signal).also { done.countDown() }
        }

        val first = runBlocking { manager.readLyricCandidatesForSong(1L).read }!!
        assertEquals("call 1 timed out", LyricCarrier.VORBIS_LYRICS, first.primaryCarrier)
        val second = runBlocking { manager.readLyricCandidatesForSong(2L).read }!!
        assertEquals("call 2 joined the same draining listing and timed out under its own bound", LyricCarrier.VORBIS_LYRICS, second.primaryCarrier)
        assertEquals("one provider listing, not two", 1, invocations.get())

        assertTrue(done.await(5, TimeUnit.SECONDS))
        awaitTrue("the late listing to settle into the slot") {
            runBlocking { manager.readLyricCandidatesForSong(1L).read }!!.primaryCarrier == LyricCarrier.SIDECAR_LRC
        }
        assertEquals("the late listing populated the slot: no further listing", 1, invocations.get())
    }

    /**
     * TA1 (what tested): a `null` listing clears the slot. A lister that answers `null` after
     * 300 ms at the 150 ms seam: call 1 times out; once the null settles the slot is empty, so
     * the next call invokes the lister AGAIN (a second invocation) and, with the provider now
     * answering, finds the `.lrc`.
     *
     * TA2 (user-observable): a folder that failed to list once is tried again, never remembered
     * as empty.
     *
     * TA3 (semantics): preserves campaign §4.8 (a `null` listing is never cached) under the
     * single-flight slot: the in-flight entry is cleared, not replaced by an empty list.
     */
    @Test
    fun a_null_listing_clears_the_slot() {
        seedFolderMusic()
        val manager = boundedManager(150L, safRowIn(1L, "Song.flac"))
        val invocations = AtomicInteger(0)
        manager.sidecarChildLister = { resolver, parent, signal ->
            if (invocations.incrementAndGet() == 1) {
                Thread.sleep(300)
                null
            } else {
                realLister.list(resolver, parent, signal)
            }
        }

        assertEquals(LyricCarrier.VORBIS_LYRICS, runBlocking { manager.readLyricCandidatesForSong(1L).read }!!.primaryCarrier)
        awaitTrue("the null listing to settle") {
            // Not yet re-listed while the first listing is in flight; once settled, the next call re-lists.
            invocations.get() >= 1 && runBlocking { manager.readLyricCandidatesForSong(1L).read }!!.primaryCarrier == LyricCarrier.SIDECAR_LRC
        }
        assertEquals("the failed folder was listed a second time", 2, invocations.get())
    }

    /**
     * TA1 (what tested): a different parent supersedes the slot and cancels the superseded
     * listing. A COOPERATIVE lister (blocks until its signal is cancelled) stalls on folder
     * `Music`; the call for a `Music` track times out; the next call is for a track of folder
     * `Other`: the `Music` listing's signal is cancelled (its thread released, observed by a
     * latch), `Other` is listed, and the superseded listing's late settle does NOT clobber the
     * slot (a repeat call for `Other` lists nothing more). A healthy listing's signal, by
     * contrast, is never cancelled.
     *
     * TA2 (user-observable): moving on to another album releases the previous album's hung
     * folder read, and the hung read can never overwrite the new album's listing.
     *
     * TA3 (semantics): preserves campaign §4.8 as amended ("a different parent replaces the
     * slot and the superseded deferred is left to drain (cancel its signal)"); one-entry slot.
     */
    @Test
    fun a_different_parent_supersedes_and_releases_the_previous_listing() {
        FakeDocsProvider.docs = mapOf(
            docId("Song.flac") to write("Song.flac", flacWithPlainLyric),
            "primary:Other/Three.flac" to write("Three.flac", flacWithPlainLyric),
            "primary:Other/Three.lrc" to write("Three.lrc", syncedSidecar),
        )
        val manager = boundedManager(
            150L,
            safRowIn(1L, "Song.flac"),
            safRowIn(3L, "Three.flac", folder = "Other"),
        )
        val musicSignal = arrayOfNulls<CancellationSignal>(1)
        val musicReleased = CountDownLatch(1)
        val otherSignal = arrayOfNulls<CancellationSignal>(1)
        val otherInvocations = AtomicInteger(0)
        manager.sidecarChildLister = { resolver, parent, signal ->
            if (parent.toString().contains("Music")) {
                musicSignal[0] = signal
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                while (!signal.isCanceled && System.nanoTime() < until) Thread.sleep(5)
                musicReleased.countDown()
                if (signal.isCanceled) throw OperationCanceledException() else emptyList()
            } else {
                otherInvocations.incrementAndGet()
                otherSignal[0] = signal
                realLister.list(resolver, parent, signal)
            }
        }

        assertEquals(LyricCarrier.VORBIS_LYRICS, runBlocking { manager.readLyricCandidatesForSong(1L).read }!!.primaryCarrier)
        assertFalse("not cancelled at the deadline", musicSignal[0]!!.isCanceled)

        val other = runBlocking { manager.readLyricCandidatesForSong(3L).read }!!
        assertEquals(LyricCarrier.SIDECAR_LRC, other.primaryCarrier)
        assertTrue("the superseded listing's thread was released", musicReleased.await(5, TimeUnit.SECONDS))
        assertTrue("the superseded signal was cancelled", musicSignal[0]!!.isCanceled)
        assertFalse("the healthy listing's signal stays live", otherSignal[0]!!.isCanceled)

        assertEquals(LyricCarrier.SIDECAR_LRC, runBlocking { manager.readLyricCandidatesForSong(3L).read }!!.primaryCarrier)
        assertEquals("the drained Music listing did not clobber the Other slot", 1, otherInvocations.get())
    }

    /**
     * TA1 (what tested): caller cancellation cancels the JOIN, never the shared listing. A call
     * (generous 20 s bound) joins a listing that waits on a latch; the calling job is
     * cancelled and is released at once; the listing's signal is NOT cancelled and its lister
     * is still the only one invoked; when the latch opens the listing completes and populates
     * the slot, so the next call for the same parent lists nothing and finds the `.lrc`.
     *
     * TA2 (user-observable): skipping a track mid-read abandons that track's wait, not the
     * folder read the next track of the same album is about to need.
     *
     * TA3 (semantics): preserves campaign §4.8 as amended ("Caller cancellation cancels the
     * join (never the shared deferred)").
     */
    @Test
    fun caller_cancellation_releases_the_caller_and_leaves_the_shared_listing_intact() {
        seedFolderMusic()
        val manager = boundedManager(20_000L, safRowIn(1L, "Song.flac"))
        val invocations = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val open = CountDownLatch(1)
        val seen = arrayOfNulls<CancellationSignal>(1)
        manager.sidecarChildLister = { resolver, parent, signal ->
            invocations.incrementAndGet()
            seen[0] = signal
            entered.countDown()
            open.await(20, TimeUnit.SECONDS)
            realLister.list(resolver, parent, signal)
        }

        runBlocking {
            val call = launch(Dispatchers.Default) { manager.readLyricCandidatesForSong(1L) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val start = System.nanoTime()
            call.cancelAndJoin()
            assertTrue("the cancelled caller was released promptly", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 2_000)
        }
        assertFalse("the shared listing was not cancelled", seen[0]!!.isCanceled)

        open.countDown()
        awaitTrue("the surviving listing to populate the slot") {
            runBlocking { manager.readLyricCandidatesForSong(1L).read }!!.primaryCarrier == LyricCarrier.SIDECAR_LRC
        }
        assertEquals("one listing served both", 1, invocations.get())
    }

    /**
     * TA1 (what tested): the two legs run CONCURRENTLY. The sidecar listing seam WAITS (up to 3 s)
     * for the embedded leg to open the audio file (observed at the fake provider's `openFile`)
     * before it answers: under a sequential facade (sidecar first, then embedded) that wait
     * could never be satisfied; here it is satisfied while the listing is still in flight.
     * The assembled read then carries BOTH sources (sidecar primary, embedded alternate) —
     * assembly awaited both. Source-grep: `readLyricCandidatesForSong` starts both legs with
     * `async` inside a `coroutineScope`.
     *
     * TA2 (user-observable): the verse never waits for the embedded read behind a slow folder,
     * nor swaps lines under the reader's eye after showing the wrong source first.
     *
     * TA3 (semantics): preserves campaign §4.8 as amended ("the two legs run concurrently ...
     * assembly waits for both, because the primary depends on the sidecar").
     */
    @Test
    fun the_two_legs_run_concurrently_and_assembly_awaits_both() {
        seedFolderMusic()
        read(safRow()) // warm-up
        val embeddedOpened = CountDownLatch(1)
        FakeDocsProvider.onOpen = { id -> if (id == docId("Song.flac")) embeddedOpened.countDown() }
        val manager = manager(safRow())
        var openedWhileListing = false
        manager.sidecarChildLister = { resolver, parent, signal ->
            openedWhileListing = embeddedOpened.await(3, TimeUnit.SECONDS)
            realLister.list(resolver, parent, signal)
        }
        val read = runBlocking { manager.readLyricCandidatesForSong(1L).read }!!
        assertTrue("the embedded leg opened the file while the listing was still in flight", openedWhileListing)
        assertEquals(LyricCarrier.SIDECAR_LRC, read.primaryCarrier)
        assertEquals(LyricCarrier.VORBIS_LYRICS, read.alternateCarrier)

        val source = java.io.File("src/main/java/com/voxmachinaaudio/player/data/LibrarySyncManager.kt").readText()
        val facade = source.substringAfter("suspend fun readLyricCandidatesForSong(").substringBefore("private suspend fun readEmbeddedLeg")
        assertTrue(facade.contains("coroutineScope {"))
        assertTrue(facade.contains("val sidecar = async {"))
        assertTrue(facade.contains("val embedded = async {"))
    }

    /**
     * TA1 (what tested): J-P2-E. A `songDao.findSongById` that throws is a `null` read, not an
     * exception out of the facade; a `CancellationException` from it still propagates.
     *
     * TA2 (user-observable): a database hiccup on the lyric lookup shows no lyrics for that
     * track and never crashes the screen.
     *
     * TA3 (semantics): preserves S-F1's discipline for the row read: fail closed, log, rethrow
     * only cancellation.
     */
    @Test
    fun a_throwing_row_read_is_a_null_read() {
        val throwing = object : NoopSongDao() {
            override suspend fun findSongById(id: Long): SongEntity? = throw IllegalStateException("db closed")
        }
        val store = LibraryUpgradeStateStore(
            PreferenceDataStoreFactory.create(produceFile = { File(dir, "upgrade_${System.nanoTime()}.preferences_pb") }),
        )
        val manager = LibrarySyncManager(ctx = RuntimeEnvironment.getApplication(), songDao = throwing, upgradeStateStore = store)
        val failedRow = runBlocking { manager.readLyricCandidatesForSong(1L) }
        assertNull(failedRow.read)
        assertFalse("a failed row read is not a fact (X2)", failedRow.settled)

        val cancelling = object : NoopSongDao() {
            override suspend fun findSongById(id: Long): SongEntity? = throw kotlinx.coroutines.CancellationException("cancelled")
        }
        val cancelManager = LibrarySyncManager(ctx = RuntimeEnvironment.getApplication(), songDao = cancelling, upgradeStateStore = store)
        val cancelled = runCatching { runBlocking { cancelManager.readLyricCandidatesForSong(1L) } }.exceptionOrNull()
        assertTrue("cancellation propagates", cancelled is kotlinx.coroutines.CancellationException)
    }

    /**
     * TA1 (what tested): X2. The answer's `settled` flag follows the SIDECAR leg: a found `.lrc` is settled; a
     * folder that listed with no `.lrc` is settled (embedded text, then nothing: both settled); a row that is not
     * in the library is a settled empty answer; but a sidecar leg that could not look is NOT settled while the
     * embedded text still comes back: a listing still unanswered at the bound, a failing listing and a legacy
     * `file://` row (no parent to list) each return the embedded read with `settled = false`, and the same track
     * is settled once the folder answers.
     *
     * TA2 (user-observable): when the Engine could not look in the folder it shows what the file carries and
     * asks again later; when it looked, the answer stands and is not asked again.
     *
     * TA3 (semantics): campaign section 4.8 as amended by the G3 fixup X2 ("Undetermined is never cached", a
     * timed-out sidecar is not a fact about the track); the `Undetermined != Absent` discipline of section 4.2;
     * Sc-F9 (a failed or unbound read is unsettled). Real time for the bound, as the stalled-listing row.
     */
    @Test
    fun the_answer_is_settled_only_when_the_sidecar_leg_could_look() {
        seedFolderMusic()
        val found = answer(safRow())
        assertTrue(found.settled)
        assertEquals(LyricCarrier.SIDECAR_LRC, found.read!!.primaryCarrier)

        FakeDocsProvider.docs = mapOf(docId("Song.flac") to write("Song.flac", flacWithPlainLyric))
        val embeddedOnly = answer(safRow())
        assertTrue("the folder answered: no .lrc is a fact", embeddedOnly.settled)
        assertEquals(LyricCarrier.VORBIS_LYRICS, embeddedOnly.read!!.primaryCarrier)

        FakeDocsProvider.docs = mapOf(docId("Song.flac") to write("Song.flac", LyricContainerFixtures.flac(listOf("TITLE=T"))))
        assertEquals("nothing anywhere, looked everywhere", LyricReadAnswer(null, settled = true), answer(safRow()))
        assertEquals("a row that is not in the library", LyricReadAnswer(null, settled = true), answer(null))

        seedFolderMusic()
        val manager = boundedManager(150L, safRow())
        manager.sidecarChildLister = { resolver, parent, signal ->
            Thread.sleep(600) // blind: past the bound
            realLister.list(resolver, parent, signal)
        }
        val timedOut = runBlocking { manager.readLyricCandidatesForSong(1L) }
        assertFalse("a listing unanswered at the bound is not a fact", timedOut.settled)
        assertEquals("the embedded text stands in", LyricCarrier.VORBIS_LYRICS, timedOut.read!!.primaryCarrier)
        awaitTrue("the drained listing populated the slot") { runBlocking { manager.readLyricCandidatesForSong(1L) }.settled }

        FakeDocsProvider.listingFails = true
        val failing = answer(safRow())
        assertFalse("a failing listing is not a fact", failing.settled)
        assertEquals(LyricCarrier.VORBIS_LYRICS, failing.read!!.primaryCarrier)
        FakeDocsProvider.listingFails = false

        val flac = write("Song.flac", flacWithPlainLyric)
        val legacy = answer(safRow().copy(uri = flac.toURI().toString()))
        assertFalse("a legacy file:// row has no parent to list", legacy.settled)
        assertEquals(LyricCarrier.VORBIS_LYRICS, legacy.read!!.primaryCarrier)
    }

    /**
     * TA1 (what tested): P2-3, the settled lane with NO stand-in between the facade and the ViewModel's record: a
     * real `PlaybackViewModel` whose reader is this manager (bound through the ViewModel's test seam, as the wired
     * rows bind it), the production `NowPlayingVerseFeed` over the production `ViewModelVerseFlagStore`, and one
     * `ensureRead` per case: a listed folder with a sidecar writes `lyricRecord` as settled Present (sidecar
     * primary) and the feed reads Present; the same row over a folder holding a tagless FLAC writes it as settled
     * Absent (a null read) and the feed reads Absent; in both, the next `ensureRead` does not call the facade again.
     *
     * TA2 (user-observable): once the Engine has looked in a song's folder, what it found (words or none) is kept
     * for the song, and the next time the lyrics are asked for no file is opened again.
     *
     * TA3 (semantics): campaign section 4.8 (the one-entry record; a settled answer is a fact, B2) through the real
     * chain facade -> `PlaybackViewModel.readLyrics` -> feed -> `recordLyricAnswer` (P2-3, docketed at the G3 fixup:
     * the settled lane stub-free). The provider is this class's Robolectric stand-in (the device leg witnesses the
     * real one) and the Room row its fake DAO. Does NOT attest the screen (the wired class does).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun settled_lane_writes_the_view_models_record_through_the_real_facade() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            val row = safRow()
            val track = VerseTrackRef(row.uri, row.id)

            class Lane {
                val manager = manager(row)
                val facadeCalls = AtomicInteger()
                val vm = PlaybackViewModel().also { vm ->
                    vm.bindLyricReaderForTest { id -> facadeCalls.incrementAndGet(); manager.readLyricCandidatesForSong(id) }
                }
                val feed = NowPlayingVerseFeed(
                    displayedTrack = mutableStateOf<VerseTrackRef?>(track),
                    hasQueue = { true },
                    engineTrackKey = { track.trackKey },
                    isAwake = { true },
                    engineMs = { 0L },
                    durationMs = { 1_000L },
                    flags = ViewModelVerseFlagStore(
                        vm,
                        shown = { vm.isVerseShown.value },
                        altKey = { vm.lyricAltTrackKey.value },
                        recordOf = { vm.lyricRecord.value },
                    ),
                    seekDisplay = SeekDisplayState(),
                    readLyrics = vm::readLyrics,
                )

                fun read() = runBlocking { feed.ensureRead(track) }
            }

            seedFolderMusic()
            val present = Lane()
            present.read()
            assertEquals("the record is this track's", track.trackKey, present.vm.lyricRecord.value?.trackKey)
            assertEquals("settled Present: the sidecar leads", LyricCarrier.SIDECAR_LRC, present.vm.lyricRecord.value?.read?.primaryCarrier)
            assertEquals(VerseCarrierState.Present, present.feed.carrier)
            assertEquals(1, present.facadeCalls.get())
            present.read()
            assertEquals("a recorded fact is not read again", 1, present.facadeCalls.get())

            FakeDocsProvider.docs = mapOf(docId("Song.flac") to write("Song.flac", LyricContainerFixtures.flac(listOf("TITLE=T"))))
            val absent = Lane()
            absent.read()
            assertEquals("the record is this track's", track.trackKey, absent.vm.lyricRecord.value?.trackKey)
            assertNull("settled Absent: a null read, recorded", absent.vm.lyricRecord.value?.read)
            assertEquals(VerseCarrierState.Absent, absent.feed.carrier)
            assertEquals(1, absent.facadeCalls.get())
            absent.read()
            assertEquals("a recorded absence is not read again", 1, absent.facadeCalls.get())
        } finally {
            Dispatchers.resetMain()
        }
    }
}
