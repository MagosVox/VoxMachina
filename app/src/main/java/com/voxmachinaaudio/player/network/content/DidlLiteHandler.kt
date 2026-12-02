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

import android.util.Log
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler

/**
 * Streaming SAX handler that builds [DIDLItem] and [DIDLContainer] models
 * incrementally from a DIDL-Lite document.
 *
 * **Two-phase parse integration:**
 * This handler operates on the DIDL-Lite XML string extracted by
 * [SoapEnvelopeParser] from the `<Result>` element of the SOAP envelope.
 * It does NOT extract `<TotalMatches>` or `<NumberReturned>` — those are
 * captured by [SoapEnvelopeParser] in Phase 1 and passed to [buildResult].
 *
 * **Zero-resource item dropping:**
 * Items with zero surviving `<res>` elements (after URI validation and DTCP-IP
 * filtering) are dropped with a named [Log.w] and never added to [items].
 *
 * **DTCP-IP filtering:**
 * `<res>` elements whose `@protocolInfo` carries DLNA.ORG_FLAGS bit 16
 * (`LINK_PROTECTED_CONTENT`, DTCP-IP) are discarded at parse time.
 * See [ContentDirectoryClient.parseDtcpIpFlag].
 *
 * **Mid-stream error:**
 * The in-progress item/container at the time of a SAX fault is abandoned. Any
 * fully-built items/containers accumulated before the fault are retained in
 * [items] / [containers] and returned by [buildResult].
 *
 * @param containerId Object ID of the container being browsed — used only in
 *   log messages to identify the browse context on item-drop warnings.
 */
internal class DidlLiteHandler(private val containerId: String) : DefaultHandler() {

    /** Fully-built item results accumulated during parsing. */
    val items = mutableListOf<DIDLItem>()

    /** Fully-built container results accumulated during parsing. */
    val containers = mutableListOf<DIDLContainer>()

    /**
     * Count of `<item>`/`<container>` START elements observed, regardless of
     * whether the object survived the audio-class / zero-resource filters
     * (zero-parse check). Zero with `numberReturned > 0` means the
     * server's DIDL never fired object element events at all — the
     * unescaped-Result cohort — which is a parse failure, not an empty page.
     */
    var observedObjectElements: Int = 0
        private set

    private var inItem = false
    private var itemId = ""
    private var itemParentId = ""
    private var itemTitle = ""
    private var itemArtist: String? = null
    private var itemAlbum: String? = null
    private var itemAlbumArtUri: String? = null
    private var itemClass: String? = null
    private val itemResources = mutableListOf<DIDLResource>()

    private var inContainer = false
    private var containerId2 = ""
    private var containerParentId = ""
    private var containerTitle = ""
    private var containerChildCount: Int? = null

    private var inRes = false
    private var resProtocolInfo = ""
    private var resDurationMs: Long? = null
    private var resSizeBytes: Long? = null
    private var resSampleRateHz: Int? = null
    private var resBitDepth: Int? = null
    private var resChannelCount: Int? = null
    private var resBitrateKbps: Int? = null
    private var resDiscarded = false
    private val resText = StringBuilder()

    private var captureField: String? = null
    private val captureBuffer = StringBuilder()

