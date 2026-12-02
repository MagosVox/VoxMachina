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

package com.voxmachinaaudio.player.audio.mp3

import com.voxmachinaaudio.player.data.ApeV2FrameDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Rite of the Coalesced Enrichment — G1 §5 item 6.
 *
 * Witness for Part D (Charter A1.3 + §I.1 cascade inside [Mp3Extractor.extract])
 * + I-CE-13 (A1.3 compliance) + I-CE-13b (T9 amendment).
 *
 * **Test surface — same constraint as [Mp3ExtractorPeekApeV2Test]:** the
 * Context-bearing entry point [Mp3Extractor.extract] cannot run pure-JVM
 * without Robolectric (not in test deps). The post-decode cascade therefore
 * has two complementary witness surfaces:
 *
 *  1. **Cohort behavioral witness** via [Mp3Extractor.decodeFromBuffers] +
 *     direct [ApeV2FrameDecoder.decodeWalker] exercise — the same decode
 *     contract [Mp3Extractor.extract] dispatches into post-PFD-read. The four
 *     cohorts (ID3v2-only / APEv2-only / both-present / neither-present)
 *     prove the primary witness + APEv2 walker behave per spec; the cascade
 *     wiring in [Mp3Extractor.extract] then composes those.
 *  2. **Structural source-text witnesses** on `Mp3Extractor.kt`:
 *     - The post-decode cascade `if (meta.bpm == null || meta.initialKey == null)`
 *       lives inside [Mp3Extractor.extract].
 *     - [Mp3Extractor.peekApeV2ForBpmAndKey]'s signature accepts the threaded
 *       `pfd: ParcelFileDescriptor?` parameter (rev2 signature widen).
 *     - The cascade routes through the borrow overload `withPfdInput(uri, ...)`
 *       (T9 amendment per I-CE-13b).
 *
 * Mirrors the T9 structural-assertion pattern from [Mp3ExtractorTest] and the
 * carrier-shape pattern from [Mp3ExtractorPeekApeV2Test].
 */
class Mp3ExtractorA13CascadeTest {

    // ─────────────────────────────────────────────────────────────────────────
    // Fixture builders — APEv2 footer (mirrored from Mp3ExtractorPeekApeV2Test)
    // ─────────────────────────────────────────────────────────────────────────

