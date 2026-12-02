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

package com.voxmachinaaudio.player.network.content

import com.voxmachinaaudio.player.network.xml.StreamingXmlParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.InputSource
import java.io.StringReader

/**
 * Direct unit tests for [DidlLiteHandler].
 *
 * These tests feed DIDL-Lite XML strings directly to the handler via
 * [StreamingXmlParser], bypassing the SOAP envelope layer. This exercises
 * handler logic independently of [ContentDirectoryClient] integration behaviour
 * and makes failures easier to diagnose (Scrutator P1 — direct testability).
 *
 * [totalMatches] and [numberReturned] are supplied as synthetic values to
 * [DidlLiteHandler.buildResult] since the two-phase architecture moves those
 * fields to Phase 1 (SOAP envelope parse).
 */
class DidlLiteHandlerTest {

    private val saxParser = StreamingXmlParser()

    private fun parseDidl(didlXml: String): BrowseResult {
        val handler = DidlLiteHandler("0")
        saxParser.parse(InputSource(StringReader(didlXml)), handler)
        return handler.buildResult(totalMatches = 10, numberReturned = 1)
    }

    private fun didlLite(body: String) =
        """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
                 xmlns:dc="http://purl.org/dc/elements/1.1/"
                 xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
        $body
      </DIDL-Lite>"""

    // ---------------------------------------------------------------------------
    // Basic item parse
    // ---------------------------------------------------------------------------

    @Test
    fun `handler parses dc-title and dc-creator and upnp-album`() {
        val result = parseDidl(
            didlLite(
                """
            <item id="1" parentID="0">
              <dc:title>Moonlight Sonata</dc:title>
              <dc:creator>Beethoven</dc:creator>
              <upnp:album>Piano Works</upnp:album>
              <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0"
                   sampleFrequency="44100">http://nas/moon.flac</res>
            </item>
            """,
            ),
        )
        assertEquals(1, result.items.size)
        val item = result.items[0]
        assertEquals("Moonlight Sonata", item.title)
        assertEquals("Beethoven", item.artist)
        assertEquals("Piano Works", item.album)
        assertEquals(1, item.resources.size)
        assertEquals("http://nas/moon.flac", item.resources[0].uri)
    }

    // ---------------------------------------------------------------------------
    // Container parse
    // ---------------------------------------------------------------------------

    @Test
    fun `handler parses container with childCount`() {
        val result = parseDidl(
            didlLite(
                """
            <container id="c1" parentID="0" childCount="12">
              <dc:title>Classical</dc:title>
            </container>
            """,
            ),
        )
        assertEquals(1, result.containers.size)
        val container = result.containers[0]
        assertEquals("c1", container.id)
        assertEquals("Classical", container.title)
        assertEquals(12, container.childCount)
    }

    // ---------------------------------------------------------------------------
    // Resource attribute parsing
    // ---------------------------------------------------------------------------

    @Test
    fun `handler parses res attributes sampleFrequency bitsPerSample duration`() {
        val result = parseDidl(
            didlLite(
                """
            <item id="2" parentID="0">
              <dc:title>Hi-Res Track</dc:title>
              <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0"
                   sampleFrequency="96000" bitsPerSample="24" nrAudioChannels="2"
                   size="123456" duration="0:04:30.500">http://nas/hires.flac</res>
            </item>
            """,
            ),
        )
        val res = result.items[0].resources[0]
        assertEquals(96000, res.sampleRateHz)
        assertEquals(24, res.bitDepth)
        assertEquals(2, res.channelCount)
        assertEquals(123456L, res.sizeBytes)
        assertEquals(270500L, res.durationMs) // 4*60*1000 + 30*1000 + 500 = 270500ms
    }

    // ---------------------------------------------------------------------------
    // allResourcesTranscoded flag
    // ---------------------------------------------------------------------------

    @Test
    fun `allResourcesTranscoded is false when any res has CI=0`() {
        val result = parseDidl(
            didlLite(
                """
            <item id="3" parentID="0">
              <dc:title>Mixed</dc:title>
              <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0">http://nas/a.flac</res>
              <res protocolInfo="http-get:*:audio/mpeg:DLNA.ORG_CI=1">http://nas/a.mp3</res>
            </item>
            """,
            ),
        )
        assertEquals(false, result.items[0].allResourcesTranscoded)
    }

