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

import android.net.Uri
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.scan.ScanItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Rite of the Witnessed Family, I1 on the two scan paths [WitnessedFamilyDoorTest] could only mirror: the folder walk
 * ([MediaAnnalist.buildEntity]) and the MediaStore seed ([MediaAnnalist.buildFromMediaStoreSeed]), each run for real
 * under Robolectric (the [WitnessedFamilyPatientWitnessTest] idiom), so the row's stored MIME is what production
 * computes, not what a copy of its expression computes.
 *
 * The expected MIMEs are the lock's §3.1 table, written out by hand: never read from `NICHE_EXTENSIONS`, so a wrong
 * table entry fails here too.
 *
 * DECLARED SEAMS: the Robolectric sdk-33 runner (a real file `Uri`, a real content resolver for a `file://` document);
 * the FFmpeg probe is absent (null), as on a device where FFmpeg cannot read a junk body: the files hold 64 zero
 * bytes, so no reader names a format and the MIME rule alone decides the row.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WitnessedFamilyDoorScanPathTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Lock §3.1, by hand. */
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

    /** Placeholder, two odd provider MIMEs, a blank one and none. */
    private val providerMimes: List<String?> = listOf("application/octet-stream", "audio/mpeg", "audio/x-dts", "", null)

    private fun annalist() = MediaAnnalist(context = RuntimeEnvironment.getApplication(), sourceFidelityProbe = null)

    private fun junk(name: String): File = File(tmp.root, name).also { it.writeBytes(ByteArray(64)) }

    private fun walk(file: File, providerMime: String?): SongEntity? = runBlocking {
        annalist().buildEntity(
            ScanItem(
                documentUri = Uri.fromFile(file), displayName = file.name, size = file.length(), mimeType = providerMime,
                lastModified = 1_000L, parentDocId = "primary:Music", treeAuthority = "vm.test.docs",
            ),
            existingDateAdded = 1L,
        )
    }

    /**
     * TA1 (what tested): the real [MediaAnnalist.buildEntity] over a `track.<ext>` document (lower and upper case) of
     *   each of the nine raw-stream extensions (`dtsma`, `dtshr` by the closing cure), with each provider MIME; asserts a row is built and its `mimeType` is
     *   the §3.1 table entry. Controls: `.ape` and `.flac` with a real provider MIME keep the provider's MIME (their
     *   precedence is unchanged), and with the placeholder fall to their NICHE entry.
     * TA2 (user-observable): a raw AC-3, E-AC-3, DTS, TrueHD or MLP file found by the folder scan appears in the Library
     *   filed under its own codec, whatever MIME the storage provider reports; APE and FLAC files are filed as before.
     * TA3 (semantics): lock I1 on the folder walk; "No other NICHE key's precedence changes" (§3.1).
     *   Mutations this catches that the mirror test did not: the raw-stream arm removed or moved after the provider
     *   MIME in `buildEntity`; a wrong table MIME; the row dropped (null) for an unreadable raw stream.
     */
    @Test
    fun `the real folder walk stores the table MIME for each raw-stream file whatever the provider says`() {
        for ((ext, mime) in table) {
            for (name in listOf("track.$ext", "TRACK.${ext.uppercase()}")) {
                val file = junk(name)
                for (provider in providerMimes) {
                    val row = walk(file, provider)
                    assertNotNull("$name / $provider: the walk builds a row", row)
                    assertEquals("$name / $provider", mime, row!!.mimeType)
                }
            }
        }
        assertEquals("audio/ape", walk(junk("c.ape"), "audio/ape")!!.mimeType)
        assertEquals("audio/x-ape", walk(junk("d.ape"), "application/octet-stream")!!.mimeType)
        assertEquals("audio/flac", walk(junk("e.flac"), "audio/flac")!!.mimeType)
    }

    private fun seed(file: File, uri: String, providerMime: String?) = SongEntity(
        id = 42L,
        title = "SeedTitle",
        artist = "SeedArtist",
        album = "SeedAlbum",
        albumId = 77L,
        durationMs = 0L,
        uri = uri,
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = file.parent ?: "",
        fileName = file.name,
        dateAdded = 1_700_000_000L,
        dateModified = 1_700_000_001L,
        bitDepth = null,
        sampleRate = null,
        mimeType = providerMime,
        fileSize = 64L,
        sourceType = SongEntity.SOURCE_MEDIASTORE,
    )

    /**
     * TA1 (what tested): the real [MediaAnnalist.buildFromMediaStoreSeed] over a seed row `track.<ext>` of each raw-stream
     *   extension carrying each provider MIME RAW (not first passed through the cursor's rule), on both of its branches:
     *   a `file://` URI (the extractor runs on the file) and a `content://` URI no provider serves (the extractor fails
     *   and the fallback keeps the seed); asserts the built row's `mimeType` is the §3.1 table entry every time, and
     *   that the `file://` case took the file branch (its own "annalist-seed unexpected file:// uri" log line) and the
     *   `content://` case did not.
     * TA2 (user-observable): a raw AC-3/E-AC-3/DTS/TrueHD/MLP file that reaches the Library through the MediaStore
     *   incapable-row path is filed under its own codec whatever MIME MediaStore holds for it.
     * TA3 (semantics): lock I1 on the seed path. Mutation caught that [WitnessedFamilyDoorTest] did not: the seed's
     *   NICHE-first line reordered to `entity.mimeType ?: NICHE[ext]` (its fallback case was fed the cursor's already
     *   corrected MIME, and its arbitration case a mirror's output).
     */
    @Test
    fun `the real MediaStore seed stores the table MIME for each raw-stream file whatever the provider says`() {
        for ((ext, mime) in table) {
            val file = junk("track.$ext")
            for (provider in providerMimes) {
                for (uri in listOf(Uri.fromFile(file).toString(), "content://media/external/audio/media/42")) {
                    org.robolectric.shadows.ShadowLog.clear()
                    val built = runBlocking { annalist().buildFromMediaStoreSeed(seed(file, uri, provider)) }
                    assertEquals("$ext / $provider / $uri", mime, built.mimeType)
                    val fileBranch = org.robolectric.shadows.ShadowLog.getLogsForTag("MediaAnnalist")
                        .any { it.msg.startsWith("annalist-seed unexpected file:// uri") }
                    assertEquals("$ext / $uri: the branch taken", uri.startsWith("file://"), fileBranch)
                }
            }
        }
    }
}
