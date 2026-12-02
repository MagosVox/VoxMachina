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
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Atomic-write proof for [LibrarySyncManager.writeArtAtomic].
 *
 * Rite of the Unfading Ikon — Gate 1. All four art writers (RAF path in
 * [LibrarySyncManager.resolveArtForRow], [LibrarySyncManager.extractEmbeddedArtFromUri],
 * [LibrarySyncManager.copyArtFile], [LibrarySyncManager.findSidecarForRow]) now route
 * through this single helper, which compresses to a per-attempt-unique temp file and
 * atomically renames it onto `{songId}.jpg`. This test proves the two invariants that
 * motivated the helper's existence:
 *
 *   1. A normal write produces a complete, decodable JPEG at `{songId}.jpg`.
 *   2. Two writers racing on the SAME songId never leave a torn/partial file behind —
 *      whichever attempt's rename lands last, the file on disk is always one complete
 *      writer's output, decodable back to a non-null [Bitmap].
 *
 * Uses Robolectric ([RobolectricTestRunner]) for a real [Bitmap] backed by native Skia —
 * the plain `android.jar` stub-jar's `isReturnDefaultValues = true` mode makes
 * `Bitmap.compress` a no-op, which cannot exercise real JPEG bytes. Mirrors the approach in
 * [com.voxmachinaaudio.player.widget.WidgetBlurHelperRecycleTest] (real Bitmap under
 * Robolectric) and [LibrarySyncManagerYearGuardRobolectricTest] (real Context via
 * `RuntimeEnvironment.getApplication()`).
 *
 * [LibrarySyncManager.writeArtAtomic] is marked `internal` (not `private`) for exactly this
 * reason — see the KDoc at its declaration site.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibrarySyncManagerWriteArtAtomicTest {

    private lateinit var tempDir: File
    private lateinit var artDir: File
    private lateinit var upgradeStoreFile: File

    @Before
    fun setUp() {
        tempDir = createTempDir("write_art_atomic_test")
        artDir = File(tempDir, "art").also { it.mkdirs() }
        upgradeStoreFile = File.createTempFile("write_art_atomic_upgrade", ".preferences_pb")
        upgradeStoreFile.deleteOnExit()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
        upgradeStoreFile.delete()
    }

    private fun makeContext(): Context = RuntimeEnvironment.getApplication()

    private fun makeUpgradeStateStore(): LibraryUpgradeStateStore {
        val ds = PreferenceDataStoreFactory.create(produceFile = { upgradeStoreFile })
        return LibraryUpgradeStateStore(ds)
    }

    private fun makeManager(): LibrarySyncManager = LibrarySyncManager(
        ctx = makeContext(),
        songDao = NoopSongDao(),
        upgradeStateStore = makeUpgradeStateStore(),
        sdkInt = 33,
    )

    private fun solidBitmap(color: Int, size: Int = 32): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return bitmap
    }

    @Test
    fun `normal write produces a decodable JPEG at songId dot jpg`() {
        val manager = makeManager()
        val songId = 42L
        val bitmap = solidBitmap(android.graphics.Color.RED)

        val resultPath = manager.writeArtAtomic(bitmap, artDir, songId)

        assertNotNull("writeArtAtomic must return a non-null path on success", resultPath)
        val finalFile = File(artDir, "$songId.jpg")
        assertEquals(resultPath, finalFile.absolutePath)
        assertTrue("final file must exist", finalFile.exists())

        // No leftover temp files.
        val leftovers = artDir.listFiles()?.filter { it.name != "$songId.jpg" } ?: emptyList()
        assertTrue("no temp/leftover files should remain: $leftovers", leftovers.isEmpty())

        val decoded = BitmapFactory.decodeFile(finalFile.absolutePath)
        assertNotNull("written file must decode back to a valid bitmap", decoded)
        assertEquals(32, decoded!!.width)
        assertEquals(32, decoded.height)
    }

    @Test
    fun `concurrent writers for the same songId never leave a torn file`() {
        val manager = makeManager()
        val songId = 7L
        val attempts = 8
        val latch = CountDownLatch(1)
        val doneLatch = CountDownLatch(attempts)
        val executor = Executors.newFixedThreadPool(attempts)
        val colors = intArrayOf(
            android.graphics.Color.RED, android.graphics.Color.GREEN, android.graphics.Color.BLUE,
            android.graphics.Color.YELLOW, android.graphics.Color.CYAN, android.graphics.Color.MAGENTA,
            android.graphics.Color.WHITE, android.graphics.Color.BLACK,
        )

        try {
            repeat(attempts) { i ->
                executor.submit {
                    latch.await()
                    val bitmap = solidBitmap(colors[i % colors.size], size = 16 + i)
                    manager.writeArtAtomic(bitmap, artDir, songId)
                    doneLatch.countDown()
                }
            }
            latch.countDown() // release all threads at once — maximize race window
            assertTrue(
                "all writers must complete within timeout",
                doneLatch.await(10, TimeUnit.SECONDS),
            )
        } finally {
            executor.shutdownNow()
        }

        val finalFile = File(artDir, "$songId.jpg")
        assertTrue("final file must exist after concurrent writers", finalFile.exists())

        // No leftover temp files — every attempt's temp file was either renamed onto the
        // final path or deleted on failure/loss of the race.
        val leftovers = artDir.listFiles()?.filter { it.name != "$songId.jpg" } ?: emptyList()
        assertTrue("no torn/leftover temp files should remain: $leftovers", leftovers.isEmpty())

        // The winning file must be a COMPLETE, decodable JPEG — never a partial/interleaved
        // write from two racing FileOutputStreams onto the same inode.
        val decoded = BitmapFactory.decodeFile(finalFile.absolutePath)
        assertNotNull("final file must decode to a valid, non-corrupt bitmap", decoded)
    }
}
