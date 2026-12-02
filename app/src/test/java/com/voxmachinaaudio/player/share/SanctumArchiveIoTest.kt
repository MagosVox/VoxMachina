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
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Rite of the Quiet Forge — Gate 5 (G6 in original numbering).
 *
 * Unit tests for [SanctumArchiveIo] and [SanctumArchive] envelope additivity.
 * Covers the four mandated invariants:
 *
 * **(a)** Full JSON round-trip through [SanctumArchive] preserves [SanctumArchive.RelicArtRow]
 * and [SanctumArchive.SongWitnessRow] fields byte-equivalent. (The "replaces non-empty
 * pre-restore state" invariant against a live database is androidTest territory —
 * the structural contract of the converter functions is verified here.)
 *
 * **(b)** A v23 JSON archive (no `relicArt` / `songWitness` keys) surfaces from
 * [SanctumArchiveIo.preview] as [SanctumArchiveIo.ImportPreview.Ok] with both new
 * sections zero-filled, `events` data intact — the v23 → v24 mapper step.
 *
 * **(c)** A v24 archive on a v23 build (emulated by injecting a v-current+99 archive
 * against the running build) surfaces as [SanctumArchiveIo.ImportPreview.SchemaTooNew] —
 * forward-compat boundary unchanged.
 *
 * **(d)** [SanctumArchive] deserializes a v23 JSON string (missing `relicArt` +
 * `songWitness` keys) without throwing [kotlinx.serialization.MissingFieldException] —
 * regression guard for the mandatory `= emptyList()` default discipline.
 */
class SanctumArchiveIoTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun assumeBuildHasKey() {
        // Sealer tests need the key; JSON-only tests can skip this guard.
        // This @Before is intentionally lenient — only sealer-dependent test
        // bodies add their own assumeTrue internally.
    }

    // ── (a) Full JSON round-trip preserves all three table sections ──────────

    /**
     * Serializing a [SanctumArchive] with non-empty [SanctumArchive.relicArt] and
     * [SanctumArchive.songWitness] and deserializing it produces byte-equivalent data.
     *
     * This is the structural half of mandated test (a). The live-DB "replaces non-empty
     * pre-restore state" half requires an in-memory Room database (androidTest).
     */
    @Test
    fun jsonRoundTripPreservesRelicArtAndSongWitnessFields() {
        val original = SanctumArchive(
            schemaVersion = SanctumArchive.CURRENT_SCHEMA_VERSION,
            kid = "v1",
            issuedSec = 1717000000L,
            listenerName = "Lord-Regent Marti",
            events = emptyList(),
            relicArt = listOf(
                SanctumArchive.RelicArtRow(
                    relicKey = "first_song_whole",
                    songId = 42L,
                    thumbnailBlobBase64 = "dGhpcyBpcyBhIHRlc3Q=", // "this is a test" base64
                    capturedTs = 1717000100L,
                ),
            ),
            songWitness = listOf(
                SanctumArchive.SongWitnessRow(
                    fingerprint = "Echoes | Pink Floyd | 1411200",
                    title = "Echoes",
                    artist = "Pink Floyd",
                    lastWitnessTs = 1717000200L,
                    lastWitnessedSongId = 99L,
                ),
                SanctumArchive.SongWitnessRow(
                    fingerprint = "Untitled | null | 300000",
                    title = "Untitled",
                    artist = null, // null artist — Open Hand
                    lastWitnessTs = 1717000300L,
                    lastWitnessedSongId = 100L,
                ),
            ),
        )

        val serialized = json.encodeToString(original)
        val recovered = json.decodeFromString(SanctumArchive.serializer(), serialized)

        assertEquals(original, recovered)
        assertEquals(1, recovered.relicArt.size)
        assertEquals("first_song_whole", recovered.relicArt[0].relicKey)
        assertEquals(42L, recovered.relicArt[0].songId)
        assertEquals("dGhpcyBpcyBhIHRlc3Q=", recovered.relicArt[0].thumbnailBlobBase64)
        assertEquals(1717000100L, recovered.relicArt[0].capturedTs)

        assertEquals(2, recovered.songWitness.size)
        assertEquals("Echoes | Pink Floyd | 1411200", recovered.songWitness[0].fingerprint)
        assertEquals("Echoes", recovered.songWitness[0].title)
        assertEquals("Pink Floyd", recovered.songWitness[0].artist)
        assertEquals(1717000200L, recovered.songWitness[0].lastWitnessTs)
        assertEquals(99L, recovered.songWitness[0].lastWitnessedSongId)
        // Null artist survives round-trip
        assertNull(recovered.songWitness[1].artist)
    }

    /**
     * Null [SanctumArchive.RelicArtRow.thumbnailBlobBase64] survives round-trip — the
     * Open-Hand-honest absence case when art was unavailable at first-witness time.
     */
    @Test
    fun jsonRoundTripPreservesNullThumbnailBlob() {
        val archive = SanctumArchive(
            schemaVersion = SanctumArchive.CURRENT_SCHEMA_VERSION,
            kid = "v1",
            issuedSec = 1L,
            listenerName = "",
            events = emptyList(),
            relicArt = listOf(
                SanctumArchive.RelicArtRow(
                    relicKey = "first_song_whole",
                    songId = 1L,
                    thumbnailBlobBase64 = null, // unavailable at snapshot time
                    capturedTs = 1717000000L,
                ),
            ),
            songWitness = emptyList(),
        )

        val serialized = json.encodeToString(archive)
        val recovered = json.decodeFromString(SanctumArchive.serializer(), serialized)

        assertNull(recovered.relicArt[0].thumbnailBlobBase64)
    }

    // ── (b) v23 archive mapper step — zero-fills new sections, preserves events ─

    /**
     * A v23 JSON archive (no `relicArt` / `songWitness` keys) passes through
     * [SanctumArchiveIo.preview] and surfaces as [SanctumArchiveIo.ImportPreview.Ok]
     * with schemaVersion upgraded to 24, both new sections empty, and events intact.
     *
     * This is the v23 → v24 backward-compat mapper step. Without it, every field-cohort
     * user carrying a v23 export would lose access to their Sanctum on first restore
     * after Quiet Forge ships — data loss on restore is not acceptable per Regent
     * ruling 2026-06-05.
     */
    @Test
    fun v23ArchiveUpgradesViaMapperWithNewSectionsZeroFilled() {
        assumeTrue(
            "Skipping — build has no SANCTUM_SHARE_KEY_V1 configured",
            BuildConfig.SANCTUM_SHARE_KEY_V1.length == 64,
        )
        // Craft a v23 JSON: schema version 23, no relicArt or songWitness keys.
        // This mimics an archive produced before Quiet Forge G5 shipped.
        val v23Json = """
            {
              "schemaVersion": 23,
              "kid": "v1",
              "issuedSec": 1717000000,
              "listenerName": "field-cohort user",
              "events": [
                {
                  "id": 1,
                  "startTs": 1717000001000,
                  "endTs": 1717000301000,
                  "dayKey": "2026-05-30",
                  "axis": "session",
                  "value": "whole_track",
                  "songId": 77,
                  "albumId": 12,
                  "artistId": "art-42",
                  "deviceKey": "1234:5678",
                  "localHour": 20
                }
              ]
            }
        """.trimIndent()

        val sealed = SanctumArchiveSealer.seal(v23Json.toByteArray(Charsets.UTF_8))
        val result = SanctumArchiveIo.preview(sealed)

        assertTrue(
            "Expected Ok for v23 archive via mapper step (got ${result::class.simpleName}: $result)",
            result is SanctumArchiveIo.ImportPreview.Ok,
        )
        val ok = result as SanctumArchiveIo.ImportPreview.Ok
        assertEquals(
            "Mapper step must upgrade schemaVersion to CURRENT",
            SanctumArchive.CURRENT_SCHEMA_VERSION,
            ok.archive.schemaVersion,
        )
        assertEquals(
            "v23 → v24 mapper must zero-fill relicArt",
            emptyList<SanctumArchive.RelicArtRow>(),
            ok.archive.relicArt,
        )
        assertEquals(
            "v23 → v24 mapper must zero-fill songWitness",
            emptyList<SanctumArchive.SongWitnessRow>(),
            ok.archive.songWitness,
        )
        // Events from the v23 archive survive intact.
        assertEquals(
            "sanctum_events data must survive the v23 → v24 mapper step",
            1,
            ok.archive.events.size,
        )
        assertEquals(1L, ok.archive.events[0].id)
        assertEquals("whole_track", ok.archive.events[0].value)
        assertEquals(77L, ok.archive.events[0].songId)
    }

    /**
     * Regression guard: a v23 JSON archive is OLDER than the current build, NOT
     * "too old" — it must surface as Ok (upgraded), not SchemaTooOld.
     */
    @Test
    fun v23ArchiveDoesNotSurfaceAsSchemaTooOld() {
        assumeTrue(
            "Skipping — build has no SANCTUM_SHARE_KEY_V1 configured",
            BuildConfig.SANCTUM_SHARE_KEY_V1.length == 64,
        )
        val v23Json = """{"schemaVersion": 23, "kid": "v1", "issuedSec": 1, "listenerName": "", "events": []}"""
        val sealed = SanctumArchiveSealer.seal(v23Json.toByteArray(Charsets.UTF_8))
        val result = SanctumArchiveIo.preview(sealed)
        assertTrue(
            "v23 archive must not surface as SchemaTooOld (got ${result::class.simpleName})",
            result !is SanctumArchiveIo.ImportPreview.SchemaTooOld,
        )
    }

    /**
     * Below-floor archives (v22 and below) still surface as SchemaTooOld — the N-hop
     * upgrade chain floors at v23 (the first schema carrying the current
     * `sanctum_events` shape); v22 held the seven burned counter tables.
     */
    @Test
    fun v22ArchiveStillSurfacesAsSchemaTooOld() {
        assumeTrue(
            "Skipping — build has no SANCTUM_SHARE_KEY_V1 configured",
            BuildConfig.SANCTUM_SHARE_KEY_V1.length == 64,
        )
        val v22Json = """{"schemaVersion": 22, "kid": "v1", "issuedSec": 1, "listenerName": "", "events": []}"""
        val sealed = SanctumArchiveSealer.seal(v22Json.toByteArray(Charsets.UTF_8))
        val result = SanctumArchiveIo.preview(sealed)
        assertTrue(
            "v22 archive must surface as SchemaTooOld (got ${result::class.simpleName}: $result)",
            result is SanctumArchiveIo.ImportPreview.SchemaTooOld,
        )
        val tooOld = result as SanctumArchiveIo.ImportPreview.SchemaTooOld
        assertEquals(22, tooOld.archiveVersion)
        assertEquals(SanctumArchive.CURRENT_SCHEMA_VERSION, tooOld.appVersion)
    }

    // ── (c) Forward-compat boundary: v24 archive on v23 build → SchemaTooNew ─

    /**
     * A v(CURRENT+99) archive surfaces as [SanctumArchiveIo.ImportPreview.SchemaTooNew],
     * verifying that the forward-compat boundary is intact after the v23 → v24 mapper
     * step was inserted. The mapper must not accidentally widen acceptance beyond
     * one-version-back.
     *
     * This emulates "v24 archive on a v23 build" via injection of a future schema version.
     */
    @Test
    fun futureSchemaSurfacesAsSchemaTooNew() {
        assumeTrue(
            "Skipping — build has no SANCTUM_SHARE_KEY_V1 configured",
            BuildConfig.SANCTUM_SHARE_KEY_V1.length == 64,
        )
        val futureVersion = SanctumArchive.CURRENT_SCHEMA_VERSION + 99
        val futureArchive = SanctumArchive(
            schemaVersion = futureVersion,
            kid = "v1",
            issuedSec = 1L,
            listenerName = "",
            events = emptyList(),
        )
        val sealed = SanctumArchiveSealer.seal(
            json.encodeToString(futureArchive).toByteArray(Charsets.UTF_8),
        )
        val result = SanctumArchiveIo.preview(sealed)
        assertTrue(
            "Expected SchemaTooNew for future-version archive (got ${result::class.simpleName}: $result)",
            result is SanctumArchiveIo.ImportPreview.SchemaTooNew,
        )
        val tooNew = result as SanctumArchiveIo.ImportPreview.SchemaTooNew
        assertEquals(futureVersion, tooNew.archiveVersion)
        assertEquals(SanctumArchive.CURRENT_SCHEMA_VERSION, tooNew.appVersion)
    }

    // ── (d) MissingFieldException regression guard ───────────────────────────

    /**
     * Deserializing a v23-shaped JSON (no `relicArt` or `songWitness` keys) into
     * [SanctumArchive] must NOT throw [kotlinx.serialization.MissingFieldException].
     *
     * This directly tests the `= emptyList()` default discipline declared in the
     * Logis rev2→rev3 preflight P1 for this gate. Without the defaults, v23 archives
     * would throw at the JSON-decode layer, making the v23 → v24 mapper step
     * unreachable.
     */
    @Test
    fun v23JsonDeserializesWithoutMissingFieldException() {
        // v23-shaped JSON: has schemaVersion, kid, issuedSec, listenerName, events,
        // but deliberately omits relicArt and songWitness keys.
        val v23Json = """
            {
              "schemaVersion": 23,
              "kid": "v1",
              "issuedSec": 1717000000,
              "listenerName": "upgrade-cohort user",
              "events": []
            }
        """.trimIndent()

        // This must not throw.
        val archive = try {
            json.decodeFromString(SanctumArchive.serializer(), v23Json)
        } catch (e: Exception) {
            throw AssertionError(
                "v23 JSON deserialization threw ${e::class.simpleName}: ${e.message}. " +
                    "Probable cause: missing `= emptyList()` defaults on relicArt or songWitness.",
                e,
            )
        }

        assertNotNull(archive)
        assertEquals(23, archive.schemaVersion)
        assertEquals(
            "relicArt must default to emptyList when key absent in v23 JSON",
            emptyList<SanctumArchive.RelicArtRow>(),
            archive.relicArt,
        )
        assertEquals(
            "songWitness must default to emptyList when key absent in v23 JSON",
            emptyList<SanctumArchive.SongWitnessRow>(),
            archive.songWitness,
        )
    }

    /**
     * Confirms the [SanctumArchive.CURRENT_SCHEMA_VERSION] is exactly 27 after the
     * Rite of the Memento Mori Gate 4 co-bump (added the `lossLedger` section) —
     * regression guard to catch any accidental revert.
     */
    @Test
    fun currentSchemaVersionIs27() {
        assertEquals(
            "CURRENT_SCHEMA_VERSION must be 27 after Memento Mori Gate 4",
            27,
            SanctumArchive.CURRENT_SCHEMA_VERSION,
        )
    }

    // ── N-hop mapper regression guard (Rite of the Sundered Pressing G3) ──────

    /**
     * **Load-bearing regression guard.** After the G3 co-bump (CURRENT 24 → 25), a v24
     * field archive (the Quiet Forge shape, sealed by a shipped build) MUST still import
     * successfully — walked v24 → v25 by the N-hop chain — rather than newly regressing to
     * SchemaTooOld. A single-hop mapper keyed on `CURRENT - 1` would still accept v24 by
     * luck here, but the N-hop chain is what keeps the OLDER v23 cohort working too (next
     * test); this asserts the nearer hop explicitly.
     */
    @Test
    fun v24ArchiveStillImportsAfterG3Bump() {
        assumeTrue(
            "Skipping — build has no SANCTUM_SHARE_KEY_V1 configured",
            BuildConfig.SANCTUM_SHARE_KEY_V1.length == 64,
        )
        val v24Json = """
            {
              "schemaVersion": 24,
              "kid": "v1",
              "issuedSec": 1717000000,
              "listenerName": "quiet-forge cohort",
              "events": [
                {
                  "id": 7,
                  "startTs": 1717000001000,
                  "endTs": 1717000301000,
                  "dayKey": "2026-06-10",
                  "axis": "session",
                  "value": "whole_track",
                  "songId": 55,
                  "albumId": 8,
                  "artistId": "art-9",
                  "deviceKey": "1234:5678",
                  "localHour": 21
                }
              ],
              "relicArt": [],
              "songWitness": []
            }
        """.trimIndent()
        val sealed = SanctumArchiveSealer.seal(v24Json.toByteArray(Charsets.UTF_8))
        val result = SanctumArchiveIo.preview(sealed)

        assertTrue(
            "v24 archive must import Ok after the G3 bump, not SchemaTooOld " +
                "(got ${result::class.simpleName}: $result)",
            result is SanctumArchiveIo.ImportPreview.Ok,
        )
        val ok = result as SanctumArchiveIo.ImportPreview.Ok
        assertEquals(SanctumArchive.CURRENT_SCHEMA_VERSION, ok.archive.schemaVersion)
        assertEquals("sanctum_events must survive the v24 → v25 hop", 1, ok.archive.events.size)
        assertEquals(7L, ok.archive.events[0].id)
        // Pre-G3 event carries null display columns (nullable default) — never fabricated.
        assertNull(ok.archive.events[0].albumDisplayName)
        assertNull(ok.archive.events[0].albumDisplayArtist)
    }

    /**
     * **Load-bearing regression guard (Sanctum Stable-Anchor Recovery Gate 1).** After
     * the Gate 1 co-bump (CURRENT 25 → 26), a v25 field archive (the Sundered Pressing
     * G3 shape, sealed by a shipped build) MUST still import successfully — walked
     * v25 → v26 by the N-hop chain — rather than newly regressing to SchemaTooOld.
     */
    @Test
    fun v25ArchiveStillImportsAfterStableAnchorBump() {
        assumeTrue(
            "Skipping — build has no SANCTUM_SHARE_KEY_V1 configured",
            BuildConfig.SANCTUM_SHARE_KEY_V1.length == 64,
        )
        val v25Json = """
            {
              "schemaVersion": 25,
              "kid": "v1",
              "issuedSec": 1717000000,
              "listenerName": "sundered-pressing cohort",
              "events": [
                {
                  "id": 9,
                  "startTs": 1717000001000,
                  "endTs": 1717000301000,
                  "dayKey": "2026-07-03",
                  "axis": "session",
                  "value": "whole_track",
                  "songId": 33,
                  "albumId": 6,
                  "artistId": "art-3",
                  "deviceKey": "1234:5678",
                  "localHour": 22,
                  "albumDisplayName": "Bocanada",
                  "albumDisplayArtist": "Gustavo Cerati"
                }
              ],
              "relicArt": [],
              "songWitness": []
            }
        """.trimIndent()
        val sealed = SanctumArchiveSealer.seal(v25Json.toByteArray(Charsets.UTF_8))
        val result = SanctumArchiveIo.preview(sealed)

        assertTrue(
            "v25 archive must import Ok after the Stable-Anchor Recovery Gate 1 bump, not " +
                "SchemaTooOld (got ${result::class.simpleName}: $result)",
            result is SanctumArchiveIo.ImportPreview.Ok,
        )
        val ok = result as SanctumArchiveIo.ImportPreview.Ok
        assertEquals(SanctumArchive.CURRENT_SCHEMA_VERSION, ok.archive.schemaVersion)
        assertEquals("sanctum_events must survive the v25 → v26 hop", 1, ok.archive.events.size)
        assertEquals(33L, ok.archive.events[0].songId)
        assertEquals("Bocanada", ok.archive.events[0].albumDisplayName)
        // Pre-Gate-1 event carries null songFingerprint (nullable default) — never fabricated.
        assertNull(ok.archive.events[0].songFingerprint)
    }

    /**
     * **The genuine regression the N-hop chain fences.** A v23 field archive — THREE hops
     * behind CURRENT (26) after the Stable-Anchor Recovery Gate 1 bump — must STILL
     * import successfully (walked v23 → v24 → v25 → v26). Under a single-hop mapper
     * (`== CURRENT - 1`) this v23 archive would newly surface as SchemaTooOld post-bump —
     * a real import regression, worse than an absent Refrain entry. This test locks the
     * N-hop walk that prevents it.
     */
    @Test
    fun v23ArchiveStillImportsThreeHopsBehindAfterStableAnchorBump() {
        assumeTrue(
            "Skipping — build has no SANCTUM_SHARE_KEY_V1 configured",
            BuildConfig.SANCTUM_SHARE_KEY_V1.length == 64,
        )
        val v23Json = """
            {
              "schemaVersion": 23,
              "kid": "v1",
              "issuedSec": 1717000000,
              "listenerName": "field-cohort user two hops back",
              "events": [
                {
                  "id": 3,
                  "startTs": 1717000001000,
                  "endTs": 1717000301000,
                  "dayKey": "2026-05-30",
                  "axis": "session",
                  "value": "whole_track",
                  "songId": 77,
                  "albumId": 12,
                  "artistId": "art-42",
                  "deviceKey": "1234:5678",
                  "localHour": 20
                }
              ]
            }
        """.trimIndent()
        val sealed = SanctumArchiveSealer.seal(v23Json.toByteArray(Charsets.UTF_8))
        val result = SanctumArchiveIo.preview(sealed)

        assertTrue(
            "v23 archive must STILL import Ok three hops behind CURRENT after the Stable-" +
                "Anchor Recovery Gate 1 bump (N-hop chain regression guard; got " +
                "${result::class.simpleName}: $result)",
            result is SanctumArchiveIo.ImportPreview.Ok,
        )
        val ok = result as SanctumArchiveIo.ImportPreview.Ok
        assertEquals(SanctumArchive.CURRENT_SCHEMA_VERSION, ok.archive.schemaVersion)
        assertEquals(1, ok.archive.events.size)
        assertEquals(77L, ok.archive.events[0].songId)
        // v23 archive predates relicArt/songWitness AND the display columns AND
        // songFingerprint — all default.
        assertEquals(emptyList<SanctumArchive.RelicArtRow>(), ok.archive.relicArt)
        assertEquals(emptyList<SanctumArchive.SongWitnessRow>(), ok.archive.songWitness)
        assertNull(ok.archive.events[0].albumDisplayName)
        assertNull(ok.archive.events[0].albumDisplayArtist)
        assertNull(ok.archive.events[0].songFingerprint)
    }

    /**
     * **Load-bearing regression guard (Rite of the Memento Mori Gate 4).** After the
     * Gate 4 co-bump (CURRENT 26 → 27, added `lossLedger`), a v26 field archive (the
     * Stable-Anchor Recovery shape, sealed by a shipped build) MUST still import
     * successfully — walked v26 → v27 by the N-hop chain — rather than newly
     * regressing to SchemaTooOld. The absent `lossLedger` key defaults to empty and
     * union-merges nothing on restore (never erases an on-device loss).
     */
    @Test
    fun v26ArchiveStillImportsAfterMementoMoriBump() {
        assumeTrue(
            "Skipping — build has no SANCTUM_SHARE_KEY_V1 configured",
            BuildConfig.SANCTUM_SHARE_KEY_V1.length == 64,
        )
        val v26Json = """
            {
              "schemaVersion": 26,
              "kid": "v1",
              "issuedSec": 1717000000,
              "listenerName": "stable-anchor cohort",
              "events": [
                {
                  "id": 11,
                  "startTs": 1717000001000,
                  "endTs": 1717000301000,
                  "dayKey": "2026-09-01",
                  "axis": "session",
                  "value": "whole_track",
                  "songId": 21,
                  "albumId": 4,
                  "artistId": "art-1",
                  "deviceKey": "1234:5678",
                  "localHour": 19,
                  "songFingerprint": "puente|gustavo cerati|221400"
                }
              ],
              "relicArt": [],
              "songWitness": []
            }
        """.trimIndent()
        val sealed = SanctumArchiveSealer.seal(v26Json.toByteArray(Charsets.UTF_8))
        val result = SanctumArchiveIo.preview(sealed)

        assertTrue(
            "v26 archive must import Ok after the Memento Mori Gate 4 bump, not " +
                "SchemaTooOld (got ${result::class.simpleName}: $result)",
            result is SanctumArchiveIo.ImportPreview.Ok,
        )
        val ok = result as SanctumArchiveIo.ImportPreview.Ok
        assertEquals(SanctumArchive.CURRENT_SCHEMA_VERSION, ok.archive.schemaVersion)
        assertEquals("sanctum_events must survive the v26 → v27 hop", 1, ok.archive.events.size)
        assertEquals(21L, ok.archive.events[0].songId)
        // A pre-Gate-4 archive carries no lossLedger — defaults to empty, never fabricated.
        assertEquals(
            "v26 → v27 hop must zero-fill lossLedger",
            emptyList<SanctumArchive.LossLedgerRow>(),
            ok.archive.lossLedger,
        )
    }

    /**
     * Round-trip guard for the Gate 4 loss ledger: a `LossLedgerRow` survives
     * export → import byte-equivalent, including the two Open-Hand nullables
     * (`artist`, `firstHeldTs`).
     */
    @Test
    fun lossLedgerSurvivesArchiveRoundTrip() {
        val original = SanctumArchive(
            schemaVersion = SanctumArchive.CURRENT_SCHEMA_VERSION,
            kid = "v1",
            issuedSec = 1717000000L,
            listenerName = "Lord-Regent Marti",
            events = emptyList(),
            lossLedger = listOf(
                SanctumArchive.LossLedgerRow(
                    fingerprint = "Bocanada|Gustavo Cerati|300000",
                    title = "Bocanada",
                    artist = "Gustavo Cerati",
                    firstHeldTs = 1717000100L,
                    detectedTs = 1719592100L,
                ),
                SanctumArchive.LossLedgerRow(
                    fingerprint = "Untitled Grief|null|180000",
                    title = "Untitled Grief",
                    artist = null,        // Open Hand — no artist
                    firstHeldTs = null,   // Open Hand — no first-held stamp
                    detectedTs = 1719592200L,
                ),
            ),
        )
        val serialized = json.encodeToString(original)
        val recovered = json.decodeFromString(SanctumArchive.serializer(), serialized)

        assertEquals(original, recovered)
        assertEquals(2, recovered.lossLedger.size)
        assertEquals("Bocanada", recovered.lossLedger[0].title)
        assertEquals("Gustavo Cerati", recovered.lossLedger[0].artist)
        assertEquals(1717000100L, recovered.lossLedger[0].firstHeldTs)
        assertEquals(1719592100L, recovered.lossLedger[0].detectedTs)
        // Open-Hand nullables survive round-trip.
        assertNull(recovered.lossLedger[1].artist)
        assertNull(recovered.lossLedger[1].firstHeldTs)
    }

    /**
     * Regression guard for the `= emptyList()` default on the new `lossLedger`
     * section: a v26-shaped JSON (no `lossLedger` key) must deserialize without
     * throwing [kotlinx.serialization.MissingFieldException] — the discipline that
     * keeps the v26 → v27 hop reachable.
     */
    @Test
    fun v26JsonDeserializesWithoutMissingFieldException() {
        val v26Json = """
            {
              "schemaVersion": 26,
              "kid": "v1",
              "issuedSec": 1717000000,
              "listenerName": "stable-anchor cohort",
              "events": [],
              "relicArt": [],
              "songWitness": []
            }
        """.trimIndent()
        val archive = try {
            json.decodeFromString(SanctumArchive.serializer(), v26Json)
        } catch (e: Exception) {
            throw AssertionError(
                "v26 JSON deserialization threw ${e::class.simpleName}: ${e.message}. " +
                    "Probable cause: missing `= emptyList()` default on lossLedger.",
                e,
            )
        }
        assertEquals(
            "lossLedger must default to emptyList when key absent in v26 JSON",
            emptyList<SanctumArchive.LossLedgerRow>(),
            archive.lossLedger,
        )
    }

    /**
     * Round-trip guard for the Gate 1 stable-anchor column: a post-Gate-1
     * `sanctum_events` row with a stamped `songFingerprint` survives export → import
     * byte-equivalent (direct-entity pass-through; no lossy DTO for `sanctum_events`).
     */
    @Test
    fun songFingerprintSurvivesArchiveRoundTrip() {
        val original = SanctumArchive(
            schemaVersion = SanctumArchive.CURRENT_SCHEMA_VERSION,
            kid = "v1",
            issuedSec = 1717000000L,
            listenerName = "Lord-Regent Marti",
            events = listOf(
                SanctumEventEntity(
                    id = 1L,
                    startTs = 1717000001000L,
                    endTs = 1717000301000L,
                    dayKey = "2026-07-04",
                    axis = "session",
                    value = "whole_track",
                    songId = 5L,
                    albumId = 8L,
                    artistId = "art-9",
                    deviceKey = "1234:5678",
                    localHour = 21,
                    albumDisplayName = "Bocanada",
                    albumDisplayArtist = "Gustavo Cerati",
                    songFingerprint = "puente|gustavo cerati|221400",
                ),
            ),
        )
        val serialized = json.encodeToString(original)
        val recovered = json.decodeFromString(SanctumArchive.serializer(), serialized)

        assertEquals(original, recovered)
        assertEquals("puente|gustavo cerati|221400", recovered.events[0].songFingerprint)
    }

    /**
     * Round-trip guard for the G3 display columns: a post-G3 `sanctum_events` row with
     * stamped `albumDisplayName` / `albumDisplayArtist` survives export → import
     * byte-equivalent (direct-entity pass-through; no lossy DTO for `sanctum_events`).
     */
    @Test
    fun displayColumnsSurviveArchiveRoundTrip() {
        val original = SanctumArchive(
            schemaVersion = SanctumArchive.CURRENT_SCHEMA_VERSION,
            kid = "v1",
            issuedSec = 1717000000L,
            listenerName = "Lord-Regent Marti",
            events = listOf(
                SanctumEventEntity(
                    id = 1L,
                    startTs = 1717000001000L,
                    endTs = 1717000301000L,
                    dayKey = "2026-07-03",
                    axis = "session",
                    value = "whole_track",
                    songId = 5L,
                    albumId = 8L,
                    artistId = "art-9",
                    deviceKey = "1234:5678",
                    localHour = 21,
                    albumDisplayName = "Bocanada",
                    albumDisplayArtist = "Gustavo Cerati",
                ),
            ),
        )
        val serialized = json.encodeToString(original)
        val recovered = json.decodeFromString(SanctumArchive.serializer(), serialized)

        assertEquals(original, recovered)
        assertEquals("Bocanada", recovered.events[0].albumDisplayName)
        assertEquals("Gustavo Cerati", recovered.events[0].albumDisplayArtist)
    }

    /**
     * Confirms that a v24 archive sealed and previewed on the same build returns Ok
     * (direct hit, not via the mapper). Regression guard to ensure the mapper branch
     * did not accidentally intercept the same-version path.
     */
    @Test
    fun currentSchemaArchivePreviewsAsOk() {
        assumeTrue(
            "Skipping — build has no SANCTUM_SHARE_KEY_V1 configured",
            BuildConfig.SANCTUM_SHARE_KEY_V1.length == 64,
        )
        val archive = SanctumArchive(
            schemaVersion = SanctumArchive.CURRENT_SCHEMA_VERSION,
            kid = "v1",
            issuedSec = 1L,
            listenerName = "",
            events = emptyList(),
            relicArt = emptyList(),
            songWitness = emptyList(),
        )
        val sealed = SanctumArchiveSealer.seal(
            json.encodeToString(archive).toByteArray(Charsets.UTF_8),
        )
        val result = SanctumArchiveIo.preview(sealed)
        assertTrue(
            "Current-schema archive must preview as Ok (got ${result::class.simpleName}: $result)",
            result is SanctumArchiveIo.ImportPreview.Ok,
        )
        val ok = result as SanctumArchiveIo.ImportPreview.Ok
        assertEquals(SanctumArchive.CURRENT_SCHEMA_VERSION, ok.archive.schemaVersion)
    }
}
