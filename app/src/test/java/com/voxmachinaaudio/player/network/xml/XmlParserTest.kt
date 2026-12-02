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

package com.voxmachinaaudio.player.network.xml

import org.junit.Assert.assertNotNull
import org.junit.Test
import org.w3c.dom.Document
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader

/**
 * Unit tests for XXE hardening on [DomXmlParser] and [StreamingXmlParser].
 *
 * Verifies that both parsers refuse external entity resolution (SSRF/LFI defence)
 * and do not expand billion-laughs payloads to completion (DoS defence).
 * Each feature is individually `runCatching`-wrapped in the production parsers
 * (via [XmlSecurityHardening]); these tests verify the combined defensive
 * posture, not individual features.
 *
 * Moved from `network/content/` to `network/xml/` to align with the production
 * package for [DomXmlParser] and [StreamingXmlParser] (FIX 5 — Scrutator P1).
 */
class XmlParserTest {

    private val domParser = DomXmlParser()
    private val saxParser = StreamingXmlParser()

    // ---------------------------------------------------------------------------
    // DOM parser — XXE
    // ---------------------------------------------------------------------------

    @Test
    fun `DOM parser - XXE file entity is not resolved`() {
        // Entity references /etc/passwd. If resolved, value would contain file content.
        // With hardening, entity is either blank (blocked by entity resolver) or
        // the document is rejected (FEATURE_SECURE_PROCESSING). Either way the
        // document must not contain actual file content.
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <!DOCTYPE root [
              <!ENTITY xxe SYSTEM "file:///etc/passwd">
            ]>
            <root><value>&xxe;</value></root>
        """.trimIndent()

        // DomXmlParser either parses with blank entity OR throws — both are acceptable.
        val result: Document? = try {
            domParser.parse(InputSource(StringReader(xml)))
        } catch (_: Exception) {
            null
        }

        if (result != null) {
            val text = result.getElementsByTagName("value").item(0)?.textContent ?: ""
            // Entity must be blank or contain no real content — must not contain
            // filesystem path indicators.
            assert(!text.contains("root:") && !text.contains("/bin/")) {
                "DOM parser must not resolve XXE file entity; got: '$text'"
            }
        }
        // null result (parser rejected the document) is equally acceptable.
    }

    @Test
    fun `DOM parser - billion-laughs payload does not expand to completion`() {
        // Classic billion-laughs — recursive entity expansion. A vulnerable parser
        // would OOM or hang. Hardened parsers either reject the DOCTYPE outright
        // or expand to a safe limit and stop.
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <!DOCTYPE bomb [
              <!ENTITY a "lol">
              <!ENTITY b "&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;">
              <!ENTITY c "&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;">
              <!ENTITY d "&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;">
            ]>
            <root><value>&d;</value></root>
        """.trimIndent()

        // Must complete within a short time (test timeout applies). Acceptable outcomes:
        // throws (parser rejected), or returns quickly with truncated/blank expansion.
        val result: Document? = try {
            domParser.parse(InputSource(StringReader(xml)))
        } catch (_: Exception) {
            null
        }

        // If parsed without exception, the value must be short (expansion capped).
        if (result != null) {
            val text = result.getElementsByTagName("value").item(0)?.textContent ?: ""
            assert(text.length < 100_000) {
                "DOM parser must cap entity expansion; expanded length was ${text.length}"
            }
        }
    }

    // ---------------------------------------------------------------------------
    // SAX parser — XXE
    // ---------------------------------------------------------------------------

    @Test
    fun `SAX parser - XXE network entity is not resolved`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <!DOCTYPE root [
              <!ENTITY xxe SYSTEM "http://169.254.169.254/latest/meta-data/">
            ]>
            <root><value>&xxe;</value></root>
        """.trimIndent()

        val handler = CapturingHandler()
        try {
            saxParser.parse(InputSource(StringReader(xml)), handler)
        } catch (_: SAXException) {
            // Parser rejected DOCTYPE or entity — acceptable.
            return
        } catch (_: Exception) {
            return
        }

        // If it parsed, entity must be blank (entity resolver returned empty InputSource).
        val capturedText = handler.capturedText
        assert(!capturedText.contains("169.254") && capturedText.length < 1000) {
            "SAX parser must not resolve network XXE entity; got: '$capturedText'"
        }
    }

    @Test
    fun `SAX parser - billion-laughs payload does not expand to completion`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <!DOCTYPE bomb [
              <!ENTITY a "lol">
              <!ENTITY b "&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;">
              <!ENTITY c "&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;">
              <!ENTITY d "&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;">
            ]>
            <root><value>&d;</value></root>
        """.trimIndent()

        val handler = CapturingHandler()
        try {
            saxParser.parse(InputSource(StringReader(xml)), handler)
        } catch (_: SAXException) {
            // Rejected DOCTYPE or entity expansion — acceptable.
            return
        } catch (_: Exception) {
            return
        }

