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

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * P2 remediation, Rite of the Full Concordance Gate 3 review —
 * [DiscogsApiClient]'s private `parseBarcode`/`parseMedia`/`parseExtraArtists`
 * bridges (invoked via [DiscogsApiClient.fetchRelease]'s own
 * `/releases/{id}` response parse) are already defensively correct via
 * `optJSONArray`/`optString` (never a raw index/cast that could crash on a
 * missing sub-field). These tests PIN that already-correct behavior against
 * the server-shape edges: an absent array, an empty array, and an array
 * entry missing the expected sub-field — none of these should ever crash,
 * and all should resolve to an honest `null`/empty, never a fabricated
 * value. Mirrors [DiscogsApiClientReleaseParseTest]'s own "real
 * [DiscogsApiClient] against a [MockWebServer]" idiom, scoped to the
 * `identifiers[]`/`formats[]`/`extraartists[]` bridges rather than
 * `parseReleasedDate`.
 */
class DiscogsApiClientResourceParseTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun client() = DiscogsApiClient(
        consumerKey = "key",
        consumerSecret = "secret",
        client = OkHttpClient(),
        baseUrl = server.url("/").toString().trimEnd('/'),
    )

    private fun resolveRelease(body: String): DiscogsResourceResult.Resolved = runBlocking {
        server.enqueue(MockResponse(code = 200, body = body))
        when (val result = client().fetchRelease(123L)) {
            is DiscogsResourceResult.Resolved -> result
            else -> fail("expected Resolved, got $result") as Nothing
        }
    }

    // =========================================================================
    // parseBarcode -- identifiers[]
    // =========================================================================

    @Test
    fun `absent identifiers array yields a null barcode, no crash`() {
        val result = resolveRelease("""{"title":"Geogaddi"}""")
        assertNull(result.barcode)
    }

    @Test
    fun `empty identifiers array yields a null barcode, no crash`() {
        val result = resolveRelease("""{"title":"Geogaddi","identifiers":[]}""")
        assertNull(result.barcode)
    }

    @Test
    fun `identifiers present but none typed Barcode yields a null barcode, no crash`() {
        val result = resolveRelease(
            """{"title":"Geogaddi","identifiers":[{"type":"Matrix / Runout","value":"XYZ-1"}]}""",
        )
        assertNull(result.barcode)
    }

    @Test
    fun `a genuine Barcode-typed identifier resolves`() {
        val result = resolveRelease(
            """{"title":"Geogaddi","identifiers":[{"type":"Barcode","value":"5033142017529"}]}""",
        )
        assertEquals("5033142017529", result.barcode)
    }

    // =========================================================================
    // parseMedia -- formats[]
    // =========================================================================

    @Test
    fun `absent formats array yields a null media, no crash`() {
        val result = resolveRelease("""{"title":"Geogaddi"}""")
        assertNull(result.media)
    }

    @Test
    fun `empty formats array yields a null media, no crash`() {
        val result = resolveRelease("""{"title":"Geogaddi","formats":[]}""")
        assertNull(result.media)
    }

    @Test
    fun `a formats entry with a name but no descriptions yields the bare name, no crash`() {
        val result = resolveRelease("""{"title":"Geogaddi","formats":[{"name":"CD"}]}""")
        assertEquals("CD", result.media)
    }

    @Test
    fun `a formats entry with no usable name at all is skipped, no crash`() {
        val result = resolveRelease("""{"title":"Geogaddi","formats":[{"qty":"1"}]}""")
        assertNull(result.media)
    }

    // =========================================================================
    // parseExtraArtists -- extraartists[]
    // =========================================================================

    @Test
    fun `absent extraartists array yields an empty list, no crash`() {
        val result = resolveRelease("""{"title":"Geogaddi"}""")
        assertTrue(result.extraArtists.isEmpty())
    }

    @Test
    fun `empty extraartists array yields an empty list, no crash`() {
        val result = resolveRelease("""{"title":"Geogaddi","extraartists":[]}""")
        assertTrue(result.extraArtists.isEmpty())
    }

    @Test
    fun `an extraartists entry missing role is skipped, no crash`() {
        val result = resolveRelease(
            """{"title":"Geogaddi","extraartists":[{"name":"Michael Sandison"}]}""",
        )
        assertTrue(result.extraArtists.isEmpty())
    }

    @Test
    fun `an extraartists entry missing name is skipped, no crash`() {
        val result = resolveRelease(
            """{"title":"Geogaddi","extraartists":[{"role":"Written-By"}]}""",
        )
        assertTrue(result.extraArtists.isEmpty())
    }

    @Test
    fun `a genuine extraartists entry with both name and role resolves`() {
        val result = resolveRelease(
            """{"title":"Geogaddi","extraartists":[{"name":"Michael Sandison","role":"Written-By","tracks":""}]}""",
        )
        assertEquals(1, result.extraArtists.size)
        assertEquals("Michael Sandison", result.extraArtists.single().name)
        assertEquals("Written-By", result.extraArtists.single().role)
    }
}
