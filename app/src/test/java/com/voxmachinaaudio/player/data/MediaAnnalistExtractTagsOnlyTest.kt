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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Tests for [MediaAnnalist.extractTagsOnly] — the walker-path text-only extraction
 * entry point (Rite of the Patient Witness — Edit 0, Rite of the Wider Witness
 * five-axis widening + narrow C-I14 carve-out).
 *
 * **Test surface:** [MediaAnnalist.extractTagsOnly] dispatches into format-native
 * extractors (Mp3Extractor, FlacExtractor, WavExtractor, etc.) whose entry points
 * are Context-bearing — they require `Context.contentResolver.openFileDescriptor`.
 * This class exercises the load-bearing carrier-assembly contract via two
 * complementary axes WITHOUT the Android framework:
 *
 *  1. **Pure-Kotlin carrier-shape assertions** on [TagWitnessResult] — locking the
 *     ten-field shape per C-I15 atomic-five-axis discipline. If a future Fabricator
 *     drops a field from the carrier, the per-format threading at extractTagsOnly's
 *     trailing `TagWitnessResult(...)` construction loses its target and these
 *     reflective assertions turn red.
 *  2. **Structural source-text assertions** on `MediaAnnalist.kt`'s extractTagsOnly
 *     body — locking (a) the per-format dispatch threads all ten fields through;
 *     (b) the C-I14 carve-out is MP3-only and bpm/initialKey-only; (c) the
 *     unsupported-extension `else` branch returns the empty [TagWitnessResult].
 *     Mirrors the T9 structural-assertion pattern from [com.voxmachinaaudio.player.audio.mp3.Mp3ExtractorTest].
 *
 * **Why structural assertions here (correction, Rite of the Sundered Pressing
 * Gate-1 P0-2 gate-close finding):** these carrier-shape and structural-text tests
 * stay Robolectric-free by design so they run at plain-JUnit speed (no framework
 * bootstrap) — NOT because Robolectric is unavailable. Robolectric IS a
 * `testImplementation` dependency (`app/build.gradle.kts`) and CAN reach the real
 * `extractTagsOnly` decode boundary (confirmed: `ContentResolver
 * .openFileDescriptor` resolves real `file://` URIs under Robolectric's default
 * shadow, no `ShadowContentResolver` registration needed). The real-invocation
 * proof — real FLAC bytes, on disk, decoded through the actual `extractTagsOnly`
 * dispatch — lives in the sibling
 * [MediaAnnalistExtractTagsOnlyRealInvocationTest] class in this same file
 * (`@RunWith(RobolectricTestRunner::class)`), added specifically to prove the
 * decode boundary is reached (not merely grepped) for the four Sundered Pressing
 * discriminator axes. This class's structural assertions remain valuable
 * independently: they catch a Fabricator regression at COMPILE-adjacent speed
 * (string search on `MediaAnnalist.kt`) across ALL ten fields and ALL ten format
 * branches, which the real-invocation test (necessarily scoped to one format,
 * FLAC) does not attempt to duplicate.
 *
 * Rite of the Wider Witness — C-I15 + C-I14. Rite of the Sundered Pressing — Gate 1.
 */
class MediaAnnalistExtractTagsOnlyTest {

