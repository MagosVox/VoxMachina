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

package com.voxmachinaaudio.player.share

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.voxmachinaaudio.player.ui.viewmodel.failureOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Process-wide recorder for [RecordingMediaProvider] (Robolectric instantiates the provider by reflection). */
internal object MediaRecorder {
    val inserts = mutableListOf<Pair<Uri, ContentValues>>()
    val updates = mutableListOf<Pair<Uri, ContentValues>>()
    val deletes = mutableListOf<Uri>()
    val files = mutableListOf<File>()
    var insertResult: Uri? = Uri.parse("content://media/external_primary/downloads/42")
    var openFails = false

    fun reset(insertResult: Uri? = Uri.parse("content://media/external_primary/downloads/42")) {
        inserts.clear()
        updates.clear()
        deletes.clear()
        files.clear()
        this.insertResult = insertResult
        openFails = false
    }
}

/** A stand-in for the system MediaStore provider (authority "media"): records every insert, update and delete. */
class RecordingMediaProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        MediaRecorder.inserts += uri to ContentValues(values ?: ContentValues())
        return MediaRecorder.insertResult
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        MediaRecorder.updates += uri to ContentValues(values ?: ContentValues())
        return 1
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        MediaRecorder.deletes += uri
        return 1
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val f = File.createTempFile("mediastore", ".bin").also { it.deleteOnExit() }
        MediaRecorder.files += f
        // A failing write: the descriptor is read-only, so the first write throws (a throwing openFile is swallowed to null by
        // ContentResolver.openOutputStream under Robolectric, which would not reach the writer's failure path).
        val mode = if (MediaRecorder.openFails) ParcelFileDescriptor.MODE_READ_ONLY else ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE
        return ParcelFileDescriptor.open(f, mode)
    }
}

