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

package com.voxmachinaaudio.player.network.plex

import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.FolderRow.Stub
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Song
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

/**
 * Hydrating a folder page's stub rows is a blocking HTTP call; it runs off the collector's thread, so a
 * collector on one thread keeps running while the call is in flight.
 */
class PlexFolderHydrationThreadTest {

    @Test
    fun `hydrating stub rows leaves the collector's own thread free while the call is held`() {
        val fake = PlexLibraryServer()
        val host = fake.start()
        val http = OkHttpClient()
        val client = PlexApiClient(host, http)
        val single = Executors.newSingleThreadExecutor { r -> Thread(r, "collector-thread") }
        val dispatcher = single.asCoroutineDispatcher()
        try {
            fake.hydration = mapOf("a" to Song(id = "a", title = "Alpha", file = "/m/Alpha.flac", partKey = "/library/parts/a/1/file.flac"))
            fake.folderTree = mapOf("1" to mapOf("" to listOf(Stub("a", "Alpha"))))
            val stubs = runBlocking { client.getFolderStubs(emptyMap(), "1", null, 0, 1) }
            fake.holdWhen = { it.pathOnly().startsWith("/library/metadata/") }

            var ticks = 0
            var whole: PlexItemsPage? = null
            runBlocking(dispatcher) {
                val ticker = launch { while (true) { ticks++; delay(10) } }
                val hydrating = launch { whole = client.hydrateFolderStubs(emptyMap(), stubs) }
                val deadline = System.nanoTime() + 5_000_000_000L
                while (fake.holding == 0 && System.nanoTime() < deadline) delay(20)
                assertEquals("the hydrate request is in flight", 1, fake.holding)
                val before = ticks
                delay(300)
                assertTrue("the collector thread kept running while the call was held: ${ticks - before} ticks", ticks - before >= 5)
                fake.release()
                hydrating.join()
                ticker.cancel()
            }
            assertEquals(listOf("Alpha"), whole!!.tracks.map { it.title })
        } finally {
            fake.release()
            fake.stop()
            dispatcher.close()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }
}