    // ─────────────────────────────────────────────────────────────────────────
    // Carrier-shape contract (C-I15 atomic-five-axis discipline)
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `tag_witness_result_carries_exactly_nineteen_fields_per_C_I15_plus_sundered_marked_and_answered_witness`() {
        // Reflective inspection of TagWitnessResult's declared property fields.
        // If a future Fabricator drops a tag axis or adds one without filing a
        // C-I15 amendment, this assertion turns red and forces the doctrinal review.
        // Use Java reflection (kotlin-reflect is not on the test classpath);
        // filter Kotlin-property fields by ignoring compiler-emitted synthetics
        // (`$stable`, Companion-holders, etc.).
        //
        // Rite of the Sundered Pressing — Gate 1: widened 6 → 10 fields with the four
        // discriminator axes (albumMbid/albumMedia/albumVersion/albumCatalogNumber).
        // Rite of the Marked Pressing — Gate 1: widened 10 → 12 fields with two more
        // (albumBarcode/recordLabel).
        // Rite of the Answered Witness — Tier α Gate 2: widened 12 → 13 with `isrc`.
        // Rite of the Answered Witness — Tier β Gate 3: widened 13 → 19 with six more
        // (releaseDate/style/country/producer/engineer/mixer). This assertion is the
        // overdue doctrinal amendment reconciling the guard to those tiers, filed by the
        // Rite of the Undivided Claim G4 post-merge full-suite muster (the guard had been
        // left stale at 12 when the Answered Witness tiers widened the carrier).
        // Rite of the Kept Witness — G1: widened 19 → 21 with `codec` (not a tag axis: the
        // reader's codec name, which the Patient Witness writes back by cascade) and
        // `tagsRead` (false when no reader ran, so only the codec is written).
        val expected = setOf(
            "albumArtist", "genre", "composer", "compilation", "bpm", "initialKey",
            "albumMbid", "albumMedia", "albumVersion", "albumCatalogNumber",
            "albumBarcode", "recordLabel",
            "isrc",
            "releaseDate", "style", "country", "producer", "engineer", "mixer",
            "codec", "tagsRead",
        )
        val ignoredSynthetics = setOf("Companion", "\$stable", "CREATOR")
        val propertyFieldNames = TagWitnessResult::class.java.declaredFields
            .map { it.name }
            .filterNot { it.startsWith("$") || it in ignoredSynthetics }
            .toSet()
        assertEquals(
            "C-I15 + Sundered Pressing G1 + Marked Pressing G1 + Answered Witness Tier α/β: " +
                "TagWitnessResult must carry exactly nineteen tag axes (the original six + four " +
                "Sundered Pressing discriminators + two Marked Pressing fields + isrc + six " +
                "Answered Witness Tier β fields), plus the Kept Witness codec and tagsRead. Widening or " +
                "narrowing requires a doctrinal amendment.",
            expected,
            propertyFieldNames,
        )
    }

    @Test
    fun `tag_witness_result_default_constructor_yields_all_nulls`() {
        // Used by extractTagsOnly's unsupported-extension `else` branch — the empty
        // carrier is the documented degradation posture when no native decoder is
        // available for the file's extension.
        val empty = TagWitnessResult()
        assertNull(empty.albumArtist)
        assertNull(empty.genre)
        assertNull(empty.composer)
        assertNull(empty.compilation)
        assertNull(empty.bpm)
        assertNull(empty.initialKey)
        assertNull(empty.albumMbid)
        assertNull(empty.albumMedia)
        assertNull(empty.albumVersion)
        assertNull(empty.albumCatalogNumber)
        // Marked Pressing G1 + Answered Witness Tier α/β axes — same all-null degradation posture.
        assertNull(empty.albumBarcode)
        assertNull(empty.recordLabel)
        assertNull(empty.isrc)
        assertNull(empty.releaseDate)
        assertNull(empty.style)
        assertNull(empty.country)
        assertNull(empty.producer)
        assertNull(empty.engineer)
        assertNull(empty.mixer)
        // Kept Witness G1: the codec defaults null too (the cascade then keeps the stored one).
        assertNull(empty.codec)
        assertTrue("a default carrier is a reader-ran carrier", empty.tagsRead)
    }

    @Test
    fun `tag_witness_result_all_fields_nullable_with_null_defaults`() {
        // Per C-I15 + Folded Cadence append-at-tail discipline, every field is
        // nullable and defaults to null — preserves source compat for positional
        // callers across future widenings. This asserts the defaults are wired.
        val r = TagWitnessResult(albumArtist = "Vox")
        assertEquals("Vox", r.albumArtist)
        assertNull("Default-null preserves positional-caller source compat", r.genre)
        assertNull(r.composer)
        assertNull(r.compilation)
        assertNull(r.bpm)
        assertNull(r.initialKey)
        assertNull(r.albumMbid)
        assertNull(r.albumMedia)
        assertNull(r.albumVersion)
        assertNull(r.albumCatalogNumber)
    }

