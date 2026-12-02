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

import org.w3c.dom.Document
import org.xml.sax.EntityResolver
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * DOM-based XML parser backed by [DocumentBuilderFactory].
 *
 * Appropriate for small, fixed-shape XML documents such as UPnP device
 * descriptions (~2-4 KB typical). Loads the full document into memory as a
 * [Document] tree; do not use for large DIDL-Lite Browse responses.
 *
 * **XXE hardening** is applied via [XmlSecurityHardening.applyDomHardening]:
 * - `FEATURE_SECURE_PROCESSING = true` — blocks billion-laughs DoS and limits
 *   XML expansion to safe bounds, on a platform XML stack that honours it.
 * - `ACCESS_EXTERNAL_DTD` / `ACCESS_EXTERNAL_SCHEMA` set to `""` — no URI
 *   scheme allowed for external DTD/schema resolution, on a platform XML
 *   stack that honours it.
 * - `isExpandEntityReferences = false` — suppresses entity expansion at the
 *   DOM layer; witnessed to leave every entity reference, internal or
 *   external, as an unexpanded node rather than substituted text (see
 *   [XmlSecurityHardening]'s class KDoc, "On-device posture", for the
 *   witnessed image, the resolver-invocation count, and — separately —
 *   the source-read cause for why the resolver itself is silent on this
 *   path; the two facts do not share a cause).
 * - `disallow-doctype-decl = true` — requests that the underlying parser
 *   throw on any DOCTYPE declaration; witnessed inert (see
 *   [XmlSecurityHardening]'s class KDoc) — kept for parity with the
 *   streaming parser's own call and for a platform XML stack that does
 *   honour it.
 * - Entity resolver blanked — defense-in-depth; witnessed NEVER consulted
 *   for an external entity on this path (see [XmlSecurityHardening]'s class
 *   KDoc, "On-device posture", for the witnessed count and — per the
 *   libcore source, read, not witnessed on device — the construction-level
 *   cause, distinct from `isExpandEntityReferences` above).
 *
 * No Android framework dependencies. Usable in JVM unit tests without
 * Robolectric.
 */
internal class DomXmlParser {

    /**
     * Parses [input] into a DOM [Document].
     *
     * **BOM stripping:** If [InputSource.getCharacterStream] is backed by a
     * string with a leading UTF-8 BOM (`\uFEFF`), the BOM is stripped before parsing.
     * JDK's DOM parser does not strip BOM characters and throws a SAXException on
     * documents that begin with `\uFEFF`. No real UPnP server emits BOM in practice;
     * the guard is defensive.
     *
     * @param input XML to parse.
     * @param entityResolver Entity resolver installed on the builder; defaults to
     *   [XmlSecurityHardening.blankedResolver] (today's production behaviour, unchanged).
     *   Overridable only so `XmlDoctypePostureInstrumentedTest` can wrap
     *   the default in a counting decorator to witness whether it is consulted — no
     *   production caller supplies a non-default value.
     * @return The parsed [Document].
     * @throws javax.xml.parsers.ParserConfigurationException on factory misconfiguration.
     * @throws org.xml.sax.SAXException on malformed XML.
     * @throws java.io.IOException on read failure.
     */
    fun parse(
        input: InputSource,
        entityResolver: EntityResolver = XmlSecurityHardening.blankedResolver(),
    ): Document {
        // Strip leading BOM when the input is backed by a character stream.
        // readText() consumes the Reader, so we always wrap the result in a fresh
        // InputSource — even when no BOM was found — to avoid feeding an exhausted
        // Reader to the DOM builder.
        val effectiveInput = input.characterStream?.let { reader ->
            val text = reader.readText()
            val stripped = text.removePrefix("\uFEFF")
            InputSource(StringReader(stripped))
        } ?: input

        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            XmlSecurityHardening.applyDomHardening(this)
        }

        val builder = factory.newDocumentBuilder()
        // Blank entity resolver: any external entity reference that reaches the
        // resolver returns an empty InputSource rather than performing a
        // filesystem or network read. Defense-in-depth alongside FEATURE_SECURE_PROCESSING.
        builder.setEntityResolver(entityResolver)

        val doc = builder.parse(effectiveInput)
        doc.documentElement.normalize()
        return doc
    }
}
