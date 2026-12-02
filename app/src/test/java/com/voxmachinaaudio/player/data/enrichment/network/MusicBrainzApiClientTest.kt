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

package com.voxmachinaaudio.player.data.enrichment.network

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [MusicBrainzApiClient] — Rite of the Attested Identity, Gate 3 ("Network
 * drip"). `memory/proposed/campaign_rite_of_the_attested_identity.md` §6 G3,
 * §7 INV-5. All HTTP against a fake [MockWebServer] — never the real
 * MusicBrainz service.
 */
class MusicBrainzApiClientTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        EnrichmentHostRateLimiter.resetForTest()
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `lookupRecording requests the recording endpoint with inc and fmt query params`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"id":"rec-1","releases":[]}"""))
        val client = MusicBrainzApiClient(
            client = OkHttpClient.Builder().addInterceptor(MusicBrainzUserAgentInterceptor()).build(),
            baseUrl = server.url("/").toString().trimEnd('/'),
        )

        client.lookupRecording("rec-1")

        val request = server.takeRequest()
        val url = request.url.toString()
        assertTrue(url.contains("/ws/2/recording/rec-1"))
        // G4.5 (campaign §6): inc now includes artist-credits alongside the
        // pre-existing releases+release-groups — the SAME call, extended,
        // not a second lookup (class KDoc, MusicBrainzApiClient). Rite of
        // the Fuller Witness G2 (campaign §1/§6 G2, FW-INV-2) widens it
        // AGAIN — genres, isrcs, work-rels, artist-rels, work-level-rels.
        // Rite of the Even Hand widens it a THIRD time — +media — still the
        // SAME single call (campaign §3bis, §9 E-G1 close).
        assertEquals(
            "artist-credits+releases+release-groups+genres+isrcs+work-rels+artist-rels+work-level-rels+media",
            request.url.queryParameter("inc"),
        )
        assertTrue(url.contains("fmt=json"))
        // MB-compliant User-Agent carries the app name + version + a contact URL.
        val userAgent = request.headers["User-Agent"]
        assertTrue(userAgent != null && userAgent.startsWith("VoxMachina/"))
        assertTrue(userAgent != null && userAgent.contains("("))
    }

    @Test
    fun `a recording with a release parses to Resolved with the first release id`() = runTest {
        val body = """{"id":"rec-1","releases":[{"id":"release-mbid-1"},{"id":"release-mbid-2"}]}"""
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals("release-mbid-1", result.releaseMbid)
    }

    @Test
    fun `a recording with no releases parses to Resolved with a null releaseMbid — honest absence`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"id":"rec-1","releases":[]}"""))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertNull(result.releaseMbid)
    }

    // -- G4.5: field resolution (title/artist/album/albumArtist/year) -------
    // Rite of the Attested Identity, Gate 4.5 ("Field resolution"). Response
    // shapes below mirror the LIVE MusicBrainz recording lookup shape
    // verified against a real request during this gate's STEP 0 (Nirvana
    // "Smells Like Teen Spirit", recording 0ef2f43e-51d4-4930-9052-3820358044d5,
    // inc=artist-credits+releases+release-groups) — same key names/nesting,
    // trimmed to the fields this parser reads.

    @Test
    fun `a resolved release with a single-artist credit parses all five fetched fields`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "title":"Smells Like Teen Spirit",
              "artist-credit":[{"name":"Nirvana","joinphrase":"","artist":{"id":"artist-1","name":"Nirvana"}}],
              "releases":[
                {
                  "id":"release-mbid-1",
                  "title":"Nevermind",
                  "date":"1991-09-24",
                  "artist-credit":[{"name":"Nirvana","joinphrase":"","artist":{"id":"artist-1","name":"Nirvana"}}]
                }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals("release-mbid-1", result.releaseMbid)
        assertEquals("Smells Like Teen Spirit", result.fetchedTitle)
        assertEquals("Nirvana", result.fetchedArtist)
        assertEquals("Nevermind", result.fetchedAlbum)
        assertEquals("Nirvana", result.fetchedAlbumArtist)
        assertEquals("1991", result.fetchedYear)
    }

    @Test
    fun `an artist-credit with a joinphrase joins two credits into one display string`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "title":"Some Collab",
              "artist-credit":[
                {"name":"Artist A","joinphrase":" feat. ","artist":{"id":"a","name":"Artist A"}},
                {"name":"Artist B","joinphrase":"","artist":{"id":"b","name":"Artist B"}}
              ],
              "releases":[{"id":"release-mbid-1","title":"Some Album","date":"2020"}]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals("Artist A feat. Artist B", result.fetchedArtist)
    }

    @Test
    fun `a release with no date parses fetchedYear as null — honest absence, no fabricated blank`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "title":"Undated Track",
              "artist-credit":[{"name":"Solo Artist","joinphrase":"","artist":{"id":"a","name":"Solo Artist"}}],
              "releases":[{"id":"release-mbid-1","title":"Undated Release"}]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertNull(result.fetchedYear)
        assertEquals("Undated Release", result.fetchedAlbum)
    }

    @Test
    fun `a release with no artist-credit falls back to the recording's own artist-credit`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "title":"Fallback Track",
              "artist-credit":[{"name":"Recording Artist","joinphrase":"","artist":{"id":"a","name":"Recording Artist"}}],
              "releases":[{"id":"release-mbid-1","title":"Fallback Album","date":"2015"}]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals("Recording Artist", result.fetchedAlbumArtist)
    }

    @Test
    fun `no releases at all still parses the recording-level title and artist, album fields stay null`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "title":"Orphan Recording",
              "artist-credit":[{"name":"Some Artist","joinphrase":"","artist":{"id":"a","name":"Some Artist"}}],
              "releases":[]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertNull(result.releaseMbid)
        assertEquals("Orphan Recording", result.fetchedTitle)
        assertEquals("Some Artist", result.fetchedArtist)
        assertNull(result.fetchedAlbum)
        assertNull(result.fetchedAlbumArtist)
        assertNull(result.fetchedYear)
    }

    @Test
    fun `a malformed (non-4-digit-prefix) date parses fetchedYear as null`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "title":"Weird Date Track",
              "artist-credit":[{"name":"Artist","joinphrase":"","artist":{"id":"a","name":"Artist"}}],
              "releases":[{"id":"release-mbid-1","title":"Weird Date Album","date":"??"}]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertNull(result.fetchedYear)
    }

    @Test
    fun `an artist-credit whose LAST element carries a non-empty joinphrase does not leave a dangling separator`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "title":"Trailing Joinphrase Track",
              "artist-credit":[
                {"name":"A","joinphrase":" & ","artist":{"id":"a","name":"A"}},
                {"name":"B","joinphrase":", ","artist":{"id":"b","name":"B"}}
              ],
              "releases":[]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals("A & B", result.fetchedArtist)
    }

    @Test
    fun `a release present with a title but no id gates album, albumArtist, and year to null while releaseMbid stays null`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "title":"Idless Release Track",
              "artist-credit":[{"name":"Recording Artist","joinphrase":"","artist":{"id":"a","name":"Recording Artist"}}],
              "releases":[{"title":"Idless Album","date":"2020"}]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertNull(result.releaseMbid)
        assertNull(result.fetchedAlbum)
        assertNull(result.fetchedAlbumArtist)
        assertNull(result.fetchedYear)
        assertEquals("Idless Release Track", result.fetchedTitle)
        assertEquals("Recording Artist", result.fetchedArtist)
    }

    // -- R7-A: full candidate set (remediation doc §6 R7-A, §7 INV-R1) ------

    @Test
    fun `a recording with multiple releases parses ALL of them into releaseCandidates, in response order`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "title":"Ambiguous Track",
              "artist-credit":[{"name":"Some Artist","joinphrase":"","artist":{"id":"a","name":"Some Artist"}}],
              "releases":[
                {"id":"release-mbid-1","title":"Album One","date":"1999"},
                {"id":"release-mbid-2","title":"Album Two","date":"2001"},
                {"id":"release-mbid-3","title":"Album Three","date":"2005"}
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals(3, result.releaseCandidates.size)
        assertEquals(listOf("release-mbid-1", "release-mbid-2", "release-mbid-3"), result.releaseCandidates.map { it.releaseMbid })
        assertEquals(listOf("Album One", "Album Two", "Album Three"), result.releaseCandidates.map { it.fetchedAlbum })
        assertEquals(listOf(0, 1, 2), result.releaseCandidates.map { it.rank })
        // No auto-pick/ranking -- surfaced verbatim in MusicBrainz's own order.
        assertNull(result.releaseCandidates.first().artLocator)
        // Singular fields stay source-compatible, mirroring candidates.first().
        assertEquals("release-mbid-1", result.releaseMbid)
        assertEquals("Album One", result.fetchedAlbum)
    }

    @Test
    fun `a single-release recording still parses a one-element releaseCandidates list`() = runTest {
        val body = """{"id":"rec-1","releases":[{"id":"release-mbid-1","title":"Solo Album"}]}"""
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals(1, result.releaseCandidates.size)
        assertEquals("release-mbid-1", result.releaseCandidates.single().releaseMbid)
    }

    @Test
    fun `no releases at all parses an empty releaseCandidates list`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"id":"rec-1","releases":[]}"""))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertTrue(result.releaseCandidates.isEmpty())
    }

    @Test
    fun `a release entry with no id is dropped from releaseCandidates but a sibling with a valid id still survives`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[
                {"title":"Idless Album"},
                {"id":"release-mbid-2","title":"Real Album"}
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals(1, result.releaseCandidates.size)
        assertEquals("release-mbid-2", result.releaseCandidates.single().releaseMbid)
        assertEquals("release-mbid-2", result.releaseMbid)
    }

    // -- R7-C: releaseGroupMbid parsed per-candidate (remediation doc §6 R7-C) --

    @Test
    fun `a release's release-group id is parsed into releaseGroupMbid`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[
                {"id":"release-mbid-1","title":"Album One","release-group":{"id":"rg-mbid-1"}}
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals("rg-mbid-1", result.releaseCandidates.single().releaseGroupMbid)
    }

    @Test
    fun `a release with no release-group object parses releaseGroupMbid as null — honest absence`() = runTest {
        val body = """{"id":"rec-1","releases":[{"id":"release-mbid-1","title":"Album One"}]}"""
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertNull(result.releaseCandidates.single().releaseGroupMbid)
    }

    @Test
    fun `a release-group object with a blank id parses releaseGroupMbid as null — never a fabricated blank`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[
                {"id":"release-mbid-1","title":"Album One","release-group":{"id":""}}
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertNull(result.releaseCandidates.single().releaseGroupMbid)
    }

    @Test
    fun `each candidate in a multi-release response carries its OWN release-group id`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[
                {"id":"release-mbid-1","title":"Album One","release-group":{"id":"rg-1"}},
                {"id":"release-mbid-2","title":"Album Two","release-group":{"id":"rg-2"}}
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals(listOf("rg-1", "rg-2"), result.releaseCandidates.map { it.releaseGroupMbid })
    }

    // -- Rite of the Fuller Witness, Gate 2 ("Harvest substrate") ------------
    // `memory/proposed/campaign_rite_of_the_fuller_witness.md` §1, §6 G2.
    // Response shape mirrors a real MusicBrainz recording lookup with
    // inc=artist-credits+releases+release-groups+genres+isrcs+work-rels+
    // artist-rels+work-level-rels (campaign KDoc cites fixture MBID
    // 0ef2f43e-51d4-4930-9052-3820358044d5 as the live-verified shape this
    // gate's own class KDoc references) — one recording, one performance
    // relation to one work, that work carrying its own composer relation,
    // PLUS a recording-level artist-rels entry (performer) that must be
    // ignored by the composer parser.

    @Test
    fun `all three new fields — genre, isrc, composer — parse from a single response`() = runTest {
        val body = """
            {
              "id":"0ef2f43e-51d4-4930-9052-3820358044d5",
              "title":"Smells Like Teen Spirit",
              "artist-credit":[{"name":"Nirvana","joinphrase":"","artist":{"id":"artist-1","name":"Nirvana"}}],
              "genres":[
                {"id":"g-1","name":"grunge","count":12},
                {"id":"g-2","name":"alternative rock","count":30},
                {"id":"g-3","name":"rock","count":5}
              ],
              "isrcs":["USGF19942501","USGF19942502"],
              "relations":[
                {
                  "type":"performance",
                  "target-type":"work",
                  "work":{
                    "id":"work-1",
                    "title":"Smells Like Teen Spirit",
                    "relations":[
                      {"type":"composer","target-type":"artist","artist":{"id":"artist-2","name":"Kurt Cobain"}},
                      {"type":"lyricist","target-type":"artist","artist":{"id":"artist-2","name":"Kurt Cobain"}}
                    ]
                  }
                },
                {
                  "type":"performer",
                  "target-type":"artist",
                  "artist":{"id":"artist-3","name":"Dave Grohl"}
                }
              ],
              "releases":[{"id":"release-mbid-1","title":"Nevermind","date":"1991-09-24"}]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("0ef2f43e-51d4-4930-9052-3820358044d5") as MusicBrainzRecordingResult.Resolved

        // GENRE — highest vote-count entry, not first-listed.
        assertEquals("alternative rock", result.fetchedGenre)
        // ISRC — primary/first entry only; the second is ignored.
        assertEquals("USGF19942501", result.fetchedIsrc)
        // COMPOSER — the nested work.relations composer, never the
        // recording-level performer artist-rels entry.
        assertEquals("Kurt Cobain", result.fetchedComposer)
    }

    @Test
    fun `genre with no genres array parses null — honest absence`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"id":"rec-1","releases":[]}"""))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertNull(result.fetchedGenre)
    }

    @Test
    fun `isrc with no isrcs array parses null — honest absence`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"id":"rec-1","releases":[]}"""))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertNull(result.fetchedIsrc)
    }

    @Test
    fun `composer with only recording-level artist-rels entries and no performance-work relation parses null`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[],
              "relations":[
                {"type":"performer","target-type":"artist","artist":{"id":"a","name":"Session Player"}},
                {"type":"producer","target-type":"artist","artist":{"id":"b","name":"Some Producer"}}
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertNull(
            "recording-level artist-rels entries (performer/producer) must never surface as composer",
            result.fetchedComposer,
        )
    }

    @Test
    fun `composer with multiple distinct composers across relations joins them, deduplicated`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[],
              "relations":[
                {
                  "type":"performance",
                  "target-type":"work",
                  "work":{
                    "id":"work-1",
                    "relations":[
                      {"type":"composer","target-type":"artist","artist":{"id":"a","name":"Composer One"}},
                      {"type":"composer","target-type":"artist","artist":{"id":"b","name":"Composer Two"}},
                      {"type":"composer","target-type":"artist","artist":{"id":"a","name":"Composer One"}}
                    ]
                  }
                }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals("Composer One, Composer Two", result.fetchedComposer)
    }

    @Test
    fun `genre tie on vote-count keeps the first-listed entry`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[],
              "genres":[
                {"id":"g-1","name":"first tied genre","count":10},
                {"id":"g-2","name":"second tied genre","count":10}
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals("first tied genre", result.fetchedGenre)
    }

    @Test
    fun `a non-2xx HTTP response parses to Error with the status code`() = runTest {
        server.enqueue(MockResponse(code = 404))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Error

        assertEquals(404, result.code)
    }

    // -- Noosphericus G3 fixup: malformed-id encoding lock-in ----------------
    // Pins addPathSegment (not raw string interpolation) into a REGRESSION
    // test — a future refactor back to interpolation, or a switch to
    // addEncodedPathSegment, must fail this test.

    @Test
    fun `a malformed recordingMbid is percent-encoded as a SINGLE path segment — never smuggled into the query string`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"id":"x","releases":[]}"""))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        client.lookupRecording("abc?evil=1")

        val request = server.takeRequest()
        val url = request.url
        // A SINGLE path segment (percent-encoded) under recording/ — the "?"
        // is escaped to %3F so it can never reopen the query string; "=" is a
        // legal sub-delim inside a path segment (RFC 3986) and is left
        // literal by addPathSegment, but the assertion below on
        // queryParameterNames is what actually proves no smuggling occurred.
        assertEquals("the malformed id decodes back to exactly ONE path segment", "abc?evil=1", url.pathSegments.last())
        assertTrue("expected the id path-segment-encoded, got: $url", url.encodedPath.contains("/ws/2/recording/abc%3Fevil=1"))
        assertFalse("evil must NOT be smuggled in as a real query parameter", url.queryParameterNames.contains("evil"))
        assertEquals(
            "inc/fmt query params must be untouched",
            "artist-credits+releases+release-groups+genres+isrcs+work-rels+artist-rels+work-level-rels+media",
            url.queryParameter("inc"),
        )
        assertEquals("json", url.queryParameter("fmt"))
    }

    @Test
    fun `a path-traversal-shaped recordingMbid stays a single encoded segment — never escapes recording ws2`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"id":"x","releases":[]}"""))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        client.lookupRecording("abc/../x")

        val request = server.takeRequest()
        val path = request.url.encodedPath
        assertTrue("expected a single encoded segment, got: $path", path.contains("/ws/2/recording/abc%2F..%2Fx"))
        assertTrue("must remain under /ws/2/recording/, never traverse out", path.startsWith("/ws/2/recording/"))
    }

    // -- RB-B (error taxonomy) -------------------------------------------------

    @Test
    fun `HTTP 401 classifies as FeatureFatal`() = runTest {
        server.enqueue(MockResponse(code = 401))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1")

        assertTrue(result is MusicBrainzRecordingResult.FeatureFatal)
    }

    @Test
    fun `HTTP 403 classifies as FeatureFatal`() = runTest {
        server.enqueue(MockResponse(code = 403))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1")

        assertTrue(result is MusicBrainzRecordingResult.FeatureFatal)
    }

    @Test
    fun `HTTP 503 classifies as RateLimited, not Error`() = runTest {
        server.enqueue(MockResponse(code = 503))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1")

        assertTrue(result is MusicBrainzRecordingResult.RateLimited)
    }

    @Test
    fun `HTTP 429 parses a numeric Retry-After header`() = runTest {
        server.enqueue(MockResponse(code = 429).newBuilder().addHeader("Retry-After", "7").build())
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.RateLimited

        assertEquals(7_000L, result.retryAfterMs)
    }

    @Test
    fun `a genuinely-unclassified HTTP error still falls to Error, unchanged`() = runTest {
        server.enqueue(MockResponse(code = 404))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1")

        assertTrue(result is MusicBrainzRecordingResult.Error)
    }

    @Test
    fun `HTTP 400 classifies as Error, defensive branch`() = runTest {
        server.enqueue(MockResponse(code = 400))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Error

        assertEquals(400, result.code)
    }

    // -- Rite of the Even Hand ("the Fuller MB Harvest") — the CLEAN-9 ------
    // `memory/proposed/campaign_rite_of_the_even_hand.md` §3bis, §9 E-G1
    // close. Response shapes below mirror the STEP-0 live-verified
    // `+media`-extended recording shape (a release's `media[]` array, each
    // entry carrying its own `position`/`format` and a `tracks[]` array
    // MusicBrainz pre-filters to the recording being looked up).

    @Test
    fun `lookupRecording requests inc with the trailing plus-media token, never labels or recordings`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"id":"rec-1","releases":[]}"""))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        client.lookupRecording("rec-1")

        val inc = server.takeRequest().url.queryParameter("inc")
        assertEquals(
            "artist-credits+releases+release-groups+genres+isrcs+work-rels+artist-rels+work-level-rels+media",
            inc,
        )
        assertFalse("labels is HTTP 400 on /ws/2/recording (STEP-0 live-verified) — must never be requested", inc!!.contains("labels"))
        assertFalse("recordings is HTTP 400 on /ws/2/recording (STEP-0 live-verified) — must never be requested", inc.contains("+recordings"))
    }

    @Test
    fun `a release with exactly one matching track parses a confident disc, track, and media format`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[
                {
                  "id":"release-mbid-1",
                  "title":"Nevermind",
                  "media":[
                    {"position":1,"format":"CD","tracks":[{"position":4,"number":"4"}]}
                  ]
                }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved
        val candidate = result.releaseCandidates.single()

        assertEquals(1, candidate.fetchedDiscNumber)
        assertEquals(4, candidate.fetchedTrackNumber)
        assertEquals("CD", candidate.fetchedMediaFormat)
    }

    @Test
    fun `a release with zero matching tracks across all media parses disc, track, and media format as null -- honest absence`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[
                {
                  "id":"release-mbid-1",
                  "media":[
                    {"position":1,"format":"CD","tracks":[]}
                  ]
                }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved
        val candidate = result.releaseCandidates.single()

        assertNull(candidate.fetchedDiscNumber)
        assertNull(candidate.fetchedTrackNumber)
        assertNull(candidate.fetchedMediaFormat)
    }

    @Test
    fun `a release with MORE THAN ONE matching track across media parses disc, track, and media format as null -- EE-INV-2, never tracks-zero`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[
                {
                  "id":"release-mbid-1",
                  "media":[
                    {"position":1,"format":"CD","tracks":[{"position":4,"number":"4"}]},
                    {"position":2,"format":"CD","tracks":[{"position":1,"number":"1"}]}
                  ]
                }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved
        val candidate = result.releaseCandidates.single()

        assertNull("ambiguous (>1) match must NEVER guess tracks[0]/media[0] -- EE-INV-2", candidate.fetchedDiscNumber)
        assertNull(candidate.fetchedTrackNumber)
        assertNull(candidate.fetchedMediaFormat)
    }

    @Test
    fun `a release with no media array at all parses disc, track, and media format as null`() = runTest {
        val body = """{"id":"rec-1","releases":[{"id":"release-mbid-1"}]}"""
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved
        val candidate = result.releaseCandidates.single()

        assertNull(candidate.fetchedDiscNumber)
        assertNull(candidate.fetchedTrackNumber)
        assertNull(candidate.fetchedMediaFormat)
    }

    @Test
    fun `barcode, country, and release-date parse free -- no confident-match gating, unlike disc-track`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[
                {
                  "id":"release-mbid-1",
                  "barcode":"0720642442324",
                  "country":"US",
                  "date":"1991-09-24",
                  "media":[{"position":1,"format":"CD","tracks":[]}]
                }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved
        val candidate = result.releaseCandidates.single()

        // Free fields populate even though the confident-match-gated trio
        // above (zero matching tracks) is null.
        assertNull(candidate.fetchedDiscNumber)
        assertEquals("0720642442324", candidate.fetchedBarcode)
        assertEquals("US", candidate.fetchedCountry)
        // fetchedReleaseDate carries the FULL string, un-truncated (unlike
        // fetchedYear's leading-4-digit form).
        assertEquals("1991-09-24", candidate.fetchedReleaseDate)
        assertEquals("1991", candidate.fetchedYear)
    }

    @Test
    fun `barcode, country, and release-date parse null on an honest absence`() = runTest {
        server.enqueue(MockResponse(code = 200, body = """{"id":"rec-1","releases":[{"id":"release-mbid-1"}]}"""))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved
        val candidate = result.releaseCandidates.single()

        assertNull(candidate.fetchedBarcode)
        assertNull(candidate.fetchedCountry)
        assertNull(candidate.fetchedReleaseDate)
    }

    // -- Even Hand: producer/mixer/engineer relation-type mapping -----------

    @Test
    fun `a producer relation maps to fetchedProducer`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[],
              "relations":[
                {"type":"producer","target-type":"artist","artist":{"id":"a","name":"Butch Vig"}}
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals("Butch Vig", result.fetchedProducer)
        assertNull(result.fetchedMixer)
        assertNull(result.fetchedEngineer)
    }

    @Test
    fun `a mix relation (NOT mixer) maps to fetchedMixer -- the exact-string load-bearing note`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[],
              "relations":[
                {"type":"mix","target-type":"artist","artist":{"id":"a","name":"Andy Wallace"}},
                {"type":"mixer","target-type":"artist","artist":{"id":"b","name":"Should Never Match"}}
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals("Andy Wallace", result.fetchedMixer)
    }

    @Test
    fun `every engineer subtype (recording, editor, balance, programming, sound, audio) maps to fetchedEngineer`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[],
              "relations":[
                {"type":"recording","target-type":"artist","artist":{"id":"a","name":"Recording Engineer"}},
                {"type":"editor","target-type":"artist","artist":{"id":"b","name":"Editor Engineer"}},
                {"type":"balance","target-type":"artist","artist":{"id":"c","name":"Balance Engineer"}},
                {"type":"programming","target-type":"artist","artist":{"id":"d","name":"Programming Engineer"}},
                {"type":"sound","target-type":"artist","artist":{"id":"e","name":"Sound Engineer"}},
                {"type":"audio","target-type":"artist","artist":{"id":"f","name":"Audio Engineer"}}
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals(
            "Recording Engineer, Editor Engineer, Balance Engineer, Programming Engineer, Sound Engineer, Audio Engineer",
            result.fetchedEngineer,
        )
    }

    /**
     * **[Veritas P1 fixup, E-G2, Noosphericus]** — `memory/proposed/
     * campaign_rite_of_the_even_hand.md` §3bis correction note. The
     * original `ENGINEER_RELATION_TYPES` set OMITTED the bare `"engineer"`
     * MusicBrainz relation type — STEP-0/§3bis's claim "MB has no single
     * 'engineer' relation type" was wrong (MetaBrainz's own Picard,
     * `mbjson.py` `_ARTIST_REL_TYPES`, confirms a standalone generic
     * `"engineer"` relation exists, UUID `5dcc52af-…`, and is likely the
     * MOST COMMON engineer credit). Pins the fix.
     */
    @Test
    fun `a bare engineer relation type maps to fetchedEngineer — Veritas P1 fixup`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[],
              "relations":[
                {"type":"engineer","target-type":"artist","artist":{"id":"a","name":"Generic Engineer"}}
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals("Generic Engineer", result.fetchedEngineer)
    }

    @Test
    fun `mastering-engineer is deliberately OUT -- never mapped to any of the three credit fields`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[],
              "relations":[
                {"type":"mastering","target-type":"artist","artist":{"id":"a","name":"Should Never Surface"}}
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertNull(result.fetchedProducer)
        assertNull(result.fetchedMixer)
        assertNull(result.fetchedEngineer)
    }

    @Test
    fun `a target-type of work is never mistaken for a producer-mixer-engineer credit`() = runTest {
        // Reuses the composer fixture's own performance->work relation shape
        // -- target-type "work", not "artist" -- to prove the credit walk
        // (which filters on target-type=="artist") never misreads it.
        val body = """
            {
              "id":"rec-1",
              "releases":[],
              "relations":[
                {
                  "type":"performance",
                  "target-type":"work",
                  "work":{"id":"work-1","relations":[{"type":"composer","target-type":"artist","artist":{"id":"a","name":"Kurt Cobain"}}]}
                }
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals("Kurt Cobain", result.fetchedComposer)
        assertNull(result.fetchedProducer)
        assertNull(result.fetchedMixer)
        assertNull(result.fetchedEngineer)
    }

    @Test
    fun `multiple distinct credits per role join and deduplicate, same discipline as composer`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[],
              "relations":[
                {"type":"producer","target-type":"artist","artist":{"id":"a","name":"Producer One"}},
                {"type":"producer","target-type":"artist","artist":{"id":"b","name":"Producer Two"}},
                {"type":"producer","target-type":"artist","artist":{"id":"a","name":"Producer One"}}
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertEquals("Producer One, Producer Two", result.fetchedProducer)
    }

    // -- Even Hand: recording-grain credits survive an empty releases[] --
    // (the grain-split Logis P1 counterexample the campaign's own §3quater
    // names — these three fields must be written even when NO release
    // resolved, since EnrichmentCandidateEntity writes zero rows for that
    // recording).

    @Test
    fun `producer, mixer, and engineer parse even when the recording has zero releases`() = runTest {
        val body = """
            {
              "id":"rec-1",
              "releases":[],
              "relations":[
                {"type":"producer","target-type":"artist","artist":{"id":"a","name":"Some Producer"}},
                {"type":"mix","target-type":"artist","artist":{"id":"b","name":"Some Mixer"}},
                {"type":"sound","target-type":"artist","artist":{"id":"c","name":"Some Engineer"}}
              ]
            }
        """.trimIndent()
        server.enqueue(MockResponse(code = 200, body = body))
        val client = MusicBrainzApiClient(client = OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))

        val result = client.lookupRecording("rec-1") as MusicBrainzRecordingResult.Resolved

        assertNull("honest absence -- no release resolved", result.releaseMbid)
        assertEquals("Some Producer", result.fetchedProducer)
        assertEquals("Some Mixer", result.fetchedMixer)
        assertEquals("Some Engineer", result.fetchedEngineer)
    }
}