    @Test
    fun `tag_witness_result_atomic_ten_field_construction`() {
        // Rite of the Sundered Pressing — Gate 1 (10-field atomic write). Constructs
        // a TagWitnessResult with all ten axes populated simultaneously and asserts
        // every field round-trips — the atomic-write contract this carrier feeds
        // (SongDao.batchUpdateTagEnrichment's single @Transaction).
        val r = TagWitnessResult(
            albumArtist = "Gustavo Cerati",
            genre = "Rock en Español",
            composer = "Gustavo Cerati",
            compilation = false,
            bpm = 96,
            initialKey = "Em",
            albumMbid = "mb-release-id-123",
            albumMedia = "CD",
            albumVersion = "Deluxe Edition",
            albumCatalogNumber = "CAT-001",
        )
        assertEquals("Gustavo Cerati", r.albumArtist)
        assertEquals("Rock en Español", r.genre)
        assertEquals("Gustavo Cerati", r.composer)
        assertEquals(false, r.compilation)
        assertEquals(96, r.bpm)
        assertEquals("Em", r.initialKey)
        assertEquals("mb-release-id-123", r.albumMbid)
        assertEquals("CD", r.albumMedia)
        assertEquals("Deluxe Edition", r.albumVersion)
        assertEquals("CAT-001", r.albumCatalogNumber)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Structural source-text assertions on MediaAnnalist.kt's extractTagsOnly
    // body. Mirrors the T9-pattern from Mp3ExtractorTest (G5 post-audit L-P1).
    // ─────────────────────────────────────────────────────────────────────────

    private val source: String by lazy {
        val candidates = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/data/MediaAnnalist.kt",
            "../app/src/main/java/com/voxmachinaaudio/player/data/MediaAnnalist.kt",
        )
        val file = candidates.map { java.io.File(it) }.firstOrNull { it.isFile }
            ?: error(
                "Could not locate MediaAnnalist.kt at any of: " + candidates.joinToString(", "),
            )
        file.readText()
    }

    /**
     * Extract the body of `extractTagsOnly` from MediaAnnalist.kt for substring
     * assertions. Bounded by the function header and the next top-level function.
     */
    private val extractTagsOnlyBody: String by lazy {
        val start = source.indexOf("internal suspend fun extractTagsOnly(")
        require(start >= 0) { "extractTagsOnly declaration not found in MediaAnnalist.kt" }
        // Bound by the closing brace of the function. Scan forward through nested
        // braces until depth returns to zero after the opening `{`.
        var i = source.indexOf('{', start)
        require(i >= 0) { "extractTagsOnly opening brace not found" }
        var depth = 1
        i++
        while (i < source.length && depth > 0) {
            when (source[i]) {
                '{' -> depth++
                '}' -> depth--
            }
            i++
        }
        require(depth == 0) { "extractTagsOnly closing brace not found" }
        source.substring(start, i)
    }

    /**
     * Body of the shared private `dispatchByExtension` helper (Rite of the Inscribed Verse,
     * G2 (d)): the one per-extension `when` that [extractTagsOnly], `extractMetadata(Uri)`,
     * `extractPictureLocators` and `extractLyricCandidates` all delegate to. Bounded by brace
     * depth like [extractTagsOnlyBody].
     */
    private val dispatchHelperBody: String by lazy {
        val start = source.indexOf("private suspend fun dispatchByExtension(")
        require(start >= 0) { "dispatchByExtension declaration not found in MediaAnnalist.kt" }
        var i = source.indexOf("= when (ext) {", start)
        require(i >= 0) { "dispatchByExtension when-expression not found" }
        i = source.indexOf('{', i)
        var depth = 1
        i++
        while (i < source.length && depth > 0) {
            when (source[i]) {
                '{' -> depth++
                '}' -> depth--
            }
            i++
        }
        require(depth == 0) { "dispatchByExtension closing brace not found" }
        source.substring(start, i)
    }

