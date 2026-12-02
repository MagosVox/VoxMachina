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
import org.junit.Assert.assertNotNull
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
 * Tests for [Mp3Extractor.peekApeV2ForBpmAndKey] — the C-I14 walker-path
 * secondary-fill carve-out helper (Rite of the Wider Witness).
 *
 * **Test surface:** the Context-bearing entry point [Mp3Extractor.peekApeV2ForBpmAndKey]
 * routes through [com.voxmachinaaudio.player.data.extractors.withPfdInput], which
 * requires `Context.contentResolver.openFileDescriptor(uri, "r")` and therefore an
 * Android framework (Robolectric — not in test deps). These tests exercise the
 * helper's load-bearing inner contract — that the lambda body decodes APEv2 via
 * [ApeV2FrameDecoder.decodeWalker] on a real channel and lifts ONLY `bpm` +
 * `initialKey` into the result. This mirrors the test pattern established by
 * [Mp3ExtractorTest] for the same Context-bearing constraint.
 *
 * **Coverage strategy:**
 *  - Drive [ApeV2FrameDecoder.decodeWalker] directly with hand-rolled APEv2 byte
 *    fixtures on real temp-file channels (the `withChannel` pattern from
 *    [com.voxmachinaaudio.player.data.ApeV2FrameDecoderWalkerTest]).
 *  - Construct [Mp3Extractor.ApeV2BpmAndKey] from the decoder result exactly as the
 *    helper does (`ApeV2BpmAndKey(bpm = tags.bpm, initialKey = tags.initialKey)`)
 *    to lock the carrier's two-field contract.
 *  - Structural source-text assertions on `Mp3Extractor.kt` lock C-I14a (the helper
 *    constructs `ApeV2BpmAndKey` from ONLY `tags.bpm` and `tags.initialKey` — no
 *    other field is read from the decoded `ApeV2Tags`).
 *
 * Rite of the Wider Witness — C-I14 + C-I14a.
 */
class Mp3ExtractorPeekApeV2Test {

    // ─────────────────────────────────────────────────────────────────────────
    // Fixture builders (mirrored from ApeV2FrameDecoderWalkerTest)
    // ─────────────────────────────────────────────────────────────────────────

