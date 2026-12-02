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
import android.content.Context
import android.content.ContextWrapper
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.LibraryRootEntity
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.preferences.LibrarySyncRuntimeStore
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter
import com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer
import com.voxmachinaaudio.player.data.scan.FirstCriticalPhase
import com.voxmachinaaudio.player.data.scan.ScanItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One harness that drives the REAL [LibrarySyncManager.sync] / [LibrarySyncManager.fullRescan] against a real
 * Room database, with the two legs faked at their seams and nothing else:
 *
 *  - the MediaStore leg through the manager's own `queryMediaStoreIdModified` / `queryMediaStoreSongs`
 *    seams (the harness of LibrarySyncManagerReleasedMeasureReadmitSyncTest);
 *  - the folder (SAF) leg through a plain [ContentProvider] registered under [FOLDER_AUTHORITY]
 *    (the pattern of LibrarySyncManagerReadLyricsTest), so the real `SafFilesystemScanner` walks it.
 *
 * Only the parsing step is replaced (a file here has no bytes): the Annalist's `buildEntity` returns
 * a row from the scan item alone. MediaStore seeds carry a duration, so they are direct rows.
 */
class SyncFakeDocsProvider : ContentProvider() {
    class Entry(val docId: String, val name: String, val mime: String)

    override fun onCreate() = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val parent = DocumentsContract.getDocumentId(uri)
        val cursor = MatrixCursor(
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            ),
        )
        tree[parent]?.forEach { cursor.addRow(arrayOf(it.docId, it.name, it.mime, 1_000L, 1_000L)) }
        return cursor
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        /** parent document id -> its children, in listing order. */
        val tree = ConcurrentHashMap<String, CopyOnWriteArrayList<Entry>>()
    }
}

/** Where one file lives: [MS_DIR] for the MediaStore leg, else a folder document id ("rootA", "rootA/d1"). */
data class Spot(val dir: String, val name: String)

const val FOLDER_AUTHORITY = "vm.sync.docs"
const val MS_DIR = "MS"
const val MS_PREFIX = "/storage/emulated/0/Music"

/** The canonical key the library holds this spot's file under, through whichever leg reaches it. */
fun keyOf(spot: Spot): Pair<String, String> =
    if (spot.dir == MS_DIR) MS_PREFIX to spot.name
    else CanonicalLocationSynthesizer.fromSaf(FOLDER_AUTHORITY, spot.dir) to spot.name

/** A pool of spots: `count` files named `<prefix>NNN.flac`, spread round-robin over [dirs]. */
fun spotPool(prefix: String, count: Int, dirs: List<String>): List<Spot> =
    (0 until count).map { Spot(dirs[it % dirs.size], "%s%03d.flac".format(prefix, it)) }

class SyncHarness {
    lateinit var db: AppDatabase
        private set
    private lateinit var tempDir: File
    private val msIdBySpot = LinkedHashMap<Spot, Long>()
    private var nextMsId = 1_000L
    private val msSpots = LinkedHashSet<Spot>()

    private lateinit var manager: LibrarySyncManager

    fun setUp() = runBlocking {
        // a class earlier in this fork may have left the singleton open
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
        db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir = createTempDirCompat("sync_harness")
        SyncFakeDocsProvider.tree.clear()
        Robolectric.setupContentProvider(SyncFakeDocsProvider::class.java, FOLDER_AUTHORITY)
        if (!FirstCriticalPhase.complete.isCompleted) FirstCriticalPhase.complete.complete(Unit)
    }

    fun tearDown() = runBlocking {
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir.deleteRecursively()
        SyncFakeDocsProvider.tree.clear()
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
    }

    @Suppress("DEPRECATION")
    private fun createTempDirCompat(prefix: String): File = createTempDir(prefix)

    // ---- the disk -------------------------------------------------------------------------------

    /** Grants the externalstorage `Music` tree, which puts the MediaStore leg's files in scope. */
    fun grantMediaStoreScope() = runBlocking {
        db.libraryRootDao().add(
            LibraryRootEntity(
                treeUri = "content://${CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY}/tree/primary%3AMusic",
                displayName = "Music",
                authority = CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY,
                grantedAt = 0L,
            ),
        )
    }

    /** Grants one folder root of the fake provider (its document id, e.g. "rootA"). */
    fun grantFolderRoot(rootDocId: String) = runBlocking {
        db.libraryRootDao().add(
            LibraryRootEntity(
                treeUri = DocumentsContract.buildTreeDocumentUri(FOLDER_AUTHORITY, rootDocId).toString(),
                displayName = rootDocId,
                authority = FOLDER_AUTHORITY,
                grantedAt = 0L,
            ),
        )
    }