    @Test
    fun `allResourcesTranscoded is true when all res have CI=1`() {
        val result = parseDidl(
            didlLite(
                """
            <item id="4" parentID="0">
              <dc:title>All Transcoded</dc:title>
              <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=1">http://nas/b.flac</res>
              <res protocolInfo="http-get:*:audio/mpeg:DLNA.ORG_CI=1">http://nas/b.mp3</res>
            </item>
            """,
            ),
        )
        assertEquals(true, result.items[0].allResourcesTranscoded)
    }

    // ---------------------------------------------------------------------------
    // Empty-URI res filtering (Amendment S)
    // ---------------------------------------------------------------------------

    @Test
    fun `empty URI res is filtered and item with only empty res is dropped`() {
        val result = parseDidl(
            didlLite(
                """
            <item id="5" parentID="0">
              <dc:title>Empty Only</dc:title>
              <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0"></res>
            </item>
            <item id="6" parentID="0">
              <dc:title>Valid Item</dc:title>
              <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0">http://nas/c.flac</res>
            </item>
            """,
            ),
        )
        assertEquals("Item with empty-only res must be dropped", 1, result.items.size)
        assertEquals("Valid Item", result.items[0].title)
    }

    // ---------------------------------------------------------------------------
    // DTCP-IP filtering
    // ---------------------------------------------------------------------------

    @Test
    fun `DTCP-IP flagged res is discarded at parse time`() {
        val result = parseDidl(
            didlLite(
                """
            <item id="7" parentID="0">
              <dc:title>DTCP Only</dc:title>
              <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_FLAGS=01710000000000000000000000000000">http://nas/dtcp.flac</res>
            </item>
            <item id="8" parentID="0">
              <dc:title>Clean</dc:title>
              <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0">http://nas/clean.flac</res>
            </item>
            """,
            ),
        )
        assertNull(result.items.find { it.title == "DTCP Only" })
        assertNotNull(result.items.find { it.title == "Clean" })
    }

    // ---------------------------------------------------------------------------
    // albumArtUri
    // ---------------------------------------------------------------------------

    @Test
    fun `handler captures upnp-albumArtURI`() {
        val result = parseDidl(
            didlLite(
                """
            <item id="9" parentID="0">
              <dc:title>Art Track</dc:title>
              <upnp:albumArtURI>http://nas/art.jpg</upnp:albumArtURI>
              <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0">http://nas/art.flac</res>
            </item>
            """,
            ),
        )
        assertEquals("http://nas/art.jpg", result.items[0].albumArtUri)
    }

    // ---------------------------------------------------------------------------
    // buildResult totalMatches normalization
    // ---------------------------------------------------------------------------

    @Test
    fun `buildResult normalizes negative totalMatches to Int MAX_VALUE`() {
        val handler = DidlLiteHandler("0")
        // Feed a minimal DIDL-Lite so parse completes without error.
        saxParser.parse(
            InputSource(
                StringReader(
                    didlLite(
                        """<item id="x" parentID="0">
              <dc:title>T</dc:title>
              <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0">http://nas/x.flac</res>
            </item>""",
                    ),
                ),
            ),
            handler,
        )
        val result = handler.buildResult(totalMatches = -1, numberReturned = 1)
        assertEquals(Int.MAX_VALUE, result.totalMatches)
    }

    // ---------------------------------------------------------------------------
    // Multiple items + containers in one parse
    // ---------------------------------------------------------------------------

    @Test
    fun `handler accumulates multiple items and containers`() {
        val result = parseDidl(
            didlLite(
                """
            <container id="c10" parentID="0"><dc:title>Folder A</dc:title></container>
            <container id="c11" parentID="0"><dc:title>Folder B</dc:title></container>
            <item id="i10" parentID="c10">
              <dc:title>Track A</dc:title>
              <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0">http://nas/a.flac</res>
            </item>
            <item id="i11" parentID="c11">
              <dc:title>Track B</dc:title>
              <res protocolInfo="http-get:*:audio/flac:DLNA.ORG_CI=0">http://nas/b.flac</res>
            </item>
            """,
            ),
        )
        assertEquals(2, result.items.size)
        assertEquals(2, result.containers.size)
        assertTrue(result.items.any { it.title == "Track A" })
        assertTrue(result.items.any { it.title == "Track B" })
        assertTrue(result.containers.any { it.title == "Folder A" })
        assertTrue(result.containers.any { it.title == "Folder B" })
    }
}