    @Test
    fun `extract_tags_only_dispatch_threads_all_six_fields_into_carrier`() {
        // C-I15: the trailing TagWitnessResult(...) construction MUST carry all six
        // tag axes from the dispatch's TrackMetadata local. A Fabricator that drops
        // a field at this seam silently regresses Wider Witness atomic-write discipline.
        val body = extractTagsOnlyBody
        assertTrue(
            "extractTagsOnly must thread albumArtist into TagWitnessResult",
            body.contains("albumArtist = metadata.albumArtist"),
        )
        assertTrue(
            "extractTagsOnly must thread genre into TagWitnessResult",
            body.contains("genre = metadata.genre"),
        )
        assertTrue(
            "extractTagsOnly must thread composer into TagWitnessResult",
            body.contains("composer = metadata.composer"),
        )
        assertTrue(
            "extractTagsOnly must thread compilation into TagWitnessResult",
            body.contains("compilation = metadata.compilation"),
        )
        assertTrue(
            "extractTagsOnly must thread bpm (post-carve-out local) into TagWitnessResult",
            body.contains("bpm = bpm"),
        )
        assertTrue(
            "extractTagsOnly must thread initialKey (post-carve-out local) into TagWitnessResult",
            body.contains("initialKey = initialKey"),
        )
    }

    @Test
    fun `extract_tags_only_dispatch_threads_all_four_discriminator_fields_into_carrier`() {
        // Rite of the Sundered Pressing — Gate 1. Same structural-witness discipline
        // as the six pre-existing axes: a Fabricator dropping a field at this seam
        // silently regresses the discriminator-cascade atomic-write contract.
        val body = extractTagsOnlyBody
        assertTrue(
            "extractTagsOnly must thread albumMbid into TagWitnessResult",
            body.contains("albumMbid = metadata.albumMbid"),
        )
        assertTrue(
            "extractTagsOnly must thread albumMedia into TagWitnessResult",
            body.contains("albumMedia = metadata.albumMedia"),
        )
        assertTrue(
            "extractTagsOnly must thread albumVersion into TagWitnessResult",
            body.contains("albumVersion = metadata.albumVersion"),
        )
        assertTrue(
            "extractTagsOnly must thread albumCatalogNumber into TagWitnessResult",
            body.contains("albumCatalogNumber = metadata.albumCatalogNumber"),
        )
    }

    @Test
    fun `c_i14_carve_out_is_mp3_only_and_bpm_initialkey_only`() {
        // C-I14 + C-I14a: the walker-path secondary-fill must be gated on
        // `ext == "mp3"` AND `(bpm == null || initialKey == null)`. No other
        // extractor and no other field may receive this treatment without a
        // doctrinal amendment. The carve-out's gate predicate is the single
        // structural witness that the carve-out's scope is preserved.
        val body = extractTagsOnlyBody
        assertTrue(
            "C-I14: carve-out must be gated on ext == \"mp3\"",
            body.contains("ext == \"mp3\""),
        )
        assertTrue(
            "C-I14: carve-out gate must check bpm == null || initialKey == null",
            body.contains("bpm == null") && body.contains("initialKey == null"),
        )
        assertTrue(
            "C-I14: carve-out must invoke peekApeV2ForBpmAndKey (the named narrow helper)",
            body.contains("peekApeV2ForBpmAndKey"),
        )
        // Negative: the carve-out body must NOT consult APEv2 for genre/composer/
        // compilation. Per C-I14a the helper returns only bpm/initialKey — any
        // attempt to read `ape?.genre` etc. here would fail compile (the carrier
        // has no such field), but the source-text negative assertion catches it
        // even before the compiler does.
        val carveOutIdx = body.indexOf("ext == \"mp3\"")
        require(carveOutIdx >= 0) { "carve-out gate not found" }
        // Look at the ~600 chars following the gate — the carve-out block.
        val carveOutBlock = body.substring(
            carveOutIdx,
            (carveOutIdx + 600).coerceAtMost(body.length),
        )
        assertTrue(
            "C-I14a: carve-out block must not consult APEv2 for genre",
            !carveOutBlock.contains("ape?.genre") && !carveOutBlock.contains("ape.genre"),
        )
        assertTrue(
            "C-I14a: carve-out block must not consult APEv2 for composer",
            !carveOutBlock.contains("ape?.composer") && !carveOutBlock.contains("ape.composer"),
        )
        assertTrue(
            "C-I14a: carve-out block must not consult APEv2 for compilation",
            !carveOutBlock.contains("ape?.compilation") && !carveOutBlock.contains("ape.compilation"),
        )
    }

