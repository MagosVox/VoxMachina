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

package com.voxmachinaaudio.player.audio.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [SourceMetadataFactory.ffmpegCodecToEngineName].
 *
 * Focused on the codec-label map: verifies every curated arm returns its expected
 * engine-standard label (no raw codec-name leaks through the `else` arm).
 *
 * Rite of the Discerned Voices: asserts that all four WMA music flavors
 * (wmav1/wmav2/wmapro/wmalossless) collapse to "WMA" — lossless vs lossy
 * is carried by CodecClass → badge, not the label (WavPack precedent).
 *
 * Law SR6: [com.voxmachinaaudio.player.heretical.diagnostics.HereticalSourceTruthFactory]
 * carries a verbatim mirror of this map; parity is enforced by
 * [HereticalSourceTruthParityTest.forFfmpeg codec labels match expected engine names].
 */
class SourceMetadataFactoryCodecLabelTest {

    // ── Existing curated entries (regression guard) ───────────────────────────────────

    @Test
    fun `alac returns ALAC`() {
        assertEquals("ALAC", SourceMetadataFactory.ffmpegCodecToEngineName("alac"))
    }

    @Test
    fun `mp3 returns MP3`() {
        assertEquals("MP3", SourceMetadataFactory.ffmpegCodecToEngineName("mp3"))
    }

    @Test
    fun `mp3float returns MP3`() {
        assertEquals("MP3", SourceMetadataFactory.ffmpegCodecToEngineName("mp3float"))
    }

    @Test
    fun `aac returns AAC`() {
        assertEquals("AAC", SourceMetadataFactory.ffmpegCodecToEngineName("aac"))
    }

    @Test
    fun `aac_fixed returns AAC`() {
        assertEquals("AAC", SourceMetadataFactory.ffmpegCodecToEngineName("aac_fixed"))
    }

    @Test
    fun `vorbis returns Vorbis`() {
        assertEquals("Vorbis", SourceMetadataFactory.ffmpegCodecToEngineName("vorbis"))
    }

    @Test
    fun `opus returns Opus`() {
        assertEquals("Opus", SourceMetadataFactory.ffmpegCodecToEngineName("opus"))
    }

    @Test
    fun `wavpack returns WavPack`() {
        assertEquals("WavPack", SourceMetadataFactory.ffmpegCodecToEngineName("wavpack"))
    }

    @Test
    fun `ape returns APE`() {
        assertEquals("APE", SourceMetadataFactory.ffmpegCodecToEngineName("ape"))
    }

    @Test
    fun `flac returns FLAC`() {
        assertEquals("FLAC", SourceMetadataFactory.ffmpegCodecToEngineName("flac"))
    }

    @Test
    fun `pcm_s16le returns PCM`() {
        assertEquals("PCM", SourceMetadataFactory.ffmpegCodecToEngineName("pcm_s16le"))
    }

    @Test
    fun `pcm_s32le returns PCM`() {
        assertEquals("PCM", SourceMetadataFactory.ffmpegCodecToEngineName("pcm_s32le"))
    }

    @Test
    fun `else arm uppercases unknown codec`() {
        // Ensures the else branch uppercases rather than crashing; also confirms WMA flavors
        // do NOT fall through to this arm (their curated entries are asserted below).
        assertEquals("SOME_UNKNOWN_CODEC", SourceMetadataFactory.ffmpegCodecToEngineName("some_unknown_codec"))
    }

    // ── Rite of the Discerned Voices: WMA family entries ─────────────────────────────
    //
    // All four music-capable WMA decoders map to the single family label "WMA".
    // Without these entries the `else` arm would surface "WMAV1", "WMAPRO",
    // "WMALOSSLESS" etc. as raw codec strings — a truth-surface violation.
    //
    // Note: wmavoice is intentionally absent (Regent ruling 2026-06-22: speech codec,
    // off-mission). It falls through to the `else` arm and uppercases to "WMAVOICE" —
    // acceptable because wmavoice is not a built decoder in the engine.

    @Test
    fun `wmav1 returns WMA`() {
        assertEquals("WMA", SourceMetadataFactory.ffmpegCodecToEngineName("wmav1"))
    }

    @Test
    fun `wmav2 returns WMA`() {
        assertEquals("WMA", SourceMetadataFactory.ffmpegCodecToEngineName("wmav2"))
    }

    @Test
    fun `wmapro returns WMA`() {
        assertEquals("WMA", SourceMetadataFactory.ffmpegCodecToEngineName("wmapro"))
    }

    @Test
    fun `wmalossless returns WMA`() {
        assertEquals("WMA", SourceMetadataFactory.ffmpegCodecToEngineName("wmalossless"))
    }
}
