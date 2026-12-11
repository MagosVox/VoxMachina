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
import android.graphics.Bitmap
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.audio.flac.FlacMetadataBlockWalker
import com.voxmachinaaudio.player.data.db.ArtUpdate
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * [LibrarySyncManager.resolveArtForRow] typed-complement branch tests — Rite of the
 * Trued Obverse, Gate 1 (TO-1..TO-4, GV-19).
 *
 * Uses a real Robolectric [Context] ([RuntimeEnvironment.getApplication]) so
 * `mediaAnnalist.extractPictureLocators` reaches the real `FlacExtractor` ->
 * `FlacMetadataBlockWalker` decode boundary against on-disk FLAC fixtures (confirmed
 * feasible per [MediaAnnalistExtractTagsOnlyTest]'s sibling real-invocation class:
 * Robolectric's default `ContentResolver` shadow resolves `file://` URIs with no
 * `ShadowContentResolver` registration) AND a real Skia [Bitmap] decode/compress
 * pipeline (mirrors [LibrarySyncManagerWriteArtAtomicTest]) so the typed-front bake
 * path can be exercised end-to-end with real JPEG bytes.
 *
 * Covers the five typed-complement arms declared in the campaign doc §6.4 that this
 * harness CAN reach:
 *  - typed-front bake success persists offsets (`writeApicLocator = true`)
 *  - bake-fail + backPresent -> GV-19′ nullify, no MMR
 *  - back-only (SOURCE_MEDIASTORE) -> GV-19 nullify, no MMR
 *  - back-only (SOURCE_FILESYSTEM) -> GV-19 nullify, no MMR — Archmagos ruling
 *    (post-Gate-1-build correction): the typed complement runs UNCONDITIONALLY in
 *    the no-APIC branch, not gated to SOURCE_MEDIASTORE. A back-only FS row can
 *    ALSO carry `apicOffset=null` at ingest post-decoder-change (the decoders now
 *    refuse a type-4 as front); gating the typed walk to MediaStore-only would let
 *    such a row fall straight to type-blind MMR and bake the back as the front —
 *    exactly the GV-17 reintroduction the ratified lock forbids.
 *  - unsupported/typeless extension -> locators null -> MMR fallback
 *
 * **Deviation from the campaign brief's `extractPictureLocators throws -> MMR fallback`
 * arm:** every per-format extractor in this codebase carries an explicit
 * Honor-or-fallthrough (I3a) "never throws" contract — [FlacExtractor], [Mp3Extractor],
 * etc. all catch their own internal failures and degrade to a null-armed
 * [TrackMetadata] rather than propagating. `extractPictureLocators`'s own
 * `try { } catch (CancellationException) { throw } catch (Exception) { null }`
 * (TO-3) is therefore a defensive belt-and-braces guard against a contract violation
 * that does not occur anywhere in the current extractor set — this harness cannot
 * force a genuine throw without reaching into extractor internals with a mock, which
 * would test the mock rather than the production catch ladder. Reported to the
 * Archmagos rather than faking coverage, per the campaign brief's own instruction.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ResolveArtTypedComplementTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun makeContext(): Context = RuntimeEnvironment.getApplication()

    private fun makeUpgradeStateStore(): LibraryUpgradeStateStore {
        val f = tempFolder.newFile("resolve_art_typed_${System.nanoTime()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(produceFile = { f })
        return LibraryUpgradeStateStore(ds)
    }

    /** Tracking [NoopSongDao] subclass — records [batchUpdateArt] writes for assertion. */
    private class TrackingDao(private val row: UnresolvedArtWithApic) : NoopSongDao() {
        val artUpdates = mutableListOf<ArtUpdate>()
        override suspend fun unresolvedArtPage(afterId: Long, limit: Int): List<com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic> =
            (listOf(row)).filter { it.songId > afterId }.sortedBy { it.songId }.take(limit)
        override suspend fun unresolvedArtCount(): Int = (listOf(row)).size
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
        override fun batchUpdateArt(updates: List<ArtUpdate>) {
            artUpdates += updates
        }
    }

    /**
     * Builds a `file://` URI STRING with forward slashes, matching the convention
     * [ResolveArtArbitraryApicSourceTest] uses (`"file://$filePath"`) rather than
     * [Uri.fromFile]`.toString()`. On this Windows host, `Uri.fromFile(file).toString()`
     * followed by [Uri.parse] (the exact round-trip [LibrarySyncManager.resolveArtForRow]
     * performs on every row via `Uri.parse(row.uri)`) yields a URI whose
     * `ContentResolver.openFileDescriptor` silently fails to resolve the Windows
     * backslash-drive-letter path under Robolectric's shadow — a test-fixture artifact
     * of this OS, not a production defect (`content://` URIs, the real MediaStore
     * shape, carry no such ambiguity). Forward-slash construction round-trips cleanly.
     */
    private fun fileUriString(file: File): String = "file://" + file.absolutePath.replace('\\', '/')

    private fun mediaStoreRow(file: File, fileName: String, songId: Long = 1L): UnresolvedArtWithApic =
        UnresolvedArtWithApic(
            songId = songId,
            uri = fileUriString(file),
            sourceType = SongEntity.SOURCE_MEDIASTORE,
            apicOffset = null,
            apicSize = null,
            canonicalLocation = "",
            fileName = fileName,
            treeAuthority = null,
            parentDocId = null,
            albumArtUri = null,
        )

    /**
     * SOURCE_FILESYSTEM sibling of [mediaStoreRow] — Archmagos ruling (post-Gate-1-build
     * correction): the typed complement runs UNCONDITIONALLY, not gated to
     * SOURCE_MEDIASTORE, because a back-only FS row can ALSO carry `apicOffset=null`
     * post-decoder-change (the decoders now refuse a type-4 as front). `treeAuthority`/
     * `parentDocId` are null (a plain legacy FS row, not SAF-origin) so
     * [LibrarySyncManager.findSidecarForRow] is structurally unreachable — the sidecar
     * arm resolves to null, a harmless no-op for this cohort.
     */
    private fun filesystemRow(file: File, fileName: String, songId: Long = 1L): UnresolvedArtWithApic =
        UnresolvedArtWithApic(
            songId = songId,
            uri = fileUriString(file),
            sourceType = SongEntity.SOURCE_FILESYSTEM,
            apicOffset = null,
            apicSize = null,
            canonicalLocation = file.parent ?: "",
            fileName = fileName,
            treeAuthority = null,
            parentDocId = null,
            albumArtUri = null,
        )

    // -------------------------------------------------------------------------
    // Real FLAC + real JPEG fixture builders
    // -------------------------------------------------------------------------

    private fun realJpegBytes(color: Int, size: Int = 16): ByteArray {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
        return out.toByteArray()
    }

    private fun encodeStreamInfo(): ByteArray {
        val b = ByteArray(34)
        val sr = 44100L; val ch = 1L; val bm1 = 15L; val ts = 44100L
        b[10] = ((sr shr 12) and 0xFF).toByte()
        b[11] = ((sr shr 4) and 0xFF).toByte()
        b[12] = (((sr and 0x0F) shl 4) or (ch shl 1) or (bm1 shr 4)).toByte()
        b[13] = (((bm1 and 0x0F) shl 4) or (ts shr 32)).toByte()
        b[14] = ((ts shr 24) and 0xFF).toByte()
        b[15] = ((ts shr 16) and 0xFF).toByte()
        b[16] = ((ts shr 8) and 0xFF).toByte()
        b[17] = (ts and 0xFF).toByte()
        return b
    }

    private fun be4(n: Int): ByteArray = byteArrayOf(
        ((n shr 24) and 0xFF).toByte(),
        ((n shr 16) and 0xFF).toByte(),
        ((n shr 8) and 0xFF).toByte(),
        (n and 0xFF).toByte(),
    )

    private fun blockHeader(type: Int, bodyLen: Int, isLast: Boolean): ByteArray {
        val hdr = ((if (isLast) 0x80 else 0x00) or (type and 0x7F)).toByte()
        return byteArrayOf(hdr, ((bodyLen shr 16) and 0xFF).toByte(), ((bodyLen shr 8) and 0xFF).toByte(), (bodyLen and 0xFF).toByte())
    }

    private fun buildPictureBody(imageBytes: ByteArray, pictureType: Int, mime: String = "image/jpeg"): ByteArray {
        val mimeB = mime.toByteArray(Charsets.US_ASCII)
        val out = ByteArrayOutputStream()
        out.write(be4(pictureType))
        out.write(be4(mimeB.size)); out.write(mimeB)
        out.write(be4(0))
        out.write(ByteArray(16))
        out.write(be4(imageBytes.size)); out.write(imageBytes)
        return out.toByteArray()
    }

    /** Builds a real on-disk FLAC file: STREAMINFO + zero-or-more PICTURE blocks. */
    private fun buildFlacFile(name: String, vararg pictures: ByteArray): File {
        val f = tempFolder.newFile(name)
        f.writeBytes(buildFlacBytes(*pictures))
        return f
    }

    private fun buildFlacBytes(vararg pictures: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.US_ASCII))
        val si = encodeStreamInfo()
        out.write(blockHeader(0, si.size, isLast = pictures.isEmpty()))
        out.write(si)
        pictures.forEachIndexed { idx, body ->
            out.write(blockHeader(6, body.size, isLast = idx == pictures.lastIndex))
            out.write(body)
        }
        return out.toByteArray()
    }

    /**
     * Builds a real on-disk FLAC file for [pictures] (last one is the LAST block per
     * FLAC framing), then truncates the on-disk bytes by [truncateTailBytes] so the
     * declared image data for the LAST picture block is only PARTIALLY present on disk.
     *
     * Forces a genuine bake failure without relying on content validation:
     * [FlacMetadataBlockWalker] computes `pictureFileOffset`/`pictureBodySize` from
     * the block's declared header fields (before skipping the image bytes via
     * `skipExact`, which does not fail on a short skip when the block is last — the
     * walk loop simply exits on `isLast`), so the typed walk still reports a
     * structurally valid locator. [LibrarySyncManager]'s separate
     * `readApicBytesViaPfd` read then legitimately short-reads at that offset (fewer
     * bytes physically exist than the declared `size`), returning null — a real bake
     * failure, not a content-validation stand-in (Robolectric's `BitmapFactory`
     * shadow does not reject malformed-but-present JPEG bytes — confirmed by direct
     * probe — so corrupting content alone cannot force this path in this harness).
     */
    private fun buildTruncatedFlacFile(name: String, vararg pictures: ByteArray, truncateTailBytes: Int): File {
        val fullBytes = buildFlacBytes(*pictures)
        val truncated = fullBytes.copyOfRange(0, fullBytes.size - truncateTailBytes)
        val f = tempFolder.newFile(name)
        f.writeBytes(truncated)
        return f
    }

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    @Test
    fun `typed-front bake success persists offsets on the ArtUpdate`() = runTest {
        val frontJpeg = realJpegBytes(android.graphics.Color.RED)
        val file = buildFlacFile("typed_front.flac", buildPictureBody(frontJpeg, pictureType = 3))
        val row = mediaStoreRow(file, file.name)
        val dao = TrackingDao(row)

        val manager = LibrarySyncManager(
            ctx = makeContext(),
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )
        // resolveArt derives its art-cache directory from context.cacheDir — under
        // Robolectric's Application context this is a real, writable temp directory,
        // sufficient for writeArtAtomic to succeed without an explicit override here.
        manager.resolveArt()

        assertEquals(1, dao.artUpdates.size)
        val update = dao.artUpdates.first()
        assertTrue("a positive typed-front find + successful bake must set writeApicLocator", update.writeApicLocator)
        assertNotNull("apicOffset must be persisted", update.apicOffset)
        assertNotNull("apicSize must be persisted", update.apicSize)
        assertNotNull("artPath must be the baked JPEG path", update.artPath)
        assertFalse(update.nullifyAlbumArt)
    }

    @Test
    fun `bake-fail with backPresent nullifies and does not fall to MMR`() = runTest {
        // Back (type 4) first — fully present. Front (type 3) LAST — its declared
        // 64-byte image data is truncated to 20 physically-present bytes, forcing a
        // genuine short-read bake failure (see buildTruncatedFlacFile KDoc).
        val realBack = realJpegBytes(android.graphics.Color.BLUE)
        val declaredFront = ByteArray(64) { 0x11 }
        val file = buildTruncatedFlacFile(
            "bake_fail.flac",
            buildPictureBody(realBack, pictureType = 4),
            buildPictureBody(declaredFront, pictureType = 3),
            truncateTailBytes = 44,
        )
        val row = mediaStoreRow(file, file.name)
        val dao = TrackingDao(row)

        val manager = LibrarySyncManager(
            ctx = makeContext(),
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )
        manager.resolveArt()

        assertEquals(1, dao.artUpdates.size)
        val update = dao.artUpdates.first()
        assertTrue(
            "GV-19′: back present + bake failure must nullify the type-blind OS pick",
            update.nullifyAlbumArt,
        )
        assertFalse("a failed bake must never set writeApicLocator", update.writeApicLocator)
        // MS-origin row (treeAuthority/parentDocId null) — sidecar is structurally
        // unreachable, so artPath is null; the key assertion is nullifyAlbumArt=true
        // WITHOUT the row falling through to MMR (which would have found no embedded
        // art anyway on this synthetic fixture — the true assertion is behavioral:
        // no writeApicLocator, no crash, and nullify fired).
        assertNull(update.artPath)
    }

    @Test
    fun `back-only nullifies and does not fall to MMR`() = runTest {
        val realBack = realJpegBytes(android.graphics.Color.GREEN)
        val file = buildFlacFile("back_only.flac", buildPictureBody(realBack, pictureType = 4))
        val row = mediaStoreRow(file, file.name)
        val dao = TrackingDao(row)

        val manager = LibrarySyncManager(
            ctx = makeContext(),
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )
        manager.resolveArt()

        assertEquals(1, dao.artUpdates.size)
        val update = dao.artUpdates.first()
        assertTrue("GV-19: back-only must nullify the type-blind OS pick", update.nullifyAlbumArt)
        assertFalse(update.writeApicLocator)
        assertNull("MS-origin row: sidecar is structurally unreachable", update.artPath)
    }

    /**
     * Archmagos ruling (post-Gate-1-build correction, GV-17 leak on the FS cohort):
     * a SOURCE_FILESYSTEM back-only row must ALSO reach the typed complement — NOT
     * fall straight to MMR (type-blind, would bake the back as the front). The typed
     * walk fires unconditionally in the no-APIC branch regardless of sourceType.
     *
     * `nullifyAlbumArt=true` is the load-bearing assertion: it is ONLY reachable from
     * the typed complement's GV-19 nullify arm (`resolveArtViaMmrPath`'s FS branch
     * never sets it — FS rows carry no albumArtUri to nullify). Its presence here
     * proves the typed walk fired and MMR was never consulted for this row, even
     * though the flag is a harmless no-op for an FS row's (non-existent) albumArtUri.
     */
    @Test
    fun `SOURCE_FILESYSTEM back-only row reaches the typed complement too — nullifies, no MMR`() = runTest {
        val realBack = realJpegBytes(android.graphics.Color.MAGENTA)
        val file = buildFlacFile("fs_back_only.flac", buildPictureBody(realBack, pictureType = 4))
        val row = filesystemRow(file, file.name)
        val dao = TrackingDao(row)

        val manager = LibrarySyncManager(
            ctx = makeContext(),
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )
        manager.resolveArt()

        assertEquals(1, dao.artUpdates.size)
        val update = dao.artUpdates.first()
        assertTrue(
            "GV-19 unconditional: an FS back-only row must ALSO nullify via the typed " +
                "complement, not fall through to type-blind MMR (GV-17 reintroduction)",
            update.nullifyAlbumArt,
        )
        assertFalse(update.writeApicLocator)
        assertNull(
            "non-SAF FS row (treeAuthority/parentDocId null): sidecar is structurally unreachable",
            update.artPath,
        )
    }

    @Test
    fun `unsupported extension yields null locators and falls through to MMR without crash`() = runTest {
        val file = tempFolder.newFile("track.xyz")
        file.writeBytes(ByteArray(16))
        val row = mediaStoreRow(file, file.name)
        val dao = TrackingDao(row)

        val manager = LibrarySyncManager(
            ctx = makeContext(),
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )
        manager.resolveArt()

        assertEquals(1, dao.artUpdates.size)
        val update = dao.artUpdates.first()
        assertFalse(
            "unsupported extension: extractPictureLocators returns null immediately (no typed decoder) — must fall to MMR, not crash",
            update.writeApicLocator,
        )
    }

    // -------------------------------------------------------------------------
    // Rite of the Trued Obverse — Gate 2. Back-slot bake tests (revives Rite of
    // the Graven Verso, Gate A).
    // -------------------------------------------------------------------------

    @Test
    fun `gate 2 — typed complement bakes BOTH front and back from the same visit`() = runTest {
        val frontJpeg = realJpegBytes(android.graphics.Color.RED)
        val backJpeg = realJpegBytes(android.graphics.Color.GREEN)
        val file = buildFlacFile(
            "gate2_both.flac",
            buildPictureBody(frontJpeg, pictureType = 3),
            buildPictureBody(backJpeg, pictureType = 4),
        )
        val row = mediaStoreRow(file, file.name)
        val dao = TrackingDao(row)

        val manager = LibrarySyncManager(
            ctx = makeContext(),
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )
        manager.resolveArt()

        assertEquals(1, dao.artUpdates.size)
        val update = dao.artUpdates.first()
        assertTrue("front typed find + bake -> writeApicLocator", update.writeApicLocator)
        assertNotNull("front artPath must be baked", update.artPath)
        assertTrue(
            "back typed find + bake -> writeApicLocatorBack (TO-4 back-twin)",
            update.writeApicLocatorBack,
        )
        assertNotNull("back offset must be persisted", update.apicOffsetBack)
        assertNotNull("back size must be persisted", update.apicSizeBack)
        assertNotNull("back artPath must be baked in the SAME visit as front", update.artPathBack)
        assertFalse(update.nullifyAlbumArt)
    }

    @Test
    fun `gate 2 — back-only row bakes artPathBack even though front nullifies`() = runTest {
        val backJpeg = realJpegBytes(android.graphics.Color.BLUE)
        val file = buildFlacFile("gate2_back_only.flac", buildPictureBody(backJpeg, pictureType = 4))
        val row = mediaStoreRow(file, file.name)
        val dao = TrackingDao(row)

        val manager = LibrarySyncManager(
            ctx = makeContext(),
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )
        manager.resolveArt()

        assertEquals(1, dao.artUpdates.size)
        val update = dao.artUpdates.first()
        assertTrue("GV-19: back-only nullifies the front OS pick", update.nullifyAlbumArt)
        assertFalse("no typed front was found — writeApicLocator stays false", update.writeApicLocator)
        assertTrue("back typed find + bake -> writeApicLocatorBack", update.writeApicLocatorBack)
        assertNotNull(
            "GV-19 nullifies the FRONT display, but the back slot bakes independently — " +
                "the verso reveal must still work for a back-only file",
            update.artPathBack,
        )
    }

    @Test
    fun `gate 2 — RAF branch (persisted front locator) also bakes back when back offsets persisted`() = runTest {
        val frontJpeg = realJpegBytes(android.graphics.Color.RED)
        val backJpeg = realJpegBytes(android.graphics.Color.GREEN)
        val pictures = arrayOf(
            buildPictureBody(frontJpeg, pictureType = 3),
            buildPictureBody(backJpeg, pictureType = 4),
        )
        val file = buildFlacFile("gate2_raf_both.flac", *pictures)
        val fileBytes = file.readBytes()

        // Derive the REAL persisted offsets via the same walker the extractor uses —
        // mirrors what a prior MediaAnnalist ingest pass would have written to the row.
        val walkResult = FlacMetadataBlockWalker.walk(fileBytes.inputStream())!!

        val row = UnresolvedArtWithApic(
            songId = 1L,
            uri = fileUriString(file),
            sourceType = SongEntity.SOURCE_FILESYSTEM,
            apicOffset = walkResult.pictureFileOffset,
            apicSize = walkResult.pictureBodySize,
            canonicalLocation = file.parent ?: "",
            fileName = file.name,
            treeAuthority = null,
            parentDocId = null,
            albumArtUri = null,
            apicOffsetBack = walkResult.pictureFileOffsetBack,
            apicSizeBack = walkResult.pictureBodySizeBack,
        )
        val dao = TrackingDao(row)

        val manager = LibrarySyncManager(
            ctx = makeContext(),
            songDao = dao,
            upgradeStateStore = makeUpgradeStateStore(),
        )
        manager.resolveArt()

        assertEquals(1, dao.artUpdates.size)
        val update = dao.artUpdates.first()
        assertNotNull("RAF-branch front bake must still succeed", update.artPath)
        assertNotNull(
            "RAF branch: a row with a persisted back locator must ALSO bake the back " +
                "slot in the same visit as the front",
            update.artPathBack,
        )
        // No re-persist needed — the offsets were already correct in the row.
        assertFalse(update.writeApicLocatorBack)
    }
}
