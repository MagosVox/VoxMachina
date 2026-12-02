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

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.w3c.dom.Document
import org.w3c.dom.Node
import org.xml.sax.EntityResolver
import org.xml.sax.InputSource
import org.xml.sax.SAXNotRecognizedException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParserFactory

/**
 * WITNESSES the on-device DOCTYPE/entity posture of both production XML
 * parse paths — Rite of the Cleared Dockets, G1 CODA, C1 (curing the
 * post-seal Errant's Attack 5, N-TRUST) and G1 CODA II, K1/K2 (curing the
 * second post-seal Errant's E1/E2: a void external-entity control stamped
 * "never dereferenced" without ever opening a listener, and an unidentified
 * witness platform).
 *
 * **Witnessed image (G1 CODA II, K2).** This class's own [logWitnessBanner]
 * logs `Build.VERSION.SDK_INT`, `Build.VERSION.RELEASE`, `Build.FINGERPRINT`
 * and both factories' concrete implementation class names at the top of
 * every test, to logcat tag [TAG]. On the image this coda ran against —
 * **the Android 16 AVD (API 36, the `targetSdk`)** — those resolve to
 * `SDK_INT=36`, `DocumentBuilderFactory.newInstance()` =
 * `org.apache.harmony.xml.parsers.DocumentBuilderFactoryImpl`, and
 * `SAXParserFactory.newInstance().newSAXParser().xmlReader` =
 * `org.apache.harmony.xml.ExpatReader`. This table, and every KDoc sentence
 * it feeds ([XmlSecurityHardening]'s "On-device posture", [DomXmlParser]'s
 * and [StreamingXmlParser]'s own KDocs), is witnessed on that image ONLY —
 * this app's `minSdk` 29 floor is UNWITNESSED (libcore's XML stack and the
 * bundled libexpat differ across that seven-release span; D-CD-10's rite
 * witnesses the floor). Implementation class names are logged, not pinned
 * by name in an assertion — pinning a concrete platform-internal class name
 * would make this test brittle to an AOSP/AVD image change the app has no
 * control over; the exception TYPE each factory throws is the load-bearing
 * fact and is asserted in [rawDisallowDoctypeDeclFeatureCall_throwsOnBothFactories_onThisDevice].
 *
 * **Witnessed table (this class's own first, permissive pass; logcat tag
 * `XmlDoctypePosture`, 2026-09-15, Android 16 AVD API 36):**
 *
 * | Parser | Document | Outcome |
 * |---|---|---|
 * | DOM | plain, no DOCTYPE | parses, `value` textContent = `hello` |
 * | DOM | internal-entity DOCTYPE | parses (does NOT throw); `value`'s sole child is an unexpanded [Node.ENTITY_REFERENCE_NODE] named `e` — no expansion, `isExpandEntityReferences = false` is the live defence |
 * | DOM | external-entity DOCTYPE (`SYSTEM` URI pointed at a loopback [ServerSocket] this test itself opens) | parses (does NOT throw); identical unexpanded-reference shape; the resolver invocation count and a timed-out `accept()` on the listener together witness that the `SYSTEM` URI is never dereferenced — see [domParser_neverRefusesADoctype_butLeavesEveryEntityUnexpanded]'s own KDoc for the count and its attribution |
 * | SAX/streaming | plain, no DOCTYPE | parses, captured text = `hello` |
 * | SAX/streaming | internal-entity DOCTYPE | parses (does NOT throw); captured text = `EXPANDED` — the internal entity IS expanded on this path, unlike DOM |
 * | SAX/streaming | external-entity DOCTYPE (loopback [ServerSocket]) | parses (does NOT throw); captured text = `` (empty); resolver invocation count and a timed-out `accept()` together witness that the `SYSTEM` URI is never dereferenced — see [streamingParser_neverRefusesADoctype_expandsInternalEntitiesButBlanksExternalOnes]'s own KDoc for the count and its attribution |
 *
 * **Conclusion this class exists to prove:** neither production XML parser
 * refuses a DOCTYPE-bearing document on this device. The Errant's Attack 5
 * (fetched live from libcore's `DocumentBuilderFactoryImpl.setFeature` /
 * `ExpatReader.setFeature` source: `disallow-doctype-decl` throws
 * `ParserConfigurationException` / `SAXNotRecognizedException` and is
 * swallowed by the production `runCatching` wrap) is confirmed BY WITNESS,
 * not merely by source-read. G1 CODA's C2, and G1 CODA II's K1/K2, retrue
 * `XmlSecurityHardening` / `DomXmlParser` / `StreamingXmlParser`'s KDocs and
 * this class's own TA blocks to this table; this class is the record they
 * point to.
 */