/**
 * Rite of the Shared Witness, G1: the Sanctum golden, WRITER HALF (lock section 3 Proof "Sanctum golden: ... the writer's
 * MIME/collection/dir defaults, identical before and after the generalisation (Juris P1-4)"; section 2 "parameterise
 * MIME / collection / dir").
 *
 * The expected values are LITERALS transcribed from the base source (`SanctumShareWriter.kt` at HEAD: `MIME_PDF =
 * "application/pdf"`, `SHARE_DIR = "Download/"` (Kindred Seal Amendment C: it was `Download/VoxMachina/Sanctum/`), the `MediaStore.Downloads` collection, `IS_PENDING` 1 at
 * insert then 0 at update, the name `listeners-card-yyyyMMdd-HHmmss.pdf`, formerly `sanctum-card-...`), and the platform's own URI literals
 * (`content://media/external_primary/downloads`). They are NOT read back from the writer. The Sanctum tests are GREEN on
 * base and must stay green after the generalisation. A recording fake provider on authority "media" captures what reaches
 * the platform.
 *
 * [writePng] is the production PNG-to-Gallery write, `SanctumShareWriter.writePngToMediaStore` (`image/png`, `MediaStore.Images`,
 * `Pictures/VoxMachina/`). The PNG tests carry the literals the lock gives.
 *
 * HARNESS RISK, stated: the provider-by-authority route under Robolectric (`Robolectric.setupContentProvider`) and
 * `ContentResolver.openOutputStream` through it are unproven here (gradle was not run). If `openOutputStream` does not
 * reach `openFile`, tune the fake, not the assertions.
 *
 * NAMED MUTANTS: the generalisation changes the Sanctum MIME / dir / collection / pending handling or the file name (each
 * assertion below fails), drops the orphan delete (the delete test), or the PNG path reuses the Downloads collection or
 * the Sanctum dir (the PNG tests).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SanctumWriterDefaultsTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        MediaRecorder.reset()
        Robolectric.setupContentProvider(RecordingMediaProvider::class.java, "media")
    }

    private fun write(bytes: ByteArray) = runBlocking { SanctumShareWriter.writePdfToMediaStore(context, bytes) }

    /**
     * TA1 (what tested): writes a 4-byte payload through `writePdfToMediaStore`; asserts exactly one insert on
     *   `content://media/external_primary/downloads` carrying MIME `application/pdf`, relative path
     *   `Download/`, IS_PENDING 1 and a name matching `listeners-card-<8 digits>-<6 digits>.pdf`; exactly
     *   one update clearing IS_PENDING to 0; the bytes written equal the payload; the returned URI is the inserted one.
     * TA2 (user-observable): the Sanctum share card lands in Downloads as a PDF named listeners-card-<date>-<time>.pdf (Amendment C: no longer in VoxMachina/Sanctum/, no longer sanctum-card-...).
     * TA3 (semantics): lock section 2 ("parameterise MIME / collection / dir"), Juris P1-4 (writer defaults identical
     *   before and after). BITE: a generalisation that moves the default MIME, dir or collection, or forgets IS_PENDING,
     *   fails one assertion each.
     */
    @Test
    fun theSanctumPdfIsWrittenToPlainDownloadAsAListenersCard() {
        val uri = write(byteArrayOf(1, 2, 3, 4))

        assertEquals(1, MediaRecorder.inserts.size)
        val (insertUri, values) = MediaRecorder.inserts.single()
        assertEquals("content://media/external_primary/downloads", insertUri.toString())
        assertEquals("application/pdf", values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals("Download/", values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals(1, values.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        val name = values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
        assertTrue("name $name", Regex("""listeners-card-\d{8}-\d{6}\.pdf""").matches(name))
        assertEquals(1, MediaRecorder.updates.size)
        assertEquals(0, MediaRecorder.updates.single().second.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(listOf<Byte>(1, 2, 3, 4), MediaRecorder.files.single().readBytes().toList())
        assertEquals("content://media/external_primary/downloads/42", uri.toString())
        assertEquals("application/pdf", SanctumShareWriter.MIME_PDF)
    }

    /**
     * TA1: the provider answers a null insert; asserts the write fails with an IllegalStateException naming the null insert
     *   and nothing is written.
     * TA2: a Gallery that refuses the file is a failure the app reports, never a silent success.
     * TA3: lock G1.7 (`SanctumShareWriter.kt:183`, "a null MediaStore insert" is the failure path). BITE: a writer
     *   that swallows the null returns a bogus URI and fails the exception expectation.
     */
    @Test
    fun aNullInsertIsAnIllegalStateFailure() {
        MediaRecorder.reset(insertResult = null)

        val failure = runCatching { write(byteArrayOf(1)) }.exceptionOrNull()

        assertTrue("expected IllegalStateException, got $failure", failure is IllegalStateException)
        assertTrue(failure!!.message!!.contains("MediaStore.insert returned null"))
        assertTrue(MediaRecorder.files.isEmpty())
    }

    /**
     * TA1: the provider cannot open the row for writing; asserts the original exception surfaces and the inserted row is
     *   deleted (never left pending).
     * TA2: a failed write leaves no ghost entry in the Gallery.
     * TA3: base contract ("catch and delete-then-rethrow"). BITE: dropping the delete leaves the orphan.
     */
    @Test
    fun aFailedWriteDeletesTheOrphanRow() {
        MediaRecorder.openFails = true

        val failure = runCatching { write(byteArrayOf(1)) }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals(listOf("content://media/external_primary/downloads/42"), MediaRecorder.deletes.map { it.toString() })
    }

    /**
     * TA1: `buildShareIntent` over a URI; asserts action SEND, type `application/pdf`, the stream extra and the read-grant flag.
     * TA2: the Sanctum card still shares as a PDF attachment.
     * TA3: Juris P1-4 (Sanctum surface unchanged by the generalisation).
     */
    @Test
    fun theSanctumShareIntentIsUnchanged() {
        val uri = Uri.parse("content://media/external_primary/downloads/42")

        val intent = SanctumShareWriter.buildShareIntent(uri)

        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("application/pdf", intent.type)
        assertEquals(uri, intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    // ---------------- the new PNG write (adapter W1) ----------------

    /** The production PNG write to the Gallery; returns the saved URI or throws on failure. */
    private fun writePng(bytes: ByteArray): Uri = runBlocking { SanctumShareWriter.writePngToMediaStore(context, bytes) }

    /**
     * TA1: writes a payload through the PNG writer; asserts one insert on `content://media/external_primary/images/media`
     *   with MIME `image/png`, relative path `Pictures/VoxMachina/`, IS_PENDING 1 and a `.png` name that does not start with
     *   `sanctum-`; one update clearing IS_PENDING; the bytes written equal the payload.
     * TA2: the shared card lands in the Gallery under Pictures/VoxMachina/ as a PNG, ready to post.
     * TA3: lock G1.6 ("PNG to `Pictures/VoxMachina/` through `MediaStore.Images`, IS_PENDING"), section 2. BITE: a PNG path
     *   that reuses the Downloads collection, the Sanctum dir or the PDF MIME fails one assertion each.
     */
    @Test
    fun thePngWriterTargetsTheGalleryPictureFolder() {
        MediaRecorder.reset(insertResult = Uri.parse("content://media/external_primary/images/media/7"))

        val uri = writePng(byteArrayOf(9, 8, 7))

        val (insertUri, values) = MediaRecorder.inserts.single()
        assertEquals("content://media/external_primary/images/media", insertUri.toString())
        assertEquals("image/png", values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals("Pictures/VoxMachina/", values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals(1, values.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        val name = values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
        assertTrue("name $name", name.endsWith(".png") && !name.startsWith("sanctum-"))
        assertEquals(0, MediaRecorder.updates.single().second.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(listOf<Byte>(9, 8, 7), MediaRecorder.files.single().readBytes().toList())
        assertEquals("content://media/external_primary/images/media/7", uri.toString())
    }

    /**
     * TA1: a null insert and a failed write through the PNG writer; asserts each is a failure (a throw) and the failed write
     *   deletes its pending row.
     * TA2: when the Gallery refuses the card the app can say so (the failure toast), and no half-file remains.
     * TA3: lock G1.7 ("a null MediaStore insert, `SanctumShareWriter.kt:183`"). BITE: a PNG writer that returns a URI
     *   on a null insert fails the first; one that skips the orphan delete fails the second.
     */
    @Test
    fun thePngWriterFailsLoudlyAndLeavesNoOrphan() {
        MediaRecorder.reset(insertResult = null)
        assertNotNull("null insert must fail", failureOf { writePng(byteArrayOf(1)) })

        MediaRecorder.reset(insertResult = Uri.parse("content://media/external_primary/images/media/8"))
        MediaRecorder.openFails = true
        assertNotNull("failed open must fail", failureOf { writePng(byteArrayOf(1)) })
        assertEquals(listOf("content://media/external_primary/images/media/8"), MediaRecorder.deletes.map { it.toString() })
        assertFalse(MediaRecorder.deletes.isEmpty())
    }
}
