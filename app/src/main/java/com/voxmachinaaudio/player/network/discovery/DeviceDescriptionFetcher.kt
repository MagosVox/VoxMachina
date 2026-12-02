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

package com.voxmachinaaudio.player.network.discovery

import android.util.Log
import com.voxmachinaaudio.player.network.BoundedBody
import com.voxmachinaaudio.player.network.VoxNetworkModule
import com.voxmachinaaudio.player.network.util.EgressPolicy
import com.voxmachinaaudio.player.network.xml.DomXmlParser
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.w3c.dom.Element
import org.w3c.dom.NodeList
import org.xml.sax.InputSource
import java.io.StringReader
import java.net.URL
/**
 * Fetches and parses a UPnP device description XML document over HTTP.
 *
 * **Failure contract:**
 * - Returns `null` on ANY failure: network timeout, non-2xx HTTP status,
 *   malformed or non-UTF-8 XML, absent `<UDN>`, absent `<friendlyName>`,
 *   absent ContentDirectory service (any version ≥ 1), relative or non-HTTP(S) control URL.
 * - No retry. Failed fetch → device is discarded by the caller.
 * - Every discard is logged with a named [Log.w] entry identifying the USN
 *   and the specific failure reason (`charter.§I.1` — no silent failure).
 *
 * **HTTP 401 handling:**
 * A 401 response during description fetch is not silently discarded. When
 * [authObserver] is non-null, it is invoked with an [UnauthorizedServer]
 * carrying the LOCATION and the realm extracted from `WWW-Authenticate`.
 * The fetch still returns `null` (device is not added to `discoveredDevices`),
 * but the caller (typically [NetworkDiscoveryManager]) can surface the
 * auth-required server on a separate flow for future UI handling.
 *
 * **Timeout:** 5 seconds total (connect+read) per request via
 * [VoxNetworkModule.descriptionClient] — a pre-configured derived client with
 * read timeout overridden from the module default of 10 s to 5 s. This value
 * is fixed and not configurable.
 *
 * **HTTP client:** OkHttp 5.x via [VoxNetworkModule.descriptionClient].
 * The client shares the module's `ConnectionPool` and
 * `Dispatcher`, enabling TLS session reuse and connection pooling across all
 * consumers.
 *
 * **XML parsing:** Uses [DomXmlParser] (JDK standard DOM via [javax.xml.parsers
 * .DocumentBuilderFactory], no Android framework dependency in the parsing path)
 * for portability across unit test and device execution environments.
 *
 * @param httpClient OkHttp client to use for the description GET. Defaults to a
 *   [VoxNetworkModule.httpClient]-derived instance with read timeout overridden
 *   to 5 seconds (preserving the 5-second contract).
 * @param domParser DOM XML parser for device description documents.
 * @param ioDispatcher Dispatcher for blocking HTTP + XML work. Injectable for
 *   testing; defaults to [Dispatchers.IO].
 * @param authObserver Optional callback invoked when HTTP 401 is received during
 *   description fetch. Populated by [NetworkDiscoveryManager.create] to forward
 *   auth-required events into the manager's `authRequiredServers` flow. Null in
 *   test paths that do not exercise auth behaviour.
 */
