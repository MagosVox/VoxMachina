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
import com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory
import com.voxmachinaaudio.player.audio.tagworker.TaglibTagKind
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.ffmpegTableCodecName
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.codecClassOf
import com.voxmachinaaudio.player.data.db.formatKeyOf
import com.voxmachinaaudio.player.data.scan.ScanItem
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecClass
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecOracle
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalSourceTruthFactory
import com.voxmachinaaudio.player.ui.util.formatLabel
import kotlinx.coroutines.runBlocking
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
import java.io.File

/**
 * Rite of the Lesser Voices, G1: the JVM half of the lock's §8 proof, I1-I4.
 *
 * The door (I1) is driven through the real [MediaAnnalist.buildEntity] (folder walk) and
 * [MediaAnnalist.buildFromMediaStoreSeed] (MediaStore seed) under Robolectric, as
 * [WitnessedFamilyDoorScanPathTest] does, and through the real walker admission
 * [SafFilesystemScanner.acceptAudioDocument] and cursor rule [witnessedMimeType]. Class, Format key and label,
 * and the engine names (I2) are read from every production table that names them: the library's
 * ([codecClassOf], [formatKeyOf], [formatLabel], [SourceFidelityProbe.sanitizeFfmpegCodecName]), the BP scan's
 * ([LosslessContainerOracle.classify] over [ffmpegTableCodecName], as `BitPerfectScanner` composes it), the engine
 * lane's (the resolver's three calls) and Heretical's ([HereticalCodecOracle], [HereticalSourceTruthFactory.forFfmpeg]).
 *
 * Every expected value is the lock's §3 table written out by hand, never read from the tables under test.
 *
 * DECLARED SEAMS: the Robolectric sdk-33 runner; the FFmpeg probe is absent (null): the scan-path files hold 64 zero
 * bytes, so no reader names a format and the MIME rule alone decides the row (the [WitnessedFamilyDoorScanPathTest]
 * idiom). The engine lane's metadata builder needs a live native `FfmpegPcmSource`, so its three calls
 * (`ffmpegTableCodecName` -> `ffmpegCodecToEngineName` / `ffmpegCodecClass`) are composed here, and their presence
 * in `AndroidPlaybackSourceResolver` is pinned by [WitnessedFamilyDecoderWordTest].
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LesserVoicesDoorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Lock §3, by hand: extension -> stored MIME. */
    private val table = mapOf(
        "tta" to "audio/x-tta",
        "tak" to "audio/x-tak",
        "mpc" to "audio/x-musepack",
    )

    /** Lock §3, by hand: each MIME spelling -> (class, Format row label). Both spellings of each. */
    private val spellings = mapOf(
        "audio/x-tta" to (CodecClass.LOSSLESS to "TTA"),
        "audio/tta" to (CodecClass.LOSSLESS to "TTA"),
        "audio/x-tak" to (CodecClass.LOSSLESS to "TAK"),
        "audio/tak" to (CodecClass.LOSSLESS to "TAK"),
        "audio/x-musepack" to (CodecClass.LOSSY to "Musepack"),
        "audio/musepack" to (CodecClass.LOSSY to "Musepack"),
    )

    /** What Android types the three as on emulator-5554 (§1), the other placeholders, and none. */
    private val placeholderMimes: List<String?> = listOf("application/octet-stream", "chemical/x-mopac-input", "", "*/*", null)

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

    // ── I1: the door ─────────────────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): [FilesystemScanPolicy.NICHE_EXTENSIONS] holds `tta`, `tak`, `mpc` with the §3 MIMEs and no
     *   `shn` or `ofr` key; [FilesystemScanPolicy.RAW_STREAM_EXTENSIONS] holds `mpc` and neither `tta` nor `tak`; the
     *   Patient Witness asks FFmpeg for `.mpc` (it reads that set) and not for `.tta`/`.tak` (as `.ape`).
     * TA2 (user-observable): TTA, TAK and Musepack files are found by the scan; Shorten and OptimFROG are not.
     * TA3 (semantics): lock §3 arm 1; §2 ADAPTED 1 ("for `.mpc` only", "pay no Patient Witness second open"); F1.
     */
    @Test
    fun `the policy holds the three keys, mpc alone among the raw streams, and no Shorten or OptimFROG`() {
        for ((ext, mime) in table) assertEquals(ext, mime, FilesystemScanPolicy.NICHE_EXTENSIONS[ext])
        assertNull(FilesystemScanPolicy.NICHE_EXTENSIONS["shn"])
        assertNull(FilesystemScanPolicy.NICHE_EXTENSIONS["ofr"])
        assertTrue("mpc" in FilesystemScanPolicy.RAW_STREAM_EXTENSIONS)
        assertFalse("tta" in FilesystemScanPolicy.RAW_STREAM_EXTENSIONS)
        assertFalse("tak" in FilesystemScanPolicy.RAW_STREAM_EXTENSIONS)
        assertTrue(MediaAnnalist.needsFfmpegCodecWitness("a.mpc"))
        assertFalse(MediaAnnalist.needsFfmpegCodecWitness("a.tta"))
        assertFalse(MediaAnnalist.needsFfmpegCodecWitness("a.tak"))
        assertFalse(MediaAnnalist.needsFfmpegCodecWitness("a.ape"))
    }

    /**
     * TA1 (what tested): the real [SafFilesystemScanner.acceptAudioDocument] for `x.<ext>` (lower and upper case) of
     *   each of the three under each placeholder MIME (octet-stream, `chemical/x-mopac-input`, blank, `*`/`*`, none):
     *   true. For `.shn` and `.ofr` under octet-stream and none: false (an `audio/` provider MIME admits any name, as at
     *   base, so it is not a refusal case).
     * TA2 (user-observable): a `.tta`, `.tak` or `.mpc` file Android types as non-audio is no longer refused by the
     *   folder scan; `.shn` and `.ofr` files are still not listed.
     * TA3 (semantics): I1 admission half; §10 Shorten and OptimFROG residuals.
     */
    @Test
    fun `the walker admits the three under any placeholder MIME and still refuses shn and ofr`() {
        for (ext in table.keys) {
            for (mime in placeholderMimes) {
                assertTrue("$ext / $mime", SafFilesystemScanner.acceptAudioDocument("x.$ext", mime))
                assertTrue("${ext.uppercase()} / $mime", SafFilesystemScanner.acceptAudioDocument("x.${ext.uppercase()}", mime))
            }
        }
        for (ext in listOf("shn", "ofr")) {
            for (mime in listOf("application/octet-stream", null)) {
                assertFalse("$ext / $mime", SafFilesystemScanner.acceptAudioDocument("x.$ext", mime))
            }
        }
    }

    /**
     * TA1 (what tested): the real [MediaAnnalist.buildEntity] over `track.<ext>` and `TRACK.<EXT>` documents. Each
     *   of the three under the walk's placeholders (octet-stream, blank, `*`/`*`, none) builds a row storing its §3
     *   MIME; `.mpc` (RAW_STREAM) also overrides `chemical/x-mopac-input` and a wrong `audio/mpeg`. Declared control:
     *   `.tta`/`.tak` keep the walk's `.ape` precedence, so a non-placeholder provider MIME (`audio/tta`, `audio/mpeg`,
     *   `chemical/x-mopac-input`) is kept, exactly as `.ape` keeps one.
     * TA2 (user-observable): a TTA, TAK or Musepack file found by the folder scan is filed under its own format. A
     *   `.mpc` Android types as a chemistry file is filed as Musepack.
     * TA3 (semantics): I1 on the folder walk; §2 ADAPTED 1 ("NICHE-first precedence" for `.mpc` only; `.tta`/`.tak`
     *   "need no precedence"). Mutations caught: `mpc` left out of RAW_STREAM (its row keeps `chemical/x-mopac-input`);
     *   a wrong table MIME; `tta`/`tak` wrongly added to RAW_STREAM (the control flips).
     */
    @Test
    fun `the real folder walk stores the table MIME for each of the three`() {
        for ((ext, mime) in table) {
            // The walk's placeholders (blank, octet-stream, `*`/`*`, none) for every key; `.mpc` alone (RAW_STREAM)
            // also overrides a non-placeholder MIME: the chemistry type Android gives it, and a wrong audio one.
            val providers = if (ext == "mpc") placeholderMimes + "audio/mpeg" else placeholderMimes - "chemical/x-mopac-input"
            for (name in listOf("track.$ext", "TRACK.${ext.uppercase()}")) {
                val file = junk(name)
                for (provider in providers) {
                    val row = walk(file, provider)
                    assertNotNull("$name / $provider: the walk builds a row", row)
                    assertEquals("$name / $provider", mime, row!!.mimeType)
                }
            }
        }
        // Declared control (§2: `.tta`/`.tak` take the `.ape` precedence): a non-placeholder provider MIME is kept.
        assertEquals("audio/tta", walk(junk("a.tta"), "audio/tta")!!.mimeType)
        assertEquals("audio/tak", walk(junk("a.tak"), "audio/tak")!!.mimeType)
        assertEquals("audio/mpeg", walk(junk("b.tta"), "audio/mpeg")!!.mimeType)
        assertEquals("chemical/x-mopac-input", walk(junk("d.tak"), "chemical/x-mopac-input")!!.mimeType)
        assertEquals("audio/ape", walk(junk("c.ape"), "audio/ape")!!.mimeType)
    }

    /**
     * TA1 (what tested): the real [MediaAnnalist.buildFromMediaStoreSeed] over a seed `track.<ext>` of each of the
     *   three carrying each placeholder MIME and a wrong `audio/mpeg`, on its `file://` and its `content://` branch:
     *   the built row's MIME is the §3 MIME. Also the cursor rule [witnessedMimeType] for each.
     * TA2 (user-observable): a TTA/TAK/Musepack file that reaches the library through MediaStore is filed under its own
     *   format whatever MIME MediaStore holds.
     * TA3 (semantics): I1 on the seed and cursor paths (NICHE-first for every key, §3 "No arm needed in: the MediaStore
     *   seed and cursor").
     */
    @Test
    fun `the real MediaStore seed and cursor store the table MIME for each of the three`() {
        for ((ext, mime) in table) {
            val file = junk("track.$ext")
            for (provider in placeholderMimes + "audio/mpeg") {
                assertEquals("$ext / $provider (cursor)", mime, witnessedMimeType("Track.$ext", provider))
                for (uri in listOf(Uri.fromFile(file).toString(), "content://media/external/audio/media/42")) {
                    val built = runBlocking { annalist().buildFromMediaStoreSeed(seed(file, uri, provider)) }
                    assertEquals("$ext / $provider / $uri", mime, built.mimeType)
                }
            }
        }
    }

    // ── I2: one class and one name under both spellings ─────────────────────────────────────

    /**
     * TA1 (what tested): for each of the six MIME spellings: the shared MIME table ([com.voxmachinaaudio.player.common.classifyMime]),
     *   [LosslessContainerOracle.classifyMime], the Heretical mirror [HereticalCodecOracle.classifyMime], the library
     *   class [codecClassOf] with no stored codec and with the codec the probe stores (`tta`, `tak`, `musepack7`,
     *   `musepack8`), and [LosslessContainerOracle.classify] as the BP scan composes it (MIME plus
     *   [ffmpegTableCodecName] of the decoder's name `tta`/`tak`/`mpc7`/`mpc8`) all give the §3 class. The Format key
     *   ([formatKeyOf], with each stored codec) is the spelling itself, and [formatLabel] of it is the §3 row name.
     * TA2 (user-observable): TTA and TAK file under Lossless and Musepack under Lossy, in the library, the BP scan and
     *   Heretical, with Format rows "TTA", "TAK", "Musepack", whether the row came from the folder scan or the network
     *   library (its bare spelling).
     * TA3 (semantics): I2; §3 arms 2 and 4; §5 Library and Network rows; §10 "Two TAK rows" (each spelling keys its own
     *   row, so keys are asserted per spelling and only labels and class are asserted equal).
     */
    @Test
    fun `both spellings of each MIME give one class and one Format name everywhere`() {
        val storedCodecs = mapOf("tta" to listOf("tta"), "tak" to listOf("tak"), "musepack" to listOf("musepack7", "musepack8"))
        val decoderNames = mapOf("tta" to listOf("tta"), "tak" to listOf("tak"), "musepack" to listOf("mpc7", "mpc8"))
        for ((mime, expected) in spellings) {
            val (cls, label) = expected
            val heretical = HereticalCodecClass.valueOf(cls.name)
            val family = storedCodecs.keys.first { mime.contains(it) }
            assertEquals(mime, cls, com.voxmachinaaudio.player.common.classifyMime(mime, isDsd = false))
            assertEquals(mime, cls, LosslessContainerOracle.classifyMime(mime, isDsd = false))
            assertEquals(mime, heretical, HereticalCodecOracle.classifyMime(mime, isDsd = false))
            assertEquals(mime, cls, codecClassOf(mime, null, null))
            assertEquals(mime, mime, formatKeyOf(mime, null))
            assertEquals(mime, label, formatLabel(mime))
            assertEquals("case and space are normalized: $mime", label, formatLabel(" ${mime.uppercase()} "))
            for (codec in storedCodecs.getValue(family)) {
                assertEquals("$mime / $codec", cls, codecClassOf(mime, codec, null))
                assertEquals("$mime / $codec", mime, formatKeyOf(mime, codec))
            }
            for (decoder in decoderNames.getValue(family)) {
                assertEquals("BP scan $mime / $decoder", cls,
                    LosslessContainerOracle.classify(mime = mime, codecName = ffmpegTableCodecName(decoder, -99), isDsd = false))
            }
        }
        // The library probe's stored names (unchanged by the rite).
        assertEquals("tta", SourceFidelityProbe.sanitizeFfmpegCodecName("tta"))
        assertEquals("tak", SourceFidelityProbe.sanitizeFfmpegCodecName("tak"))
        assertEquals("musepack7", SourceFidelityProbe.sanitizeFfmpegCodecName(ffmpegTableCodecName("mpc7", -99)))
        assertEquals("musepack8", SourceFidelityProbe.sanitizeFfmpegCodecName(ffmpegTableCodecName("mpc8", -99)))
    }

    /**
     * TA1 (what tested): no Shorten MIME was given a class or a Format name: `audio/x-shorten`, `audio/shorten`,
     *   `audio/x-shn`, `audio/shn` classify UNKNOWN in both MIME tables and label by the uppercase fallback.
     * TA2 (user-observable): a network `.shn` row is unchanged.
     * TA3 (semantics): F1 "Leave it out" (v4 removed "Shorten's ... bare MIME arms"); §5 "A network `.shn` row is
     *   unchanged".
     */
    @Test
    fun `no Shorten MIME gains a class or a name`() {
        for (mime in listOf("audio/x-shorten", "audio/shorten", "audio/x-shn", "audio/shn")) {
            assertEquals(mime, CodecClass.UNKNOWN, com.voxmachinaaudio.player.common.classifyMime(mime, isDsd = false))
            assertEquals(mime, HereticalCodecClass.UNKNOWN, HereticalCodecOracle.classifyMime(mime, isDsd = false))
            assertEquals(mime, mime.substringAfter('/').uppercase(), formatLabel(mime))
        }
    }

    // ── Play time: the readout's name and class ─────────────────────────────────────────────

    /** The engine lane's three calls, as `AndroidPlaybackSourceResolver.buildFfmpegSourceMetadata` makes them. */
    private fun engineLane(decoder: String, profile: Int): Pair<String, CodecClass> {
        val table = ffmpegTableCodecName(decoder, profile)
        return SourceMetadataFactory.ffmpegCodecToEngineName(table) to SourceMetadataFactory.ffmpegCodecClass(table)
    }

    /**
     * TA1 (what tested): FFmpeg's decoder names `mpc7` and `mpc8` (with no profile, -99, and an arbitrary one) through
     *   [ffmpegTableCodecName] become `musepack7`/`musepack8`; on the engine lane (the resolver's three calls) and on
     *   Heretical ([HereticalSourceTruthFactory.forFfmpeg]) they read "Musepack", LOSSY, no bit depth (SR5) and their
     *   bit rate. `tta` and `tak` read "TTA"/"TAK", LOSSLESS, with their depth.
     * TA2 (user-observable): a playing Musepack file is named "Musepack" and refused on Bit Perfect as lossy; a playing
     *   TTA or TAK file is named "TTA"/"TAK" and is lossless.
     * TA3 (semantics): §3 arms 3 and 5; §5 Playback; I3's named exception (a playing `musepack7`/`musepack8` stream,
     *   "now Musepack and LOSSY, where it was UNKNOWN"). Mutation caught: either rename missing (the readout shows
     *   "MPC7" and the class is UNKNOWN), or either engine-name arm missing on one lane ("MUSEPACK7").
     */
    @Test
    fun `a playing mpc7 or mpc8 is named Musepack and is lossy on both lanes, tta and tak by their own names`() {
        for (profile in listOf(-99, 0, 60)) {
            assertEquals("musepack7", ffmpegTableCodecName("mpc7", profile))
            assertEquals("musepack8", ffmpegTableCodecName("mpc8", profile))
        }
        for (decoder in listOf("mpc7", "mpc8")) {
            assertEquals(decoder, "Musepack" to CodecClass.LOSSY, engineLane(decoder, -99))
            val h = HereticalSourceTruthFactory.forFfmpeg(decoder, 16, 192_000, "mpc", true, profile = -99)
            assertEquals(decoder, "Musepack", h.codecLabel)
            assertEquals(decoder, HereticalCodecClass.LOSSY, h.codecClass)
            assertNull(decoder, h.bitDepth)
            assertEquals(decoder, 192, h.bitrateKbps)
        }
        for ((decoder, label) in listOf("tta" to "TTA", "tak" to "TAK")) {
            assertEquals(decoder, ffmpegTableCodecName(decoder, -99))
            assertEquals(decoder, label to CodecClass.LOSSLESS, engineLane(decoder, -99))
            val h = HereticalSourceTruthFactory.forFfmpeg(decoder, 24, 0, decoder, true, profile = -99)
            assertEquals(decoder, label, h.codecLabel)
            assertEquals(decoder, HereticalCodecClass.LOSSLESS, h.codecClass)
            assertEquals(decoder, 24, h.bitDepth)
        }
    }

    /**
     * TA1 (what tested): the five decoder names the lock leaves alone (`atrac3plus`, `atrac3plusal`, `amrnb`, `amrwb`,
     *   `g726`, and `g726le` beside `g726` in the same map) pass [ffmpegTableCodecName] unchanged under every profile,
     *   classify UNKNOWN on both oracles and on the engine lane, and read their uppercase name on both lanes; a sweep of
     *   other decoder names also passes unchanged. `dca` still splits by profile.
     * TA2 (user-observable): ATRAC3+, AMR and G.726 files play exactly as at base (no new Bit Perfect admission: an
     *   `atrac3plusal` stream does not turn LOSSLESS).
     * TA3 (semantics): I3 "Every other FFmpeg codec name maps at play time exactly as at base"; §2 "Not moved"; §10
     *   "Other play-time names".
     */
    @Test
    fun `the other renamed decoders are unchanged at play time`() {
        for (name in listOf("atrac3plus", "atrac3plusal", "amrnb", "amrwb", "g726", "g726le")) {
            for (profile in listOf(-99, 0, 60)) assertEquals("$name / $profile", name, ffmpegTableCodecName(name, profile))
            assertEquals(name, name.uppercase() to CodecClass.UNKNOWN, engineLane(name, -99))
            assertEquals(name, CodecClass.UNKNOWN, LosslessContainerOracle.classifyCodec(name))
            assertEquals(name, HereticalCodecClass.UNKNOWN, HereticalCodecOracle.classifyCodec(name))
            val h = HereticalSourceTruthFactory.forFfmpeg(name, 16, 64_000, null, null, profile = -99)
            assertEquals(name, name.uppercase(), h.codecLabel)
            assertEquals(name, HereticalCodecClass.UNKNOWN, h.codecClass)
        }
        for (name in listOf("flac", "alac", "ape", "wavpack", "tta", "tak", "mp3float", "aac", "vorbis", "opus", "ac3",
            "eac3", "truehd", "mlp", "wmapro", "wmalossless", "pcm_s24le", "adpcm_ms", "atrac3", "mp2", "ralf", "")) {
            assertEquals(name, name, ffmpegTableCodecName(name, -99))
        }
        assertEquals("dts_hd_ma", ffmpegTableCodecName("dca", 60))
        assertEquals("dts", ffmpegTableCodecName("dca", -99))
    }

    // ── I4: write-back ───────────────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): [TaglibTagKind.forMimeType] gives no tag kind for any spelling of TTA, TAK or Musepack
     *   (either case), while `.ape` and WavPack keep the APE kind.
     * TA2 (user-observable): an enrichment apply on a TTA, TAK or Musepack file is refused before anything is written.
     * TA3 (semantics): I4; §3 "No write-back arm"; §5 Tag write-back as corrected at G1 (our TagLib file picker has no
     *   Musepack arm). The view-model half (nothing dispatched, the refusal reason the encoder's) is in
     *   [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModelAcceptTest]. Fails on the G1 first round,
     *   which mapped both Musepack spellings to the APE kind.
     */
    @Test
    fun `no tag kind for TTA, TAK or Musepack, the APE kind for ape and WavPack`() {
        for (mime in listOf(
            "audio/x-tta", "audio/tta", "audio/x-tak", "audio/tak", "AUDIO/X-TTA", "Audio/Tak",
            "audio/x-musepack", "audio/musepack", "AUDIO/X-MUSEPACK", "Audio/Musepack",
        )) {
            assertNull(mime, TaglibTagKind.forMimeType(mime))
        }
        assertEquals(TaglibTagKind.APE_ITEMS, TaglibTagKind.forMimeType("audio/x-ape"))
        assertEquals(TaglibTagKind.APE_ITEMS, TaglibTagKind.forMimeType("audio/ape"))
        assertEquals(TaglibTagKind.APE_ITEMS, TaglibTagKind.forMimeType("audio/x-wavpack"))
        assertEquals(TaglibTagKind.APE_ITEMS, TaglibTagKind.forMimeType("audio/wavpack"))
    }
}
