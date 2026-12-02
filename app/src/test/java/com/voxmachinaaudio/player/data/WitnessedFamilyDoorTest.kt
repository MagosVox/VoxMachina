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

import com.voxmachinaaudio.player.data.db.SongEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Rite of the Witnessed Family — G1, invariant I1 (and G3's door, §3.1 for `thd`, `mlp`): a file
 * with one of `ac3`, `eac3`, `ec3`, `dts`, `dtshd`, `thd`, `mlp` inside a granted folder becomes one
 * row whose stored MIME is its table entry, on every scan path, whatever the provider says.
 *
 * The three scan paths: the folder walk ([MediaAnnalist.buildEntity], admission at
 * [SafFilesystemScanner.acceptAudioDocument]); the MediaStore seed
 * ([MediaAnnalist.buildFromMediaStoreSeed]); the MediaStore cursor ([witnessedMimeType]). Each is
 * driven with a placeholder MIME (`application/octet-stream`, what Android reports for all
 * but `.ac3`), an odd provider MIME (`audio/mpeg`, `audio/x-dts`) and none.
 *
 * `buildEntity` needs an Android Context and a provider descriptor, which the JVM classpath does
 * not provide, so its MIME choice is pinned as the house pins the `.dsf` rule beside it
 * ([MediaAnnalistSafDsfMimeCanonTest]): a mirror of the production expression, evaluated per
 * case, plus a source pin that the production line is that expression.
 */
class WitnessedFamilyDoorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val table = mapOf(
        "ac3" to "audio/ac3",
        "eac3" to "audio/eac3",
        "ec3" to "audio/eac3",
        "dts" to "audio/vnd.dts",
        "dtshd" to "audio/vnd.dts",
        "dtsma" to "audio/vnd.dts",
        "dtshr" to "audio/vnd.dts",
        "thd" to "audio/true-hd",
        "mlp" to "audio/x-mlp",
    )

    /** The provider MIMEs each path is driven with: placeholder, two odd ones, none. */
    private val providerMimes: List<String?> = listOf("application/octet-stream", "audio/mpeg", "audio/x-dts", null)

    // ── The table ────────────────────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): asserts [FilesystemScanPolicy.NICHE_EXTENSIONS] maps each of the nine
     *   raw-stream extensions to its table MIME, holds no `mka` key, and that
     *   [FilesystemScanPolicy.RAW_STREAM_EXTENSIONS] is exactly the nine (G1, G3, and the closing cure's `dtsma`, `dtshr`)
     *   plus `mpc` (Rite of the Lesser Voices).
     * TA2 (user-observable): after a scan, every raw AC-3, E-AC-3, DTS, TrueHD and MLP file in a
     *   granted folder appears in the Library.
     * TA3 (semantics): campaign §3.1 table; G1 and G3 lines of §4.
     */
    @Test
    fun `the nine raw-stream extensions map to their table MIMEs`() {
        for ((ext, mime) in table) {
            assertEquals(ext, mime, FilesystemScanPolicy.NICHE_EXTENSIONS[ext])
        }
        assertNull(FilesystemScanPolicy.NICHE_EXTENSIONS["mka"])
        // The nine, and Musepack's `mpc` (Rite of the Lesser Voices, §2 ADAPTED 1; proven in LesserVoicesDoorTest).
        assertEquals(table.keys + "mpc", FilesystemScanPolicy.RAW_STREAM_EXTENSIONS)
    }

    // ── Admission at the walker ──────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): calls [SafFilesystemScanner.acceptAudioDocument] for `x.<ext>` (lower
     *   and upper case) of each raw-stream extension with every provider MIME; asserts true.
     * TA2 (user-observable): a `.dts`, `.dtshd`, `.eac3`, `.ec3`, `.thd` or `.mlp` file Android
     *   types `application/octet-stream` is no longer refused by the folder scan.
     * TA3 (semantics): I1, admission half (campaign §1 "The files", last row).
     */
    @Test
    fun `the walker admits each raw-stream file whatever the provider MIME`() {
        for (ext in table.keys) {
            for (mime in providerMimes) {
                assertTrue("$ext / $mime", SafFilesystemScanner.acceptAudioDocument("x.$ext", mime))
                assertTrue("${ext.uppercase()} / $mime", SafFilesystemScanner.acceptAudioDocument("x.${ext.uppercase()}", mime))
            }
        }
    }

    // ── The folder walk's MIME ───────────────────────────────────────────────────────────────

    /** Mirror of the production expression in [MediaAnnalist.buildEntity] (pinned below). */
    private fun walkMime(ext: String, providerMime: String?): String =
        (if (ext in FilesystemScanPolicy.RAW_STREAM_EXTENSIONS) FilesystemScanPolicy.NICHE_EXTENSIONS[ext] else null)
            ?: providerMime
                ?.takeUnless { it.isBlank() || it == "application/octet-stream" || it == "*/*" }
            ?: FilesystemScanPolicy.NICHE_EXTENSIONS[ext]
            ?: "audio/*"

    /**
     * TA1 (what tested): evaluates the walk's MIME expression for each raw-stream extension with
     *   every provider MIME; asserts the table MIME. For `ape`, `wv`, `opus`, `flac` it asserts the
     *   provider's non-placeholder MIME still wins and the placeholder still falls to the table.
     * TA2 (user-observable): a raw DTS or AC-3 file found by the folder scan files under its own
     *   codec whatever MIME the storage provider reports; every other format is filed as before.
     * TA3 (semantics): I1 on the folder walk; "Leave the `.dsf` rule and every other NICHE key's
     *   precedence exactly as they are" (G1 brief, deliverable 2).
     */
    @Test
    fun `on the folder walk the table MIME wins for the nine and for no other key`() {
        for ((ext, mime) in table) {
            for (provider in providerMimes) {
                assertEquals("$ext / $provider", mime, walkMime(ext, provider))
            }
        }
        assertEquals("audio/ape", walkMime("ape", "audio/ape"))
        assertEquals("audio/x-ape", walkMime("ape", "application/octet-stream"))
        assertEquals("audio/x-ape", walkMime("ape", null))
        assertEquals("audio/wavpack", walkMime("wv", "audio/wavpack"))
        assertEquals("audio/ogg", walkMime("opus", "audio/ogg"))
        assertEquals("audio/flac", walkMime("flac", "audio/flac"))
        assertEquals("audio/*", walkMime("flac", null))
    }

    /**
     * TA1 (what tested): reads `MediaAnnalist.kt` and asserts the walk's MIME is the mirrored
     *   expression (the raw-stream arm first, then the existing placeholder filter and NICHE
     *   fallback), and that the `.dsf` rule after it is unchanged.
     * TA2 (user-observable): as the test above; this pins that the mirror is the code that runs.
     * TA3 (semantics): I1 on the folder walk; one named set (`RAW_STREAM_EXTENSIONS`) is the only
     *   new precedence.
     */
    @Test
    fun `the production walk expression is the mirrored one`() {
        val source = readMain("data/MediaAnnalist.kt")
        val expected = """
            val mimeTypeRaw = (if (ext in FilesystemScanPolicy.RAW_STREAM_EXTENSIONS) FilesystemScanPolicy.NICHE_EXTENSIONS[ext] else null)
                ?: scanItem.mimeType
                    ?.takeUnless { it.isBlank() || it == "application/octet-stream" || it == "*/*" }
                ?: FilesystemScanPolicy.NICHE_EXTENSIONS[ext]
                ?: "audio/*"
        """.trimIndent().lines().map { it.trim() }
        val lines = source.lines().map { it.trim() }
        val start = lines.indexOf(expected.first())
        assertTrue("walk expression not found", start >= 0)
        assertEquals(expected, lines.subList(start, start + expected.size))
        assertEquals(1, lines.count { it == expected.first() })
        assertTrue(source.contains("val mimeType = if (ext == \"dsf\" &&"))
        assertTrue(source.contains("FilesystemScanPolicy.NICHE_EXTENSIONS[\"dsf\"] ?: mimeTypeRaw"))
    }

    // ── The MediaStore cursor ────────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): calls [witnessedMimeType] for `Track.<ext>` with every provider MIME;
     *   asserts the table MIME.
     * TA2 (user-observable): a raw AC-3/E-AC-3/DTS file MediaStore indexes files under its own
     *   codec whatever MIME MediaStore holds.
     * TA3 (semantics): I1 on the cursor path (the existing NICHE-first rule, `LibrarySyncManager`).
     */
    @Test
    fun `the MediaStore cursor stores the table MIME for each raw-stream file`() {
        for ((ext, mime) in table) {
            for (provider in providerMimes) {
                assertEquals("$ext / $provider", mime, witnessedMimeType("Track.$ext", provider))
            }
        }
    }

    // ── The MediaStore seed ──────────────────────────────────────────────────────────────────
    //
    // `buildFromMediaStoreSeed` parses the row's content URI (`Uri.parse`, null under the JVM's
    // Android stubs), so on the JVM it always takes its fallback branch. Its two branches are
    // therefore proven apart: the arbitration branch through `arbitrateMsSeed` (pure) fed the
    // MIME the seed path hands its extractor (pinned below), the fallback branch on the real
    // entry point with the MIME the cursor gives every seed row (`witnessedMimeType`).

    private fun seed(file: File, mimeType: String?) = SongEntity(
        id = 42L,
        title = "SeedTitle",
        artist = "SeedArtist",
        album = "SeedAlbum",
        albumId = 77L,
        durationMs = 0L,
        uri = "content://media/external/audio/media/42",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = file.parent ?: "",
        fileName = file.name,
        dateAdded = 1_700_000_000L,
        dateModified = 1_700_000_001L,
        bitDepth = null,
        sampleRate = null,
        mimeType = mimeType,
        fileSize = 1_000L,
        sourceType = SongEntity.SOURCE_MEDIASTORE,
    )

    /** Mirror of the seed path's MIME line in [MediaAnnalist.buildFromMediaStoreSeed] (pinned below). */
    private fun seedMime(fileName: String, seedMime: String?): String =
        FilesystemScanPolicy.NICHE_EXTENSIONS[fileName.substringAfterLast('.', "").lowercase()]
            ?: seedMime
            ?: "audio/*"

    /**
     * TA1 (what tested): for a seed row `track.<ext>` carrying each provider MIME, takes the MIME
     *   the seed path hands its extractor (mirror, source-pinned) and runs the pure arbitration
     *   step [MediaAnnalist.arbitrateMsSeed] with an extractor result carrying it (the FFmpeg path
     *   returns the MIME it was given); asserts the row's MIME is the table MIME. Then runs the
     *   real [MediaAnnalist.buildFromMediaStoreSeed] on a seed carrying the cursor's MIME
     *   ([witnessedMimeType]); asserts the fallback branch keeps the table MIME.
     * TA2 (user-observable): a raw AC-3/E-AC-3/DTS file that reaches the library through the
     *   MediaStore incapable-row path files under its own codec whatever MIME MediaStore holds.
     * TA3 (semantics): I1 on the seed path (the existing NICHE-first rule in
     *   `buildFromMediaStoreSeed`, carried by `arbitrateMsSeed`'s direct MIME override).
     */
    @Test
    fun `the MediaStore seed stores the table MIME for each raw-stream file`() {
        val annalist = MediaAnnalist(mmrExtract = { error("MMR must not be called") }, sourceFidelityProbe = null)
        for ((ext, mime) in table) {
            val file = tmp.newFile("track.$ext")
            for (provider in providerMimes) {
                val handed = seedMime(file.name, provider)
                assertEquals("$ext / $provider", mime, handed)
                val meta = TrackMetadata(
                    title = null, artist = null, album = null, durationMs = 0L,
                    mimeType = handed, bitDepth = null, sampleRate = null, year = null,
                )
                assertEquals("$ext / $provider", mime, annalist.arbitrateMsSeed(seed(file, provider), meta).mimeType)
                val fromCursor = seed(file, witnessedMimeType(file.name, provider))
                assertEquals("$ext / $provider", mime, runBlocking { annalist.buildFromMediaStoreSeed(fromCursor) }.mimeType)
            }
        }
        val source = readMain("data/MediaAnnalist.kt").lines().map { it.trim() }
        val line = source.indexOf("val mimeType = FilesystemScanPolicy.NICHE_EXTENSIONS[ext]")
        assertTrue("seed MIME line not found", line >= 0)
        assertEquals(listOf("?: entity.mimeType", "?: \"audio/*\""), source.subList(line + 1, line + 3))
    }

    private fun readMain(rel: String): String {
        val path = "src/main/java/com/voxmachinaaudio/player/$rel"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$path"), File(dir, path))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        error("$rel not found")
    }
}
