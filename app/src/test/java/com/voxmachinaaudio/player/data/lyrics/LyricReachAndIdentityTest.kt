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

package com.voxmachinaaudio.player.data.lyrics

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.CancellationSignal
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.wavpack.WavpackExtractor
import com.voxmachinaaudio.player.data.ApeV2FrameDecoder
import com.voxmachinaaudio.player.data.MediaAnnalist
import com.voxmachinaaudio.player.data.MmrResult
import com.voxmachinaaudio.player.data.TrackMetadata
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.scan.ScanItem
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import java.util.concurrent.atomic.AtomicInteger
import java.io.File

/**
 * The real [MediaAnnalist] sibling and `extractMetadata` against synthesised containers:
 * per-container reach (ten containers), the scan-output identity pin (INV-IV-2) and the
 * `forceTail` call-site pin — Rite of the Inscribed Verse, G2 (c)/(d). Robolectric hosts the
 * `file://` URIs through the default shadow (the pattern of
 * `MediaAnnalistExtractTagsOnlyLeadingId3Test`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LyricReachAndIdentityTest {

    /**
     * Counts the `MediaMetadataRetriever.setDataSource(Context, Uri)` calls the production
     * `probeMmrUri` makes — the scanner's fallback witness for a DSD container whose ID3 has
     * no usable text. Registered per-test with `@Config(shadows = ...)`.
     */
    @Implements(MediaMetadataRetriever::class)
    class CountingMmrShadow : ShadowMediaMetadataRetriever() {
        @Implementation
        override fun setDataSource(context: Context, uri: Uri) {
            uriProbes.incrementAndGet()
            super.setDataSource(context, uri)
        }

        companion object {
            val uriProbes = AtomicInteger(0)
        }
    }

    /**
     * Counts the file opens the production code makes through `ContentResolver`:
     * `openFileDescriptor` (the call `withPfdInput` makes) is the final framework method that
     * routes through `openAssetFileDescriptor(Uri, String, CancellationSignal)`, which this
     * shadow intercepts and then runs for real. Registered per-test with `@Config(shadows = ...)`.
     */
    @Implements(ContentResolver::class)
    class OpenCountingResolverShadow : ShadowContentResolver() {
        @RealObject
        lateinit var realResolver: ContentResolver

        @Implementation
        fun openAssetFileDescriptor(uri: Uri, mode: String, signal: CancellationSignal?): AssetFileDescriptor? {
            opens.incrementAndGet()
            return Shadow.directlyOn(realResolver, ContentResolver::class.java).openAssetFileDescriptor(uri, mode, signal)
        }

        companion object {
            val opens = AtomicInteger(0)
        }
    }

    private val created = mutableListOf<File>()
    private lateinit var annalist: MediaAnnalist

    @Before
    fun setUp() {
        CountingMmrShadow.uriProbes.set(0)
        annalist = MediaAnnalist(context = RuntimeEnvironment.getApplication())
    }

    @After
    fun tearDown() {
        created.forEach { it.delete() }
    }

    private fun file(name: String, bytes: ByteArray): File =
        File.createTempFile("g2lyric", name.substringAfterLast('.').let { ".$it" }).also {
            it.writeBytes(bytes)
            created += it
        }

    private fun candidates(f: File): List<LyricCandidate> =
        runBlocking { annalist.extractLyricCandidates(Uri.fromFile(f), f.name) }

    private fun scan(f: File, mime: String): TrackMetadata =
        runBlocking { annalist.extractMetadata(Uri.fromFile(f), f.name, mime) }

    private fun uslt(text: String) = LyricCandidate(LyricCarrier.ID3_USLT, text)

    private val syltUnits = listOf(0L to "Sy", 500L to "lt\n", 1_500L to "frame")

    /**
     * TA1 (what tested): for each container, writes a synthesised file whose lyric carrier holds
     * a known text and calls the real `MediaAnnalist.extractLyricCandidates` (the production
     * sibling, through its shared dispatch and the lyric context): FLAC (leading ID3 `USLT`,
     * Vorbis `LYRICS` and `UNSYNCEDLYRICS`), Ogg Vorbis, Opus, MP3 (ID3 `SYLT` format 2, ID3
     * `USLT` and an APEv2 tail `Lyrics` that only `forceTail` reaches), WAV and AIFF (ID3
     * chunk), M4A (`©lyr`), DSF and DFF (ID3 chunk). Asserts the exact candidate list per
     * container, and that the MP3 `SYLT` candidate carries non-null `preSplit`.
     *
     * TA2 (user-observable): whichever of the ten supported containers holds a track, its own
     * embedded lyrics reach the reader, not only some formats'.
     *
     * TA3 (semantics): preserves campaign G2 (c)/(d) "ten-extractor plumbing" and the per-
     * container reach test of the gate text; INV-IV-2's passthrough field is populated from
     * every container's own decoder.
     */
    @Test
    fun reach_nine_containers_through_the_real_sibling() {
        val flac = file(
            "a.flac",
            LyricContainerFixtures.flac(
                listOf("TITLE=T", "LYRICS=vorbis lyric", "UNSYNCEDLYRICS=vorbis plain"),
                leadingId3 = LyricContainerFixtures.id3(lyric = "id3 lyric"),
            ),
        )
        assertEquals(
            listOf(
                uslt("id3 lyric"),
                LyricCandidate(LyricCarrier.VORBIS_LYRICS, "vorbis lyric"),
                LyricCandidate(LyricCarrier.VORBIS_UNSYNCEDLYRICS, "vorbis plain"),
            ),
            candidates(flac),
        )

        assertEquals(
            listOf(LyricCandidate(LyricCarrier.VORBIS_LYRICS, "ogg lyric")),
            candidates(file("a.ogg", LyricContainerFixtures.oggVorbis(listOf("TITLE=T", "LYRICS=ogg lyric")))),
        )
        assertEquals(
            listOf(LyricCandidate(LyricCarrier.VORBIS_UNSYNCEDLYRICS, "opus plain")),
            candidates(file("a.opus", LyricContainerFixtures.opus(listOf("TITLE=T", "UNSYNCEDLYRICS=opus plain")))),
        )

        val mp3 = file(
            "a.mp3",
            LyricContainerFixtures.mp3(
                LyricContainerFixtures.id3(lyric = "id3 lyric", withSylt = true),
                LyricContainerFixtures.apeTail(lyric = "ape lyric"),
            ),
        )
        val mp3Candidates = candidates(mp3)
        assertEquals(
            listOf(
                LyricCandidate(LyricCarrier.ID3_SYLT, "Sylt\nframe", syltUnits),
                uslt("id3 lyric"),
                LyricCandidate(LyricCarrier.APE_LYRICS, "ape lyric"),
            ),
            mp3Candidates,
        )
        assertNotNull("format-2 SYLT carries preSplit", mp3Candidates.first().preSplit)

        assertEquals(listOf(uslt("wav lyric")), candidates(file("a.wav", LyricContainerFixtures.wav(LyricContainerFixtures.id3(lyric = "wav lyric")))))
        assertEquals(listOf(uslt("aiff lyric")), candidates(file("a.aiff", LyricContainerFixtures.aiff(LyricContainerFixtures.id3(lyric = "aiff lyric")))))
        assertEquals(
            listOf(LyricCandidate(LyricCarrier.MP4_LYR, "m4a\nlyric")),
            candidates(
                file(
                    "a.m4a",
                    LyricContainerFixtures.m4a(
                        listOf(
                            LyricContainerFixtures.mp4TextLeaf("©nam", "T"),
                            LyricContainerFixtures.mp4TextLeaf("©lyr", "m4a\nlyric"),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(listOf(uslt("dsf lyric")), candidates(file("a.dsf", LyricContainerFixtures.dsf(LyricContainerFixtures.id3(lyric = "dsf lyric")))))
        assertEquals(listOf(uslt("dff lyric")), candidates(file("a.dff", LyricContainerFixtures.dff(LyricContainerFixtures.id3(lyric = "dff lyric")))))
    }

    /**
     * TA1 (what tested): the tenth container, WavPack-DSD: a synthesised APEv2 tail with a
     * `Lyrics` item is decoded by the real walker-side bulk entry and fed, with a DSD stream
     * stand-in, to `WavpackExtractor.buildMetadata` (the seam the production extractor calls
     * after its header probe); asserts one `APE_LYRICS` candidate reaches `TrackMetadata`.
     * The WavPack header admission itself (a real DSD stream) is not synthesised here: the
     * existing WavPack tests use this same seam.
     *
     * TA2 (user-observable): lyrics tagged on a WavPack-DSD file reach the reader like any
     * other container's.
     *
     * TA3 (semantics): preserves campaign G2 (c) "ten-extractor plumbing"; the gate's reach
     * test for WavPack is at the `buildMetadata` seam (disclosed in the report).
     */
    @Suppress("DEPRECATION")
    @Test
    fun reach_wavpack_dsd_at_the_build_metadata_seam() {
        val ape = ApeV2FrameDecoder.decode(LyricContainerFixtures.apeTail(lyric = "wv lyric"))
        val info = DsdStreamInfo(
            sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 81_360_384L * 8L, dsdRate = DsdRate.DSD64,
            durationMs = 230_613L, blockSizePerChannel = 4096, dataOffset = 0L, dataSize = 0L,
            interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL, bitOrder = DsdBitOrder.MSB_FIRST, compressionType = "WVDSD",
        )
        val meta = WavpackExtractor.buildMetadata(
            streamInfo = info, ape = ape,
            mmr = MmrResult(title = null, artist = null, album = null, durationMs = 0L, year = null),
            stem = "stem", mimeType = "audio/x-wavpack",
        )
        assertEquals(listOf(LyricCandidate(LyricCarrier.APE_LYRICS, "wv lyric")), meta.lyricCandidates)
    }

    /**
     * TA1 (what tested): INV-IV-2 OUTPUT IDENTITY, the `TrackMetadata` half. For a
     * leading-ID3 FLAC, a DSF with an ID3 chunk, and an MP3 whose only tag is an APEv2 tail,
     * extracts a file A carrying lyric tags and a file B identical except for them, through the
     * scan entry; asserts A has lyric candidates (non-vacuous) and
     * `A.copy(lyricCandidates = emptyList()) == B` field for field; also that `SongEntity`
     * declares no lyric column. A differential A/B at `TrackMetadata` level; the `SongEntity`
     * half is the A/B through `buildEntity` in `build_entity_stores_the_same_row_with_or_without_lyrics`
     * (S-F3 (b)).
     *
     * TA2 (user-observable): carrying lyric tags changes nothing the scan reads for a track
     * (titles, artwork witness, fidelity, duration are exactly what they were); what the
     * library STORES is witnessed by the `buildEntity` A/B, not asserted here.
     *
     * TA3 (semantics): preserves INV-IV-2 (the lyric carrier is a passthrough modelled on
     * `cueSheetRaw`; `buildEntity` ignores it; no SongEntity column; no schema change). This
     * test is the differential A/B at `TrackMetadata` level plus the reflection pin; the
     * `buildEntity` `SongEntity` A/B completes it.
     */
    @Test
    fun scan_output_is_identical_minus_the_lyric_passthrough() {
        val pairs = listOf(
            Triple(
                "flac", "audio/flac",
                file(
                    "a.flac",
                    LyricContainerFixtures.flac(
                        listOf("TITLE=V", "LYRICS=l"), LyricContainerFixtures.id3(title = "T", lyric = "x"),
                    ),
                ) to file("b.flac", LyricContainerFixtures.flac(listOf("TITLE=V"), LyricContainerFixtures.id3(title = "T", lyric = null))),
            ),
            Triple(
                "dsf", "audio/dsf",
                file("a.dsf", LyricContainerFixtures.dsf(LyricContainerFixtures.id3(title = "T", lyric = "x"))) to
                    file("b.dsf", LyricContainerFixtures.dsf(LyricContainerFixtures.id3(title = "T", lyric = null))),
            ),
            Triple(
                "mp3", "audio/mpeg",
                file("a.mp3", LyricContainerFixtures.mp3(null, LyricContainerFixtures.apeTail(lyric = "ape lyric"))) to
                    file("b.mp3", LyricContainerFixtures.mp3(null, LyricContainerFixtures.apeTail(lyric = null))),
            ),
        )
        for ((label, mime, files) in pairs) {
            val a = scan(files.first, mime)
            val b = scan(files.second, mime)
            assertTrue("$label: A must carry candidates", a.lyricCandidates.isNotEmpty())
            assertTrue("$label: B must carry none", b.lyricCandidates.isEmpty())
            assertEquals("$label: identity minus the passthrough", b, a.copy(lyricCandidates = emptyList()))
        }
        assertTrue(SongEntity::class.java.declaredFields.none { it.name.contains("lyric", ignoreCase = true) })
    }

    /**
     * TA1 (what tested): FORCETAIL. An MP3 whose ID3v2 carries usable text (title) and a `USLT`,
     * plus an APEv2 `Lyrics` tail: the scan entry (`extractMetadata`) returns only the ID3
     * candidate (C-I8's lazy tail is untouched: the tail is never read); the lyric sibling
     * returns the ID3 candidate and the APE one. Source-grep: `forceTail = true` is passed by
     * exactly one production call site (`MediaAnnalist`), and
     * `extractLyricCandidates` is called from exactly one production file
     * (`LibrarySyncManager`).
     *
     * TA2 (user-observable): scanning a library never reads the tail of every well-tagged MP3
     * for lyrics (no slower scans); playing a track does find the APE lyrics in that tail.
     *
     * TA3 (semantics): preserves campaign G2 (c) `Mp3Extractor.forceTail` ("passed only by the
     * reader"), C-I8 (lazy tail for scans) and P-I9 (the sibling's sole lawful caller).
     */
    @Test
    fun force_tail_only_from_the_reader() {
        val f = file(
            "t.mp3",
            LyricContainerFixtures.mp3(
                LyricContainerFixtures.id3(title = "T", lyric = "id3 lyric"),
                LyricContainerFixtures.apeTail(lyric = "ape lyric"),
            ),
        )
        assertEquals(listOf(uslt("id3 lyric")), scan(f, "audio/mpeg").lyricCandidates)
        assertEquals(
            listOf(uslt("id3 lyric"), LyricCandidate(LyricCarrier.APE_LYRICS, "ape lyric")),
            candidates(f),
        )

        val sources = MainSource.all()
        fun codeLinesWith(text: String, token: String) = text.lines()
            .map { it.trim() }
            .filter { !it.startsWith("*") && !it.startsWith("//") && !it.startsWith("/*") && it.contains(token) }
        val forcing = sources.filter { (_, text) -> codeLinesWith(text, "forceTail = true").isNotEmpty() }.map { it.first }
        assertEquals(listOf("data/MediaAnnalist.kt"), forcing)
        assertEquals(1, codeLinesWith(sources.single { it.first == "data/MediaAnnalist.kt" }.second, "forceTail = true").size)

        val callers = sources.filter { (path, text) ->
            !path.endsWith("MediaAnnalist.kt") && Regex("""\.extractLyricCandidates\(""").containsMatchIn(text)
        }.map { it.first }
        assertEquals(listOf("data/LibrarySyncManager.kt"), callers)
        assertFalse(
            "no other production caller may pass forceTail positionally or by name",
            sources.any { (path, text) -> path != "data/MediaAnnalist.kt" && path != "audio/mp3/Mp3Extractor.kt" && text.contains("forceTail") },
        )
    }

    /**
     * TA1 (what tested): S-F2. A DSF and a DFF whose ID3 chunk holds ONLY a `USLT` (no title,
     * artist or album: the ID3 is not "usable" text) are read through the real
     * `extractLyricCandidates`: the lyric arrives, and the `MediaMetadataRetriever` URI
     * probe (counted by a Robolectric shadow) runs ZERO times. The same files through the SCAN
     * entry (`extractMetadata`) probe once each (the scan path is unchanged: MMR remains its
     * fallback witness), and the scan result still carries the lyric passthrough.
     *
     * TA2 (user-observable): changing tracks on a DSD file with sparse tags does not spin up
     * Android's media retriever each time (no hitch, no battery cost on the core
     * audiophile cohort), and the library scan still identifies such files as before.
     *
     * TA3 (semantics): preserves campaign §4.8's cost claim (per track: one PFD open + the tag
     * walk + one DAO read, nothing more), INV-IV-2 (the scan context is untouched) and the
     * reader context's "no probe of any kind" (S-F2; `MediaAnnalist.lyricCtx` KDoc).
     */
    @Test
    @Config(shadows = [CountingMmrShadow::class])
    fun the_lyric_reader_never_probes_mmr_while_the_scan_still_does() {
        val uslt = Id3TestTags.tag(
            3, Id3TestTags.frame23("USLT", Id3TestTags.usltBody(Id3TestTags.ISO_8859_1, "only a lyric")),
        )
        for ((name, bytes, mime) in listOf(
            Triple("a.dsf", LyricContainerFixtures.dsf(uslt), "audio/dsf"),
            Triple("a.dff", LyricContainerFixtures.dff(uslt), "audio/dff"),
        )) {
            val f = file(name, bytes)

            CountingMmrShadow.uriProbes.set(0)
            assertEquals("$name: the lyric arrives", listOf(uslt("only a lyric")), candidates(f))
            assertEquals("$name: the reader probes MMR zero times", 0, CountingMmrShadow.uriProbes.get())

            CountingMmrShadow.uriProbes.set(0)
            val scanned = scan(f, mime)
            assertEquals("$name: the scan still probes MMR", 1, CountingMmrShadow.uriProbes.get())
            assertEquals(listOf(uslt("only a lyric")), scanned.lyricCandidates)
        }
    }

    /**
     * TA1 (what tested): S-F3 (b), INV-IV-2's `SongEntity` half. For a leading-ID3 FLAC, a DSF
     * and an MP3 with an APEv2 tail, two same-named files in separate folders (one carrying
     * lyric tags, one identical but for them) are driven through the real
     * `MediaAnnalist.buildEntity`; asserts the two `SongEntity` rows are EQUAL once the
     * location-derived `id` and `uri` and the file's own byte length `fileSize` are aligned,
     * and that the lyric-carrying file really did carry candidates (non-vacuous, checked at
     * the `extractMetadata` level). The reflection pin that `SongEntity` declares no lyric
     * field stays.
     *
     * TA2 (user-observable): a track's lyrics change nothing the library stores about it
     * (title, artist, album, duration, art witness, fidelity): nothing about lyrics is
     * persisted at scan time.
     *
     * TA3 (semantics): preserves INV-IV-2 (the lyric carrier is a passthrough that
     * `buildEntity` ignores; no `SongEntity` column; no schema change), driven through the
     * production entity builder, not a fixture of it.
     */
    @Test
    fun build_entity_stores_the_same_row_with_or_without_lyrics() {
        data class Pair2(val label: String, val mime: String, val withLyrics: ByteArray, val without: ByteArray)
        val pairs = listOf(
            Pair2(
                "flac", "audio/flac",
                LyricContainerFixtures.flac(listOf("TITLE=V", "LYRICS=l"), LyricContainerFixtures.id3(title = "T", lyric = "x")),
                LyricContainerFixtures.flac(listOf("TITLE=V"), LyricContainerFixtures.id3(title = "T", lyric = null)),
            ),
            Pair2(
                "dsf", "audio/dsf",
                LyricContainerFixtures.dsf(LyricContainerFixtures.id3(title = "T", lyric = "x")),
                LyricContainerFixtures.dsf(LyricContainerFixtures.id3(title = "T", lyric = null)),
            ),
            Pair2(
                "mp3", "audio/mpeg",
                LyricContainerFixtures.mp3(null, LyricContainerFixtures.apeTail(lyric = "ape lyric")),
                LyricContainerFixtures.mp3(null, LyricContainerFixtures.apeTail(lyric = null)),
            ),
        )
        fun entityOf(f: File, mime: String): SongEntity = runBlocking {
            annalist.buildEntity(
                ScanItem(
                    documentUri = Uri.fromFile(f), displayName = f.name, size = f.length(), mimeType = mime,
                    lastModified = 1_000L, parentDocId = "primary:Music", treeAuthority = "vm.test.docs",
                ),
                existingDateAdded = 1L,
            )!!
        }
        for (p in pairs) {
            val ext = p.label
            val a = namedFileInFreshFolder("same.$ext", p.withLyrics)
            val b = namedFileInFreshFolder("same.$ext", p.without)
            assertTrue("${p.label}: A must carry candidates", scan(a, p.mime).lyricCandidates.isNotEmpty())
            val rowA = entityOf(a, p.mime)
            val rowB = entityOf(b, p.mime)
            // The location-derived id/uri and the file's own byte length (the lyric tags ARE bytes)
            // are the only fields allowed to differ.
            assertEquals(
                "${p.label}: identical rows",
                rowB,
                rowA.copy(id = rowB.id, uri = rowB.uri, fileSize = rowB.fileSize),
            )
        }
        assertTrue(SongEntity::class.java.declaredFields.none { it.name.contains("lyric", ignoreCase = true) })
    }

    private fun ape(vararg items: ByteArray, declaredCount: Int = items.size, declaredTagSize: Int? = null) =
        LyricContainerFixtures.apeTailOf(items.toList(), declaredCount, declaredTagSize)

    private fun apeLyric(text: String) = LyricContainerFixtures.apeTextItem("Lyrics", text)

    private val apeLyricCandidate = LyricCandidate(LyricCarrier.APE_LYRICS, "ape lyric")

    /**
     * TA1 (what tested): Q16 (a'). A PCM WavPack (`.wv`, header without the DSD bit, so its
     * extractor returns null by contract) and a Monkey's Audio file (`.ape`, no extractor)
     * each carry an APEv2 tail with a `Lyrics` item. The real `extractLyricCandidates` returns
     * the `APE_LYRICS` candidate for both; the same files with a lyricless APEv2 tail return
     * nothing; so does a PCM `.wv` with no tail at all.
     *
     * TA2 (user-observable): lyrics tagged in the APE tag of a PCM WavPack or `.ape` file
     * (the only place those containers can hold them) reach the reader, not only the
     * formats that happen to have a native tag decoder.
     *
     * TA3 (semantics): preserves campaign §2 row 6 as RULED by Q16 (a'): the generalised
     * null-extractor arm, with the walker called directly over the file's own tail; the
     * "carrier the file holds and the Engine declines to read is a content cut-off" law.
     */
    @Test
    fun ape_tail_arm_reaches_pcm_wavpack_and_monkeys_audio() {
        val withLyrics = ape(LyricContainerFixtures.apeTextItem("Title", "T"), apeLyric("ape lyric"))
        val without = ape(LyricContainerFixtures.apeTextItem("Title", "T"))
        assertEquals(listOf(apeLyricCandidate), candidates(file("a.wv", LyricContainerFixtures.wavpackPcm(withLyrics))))
        assertEquals(listOf(apeLyricCandidate), candidates(file("a.ape", LyricContainerFixtures.monkeysAudio(withLyrics))))
        assertEquals(emptyList<LyricCandidate>(), candidates(file("b.wv", LyricContainerFixtures.wavpackPcm(without))))
        assertEquals(emptyList<LyricCandidate>(), candidates(file("b.ape", LyricContainerFixtures.monkeysAudio(without))))
        assertEquals(emptyList<LyricCandidate>(), candidates(file("c.wv", LyricContainerFixtures.wavpackPcm(null))))
    }

    /**
     * TA1 (what tested): INV-IV-2 output identity for the two null-extractor containers. For a
     * PCM `.wv` and an `.ape`, a file A with an APEv2 `Lyrics` tail and a file B identical but
     * for it are driven through the SCAN entry `extractMetadata`; asserts A equals B (the
     * scan neither reads nor reports the lyric), both carry no lyric candidates, and the result
     * is the same FFmpeg-fall-through shape the scan returned before the arm existed (no
     * fidelity probe is injected, so the universal fallback).
     *
     * TA2 (user-observable): carrying lyrics in the APE tag changes nothing the library scan
     * learns about a PCM WavPack or `.ape` file: the arm is play-time only.
     *
     * TA3 (semantics): preserves INV-IV-2 and Q16 "scan output unchanged — `.wv` PCM still
     * null -> FFmpeg fall-through, `.ape` still null": `dispatchByExtension` is untouched.
     */
    @Test
    fun ape_tail_arm_leaves_the_scan_output_unchanged() {
        val withLyrics = ape(LyricContainerFixtures.apeTextItem("Title", "T"), apeLyric("ape lyric"))
        val without = ape(LyricContainerFixtures.apeTextItem("Title", "T"))
        val rows = listOf(
            Triple("wv", "audio/x-wavpack", file("a.wv", LyricContainerFixtures.wavpackPcm(withLyrics)) to file("b.wv", LyricContainerFixtures.wavpackPcm(without))),
            Triple("ape", "audio/x-ape", file("a.ape", LyricContainerFixtures.monkeysAudio(withLyrics)) to file("b.ape", LyricContainerFixtures.monkeysAudio(without))),
        )
        for ((label, mime, files) in rows) {
            val a = scan(files.first, mime)
            val b = scan(files.second, mime)
            assertTrue("$label: the scan reports no lyric", a.lyricCandidates.isEmpty() && b.lyricCandidates.isEmpty())
            assertEquals("$label: identical scan output", b, a)
            assertEquals("$label: the FFmpeg fall-through shape", null to 0L, a.title to a.durationMs)
        }
    }

    /**
     * TA1 (what tested): the arm's TRIGGER is the null extractor, never "no candidates". (1)
     * A FLAC whose file TAIL carries an APEv2 `Lyrics` item (a tail its extractor never reads)
     * yields NO candidate: dispatch returned non-null, so the arm did not fire. (2) Open
     * counts, through a counting `ContentResolver`: a lyricless FLAC and a lyricless MP3 open
     * the file exactly as often as the same container carrying lyrics does (a firing arm would
     * add one open); an `.ape` file is opened exactly once (the arm's own open, the second-open
     * branch, there being no extractor).
     *
     * TA2 (user-observable): changing to a track that has no lyrics costs no extra file read
     * for the ordinary formats.
     *
     * TA3 (semantics): preserves Q16's trigger ("when `dispatchByExtension` returns NULL —
     * NEVER 'no candidates produced'").
     */
    @Test
    @Config(shadows = [OpenCountingResolverShadow::class])
    fun ape_tail_arm_fires_only_for_a_null_extractor() {
        val flacWithTail = file(
            "t.flac",
            LyricContainerFixtures.flac(listOf("TITLE=V")) + ape(apeLyric("ape lyric")),
        )
        assertEquals(emptyList<LyricCandidate>(), candidates(flacWithTail))

        fun opensOf(f: File): Int {
            OpenCountingResolverShadow.opens.set(0)
            candidates(f)
            return OpenCountingResolverShadow.opens.get()
        }
        val flacLyricless = file("l.flac", LyricContainerFixtures.flac(listOf("TITLE=V")))
        val flacLyrical = file("y.flac", LyricContainerFixtures.flac(listOf("TITLE=V", "LYRICS=l")))
        assertTrue("the FLAC extractor opens the file at least once", opensOf(flacLyrical) >= 1)
        assertEquals("lyricless FLAC: no arm open", opensOf(flacLyrical), opensOf(flacLyricless))

        val mp3Lyricless = file("l.mp3", LyricContainerFixtures.mp3(LyricContainerFixtures.id3(lyric = null), null))
        val mp3Lyrical = file("y.mp3", LyricContainerFixtures.mp3(LyricContainerFixtures.id3(lyric = "x"), null))
        assertTrue(opensOf(mp3Lyrical) >= 1)
        assertEquals("lyricless MP3: no arm open", opensOf(mp3Lyrical), opensOf(mp3Lyricless))

        val apeFile = file("o.ape", LyricContainerFixtures.monkeysAudio(ape(apeLyric("ape lyric"))))
        assertEquals("`.ape`: the arm's own open, once", 1, opensOf(apeFile))
    }

    /**
     * TA1 (what tested): HOSTILE TAILS on the two new containers, each through the real
     * sibling. A truncated footer (the last ten bytes of the tag cut), a tag whose footer
     * states a size larger than the file, and a tag of 65 items (one `Lyrics` among them) each
     * yield NO candidate, never an exception. The 65-item row is the INHERITED walker cap
     * (D-APE-CAP, P2: the walker rejects a tag over 64 items WHOLE); the 64-item row beside
     * it is the boundary pin: reached. The walker is not changed by this gate.
     *
     * TA2 (user-observable): a damaged or oversized APE tag on a PCM WavPack or `.ape` file
     * shows no lyrics and never crashes or hangs playback.
     *
     * TA3 (semantics): preserves Q16's hostile-tail rows and records D-APE-CAP by name: the
     * 64-item whole-tag cap is the walker's (shared with the scan), docketed, not changed.
     */
    @Test
    fun ape_tail_arm_hostile_tails_yield_nothing() {
        fun items(n: Int) = buildList<ByteArray> {
            repeat(n - 1) { add(LyricContainerFixtures.apeTextItem("K$it", "v$it")) }
            add(apeLyric("ape lyric"))
        }.toTypedArray()

        val good = LyricContainerFixtures.apeTail(lyric = "ape lyric")
        val tails = mapOf(
            "truncated footer" to good.copyOfRange(0, good.size - 10),
            "tag size past the file" to ape(apeLyric("ape lyric"), declaredTagSize = 1_000_000),
            "65 items (D-APE-CAP)" to ape(*items(65)),
        )
        val builders = listOf<Pair<String, (ByteArray) -> ByteArray>>(
            "wv" to { t -> LyricContainerFixtures.wavpackPcm(t) },
            "ape" to { t -> LyricContainerFixtures.monkeysAudio(t) },
        )
        for ((ext, build) in builders) {
            for ((label, tail) in tails) {
                assertEquals("$ext / $label", emptyList<LyricCandidate>(), candidates(file("h.$ext", build(tail))))
            }
            assertEquals("$ext / 64 items is the boundary", listOf(apeLyricCandidate), candidates(file("h.$ext", build(ape(*items(64))))))
        }
    }

    private fun namedFileInFreshFolder(name: String, bytes: ByteArray): File {
        val folder = File.createTempFile("g2dir", "").also { it.delete(); it.mkdirs() }
        return File(folder, name).also {
            it.writeBytes(bytes)
            created += it
            created += folder
        }
    }
}
