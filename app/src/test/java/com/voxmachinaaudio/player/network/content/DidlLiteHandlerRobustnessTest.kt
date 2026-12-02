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
import org.junit.Assert.assertNull
import org.junit.Test
import org.xml.sax.InputSource
import java.io.StringReader

/**
 * Robustness-wave tests for [DidlLiteHandler] (R-7 / R-9 / R-10).
 *
 * - R-9: display-text fields (title/artist/album) are capped at 512 chars at
 *   parse; URI and class tokens are deliberately uncapped (truncation corrupts).
 * - R-10: negative numeric attributes (size, sampleFrequency, childCount,
 *   duration) are corrupt server metadata and parse as absent.
 * - R-7: [DidlLiteHandler.observedObjectElements] counts item/container START
 *   elements regardless of downstream filtering.
 */
class DidlLiteHandlerRobustnessTest {

    private val saxParser = StreamingXmlParser()

    private fun parse(didlXml: String): DidlLiteHandler {
        val handler = DidlLiteHandler("0")
        saxParser.parse(InputSource(StringReader(didlXml)), handler)
        return handler
    }

    private fun didlLite(body: String) =
        """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
                 xmlns:dc="http://purl.org/dc/elements/1.1/"
                 xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
        $body
      </DIDL-Lite>"""

    // ---------------------------------------------------------------------------
    // R-9 — display-text caps
    // ---------------------------------------------------------------------------

    @Test
    fun `oversize title artist and album are capped at 512 chars`() {
        val longText = "A".repeat(2000)
        val handler = parse(
            didlLite(
                """
            <item id="1" parentID="0">
              <dc:title>$longText</dc:title>
              <dc:creator>$longText</dc:creator>
              <upnp:album>$longText</upnp:album>
              <res protocolInfo="http-get:*:audio/flac:*">http://nas/a.flac</res>
            </item>
            """,
            ),
        )
        val item = handler.items.single()
        assertEquals(512, item.title.length)
        assertEquals(512, item.artist!!.length)
        assertEquals(512, item.album!!.length)
    }

    @Test
    fun `oversize container title is capped at 512 chars`() {
        val handler = parse(
            didlLite(
                """
            <container id="c1" parentID="0">
              <dc:title>${"B".repeat(1000)}</dc:title>
            </container>
            """,
            ),
        )
        assertEquals(512, handler.containers.single().title.length)
    }

    @Test
    fun `within-cap text fields pass through untrimmed`() {
        val handler = parse(
            didlLite(
                """
            <item id="1" parentID="0">
              <dc:title>Short Title</dc:title>
              <res protocolInfo="http-get:*:audio/flac:*">http://nas/a.flac</res>
            </item>
            """,
            ),
        )
        assertEquals("Short Title", handler.items.single().title)
    }

    // ---------------------------------------------------------------------------
    // R-10 — negative numeric clamps
    // ---------------------------------------------------------------------------

    @Test
    fun `negative size sampleFrequency and duration parse as absent`() {
        val handler = parse(
            didlLite(
                """
            <item id="1" parentID="0">
              <dc:title>T</dc:title>
              <res protocolInfo="http-get:*:audio/flac:*"
                   size="-1" sampleFrequency="-44100"
                   duration="-1:00:00">http://nas/a.flac</res>
            </item>
            """,
            ),
        )
        val res = handler.items.single().resources.single()
        assertNull("negative size must parse as absent", res.sizeBytes)
        assertNull("negative sampleFrequency must parse as absent", res.sampleRateHz)
        assertNull("negative duration must parse as absent", res.durationMs)
    }

    @Test
    fun `negative childCount parses as absent`() {
        val handler = parse(
            didlLite(
                """
            <container id="c1" parentID="0" childCount="-5">
              <dc:title>C</dc:title>
            </container>
            """,
            ),
        )
        assertNull(handler.containers.single().childCount)
    }

    @Test
    fun `positive numerics still parse`() {
        val handler = parse(
            didlLite(
                """
            <container id="c1" parentID="0" childCount="7">
              <dc:title>C</dc:title>
            </container>
            <item id="1" parentID="0">
              <dc:title>T</dc:title>
              <res protocolInfo="http-get:*:audio/flac:*"
                   size="1000" sampleFrequency="96000">http://nas/a.flac</res>
            </item>
            """,
            ),
        )
        assertEquals(7, handler.containers.single().childCount)
        val res = handler.items.single().resources.single()
        assertEquals(1000L, res.sizeBytes)
        assertEquals(96000, res.sampleRateHz)
    }

    // ---------------------------------------------------------------------------
    // R-7 — observedObjectElements
    // ---------------------------------------------------------------------------

    @Test
    fun `observedObjectElements counts filtered items and containers alike`() {
        // Video item (dropped by the audio-class filter) + zero-resource item
        // (dropped) + one container: 3 observed object elements, 0 items kept.
        val handler = parse(
            didlLite(
                """
            <item id="1" parentID="0">
              <dc:title>Movie</dc:title>
              <upnp:class>object.item.videoItem</upnp:class>
              <res protocolInfo="http-get:*:video/mp4:*">http://nas/m.mp4</res>
            </item>
            <item id="2" parentID="0">
              <dc:title>NoRes</dc:title>
            </item>
            <container id="c1" parentID="0">
              <dc:title>C</dc:title>
            </container>
            """,
            ),
        )
        assertEquals(3, handler.observedObjectElements)
        assertEquals(0, handler.items.size)
        assertEquals(1, handler.containers.size)
    }

    @Test
    fun `observedObjectElements is zero when no object elements fired`() {
        val handler = parse(didlLite(""))
        assertEquals(0, handler.observedObjectElements)
    }
}
