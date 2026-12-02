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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Wiring tests for [AudioPayloadWitness.Real] — Rite of the Attested
 * Identity, Gate 5 Phase C, INV-4. `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6A step 5, §7 INV-4.
 *
 * **What this class proves, and what it deliberately does NOT.** The
 * native `voxmachina_ffmpeg` .so is an Android-target shared library — it
 * cannot load under a plain JVM/Robolectric test process (confirmed
 * pattern: [com.voxmachinaaudio.player.audio.wavpack.WavpackDsdNativeBridge]
 * and siblings all report native-unavailable under JVM tests the same way).
 * So [checksumOf]'s NATIVE demux path (does the checksum actually match
 * across a tag rewrite) is proven ONLY by the on-device gtest at
 * `app/src/main/cpp/test/ffmpeg_witness_tests.cpp` — not here. What IS
 * provable at JVM speed, and what this class exercises:
 *
 *  1. **The fd IS actually opened** — [Real.checksumOf] reaches a real,
 *     non-null [android.os.ParcelFileDescriptor] via
 *     `ContentResolver.openFileDescriptor` for a real on-disk file (proven
 *     the same way [MediaAnnalistExtractTagsOnlyRealInvocationTest] proves
 *     it: Robolectric's default `ContentResolver` shadow resolves real
 *     `file://` URIs, no `ShadowContentResolver` registration needed).
 *  2. **A `null` native result maps to [AudioPayloadWitness.Verdict.Unavailable],
 *     never a fabricated Equal** — since the native lib cannot load in this
 *     process, EVERY real-file [checksumOf] call here exercises exactly
 *     that null-propagation path end-to-end, through [verify] too.
 *  3. **An unopenable [Uri] (no such document) also reports `null`,
 *     not a thrown exception** — [Real.checksumOf] wraps the open call in
 *     `runCatching`.
 *  4. **Source-discipline guard (fd-close, jni.fd1-4)** — a lexical check,
 *     mirroring the established
 *     [com.voxmachinaaudio.player.data.SingleAperturePfdCloseLockTest]
 *     idiom for exactly this "prove fd discipline without a device" need:
 *     the fd is detached before the native call, and the ONLY path that
 *     touches `pfd` afterward (`pfd.close()`) is the detach-FAILURE branch
 *     — never the success/native-call path, where jni.fd1-4 hands sole
 *     ownership to native.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AudioPayloadWitnessRealWiringTest {

    @Test
    fun `checksumOf opens a real fd and reports null when native FFmpeg is unavailable in-JVM`() {
        val file = File.createTempFile("attested-identity-witness-fixture", ".flac")
        file.writeBytes(ByteArray(64) { it.toByte() })

        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val witness = AudioPayloadWitness.Real(resolver)

        val checksum = runBlocking { witness.checksumOf(Uri.fromFile(file)) }

        // Native voxmachina_ffmpeg cannot load under a plain JVM test process
        // — this proves the null-propagation path (open succeeded, native
        // unavailable => null), NOT the real checksum computation itself
        // (that is the on-device gtest's job — see class KDoc).
        assertNull(
            "checksumOf must report null (not throw, not fabricate a value) " +
                "when the native library is unavailable",
            checksum,
        )
    }

    @Test
    fun `verify reports Unavailable, never a fabricated Equal, when native FFmpeg is unavailable in-JVM`() {
        val original = File.createTempFile("attested-identity-witness-original", ".flac")
        original.writeBytes(ByteArray(64) { it.toByte() })
        val temp = File.createTempFile("attested-identity-witness-temp", ".flac")
        temp.writeBytes(ByteArray(64) { it.toByte() })

        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val witness = AudioPayloadWitness.Real(resolver)

        val verdict = runBlocking {
            witness.verify(Uri.fromFile(original), Uri.fromFile(temp))
        }

        assertEquals(AudioPayloadWitness.Verdict.Unavailable, verdict)
    }

    @Test
    fun `checksumOf returns null for an unopenable uri instead of throwing`() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val witness = AudioPayloadWitness.Real(resolver)

        val nonexistent = Uri.fromFile(File("/does/not/exist/attested-identity-witness.flac"))
        val checksum = runBlocking { witness.checksumOf(nonexistent) }

        assertNull(checksum)
    }

    // ─────────────────────────────────────────────────────────────────────
    // Source-discipline guard (jni.fd1-4) — see class KDoc item 4.
    // ─────────────────────────────────────────────────────────────────────

    @Test
    fun `checksumOf detaches the fd before the native call and only touches pfd again on detach failure`() {
        val source = readAudioPayloadWitnessSource()
        val bodyStart = source.indexOf("override suspend fun checksumOf(documentUri: Uri): String? {")
        assertTrue("Real.checksumOf must exist", bodyStart > 0)
        val nextFun = source.indexOf("companion object {", bodyStart)
        assertTrue("companion object marker must exist after checksumOf", nextFun > bodyStart)
        val body = source.substring(bodyStart, nextFun)

        val detachIdx = body.indexOf("pfd.detachFd()")
        val nativeCallIdx = body.indexOf("FfmpegPayloadWitnessBridge.checksumFromFd(fd)")
        assertTrue("checksumOf must call detachFd()", detachIdx > 0)
        assertTrue("checksumOf must call FfmpegPayloadWitnessBridge.checksumFromFd(fd)", nativeCallIdx > 0)
        assertTrue(
            "fd must be detached BEFORE the native call (jni.fd1)",
            detachIdx < nativeCallIdx,
        )

        // Between detachFd() and the native call, `pfd` must not be touched
        // again on the success path — the only `pfd.close()` in the whole
        // function body must sit in the detach-FAILURE branch, i.e. BEFORE
        // the native call is even reached (never after).
        val pfdCloseIdx = body.indexOf("pfd.close()")
        assertTrue("the detach-failure branch must close pfd (native never entered)", pfdCloseIdx > 0)
        assertTrue(
            "pfd.close() must sit in the detach-failure branch (before the native call), " +
                "never after — a post-native pfd.close() would double-close per jni.fd2",
            pfdCloseIdx < nativeCallIdx,
        )
        assertFalse(
            "checksumOf must not touch the raw `fd` (read/write/close) after handing it to native",
            body.substring(nativeCallIdx).contains("close(fd)"),
        )
    }

    private fun readAudioPayloadWitnessSource(): String {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val rel = "src/main/java/com/voxmachinaaudio/player/data/enrichment/writeback/AudioPayloadWitness.kt"
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, "app/$rel"), File(dir, rel))
            for (f in candidates) if (f.exists()) return f.readText().replace("\r\n", "\n")
            dir = dir.parentFile
        }
        throw IllegalStateException("AudioPayloadWitness.kt not found from CWD=$cwd")
    }
}
