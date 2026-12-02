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

import org.xml.sax.EntityResolver
import org.xml.sax.InputSource
import org.xml.sax.XMLReader
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.SAXParserFactory

/**
 * Shared XXE-hardening helpers for [DomXmlParser] and [StreamingXmlParser].
 *
 * All feature-set calls are individually wrapped in [runCatching] to survive
 * Android API-level variation (some `javax.xml` features are unavailable on
 * older API levels or non-Xerces implementations). Failure to apply a single
 * feature is silent — the remaining features still take effect, providing
 * layered defence.
 *
 * **On-device posture (WITNESSED on the Android 16 AVD, API 36, the `targetSdk`; the
 * proof is `XmlDoctypePostureInstrumentedTest`, whose own class KDoc logs
 * the image identity per test). This app's `minSdk` 29 floor is
 * UNWITNESSED — libcore's XML stack and the bundled libexpat differ across
 * that seven-release span.**
 * The witnessed image's `DocumentBuilderFactory.newInstance()` resolves to
 * libcore's `org.apache.harmony.xml.parsers.DocumentBuilderFactoryImpl`,
 * whose `setFeature` recognises only namespace-awareness/validation and
 * THROWS `ParserConfigurationException` for `disallow-doctype-decl`; its
 * `SAXParserFactory`'s `XMLReader` (`org.apache.harmony.xml.ExpatReader`)
 * likewise throws `SAXNotRecognizedException` for the same feature name. Both
 * throws are caught by this object's own `runCatching` wraps below — **on
 * the witnessed image `disallow-doctype-decl` is INERT: no DOCTYPE-bearing
 * document is refused, on either parse path.**
 *
 * The live, witnessed defences diverge by parser, per
 * `XmlDoctypePostureInstrumentedTest`'s own resolver-invocation count (
 * a counting [EntityResolver] wrapping [blankedResolver]):
 * - **DOM:** `isExpandEntityReferences = false` — WITNESSED to leave every
 *   entity reference reaching the DOM layer as an unexpanded
 *   `ENTITY_REFERENCE_NODE`, never substituted into the tree, for BOTH
 *   internal and external entities. The entity resolver is separately
 *   witnessed NEVER consulted for an external entity (invocation count 0).
 *   READ FROM THE LIBCORE SOURCE (`org.apache.harmony.xml.parsers.
 *   DocumentBuilderImpl`, not witnessed on device): that count is 0 because
 *   the resolver callback is an unimplemented stub on the DOM path
 *   (`if (entityResolver != null) { // TODO Implement this... }`) — inert
 *   by construction, independent of `isExpandEntityReferences`.
 *   `isExpandEntityReferences = false` is the witnessed reason the NODE
 *   stays unexpanded; it is NOT the reason the resolver is silent — the two
 *   facts do not share a cause, and must never be fused into one.
 * - **Streaming (SAX):** the blanked [EntityResolver] ([blankedResolver]).
 *   The streaming path DOES substitute an internal entity's declared text
 *   into delivered character data (unlike DOM); for an external entity, the
 *   resolver is witnessed consulted exactly once (invocation count 1) and
 *   its empty [InputSource] is what keeps the `SYSTEM` URI from ever being
 *   dereferenced — a live [java.net.ServerSocket] the test itself opens on
 *   the URI's port never sees a connection.
 *
 * Both paths therefore share the OUTCOME (no `SYSTEM` URI is ever
 * dereferenced) but not the MECHANISM — do not generalise one parser's live
 * defence onto the other. `FEATURE_SECURE_PROCESSING` and
 * `accessExternalDTD`/`accessExternalSchema` are, likewise, unrecognised by
 * the witnessed image's factories and are equally inert there — kept
 * because they are harmless and correct on any platform XML stack that DOES
 * honour them (the JVM unit suite, `XmlParserTest`, proves that side).
 * The (unbuilt) forward fix
 * direction: a pre-scan `<!DOCTYPE` rejection ahead of either parser, the
 * one shape that would make refusal live on the witnessed image.
 *
 * **Hardening applied by [applyDomHardening]:**
 * - `FEATURE_SECURE_PROCESSING = true` — inert on the witnessed image's
 *   factory (see above); correct where a platform XML stack does honour it.
 * - `ACCESS_EXTERNAL_DTD` / `ACCESS_EXTERNAL_SCHEMA` set to `""` — Java SE
 *   constants absent from Android's `javax.xml`; wrapped in `runCatching`;
 *   inert there for the same reason.
 * - `isExpandEntityReferences = false` — the live, witnessed DOM-path
 *   defence (see above): an entity reference reaching the DOM layer is left
 *   unexpanded rather than substituted, regardless of whether the SAX
 *   parser underneath would ordinarily expand it.
 * - `disallow-doctype-decl = true` — requests that the underlying parser
 *   throw on any `<!DOCTYPE` declaration; witnessed inert (see above) —
 *   kept for parity with [applyStreamingHardening] and for a platform XML
 *   stack that does honour it; wrapped in `runCatching`.
 *
 * **Hardening applied by [applyStreamingHardening]:**
 * - `FEATURE_SECURE_PROCESSING = true` on [SAXParserFactory] — inert on the
 *   witnessed image's `ExpatReader`, for the same reason as the DOM side.
 * - `external-general-entities = false` on [XMLReader] — requests blocking
 *   `<!ENTITY>` referencing external URIs (SSRF/LFI vector); the blanked
 *   entity resolver is the witnessed live defence (see above), consulted
 *   once per external entity reference.
 * - `external-parameter-entities = false` on [XMLReader] — parameter-entity
 *   XXE variant guard, same caveat.
 * - `disallow-doctype-decl = true` on [XMLReader] — requests the parser
 *   reject any `<!DOCTYPE` declaration; witnessed inert (see above); wrapped
 *   in `runCatching`.
 */
