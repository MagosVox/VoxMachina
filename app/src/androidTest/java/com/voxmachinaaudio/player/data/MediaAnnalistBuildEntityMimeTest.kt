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

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.data.scan.ScanItem
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Instrumented path-level regression test for the SAF-walker MIME resolution
 * chain in [MediaAnnalist.buildEntity] — Rite of the True Sigil Gate 1.
 *
 * **Placement is `androidTest/`, not `test/`** (Logis P0 rev1→rev2 closure):
 * `buildEntity` exits at `context ?: return null` (line 890) before the MIME
 * resolution code, and performs a live `ContentResolver.openFileDescriptor`
 * precheck at line 900 against `scanItem.documentUri`. A pure-JVM unit test
 * cannot satisfy either gate. This instrumented variant supplies a real
 * `Context` via [ApplicationProvider] and a `file://` URI pointing at a tiny
 * stub file the test writes to the app's cacheDir — same-process
 * `openFileDescriptor` accepts file:// URIs within the test app's own
 * sandbox without `FileUriExposedException`.
 *
 * **TA1 (what is tested):** the priority-inverted `?:` chain at
 * [MediaAnnalist.kt:911-914] correctly filters the closed SAF unknown-MIME
 * sentinel class — blank string, `"application/octet-stream"`, MIME wildcard —
 * and falls through to `NICHE_EXTENSIONS[ext]`, then to the generic
 * `audio/<asterisk>` (soft-audio FFmpeg-hint) default. The
 * stored entity's `mimeType` field reflects the corrected value.
 *
 * **TA2 (what user-observable behavior is protected):** WavPack/APE/etc.
 * niche audio files discovered by the SAF filesystem walker no longer
 * arrive in the library carrying `application/octet-stream` — they get
 * their canonical NICHE_EXTENSIONS MIME, which the filter chip's
 * `formatLabel` then renders correctly. Without this fix, the Library
 * Format filter chip displays them as `"OCTET-STREAM"`.
 *
 * **TA3 (what semantics are preserved):**
 *   - `NICHE_EXTENSIONS` is the canonical extension→MIME mapping for
 *     formats Android's system MIME registry does not recognize.
 *   - The sentinel-class filter is a **closed class** — exactly three
 *     values (blank string, `application/octet-stream`, MIME wildcard),
 *     not a regex; any other non-null MIME passes through verbatim.
 *   - Null SAF MIME continues to fall through to NICHE (existing behavior;
 *     defense-in-depth regression anchor).
 *   - The MS-seed path at [MediaAnnalist.kt:1168-1170] is untouched and
 *     retains its NICHE-first priority order (already correct pre-rite).
 */
@RunWith(AndroidJUnit4::class)
class MediaAnnalistBuildEntityMimeTest {

    // Constructed via concatenation to keep the literal asterisk-slash-asterisk
    // sequence out of source bytes — Kotlin's lexer mis-tokenizes that sequence
    // adjacent to certain KDoc contexts even inside string literals.
    private val WILDCARD_MIME: String = "*" + "/" + "*"

    private lateinit var ctx: Context
    private lateinit var stubFile: File
    private lateinit var stubUri: Uri
    private lateinit var annalist: MediaAnnalist
    private lateinit var happyPathAnnalist: MediaAnnalist

