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

package com.voxmachinaaudio.player.network.subsonic

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [SubsonicApiClient] — envelope parsing, typed errors,
 * endpoint shapes, and credential-free URL builders. Native Tongues G1 Gate
 * B (`memory/proposed/campaign_rite_of_the_first_tongue.md` §4).
 *
 * Uses [MockWebServer] (idiom shared with [com.voxmachinaaudio.player.network.stream.NetworkInputStreamTest]
 * and siblings in `network/stream/`), not the interceptor-capture idiom the
 * scrobble clients use — a real HTTP round trip lets [RecordedRequest.path]
 * assert exact query-string shape (paging clamp, no-paging, probe shape),
 * which an interceptor-captured [okhttp3.Request.url] could equally prove,
 * but MockWebServer is this task's specified mechanism.
 */
class SubsonicApiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: SubsonicApiClient
    private lateinit var hostAuthority: String

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        hostAuthority = server.url("/").toString().removeSuffix("/")
        client = SubsonicApiClient(hostAuthority, OkHttpClient())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val tokenSaltCredential = SubsonicCredentialProvider(
        "archmagos", "secret", SubsonicAuthScheme.TokenSalt, "https://nas.local:4040",
    )

    // ---- envelope parsing ------------------------------------------------

    @Test
    fun `ok envelope does not throw`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""))
        client.ping(tokenSaltCredential)
    }

    @Test
    fun `failed envelope throws SubsonicApiException carrying code and message`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Wrong username or password."}}}""",
            ),
        )
        val thrown = runCatching { client.ping(tokenSaltCredential) }.exceptionOrNull()
        assertTrue(thrown is SubsonicApiException)
        assertEquals(40, (thrown as SubsonicApiException).code)
        assertEquals("Subsonic error 40: Wrong username or password.", thrown.message)
    }

    @Test
    fun `every named error code maps through`() = runBlocking {
        val codes = listOf(0, 10, 20, 30, 40, 41, 42, 43, 44, 50, 60, 70)
        for (code in codes) {
            server.enqueue(
                MockResponse().setBody(
                    """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":$code,"message":"m$code"}}}""",
                ),
            )
            val thrown = runCatching { client.ping(tokenSaltCredential) }.exceptionOrNull()
            assertTrue("code $code must throw SubsonicApiException", thrown is SubsonicApiException)
            assertEquals(code, (thrown as SubsonicApiException).code)
        }
    }

    @Test
    fun `missing error object still throws with generic code and default message`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"subsonic-response":{"status":"failed","version":"1.16.1"}}"""))
        val thrown = runCatching { client.ping(tokenSaltCredential) }.exceptionOrNull()
        assertTrue(thrown is SubsonicApiException)
        assertEquals(SubsonicErrorCode.GENERIC, (thrown as SubsonicApiException).code)
    }

    // ---- getOpenSubsonicExtensions (UNAUTHENTICATED) ----------------------

    @Test
    fun `getOpenSubsonicExtensions parses extension names and carries no auth params`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonicExtensions":[
                    {"name":"apiKeyAuthentication","versions":[1]},
                    {"name":"transcodeOffset","versions":[1]}
                ]}}""",
            ),
        )

        val result = client.getOpenSubsonicExtensions()

        assertEquals(setOf("apiKeyAuthentication", "transcodeOffset"), result.extensionNames)
        assertTrue(result.supportsApiKeyAuthentication)

        val recorded = server.takeRequest()
        assertFalse("fingerprint call must be unauthenticated", recorded.path!!.contains("u="))
        assertFalse(recorded.path!!.contains("t="))
        assertFalse(recorded.path!!.contains("apiKey="))
    }

    @Test
    fun `getOpenSubsonicExtensions with empty array yields no api-key support`() = runBlocking {
        server.enqueue(
            MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonicExtensions":[]}}"""),
        )
        val result = client.getOpenSubsonicExtensions()
        assertTrue(result.extensionNames.isEmpty())
        assertFalse(result.supportsApiKeyAuthentication)
    }

    // ---- getArtists — single-shot, unpaged --------------------------------

    @Test
    fun `getArtists flattens the index buckets and carries no paging params`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","artists":{"index":[
                    {"name":"A","artist":[{"id":"1","name":"Artist A","albumCount":3}]},
                    {"name":"B","artist":[{"id":"2","name":"Bendy","albumCount":1}]}
                ]}}}""",
            ),
        )

        val artists = client.getArtists(tokenSaltCredential)

        assertEquals(2, artists.size)
        assertEquals("Artist A", artists[0].name)
        assertEquals(3, artists[0].albumCount)
        assertEquals("Bendy", artists[1].name)

        val recorded = server.takeRequest()
        assertFalse("getArtists has no offset param", recorded.path!!.contains("offset="))
        assertFalse("getArtists has no size param", recorded.path!!.contains("size="))
    }

    @Test
    fun `getArtists with no index returns empty list`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""))
        assertTrue(client.getArtists(tokenSaltCredential).isEmpty())
    }

    // ---- getArtist ---------------------------------------------------------

    @Test
    fun `getArtist parses detail with nested albums`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","artist":{
                    "id":"1","name":"Mechanicum","albumCount":1,
                    "album":[{"id":"al1","name":"Litanies","artist":"Mechanicum","songCount":9,"duration":2400}]
                }}}""",
            ),
        )

        val detail = client.getArtist(tokenSaltCredential, "1")

        assertEquals("Mechanicum", detail.name)
        assertEquals(1, detail.albums.size)
        assertEquals("Litanies", detail.albums[0].name)
        assertEquals(9, detail.albums[0].songCount)

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("id=1"))
    }

    // ---- getAlbum ------------------------------------------------------------

    @Test
    fun `getAlbum parses detail with nested songs including OpenSubsonic fields`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","artist":"Mechanicum","songCount":1,"duration":300,
                    "song":[{
                        "id":"s1","title":"Binary Psalm","album":"Litanies","artist":"Mechanicum",
                        "duration":300,"suffix":"flac","contentType":"audio/flac",
                        "bitDepth":24,"samplingRate":96000,"channelCount":2,
                        "replayGain":{"trackGain":-6.5,"albumGain":-6.2}
                    }]
                }}}""",
            ),
        )

        val detail = client.getAlbum(tokenSaltCredential, "al1")

        assertEquals(1, detail.songs.size)
        val song = detail.songs[0]
        assertEquals("Binary Psalm", song.title)
        assertEquals(24, song.bitDepth)
        assertEquals(96000, song.samplingRate)
        assertEquals(2, song.channelCount)
        assertEquals(-6.5, song.replayGain!!.trackGain!!, 0.0001)
        assertEquals(-6.2, song.replayGain!!.albumGain!!, 0.0001)
    }

    @Test
    fun `getAlbum song without OpenSubsonic fields leaves them null`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,"duration":300,
                    "song":[{"id":"s1","title":"Legacy Track","duration":300}]
                }}}""",
            ),
        )
        val detail = client.getAlbum(tokenSaltCredential, "al1")
        val song = detail.songs[0]
        assertEquals(null, song.bitDepth)
        assertEquals(null, song.samplingRate)
        assertEquals(null, song.replayGain)
    }

    // ---- getAlbumList2 — client-side clamp ≤500 ----------------------------

    @Test
    fun `getAlbumList2 clamps oversized size request to 500`() = runBlocking {
        server.enqueue(
            MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1","albumList2":{"album":[]}}}"""),
        )
        client.getAlbumList2(tokenSaltCredential, type = "newest", size = 999_999, offset = 0)

        val recorded = server.takeRequest()
        assertTrue("size must be clamped to 500", recorded.path!!.contains("size=500"))
    }

    @Test
    fun `getAlbumList2 preserves a size within the ceiling and forwards offset`() = runBlocking {
        server.enqueue(
            MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1","albumList2":{"album":[]}}}"""),
        )
        client.getAlbumList2(tokenSaltCredential, type = "newest", size = 50, offset = 100)

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("size=50"))
        assertTrue(recorded.path!!.contains("offset=100"))
    }

    @Test
    fun `getAlbumList2 parses album rows`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","albumList2":{"album":[
                    {"id":"al1","name":"First","songCount":10,"duration":600}
                ]}}}""",
            ),
        )
        val albums = client.getAlbumList2(tokenSaltCredential, type = "newest")
        assertEquals(1, albums.size)
        assertEquals("First", albums[0].name)
    }

    // ---- search3 — general shape + empty-query capability probe -----------

    @Test
    fun `search3 forwards query and counts, parses all three result lists`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","searchResult3":{
                    "artist":[{"id":"a1","name":"Artist"}],
                    "album":[{"id":"al1","name":"Album"}],
                    "song":[{"id":"s1","title":"Song"}]
                }}}""",
            ),
        )
        val result = client.search3(tokenSaltCredential, query = "psalm", artistCount = 5, albumCount = 5, songCount = 5)

        assertEquals(1, result.artists.size)
        assertEquals(1, result.albums.size)
        assertEquals(1, result.songs.size)

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("query=psalm"))
        assertTrue(recorded.path!!.contains("artistCount=5"))
        assertTrue(recorded.path!!.contains("albumCount=5"))
        assertTrue(recorded.path!!.contains("songCount=5"))
    }

    private fun songsBody(vararg ids: String) =
        MockResponse().setBody(
            """{"subsonic-response":{"status":"ok","version":"1.16.1","searchResult3":{"song":[${ids.joinToString(",") { """{"id":"$it","title":"T$it"}""" }}]}}}""",
        )

    @Test
    fun `probePagedSearchCapability asks two songs from offset 0 then one song from offset 1 with the quoted empty query`() = runBlocking {
        server.enqueue(songsBody("a", "b"))
        server.enqueue(songsBody("b"))

        val capable = client.probePagedSearchCapability(tokenSaltCredential).capable

        assertEquals(true, capable)
        assertEquals(2, server.requestCount)
        val first = server.takeRequest().requestUrl!!
        val second = server.takeRequest().requestUrl!!
        assertEquals("\"\"", first.queryParameter("query"))
        assertEquals("2", first.queryParameter("songCount"))
        assertEquals("0", first.queryParameter("songOffset"))
        assertEquals("0", first.queryParameter("artistCount"))
        assertEquals("0", first.queryParameter("albumCount"))
        assertEquals("\"\"", second.queryParameter("query"))
        assertEquals("1", second.queryParameter("songCount"))
        assertEquals("1", second.queryParameter("songOffset"))
    }

    @Test
    fun `probePagedSearchCapability is not capable when offset 1 answers a different song`() = runBlocking {
        server.enqueue(songsBody("a", "b"))
        server.enqueue(songsBody("a"))
        assertEquals(false, client.probePagedSearchCapability(tokenSaltCredential).capable)
    }

    @Test
    fun `probePagedSearchCapability is not capable when offset 1 answers nothing`() = runBlocking {
        server.enqueue(songsBody("a", "b"))
        server.enqueue(songsBody())
        assertEquals(false, client.probePagedSearchCapability(tokenSaltCredential).capable)
    }

    @Test
    fun `probePagedSearchCapability with fewer than two songs is undecided after one request`() = runBlocking {
        server.enqueue(songsBody("only"))
        assertEquals(null, client.probePagedSearchCapability(tokenSaltCredential).capable)
        assertEquals(1, server.requestCount)

        server.enqueue(songsBody())
        assertEquals(null, client.probePagedSearchCapability(tokenSaltCredential).capable)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `probePagedSearchCapability hands back the songs of the first answer`() = runBlocking {
        server.enqueue(songsBody("only"))
        assertEquals(listOf("only"), client.probePagedSearchCapability(tokenSaltCredential).firstSongs.map { it.id })

        server.enqueue(songsBody("a", "b"))
        server.enqueue(songsBody("b"))
        assertEquals(listOf("a", "b"), client.probePagedSearchCapability(tokenSaltCredential).firstSongs.map { it.id })
    }

    @Test
    fun `probePagedSearchCapability lets a transport fault propagate rather than answering false`() = runBlocking {
        server.enqueue(songsBody("a", "b"))
        server.enqueue(MockResponse().setResponseCode(500))
        val thrown = runCatching { client.probePagedSearchCapability(tokenSaltCredential) }.exceptionOrNull()
        assertTrue("expected a thrown fault, got $thrown", thrown != null)
    }

    // ---- scrobble ------------------------------------------------------------

    @Test
    fun `scrobble sends id time and submission`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""))
        client.scrobble(tokenSaltCredential, id = "s1", timeMs = 1_700_000_000_000, submission = true)

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("id=s1"))
        assertTrue(recorded.path!!.contains("time=1700000000000"))
        assertTrue(recorded.path!!.contains("submission=true"))
    }

    @Test
    fun `scrobble now-playing sends submission=false`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""))
        client.scrobble(tokenSaltCredential, id = "s1", timeMs = 1_700_000_000_000, submission = false)

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("submission=false"))
    }

    // ---- authenticated calls carry auth params, unauthenticated ones don't ----

    @Test
    fun `ping with TokenSalt scheme carries u t and s`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""))
        client.ping(tokenSaltCredential)

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("u=archmagos"))
        assertTrue(recorded.path!!.contains("t="))
        assertTrue(recorded.path!!.contains("s="))
    }

    @Test
    fun `ping with ApiKey scheme carries apiKey and never u`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""))
        val provider = SubsonicCredentialProvider("archmagos", "key-123", SubsonicAuthScheme.ApiKey, hostAuthority)
        client.ping(provider)

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("apiKey=key-123"))
        assertFalse("ApiKey scheme must never send u=", recorded.path!!.contains("u="))
    }

    // ---- credential-free URL builders --------------------------------------

    @Test
    fun `buildStreamUrl is credential-free and literal-prefixed`() {
        val url = client.buildStreamUrl("s1")
        assertTrue(url.startsWith("$hostAuthority/rest/stream.view?"))
        assertTrue(url.contains("id=s1"))
        assertTrue(url.contains("format=raw"))
        assertNoAuthParams(url)
    }

    @Test
    fun `buildDownloadUrl is credential-free and literal-prefixed`() {
        val url = client.buildDownloadUrl("s1")
        assertTrue(url.startsWith("$hostAuthority/rest/download.view?"))
        assertNoAuthParams(url)
    }

    @Test
    fun `buildCoverArtUrl is credential-free, literal-prefixed, and omits size when absent`() {
        val url = client.buildCoverArtUrl("al1")
        assertTrue(url.startsWith("$hostAuthority/rest/getCoverArt.view?"))
        assertFalse(url.contains("size="))
        assertNoAuthParams(url)

        val sized = client.buildCoverArtUrl("al1", size = 300)
        assertTrue(sized.contains("size=300"))
        assertNoAuthParams(sized)
    }

    /** Param-boundary-aware (not bare substring) -- `format=raw` legitimately
     *  contains the bare substring `"t="`, so a naive `contains` check would
     *  false-positive on the credential-free `format` param itself. */
    private fun assertNoAuthParams(url: String) {
        listOf("u", "t", "s", "p", "apiKey").forEach { key ->
            assertFalse(
                "URL must not carry auth param '$key=': $url",
                Regex("[?&]$key=").containsMatchIn(url),
            )
        }
    }

    // ---- getPlaylists/getPlaylist -- Rite of the Named Garland, G1 --------

    /**
     * TA1 (what tested): [SubsonicApiClient.getPlaylist] issues exactly ONE HTTP request
     *   (MockWebServer's request count) and maps its `entry` array through the same song
     *   shape [SubsonicApiClient.getAlbum]'s own `song` array uses.
     * TA2 (user-observable): a listener opening a server playlist sees its tracks without
     *   a second, redundant network round trip -- the endpoint is spec-unpaged, so a caller
     *   that (incorrectly) issued a second "next page" request would double the wait for no
     *   additional data.
     * TA3 (semantics): campaign doc `memory/completed/campaign_rite_of_the_named_garland.md`
     *   §3 wire truth table (Subsonic row: "UNPAGED, single-shot -- no offset/size on either
     *   endpoint") and NG-I5.
     */
    @Test
    fun `getPlaylist issues exactly one HTTP request and maps entries via the shared song parser`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","playlist":{
                    "id":"pl1","name":"Favorites","songCount":1,"created":"2026-01-01T00:00:00.000Z",
                    "entry":[{
                        "id":"s1","title":"Binary Psalm","album":"Litanies","artist":"Mechanicum",
                        "duration":300,"suffix":"flac","contentType":"audio/flac"
                    }]
                }}}""",
            ),
        )

        val detail = client.getPlaylist(tokenSaltCredential, "pl1")

        assertEquals("Favorites", detail.playlist.name)
        assertEquals(1, detail.entries.size)
        assertEquals("Binary Psalm", detail.entries[0].title)
        assertEquals("flac", detail.entries[0].suffix)
        assertEquals(1, server.requestCount)
    }

    /**
     * TA1 (what tested): [SubsonicApiClient.getPlaylists] flattens the `playlists.playlist`
     *   array and carries no `offset`/`size` query params.
     * TA2 (user-observable): the server-playlists folder shows every playlist the server
     *   holds on the first (and only) fetch -- no "load more" gap a missing pagination
     *   parameter could otherwise mask.
     * TA3 (semantics): campaign doc §3 wire truth table, NG-I5 (Subsonic single-shot).
     */
    @Test
    fun `getPlaylists flattens the playlist array and carries no paging params`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","playlists":{"playlist":[
                    {"id":"pl1","name":"Favorites","songCount":3,"created":"2026-01-01T00:00:00.000Z"},
                    {"id":"pl2","name":"Roadtrip","songCount":10}
                ]}}}""",
            ),
        )

        val playlists = client.getPlaylists(tokenSaltCredential)

        assertEquals(2, playlists.size)
        assertEquals("Favorites", playlists[0].name)
        assertEquals(3, playlists[0].songCount)
        assertEquals("Roadtrip", playlists[1].name)

        val recorded = server.takeRequest()
        assertFalse("getPlaylists has no offset param", recorded.path!!.contains("offset="))
        assertFalse("getPlaylists has no size param", recorded.path!!.contains("size="))
    }
}