    /**
     * TA1 (what tested): reads MediaAnnalist.kt's source and asserts `extractTagsOnly`
     * delegates its dispatch to `dispatchByExtension` and short-circuits a null result via
     * `?: return TagWitnessResult()`, and that the helper's `when` ends in `else -> null`.
     * (Re-pointed at the shared helper by Rite of the Inscribed Verse G2 (d); the `else`
     * arm moved with the `when`.)
     *
     * TA2 (user-observable): a file with an unsupported extension, or a WavPack PCM file,
     * is skipped by tag enrichment (left un-enriched) rather than crashing the pass or being
     * routed through the fidelity probe.
     *
     * TA3 (semantics): preserves the Patient Witness / Wider Witness `extractTagsOnly`
     * contract (text-only; unsupported -> empty carrier) across the dispatch consolidation
     * ordered by campaign G2 (d) "one shared private `when (ext)` helper".
     */
    @Test
    fun `unsupported_extension_returns_empty_tag_witness_result`() {
        val body = extractTagsOnlyBody
        assertTrue(
            "extractTagsOnly must delegate to the shared dispatchByExtension helper",
            body.contains("dispatchByExtension("),
        )
        // Rite of the Kept Witness — G1 (F2, C4): the short-circuit yields a no-reader carrier
        // (`tagsRead = false`): empty, or for `.wma`/`.mka`/`.webm`, holding only the FFmpeg
        // codec name.
        assertTrue(
            "extractTagsOnly must short-circuit via ?: return, to a no-reader carrier",
            body.contains("?: return if (needsFfmpegCodecWitness(displayName))") &&
                body.contains("TagWitnessResult(codec = ffmpegCodecName(uri, mimeType), tagsRead = false)") &&
                body.contains("TagWitnessResult(tagsRead = false)"),
        )
        assertTrue(
            "dispatchByExtension's else arm must yield null (the Elvis short-circuit feeds it)",
            dispatchHelperBody.contains("else") && dispatchHelperBody.contains("-> null"),
        )
    }

    /**
     * TA1 (what tested): reads MediaAnnalist.kt's source and asserts the shared
     * `dispatchByExtension` `when` contains all ten extension branches (dsf, dff, wv, flac,
     * ogg/oga, opus, mp3, wav, aif/aiff, m4a/mp4/aac), and that `extractTagsOnly` itself no
     * longer carries a `when (ext)`. (Re-pointed from the `extractTagsOnly` body to the shared
     * helper by Rite of the Inscribed Verse G2 (d).)
     *
     * TA2 (user-observable): every supported audio format keeps having its tags enriched; a
     * dropped branch would silently leave that format's files un-enriched.
     *
     * TA3 (semantics): preserves the Wider Witness campaign's dispatch-branch set (extension
     * alias parity) in the one place it now lives; campaign G2 (d) (a fifth copy is the sprawl).
     */
    @Test
    fun `dispatch_when_covers_all_ten_supported_extension_branches`() {
        val body = dispatchHelperBody
        val requiredBranches = listOf(
            "\"dsf\"", "\"dff\"", "\"wv\"", "\"flac\"",
            "\"ogg\", \"oga\"", "\"opus\"", "\"mp3\"", "\"wav\"",
            "\"aif\", \"aiff\"", "\"m4a\", \"mp4\", \"aac\"",
        )
        for (branch in requiredBranches) {
            assertTrue(
                "dispatchByExtension `when` must contain branch: $branch",
                body.contains(branch),
            )
        }
        assertTrue(
            "extractTagsOnly must route through the helper, not carry another copy of the when",
            !extractTagsOnlyBody.contains("when (ext)"),
        )
    }
}