@RunWith(AndroidJUnit4::class)
class XmlDoctypePostureInstrumentedTest {

    private val domParser = DomXmlParser()
    private val saxParser = StreamingXmlParser()

    /** Same capturing shape as [XmlParserTest]'s own private handler. */
    private class CapturingHandler : DefaultHandler() {
        private val sb = StringBuilder()
        val capturedText: String get() = sb.toString()
        override fun characters(ch: CharArray, start: Int, length: Int) {
            sb.append(ch, start, length)
        }
    }

    /**
     * Decorates [delegate] to count how many times it is consulted — G1 CODA
     * II, K1(b). Delegates to the production [XmlSecurityHardening.blankedResolver]
     * so the wrapped behaviour (an empty [InputSource], no read) is identical to
     * today's default; only the count is new.
     */
    private class CountingResolver(private val delegate: EntityResolver) : EntityResolver {
        var invocationCount: Int = 0
            private set

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource {
            invocationCount++
            return delegate.resolveEntity(publicId, systemId)
        }
    }

    private companion object {
        const val TAG = "XmlDoctypePosture"

        /** How long [ServerSocket.accept] waits before this test treats "nothing
         *  connected" as witnessed rather than merely unobserved (G1 CODA II, K1a). */
        const val ACCEPT_TIMEOUT_MS = 1500

        /** (a) No DOCTYPE at all — the parity table's control case. */
        const val PLAIN_XML = "<root><value>hello</value></root>"

        /** (b) DOCTYPE with an internal (non-external) entity — no network/filesystem reach possible. */
        const val INTERNAL_ENTITY_XML = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
            "<!DOCTYPE d [<!ENTITY e \"EXPANDED\">]><d><value>&e;</value></d>"

        /**
         * (c) DOCTYPE with an external entity referencing [port] on loopback — the
         * caller is expected to have a [ServerSocket] actually bound to that port
         * (G1 CODA II, K1a: a live listener, not a closed port, is what makes a
         * timed-out `accept()` mean "never dereferenced" rather than "nothing was
         * listening either way").
         */
        fun externalEntityXml(port: Int): String = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
            "<!DOCTYPE d [<!ENTITY e SYSTEM \"http://127.0.0.1:$port/nothing\">]><d><value>&e;</value></d>"

        /** Logs the witnessed image identity once per test (G1 CODA II, K2) — ONE
         *  line naming the SDK level, build fingerprint and both factories' concrete
         *  implementation classes, so the KDoc's "witnessed on the Android 16 AVD"
         *  claim is reconstructible from logcat rather than resting on an ADB serial. */
        fun logWitnessBanner(testName: String) {
            val domImpl = DocumentBuilderFactory.newInstance().javaClass.name
            val saxImpl = SAXParserFactory.newInstance().newSAXParser().xmlReader.javaClass.name
            Log.i(
                TAG,
                "$testName — SDK_INT=${Build.VERSION.SDK_INT} RELEASE=${Build.VERSION.RELEASE} " +
                    "FINGERPRINT=${Build.FINGERPRINT} domFactoryImpl=$domImpl saxReaderImpl=$saxImpl",
            )
        }

        /** Shared shape asserted for both the internal- and external-entity DOM
         *  documents: exactly one unexpanded [Node.ENTITY_REFERENCE_NODE] child. */
        fun assertUnexpandedEntityReference(doc: Document) {
            val root = doc.documentElement
            val valueEl = (0 until root.childNodes.length)
                .map { root.childNodes.item(it) }
                .first { it.nodeName == "value" }
            assertEquals(
                "the value element must have exactly one child (the unexpanded entity reference)",
                1,
                valueEl.childNodes.length,
            )
            val entityRefNode = valueEl.childNodes.item(0)
            assertEquals(
                "the entity reference must be left as ENTITY_REFERENCE_NODE, never expanded to text",
                Node.ENTITY_REFERENCE_NODE,
                entityRefNode.nodeType,
            )
            assertEquals("e", entityRefNode.nodeName)
        }
    }

