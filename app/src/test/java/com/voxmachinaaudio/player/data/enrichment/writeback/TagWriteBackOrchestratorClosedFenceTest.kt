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

package com.voxmachinaaudio.player.data.enrichment.writeback

import com.voxmachinaaudio.player.audio.tagworker.TaglibTagKind
import com.voxmachinaaudio.player.data.db.SongEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two fences (Rite of the Closed Fence G1, reshaped by the Rite of the Whole Fence,
 * `memory/completed/campaign_rite_of_the_whole_fence.md` §2, §5, §6).
 *
 * - Write-back ([TagWriteBackOrchestrator.isFencedFormat] with the two compressionType
 *   guards) refuses the fidelity-policy formats only: DSD, WAV, AIFF, WavPack-DSD (I3, I4).
 * - Fingerprinting ([TagWriteBackOrchestrator.isFingerprintableFormat]) admits a MIME only
 *   if [TaglibTagKind.KIND_BY_MIME_TYPE] maps it and it is not a policy format (I1, I2).
 *
 * "Writable" is read from the tagger's own map, never a hand list. [BASE_FOR_MIME_TYPE] is
 * the frozen table of the base `when` (`6f300d549`), proving the map restatement changed
 * no kind.
 */
class TagWriteBackOrchestratorClosedFenceTest {

    // ---- forMimeType: the `when` -> map restatement changes nothing ----

    @Test
    fun `the tagger map holds exactly the base when's sixteen MIMEs and kinds`() {
        assertEquals(BASE_FOR_MIME_TYPE, TaglibTagKind.KIND_BY_MIME_TYPE)
    }

    @Test
    fun `forMimeType returns the base kind for each of the sixteen, in any case`() {
        for ((mime, kind) in BASE_FOR_MIME_TYPE) {
            assertEquals("$mime", kind, TaglibTagKind.forMimeType(mime))
            assertEquals("${mime.uppercase()}", kind, TaglibTagKind.forMimeType(mime.uppercase()))
        }
    }

    @Test
    fun `forMimeType returns null for every MIME outside the sixteen`() {
        for (mime in UNMAPPED_EXAMPLES + POLICY_MIMES) {
            assertNull("$mime must stay unmapped", TaglibTagKind.forMimeType(mime))
        }
    }

    // ---- Write-back fence: the fidelity policy only (I3, I4) ----

    @Test
    fun `the write fence is exactly the policy set - DSD, WAV and AIFF`() {
        assertEquals(POLICY_MIMES, fencedMimes())
    }

    @Test
    fun `isFencedFormat refuses each policy MIME, in any case`() {
        for (mime in POLICY_MIMES) {
            assertTrue("$mime must be fenced", TagWriteBackOrchestrator.isFencedFormat(mime))
            assertTrue("${mime.uppercase()} must be fenced", TagWriteBackOrchestrator.isFencedFormat(mime.uppercase()))
        }
    }

    @Test
    fun `isFencedFormat no longer refuses the Closed Fence twelve, the found nine, or any other unmapped MIME (I4)`() {
        for (mime in UNMAPPED_EXAMPLES) {
            assertFalse("$mime: write-back refuses only the policy set", TagWriteBackOrchestrator.isFencedFormat(mime))
        }
    }

    @Test
    fun `isFencedFormat is false for every MIME the tagger maps`() {
        for (mime in TaglibTagKind.KIND_BY_MIME_TYPE.keys) {
            assertFalse("$mime is writable and must not be fenced", TagWriteBackOrchestrator.isFencedFormat(mime))
        }
    }

    @Test
    fun `the WavPack-DSD cohort stays refused by the compressionType guards`() {
        for (mime in listOf("audio/x-wavpack", "audio/wavpack")) {
            for (ct in listOf("WVDSD", "DST", "DSD", "WVDSD ")) {
                assertTrue("$mime/$ct", TagWriteBackOrchestrator.isFencedCompressionType(ct))
            }
            assertTrue("$mime/null", TagWriteBackOrchestrator.isWavpackCompressionTypeUnknown(mime, null))
        }
    }

    @Test
    fun `a WavPack PCM row stays writable across the whole fence`() {
        // WavPack PCM: a known non-DSD compressionType clears the second and third guards.
        assertFalse(TagWriteBackOrchestrator.isFencedFormat("audio/x-wavpack"))
        assertFalse(TagWriteBackOrchestrator.isFencedCompressionType("PCM"))
        assertFalse(TagWriteBackOrchestrator.isWavpackCompressionTypeUnknown("audio/x-wavpack", "PCM"))
    }

    // ---- Fingerprint fence: the tagger's map minus the policy set (I1, I2, I3) ----