    override fun startElement(uri: String, localName: String, qName: String, attrs: Attributes) {
        // Use localName when namespace-aware parsing populates it; fall back to qName.
        // Both localName and qName are checked to handle the two common SAX modes:
        // namespace-aware (localName="title", qName="dc:title") and non-namespace-aware
        // (localName="" or same as qName).
        val local = localName.ifEmpty { qName }
        val qualified = qName.ifEmpty { localName }
        when {
            local == "item" -> startItem(attrs)
            local == "container" -> startContainer(attrs)
            local == "res" -> startRes(attrs)
            local == "title" || qualified == "dc:title" -> startCapture("title")
            local == "artist" || local == "creator" ||
                qualified == "dc:creator" || qualified == "upnp:artist" -> startCapture("artist")
            local == "album" || qualified == "upnp:album" -> startCapture("album")
            local == "albumArtURI" || qualified == "upnp:albumArtURI" -> startCapture("albumArtUri")
            local == "class" || qualified == "upnp:class" -> startCapture("upnpClass")
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (inRes && !resDiscarded) {
            resText.append(ch, start, length)
        }
        if (captureField != null) {
            captureBuffer.append(ch, start, length)
        }
    }

    override fun endElement(uri: String, localName: String, qName: String) {
        val local = localName.ifEmpty { qName }
        val qualified = qName.ifEmpty { localName }
        when {
            local == "item" -> endItem()
            local == "container" -> endContainer()
            local == "res" -> endRes()
            local == "title" || qualified == "dc:title" -> endCapture("title")
            local == "artist" || local == "creator" ||
                qualified == "dc:creator" || qualified == "upnp:artist" -> endCapture("artist")
            local == "album" || qualified == "upnp:album" -> endCapture("album")
            local == "albumArtURI" || qualified == "upnp:albumArtURI" -> endCapture("albumArtUri")
            local == "class" || qualified == "upnp:class" -> endCapture("upnpClass")
        }
    }

    /**
     * Builds a [BrowseResult] from the accumulated items and containers.
     *
     * @param totalMatches Total matching objects on the server (from Phase 1
     *   SOAP envelope parse). Negative values are normalized to [Int.MAX_VALUE].
     * @param numberReturned Actual number of objects returned in this page
     *   (from Phase 1 SOAP envelope parse).
     */
    fun buildResult(totalMatches: Int, numberReturned: Int): BrowseResult {
        val normalizedTotal = if (totalMatches < 0) Int.MAX_VALUE else totalMatches
        return BrowseResult(
            items = items.toList(),
            containers = containers.toList(),
            totalMatches = normalizedTotal,
            numberReturned = numberReturned,
        )
    }

    private fun startItem(attrs: Attributes) {
        observedObjectElements++
        inItem = true
        itemId = attrs.getValue("id") ?: ""
        itemParentId = attrs.getValue("parentID") ?: ""
        itemTitle = ""
        itemArtist = null
        itemAlbum = null
        itemAlbumArtUri = null
        itemClass = null
        itemResources.clear()
    }

    private fun endItem() {
        if (!inItem) return
        inItem = false

        // upnp:class audio-item filter.
        // Admit only items whose class starts with object.item.audioItem. Items with
        // other classes (video, image, playlist, etc.) are silently dropped — they
        // cannot be played by the audio pipeline. Items that omit upnp:class entirely
        // pass through (many real servers omit the class element on audio items).
        val cls = itemClass
        if (cls != null && !cls.startsWith("object.item.audioItem")) {
            Log.w(
                "ContentDirectoryClient",
                "ContentDirectoryClient: dropping DIDLItem [id=$itemId title=$itemTitle] — upnp:class=$cls is not audio",
            )
            return
        }

        if (itemResources.isEmpty()) {
            Log.w(
                "ContentDirectoryClient",
                "ContentDirectoryClient: dropping DIDLItem [id=$itemId title=$itemTitle] — no valid resource with URI",
            )
            return
        }
        items.add(
            DIDLItem(
                id = itemId,
                parentId = itemParentId,
                title = itemTitle,
                artist = itemArtist,
                album = itemAlbum,
                albumArtUri = itemAlbumArtUri,
                resources = itemResources.toList(),
                allResourcesTranscoded = itemResources.all {
                    ContentDirectoryClient.parseCiFlag(it.protocolInfo) == 1
                },
            ),
        )
    }

    private fun startContainer(attrs: Attributes) {
        observedObjectElements++
        inContainer = true
        containerId2 = attrs.getValue("id") ?: ""
        containerParentId = attrs.getValue("parentID") ?: ""
        containerTitle = ""
        // Negative counts are corrupt server metadata — treated as absent.
        containerChildCount = attrs.getValue("childCount")?.toIntOrNull()?.takeIf { it >= 0 }
    }

    private fun endContainer() {
        if (!inContainer) return
        inContainer = false
        containers.add(
            DIDLContainer(
                id = containerId2,
                parentId = containerParentId,
                title = containerTitle,
                childCount = containerChildCount,
            ),
        )
    }

    private fun startRes(attrs: Attributes) {
        inRes = true
        resText.clear()
        resDiscarded = false
        resProtocolInfo = attrs.getValue("protocolInfo") ?: ""
        resDurationMs = ContentDirectoryClient.parseDurationMs(attrs.getValue("duration"))
        // Negative sizes/rates are corrupt server metadata — treated as absent.
        resSizeBytes = attrs.getValue("size")?.toLongOrNull()?.takeIf { it >= 0 }
        resSampleRateHz = attrs.getValue("sampleFrequency")?.toIntOrNull()?.takeIf { it >= 0 }
        resBitDepth = attrs.getValue("bitsPerSample")?.toIntOrNull()
        resChannelCount = attrs.getValue("nrAudioChannels")?.toIntOrNull()
        resBitrateKbps = ContentDirectoryClient.bitrateKbps(attrs.getValue("bitrate")?.toLongOrNull())

        // DTCP-IP filter (§XI.F.1.7).
        if (ContentDirectoryClient.parseDtcpIpFlag(resProtocolInfo)) {
            resDiscarded = true
            // URI text not yet available in startElement; log will happen in endRes with uri.
        }
    }

    private fun endRes() {
        if (!inRes) return
        inRes = false
        val uri = resText.toString().trim()

        if (resDiscarded) {
            Log.w(
                "ContentDirectoryClient",
                "ContentDirectoryClient: discarding DTCP-IP-protected resource for item=$itemId uri=$uri",
            )
            return
        }

        if (uri.isEmpty()) {
            // Resource with no URI is silently dropped (no item-level log here;
            // the item-level drop log fires in endItem if this was the only resource).
            // Resources with empty or absent URI are filtered here at parse time and
            // never appear in item.resources. selectResource() receives only non-empty
            // URIs and does not need to null-check.
            return
        }

        if (inItem) {
            itemResources.add(
                DIDLResource(
                    uri = uri,
                    protocolInfo = resProtocolInfo,
                    durationMs = resDurationMs,
                    sizeBytes = resSizeBytes,
                    sampleRateHz = resSampleRateHz,
                    bitDepth = resBitDepth,
                    channelCount = resChannelCount,
                    bitrateKbps = resBitrateKbps,
                ),
            )
        }
    }

    private fun startCapture(field: String) {
        captureField = field
        captureBuffer.clear()
    }

    private fun endCapture(field: String) {
        if (captureField != field) return
        val text = captureBuffer.toString().trim()
        captureField = null
        when (field) {
            // Display-text fields are capped at parse — a pathological
            // multi-megabyte title from a broken server must never reach a
            // Compose text node. albumArtUri and upnpClass are deliberately
            // uncapped: truncating a URI or class token corrupts it outright,
            // and both are bounded upstream by the body-size ceiling.
            "title" -> {
                val capped = text.takeSurrogateSafe(MAX_TEXT_FIELD_CHARS)
                if (inItem) itemTitle = capped
                if (inContainer) containerTitle = capped
            }
            "artist" -> if (inItem && itemArtist == null) {
                itemArtist = text.takeSurrogateSafe(MAX_TEXT_FIELD_CHARS).ifEmpty { null }
            }
            "album" -> if (inItem) itemAlbum = text.takeSurrogateSafe(MAX_TEXT_FIELD_CHARS).ifEmpty { null }
            "albumArtUri" -> if (inItem) itemAlbumArtUri = text.ifEmpty { null }
            "upnpClass" -> if (inItem) itemClass = text.ifEmpty { null }
        }
    }

    private companion object {
        /** Cap for parsed display-text fields (title/artist/album). */
        private const val MAX_TEXT_FIELD_CHARS = 512

        /**
         * [String.take] that never splits a surrogate pair:
         * a plain code-unit `take(n)` whose boundary lands
         * inside a supplementary-plane character (emoji-class) would leave a
         * lone high surrogate — rendered as a replacement glyph downstream.
         * When the last kept unit is a high surrogate, drop it (n-1).
         */
        private fun String.takeSurrogateSafe(n: Int): String {
            if (length <= n) return this
            val cut = if (Character.isHighSurrogate(this[n - 1])) n - 1 else n
            return substring(0, cut)
        }
    }
}
