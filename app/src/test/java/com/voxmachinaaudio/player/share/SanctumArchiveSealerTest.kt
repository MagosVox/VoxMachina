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

import com.voxmachinaaudio.player.BuildConfig
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Rite of the Flown Standard — Phase 5 archive cryptographic invariants.
 *
 * Reshaped under the Rite of the Tributary Sanctum (rev6.4.1): the seven
 * pre-rite entity tables were burned; archives now carry a single
 * `events: List<SanctumEventEntity>` field. Crypto invariants are
 * architecture-agnostic and survive verbatim — what this suite locks in:
 *
 *  - AES-GCM seal/open round-trip produces byte-identical plaintext.
 *  - GCM tag mismatch on ANY single ciphertext byte mutation throws
 *    `ArchiveSealException` (not the underlying `AEADBadTagException`).
 *  - AAD tampering: mutating ANY header byte (magic / version / kid / nonce)
 *    fails decryption — verifies `cipher.updateAAD(header)` is load-bearing
 *    on both sides.
 *  - Bad-magic rejection short-circuits before the cipher init path.
 *  - Unknown-kid rejection short-circuits before the cipher init path.
 *  - Nonce freshness: two successive seals over identical plaintext produce
 *    distinct ciphertext (proves no nonce reuse in steady state).
 *  - SanctumArchive @Serializable JSON round-trip preserves every field of
 *    every nested SanctumEventEntity row — the kotlinx-serialization layer
 *    doesn't drop nullable fields, doesn't reorder lists, doesn't truncate longs.
 */
class SanctumArchiveSealerTest {

    @Before
    fun assumeBuildHasKey() {
        // Defensive: skips when local.properties is missing the SANCTUM_SHARE_KEY_V1.
        assumeTrue(
            "Skipping — build has no SANCTUM_SHARE_KEY_V1 configured",
            BuildConfig.SANCTUM_SHARE_KEY_V1.length == 64,
        )
    }

    // ── AES-GCM seal/open round-trip ──

    @Test
    fun sealOpenRoundTripPreservesPlaintext() {
        val plaintext = "Codex XXVII — the Forge attests".toByteArray(Charsets.UTF_8)
        val sealed = SanctumArchiveSealer.seal(plaintext)
        val recovered = SanctumArchiveSealer.open(sealed)
        assertArrayEquals(plaintext, recovered)
    }

    @Test
    fun sealedArchiveStartsWithMagic() {
        val sealed = SanctumArchiveSealer.seal(byteArrayOf(0x00))
        assertEquals('V'.code.toByte(), sealed[0])
        assertEquals('A'.code.toByte(), sealed[1])
        assertEquals('N'.code.toByte(), sealed[2])
        assertEquals('L'.code.toByte(), sealed[3])
        assertEquals(1.toByte(), sealed[4]) // archive format version
        assertEquals('1'.code.toByte(), sealed[5]) // kid byte
    }

    @Test
    fun successiveSealsHaveDistinctNonces() {
        val plaintext = byteArrayOf(0x42)
        val a = SanctumArchiveSealer.seal(plaintext)
        val b = SanctumArchiveSealer.seal(plaintext)
        val nonceA = a.copyOfRange(6, 18)
        val nonceB = b.copyOfRange(6, 18)
        assertTrue("nonces collided across successive seals", !nonceA.contentEquals(nonceB))
        assertTrue("ciphertext collided across successive seals", !a.contentEquals(b))
    }

    // ── Tamper-detection invariants ──

    @Test
    fun cipherTextByteFlipFailsDecryption() {
        val sealed = SanctumArchiveSealer.seal("the Annal".toByteArray(Charsets.UTF_8))
        val target = 18 + (sealed.size - 18 - 16) / 2 // middle of ciphertext (before tag)
        sealed[target] = (sealed[target].toInt() xor 0x01).toByte()
        try {
            SanctumArchiveSealer.open(sealed)
            fail("expected ArchiveSealException on ciphertext mutation")
        } catch (e: SanctumArchiveSealer.ArchiveSealException) {
            assertTrue(
                "exception message should reference seal mismatch",
                e.message?.contains("seal") == true,
            )
        }
    }