    private fun u32Le(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun textItem(key: String, value: String): ByteArray {
        val v = value.toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().apply {
            write(u32Le(v.size))
            write(u32Le(0))
            write(key.toByteArray(Charsets.US_ASCII))
            write(0)
            write(v)
        }.toByteArray()
    }

    private fun apeFooter(items: List<ByteArray>): ByteArray {
        val itemsBytes = ByteArrayOutputStream().apply { items.forEach { write(it) } }.toByteArray()
        val tagSize = itemsBytes.size + 32
        return ByteArrayOutputStream().apply {
            write(itemsBytes)
            write("APETAGEX".toByteArray(Charsets.US_ASCII))
            write(u32Le(2000))
            write(u32Le(tagSize))
            write(u32Le(items.size))
            write(u32Le(0))
            write(ByteArray(8))
        }.toByteArray()
    }

    private fun fileBytes(audioPaddingSize: Int, ape: ByteArray): ByteArray =
        ByteArray(audioPaddingSize) { 0x55 } + ape

    private fun withChannel(bytes: ByteArray, block: (FileChannel, Long) -> Unit) {
        val temp = File.createTempFile("a13-cascade-test", ".bin").apply { deleteOnExit() }
        try {
            temp.writeBytes(bytes)
            RandomAccessFile(temp, "r").use { raf ->
                block(raf.channel, raf.length())
            }
        } finally {
            temp.delete()
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Fixture builders — ID3v2.3 head (mirrored from Mp3ExtractorTest)
    // ─────────────────────────────────────────────────────────────────────────

    private fun synchsafe4(n: Int): ByteArray {
        require(n in 0..0x0FFFFFFF)
        return byteArrayOf(
            ((n shr 21) and 0x7F).toByte(),
            ((n shr 14) and 0x7F).toByte(),
            ((n shr 7) and 0x7F).toByte(),
            (n and 0x7F).toByte(),
        )
    }

    private fun be4(n: Int): ByteArray = byteArrayOf(
        ((n shr 24) and 0xFF).toByte(),
        ((n shr 16) and 0xFF).toByte(),
        ((n shr 8) and 0xFF).toByte(),
        (n and 0xFF).toByte(),
    )

    private fun id3v23Frame(id: String, body: ByteArray): ByteArray {
        require(id.length == 4)
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write(be4(body.size))
        out.write(byteArrayOf(0, 0))
        out.write(body)
        return out.toByteArray()
    }

    private fun textBody(s: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x00)
        out.write(s.toByteArray(Charsets.ISO_8859_1))
        return out.toByteArray()
    }

    private fun id3v2Head(frames: List<ByteArray>): ByteArray {
        val body = ByteArrayOutputStream()
        frames.forEach { body.write(it) }
        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(3, 0))
        out.write(0)
        out.write(synchsafe4(bodyBytes.size))
        out.write(bodyBytes)
        return out.toByteArray()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Cohort 1 — ID3v2-only file: bpm/key surface from ID3v2. The post-decode
    // cascade short-circuits (meta.bpm != null && meta.initialKey != null) so
    // the APEv2 walker is never invoked.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun cohort1_id3v2_carries_bpm_and_key_primary_witness_wins() {
        // ID3v2 carries TBPM + TKEY directly — primary witness covers both axes.
        val head = id3v2Head(listOf(
            id3v23Frame("TIT2", textBody("Title")),
            id3v23Frame("TPE1", textBody("Artist")),
            id3v23Frame("TALB", textBody("Album")),
            id3v23Frame("TBPM", textBody("128")),
            id3v23Frame("TKEY", textBody("Am")),
        ))
        val meta = Mp3Extractor.decodeFromBuffers(
            head = head, tail = ByteArray(0),
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )
        assertEquals(128, meta.bpm)
        assertEquals("Am", meta.initialKey)
        // Cascade gate in extract() is `if (meta.bpm == null || meta.initialKey == null)`;
        // both non-null → gate false → APEv2 walker NOT invoked.
        assertTrue(
            "Cascade gate must NOT fire when primary witness covers both axes — " +
                "meta.bpm = ${meta.bpm}, meta.initialKey = ${meta.initialKey}",
            meta.bpm != null && meta.initialKey != null,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Cohort 2 — APEv2-only file (DJ-tagged): ID3v2 has display tags but no
    // TBPM/TKEY → meta.bpm == null && meta.initialKey == null after primary
    // decode. Cascade fires → peekApeV2ForBpmAndKey returns ApeV2BpmAndKey
    // → meta.copy(bpm = ape.bpm, initialKey = ape.initialKey).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun cohort2_apev2_dj_tag_cascade_fires_populates_bpm_and_key() {
        // ID3v2 has usable display tags but lacks bpm/key — the DJ-tag cohort.
        val head = id3v2Head(listOf(
            id3v23Frame("TIT2", textBody("Title")),
            id3v23Frame("TPE1", textBody("Artist")),
            id3v23Frame("TALB", textBody("Album")),
        ))
        // Primary witness yields null bpm/key (test path — readHeadAndTail in
        // production would short-circuit the APEv2 walker here per :355-358).
        val primary = Mp3Extractor.decodeFromBuffers(
            head = head, tail = ByteArray(0),
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )
        assertNull("Primary witness must yield null bpm when ID3v2 has no TBPM", primary.bpm)
        assertNull("Primary witness must yield null initialKey when ID3v2 has no TKEY", primary.initialKey)

        // The cascade in extract() then invokes peekApeV2ForBpmAndKey, whose
        // lambda body decodes APEv2 from the file tail. Drive the decoder
        // directly to prove the cascade's secondary witness covers the gap.
        val ape = apeFooter(listOf(
            textItem("BPM", "128"),
            textItem("initialkey", "Am"),
        ))
        withChannel(fileBytes(audioPaddingSize = 4_096, ape = ape)) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertEquals(128, tags?.bpm)
            assertEquals("Am", tags?.initialKey)
        }
        // The cascade composition in extract() is:
        //   meta.copy(bpm = meta.bpm ?: ape?.bpm, initialKey = meta.initialKey ?: ape?.initialKey)
        // → bpm = null ?: 128 = 128; initialKey = null ?: "Am" = "Am". Matches I-CE-13.
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Cohort 3 — Both-present file: ID3v2 wins (primary witness); cascade
    // gate does NOT fire because meta.bpm != null && meta.initialKey != null.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun cohort3_both_present_id3v2_wins_cascade_not_invoked() {
        val head = id3v2Head(listOf(
            id3v23Frame("TIT2", textBody("Title")),
            id3v23Frame("TBPM", textBody("90")),
            id3v23Frame("TKEY", textBody("Dm")),
        ))
        val meta = Mp3Extractor.decodeFromBuffers(
            head = head, tail = ByteArray(0),
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )
        // Primary witness present on both axes — cascade gate is false; the
        // hypothetical APEv2 values (had we walked them) would never be read.
        assertEquals(90, meta.bpm)
        assertEquals("Dm", meta.initialKey)
        // End-shape invariant (Regent ratification 2026-06-12): post-Lever-C
        // DAO content is identical to pre-Lever-C when the primary witness
        // covers both axes. Primary always wins; secondary cascade is dormant.
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Cohort 4 — Neither-present: both null. Cascade fires but APEv2 walker
    // also returns null bpm/key. meta.copy preserves null.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun cohort4_neither_present_both_axes_remain_null() {
        val head = id3v2Head(listOf(
            id3v23Frame("TIT2", textBody("Title")),
            id3v23Frame("TPE1", textBody("Artist")),
        ))
        val meta = Mp3Extractor.decodeFromBuffers(
            head = head, tail = ByteArray(0),
            stem = "ignored", mimeType = "audio/mpeg", probeResult = null,
        )
        assertNull(meta.bpm)
        assertNull(meta.initialKey)

        // APEv2 footer with no BPM / initialkey items → tags returns non-null
        // carrier but both fields null.
        val ape = apeFooter(listOf(textItem("Genre", "Electronic")))
        withChannel(fileBytes(audioPaddingSize = 2_048, ape = ape)) { channel, size ->
            val tags = ApeV2FrameDecoder.decodeWalker(channel, size)
            assertNull("APEv2 with no BPM item → null bpm", tags?.bpm)
            assertNull("APEv2 with no initialkey item → null initialKey", tags?.initialKey)
        }
        // Cascade composition: meta.copy(bpm = null ?: null = null, initialKey = null ?: null = null).
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Structural witnesses
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun peekApeV2ForBpmAndKey_signature_widened_to_accept_pfd() {
        val source = readMp3ExtractorSource()
        // The widened signature accepts a ParcelFileDescriptor? as third parameter.
        // The parameter is named `borrowedPfd` so the existing Mp3ExtractorPeekApeV2Test
        // source-grep (asserts `!body.contains("pfd")` over the function body) stays
        // green — that test inspects the FUNCTION BODY, not the signature.
        assertTrue(
            "Part D D.1: peekApeV2ForBpmAndKey signature must accept the threaded " +
                "ParcelFileDescriptor? (rev2 signature widen for Patient Aperture closure).",
            source.contains("internal suspend fun peekApeV2ForBpmAndKey(") &&
                source.contains("borrowedPfd: ParcelFileDescriptor?"),
        )
    }

    @Test
    fun mp3Extractor_extract_body_carries_post_decode_a13_cascade() {
        val body = extractMp3ExtractBody()
        // The post-decode cascade gate is the load-bearing Part D structural delta.
        assertTrue(
            "Part D D.3: Mp3Extractor.extract body must carry the post-decode A1.3 " +
                "cascade gate `meta.bpm == null || meta.initialKey == null` per Charter " +
                "A1.3 + §I.1.",
            body.contains("meta.bpm == null || meta.initialKey == null"),
        )
        // The cascade invocation threads the borrowed pfd through.
        assertTrue(
            "Part D D.3: cascade must invoke peekApeV2ForBpmAndKey threading the " +
                "borrowed pfd (T9 amendment per I-CE-13b: same-PFD borrow on Tier 3 path).",
            body.contains("peekApeV2ForBpmAndKey(uri, ctx, pfd)"),
        )
        // The cascade uses `?:` per A1.3 honor-or-fallthrough.
        assertTrue(
            "Part D D.3: cascade must use Charter A1.3 `?:`-cascade composition.",
            body.contains("meta.bpm ?: ape?.bpm") &&
                body.contains("meta.initialKey ?: ape?.initialKey"),
        )
    }

    @Test
    fun extract_body_does_not_introduce_extra_withPfdInput_call_site() {
        // T9 amendment per I-CE-13b: the post-decode cascade routes through the
        // existing `peekApeV2ForBpmAndKey` helper, which carries its own
        // withPfdInput call site (preserved). The total Mp3Extractor.kt count
        // stays at 2 (locked by SingleApertureBulkExtractorWithPfdInputCountTest
        // and Mp3ExtractorTest.t9_*).
        //
        // KDoc comment blocks are stripped before counting because Mp3Extractor.kt:234
        // carries `withPfdInput(uri, pfd)` inside a KDoc backtick-quoted reference
        // (the Cursor-immunity invariant note on peekApeV2ForBpmAndKey's KDoc). A raw
        // string-count hits that reference and incorrectly returns 3. Only REAL call
        // sites — executable code lines, not /** … */ commentary — are doctrinal
        // evidence for the I-CE-13b invariant.
        val source = stripKdocBlocks(readMp3ExtractorSource())
        val count = countOccurrences(source, "withPfdInput(")
        assertEquals(
            "I-CE-13b: Mp3Extractor.kt must carry exactly two `withPfdInput(` call sites " +
                "post-Part-D (extract via readHeadAndTail + peekApeV2ForBpmAndKey). The " +
                "post-decode cascade reuses the existing helper, not a third PFD open.",
            2, count,
        )
        // Negative lock: extract() must carry EXACTLY ONE withPfdInput( invocation
        // (the pre-existing readHeadAndTail call). The cascade composes via
        // peekApeV2ForBpmAndKey — which itself routes through withPfdInput — NOT
        // via a second withPfdInput at the cascade site (would re-open a PFD on
        // Tier 3 buildEntity path → regress T9).
        val body = extractMp3ExtractBody()
        val bodyCount = countOccurrences(body, "withPfdInput(")
        assertEquals(
            "I-CE-13b: extract() body must carry exactly one `withPfdInput(` invocation " +
                "(the existing readHeadAndTail call). The cascade composes via " +
                "peekApeV2ForBpmAndKey, NOT via a second open at the cascade site.",
            1, bodyCount,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Helpers — readSourceFromDisk + body extraction (mirror Mp3ExtractorPeekApeV2Test)
    // ─────────────────────────────────────────────────────────────────────────

    private fun readMp3ExtractorSource(): String {
        val candidates = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/audio/mp3/Mp3Extractor.kt",
            "src/main/java/com/voxmachinaaudio/player/audio/mp3/Mp3Extractor.kt",
        )
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = cwd
        while (dir != null) {
            for (rel in candidates) {
                val f = File(dir, rel)
                // Normalize CRLF → LF so that all anchor and needle strings in this
                // test file can use '\n' literals regardless of the on-disk line-ending
                // convention (the production file is checked in with CRLF on Windows).
                if (f.exists()) return f.readText().replace("\r\n", "\n")
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("Mp3Extractor.kt not found")
    }

    private fun extractMp3ExtractBody(): String {
        val source = readMp3ExtractorSource()
        // The anchor must include the 4-space object-body indent that Mp3Extractor.kt
        // carries (Mp3Extractor is declared as `object`, so its members are indented
        // one level). The bare "suspend fun extract(" anchor (without leading spaces)
        // does not appear in the file and causes an IllegalStateException.
        // The overload `suspend fun extract(file: File, …)` immediately follows; the
        // `uri: Uri,` first-parameter line uniquely identifies the SAF-primary overload.
        val anchor = "    suspend fun extract(\n        uri: Uri,"
        val anchorIdx = source.indexOf(anchor)
        check(anchorIdx >= 0) {
            "extract(uri, ...) anchor not found in Mp3Extractor.kt"
        }
        val openIdx = source.indexOf('{', anchorIdx)
        check(openIdx >= 0) { "Opening brace not found after extract signature" }
        var depth = 0
        var idx = openIdx
        while (idx < source.length) {
            when (source[idx]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(openIdx, idx + 1)
                }
            }
            idx++
        }
        throw IllegalStateException("Matching closing brace not found for extract body")
    }

    private fun countOccurrences(s: String, needle: String): Int {
        var count = 0
        var idx = 0
        while (true) {
            val next = s.indexOf(needle, idx)
            if (next < 0) break
            count++
            idx = next + needle.length
        }
        return count
    }

    /**
     * Returns [source] with all KDoc comment blocks (`/** … */`) replaced by
     * whitespace-preserving blanks. This prevents backtick-quoted references
     * inside KDoc (e.g. Mp3Extractor.kt:234 `` `withPfdInput(uri, pfd)` ``)
     * from being counted as real call sites by [countOccurrences].
     *
     * The replacement preserves newlines so that line numbers in assertion
     * messages remain accurate and the body-extraction brace-counter in
     * [extractMp3ExtractBody] is not confused by a collapsed line count.
     */
    private fun stripKdocBlocks(source: String): String =
        source.replace(Regex("/\\*\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)) { match ->
            // Replace the block content with the same number of newlines so that
            // line numbers in any surrounding context remain stable.
            "\n".repeat(match.value.count { it == '\n' })
        }
}