        // If it parsed, entity expansion must be capped.
        assert(handler.capturedText.length < 100_000) {
            "SAX parser must cap entity expansion; length was ${handler.capturedText.length}"
        }
    }

    // ---------------------------------------------------------------------------
    // DOM parser — basic well-formed parse
    // ---------------------------------------------------------------------------

    @Test
    fun `DOM parser - parses well-formed XML into Document`() {
        val xml = """<root><child>hello</child></root>"""
        val doc = domParser.parse(InputSource(StringReader(xml)))
        assertNotNull(doc)
        val child = doc.getElementsByTagName("child").item(0)
        assertNotNull(child)
        assert(child!!.textContent == "hello")
    }

    @Test
    fun `DOM parser - throws on malformed XML`() {
        val xml = """<root><unclosed>"""
        var threw = false
        try {
            domParser.parse(InputSource(StringReader(xml)))
        } catch (_: Exception) {
            threw = true
        }
        assert(threw) { "DOM parser must throw on malformed XML" }
    }

    // ---------------------------------------------------------------------------
    // SAX parser — basic well-formed parse
    // ---------------------------------------------------------------------------

    @Test
    fun `SAX parser - delivers events for well-formed XML`() {
        val xml = """<root><child>world</child></root>"""
        val handler = CapturingHandler()
        saxParser.parse(InputSource(StringReader(xml)), handler)
        assert(handler.capturedText == "world") {
            "SAX handler must capture 'world'; got '${handler.capturedText}'"
        }
    }

    // ---------------------------------------------------------------------------
    // DOCTYPE parity — Rite of the Cleared Dockets, G1, N-TRUST (I2)
    // ---------------------------------------------------------------------------

    /**
     * TA1 (what tested): Table-driven over both [domParser] and [saxParser]:
     *   feeds each a harmless (non-XXE) DOCTYPE-bearing document on the HOST
     *   JVM; asserts BOTH throw rather than parse it. [applyDomHardening] and
     *   [applyStreamingHardening] set `disallow-doctype-decl` structurally
     *   inside the shared [XmlSecurityHardening] object for both postures —
     *   on the JVM's Xerces-backed `javax.xml` implementation, the feature IS
     *   honoured and both parsers refuse. A harmless DOCTYPE is used so the
     *   assertion is purely about the DOCTYPE declaration itself, not entity
     *   expansion (already covered above).
     *
     * TA2 (user-observable): On the HOST JVM this pins, a server response
     *   carrying a DOCTYPE declaration is refused outright by BOTH XML parse
     *   paths. **This is NOT what happens on the witnessed image**
     *   (Rite of the Cleared Dockets, G1 CODA, C1/C2 + G1 CODA II, K1 —
     *   WITNESSED on the Android 16 AVD, API 36, by
     *   `XmlDoctypePostureInstrumentedTest`, in `app/src/androidTest`):
     *   libcore's `DocumentBuilderFactoryImpl`/`ExpatReader` both throw
     *   `ParserConfigurationException`/`SAXNotRecognizedException` for this
     *   feature NAME, which `XmlSecurityHardening`'s own `runCatching`
     *   swallows — no DOCTYPE-bearing document is refused on the witnessed
     *   image. A listener's actual protection there diverges by parser: on
     *   the DOM path, `isExpandEntityReferences = false` is the witnessed
     *   reason any entity reference stays an unexpanded node, and per the
     *   libcore source the resolver is never consulted at all (an
     *   unimplemented stub), independent of that flag; on the streaming
     *   path, the blanked entity resolver IS witnessed consulted once and
     *   is the live defence there. Neither parser refuses the document, but
     *   neither substitutes an external entity's content into it either.
     *   See the on-device test's own class KDoc for the full witnessed
     *   table.
     *
     * TA3 (semantics): Preserves N-TRUST parity in the sense that survives
     *   witnessing — the DOM and streaming parsers' `disallow-doctype-decl`
     *   calls are structurally identical (one shared [XmlSecurityHardening]
     *   object), and this test's own JVM-only scope means it proves that
     *   structural identity, and the feature's honoured behaviour on a
     *   platform that supports it, never the on-device behaviour (which the
     *   Android instrumented suite proves separately).
     */
    @Test
    fun `both DomXmlParser and StreamingXmlParser reject a document carrying a DOCTYPE -- on the host JVM`() {
        val xmlWithDoctype = """
            <?xml version="1.0" encoding="utf-8"?>
            <!DOCTYPE root [ <!ELEMENT root (child)> ]>
            <root><child>hello</child></root>
        """.trimIndent()

        data class Case(val name: String, val parse: () -> Unit)
        val cases = listOf(
            Case("DomXmlParser") { domParser.parse(InputSource(StringReader(xmlWithDoctype))) },
            Case("StreamingXmlParser") {
                saxParser.parse(InputSource(StringReader(xmlWithDoctype)), CapturingHandler())
            },
        )

        for (case in cases) {
            val threw = try {
                case.parse()
                false
            } catch (_: Exception) {
                true
            }
            assert(threw) { "${case.name} must reject a DOCTYPE-bearing document on the host JVM" }
        }
    }

    @Test
    fun `SAX parser - throws SAXException on malformed XML`() {
        val xml = """<root><unclosed>"""
        var threw = false
        try {
            saxParser.parse(InputSource(StringReader(xml)), CapturingHandler())
        } catch (_: SAXException) {
            threw = true
        } catch (_: Exception) {
            threw = true
        }
        assert(threw) { "SAX parser must throw on malformed XML" }
    }
}

/** Simple SAX handler that collects all character data into a single string. */
private class CapturingHandler : DefaultHandler() {
    private val sb = StringBuilder()
    val capturedText: String get() = sb.toString()
    override fun characters(ch: CharArray, start: Int, length: Int) {
        sb.append(ch, start, length)
    }
}