    @Test
    fun gcmTagByteFlipFailsDecryption() {
        val sealed = SanctumArchiveSealer.seal("the Annal".toByteArray(Charsets.UTF_8))
        sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 0x80).toByte()
        try {
            SanctumArchiveSealer.open(sealed)
            fail("expected ArchiveSealException on GCM tag mutation")
        } catch (_: SanctumArchiveSealer.ArchiveSealException) {
            // ok
        }
    }

    @Test
    fun nonceMutationFailsDecryption() {
        val sealed = SanctumArchiveSealer.seal("nonce-AAD-test".toByteArray(Charsets.UTF_8))
        sealed[10] = (sealed[10].toInt() xor 0x01).toByte()
        try {
            SanctumArchiveSealer.open(sealed)
            fail("expected ArchiveSealException on nonce mutation")
        } catch (_: SanctumArchiveSealer.ArchiveSealException) {
            // ok
        }
    }

    @Test
    fun headerVersionByteMutationFailsDecryption() {
        val sealed = SanctumArchiveSealer.seal("version-AAD-test".toByteArray(Charsets.UTF_8))
        sealed[4] = 2
        try {
            SanctumArchiveSealer.open(sealed)
            fail("expected ArchiveSealException on version mutation")
        } catch (e: SanctumArchiveSealer.ArchiveSealException) {
            assertTrue(
                "expected version-rejection branch (got: ${e.message})",
                e.message?.contains("format version") == true,
            )
        }
    }

    // ── Short-circuit rejection paths ──

    @Test
    fun badMagicShortCircuitsBeforeCipher() {
        val notAnArchive = ByteArray(64) { it.toByte() } // header bytes start with 0,1,2,3 — not VANL
        try {
            SanctumArchiveSealer.open(notAnArchive)
            fail("expected ArchiveSealException on non-VANL magic")
        } catch (e: SanctumArchiveSealer.ArchiveSealException) {
            assertTrue(
                "expected bad-magic branch (got: ${e.message})",
                e.message?.contains("magic") == true,
            )
        }
    }

    @Test
    fun unknownKidByteShortCircuitsBeforeCipher() {
        val sealed = SanctumArchiveSealer.seal("kid-test".toByteArray(Charsets.UTF_8))
        sealed[5] = '9'.code.toByte()
        try {
            SanctumArchiveSealer.open(sealed)
            fail("expected ArchiveSealException on unknown kid")
        } catch (e: SanctumArchiveSealer.ArchiveSealException) {
            assertTrue(
                "expected unknown-kid branch (got: ${e.message})",
                e.message?.contains("unknown kid") == true,
            )
        }
    }

    @Test
    fun shortArchiveShortCircuitsBeforeCipher() {
        val tooShort = ByteArray(10)
        try {
            SanctumArchiveSealer.open(tooShort)
            fail("expected ArchiveSealException on truncated archive")
        } catch (e: SanctumArchiveSealer.ArchiveSealException) {
            assertTrue(
                "expected truncated-archive branch (got: ${e.message})",
                e.message?.contains("too short") == true,
            )
        }
    }

    // ── Full SanctumArchive JSON round-trip ──

    @Test
    fun sanctumArchiveRoundTripPreservesEveryField() {
        val original = SanctumArchive(
            schemaVersion = SanctumArchive.CURRENT_SCHEMA_VERSION,
            kid = "v1",
            issuedSec = 1716307200L,
            listenerName = "Lord-Regent Marti",
            events = listOf(
                SanctumEventEntity(
                    id = 1L,
                    startTs = 1716200000000L, endTs = 1716200300000L,
                    dayKey = "2026-05-20", axis = "session", value = "whole_track",
                    intValue = 0b11L, songId = 42L, albumId = 17L, artistId = "art-1",
                    deviceKey = "152A:8750", localHour = 14,
                ),
                SanctumEventEntity(
                    id = 2L,
                    startTs = 1716200000000L, endTs = 1716200000000L,
                    dayKey = "2026-05-20", axis = "session_start", value = "1",
                    songId = 42L, albumId = 17L, artistId = "art-1",
                    deviceKey = "152A:8750", localHour = 14,
                ),
                SanctumEventEntity(
                    id = 3L,
                    startTs = 1716200300000L, endTs = 1716200300000L,
                    dayKey = "2026-05-20", axis = "fault", value = "JNI_NULL",
                    intValue = 42L, deviceKey = "152A:8750", localHour = 14,
                ),
                SanctumEventEntity(
                    id = 4L,
                    startTs = 1716200400000L, endTs = 1716200400000L,
                    dayKey = "2026-05-20", axis = "library_scan_total",
                    value = "12400", intValue = 12_400L, localHour = 14,
                ),
            ),
        )

        val json = Json { ignoreUnknownKeys = true }
        val plaintext = json.encodeToString(original).toByteArray(Charsets.UTF_8)
        val sealed = SanctumArchiveSealer.seal(plaintext)
        val recoveredBytes = SanctumArchiveSealer.open(sealed)
        val recovered = json.decodeFromString(SanctumArchive.serializer(), recoveredBytes.decodeToString())

        assertEquals(original, recovered)
    }

    @Test
    fun previewOnTamperedArchiveReturnsSealFailed() {
        val original = SanctumArchive(
            schemaVersion = SanctumArchive.CURRENT_SCHEMA_VERSION,
            kid = "v1", issuedSec = 1L, listenerName = "",
            events = emptyList(),
        )
        val plaintext = Json.encodeToString(original).toByteArray(Charsets.UTF_8)
        val sealed = SanctumArchiveSealer.seal(plaintext)
        sealed[sealed.size - 5] = (sealed[sealed.size - 5].toInt() xor 0x10).toByte()
        val result = SanctumArchiveIo.preview(sealed)
        assertTrue(
            "expected SealFailed (got ${result::class.simpleName}: $result)",
            result is SanctumArchiveIo.ImportPreview.SealFailed,
        )
    }

    @Test
    fun previewOnNonArchiveReturnsSealFailed() {
        val notAnArchive = ByteArray(200) { (it * 7).toByte() }
        val result = SanctumArchiveIo.preview(notAnArchive)
        assertTrue(
            "expected SealFailed for non-archive bytes (got ${result::class.simpleName}: $result)",
            result is SanctumArchiveIo.ImportPreview.SealFailed,
        )
    }

    @Test
    fun previewOnSchemaTooOldReturnsSchemaTooOld() {
        // Pre-rite archive carrying schemaVersion=22 (the seven-counter-table
        // era). Deserializes successfully via SanctumArchive field defaults,
        // then surfaces as SchemaTooOld with the actual + expected versions.
        val preRite = SanctumArchive(
            schemaVersion = 22,
            kid = "v1", issuedSec = 1L, listenerName = "",
            events = emptyList(),
        )
        val plaintext = Json.encodeToString(preRite).toByteArray(Charsets.UTF_8)
        val sealed = SanctumArchiveSealer.seal(plaintext)
        val result = SanctumArchiveIo.preview(sealed)
        assertTrue(
            "expected SchemaTooOld for v22 archive (got ${result::class.simpleName}: $result)",
            result is SanctumArchiveIo.ImportPreview.SchemaTooOld,
        )
        val schemaTooOld = result as SanctumArchiveIo.ImportPreview.SchemaTooOld
        assertEquals(22, schemaTooOld.archiveVersion)
        assertEquals(SanctumArchive.CURRENT_SCHEMA_VERSION, schemaTooOld.appVersion)
    }

    @Test
    fun previewOnCurrentSchemaReturnsOk() {
        val archive = SanctumArchive(
            schemaVersion = SanctumArchive.CURRENT_SCHEMA_VERSION,
            kid = "v1", issuedSec = 1L, listenerName = "",
            events = emptyList(),
        )
        val plaintext = Json.encodeToString(archive).toByteArray(Charsets.UTF_8)
        val sealed = SanctumArchiveSealer.seal(plaintext)
        val result = SanctumArchiveIo.preview(sealed)
        assertTrue(
            "expected Ok for current-schema archive (got ${result::class.simpleName}: $result)",
            result is SanctumArchiveIo.ImportPreview.Ok,
        )
    }

    @Test
    fun previewOnMalformedJsonReturnsMalformed() {
        // Seal arbitrary non-JSON bytes — sealer succeeds (it's content-agnostic),
        // but JSON decode fails and the preview returns Malformed.
        val notJson = "this is not JSON".toByteArray(Charsets.UTF_8)
        val sealed = SanctumArchiveSealer.seal(notJson)
        val result = SanctumArchiveIo.preview(sealed)
        assertTrue(
            "expected Malformed for non-JSON plaintext (got ${result::class.simpleName}: $result)",
            result is SanctumArchiveIo.ImportPreview.Malformed,
        )
    }

    @Test
    fun previewOnSchemaTooNewReturnsSchemaTooNew() {
        val future = SanctumArchive(
            schemaVersion = SanctumArchive.CURRENT_SCHEMA_VERSION + 99,
            kid = "v1", issuedSec = 1L, listenerName = "",
            events = emptyList(),
        )
        val plaintext = Json.encodeToString(future).toByteArray(Charsets.UTF_8)
        val sealed = SanctumArchiveSealer.seal(plaintext)
        val result = SanctumArchiveIo.preview(sealed)
        assertTrue(
            "expected SchemaTooNew (got ${result::class.simpleName}: $result)",
            result is SanctumArchiveIo.ImportPreview.SchemaTooNew,
        )
    }

    // ── helpers ──

    private fun assertArrayEquals(expected: ByteArray, actual: ByteArray) {
        assertNotNull(actual)
        assertEquals("byte length mismatch", expected.size, actual.size)
        for (i in expected.indices) {
            assertEquals("byte $i differs", expected[i], actual[i])
        }
    }
}