    fun addFile(spot: Spot) {
        if (spot.dir == MS_DIR) {
            msSpots += spot
            msIdBySpot.getOrPut(spot) { nextMsId++ }
            return
        }
        // Make every directory on the way down exist in its parent's listing.
        var dir = spot.dir
        while (dir.contains('/')) {
            val parent = dir.substringBeforeLast('/')
            val list = SyncFakeDocsProvider.tree.getOrPut(parent) { CopyOnWriteArrayList() }
            if (list.none { it.docId == dir }) {
                list += SyncFakeDocsProvider.Entry(dir, dir.substringAfterLast('/'), DocumentsContract.Document.MIME_TYPE_DIR)
            }
            dir = parent
        }
        val files = SyncFakeDocsProvider.tree.getOrPut(spot.dir) { CopyOnWriteArrayList() }
        if (files.none { it.name == spot.name }) {
            files += SyncFakeDocsProvider.Entry("${spot.dir}/${spot.name}", spot.name, "audio/flac")
        }
    }

    fun addFiles(spots: Collection<Spot>) = spots.forEach(::addFile)

    // ---- the install ----------------------------------------------------------------------------

    /** Builds the sync manager over the real database. */
    fun install(): LibrarySyncManager {
        val ctx: Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getCacheDir(): File = tempDir
            override fun getExternalFilesDirs(type: String?): Array<File?> = emptyArray()
        }
        val upgrade = LibraryUpgradeStateStore(
            PreferenceDataStoreFactory.create(produceFile = { File(tempDir, "u_${System.nanoTime()}.preferences_pb") }),
        )
        val runtime = LibrarySyncRuntimeStore(
            PreferenceDataStoreFactory.create(produceFile = { File(tempDir, "r_${System.nanoTime()}.preferences_pb") }),
        ).also { runBlocking { it.setLastSeenMediaStoreVersionMap(mapOf("external" to "stable")) } }
        val annalist = object : MediaAnnalist() {
            override suspend fun buildEntity(scanItem: ScanItem, existingDateAdded: Long?): SongEntity {
                val uriString = scanItem.documentUri.toString()
                return SongEntity(
                    id = FilesystemScanPolicy.syntheticId(uriString),
                    title = scanItem.displayName, artist = "A", album = "Al", albumId = 0L, durationMs = 180_000L,
                    uri = uriString, albumArtUri = null, embeddedArtPath = null, artResolved = false,
                    canonicalLocation = CanonicalLocationSynthesizer.fromSaf(scanItem.treeAuthority, scanItem.parentDocId),
                    treeAuthority = scanItem.treeAuthority, parentDocId = scanItem.parentDocId,
                    dateAdded = existingDateAdded ?: 1L, dateModified = scanItem.lastModified,
                    bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac",
                    fileName = scanItem.displayName, sourceType = SongEntity.SOURCE_FILESYSTEM,
                )
            }
        }
        fun idModified(): Map<Long, Long> = msSpots.associate { msIdBySpot.getValue(it) to 1_000L }
        fun seeds(ids: Set<Long>): List<SongEntity> =
            msSpots.filter { msIdBySpot.getValue(it) in ids }.map { seed(msIdBySpot.getValue(it), it) }
        val version = LibrarySyncManager.VersionAcquisition(mapOf("external" to "stable"), false)
        manager = object : LibrarySyncManager(
            ctx = ctx, songDao = db.songDao(), mediaAnnalist = annalist, upgradeStateStore = upgrade,
            librarySyncRuntimeStore = runtime, sdkInt = 33,
            loudnessScanFailureDaoOverride = db.loudnessScanFailureDao(),
        ) {
            override fun queryMediaStoreIdModified(): Map<Long, Long> = idModified()
            override suspend fun queryMediaStoreSongs(ids: Set<Long>): List<SongEntity> = seeds(ids)
            override suspend fun acquireMediaStoreVersionMap(): VersionAcquisition = version
        }
        return manager
    }

    suspend fun sync() = manager.sync()

    // ---- what the library holds -----------------------------------------------------------------

    suspend fun heldKeys(): Set<Pair<String, String>> {
        val dao = db.songDao()
        return (dao.allMediaStoreCanonicalLocationAndFileNames().map { it.canonicalLocation to it.fileName } +
            dao.allFilesystemCanonicalLocationAndFileNames().map { it.canonicalLocation to it.fileName }).toSet()
    }

    suspend fun heldCount(): Int = db.songDao().countAll().toInt()

    private fun seed(id: Long, spot: Spot) = SongEntity(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 0L,
        durationMs = 180_000L,
        uri = "content://media/external/audio/media/$id", albumArtUri = null, embeddedArtPath = null,
        artResolved = false, canonicalLocation = keyOf(spot).first, fileName = spot.name, dateAdded = 0L,
        dateModified = 1_000L, bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac",
        sourceType = SongEntity.SOURCE_MEDIASTORE,
    )
}