internal open class DeviceDescriptionFetcher(
    private val httpClient: OkHttpClient = VoxNetworkModule.descriptionClient,
    private val domParser: DomXmlParser = DomXmlParser(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val authObserver: ((UnauthorizedServer) -> Unit)? = null,
) {

    /**
     * Fetches the device description at [location] and parses it into a
     * [DiscoveredDevice]. Returns `null` and logs a warning on any failure.
     * The blocking OkHttp call and XML parse are dispatched to [ioDispatcher].
     *
     * @param usn Raw SSDP USN — used only for log tagging.
     * @param location Absolute HTTP(S) URL of the device description. Validated
     *   before the GET is issued; if not absolute HTTP(S), returns null immediately.
     */
    open suspend fun fetch(usn: String, location: String): DiscoveredDevice? = withContext(ioDispatcher) {
        // Validate LOCATION before attempting the HTTP GET.
        if (!isAbsoluteHttpUrl(location)) {
            Log.w(TAG, "DeviceDescriptionFetcher: discarding device $usn — LOCATION not an absolute HTTP(S) URL: $location")
            return@withContext null
        }

        // WL-10: SSRF guard on LOCATION URL (defense-in-depth).
        // The primary SSRF surface is SsrfGuardInterceptor on VoxNetworkModule.httpClient,
        // which fires per hop after RetryAndFollowUpInterceptor resolves redirects.
        // This inline check is defense-in-depth: it refuses the LOCATION URL before the
        // OkHttp Call is constructed, blocking cloud-metadata endpoints (169.254.169.254)
        // and arbitrary internet hosts without ever opening a socket.
        if (!EgressPolicy.isAdmitted(location)) {
            Log.w(
                TAG,
                "DeviceDescriptionFetcher: discarding device [USN=$usn] — LOCATION/controlURL resolves outside LAN address space: $location",
            )
            return@withContext null
        }

        val xml = fetchXml(usn, location) ?: return@withContext null
        parseDescription(usn, location, xml)
    }

    private fun fetchXml(usn: String, location: String): String? {
        val request = Request.Builder().url(location).get().build()
        return try {
            httpClient.newCall(request).execute().use { response ->
                if (response.code == 401) {
                    // Surface typed auth-required event rather than silently discarding.
                    val realm = response.header("WWW-Authenticate")?.let { parseRealm(it) }
                    authObserver?.invoke(UnauthorizedServer(location = location, realm = realm))
                    Log.w(TAG, "DeviceDescriptionFetcher: discarding device $usn — HTTP 401 on LOCATION: $location realm=$realm")
                    return null
                }
                if (!response.isSuccessful) {
                    Log.w(TAG, "DeviceDescriptionFetcher: discarding device $usn — HTTP ${response.code} on LOCATION: $location")
                    return null
                }
                // Bounded read — an oversized description document is refused,
                // which the enclosing catch maps to the existing discard-with-log
                // failure path (fetch returns null).
                val body = response.body?.let {
                    BoundedBody.readString(it, BoundedBody.XML_BODY_CEILING_BYTES)
                }
                if (body.isNullOrBlank()) {
                    Log.w(TAG, "DeviceDescriptionFetcher: discarding device $usn — empty response body from: $location")
                    null
                } else {
                    body
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "DeviceDescriptionFetcher: discarding device $usn — fetch failed ($location): ${e.message}")
            null
        }
    }

    /**
     * Parses the UPnP device description XML using [DomXmlParser].
     *
     * Extracts from the root `<device>` element:
     * - `<UDN>` → canonical UUID (strips `uuid:` prefix)
     * - `<friendlyName>`
     * - `<manufacturer>` (nullable — legal for servers to omit)
     * - ContentDirectory (any version ≥ 1) `<controlURL>` from `<serviceList>`
     */
    private fun parseDescription(usn: String, location: String, xml: String): DiscoveredDevice? {
        return try {
            parseDescriptionXml(usn, location, xml)
        } catch (e: Exception) {
            Log.w(TAG, "DeviceDescriptionFetcher: discarding device $usn — XML parse error: ${e.message}")
            null
        }
    }

    @Suppress("NestedBlockDepth")
    private fun parseDescriptionXml(usn: String, location: String, xml: String): DiscoveredDevice? {
        val doc = domParser.parse(InputSource(StringReader(xml)))

        val deviceNodes: NodeList = doc.getElementsByTagNameNS("*", "device")
            .takeIf { it.length > 0 }
            ?: doc.getElementsByTagName("device")

        if (deviceNodes.length == 0) {
            Log.w(TAG, "DeviceDescriptionFetcher: discarding device $usn — no <device> element in description")
            return null
        }
        val deviceElement = deviceNodes.item(0) as? Element ?: run {
            Log.w(TAG, "DeviceDescriptionFetcher: discarding device $usn — <device> element is not an Element node")
            return null
        }

        val udn = deviceElement.firstTextOf("UDN")
            // Strip both prefix variants — longer prefix first to avoid
            // leaving "uuid:" as a residual when the value is "urn:uuid:X".
            ?.removePrefix("urn:uuid:")
            ?.removePrefix("uuid:")
            ?.takeIf { it.isNotEmpty() }
        if (udn.isNullOrBlank()) {
            Log.w(TAG, "DeviceDescriptionFetcher: discarding device $usn — missing or blank UDN in description")
            return null
        }

        // Display-text cap — a pathological multi-megabyte friendlyName from a
        // broken server must never reach a Compose text node.
        val friendlyName = deviceElement.firstTextOf("friendlyName")
            ?.take(MAX_FRIENDLY_NAME_CHARS)
            ?.takeIf { it.isNotEmpty() }
        if (friendlyName.isNullOrBlank()) {
            Log.w(TAG, "DeviceDescriptionFetcher: discarding device $usn — missing or blank friendlyName in description")
            return null
        }

        val manufacturer = deviceElement.firstTextOf("manufacturer")?.takeIf { it.isNotEmpty() }

        // Extract <URLBase> from the root element, not the <device> element.
        // UDA 1.0 placed URLBase as a direct child of the root <root> element;
        // UDA 1.1 deprecated it but many legacy NAS servers still emit it.
        // Absent = modern server; callers fall back to LOCATION as resolution base.
        val urlBase = doc.documentElement.firstTextOf("URLBase")?.takeIf { it.isNotEmpty() }

        val contentDirectoryControlUrl = findContentDirectoryControlUrl(usn, deviceElement)
        if (contentDirectoryControlUrl == null) {
            Log.w(TAG, "DeviceDescriptionFetcher: discarding device $usn — no ContentDirectory service (any version) in description")
            return null
        }

        // Resolve and validate the controlURL.
        // Resolve relative URLs against <URLBase> when present, else against
        // LOCATION (modern servers keep the plain LOCATION base).
        val resolvedControlUrl = resolveUrl(location, contentDirectoryControlUrl, urlBase)
        if (!isAbsoluteHttpUrl(resolvedControlUrl)) {
            Log.w(TAG, "DeviceDescriptionFetcher: discarding device $usn — controlURL not an absolute HTTP(S) URL: $resolvedControlUrl")
            return null
        }

        // SSRF guard on resolved controlUrl — shared helper (WL-10).
        if (!EgressPolicy.isAdmitted(resolvedControlUrl)) {
            Log.w(
                TAG,
                "DeviceDescriptionFetcher: discarding device [USN=$usn] — LOCATION/controlURL resolves outside LAN address space: $resolvedControlUrl",
            )
            return null
        }

        return DiscoveredDevice(
            uuid = udn,
            location = location,
            friendlyName = friendlyName,
            manufacturer = manufacturer,
            controlUrl = resolvedControlUrl,
        )
    }

    /**
     * Locates the first `<service>` whose `<serviceType>` is a ContentDirectory
     * service of ANY version ≥ 1 (see [contentDirectoryVersion]) inside
     * `<serviceList>` and returns its `<controlURL>` text, or null.
     *
     * **Version tolerance:** a
     * device description names the HIGHEST version the server implements
     * (`ContentDirectory:2`, `:3`, `:4`), and UDA 1.1 obliges a device to
     * accept actions addressed to any lower version it implements (§2.5.5: every
     * later service version is a superset of the earlier; §3.2.1: the SOAPACTION
     * version may be any version in which the action was defined) — so the
     * Engine's `:1` Browse (see `ContentDirectoryClient.SOAP_ACTION`) is lawful
     * against every such server. Matching only `:1` would
     * discard newer servers as "no ContentDirectory service", leaving them
     * undiscoverable for the process lifetime.
     */
    private fun findContentDirectoryControlUrl(usn: String, deviceElement: Element): String? {
        val serviceListNodes = deviceElement.getElementsByTagNameNS("*", "serviceList")
            .takeIf { it.length > 0 }
            ?: deviceElement.getElementsByTagName("serviceList")
        if (serviceListNodes.length == 0) return null

        val serviceList = serviceListNodes.item(0) as? Element ?: return null
        val serviceNodes = serviceList.getElementsByTagNameNS("*", "service")
            .takeIf { it.length > 0 }
            ?: serviceList.getElementsByTagName("service")

        for (i in 0 until serviceNodes.length) {
            val service = serviceNodes.item(i) as? Element ?: continue
            val serviceType = service.firstTextOf("serviceType") ?: continue
            val version = contentDirectoryVersion(serviceType) ?: continue
            if (version != 1) {
                Log.i(TAG, "DeviceDescriptionFetcher: device $usn advertises ContentDirectory:$version — admitted; Browse addressed as :1 per UDA lower-version rule")
            }
            return service.firstTextOf("controlURL")
        }
        return null
    }

    /**
     * Returns true if [value] is an absolute URL with scheme http or https.
     *
     * Visibility is `private`: all call sites are within this class. Tests cover
     * this path indirectly via [fetch] — no direct call-site needed in tests.
     */
    private fun isAbsoluteHttpUrl(value: String): Boolean {
        return try {
            val url = URL(value)
            url.protocol == "http" || url.protocol == "https"
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Resolves [controlUrl] relative to a base URL per UDA 1.0/1.1.
     *
     * Resolution order:
     * 1. If [controlUrl] is already absolute → return as-is (absolute beats any base).
     * 2. Else if [urlBase] is non-null → resolve against [urlBase] (UDA 1.0 URLBase).
     * 3. Else → resolve against [locationBase] (fallback; UDA 1.1 behavior).
     *
     * @param locationBase Absolute URL of the device description (LOCATION header value).
     * @param controlUrl Potentially relative `<controlURL>` value from the description.
     * @param urlBase Optional `<URLBase>` value from the description root element, or null
     *   if the server omitted it (modern UDA 1.1 servers).
     */
    private fun resolveUrl(locationBase: String, controlUrl: String, urlBase: String? = null): String {
        if (isAbsoluteHttpUrl(controlUrl)) return controlUrl
        val base = urlBase?.takeIf { isAbsoluteHttpUrl(it) } ?: locationBase
        return try {
            URL(URL(base), controlUrl).toString()
        } catch (_: Exception) {
            controlUrl // will fail absolute-URL check and be discarded
        }
    }

    internal companion object {
        private const val TAG = "DeviceDescriptionFetcher"

        /**
         * `urn:schemas-upnp-org:service:ContentDirectory:<n>` with an integer
         * `n ≥ 1`, anchored at both ends — `ContentDirectory2:1`, `:0`, `:x` and
         * any other service do not match.
         */
        private val CONTENT_DIRECTORY_SERVICE_TYPE_REGEX =
            Regex("""^urn:schemas-upnp-org:service:ContentDirectory:(\d+)$""")

        /**
         * The ContentDirectory version named by [serviceType], or `null` when the
         * text is not a ContentDirectory service type of version ≥ 1.
         * Internal for the recogniser tests.
         */
        internal fun contentDirectoryVersion(serviceType: String): Int? {
            val match = CONTENT_DIRECTORY_SERVICE_TYPE_REGEX.matchEntire(serviceType.trim()) ?: return null
            val version = match.groupValues[1].toIntOrNull() ?: return null
            return version.takeIf { it >= 1 }
        }

        /** Cap for the parsed friendlyName display text. */
        private const val MAX_FRIENDLY_NAME_CHARS = 512

        /**
         * Realm extraction regex handling both RFC 7235 quoted-string and bare token forms.
         *
         * Some servers emit `realm=NAS` (unquoted token) rather than the
         * RFC-mandated `realm="NAS"` (quoted string). The alternation accepts both:
         * - Group 1 = quoted form: `realm="value"`
         * - Group 2 = unquoted token form: `realm=value` (terminated by space/comma)
         */
        private val REALM_REGEX = Regex(
            """realm=(?:"([^"]*)"|([^\s,]+))""",
            RegexOption.IGNORE_CASE,
        )

        private fun parseRealm(wwwAuthenticate: String): String? {
            val match = REALM_REGEX.find(wwwAuthenticate) ?: return null
            return (match.groupValues.getOrNull(1)?.ifEmpty { null }
                ?: match.groupValues.getOrNull(2)?.ifEmpty { null })
        }
    }
}

/**
 * Returns the trimmed text content of the first child element with the given
 * local name (namespace-agnostic), or null if absent.
 */
private fun Element.firstTextOf(localName: String): String? {
    val nodes = getElementsByTagNameNS("*", localName)
        .takeIf { it.length > 0 }
        ?: getElementsByTagName(localName)
    if (nodes.length == 0) return null
    return nodes.item(0)?.textContent?.trim()
}