    /**
     * TA1 (what tested): Feeds [PLAIN_XML] and [INTERNAL_ENTITY_XML] to
     *   [DomXmlParser.parse]; asserts neither throws, the plain document's
     *   `value` element carries the literal text `hello`, and the
     *   internal-entity document's `value` element has exactly one child
     *   which is an unexpanded [Node.ENTITY_REFERENCE_NODE] named `e`. For
     *   the external-entity case (G1 CODA II, K1): opens a loopback
     *   [ServerSocket] on an ephemeral port, feeds [externalEntityXml] of
     *   that port to [DomXmlParser.parse] with a [CountingResolver]
     *   wrapping the production default, asserts the same unexpanded-
     *   reference shape, then asserts [ServerSocket.accept] times out
     *   ([SocketTimeoutException]) — a dereference of the `SYSTEM` URI
     *   would have connected and `accept()` would have returned. **Witnessed
     *   count: the DOM path's [CountingResolver] is never invoked for this
     *   document (0).** READ FROM THE LIBCORE SOURCE (`org.apache.harmony.
     *   xml.parsers.DocumentBuilderImpl`, not witnessed on device): that
     *   count is 0 because the resolver callback is an unimplemented stub on
     *   the DOM path, independent of `isExpandEntityReferences`.
     *   `isExpandEntityReferences = false` is the separately WITNESSED
     *   reason any entity reference — internal or external — stays an
     *   unexpanded node; it is NOT the reason the resolver is silent. The
     *   "never dereferenced" outcome rests on both facts together — the
     *   witnessed node shape and the source-read resolver silence — never
     *   fused into a single mechanism.
     *
     * TA2 (user-observable): A UPnP device description (or any other
     *   server response DomXmlParser handles) carrying a `<!DOCTYPE` is NOT
     *   refused on this device — the document still parses. A listener is
     *   protected from XXE not by the app rejecting the response outright:
     *   [XmlSecurityHardening.applyDomHardening]'s `isExpandEntityReferences
     *   = false` is now witnessed (not merely asserted) to leave every
     *   entity reference inert — an unexpanded node — rather than the
     *   document being bounced back to the caller as malformed; the entity
     *   resolver is separately witnessed never consulted for the external
     *   case, and per the libcore source that non-consultation is
     *   unconditional on this path. Together, not by either fact alone, is
     *   why a `SYSTEM` URI is never dereferenced here.
     *
     * TA3 (semantics): Retrues N-TRUST (Rite of the Cleared Dockets, G1
     *   post-seal Errant, Attack 5) — `disallow-doctype-decl` is inert on
     *   the witnessed image's `DocumentBuilderFactoryImpl`; `isExpandEntityReferences
     *   = false` is the sole load-bearing, witnessed defence on the DOM
     *   path (not the entity resolver, and not the doctype-refusal feature
     *   call).
     */
    @Test
    fun domParser_neverRefusesADoctype_butLeavesEveryEntityUnexpanded() {
        logWitnessBanner("domParser_neverRefusesADoctype_butLeavesEveryEntityUnexpanded")

        val plain = domParser.parse(InputSource(StringReader(PLAIN_XML)))
        val plainText = plain.getElementsByTagName("value").item(0)?.textContent
        assertEquals("hello", plainText)

        val internalDoc = domParser.parse(InputSource(StringReader(INTERNAL_ENTITY_XML)))
        assertUnexpandedEntityReference(internalDoc)

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = ACCEPT_TIMEOUT_MS
            val counting = CountingResolver(XmlSecurityHardening.blankedResolver())
            val externalDoc = domParser.parse(
                InputSource(StringReader(externalEntityXml(listener.localPort))),
                counting,
            )
            assertUnexpandedEntityReference(externalDoc)

            val timedOut = assertThrows(SocketTimeoutException::class.java) { listener.accept() }
            Log.i(
                TAG,
                "domParser external-entity witness: resolverInvocations=${counting.invocationCount}, " +
                    "accept() timed out (${timedOut.message})",
            )
            assertEquals(
                "the DOM path's resolver must never be consulted for an external entity — " +
                    "libcore's DocumentBuilderImpl never wires the resolver on this path (a TODO stub), " +
                    "independent of isExpandEntityReferences",
                0,
                counting.invocationCount,
            )
        }
    }

    /**
     * TA1 (what tested): Feeds [PLAIN_XML] and [INTERNAL_ENTITY_XML] to
     *   [StreamingXmlParser.parse]; asserts neither throws, the plain
     *   document's captured character data is `hello`, and the
     *   internal-entity document's captured character data is `EXPANDED`
     *   (the entity IS expanded on this path). For the external-entity case
     *   (G1 CODA II, K1): opens a loopback [ServerSocket] on an ephemeral
     *   port, feeds [externalEntityXml] of that port to
     *   [StreamingXmlParser.parse] with a [CountingResolver] wrapping the
     *   production default, asserts the captured character data is empty,
     *   then asserts [ServerSocket.accept] times out — a dereference of the
     *   `SYSTEM` URI would have connected. **Witnessed count: the streaming
     *   path's [CountingResolver] IS invoked exactly once for this
     *   document (1)** — unlike the DOM path, `ExpatReader` does consult the
     *   resolver for the external entity, and the resolver's blanked
     *   [InputSource] is what keeps the fetch from ever reaching a socket.
     *   The "never dereferenced" claim is therefore attributed to the
     *   blanked entity resolver on the streaming path, not to
     *   `external-general-entities = false` (which this same table already
     *   shows does not block the internal case's expansion, and whose
     *   effect on the external case cannot be distinguished from the
     *   resolver's own blanking without this count).
     *
     * TA2 (user-observable): A DIDL-Lite Browse response carrying a
     *   `<!DOCTYPE` is NOT refused by the streaming parser either — parsing
     *   still completes. An internal entity inside such a response IS
     *   substituted into the delivered character data (unlike the DOM
     *   path); an external entity reference is now witnessed, not merely
     *   asserted, to never reach a socket — the blanked
     *   [org.xml.sax.EntityResolver] ([XmlSecurityHardening.blankedResolver])
     *   is consulted and returns empty content before any `SYSTEM` URI is
     *   dereferenced.
     *
     * TA3 (semantics): Retrues N-TRUST parity claim to what is actually
     *   true: BOTH parsers admit a DOCTYPE-bearing document; they diverge on
     *   INTERNAL entity expansion (SAX expands, DOM does not) AND on which
     *   mechanism blocks the EXTERNAL entity (DOM: `isExpandEntityReferences
     *   = false`, resolver never consulted; SAX: the blanked resolver,
     *   witnessed consulted once) — parity is in the OUTCOME (no `SYSTEM`
     *   URI is ever dereferenced by either path), not in a shared mechanism.
     */
    @Test
    fun streamingParser_neverRefusesADoctype_expandsInternalEntitiesButBlanksExternalOnes() {
        logWitnessBanner("streamingParser_neverRefusesADoctype_expandsInternalEntitiesButBlanksExternalOnes")

        val plainHandler = CapturingHandler()
        saxParser.parse(InputSource(StringReader(PLAIN_XML)), plainHandler)
        assertEquals("hello", plainHandler.capturedText)

        val internalHandler = CapturingHandler()
        saxParser.parse(InputSource(StringReader(INTERNAL_ENTITY_XML)), internalHandler)
        assertEquals("EXPANDED", internalHandler.capturedText)

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = ACCEPT_TIMEOUT_MS
            val counting = CountingResolver(XmlSecurityHardening.blankedResolver())
            val externalHandler = CapturingHandler()
            saxParser.parse(
                InputSource(StringReader(externalEntityXml(listener.localPort))),
                externalHandler,
                counting,
            )
            assertEquals("", externalHandler.capturedText)

            val timedOut = assertThrows(SocketTimeoutException::class.java) { listener.accept() }
            Log.i(
                TAG,
                "streamingParser external-entity witness: resolverInvocations=${counting.invocationCount}, " +
                    "accept() timed out (${timedOut.message})",
            )
            assertEquals(
                "the streaming path must consult the resolver exactly once for the one external entity " +
                    "reference in the document — the blanked InputSource it returns is the live defence",
                1,
                counting.invocationCount,
            )
        }
    }

    /**
     * TA1 (what tested): Calls the raw `disallow-doctype-decl` feature
     *   setter directly on a fresh [DocumentBuilderFactory] and a fresh
     *   SAX `XMLReader` (bypassing [XmlSecurityHardening]'s own
     *   `runCatching` wrap so the throw is observable); asserts the DOM
     *   factory throws [ParserConfigurationException] and the SAX reader
     *   throws [SAXNotRecognizedException] — logging each factory's
     *   concrete implementation class name for the record.
     *
     * TA2 (user-observable): Nothing a listener sees directly — this test
     *   documents WHY the two tests above see no DOCTYPE refusal: the
     *   feature call the production code makes to request that refusal is
     *   rejected by the platform itself on this device, and production
     *   code swallows that rejection inside `runCatching` (correctly — a
     *   hard crash on an unsupported feature would be worse than a silently
     *   inert defence layer, per [XmlSecurityHardening]'s own class KDoc).
     *
     * TA3 (semantics): Direct on-device confirmation of the Errant's
     *   Attack 5 source-read (libcore's `DocumentBuilderFactoryImpl.setFeature`
     *   / `ExpatReader.setFeature`) — not a repetition of the source read,
     *   the live behaviour it predicted.
     */
    @Test
    fun rawDisallowDoctypeDeclFeatureCall_throwsOnBothFactories_onThisDevice() {
        logWitnessBanner("rawDisallowDoctypeDeclFeatureCall_throwsOnBothFactories_onThisDevice")

        val domFactory = DocumentBuilderFactory.newInstance()
        Log.i(TAG, "DocumentBuilderFactory impl = ${domFactory.javaClass.name}")
        val domThrown = runCatching {
            domFactory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.exceptionOrNull()
        assertTrue(
            "DOM factory.setFeature(disallow-doctype-decl) must throw ParserConfigurationException on this device",
            domThrown is ParserConfigurationException,
        )

        val saxFactory = SAXParserFactory.newInstance()
        val reader = saxFactory.newSAXParser().xmlReader
        Log.i(TAG, "SAX XMLReader impl = ${reader.javaClass.name}")
        val saxThrown = runCatching {
            reader.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.exceptionOrNull()
        assertTrue(
            "SAX reader.setFeature(disallow-doctype-decl) must throw SAXNotRecognizedException on this device",
            saxThrown is SAXNotRecognizedException,
        )
    }
}
