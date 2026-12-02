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
import com.voxmachinaaudio.player.network.BoundedBody
import com.voxmachinaaudio.player.network.VoxNetworkModule
import com.voxmachinaaudio.player.network.xml.StreamingXmlParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import java.io.IOException
import java.io.StringReader

/**
 * Sends UPnP ContentDirectory `Browse` SOAP actions and parses DIDL-Lite responses.
 *
 * **Browse contract:**
 * [browse] returns a sealed [BrowseOutcome] for every call. Silent failure is
 * structurally impossible; callers exhaustively handle the hierarchy
 * (`charter.§I.1`).
 *
 * **Two-phase DIDL-Lite parse:**
 * Real UPnP servers XML-escape the DIDL-Lite content inside the `<Result>`
 * element of the SOAP envelope. A single-pass SAX walk would see `<Result>`
 * as a `characters()` blob — never firing DIDL-Lite element events.
 * [browse] uses a two-phase approach:
 * - Phase 1 ([SoapEnvelopeParser]): SAX-parses the envelope to extract the
 *   decoded `<Result>` string, `<TotalMatches>`, and `<NumberReturned>`.
 * - Phase 2 ([parseDidlLitePhase2]): re-parses the decoded DIDL-Lite string
 *   with [DidlLiteHandler] to build items and containers.
 *
 * **Pagination:**
 * [browse] performs a single Browse call at the given [startingIndex]. Callers
 * are responsible for issuing sequential pages. `NetworkLibrarySource`
 * provides the pagination loop capped at [MAX_BROWSE_ITERATIONS] per container.
 *
 * **Resource selection:**
 * [selectResource] implements §XI.C.2: Stage 1 transcoding filter (DLNA.ORG_CI),
 * then Stage 2 MIME-tier preference within the surviving set.
 *
 * **DTCP-IP filter:**
 * `<res>` elements with DLNA.ORG_FLAGS bit 16 (`LINK_PROTECTED_CONTENT`) set are
 * discarded at parse time and never appear in [DIDLItem.resources].
 * See [parseDtcpIpFlag] for the bit provenance.
 *
 * @param httpClient OkHttp client for SOAP POST requests. Defaults to the app-
 *   scoped [VoxNetworkModule.httpClient] singleton.
 * @param streamingParser SAX parser for SOAP envelopes and DIDL-Lite response
 *   bodies. Defaults to a shared [StreamingXmlParser] instance.
 */