/**
 * Real-invocation proof for [MediaAnnalist.extractTagsOnly] — Rite of the Sundered
 * Pressing — Gate 1 (P0-2, Logis gate-close finding).
 *
 * **Why a separate Robolectric class:** [MediaAnnalistExtractTagsOnlyTest] above
 * documents (in its own KDoc, predating this addition) that `extractTagsOnly`
 * dispatches into Context-bearing extractor entry points requiring
 * `Context.contentResolver.openFileDescriptor`, and that reaching them needs
 * Robolectric. That KDoc's claim that Robolectric is "not in test deps" was
 * INCORRECT as of this gate — `org.robolectric:robolectric:4.13` is a
 * `testImplementation` dependency (`app/build.gradle.kts`), and
 * `ContentResolver.openFileDescriptor` DOES resolve real `file://` URIs under
 * Robolectric's default shadow (confirmed via spike: `RuntimeEnvironment
 * .getApplication().contentResolver.openFileDescriptor(Uri.fromFile(realFile), "r")`
 * returns a real, non-null [android.os.ParcelFileDescriptor] backed by the actual
 * file on disk — no `ShadowContentResolver` registration required for `file://`
 * URIs). This class reaches the REAL decode boundary: real FLAC bytes, on disk,
 * opened through the real (Robolectric-shadowed) `ContentResolver`, decoded by the
 * real [com.voxmachinaaudio.player.audio.flac.FlacExtractor] →
 * [VorbisCommentDecoder] → [com.voxmachinaaudio.player.data.extractors.WitnessOverlayMerger]
 * chain, landing in a real [TagWitnessResult] via the real `extractTagsOnly` dispatch.
 *
 * Kept as a separate `@RunWith(RobolectricTestRunner::class)` class (rather than
 * annotating the whole file) so the pure-Kotlin carrier-shape and structural-text
 * tests above keep their fast no-bootstrap JVM execution; only the tests that
 * genuinely need the Android framework pay the Robolectric startup cost.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MediaAnnalistExtractTagsOnlyRealInvocationTest {

    // ─────────────────────────────────────────────────────────────────────────
    // FLAC fixture builder (mirrors FlacMetadataBlockWalkerTest's FlacBuilder)
    // ─────────────────────────────────────────────────────────────────────────

    private fun leU32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun beU24(n: Int): ByteArray =
        byteArrayOf(((n shr 16) and 0xFF).toByte(), ((n shr 8) and 0xFF).toByte(), (n and 0xFF).toByte())

    /** Minimal 34-byte STREAMINFO body — fixed valid audio properties, not under test here. */
    private fun encodeStreamInfo(): ByteArray {
        val b = ByteArray(34)
        val sr = 44_100L
        val ch = 1L // channels-1 (2 channels)
        val bm1 = 15L // bitsPerSample-1 (16 bits)
        val totalSamples = 44_100L
        b[10] = ((sr shr 12) and 0xFF).toByte()
        b[11] = ((sr shr 4) and 0xFF).toByte()
        b[12] = (((sr and 0x0F) shl 4) or (ch shl 1) or (bm1 shr 4)).toByte()
        b[13] = (((bm1 and 0x0F) shl 4) or (totalSamples shr 32)).toByte()
        b[14] = ((totalSamples shr 24) and 0xFF).toByte()
        b[15] = ((totalSamples shr 16) and 0xFF).toByte()
        b[16] = ((totalSamples shr 8) and 0xFF).toByte()
        b[17] = (totalSamples and 0xFF).toByte()
        return b
    }

    private fun buildVorbisCommentBody(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "test-encoder".toByteArray(Charsets.UTF_8)
        out.write(leU32(vendor.size))
        out.write(vendor)
        out.write(leU32(entries.size))
        for (e in entries) {
            val eb = e.toByteArray(Charsets.UTF_8)
            out.write(leU32(eb.size))
            out.write(eb)
        }
        return out.toByteArray()
    }

    /** Build a real on-disk FLAC file: STREAMINFO + VORBIS_COMMENT (last block), magic `fLaC`. */
    private fun buildFlacFile(vararg vorbisEntries: String): File {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.US_ASCII))
        // STREAMINFO block (type 0), not last.
        val si = encodeStreamInfo()
        out.write(0x00) // isLast=0, type=0
        out.write(beU24(si.size))
        out.write(si)
        // VORBIS_COMMENT block (type 4), last block.
        val vc = buildVorbisCommentBody(*vorbisEntries)
        out.write(0x80 or 4) // isLast=1, type=4
        out.write(beU24(vc.size))
        out.write(vc)

        val f = File.createTempFile("sundered-pressing-fixture", ".flac")
        f.writeBytes(out.toByteArray())
        return f
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Real-invocation tests
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `extractTagsOnly on a real FLAC file carries the four discriminator tags through to TagWitnessResult`() {
        val file = buildFlacFile(
            "TITLE=Bocanada",
            "ARTIST=Gustavo Cerati",
            "MUSICBRAINZ_ALBUMID=mb-release-real-invocation-1",
            "MEDIA=Vinyl",
            "VERSION=Deluxe Edition",
            "CATALOGNUMBER=CAT-REAL-001",
        )
        try {
            val ctx = RuntimeEnvironment.getApplication()
            val annalist = MediaAnnalist(context = ctx)
            val uri = Uri.fromFile(file)

            val result = runBlocking {
                annalist.extractTagsOnly(uri, file.name, "audio/flac")
            }

            assertEquals(
                "Real FLAC decode must surface albumMbid through the full " +
                    "FlacExtractor -> VorbisCommentDecoder -> WitnessOverlayMerger -> " +
                    "extractTagsOnly chain",
                "mb-release-real-invocation-1",
                result.albumMbid,
            )
            assertEquals("Vinyl", result.albumMedia)
            assertEquals("Deluxe Edition", result.albumVersion)
            assertEquals("CAT-REAL-001", result.albumCatalogNumber)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `extractTagsOnly on a real FLAC file with no discriminator tags yields all four null`() {
        val file = buildFlacFile("TITLE=Untitled", "ARTIST=Unknown")
        try {
            val ctx = RuntimeEnvironment.getApplication()
            val annalist = MediaAnnalist(context = ctx)
            val uri = Uri.fromFile(file)

            val result = runBlocking {
                annalist.extractTagsOnly(uri, file.name, "audio/flac")
            }

            assertNull(result.albumMbid)
            assertNull(result.albumMedia)
            assertNull(result.albumVersion)
            assertNull(result.albumCatalogNumber)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `extractTagsOnly on a real FLAC file surfaces SUBTITLE alias for albumVersion`() {
        // Cascade-table alias coverage at the real-invocation boundary: SUBTITLE is
        // the VERSION alias per the discriminator cascade table.
        val file = buildFlacFile("TITLE=X", "SUBTITLE=Remastered 2020")
        try {
            val ctx = RuntimeEnvironment.getApplication()
            val annalist = MediaAnnalist(context = ctx)
            val uri = Uri.fromFile(file)

            val result = runBlocking {
                annalist.extractTagsOnly(uri, file.name, "audio/flac")
            }

            assertEquals("Remastered 2020", result.albumVersion)
        } finally {
            file.delete()
        }
    }
}
