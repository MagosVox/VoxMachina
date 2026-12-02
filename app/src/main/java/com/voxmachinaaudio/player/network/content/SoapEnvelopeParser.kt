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
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader

/**
 * Phase 1 of the two-phase DIDL-Lite parse.
 *
 * **Problem:** Real UPnP Browse responses XML-escape the DIDL-Lite content
 * inside `<Result>`:
 * ```xml
 * <Result>&lt;DIDL-Lite ...&gt;&lt;item id="1"&gt;...&lt;/item&gt;&lt;/DIDL-Lite&gt;</Result>
 * ```
 * A SAX parser walking this stream sees `<Result>` content as a single
 * `characters()` callback — never as nested XML elements. A
 * single-pass parse would return `BrowseResult.items = []` on every real
 * server because DIDL-Lite element events (`<item>`, `<res>`, etc.) are only
 * visible after the `<Result>` text is re-parsed as XML.
 *
 * **Solution:** Two-phase parse.
 * - Phase 1 (this class): SAX-parse the SOAP envelope to extract `<Result>`
 *   text content (SAX automatically un-escapes `&lt;` → `<`, etc., yielding
 *   valid DIDL-Lite XML), `<TotalMatches>` integer, and `<NumberReturned>`
 *   integer. Returns [SoapBrowseResponse].
 * - Phase 2 ([DidlLiteHandler] via [ContentDirectoryClient.parseDidlLitePhase2]):
 *   Wraps the decoded DIDL-Lite string in an `InputSource(StringReader(...))` and
 *   runs it through [StreamingXmlParser] with [DidlLiteHandler].
 *
 * @param streamingParser SAX parser for the SOAP envelope itself.
 */
internal class SoapEnvelopeParser(
    private val streamingParser: StreamingXmlParser,
) {

    /**
     * Parses [soapBody] (the full HTTP response body) and returns the extracted
     * SOAP Browse response fields.
     *
     * @throws org.xml.sax.SAXException on malformed XML.
     * @throws java.io.IOException on read failure.
     */
    fun parse(soapBody: String): SoapBrowseResponse {
        val handler = SoapEnvelopeHandler()
        streamingParser.parse(InputSource(StringReader(soapBody)), handler)
        return SoapBrowseResponse(
            resultXml = handler.resultXml,
            totalMatches = handler.totalMatches,
            numberReturned = handler.numberReturned,
            sawSoapFault = handler.sawSoapFault,
        )
    }
}

/**
 * Extracted fields from a UPnP `BrowseResponse` SOAP envelope.
 *
 * @property resultXml The decoded DIDL-Lite XML string (SAX has already
 *   un-escaped `&lt;` → `<`, etc. during `characters()` accumulation).
 *   May be empty if the server returned no `<Result>` element.
 * @property totalMatches Value of `<TotalMatches>` from the envelope; 0 if absent.
 * @property numberReturned Value of `<NumberReturned>` from the envelope; 0 if absent.
 * @property sawSoapFault Whether the envelope contained a SOAP `<Fault>` element
 *   (fault-with-200 cohort — some servers answer a failed Browse with a fault
 *   body under HTTP 200; without this flag the caller would read it as an empty
 *   success).
 */
internal data class SoapBrowseResponse(
    val resultXml: String,
    val totalMatches: Int,
    val numberReturned: Int,
    val sawSoapFault: Boolean = false,
)

/**
 * SAX handler that extracts `<Result>`, `<TotalMatches>`, and `<NumberReturned>`
 * from a UPnP SOAP Browse response envelope.
 *
 * The `<Result>` element contains XML-escaped DIDL-Lite content. SAX
 * automatically un-escapes `&lt;` → `<` and `&amp;` → `&` during the
 * `characters()` callback, so [resultXml] contains valid DIDL-Lite XML
 * ready for Phase 2 re-parse.
 */
private class SoapEnvelopeHandler : DefaultHandler() {

    var resultXml: String = ""
    var totalMatches: Int = 0
    var numberReturned: Int = 0

    /** True when the envelope carried a SOAP `<Fault>` element (fault-with-200). */
    var sawSoapFault: Boolean = false

    private var captureTarget: String? = null
    private val captureBuffer = StringBuilder()

    override fun startElement(uri: String, localName: String, qName: String, attrs: Attributes) {
        val name = localName.ifEmpty { qName }
        when (name) {
            "Result", "TotalMatches", "NumberReturned" -> {
                captureTarget = name
                captureBuffer.clear()
            }
            // Namespace-agnostic match mirrors the capture targets above; the SOAP
            // 1.1 fault element is <s:Fault> with localName "Fault".
            "Fault" -> sawSoapFault = true
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (captureTarget != null) captureBuffer.append(ch, start, length)
    }

    override fun endElement(uri: String, localName: String, qName: String) {
        val name = localName.ifEmpty { qName }
        if (name != captureTarget) return
        val text = captureBuffer.toString()
        when (captureTarget) {
            "Result" -> resultXml = text
            "TotalMatches" -> totalMatches = text.trim().toIntOrNull() ?: 0
            "NumberReturned" -> numberReturned = text.trim().toIntOrNull() ?: 0
        }
        captureTarget = null
    }
}
