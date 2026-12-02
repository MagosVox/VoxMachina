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
 * Direct unit tests for [SoapFaultHandler].
 *
 * Feeds SOAP fault XML strings directly to the handler via [StreamingXmlParser].
 * Exercises handler logic independently of [ContentDirectoryClient] HTTP integration
 * (Scrutator P1 — direct testability, Campaign II reuse path for control-plane SOAP).
 */
class SoapFaultHandlerTest {

    private val saxParser = StreamingXmlParser()

    private fun parseFault(xml: String): SoapFaultHandler {
        val handler = SoapFaultHandler()
        saxParser.parse(InputSource(StringReader(xml)), handler)
        return handler
    }

    // ---------------------------------------------------------------------------
    // Standard SOAP fault extraction
    // ---------------------------------------------------------------------------

    @Test
    fun `extracts faultstring and faultcode from standard SOAP fault`() {
        val xml = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <s:Fault>
      <faultcode>s:Client</faultcode>
      <faultstring>UPnPError 701</faultstring>
    </s:Fault>
  </s:Body>
</s:Envelope>"""
        val handler = parseFault(xml)
        assertEquals("s:Client", handler.faultCode)
        assertEquals("UPnPError 701", handler.faultString)
    }

    // ---------------------------------------------------------------------------
    // UPnP-typical fault with detail element
    // ---------------------------------------------------------------------------

    @Test
    fun `extracts faultstring from UPnP fault with detail element`() {
        val xml = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <s:Fault>
      <faultcode>s:Client</faultcode>
      <faultstring>UPnPError</faultstring>
      <detail>
        <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
          <errorCode>401</errorCode>
          <errorDescription>Invalid Action</errorDescription>
        </UPnPError>
      </detail>
    </s:Fault>
  </s:Body>
</s:Envelope>"""
        val handler = parseFault(xml)
        assertEquals("UPnPError", handler.faultString)
        assertEquals("s:Client", handler.faultCode)
    }

    // ---------------------------------------------------------------------------
    // Fault with whitespace in elements
    // ---------------------------------------------------------------------------

    @Test
    fun `trims whitespace from faultstring and faultcode`() {
        val xml = """<?xml version="1.0"?>
<Envelope>
  <Body>
    <Fault>
      <faultcode>  env:Receiver  </faultcode>
      <faultstring>  Internal Error  </faultstring>
    </Fault>
  </Body>
</Envelope>"""
        val handler = parseFault(xml)
        assertEquals("env:Receiver", handler.faultCode)
        assertEquals("Internal Error", handler.faultString)
    }

    // ---------------------------------------------------------------------------
    // Missing fault elements
    // ---------------------------------------------------------------------------

    @Test
    fun `returns null faultCode when faultcode element absent`() {
        val xml = """<?xml version="1.0"?>
<Envelope><Body><Fault>
  <faultstring>Something went wrong</faultstring>
</Fault></Body></Envelope>"""
        val handler = parseFault(xml)
        assertNull(handler.faultCode)
        assertEquals("Something went wrong", handler.faultString)
    }

    @Test
    fun `returns null faultString when faultstring element absent`() {
        val xml = """<?xml version="1.0"?>
<Envelope><Body><Fault>
  <faultcode>s:Server</faultcode>
</Fault></Body></Envelope>"""
        val handler = parseFault(xml)
        assertNull(handler.faultString)
        assertEquals("s:Server", handler.faultCode)
    }

    @Test
    fun `returns null for both when no fault elements present`() {
        val xml = """<?xml version="1.0"?><root><child>text</child></root>"""
        val handler = parseFault(xml)
        assertNull(handler.faultCode)
        assertNull(handler.faultString)
    }
}