    private fun u32Le(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun textItem(key: String, value: String): ByteArray {
        val v = value.toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().apply {
            write(u32Le(v.size))
            write(u32Le(0)) // text type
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
        val temp = File.createTempFile("apev2-peek-test", ".bin").apply { deleteOnExit() }
        try {
            temp.writeBytes(bytes)
            RandomAccessFile(temp, "r").use { raf ->
                block(raf.channel, raf.length())
            }
        } finally {
            temp.delete()
        }
    }

    /**
     * Mirror of the helper's lambda body. Lifts the decoder result into the
     * carrier identically to [Mp3Extractor.peekApeV2ForBpmAndKey]'s inner block,
     * so the tests assert the same contract the helper enforces post-PFD-open.
     */
    private fun peekFromChannel(channel: FileChannel, fileSize: Long): Mp3Extractor.ApeV2BpmAndKey? {
        val tags = try {
            ApeV2FrameDecoder.decodeWalker(channel, fileSize)
        } catch (_: Throwable) {
            return null
        } ?: return null
        return Mp3Extractor.ApeV2BpmAndKey(bpm = tags.bpm, initialKey = tags.initialKey)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Sub-case 1 — APEv2 carries bpm only → carrier reports bpm, null initialKey
    // (cohort: MP3 with ID3v2 display tags + APEv2 bpm — helper returns the bpm).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `apev2_with_bpm_only_yields_bpm_field_and_null_initial_key`() {
        val ape = apeFooter(
            listOf(
                textItem("Title", "Echoes"),
                textItem("Artist", "Vox"),
                textItem("BPM", "128"),
            )
        )
        withChannel(fileBytes(audioPaddingSize = 4_096, ape = ape)) { channel, size ->
            val result = peekFromChannel(channel, size)
            assertNotNull("Helper must return a non-null carrier when APEv2 carries bpm", result)
            assertEquals(128, result!!.bpm)
            assertNull(result.initialKey)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Sub-case 2 — helper returns APEv2 values regardless of caller-side
    // primary-wins guard. The "primary wins" semantics live at the caller
    // (extractTagsOnly's `if (bpm == null) bpm = ape?.bpm`); the helper itself
    // is unconditional. This test locks the helper's caller-agnostic contract:
    // it does NOT take the primary value as input and does NOT short-circuit.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `helper_is_unconditional_caller_guards_primary_wins_semantics`() {
        // APEv2 carries bpm=128 + key="Am". The helper returns BOTH; the caller
        // (extractTagsOnly) applies the `if (bpm == null) bpm = ape?.bpm` guard
        // to preserve primary-wins precedence. This test asserts the helper
        // never knows about the primary value — it always returns what APEv2
        // carries.
        val ape = apeFooter(
            listOf(
                textItem("BPM", "128"),
                textItem("initialkey", "Am"),
            )
        )
        withChannel(fileBytes(audioPaddingSize = 2_048, ape = ape)) { channel, size ->
            val result = peekFromChannel(channel, size)
            assertNotNull(result)
            assertEquals(128, result!!.bpm)
            assertEquals("Am", result.initialKey)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Sub-case 3 — APEv2 carries initialkey only → carrier reports key, null bpm
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `apev2_with_initial_key_only_yields_key_and_null_bpm`() {
        val ape = apeFooter(
            listOf(
                textItem("Title", "Solstice"),
                textItem("initialkey", "Am"),
            )
        )
        withChannel(fileBytes(audioPaddingSize = 1_024, ape = ape)) { channel, size ->
            val result = peekFromChannel(channel, size)
            assertNotNull(result)
            assertNull(result!!.bpm)
            assertEquals("Am", result.initialKey)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Sub-case 4 — APEv2 with bpm only and NO ID3v2 (no display tags) — the
    // helper does not care about ID3v2; it always reads from the file tail.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `apev2_bpm_only_no_display_tags_still_decodes`() {
        val ape = apeFooter(listOf(textItem("BPM", "120")))
        withChannel(fileBytes(audioPaddingSize = 512, ape = ape)) { channel, size ->
            val result = peekFromChannel(channel, size)
            assertNotNull(result)
            assertEquals(120, result!!.bpm)
            assertNull(result.initialKey)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Sub-case 5 (C-I14a STRUCTURAL-BOUND PROOF) — APEv2 carries ONLY genre.
    // Helper MUST NOT leak genre back to the caller. The carrier has only two
    // fields (`bpm`, `initialKey`); even when APEv2 carries genre/composer/
    // compilation, those values are dropped on the floor.
    //
    // This is the load-bearing carve-out scope test. If a future Fabricator
    // widens the helper or the carrier to read additional fields without filing
    // a doctrinal amendment per C-I14a, this test turns red.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `c_i14a_helper_does_NOT_leak_genre_composer_compilation_from_apev2`() {
        val ape = apeFooter(
            listOf(
                textItem("Genre", "Electronic"),
                textItem("Composer", "Thomas Bangalter"),
                textItem("Compilation", "1"),
                // Deliberately NO bpm / initialkey items.
            )
        )
        withChannel(fileBytes(audioPaddingSize = 4_096, ape = ape)) { channel, size ->
            val result = peekFromChannel(channel, size)
            assertNotNull(
                "Decoder still returns a carrier even when bpm/key absent — both fields null",
                result,
            )
            assertNull("C-I14a: bpm must be null when APEv2 has no BPM item", result!!.bpm)
            assertNull("C-I14a: initialKey must be null when APEv2 has no key item", result.initialKey)
            // Structural assertion: the carrier carries EXACTLY {bpm, initialKey}
            // as Kotlin-declared properties. Any future widening of `ApeV2BpmAndKey`
            // adds a property and turns this assertion red, forcing the C-I14a
            // doctrinal review. Use Java reflection (kotlin-reflect is not on
            // the test classpath); filter Kotlin-property fields by name set,
            // ignoring compiler-emitted synthetics like `$stable` / Companion
            // holders.
            val knownPropertyNames = setOf("bpm", "initialKey")
            val ignoredSynthetics = setOf("Companion", "\$stable", "CREATOR")
            val propertyFieldNames = Mp3Extractor.ApeV2BpmAndKey::class.java.declaredFields
                .map { it.name }
                .filterNot { it.startsWith("$") || it in ignoredSynthetics }
                .toSet()
            assertEquals(
                "C-I14a: ApeV2BpmAndKey must carry exactly the two declared properties " +
                    "{bpm, initialKey}. Widening requires doctrinal amendment per C-I14a — " +
                    "see Rite of the Wider Witness.",
                knownPropertyNames,
                propertyFieldNames,
            )
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Sub-case 6 — file-channel size discipline. The helper uses `channel.size()`
    // not `pfd.statSize`. This sub-case proves that on a real on-disk file the
    // channel reports the actual byte length (not -1L as SAF content:// URIs do
    // for `pfd.statSize`). The helper's lambda binds `_, channel, _` and uses
    // `channel.size()` explicitly — see [Mp3Extractor.peekApeV2ForBpmAndKey].
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `channel_size_reports_actual_file_length_not_statSize`() {
        val ape = apeFooter(listOf(textItem("BPM", "140")))
        val payload = fileBytes(audioPaddingSize = 2_048, ape = ape)
        withChannel(payload) { channel, sizeFromRaf ->
            // RandomAccessFile.length() and FileChannel.size() agree on real files.
            // SAF content:// pfd.statSize would return -1L here, which is why the
            // helper deliberately uses channel.size() instead of the lambda's
            // third Long parameter (pfd.statSize).
            assertEquals(payload.size.toLong(), channel.size())
            assertEquals(payload.size.toLong(), sizeFromRaf)
            assertTrue("Real-file channel.size() must be > 0", channel.size() > 0L)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Sub-case 6b — C-I14 SAF-discipline structural-bound proof. Locks
    // `channel.size()` over the lambda's `pfd.statSize` third-parameter. A
    // future Fabricator swap would silently return -1L on SAF content:// URIs
    // and break the helper. Logis second-round Veritas P1 closure.
    //
    // Mirrors the structural source-text pattern established by [Mp3ExtractorTest.t9_*]
    // (Honored Witnesses G5) — disk-read of Mp3Extractor.kt + body extraction +
    // string-contains assertions. Robolectric-free.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `peekApeV2ForBpmAndKey_body_uses_channel_size_not_pfd_statSize_per_C_I14_SAF_discipline`() {
        val source = readMp3ExtractorSource()
        val body = extractPeekApeV2ForBpmAndKeyBody(source)

        // Positive lock: helper MUST use channel.size().
        assertTrue(
            "C-I14 SAF-discipline: peekApeV2ForBpmAndKey body must contain `channel.size()` " +
                "— the load-bearing call that yields the actual byte length on real files. " +
                "SAF content:// pfd.statSize would return -1L and break the helper.",
            body.contains("channel.size()"),
        )

        // Negative lock: the lambda's third Long parameter is destructured as `_`
        // in the current implementation. A future swap to `pfd.statSize` (or any
        // identifier-named third parameter) would re-introduce the SAF -1L bug.
        assertFalse(
            "C-I14 SAF-discipline: peekApeV2ForBpmAndKey body must NOT reference `pfd` — " +
                "the third lambda parameter is destructured as `_` precisely so the body " +
                "cannot accidentally consume `pfd.statSize` (returns -1L on SAF URIs).",
            body.contains("pfd"),
        )
        assertFalse(
            "C-I14 SAF-discipline: peekApeV2ForBpmAndKey body must NOT contain `statSize` — " +
                "the helper deliberately reads file length via `channel.size()` instead.",
            body.contains("statSize"),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Sub-case 7 — throwable-wrap. Corrupted APEv2 footer (random bytes where
    // the footer should be) → helper returns null cleanly (does not throw).
    // The helper's `catch (_: Throwable) { null }` wraps the decoder call.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `corrupted_apev2_footer_returns_null_cleanly`() {
        // No APEv2 magic at the file tail — just audio padding bytes.
        val payload = ByteArray(8_192) { 0x55 }
        withChannel(payload) { channel, size ->
            val result = peekFromChannel(channel, size)
            assertNull(
                "Helper must return null cleanly when no APEv2 footer is present",
                result,
            )
        }
    }

    @Test
    fun `tail_bytes_resembling_apev2_magic_but_malformed_returns_null_cleanly`() {
        // Place "APETAGEX" magic at the tail but with garbage size/items fields —
        // the walker should reject the malformed footer and return null without
        // throwing. The helper's throwable-wrap is the safety net.
        val magic = "APETAGEX".toByteArray(Charsets.US_ASCII)
        val garbage = ByteArray(24) { 0xFF.toByte() } // size/items/flags all 0xFF
        val payload = ByteArray(4_096) { 0x55 } + magic + garbage
        withChannel(payload) { channel, size ->
            val result = peekFromChannel(channel, size)
            assertNull(
                "Malformed APEv2 footer must yield null without throwing",
                result,
            )
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Helpers for the C-I14 SAF-discipline source-text assertion (sub-case 6b).
    // Mirrors the readSourceFromDisk / extract pattern in [Mp3ExtractorTest]
    // (Honored Witnesses G5 T9).
    // ─────────────────────────────────────────────────────────────────────────

    private fun readMp3ExtractorSource(): String {
        val candidates = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/audio/mp3/Mp3Extractor.kt",
            "src/main/java/com/voxmachinaaudio/player/audio/mp3/Mp3Extractor.kt",
        )
        for (rel in candidates) {
            val f = File(rel)
            if (f.exists()) return f.readText()
        }
        throw IllegalStateException("Mp3Extractor.kt not found for C-I14 SAF-discipline assertion")
    }

    /**
     * Extract the body of `peekApeV2ForBpmAndKey` for structural inspection.
     * Locates the function signature anchor then slices from the first `{`
     * (the `ctx.withPfdInput(...) { ... }` lambda block is the function body
     * expression — an expression-bodied `=` function whose RHS is the lambda)
     * to the matching `}` via brace counting.
     */
    private fun extractPeekApeV2ForBpmAndKeyBody(source: String): String {
        val anchor = "internal suspend fun peekApeV2ForBpmAndKey("
        val anchorIdx = source.indexOf(anchor)
        check(anchorIdx >= 0) {
            "peekApeV2ForBpmAndKey signature anchor not found in Mp3Extractor.kt"
        }
        // Find the first `{` after the signature — this opens the lambda body
        // that constitutes the entire function (expression-bodied `=` form).
        val openIdx = source.indexOf('{', anchorIdx)
        check(openIdx >= 0) { "Opening brace not found after peekApeV2ForBpmAndKey signature" }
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
        throw IllegalStateException("Matching closing brace not found for peekApeV2ForBpmAndKey body")
    }
}
