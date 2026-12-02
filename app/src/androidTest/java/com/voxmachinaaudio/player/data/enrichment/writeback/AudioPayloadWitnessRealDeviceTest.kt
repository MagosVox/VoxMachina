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

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * On-device proof of [AudioPayloadWitness.Real] against the REAL
 * `voxmachina_ffmpeg` `.so` loaded exactly as production loads it (Android's
 * normal APK native-library path — `System.loadLibrary` inside the app
 * process), not a raw cross-compiled executable pushed to `/data/local/tmp`
 * (that route was tried first and abandoned for THIS specific emulator:
 * `VoxTablet`/`emulator-5554` is x86_64-native with arm64-v8a served via
 * `libndk_translation.so` binary translation — a raw arm64 gtest executable
 * runs under that translation layer but its `LD_LIBRARY_PATH`-based
 * resolution of the prebuilt, non-system `libavformat.so`/`libavcodec.so`/
 * `libavutil.so` trio does not resolve under the translator, even though
 * the SAME arm64 executable with only NDK system-lib dependencies
 * (`taglib_roundtrip_tests`, statically linked) runs fine — isolating the
 * failure to the translator's handling of externally-supplied `.so`
 * search paths, not general arm64 execution. The APK-native-library path
 * this test uses is the SAME path the shipping app itself relies on, and
 * is unaffected by that translator limitation.
 *
 * Rite of the Attested Identity, Gate 5 Phase C, INV-4. `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6A step 5, §7 INV-4.
 *
 * Reuses `flac_clean.flac` — an already-vendored, real, non-trivial FLAC
 * fixture (`app/src/androidTest/assets/`, used elsewhere by
 * [com.voxmachinaaudio.player.audio.decode.FfmpegCorruptFrameRecoveryProbeTest]
 * and the Faithful Frame gates) — rather than authoring a new fixture.
 *
 * Three properties proven, on the real device/emulator, through the real
 * `voxmachina_ffmpeg` .so:
 *  1. [checksum_is_stable_across_a_real_taglib_tag_rewrite] — the SAME
 *     audio, with its Xiph comment rewritten by the REAL, already-wired
 *     [TaglibNativeBridge] (production code, not a test double), produces
 *     an IDENTICAL checksum. This is the strongest form of the INV-4
 *     property: not merely "the same bytes checksum the same" but "the
 *     actual production tag-write path this witness will run downstream
 *     of does not move the checksum."
 *  2. [checksum_differs_when_the_audio_payload_is_corrupted] — flipping a
 *     trailing byte (audio payload, not the leading Xiph tag block) moves
 *     the checksum.
 *  3. [checksum_of_reports_null_never_a_fabricated_value_for_an_undemuxable_file] —
 *     a truncated, undemuxable file fails closed.
 */
@RunWith(AndroidJUnit4::class)
class AudioPayloadWitnessRealDeviceTest {

    private fun copyAsset(name: String, destName: String): File {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val out = File(ctx.cacheDir, destName)
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { input ->
            out.outputStream().use { input.copyTo(it) }
        }
        return out
    }

    private fun witness(): AudioPayloadWitness.Real {
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        return AudioPayloadWitness.Real(resolver)
    }

    @Test
    fun checksum_is_stable_across_a_real_taglib_tag_rewrite() {
        val original = copyAsset("flac_clean.flac", "witness_original.flac")
        val rewritten = copyAsset("flac_clean.flac", "witness_rewritten.flac")

        // Real, production TaglibNativeBridge round trip: capture the
        // fixture's own tag block, then write it right back — this is a
        // genuine FLAC re-serialization (Xiph comment block rebuilt from
        // taglib's own model), so any accidental audio-payload disturbance
        // in the real write path would show up here, not just a synthetic
        // byte-diff test would catch.
        val captureFd = ParcelFileDescriptor.open(rewritten, ParcelFileDescriptor.MODE_READ_ONLY)
        val blob = TaglibNativeBridge.captureCompleteTag(captureFd.detachFd())
        assertNotNull("captureCompleteTag must succeed on the real fixture", blob)

        val writeFd = ParcelFileDescriptor.open(rewritten, ParcelFileDescriptor.MODE_READ_WRITE)
        val wrote = TaglibNativeBridge.writeTag(writeFd.detachFd(), blob!!)
        assertTrue("writeTag must succeed", wrote)

        val w = witness()
        val checksumOriginal = runBlocking { w.checksumOf(Uri.fromFile(original)) }
        val checksumRewritten = runBlocking { w.checksumOf(Uri.fromFile(rewritten)) }

        assertNotNull("checksum of original must be computed", checksumOriginal)
        assertNotNull("checksum of tag-rewritten file must be computed", checksumRewritten)
        assertEquals(
            "demux-payload checksum must be IDENTICAL across a real taglib capture+write round trip (INV-4)",
            checksumOriginal,
            checksumRewritten,
        )
    }

    @Test
    fun checksum_differs_when_the_audio_payload_is_corrupted() {
        val original = copyAsset("flac_clean.flac", "witness_corrupt_original.flac")
        val corrupted = copyAsset("flac_clean.flac", "witness_corrupt_target.flac")

        // Flip the trailing byte — well past the leading STREAMINFO/Xiph
        // comment blocks for this fixture, landing in the FLAC frame data.
        RandomAccessFileFlipLastByte(corrupted)

        val w = witness()
        val checksumOriginal = runBlocking { w.checksumOf(Uri.fromFile(original)) }
        val checksumCorrupted = runBlocking { w.checksumOf(Uri.fromFile(corrupted)) }

        assertNotNull(checksumOriginal)
        assertNotNull(checksumCorrupted)
        assertNotEquals(
            "corrupting a trailing (audio-payload) byte must move the checksum",
            checksumOriginal,
            checksumCorrupted,
        )
    }

    @Test
    fun checksum_of_reports_null_never_a_fabricated_value_for_an_undemuxable_file() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val truncated = File(ctx.cacheDir, "witness_truncated.flac")
        truncated.writeBytes("fLaC-not-actually-a-container".toByteArray())

        val checksum = runBlocking { witness().checksumOf(Uri.fromFile(truncated)) }
        assertNull(
            "an undemuxable file must report null, never a fabricated checksum",
            checksum,
        )
    }

    private fun RandomAccessFileFlipLastByte(file: File) {
        java.io.RandomAccessFile(file, "rw").use { raf ->
            val pos = raf.length() - 1
            raf.seek(pos)
            val b = raf.readByte()
            raf.seek(pos)
            raf.writeByte((b.toInt() xor 0xFF) and 0xFF)
        }
    }
}
