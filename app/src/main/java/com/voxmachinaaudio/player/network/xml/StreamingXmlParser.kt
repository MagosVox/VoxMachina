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

import org.xml.sax.ContentHandler
import org.xml.sax.EntityResolver
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory

/**
 * SAX-based XML parser backed by [SAXParserFactory] + `XMLReader`.
 *
 * Appropriate for potentially large DIDL-Lite Browse responses (hundreds of KB
 * for large media containers). Parses incrementally: the caller-supplied
 * [ContentHandler] receives SAX events as each element is encountered, without
 * loading the full document into memory. This avoids the GC pressure that a
 * DOM parse would impose on Browse responses containing hundreds of items.
 *
 * **XXE hardening** is applied via [XmlSecurityHardening.applyStreamingHardening]:
 * - `FEATURE_SECURE_PROCESSING = true` on [SAXParserFactory] — primary defence
 *   against billion-laughs DoS and external-entity resolution.
 * - `external-general-entities = false` on `XMLReader` — blocks `<!ENTITY>`
 *   declarations referencing external URIs (SSRF/LFI vector).
 * - `external-parameter-entities = false` on `XMLReader` — blocks parameter
 *   entities used in some DOCTYPE-based XXE variants.
 * - `disallow-doctype-decl = true` on `XMLReader` — requests refusal of any
 *   `<!DOCTYPE` declaration; witnessed inert (see [XmlSecurityHardening]'s
 *   class KDoc, "On-device posture", for the witnessed image).
 * - Entity resolver blanked — the live, witnessed external-entity defence on
 *   this path (see [XmlSecurityHardening]'s class KDoc, "On-device posture",
 *   for the resolver-invocation count), returning an empty [InputSource]
 *   before any `SYSTEM` URI is dereferenced.
 *
 * No Android framework dependencies. Usable in JVM unit tests without
 * Robolectric.
 */
internal class StreamingXmlParser {

    /**
     * Parses [input] via SAX, delivering events to [handler].
     *
     * **BOM stripping:** If [InputSource.getCharacterStream] is backed by a
     * string with a leading UTF-8 BOM (`\uFEFF`), the BOM is stripped before parsing.
     * JDK's SAX parser does not strip BOM and throws a SAXException on documents that
     * begin with `\uFEFF`. No real UPnP server emits BOM in practice; the guard is
     * defensive.
     *
     * @param input XML source to parse.
     * @param handler Mandatory [ContentHandler] to receive SAX events.
     * @param entityResolver Entity resolver installed on the reader; defaults to
     *   [XmlSecurityHardening.blankedResolver] (today's production behaviour, unchanged).
     *   Overridable only so `XmlDoctypePostureInstrumentedTest` can wrap
     *   the default in a counting decorator to witness whether it is consulted — no
     *   production caller supplies a non-default value.
     * @throws org.xml.sax.SAXException on malformed XML or a parse fault raised
     *   by the handler itself.
     * @throws java.io.IOException on read failure.
     */
    fun parse(
        input: InputSource,
        handler: ContentHandler,
        entityResolver: EntityResolver = XmlSecurityHardening.blankedResolver(),
    ) {
        // Strip leading BOM when the input is backed by a character stream.
        // readText() consumes the Reader, so we always wrap the result in a fresh
        // InputSource — even when no BOM was found — to avoid feeding an exhausted
        // Reader to the SAX parser.
        val effectiveInput = input.characterStream?.let { reader ->
            val text = reader.readText()
            val stripped = text.removePrefix("\uFEFF")
            InputSource(StringReader(stripped))
        } ?: input

        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
        }

        val xmlReader = factory.newSAXParser().xmlReader.apply {
            XmlSecurityHardening.applyStreamingHardening(factory, this)
            // Blank entity resolver: defense-in-depth so that any external entity
            // reference which bypasses the feature guards returns an empty
            // InputSource instead of performing an actual network or filesystem read.
            setEntityResolver(entityResolver)
            contentHandler = handler
        }

        xmlReader.parse(effectiveInput)
    }
}
