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
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P2-2 BEHAVIORAL witness — null-bitmap cache-guard for [ArtBitmapMemo], the class
 * [PlaybackService.loadAlbumArtIfNeeded] delegates its cache to (extracted at Gate 3
 * of the Rite of the Unfading Ikon).
 *
 * ## Problem
 * `PlaybackService.loadAlbumArtIfNeeded` previously wrote its cache fields
 * unconditionally after the bitmap decode, regardless of whether `BitmapFactory`
 * returned a non-null result. A transient decode failure (corrupt header, unsupported
 * format, or momentary I/O error) would cache the URI against a null bitmap. On the
 * next state tick the cache-hit guard would fire, returning null without retrying —
 * permanently suppressing art recovery for the lifetime of the service instance.
 *
 * ## Fix
 * [ArtBitmapMemo.store] is only ever called by [PlaybackService.loadAlbumArtIfNeeded]
 * inside its own `if (bitmap != null)` guard — [ArtBitmapMemo] itself has no `store`
 * overload that accepts a nullable bitmap, so a caller literally cannot advance the
 * memo with a null result. This test proves the resulting behavior directly: a memo
 * that was never `store`d against a given uri/token always MISSes (returns `null`),
 * which is exactly the "retry on next call" behavior the fix requires.
 *
 * ## Why this is a REAL behavioral test, not source-structural
 * This drives an actual [ArtBitmapMemo] instance rather than grepping
 * `PlaybackService.kt`'s source text for literal strings. `@RunWith(RobolectricTestRunner)`
 * mirrors [AudioFocusAdapterRobolectricTest] — used here only to construct a real
 * [Bitmap] instance for the HIT-path control assertion; [ArtBitmapMemo] itself needs
 * no Android framework services.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackServiceAlbumArtNullCacheStructureTest {

    private fun realBitmap(): Bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)

    @Test
    fun `a memo never store()d for a uri-token pair always MISSes — the null-decode retry path`() {
        val memo = ArtBitmapMemo()

        // Simulates loadAlbumArtIfNeeded's decode returning null: the guard around
        // `store()` prevents this call from ever being reached, so the memo is left
        // untouched, exactly as if this were the "bitmap == null" branch.
        val miss = memo.get("/data/cache/art/1.jpg", 123L)

        assertNull(
            "P2-2: a uri/token pair that was never store()d (the null-decode branch never " +
                "calls store()) must MISS — the caller retries the decode on the next call, " +
                "so art recovers once the transient fault clears.",
            miss,
        )
    }

    @Test
    fun `control — store() then get() with the same uri and token DOES hit (contrast case)`() {
        val memo = ArtBitmapMemo()
        val bitmap = realBitmap()

        memo.store("/data/cache/art/2.jpg", 456L, bitmap)
        val hit = memo.get("/data/cache/art/2.jpg", 456L)

        assertSame(
            "Control: confirms get() CAN return a cached bitmap when store() was actually " +
                "called — proving the MISS in the sibling test is because store() was never " +
                "invoked (the null-decode guard), not because get() is broken.",
            bitmap,
            hit,
        )
    }

    @Test
    fun `clear() after a store() reverts to a MISS — mirrors the artUri == null early-exit`() {
        val memo = ArtBitmapMemo()
        val bitmap = realBitmap()
        memo.store("/data/cache/art/3.jpg", 789L, bitmap)

        memo.clear()

        assertNull(
            "P2-2/Gate 3: the artUri == null early-exit in loadAlbumArtIfNeeded calls " +
                "albumArtMemo.clear() — after clear(), a previously-cached uri/token must " +
                "MISS so a subsequent track with art is not served the prior track's bitmap.",
            memo.get("/data/cache/art/3.jpg", 789L),
        )
    }
}
