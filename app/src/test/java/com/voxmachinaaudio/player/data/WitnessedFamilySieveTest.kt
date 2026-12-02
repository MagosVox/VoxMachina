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

import com.voxmachinaaudio.player.common.CodecClass
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of the Witnessed Family — G1, campaign §3.2.6: the bit-perfect scan's MIME sieve reads
 * the stored codec first. Driven through [BitPerfectScannerHarness] (the probe and the engine
 * verdict are seams; the partition is production's).
 */
class WitnessedFamilySieveTest {

    private fun song(id: Long, mime: String?, codec: String?) = Song(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 300_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        mimeType = mime,
        dateModified = 1_000L,
        fileSize = 10_000_000L,
        codec = codec,
    )

    private val lossless = BitPerfectScanner.SourceSpec(48_000, 2, 24, CodecClass.LOSSLESS)

    /**
     * TA1 (what tested): scans songs typed `audio/mpeg` (and `audio/aac`, `audio/opus`) whose stored
     *   codec is `truehd`, `mlp`, `flac` or `pcm_s16le`; asserts each reaches the probe and, with a
     *   lossless probe verdict, is listed capable.
     * TA2 (user-observable): a TrueHD `.m4a` that Android types `audio/mpeg` is listed by the
     *   bit-perfect scan instead of being refused unread.
     * TA3 (semantics): campaign §3.2.6; I2 (the row's class follows its stored codec).
     */
    @Test
    fun `a lossless stored codec under a lossy-only MIME reaches the probe`() = runTest {
        val songs = listOf(
            song(1L, "audio/mpeg", "truehd"),
            song(2L, "audio/mpeg", "mlp"),
            song(3L, "audio/aac", "flac"),
            song(4L, "audio/opus", "pcm_s16le"),
        )
        val harness = BitPerfectScannerHarness(
            probeMap = songs.associate { it.id to lossless },
            bitPerfect = { true },
            dacConnected = true,
        )
        harness.scan(songs)
        assertEquals(4, harness.probeCallCount.get())
        assertEquals(songs.map { it.id }.toSet(), harness.results.value.map { it.id }.toSet())
    }

    /**
     * TA1 (what tested): scans songs typed with each of the five raw lossy MIMEs whose stored codec
     *   is null, lossy (`mp3`, `aac`, `ac3`, `dts`) or a name outside the codec table; asserts none
     *   reaches the probe and none is listed.
     * TA2 (user-observable): the scan stays as fast as today on MP3/AAC/Opus libraries; a row with
     *   no stored codec is sieved exactly as before.
     * TA3 (semantics): Rite of the Hastened Verdict sieve contract, unchanged for every row whose
     *   stored codec is not LOSSLESS or UNCOMPRESSED (G1 brief, deliverable 9).
     */
    @Test
    fun `no stored codec, or a lossy or unknown one, is sieved by MIME as before`() = runTest {
        val mimes = listOf("audio/mpeg", "audio/mp3", "audio/aac", "audio/vorbis", "audio/opus")
        val codecs = listOf(null, "mp3", "aac", "ac3", "dts", "some_future_decoder")
        var id = 0L
        val songs = mimes.flatMap { mime -> codecs.map { codec -> song(++id, mime, codec) } }
        val harness = BitPerfectScannerHarness(
            probeMap = songs.associate { it.id to lossless },
            bitPerfect = { true },
            dacConnected = true,
        )
        harness.scan(songs)
        assertEquals(0, harness.probeCallCount.get())
        assertEquals(0, harness.results.value.size)
    }
}
