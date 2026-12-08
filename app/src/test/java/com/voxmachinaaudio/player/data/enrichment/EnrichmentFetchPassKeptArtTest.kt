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

package com.voxmachinaaudio.player.data.enrichment

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient
import com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentFetchCache
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentRetryAfterHints
import com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient
import java.io.File
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The fetch pass keeps the cover original beside the preview and sweeps what no
 * unreviewed row points to, through [EnrichmentFetchPass.run] with a REAL
 * [EnrichmentArtCacheImpl] on a temp dir (Robolectric: the cache decodes bitmaps).
 *
 * The art cache holds a cover original only beside its preview, only for an
 *   exact-pressing (release leg) cover that fits the embedded-picture budget, and only while an
 *   unreviewed candidate row names the preview; no row is ever handed a path to a deleted file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentFetchPassKeptArtTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var pendingDao: EnrichmentFetchPassTest.FakePendingEnrichmentDao
    private lateinit var candidateDao: EnrichmentFetchPassTest.FakeEnrichmentCandidateDao
    private lateinit var songDao: EnrichmentFetchPassTest.FakeSongDao
    private lateinit var cache: EnrichmentArtCacheImpl
    private lateinit var artDir: File
    private val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val routes = mutableMapOf<String, ByteArray>()

    private val png: ByteArray = java.io.ByteArrayOutputStream().use { out ->
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(4, 4, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out)
        out.toByteArray()
    }

    @Before
    fun setUp() {
        EnrichmentHostRateLimiter.resetForTest()
        EnrichmentFetchCache.resetForTest()
        EnrichmentRetryAfterHints.resetForTest()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                seen += path
                val body = routes[path] ?: return MockResponse(code = 404)
                return MockResponse(code = 200).newBuilder()
                    .addHeader("Content-Type", "image/png")
                    .body(Buffer().write(body))
                    .build()
            }
        }
        server.start()
        pendingDao = EnrichmentFetchPassTest.FakePendingEnrichmentDao()
        candidateDao = EnrichmentFetchPassTest.FakeEnrichmentCandidateDao()
        candidateDao.pendingRows = pendingDao.rows
        songDao = EnrichmentFetchPassTest.FakeSongDao()
        cache = EnrichmentArtCacheImpl(tmp.root)
        artDir = File(tmp.root, EnrichmentArtCacheImpl.DIR_NAME)
    }

    @After
    fun tearDown() {
        server.close()
        EnrichmentFetchCache.resetForTest()
        EnrichmentHostRateLimiter.resetForTest()
    }

    private fun baseUrl(): String = server.url("/").toString().trimEnd('/')

    private fun run(
        art: EnrichmentArtCache = cache,
        consent: Boolean = true,
    ) = runBlocking {
        EnrichmentFetchPass.run(
            pendingEnrichmentDao = pendingDao,
            songDao = songDao,
            acoustIdClient = AcoustIdApiClient(apiKey = "k", client = OkHttpClient(), baseUrl = baseUrl()),
            musicBrainzClient = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = baseUrl()),
            coverArtClient = CoverArtArchiveClient(
                client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build(),
                baseUrl = baseUrl(),
            ),
            artCache = art,
            egressConsentEnabled = consent,
            clock = { 0L },
            candidateDao = candidateDao,
        )
    }

    private fun seedArtRow(songId: Long, releaseMbid: String, releaseGroupMbid: String? = null) {
        songDao.rows[songId] = SongEntity(
            id = songId, title = "Track $songId", artist = "Artist", album = "Album", albumId = 1L,
            durationMs = 200_000L, uri = "content://fake/$songId", albumArtUri = null, embeddedArtPath = null,
            artResolved = false, canonicalLocation = "fake/$songId", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100,
        )
        pendingDao.rows[songId] = PendingEnrichmentEntity(
            songId = songId, stage = EnrichmentStage.ART, createdAtMs = 0L, updatedAtMs = 0L,
        )
        candidateDao.rows[songId] = mutableListOf(
            EnrichmentCandidateEntity(
                songId = songId, releaseMbid = releaseMbid, releaseGroupMbid = releaseGroupMbid,
                fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 0,
            ),
        )
    }

    private fun jpg(key: String) = File(artDir, "$key.jpg")
    private fun orig(key: String) = File(artDir, "$key.orig")
    private fun locatorOf(songId: Long): String? = candidateDao.rows[songId]!!.single().artLocator
    private fun artFiles(): List<String> = artDir.listFiles()?.map { it.name }?.sorted() ?: emptyList()
    private fun markReviewed(songId: Long) {
        pendingDao.rows[songId] = pendingDao.rows[songId]!!.copy(reviewedAtMs = 5L)
    }
    private fun requestsFor(path: String) = seen.count { it == path }

    // -- Store ----------------------------------------------------------------

    @Test
    fun `a release-leg cover writes the preview and the untouched original beside it`() {
        routes["/release/rel-1/front"] = png
        seedArtRow(1L, "rel-1")

        run()

        assertTrue("preview stored", jpg("rel-1").length() > 0)
        assertTrue("original stored", orig("rel-1").length() > 0)
        assertTrue("the original is the downloaded bytes, untouched", orig("rel-1").readBytes().contentEquals(png))
        assertEquals(jpg("rel-1").absolutePath, locatorOf(1L))
    }

    @Test
    fun `a release-group-served cover writes a preview and no original`() {
        routes["/release-group/rg-1/front"] = png // the release itself answers 404
        seedArtRow(1L, "rel-1", releaseGroupMbid = "rg-1")

        run()

        assertTrue("the release-group preview is stored", jpg("rg-1").length() > 0)
        assertEquals("no original on the release-group leg: ${artFiles()}", emptyList<String>(), artFiles().filter { it.endsWith(".orig") })
        assertEquals(jpg("rg-1").absolutePath, locatorOf(1L))
    }

    @Test
    fun `an original over the embedded budget writes its preview and no original`() {
        routes["/release/rel-1/front"] = png.copyOf(CoverArtArchiveClient.MAX_EMBEDDED_PICTURES_BYTES + 1)
        seedArtRow(1L, "rel-1")

        run()

        assertTrue("preview stored", jpg("rel-1").length() > 0)
        assertFalse("no original over the budget", orig("rel-1").exists())
    }

    @Test
    fun `an original exactly at the embedded budget is stored`() {
        routes["/release/rel-1/front"] = png.copyOf(CoverArtArchiveClient.MAX_EMBEDDED_PICTURES_BYTES)
        seedArtRow(1L, "rel-1")

        run()

        assertTrue("original at the budget is kept", orig("rel-1").length() == CoverArtArchiveClient.MAX_EMBEDDED_PICTURES_BYTES.toLong())
    }

    @Test
    fun `a decode-failed preview writes neither file and seals a null locator`() {
        // Robolectric's bitmap shadow decodes any bytes, so the decode failure is the cache's own contract: store() == null.
        routes["/release/rel-1/front"] = png
        seedArtRow(1L, "rel-1")
        val failing = object : EnrichmentArtCache by cache {
            override suspend fun store(key: String, bytes: ByteArray): String? = null
        }

        run(art = failing)

        assertEquals("no files at all: ${artFiles()}", emptyList<String>(), artFiles())
        assertNull(locatorOf(1L))
        assertEquals(EnrichmentStage.DONE, pendingDao.rows[1L]!!.stage)
    }

    @Test
    fun `a failed original write leaves the preview and the pass outcome unchanged`() {
        routes["/release/rel-1/front"] = png
        seedArtRow(1L, "rel-1")
        val failing = object : EnrichmentArtCache by cache {
            override suspend fun storeOriginal(key: String, bytes: ByteArray): String? = null
        }

        run(art = failing)

        assertTrue(jpg("rel-1").length() > 0)
        assertFalse(orig("rel-1").exists())
        assertEquals(jpg("rel-1").absolutePath, locatorOf(1L))
        assertEquals(EnrichmentStage.DONE, pendingDao.rows[1L]!!.stage)
    }

    // -- Sweep ----------------------------------------------------------------

    @Test
    fun `files of an unreviewed row survive the next pass`() {
        routes["/release/rel-1/front"] = png
        seedArtRow(1L, "rel-1")
        run()

        run() // nothing left to resolve; the sweep runs

        assertTrue(jpg("rel-1").length() > 0)
        assertTrue(orig("rel-1").length() > 0)
    }

    @Test
    fun `once the row is stamped reviewed the next pass deletes its preview and original`() {
        routes["/release/rel-1/front"] = png
        seedArtRow(1L, "rel-1")
        run()
        markReviewed(1L)

        run()

        assertEquals("both files swept: ${artFiles()}", emptyList<String>(), artFiles())
    }

    @Test
    fun `after the sweep a row of the same release is never given the dead path and re-downloads`() {
        routes["/release/rel-1/front"] = png
        seedArtRow(1L, "rel-1")
        run()
        markReviewed(1L)
        val before = requestsFor("/release/rel-1/front")
        seedArtRow(2L, "rel-1") // a sibling resolved after the first was reviewed

        run()

        assertTrue("the cached path was dead, so the cover was fetched again", requestsFor("/release/rel-1/front") > before)
        val path = locatorOf(2L)
        assertNotNull("the sibling got a locator", path)
        assertTrue("and its file exists: $path", File(path!!).length() > 0)
        assertTrue("the new original is stored too", orig("rel-1").length() > 0)
    }

    @Test
    fun `a replaceAllForSong between store and sweep never leaves a row on a swept path`() {
        routes["/release/rel-1/front"] = png
        seedArtRow(1L, "rel-1")
        run()
        val before = requestsFor("/release/rel-1/front")
        // The song is re-resolved: its candidate rows are rewritten without a locator and the row goes back to ART.
        runBlocking {
            candidateDao.replaceAllForSong(
                1L,
                listOf(EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-1", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 0)),
            )
        }
        pendingDao.rows[1L] = pendingDao.rows[1L]!!.copy(stage = EnrichmentStage.ART)

        run()

        assertTrue("the sweep removed the unreferenced files and the row re-downloaded", requestsFor("/release/rel-1/front") > before)
        val path = locatorOf(1L)
        assertNotNull(path)
        assertTrue("the row's path exists on disk: $path", File(path!!).length() > 0)
    }

    @Test
    fun `an OS-purged preview under a live fetch-cache entry is downloaded again`() {
        routes["/release/rel-1/front"] = png
        seedArtRow(1L, "rel-1")
        run()
        assertTrue(jpg("rel-1").delete())
        assertTrue(orig("rel-1").delete())
        val before = requestsFor("/release/rel-1/front")
        seedArtRow(2L, "rel-1")

        run()

        assertTrue("re-downloaded, not reused", requestsFor("/release/rel-1/front") > before)
        assertTrue("the sibling's file exists", File(locatorOf(2L)!!).length() > 0)
    }

    @Test
    fun `a live fetch-cache entry whose preview is intact is reused with no second download`() {
        routes["/release/rel-1/front"] = png
        seedArtRow(1L, "rel-1")
        run()
        val before = requestsFor("/release/rel-1/front")
        seedArtRow(2L, "rel-1")

        run()

        assertEquals("no new request while the file is there", before, requestsFor("/release/rel-1/front"))
        assertEquals(jpg("rel-1").absolutePath, locatorOf(2L))
    }

    @Test
    fun `the sweep deletes orphans and stale temp files and keeps the named ones`() {
        routes["/release/rel-1/front"] = png
        seedArtRow(1L, "rel-1")
        run()
        artDir.mkdirs()
        File(artDir, "orphan.jpg").writeBytes(byteArrayOf(1))
        File(artDir, "orphan.orig").writeBytes(byteArrayOf(1))
        File(artDir, "orphan.jpg.tmp").writeBytes(byteArrayOf(1))
        File(artDir, "orphan.orig.tmp").writeBytes(byteArrayOf(1))

        run()

        assertEquals(listOf("rel-1.jpg", "rel-1.orig"), artFiles())
    }

    @Test
    fun `with consent off the pass neither sweeps nor stores`() {
        artDir.mkdirs()
        File(artDir, "orphan.jpg").writeBytes(byteArrayOf(1))
        routes["/release/rel-1/front"] = png
        seedArtRow(1L, "rel-1")

        run(consent = false)

        assertEquals(0, server.requestCount)
        assertEquals("the orphan stays, nothing new is stored", listOf("orphan.jpg"), artFiles())
    }

    @Test
    fun `a sweep that throws after one delete does not fail the pass and rows still resolve`() {
        routes["/release/rel-1/front"] = png
        seedArtRow(1L, "rel-1")
        artDir.mkdirs()
        val victim = File(artDir, "orphan.jpg").apply { writeBytes(byteArrayOf(1)) }
        val throwing = object : EnrichmentArtCache by cache {
            override suspend fun sweep(keptStems: suspend () -> Set<String>) {
                assertTrue(victim.delete())
                throw java.io.IOException("sweep blew up")
            }
        }

        run(art = throwing)

        assertFalse(victim.exists())
        assertEquals(EnrichmentStage.DONE, pendingDao.rows[1L]!!.stage)
        assertEquals(jpg("rel-1").absolutePath, locatorOf(1L))
    }

    @Test
    fun `the sweep reads the keep-set only when the directory holds cache files`() {
        var asked = 0
        val counting = object : EnrichmentArtCache by cache {
            override suspend fun sweep(keptStems: suspend () -> Set<String>) = cache.sweep { asked++; keptStems() }
        }

        run(art = counting) // no rows, empty directory

        assertEquals("an idle pass costs no query", 0, asked)
    }
}
