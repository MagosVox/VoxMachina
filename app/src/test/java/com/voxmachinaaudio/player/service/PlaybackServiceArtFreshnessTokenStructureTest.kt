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

package com.voxmachinaaudio.player.service

import android.graphics.Bitmap
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Gate 3 (Rite of the Unfading Ikon) BEHAVIORAL witness — mtime-aware memo invalidation
 * in [ArtBitmapMemo], the class [PlaybackService.loadAlbumArtIfNeeded] delegates its
 * cache to.
 *
 * ## Problem
 * Gate 1 (atomic unique-temp writes) and Gate 2 (data-layer liveness sweep) restore a
 * dead-but-latched `cacheDir/art/{id}.jpg` by REWRITING IT IN PLACE — same path string,
 * new bytes, new mtime. A URI-string-only memo cannot see that, so a healed file would
 * never be re-read for the lifetime of the service instance's cache: the notification,
 * lock-screen, AND home-screen widget (fed the same decoded bitmap via
 * `MediaSession.metadata` → `onMetadataChanged` → `LesserWitnessController.persistAlbumArt`)
 * would all keep serving the stale pre-heal bitmap indefinitely.
 *
 * ## Fix
 * [ArtBitmapMemo.freshnessToken] returns the local file's `lastModified()` when the URI is
 * an absolute path under the given `cacheDir/art/` (the one directory Gate 1/2 rewrite in
 * place), else `0L` (content:// URIs and any other absolute path keep the pre-Gate-3
 * URI-string-only memo — unchanged, since Gate 1/2's heal never touches them).
 * [ArtBitmapMemo.get] requires BOTH the URI string AND the freshness token to match for a
 * HIT.
 *
 * ## Why this is a REAL behavioral test, not source-structural
 * Unlike the sibling structural tests in this package, this test does not grep source
 * text — it drives the actual [ArtBitmapMemo] instance against a REAL filesystem:
 * writes a real file under a real (Robolectric-provided) `cacheDir/art`, computes real
 * tokens via [File.lastModified], bumps the mtime by actually rewriting the file, and
 * asserts the memo's `get()` returns the cached [Bitmap] on a genuine HIT and `null` on
 * a genuine MISS. This proves the invalidation happens, not merely that certain literal
 * strings appear in `PlaybackService.kt`.
 *
 * Robolectric IS available in this exact test package/module — see
 * [AudioFocusAdapterRobolectricTest] (`RuntimeEnvironment.getApplication()` → a real
 * [android.content.Context] with a real `cacheDir`, and Robolectric's shadow
 * [Bitmap] support). `@Config(sdk = [34])` mirrors that precedent (Robolectric 4.13
 * caps at SDK 34; the app targets a higher SDK).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackServiceArtFreshnessTokenStructureTest {

    private fun artCacheDir(): File {
        val dir = File(RuntimeEnvironment.getApplication().cacheDir, "art")
        dir.mkdirs()
        return dir
    }

    private fun realBitmap(): Bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)

    @Test
    fun `HIT — same uri and same on-disk mtime returns the cached bitmap without re-decode`() {
        val artCacheDir = artCacheDir()
        val artFile = File(artCacheDir, "123.jpg")
        artFile.writeBytes(byteArrayOf(1, 2, 3))
        val uri = artFile.path

        val token1 = ArtBitmapMemo.freshnessToken(artCacheDir, uri)
        val memo = ArtBitmapMemo()
        val bitmap = realBitmap()
        memo.store(uri, token1, bitmap)

        // Re-derive the token exactly as loadAlbumArtIfNeeded would on the next tick,
        // with nothing having changed on disk.
        val token1Again = ArtBitmapMemo.freshnessToken(artCacheDir, uri)
        val hit = memo.get(uri, token1Again)

        assertSame(
            "Gate 3: same uri + same on-disk mtime must be a memo HIT — returns the exact " +
                "cached bitmap instance, proving no re-decode occurred.",
            bitmap,
            hit,
        )
    }

    @Test
    fun `MISS — an in-place file rewrite (same path, new mtime) invalidates the memo`() {
        val artCacheDir = artCacheDir()
        val artFile = File(artCacheDir, "456.jpg")
        artFile.writeBytes(byteArrayOf(1, 2, 3))
        val uri = artFile.path

        val token1 = ArtBitmapMemo.freshnessToken(artCacheDir, uri)
        val memo = ArtBitmapMemo()
        val staleBitmap = realBitmap()
        memo.store(uri, token1, staleBitmap)

        // Simulate a Gate 1/2 heal: the SAME path is rewritten in place with new bytes and
        // a strictly later mtime. Set an absolute future timestamp (rather than relative
        // to token1) so the assertion is robust to filesystem mtime-resolution truncation
        // (e.g. second-granularity) — a several-MINUTE jump cannot round away to equal.
        artFile.writeBytes(byteArrayOf(9, 9, 9, 9))
        val setOk = artFile.setLastModified(System.currentTimeMillis() + 600_000L)
        assertTrue("test precondition: File.setLastModified() must succeed on this host", setOk)
        val token2 = ArtBitmapMemo.freshnessToken(artCacheDir, uri)

        assertNotNull(token2)
        assert(token2 != token1) {
            "Gate 3 precondition: the in-place rewrite must actually change the freshness " +
                "token (mtime), or this test proves nothing. token1=$token1 token2=$token2"
        }

        val miss = memo.get(uri, token2)

        assertNull(
            "Gate 3: same uri but a CHANGED on-disk mtime (an in-place Gate 1/2 heal) must " +
                "be a memo MISS — the stale cached bitmap must NOT be returned, forcing the " +
                "caller to re-decode the healed file.",
            miss,
        )
    }

    @Test
    fun `content colon-slash-slash uris always token to zero and keep uri-only memo semantics`() {
        val artCacheDir = artCacheDir()
        val contentUri = "content://media/external/audio/albumart/789"

        val token = ArtBitmapMemo.freshnessToken(artCacheDir, contentUri)

        assertSame(
            "Gate 3: content:// (non-'/'-prefixed) URIs have no local mtime and must token " +
                "to 0L, preserving the pre-Gate-3 URI-string-only memo behavior for MediaStore " +
                "art rows.",
            0L,
            token,
        )

        val memo = ArtBitmapMemo()
        val bitmap = realBitmap()
        memo.store(contentUri, token, bitmap)

        assertSame(
            "Gate 3: a content:// uri with the same (zero) token must still HIT on a " +
                "repeated call — its memo semantics are unchanged from pre-Gate-3.",
            bitmap,
            memo.get(contentUri, ArtBitmapMemo.freshnessToken(artCacheDir, contentUri)),
        )
    }

    @Test
    fun `clear resets the memo — a subsequent HIT check against the old uri and token must MISS`() {
        val artCacheDir = artCacheDir()
        val artFile = File(artCacheDir, "999.jpg")
        artFile.writeBytes(byteArrayOf(1))
        val uri = artFile.path
        val token = ArtBitmapMemo.freshnessToken(artCacheDir, uri)

        val memo = ArtBitmapMemo()
        memo.store(uri, token, realBitmap())
        memo.clear()

        assertNull(
            "Gate 3: after clear(), the same uri+token that previously HIT must now MISS — " +
                "mirrors loadAlbumArtIfNeeded's artUri == null early-exit, which must not " +
                "leak a stale bitmap into the next track that DOES have art.",
            memo.get(uri, token),
        )
    }
}
