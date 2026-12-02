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

package com.voxmachinaaudio.player.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Truthful Codec Index — pins the A2DP codec-type decode table to the canonical
 * AOSP `BluetoothCodecConfig.SOURCE_CODEC_TYPE_*` constants.
 *
 * The pre-rite table was off-by-one from index 5: it mapped `5→OPUS, 6→SAMSUNG_SCALABLE,
 * 7→APTX_ADAPTIVE`, but AOSP defines `LC3=5, OPUS=6`, and `MAX=7` is a sentinel (not a codec).
 * Verified against `packages/modules/Bluetooth/framework/.../BluetoothCodecConfig.java`
 * (2026-06-29). Left unpinned, the table is a latent false witness: an LC3 link would render
 * "Opus" and an Opus link would render "Samsung SSC" the day the reflective `getCodecStatus`
 * path ever succeeds.
 *
 * Two parts, because the table has TWO doors kept deliberately separate (complete-segregation
 * discipline — the service must not import `bt/` internals):
 *
 *   1. Behavioural proof of [BtRouteRepository.Companion.mapBluetoothCodecTypeToEnum] (the
 *      route-build door) — a pure function, exercised directly.
 *   2. Source-structural guard on `PlaybackService.mapBtCodecType` (the codec-shift broadcast
 *      door) — a private method on an Android `Service`, not pure-JVM reachable; the duplicate
 *      is pinned by source so the two doors cannot drift apart. Precedent for the source-grep
 *      witness: [com.voxmachinaaudio.player.heretical.ReleasedTrackTeardownSourceGrepTest].
 *
 * Every assertion below is RED against the pre-rite source — load-bearing.
 */
class BtCodecDecodeTableTest {

    // ── Part 1 — behavioural: BtRouteRepository companion (route-build door) ──────────────────

    @Test
    fun `indices 0 through 6 map to the canonical AOSP codecs`() {
        assertEquals("0 = SOURCE_CODEC_TYPE_SBC", BtCodec.SBC, BtRouteRepository.mapBluetoothCodecTypeToEnum(0))
        assertEquals("1 = SOURCE_CODEC_TYPE_AAC", BtCodec.AAC, BtRouteRepository.mapBluetoothCodecTypeToEnum(1))
        assertEquals("2 = SOURCE_CODEC_TYPE_APTX", BtCodec.APTX, BtRouteRepository.mapBluetoothCodecTypeToEnum(2))
        assertEquals("3 = SOURCE_CODEC_TYPE_APTX_HD", BtCodec.APTX_HD, BtRouteRepository.mapBluetoothCodecTypeToEnum(3))
        assertEquals("4 = SOURCE_CODEC_TYPE_LDAC", BtCodec.LDAC, BtRouteRepository.mapBluetoothCodecTypeToEnum(4))
        assertEquals(
            "5 = SOURCE_CODEC_TYPE_LC3 (NOT Opus — this was the off-by-one lie)",
            BtCodec.LC3,
            BtRouteRepository.mapBluetoothCodecTypeToEnum(5),
        )
        assertEquals(
            "6 = SOURCE_CODEC_TYPE_OPUS (NOT Samsung Scalable — the off-by-one lie)",
            BtCodec.OPUS,
            BtRouteRepository.mapBluetoothCodecTypeToEnum(6),
        )
    }

    @Test
    fun `index 7 (MAX sentinel) resolves to UNKNOWN, never a fabricated codec`() {
        // AOSP SOURCE_CODEC_TYPE_MAX = 7 is a sentinel, not a codec. The pre-rite table
        // fabricated 7 -> APTX_ADAPTIVE. It must resolve to honest UNKNOWN.
        assertEquals(BtCodec.UNKNOWN, BtRouteRepository.mapBluetoothCodecTypeToEnum(7))
    }

    @Test
    fun `INVALID and out-of-range codec types resolve to UNKNOWN`() {
        assertEquals(
            "SOURCE_CODEC_TYPE_INVALID (1_000_000) → UNKNOWN",
            BtCodec.UNKNOWN,
            BtRouteRepository.mapBluetoothCodecTypeToEnum(1_000_000),
        )
        assertEquals(BtCodec.UNKNOWN, BtRouteRepository.mapBluetoothCodecTypeToEnum(8))
        assertEquals(BtCodec.UNKNOWN, BtRouteRepository.mapBluetoothCodecTypeToEnum(99))
        assertEquals(BtCodec.UNKNOWN, BtRouteRepository.mapBluetoothCodecTypeToEnum(-1))
    }

    @Test
    fun `dormant vendor codecs are never emitted by the table`() {
        // SAMSUNG_SCALABLE / APTX_ADAPTIVE are kept as enum members (Regent ruling 2026-06-29)
        // but are unreachable-by-construction: no integer in the full int range produces them,
        // because they have no standard AOSP constant. Sweep the bytes 0..255 plus INVALID.
        val produced = (0..255).map { BtRouteRepository.mapBluetoothCodecTypeToEnum(it) }.toSet() +
            BtRouteRepository.mapBluetoothCodecTypeToEnum(1_000_000)
        assertFalse(
            "BtCodec.SAMSUNG_SCALABLE must be dormant — no honest code path emits it",
            produced.contains(BtCodec.SAMSUNG_SCALABLE),
        )
        assertFalse(
            "BtCodec.APTX_ADAPTIVE must be dormant — no honest code path emits it",
            produced.contains(BtCodec.APTX_ADAPTIVE),
        )
    }

    // ── Part 2 — source-structural: PlaybackService.mapBtCodecType (codec-shift door) ─────────

    @Test
    fun `PlaybackService codec-shift twin matches the canonical table`() {
        val src = strippedSource(
            "src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt",
        )
        // The twin must carry the corrected indices …
        assertTrue(
            "PlaybackService.mapBtCodecType must map 5 -> BtCodec.LC3 (canonical AOSP)",
            src.contains("5 -> BtCodec.LC3"),
        )
        assertTrue(
            "PlaybackService.mapBtCodecType must map 6 -> BtCodec.OPUS (canonical AOSP)",
            src.contains("6 -> BtCodec.OPUS"),
        )
        // … and must NOT carry the off-by-one lie or fabricated vendor slots.
        assertFalse(
            "The pre-rite off-by-one (5 -> BtCodec.OPUS) must not survive in the codec-shift door",
            src.contains("5 -> BtCodec.OPUS"),
        )
        assertFalse(
            "PlaybackService must not emit the dormant vendor codecs — they have no AOSP index",
            src.contains("BtCodec.SAMSUNG_SCALABLE") || src.contains("BtCodec.APTX_ADAPTIVE"),
        )
    }

    // ── helpers (comment-stripped source read; mirrors ReleasedTrackTeardownSourceGrepTest) ───

    private fun strippedSource(rel: String): String {
        val raw = readSource(rel)
        val noBlock = raw.replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        return noBlock.lineSequence().joinToString("\n") { line ->
            val i = line.indexOf("//")
            if (i >= 0) line.substring(0, i) else line
        }
    }

    private fun readSource(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }
}