internal class ContentDirectoryClient(
    private val httpClient: OkHttpClient = VoxNetworkModule.httpClient,
    private val streamingParser: StreamingXmlParser = StreamingXmlParser(),
) : ContentDirectoryBrowser {

    private val soapEnvelopeParser = SoapEnvelopeParser(streamingParser)

    /**
     * Sends a ContentDirectory `Browse` SOAP action and returns the parsed result.
     *
     * **BrowseDirectChildren only:** Only `BrowseDirectChildren` is implemented.
     * `BrowseMetadata` (single-object metadata fetch, required for some `<refID>`
     * resolution flows in Plex playlists) is not implemented.
     *
     * **minidlna 709 retry:** ReadyMedia/minidlna before
     * 1.2.0 (Synology DSM 5.x, NETGEAR ReadyNAS firmware of that era) rejects a Browse
     * whose `<SortCriteria>` is empty with UPnP error 709 ("Unsupported or invalid sort
     * criteria") instead of applying no sort. When the first attempt — always issued
     * with empty SortCriteria — returns a [BrowseOutcome.Fault] carrying
     * `upnpErrorCode == 709`, exactly ONE retry is issued with
     * `<SortCriteria>+dc:title</SortCriteria>` (ascending title — a criterion that
     * cohort universally supports). All other Browse arguments are byte-identical on
     * the retry. A second fault propagates as-is; there is never a retry loop. Servers
     * that accept empty SortCriteria pay zero extra round-trips.
     *
     * @param controlUrl Absolute HTTP(S) URL of the ContentDirectory control endpoint.
     * @param containerId Object ID of the container to browse (e.g. `"0"` for root).
     * @param startingIndex Zero-based index of the first result to return.
     * @param requestedCount Maximum number of results to return (server may return fewer).
     * @return [BrowseOutcome] — never throws; all failure paths produce typed outcomes.
     */
    override suspend fun browse(
        controlUrl: String,
        containerId: String,
        startingIndex: Int,
        requestedCount: Int,
    ): BrowseOutcome = withContext(Dispatchers.IO) {
        val first = executeBrowse(controlUrl, containerId, startingIndex, requestedCount, sortCriteria = "")
        if (first is BrowseOutcome.Fault && first.upnpErrorCode == UPNP_ERROR_INVALID_SORT_CRITERIA) {
            // Single retry with the +dc:title fallback. The second
            // outcome — success or fault — is returned unconditionally; never a loop.
            Log.i(
                TAG,
                "browse: UPnP 709 on empty SortCriteria (minidlna pre-1.2.0 cohort) — " +
                    "retrying once with '$SORT_CRITERIA_FALLBACK'",
            )
            return@withContext executeBrowse(
                controlUrl, containerId, startingIndex, requestedCount,
                sortCriteria = SORT_CRITERIA_FALLBACK,
            )
        }
        first
    }

    /**
     * Executes a single Browse round-trip with the given [sortCriteria]. Extracted from
     * [browse] for the H2 single-retry path — both attempts share this body, so the
     * retry differs from the first attempt in the `<SortCriteria>` element ONLY.
     */
    private fun executeBrowse(
        controlUrl: String,
        containerId: String,
        startingIndex: Int,
        requestedCount: Int,
        sortCriteria: String,
    ): BrowseOutcome {
        val soapBody = buildSoapEnvelope(containerId, startingIndex, requestedCount, sortCriteria)
        val requestBody = soapBody.toRequestBody(SOAP_MEDIA_TYPE)

        val request = Request.Builder()
            .url(controlUrl)
            .post(requestBody)
            .header("SOAPAction", SOAP_ACTION)
            .header("Content-Type", CONTENT_TYPE_SOAP)
            .build()

        val response = try {
            httpClient.newCall(request).execute()
        } catch (e: IOException) {
            return BrowseOutcome.NetworkError(
                message = e.message ?: "Network error",
                httpCode = null,
            )
        } catch (e: Exception) {
            return BrowseOutcome.NetworkError(
                message = e.message ?: "Unexpected error",
                httpCode = null,
            )
        }

        return response.use { resp ->
            when {
                resp.code == 401 -> {
                    val wwwAuth = resp.header("WWW-Authenticate")
                    val realm = wwwAuth?.let { extractRealm(it) }
                    BrowseOutcome.AuthRequired(realm)
                }

                resp.code == 500 -> {
                    // Bounded read — a fault body is server-controlled input too.
                    val bodyStr = try {
                        resp.body?.let {
                            BoundedBody.readString(it, BoundedBody.XML_BODY_CEILING_BYTES)
                        } ?: ""
                    } catch (e: BoundedBody.BodySizeCeilingException) {
                        return@use BrowseOutcome.NetworkError(
                            message = "SOAP fault body ${e.message}",
                            httpCode = resp.code,
                        )
                    } catch (_: Exception) {
                        ""
                    }
                    parseSoapFault(bodyStr)
                }

                !resp.isSuccessful -> {
                    BrowseOutcome.NetworkError(
                        message = "HTTP ${resp.code}",
                        httpCode = resp.code,
                    )
                }

                else -> {
                    val ct = resp.header("Content-Type") ?: ""
                    if (!isXmlContentType(ct)) {
                        return@use BrowseOutcome.NetworkError(
                            message = "Unexpected Content-Type: $ct (expected XML)",
                            httpCode = resp.code,
                        )
                    }
                    // Bounded read — the only lawful full-body read shape for
                    // server-controlled responses (BoundedBody KDoc).
                    val bodyStr = try {
                        resp.body?.let {
                            BoundedBody.readString(it, BoundedBody.XML_BODY_CEILING_BYTES)
                        } ?: ""
                    } catch (e: BoundedBody.BodySizeCeilingException) {
                        return@use BrowseOutcome.NetworkError(
                            message = "Browse ${e.message}",
                            httpCode = resp.code,
                        )
                    } catch (e: IOException) {
                        return@use BrowseOutcome.NetworkError(
                            message = "Failed to read response body: ${e.message}",
                            httpCode = resp.code,
                        )
                    }
                    parseDidlLiteResponse(bodyStr, containerId)
                }
            }
        }
    }

    /**
     * @param sortCriteria ContentDirectory sort criteria string. Empty (the default
     *   posture) on the first attempt; [SORT_CRITERIA_FALLBACK] on the H2 709 retry.
     */
    private fun buildSoapEnvelope(
        containerId: String,
        startingIndex: Int,
        requestedCount: Int,
        sortCriteria: String,
    ): String = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"
            s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
      <ObjectID>${escapeXml(containerId)}</ObjectID>
      <BrowseFlag>BrowseDirectChildren</BrowseFlag>
      <Filter>*</Filter>
      <StartingIndex>$startingIndex</StartingIndex>
      <RequestedCount>$requestedCount</RequestedCount>
      <SortCriteria>${escapeXml(sortCriteria)}</SortCriteria>
    </u:Browse>
  </s:Body>
</s:Envelope>"""

    private fun parseSoapFault(body: String): BrowseOutcome {
        if (body.isBlank()) {
            return BrowseOutcome.Fault(faultString = "Unknown SOAP fault", faultCode = null)
        }
        return try {
            val handler = SoapFaultHandler()
            streamingParser.parse(InputSource(StringReader(body)), handler)
            BrowseOutcome.Fault(
                faultString = handler.faultString ?: "Unknown SOAP fault",
                faultCode = handler.faultCode,
                upnpErrorCode = handler.upnpErrorCode,
                upnpErrorDescription = handler.upnpErrorDescription,
            )
        } catch (_: Exception) {
            BrowseOutcome.Fault(
                faultString = "SOAP fault (unparseable body)",
                faultCode = null,
            )
        }
    }

    /**
     * Phase 1 + Phase 2 orchestration for DIDL-Lite response parsing.
     *
     * Phase 1: [SoapEnvelopeParser] extracts the decoded DIDL-Lite XML string
     * from `<Result>` plus `<TotalMatches>` and `<NumberReturned>` from the SOAP
     * envelope. SAX automatically un-escapes XML entities in `characters()` so
     * [SoapBrowseResponse.resultXml] is valid DIDL-Lite XML.
     *
     * Phase 2: [parseDidlLitePhase2] feeds [SoapBrowseResponse.resultXml] to
     * [DidlLiteHandler] and combines the parsed items/containers with the
     * totalMatches and numberReturned from Phase 1.
     */
    private fun parseDidlLiteResponse(body: String, containerId: String): BrowseOutcome {
        val soapResponse = try {
            soapEnvelopeParser.parse(body)
        } catch (e: Exception) {
            return BrowseOutcome.NetworkError(
                message = "SOAP envelope parse failure: ${e.message}",
                httpCode = 200,
            )
        }

        // Some servers answer a failed Browse with a
        // SOAP <Fault> body under HTTP 200. Phase 1 sees no <Result> and would
        // yield Success(empty) — a silent empty library. Route the body through
        // the existing fault parser instead (`charter.§I.1` — no silent failure).
        if (soapResponse.sawSoapFault && soapResponse.resultXml.isBlank()) {
            return parseSoapFault(body)
        }

        return parseDidlLitePhase2(soapResponse, containerId)
    }

    private fun parseDidlLitePhase2(
        soapResponse: SoapBrowseResponse,
        containerId: String,
    ): BrowseOutcome {
        val handler = DidlLiteHandler(containerId)
        return try {
            streamingParser.parse(
                InputSource(StringReader(soapResponse.resultXml)),
                handler,
            )
            val result = handler.buildResult(
                totalMatches = soapResponse.totalMatches,
                numberReturned = soapResponse.numberReturned,
            )
            // The server claims N objects but
            // the decoded Result produced ZERO DIDL object elements — the DIDL was
            // not parseable as elements (e.g. double-escaped or raw-text Result).
            // Success(empty) here would be a silent empty library. Keyed on
            // observedObjectElements, not items.isEmpty(): items legitimately
            // dropped by the audio-class / zero-resource filters DID parse.
            if (soapResponse.numberReturned > 0 && handler.observedObjectElements == 0) {
                BrowseOutcome.Truncated(
                    result = result,
                    cause = "server reported ${soapResponse.numberReturned} objects " +
                        "but none were parseable",
                )
            } else {
                BrowseOutcome.Success(result)
            }
        } catch (e: SAXException) {
            val partial = handler.buildResult(
                totalMatches = soapResponse.totalMatches,
                numberReturned = soapResponse.numberReturned,
            )
            val message = e.message ?: "SAXException"
            if (partial.items.isEmpty() && partial.containers.isEmpty()) {
                BrowseOutcome.NetworkError(
                    message = "DIDL-Lite parse failure: $message",
                    httpCode = 200,
                )
            } else {
                BrowseOutcome.Truncated(
                    result = partial,
                    cause = "SAXException: $message",
                )
            }
        } catch (e: Exception) {
            BrowseOutcome.NetworkError(
                message = "DIDL-Lite parse failure: ${e.message}",
                httpCode = 200,
            )
        }
    }

    private fun isXmlContentType(ct: String): Boolean {
        val base = ct.substringBefore(';').trim().lowercase()
        return base == "text/xml" ||
            base == "application/xml" ||
            base == "application/soap+xml"
    }

    private fun extractRealm(wwwAuthenticate: String): String? {
        val match = REALM_PATTERN.find(wwwAuthenticate) ?: return null
        val value = match.groupValues.getOrNull(1)?.ifEmpty { null }
            ?: match.groupValues.getOrNull(2)?.ifEmpty { null }
        return value
    }

    companion object {
        private const val TAG = "ContentDirectoryClient"

        /**
         * UPnP ContentDirectory:1 error 709 — "Unsupported or invalid sort criteria"
         * (ContentDirectory:1 Service Template §2.7.4.2). The minidlna/ReadyMedia
         * pre-1.2.0 cohort returns this on an EMPTY `<SortCriteria>` element; the H2
         * single-retry path keys on this code.
         */
        internal const val UPNP_ERROR_INVALID_SORT_CRITERIA = 709

        /**
         * Sort criteria used for the single H2 retry after a 709 fault: ascending
         * `dc:title`, the one criterion the affected cohort universally advertises in
         * its `SortCapabilities`. Applied ONLY on the retry — the first attempt always
         * sends empty SortCriteria (server-native order preserved for conformant servers).
         */
        internal const val SORT_CRITERIA_FALLBACK = "+dc:title"

        /**
         * Hard cap on Browse iterations per container. If pagination requires more
         * than this many round-trips, the accumulated results are returned and a
         * named warning is logged (`charter.§I.1` — no silent failure).
         *
         * Enforcement (early-return + Log.w on cap hit) is the responsibility of the
         * `NetworkLibrarySource` pagination loop; this class only declares the constant.
         */
        const val MAX_BROWSE_ITERATIONS = 500

        /**
         * SOAPAction HTTP header value for the ContentDirectory Browse action.
         *
         * **Quoting is mandatory (UPnP UDA 1.1 §3.2.1):**
         * The UPnP Device Architecture 1.1 specification, §3.2.1, requires that the
         * SOAPAction header value be enclosed in double quotes:
         *
         * > `SOAPAction: "urn:schemas-upnp-org:service:serviceType:v#actionName"`
         *
         * Permissive servers (MinimServer, Asset UPnP, Synology) tolerate the unquoted
         * form. Strict conformance servers do not. BubbleUPnP returned a SOAP `<s:Fault>`
         * with a `<UPnPError>` body ("Server fault: UPnPError") when this constant was
         * unquoted.
         *
         * The outer string literal's escaped `\"` characters produce literal `"` in the
         * transmitted header value, satisfying §3.2.1.
         *
         * **Pinned to `:1` on purpose, for servers of every version.** The
         * description may advertise `ContentDirectory:2`/`:3`/`:4` (admitted by
         * `DeviceDescriptionFetcher`); UDA
         * 1.1 obliges a device to accept actions addressed to any LOWER version
         * of a service it implements — §2.5.5 (every later service version is a
         * superset of the earlier) and §3.2.1 (the SOAPACTION version may be any
         * version in which the action was defined; Browse is defined in `:1`) —
         * and Browse's `:1` signature is what the
         * Engine speaks. The same `:1` appears in the Body's `xmlns:u` — the two
         * must agree.
         */
        private const val SOAP_ACTION =
            "\"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\""

        /** SOAP `Content-Type` header value and request body media type. */
        private const val CONTENT_TYPE_SOAP = "text/xml; charset=\"utf-8\""
        private val SOAP_MEDIA_TYPE = CONTENT_TYPE_SOAP.toMediaType()

        /**
         * Realm extraction regex handling both RFC 7235 quoted-string and bare token forms.
         *
         * Some servers emit `realm=NAS` (unquoted token) rather
         * than the RFC-mandated `realm="NAS"` (quoted string). The alternation accepts both:
         * - Group 1 = quoted form: `realm="value"`
         * - Group 2 = unquoted token form: `realm=value` (no quotes, terminated by space/comma)
         */
        private val REALM_PATTERN = Regex(
            """realm=(?:"([^"]*)"|([^\s,]+))""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Selects the best [DIDLResource] from a [DIDLItem] per §XI.C.2.
         *
         * **Stage 1 — Transcoding filter:**
         * Resources with DLNA.ORG_CI absent or CI≠1 (i.e. CI=0 or CI-absent)
         * are treated as non-transcoded per §XI.C.2. If any non-transcoded
         * resource exists, only non-transcoded resources are considered.
         * If all resources have explicit CI=1, the full set is used (this is
         * already reflected in [DIDLItem.allResourcesTranscoded]).
         *
         * A CI-absent `<res>` is "without CI=1" and must be preferred over any
         * CI=1 sibling per §XI.C.2. [parseCiFlag] returns null when DLNA.ORG_CI
         * is absent; `!= 1` correctly treats both null and CI=0 as non-transcoded.
         *
         * **Stage 2 — MIME-tier preference:**
         * Resources from Stage 1 are ranked by the 7-tier order defined in §XI.C.2.
         * Within the top non-empty tier, the highest [DIDLResource.sampleRateHz] wins;
         * ties are broken by highest [DIDLResource.bitDepth].
         *
         * **Null-URI resources:**
         * Resources with empty or absent URI are filtered at parse time in
         * [DidlLiteHandler.endRes] and never appear in
         * [DIDLItem.resources]. [selectResource] receives only non-empty URIs and
         * does not need to null-check.
         *
         * @return The selected [DIDLResource], or null if [item.resources] is empty.
         */
        fun selectResource(item: DIDLItem): DIDLResource? {
            if (item.resources.isEmpty()) return null

            // http-get protocol filter.
            // Only resources with `http-get` as the first colon-delimited field are
            // supported by the current stream layer. RTSP/RTP and other protocols are
            // silently excluded rather than failing at OkHttp open time. If all resources
            // use non-http-get protocols the full set passes through, preserving the
            // existing network-error path for unsupported server configurations.
            val httpGetCandidates = item.resources.filter { isHttpGetProtocol(it.protocolInfo) }
            val httpFiltered = if (httpGetCandidates.isNotEmpty()) httpGetCandidates else item.resources

            // Stage 1: transcoding filter (§XI.C.2).
            // CI-absent resources (parseCiFlag returns null) are non-transcoded per §XI.C.2 —
            // equivalent to CI=0 for selection purposes. The != 1 test treats both
            // null (CI-absent) and 0 (CI=0) as non-transcoded, which is correct.
            val hasNonTranscoded = httpFiltered.any { parseCiFlag(it.protocolInfo) != 1 }
            val candidates = if (hasNonTranscoded) {
                httpFiltered.filter { parseCiFlag(it.protocolInfo) != 1 }
            } else {
                httpFiltered
            }

            if (candidates.isEmpty()) return null

            for (tier in 1..7) {
                val inTier = candidates.filter { mimeTierOf(it.protocolInfo) == tier }
                if (inTier.isNotEmpty()) {
                    return inTier.maxWithOrNull(
                        compareBy({ it.sampleRateHz ?: 0 }, { it.bitDepth ?: 0 }),
                    )
                }
            }
            // Fallback: other tier (tier 7). Pick best by sample rate.
            return candidates.maxWithOrNull(
                compareBy({ it.sampleRateHz ?: 0 }, { it.bitDepth ?: 0 }),
            )
        }

        /**
         * Returns true if the first colon-delimited field of [protocolInfo] is `http-get`
         * (case-insensitive).
         *
         * **`<res protocolInfo>` http-get filter:**
         * Vox's stream layer speaks HTTP/HTTPS only. Resources with `rtsp-rtp-udp`,
         * `internal`, or other protocol identifiers in field 1 cannot be opened by
         * [com.voxmachinaaudio.player.network.stream.NetworkInputStream] and are
         * excluded before resource selection. Filtering here prevents an opaque
         * "OkHttp can't open this URL" failure at stream-open time.
         */
        internal fun isHttpGetProtocol(protocolInfo: String): Boolean {
            val field1 = protocolInfo.split(':').getOrNull(0)?.trim()?.lowercase() ?: return false
            return field1 == "http-get"
        }

        /**
         * Returns the MIME tier (1–7) for the MIME type embedded in [protocolInfo].
         * Tier 7 = "other".
         */
        internal fun mimeTierOf(protocolInfo: String): Int {
            val mime = extractMime(protocolInfo).lowercase()
            return when {
                mime == "audio/flac" || mime == "audio/x-flac" -> 1
                mime == "audio/alac" || mime == "audio/x-apple-lossless" -> 2
                mime == "audio/wav" || mime == "audio/wave" || mime == "audio/x-wav" -> 3
                mime == "audio/dsf" || mime == "audio/x-dsd" || mime == "audio/dff" -> 4
                mime == "audio/aac" || mime == "audio/mp4" || mime == "audio/x-m4a" -> 5
                mime == "audio/mpeg" || mime == "audio/mp3" -> 6
                else -> 7
            }
        }

        /**
         * Extracts the MIME type (third colon-delimited field) from [protocolInfo].
         * Returns empty string on malformed input.
         */
        internal fun extractMime(protocolInfo: String): String =
            protocolInfo.split(':').getOrNull(2)?.substringBefore(';')?.trim() ?: ""

        /**
         * Parses DLNA.ORG_CI from the `extra` field (fourth colon-delimited segment)
         * of [protocolInfo]. Returns 0 (non-transcoded), 1 (transcoded), or null if
         * the attribute is absent.
         *
         * Returns null when DLNA.ORG_CI is absent — the canonical encoding for
         * original non-transcoded resources. Callers must handle null as
         * "non-transcoded" per §XI.C.2 — equivalent to CI=0 for selection purposes.
         */
        internal fun parseCiFlag(protocolInfo: String): Int? {
            val extra = protocolInfo.split(':').drop(3).joinToString(":")
            val match = Regex("""DLNA\.ORG_CI\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)
                .find(extra) ?: return null
            return match.groupValues[1].toIntOrNull()
        }

        /**
         * Parses DLNA.ORG_FLAGS from the `extra` field of [protocolInfo].
         * Returns true if the DTCP-IP link-protection flag (bit 16 of the 32-bit
         * primary flags word, `DLNA_ORG_FLAG_LINK_PROTECTED_CONTENT`) is set, false
         * otherwise.
         *
         * **DLNA.ORG_FLAGS format:** `DLNA.ORG_FLAGS=<hex><24hex>` (total 32 chars
         * for the full form). The primary flags are the first 8 hex digits.
         * However, servers may emit shorter hex forms (e.g. 5-char `"10000"` for
         * `0x00010000` with bit 16 set). The regex accepts 1-8 hex digits and
         * left-pads the match to 8 chars before integer conversion, so short forms
         * are correctly detected.
         *
         * **Bit 16 (`0x00010000`) of the 32-bit primary flags word = LINK_PROTECTED
         * (DTCP-IP encrypted content).** The bit position is transcribed in GNOME
         * GUPnP-AV `gupnp-dlna.h` (`GUPNP_DLNA_FLAGS_LINK_PROTECTED_CONTENT = 1 << 16`),
         * whose doc-comment cites DLNA Networked Device Interoperability Guidelines
         * Vol.1 §7.3.37.2 (DTCP update §7.4.1.3.23.2), and is independently corroborated
         * by `ugjka/blast` (`DLNA_ORG_FLAG_LINK_PROTECTED = 1 << 16`). The code decision
         * rests on those two implementation transcriptions, not on direct (paywalled)
         * spec text. Bits 17/18/19 are unassigned; testing bit 17, which
         * no real DTCP-IP server sets — protected resources would pass the filter
         * and could be streamed as plain audio.
         *
         * Separately, the non-protected composite flags value `0x01700000` used as a
         * negative test fixture is confirmed on-wire by UniversalMediaServer #1302 (a
         * real server emission); a Gerbera operator configured the same value in
         * gerbera#220, where Gerbera rejected it before transmission (the reporter's own
         * capture confirms it never reached the wire) — corroborating the value's
         * ecosystem plausibility, not emission by Gerbera. These attest the *negative*
         * fixture's realism, not the bit-16 position above, which rests on the two
         * implementation sources. A live capture of a licensed DTCP-IP server emitting
         * bit 16 remains a confirmatory (non-blocking) bench item.
         *
         * Charter §I: no layer may pretend to know more than it knows — a filter must
         * test the bit the wire actually carries.
         */
        internal fun parseDtcpIpFlag(protocolInfo: String): Boolean {
            val extra = protocolInfo.split(':').drop(3).joinToString(":")
            val match = Regex(
                """DLNA\.ORG_FLAGS\s*=\s*([0-9A-Fa-f]{1,8})""",
                RegexOption.IGNORE_CASE,
            ).find(extra) ?: return false
            // Left-pad to 8 hex digits to handle short server-emitted forms (e.g. "10000").
            val hex = match.groupValues[1].padStart(8, '0').takeLast(8)
            val primaryFlags = hex.toLongOrNull(16) ?: return false
            // Bit 16 of the 32-bit primary flags word = LINK_PROTECTED_CONTENT (DTCP-IP).
            return (primaryFlags and (1L shl 16)) != 0L
        }

        /**
         * Parses DIDL-Lite `@duration` attribute (`"HH:MM:SS.mmm"` or `"HH:MM:SS"`)
         * into milliseconds. Returns null on parse failure, blank input, or a
         * negative result (a negative duration is corrupt server metadata,
         * never a playable truth).
         */
        internal fun parseDurationMs(duration: String?): Long? {
            if (duration.isNullOrBlank()) return null
            return try {
                val parts = duration.trim().split(':')
                if (parts.size < 3) return null
                val hours = parts[0].toLong()
                val minutes = parts[1].toLong()
                val secondsParts = parts[2].split('.')
                val seconds = secondsParts[0].toLong()
                val millis = if (secondsParts.size > 1) {
                    val fracStr = secondsParts[1].padEnd(3, '0').take(3)
                    fracStr.toLong()
                } else 0L
                ((hours * 3600 + minutes * 60 + seconds) * 1000 + millis)
                    .takeIf { it >= 0 }
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Converts DIDL-Lite `@bitrate` (bytes/second per spec) to kbps.
         * Returns null if [bitrate] is null or non-positive.
         */
        internal fun bitrateKbps(bitrate: Long?): Int? {
            if (bitrate == null || bitrate <= 0) return null
            return (bitrate * 8 / 1000).toInt()
        }

        /** Escapes XML special characters in attribute/element text values. */
        private fun escapeXml(value: String): String = value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }
}