    /**
     * Stub probe injected into [happyPathAnnalist] so `extractViaFfmpegUri`
     * returns non-null [FidelityProbeResult] (Errant E1 rev6→rev7 closure —
     * exercises the post-`extractMetadata`-success branch rather than every
     * case routing through `uriFallback`). The probe's MIME parameter is
     * intentionally ignored — the rite-critical invariant is that the
     * entity's stored `mimeType` field reflects the local `mimeType` val
     * captured at line 911, not anything the probe returns; identifiable
     * title/sampleRate values prove the post-fallback success branch was
     * taken without conflating that with the rite's MIME invariant.
     */
    private val fakeProbe = object : SourceFidelityProbe(contentResolver = null) {
        override suspend fun probe(uri: android.net.Uri?, mimeType: String?): FidelityProbeResult? =
            FidelityProbeResult(
                sampleRateHz = 44100,
                bitDepth = 16,
                durationMs = 1234L,
                title = "FakeProbedTitle",
                artist = "FakeProbedArtist",
                album = "FakeProbedAlbum",
                year = 2026,
            )
    }

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        // Same-process file:// works in androidTest; openFileDescriptor will
        // accept the URI without FileUriExposedException because no IPC.
        stubFile = File(ctx.cacheDir, "true_sigil_stub.bin").apply {
            parentFile?.mkdirs()
            // Tiny non-empty content. For [annalist] (no probe): the niche
            // extractors fail magic-byte checks → `extractMetadata` returns a
            // fallback `TrackMetadata` from `uriFallback`; the rite's
            // `?:` chain at MediaAnnalist:271-277 is fully exercised before
            // any extractor runs. For [happyPathAnnalist] (with [fakeProbe]):
            // `extractViaFfmpegUri` returns the probe's canned result rather
            // than falling back, exercising the post-success entity-build path.
            writeBytes(ByteArray(16))
        }
        stubUri = Uri.fromFile(stubFile)
        annalist = MediaAnnalist(context = ctx)
        happyPathAnnalist = MediaAnnalist(
            sourceFidelityProbe = fakeProbe,
            context = ctx,
        )
    }

    @After
    fun tearDown() {
        stubFile.delete()
    }

    private fun scanItemWith(mimeType: String?, displayName: String): ScanItem =
        ScanItem(
            documentUri = stubUri,
            displayName = displayName,
            size = stubFile.length(),
            mimeType = mimeType,
            lastModified = 0L,
            parentDocId = "test-parent",
            treeAuthority = "test-authority",
        )

    // --- I1: sentinel-class filtering -----------------------------------

    @Test
    fun wv_with_octet_stream_sentinel_stores_audio_x_wavpack() = runBlocking {
        val result = annalist.buildEntity(
            scanItemWith("application/octet-stream", "track.wv")
        )
        assertEquals("audio/x-wavpack", result?.mimeType)
    }

    @Test
    fun wv_with_blank_sentinel_stores_audio_x_wavpack() = runBlocking {
        val result = annalist.buildEntity(
            scanItemWith("", "track.wv")
        )
        assertEquals("audio/x-wavpack", result?.mimeType)
    }

    @Test
    fun wv_with_wildcard_sentinel_stores_audio_x_wavpack() = runBlocking {
        val result = annalist.buildEntity(
            scanItemWith(WILDCARD_MIME, "track.wv")
        )
        assertEquals("audio/x-wavpack", result?.mimeType)
    }

    // I1 extended to other niche extensions — sentinel-class filter is
    // format-agnostic; one representative per extension confirms the
    // generic claim.

    @Test
    fun dsf_with_octet_stream_sentinel_stores_audio_dsf() = runBlocking {
        val result = annalist.buildEntity(
            scanItemWith("application/octet-stream", "track.dsf")
        )
        assertEquals("audio/dsf", result?.mimeType)
    }

    @Test
    fun ape_with_octet_stream_sentinel_stores_audio_x_ape() = runBlocking {
        val result = annalist.buildEntity(
            scanItemWith("application/octet-stream", "track.ape")
        )
        assertEquals("audio/x-ape", result?.mimeType)
    }

    // --- I2: legitimate MIMEs pass through ------------------------------

    @Test
    fun opus_with_legitimate_mime_passes_through_verbatim() = runBlocking {
        // NICHE_EXTENSIONS["opus"] = "audio/opus", same as SAF-provided
        // here, so this also confirms verbatim pass-through doesn't
        // overwrite with NICHE.
        val result = annalist.buildEntity(
            scanItemWith("audio/opus", "track.opus")
        )
        assertEquals("audio/opus", result?.mimeType)
    }

    @Test
    fun flac_with_legitimate_mime_passes_through_verbatim() = runBlocking {
        val result = annalist.buildEntity(
            scanItemWith("audio/flac", "track.flac")
        )
        assertEquals("audio/flac", result?.mimeType)
    }

    @Test
    fun unknown_extension_with_legitimate_mime_passes_through() = runBlocking {
        // Confirms a non-NICHE extension with a non-sentinel MIME is
        // honored verbatim, not overwritten.
        val result = annalist.buildEntity(
            scanItemWith("audio/x-unknown-future", "track.future")
        )
        assertEquals("audio/x-unknown-future", result?.mimeType)
    }

    // --- I3: null MIME falls through to NICHE ---------------------------

    @Test
    fun wv_with_null_mime_falls_through_to_niche() = runBlocking {
        val result = annalist.buildEntity(
            scanItemWith(null, "track.wv")
        )
        assertEquals("audio/x-wavpack", result?.mimeType)
    }

    @Test
    fun dff_with_null_mime_falls_through_to_niche() = runBlocking {
        val result = annalist.buildEntity(
            scanItemWith(null, "track.dff")
        )
        assertEquals("audio/dff", result?.mimeType)
    }

    // --- Edge: extensionless file + sentinel MIME -----------------------

    @Test
    fun extensionless_with_sentinel_falls_through_to_audio_star() = runBlocking {
        // Acknowledged behavior change (Errant E-P2-3 §Risk closure):
        // pre-fix this would have stored "application/octet-stream";
        // post-fix the sentinel is filtered + NICHE lookup misses
        // (empty ext) → "audio/*" soft-audio FFmpeg hint.
        val result = annalist.buildEntity(
            scanItemWith("application/octet-stream", "noextfile")
        )
        assertEquals("audio/*", result?.mimeType)
    }

    // --- Errant E1 rev6→rev7 closure: happy-path coverage ----------------
    //
    // The cases above all route through `uriFallback` in `extractMetadata`
    // (the native probes fail magic-byte checks on a 16-byte stub; with no
    // [SourceFidelityProbe] injected, `extractViaFfmpegUri` immediately
    // returns `uriFallback`). They correctly exercise the `?:` chain at
    // MediaAnnalist:271-277 but never the post-success entity-build path.
    // The cases below use [happyPathAnnalist] — same fixture file, but
    // [fakeProbe] returns canned non-null [FidelityProbeResult] so the
    // post-success branch at MediaAnnalist:300-323 runs end-to-end. The
    // probed title/sampleRate values confirm the success branch was taken;
    // the mimeType assertion confirms the rite's invariant survives that
    // branch unchanged.

    @Test
    fun flac_legitimate_mime_happy_path_stores_correct_mime_and_probed_title() = runBlocking {
        val result = happyPathAnnalist.buildEntity(
            scanItemWith("audio/flac", "track.flac")
        )
        // Rite-critical invariant — mimeType reflects local val, not anything
        // the probe might have returned. (extractViaFfmpegUri overwrites
        // meta.mimeType with the passed-in param — so this also
        // proves the param-mime threading is correct.)
        assertEquals("audio/flac", result?.mimeType)
        // Proves the post-extractMetadata-success branch ran. If we'd routed
        // through uriFallback, title would be the filename stem "track", not
        // the probed value.
        assertEquals("FakeProbedTitle", result?.title)
        assertEquals(44100, result?.sampleRate)
        assertEquals(16, result?.bitDepth)
    }

    @Test
    fun wv_octet_sentinel_happy_path_stores_niche_and_probed_title() = runBlocking {
        // .wv routes through extractWavpackUri first → throws on the 16-byte
        // stub → ?: falls to extractViaFfmpegUri → fakeProbe returns canned
        // meta → entity built with mimeType = local var (NICHE for .wv) and
        // title from probe. Sentinel filter + post-success branch both proven.
        val result = happyPathAnnalist.buildEntity(
            scanItemWith("application/octet-stream", "track.wv")
        )
        assertEquals("audio/x-wavpack", result?.mimeType)
        assertEquals("FakeProbedTitle", result?.title)
        assertEquals("FakeProbedArtist", result?.artist)
    }
}