    @Test
    fun `the tagger map and the policy set share no member (I3)`() {
        assertEquals(emptySet<String>(), TaglibTagKind.KIND_BY_MIME_TYPE.keys intersect fencedMimes())
    }

    @Test
    fun `isFingerprintableFormat is true for every map key, in any case`() {
        for (mime in TaglibTagKind.KIND_BY_MIME_TYPE.keys) {
            assertTrue("$mime", TagWriteBackOrchestrator.isFingerprintableFormat(mime))
            assertTrue("${mime.uppercase()}", TagWriteBackOrchestrator.isFingerprintableFormat(mime.uppercase()))
        }
    }

    @Test
    fun `isFingerprintableFormat is false for the found nine, the Closed Fence twelve, the policy set, audio-star, unknown, empty and null`() {
        for (mime in UNMAPPED_EXAMPLES + POLICY_MIMES) {
            assertFalse("$mime must not be fingerprinted", TagWriteBackOrchestrator.isFingerprintableFormat(mime))
            assertFalse("${mime.uppercase()} must not be fingerprinted", TagWriteBackOrchestrator.isFingerprintableFormat(mime.uppercase()))
        }
        assertFalse("null must not be fingerprinted", TagWriteBackOrchestrator.isFingerprintableFormat(null))
    }

    @Test
    fun `isFingerprintableFormat agrees with the map minus the policy set for every probed MIME`() {
        val admitted = TaglibTagKind.KIND_BY_MIME_TYPE.keys - fencedMimes()
        for (mime in PROBE_MIMES) {
            assertEquals("$mime", mime.lowercase() in admitted, TagWriteBackOrchestrator.isFingerprintableFormat(mime))
        }
    }

    /** The Kotlin set is private; read by reflection, as [FingerprintFenceDriftGuardTest] does. */
    private fun fencedMimes(): Set<String> {
        val field = TagWriteBackOrchestrator::class.java.getDeclaredField("FENCED_WRITE_MIME_TYPES")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(null) as Set<String>
    }

    companion object {
        /** The twelve the Rite of the Closed Fence fenced; now unmapped examples (Whole Fence §2). */
        val CLOSED_FENCE_MIMES = listOf(
            "audio/ac3", "audio/eac3", "audio/vnd.dts", "audio/true-hd", "audio/x-mlp",
            "audio/aac",
            "audio/x-tak", "audio/tak",
            "audio/x-tta", "audio/tta",
            "audio/x-musepack", "audio/musepack",
        )

        /** The nine unwritable, unfenced MIMEs the full check found (Whole Fence §1). */
        val FOUND_UNWRITABLE_MIMES = listOf(
            "audio/x-ms-wma", "audio/x-matroska", "audio/webm", "audio/x-dts-hd-ma",
            "audio/wave", "audio/x-pn-wav", "audio/aif", "audio/aifc", "audio/x-aifc",
        )

        /** Every non-null, non-policy MIME the tagger leaves unmapped that the proof names. */
        val UNMAPPED_EXAMPLES: List<String> = FOUND_UNWRITABLE_MIMES + CLOSED_FENCE_MIMES +
            listOf("audio/*", "audio/x-unknown-format", "application/octet-stream", "")

        /** The WAV/AIFF half of the INV-7 policy group (the DSD half is [SongEntity.DSD_MIME_TYPES]). */
        val WAV_AIFF_MIMES = setOf(
            "audio/wav", "audio/x-wav", "audio/vnd.wave",
            "audio/aiff", "audio/x-aiff",
        )

        /** The fidelity-policy MIMEs write-back refuses. */
        val POLICY_MIMES: Set<String> = SongEntity.DSD_MIME_TYPES + WAV_AIFF_MIMES

        /** Every non-null MIME the proof probes: unmapped examples, the policy set, every map key and its uppercase. */
        val PROBE_MIMES: List<String> = UNMAPPED_EXAMPLES + POLICY_MIMES +
            TaglibTagKind.KIND_BY_MIME_TYPE.keys + TaglibTagKind.KIND_BY_MIME_TYPE.keys.map { it.uppercase() }

        /** Frozen base: `TaglibTagKind.forMimeType`'s `when` at `6f300d549`, arm by arm. */
        val BASE_FOR_MIME_TYPE: Map<String, Int> = mapOf(
            "audio/mpeg" to 0, "audio/mp3" to 0,
            "audio/flac" to 1, "audio/x-flac" to 1,
            "audio/ogg" to 1, "audio/vorbis" to 1, "audio/opus" to 1, "audio/speex" to 1, "audio/x-speex" to 1,
            "audio/mp4" to 2, "audio/x-m4a" to 2, "audio/mp4a-latm" to 2,
            "audio/x-wavpack" to 3, "audio/wavpack" to 3, "audio/x-ape" to 3, "audio/ape" to 3,
        )
    }
}