internal object XmlSecurityHardening {

    /**
     * Applies XXE hardening to [factory] for DOM-based parsing.
     *
     * Call before invoking [DocumentBuilderFactory.newDocumentBuilder]. The
     * caller is responsible for also blanking the entity resolver on the
     * resulting [javax.xml.parsers.DocumentBuilder] as defense-in-depth.
     */
    fun applyDomHardening(factory: DocumentBuilderFactory) {
        factory.isExpandEntityReferences = false

        // Primary XXE defence at the factory level.
        runCatching {
            factory.setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true)
        }

        // ACCESS_EXTERNAL_DTD / ACCESS_EXTERNAL_SCHEMA restrict URIs permitted
        // for DTD and schema resolution. Setting to "" blocks all external
        // DTD/schema fetches. Java SE constants absent from Android's javax.xml;
        // hence runCatching.
        runCatching {
            factory.setAttribute(
                "http://javax.xml.XMLConstants/property/accessExternalDTD",
                "",
            )
        }
        runCatching {
            factory.setAttribute(
                "http://javax.xml.XMLConstants/property/accessExternalSchema",
                "",
            )
        }

        // Requests refusal of DOCTYPE declarations where the platform honours
        // it; witnessed inert on the witnessed image (see this object's
        // class KDoc, "On-device posture").
        runCatching {
            factory.setFeature(
                "http://apache.org/xml/features/disallow-doctype-decl",
                true,
            )
        }
    }

    /**
     * Applies XXE hardening to [factory] and [reader] for SAX-based parsing.
     *
     * Call after creating the [XMLReader] from [SAXParserFactory.newSAXParser].
     * The caller is responsible for also blanking the entity resolver on [reader]
     * as defense-in-depth.
     */
    fun applyStreamingHardening(factory: SAXParserFactory, reader: XMLReader) {
        // Primary XXE defence at the factory level.
        runCatching {
            factory.setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true)
        }

        // Block external general entities (e.g. <!ENTITY foo SYSTEM "http://…">).
        runCatching {
            reader.setFeature(
                "http://xml.org/sax/features/external-general-entities",
                false,
            )
        }
        // Block external parameter entities (used in some DOCTYPE-based XXE).
        runCatching {
            reader.setFeature(
                "http://xml.org/sax/features/external-parameter-entities",
                false,
            )
        }
        // Requests refusal of DOCTYPE declarations where the platform honours
        // it; witnessed inert on the witnessed image (see this object's
        // class KDoc, "On-device posture").
        runCatching {
            reader.setFeature(
                "http://apache.org/xml/features/disallow-doctype-decl",
                true,
            )
        }
    }

    /** Returns an empty [InputSource] — used to blank entity resolvers as defense-in-depth. */
    fun emptyInputSource(): InputSource = InputSource(StringReader(""))

    /**
     * The blanked [EntityResolver] both [DomXmlParser] and [StreamingXmlParser] install
     * as their default resolver. Named as a factory (rather than inlined at each call
     * site) so a test can wrap it in a counting decorator and witness
     * whether it is actually consulted for a given document, without altering what
     * either parse path does by default.
     */
    fun blankedResolver(): EntityResolver = EntityResolver { _, _ -> emptyInputSource() }
}
