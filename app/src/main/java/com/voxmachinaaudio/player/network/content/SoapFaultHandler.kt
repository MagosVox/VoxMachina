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

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler

/**
 * Minimal SAX handler that extracts `<faultstring>`, `<faultcode>`, and UPnP error
 * detail from a SOAP fault envelope (HTTP 500 response body).
 *
 * **UPnP error extraction (UDA §3.2.5):**
 * When the SOAP fault contains a `<detail>/<UPnPError>` element in namespace
 * `urn:schemas-upnp-org:control-1-0`, this handler captures:
 * - [upnpErrorCode] — numeric `<errorCode>` value (e.g. 701, 720).
 * - [upnpErrorDescription] — string `<errorDescription>` value.
 *
 * These fields are null when the fault body lacks the `<UPnPError>` element.
 *
 * After [org.xml.sax.XMLReader.parse] returns, read [faultString], [faultCode],
 * [upnpErrorCode], and [upnpErrorDescription] to obtain the extracted values.
 */
internal class SoapFaultHandler : DefaultHandler() {

    /** The text content of `<faultstring>`, or null if not found. */
    var faultString: String? = null

    /** The text content of `<faultcode>`, or null if not found. */
    var faultCode: String? = null

    /**
     * The numeric value of `<errorCode>` inside `<detail>/<UPnPError>`, or null
     * if the `<UPnPError>` element was absent or `<errorCode>` was non-numeric.
     */
    var upnpErrorCode: Int? = null

    /**
     * The text of `<errorDescription>` inside `<detail>/<UPnPError>`, or null
     * if the `<UPnPError>` element was absent or `<errorDescription>` was missing.
     */
    var upnpErrorDescription: String? = null

    /** True when the parser is currently inside a `<UPnPError>` element. */
    private var inUpnpError = false

    private var captureTarget: String? = null
    private val buffer = StringBuilder()

    override fun startElement(uri: String, localName: String, qName: String, attrs: Attributes) {
        val name = localName.ifEmpty { qName }
        when {
            name == "faultstring" || name == "faultcode" -> {
                captureTarget = name
                buffer.clear()
            }
            name == "UPnPError" && uri == UPNP_CONTROL_NS -> {
                inUpnpError = true
            }
            inUpnpError && (name == "errorCode" || name == "errorDescription") -> {
                captureTarget = name
                buffer.clear()
            }
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (captureTarget != null) buffer.append(ch, start, length)
    }

    override fun endElement(uri: String, localName: String, qName: String) {
        val name = localName.ifEmpty { qName }
        when {
            name == captureTarget && (name == "faultstring" || name == "faultcode") -> {
                val text = buffer.toString().trim()
                when (name) {
                    "faultstring" -> faultString = text
                    "faultcode" -> faultCode = text
                }
                captureTarget = null
            }
            inUpnpError && name == captureTarget &&
                (name == "errorCode" || name == "errorDescription") -> {
                val text = buffer.toString().trim()
                when (name) {
                    "errorCode" -> upnpErrorCode = text.toIntOrNull()
                    "errorDescription" -> upnpErrorDescription = text.ifEmpty { null }
                }
                captureTarget = null
            }
            name == "UPnPError" -> {
                inUpnpError = false
            }
        }
    }

    private companion object {
        /** UPnP control namespace per UDA §3.2.5. */
        private const val UPNP_CONTROL_NS = "urn:schemas-upnp-org:control-1-0"
    }
}
