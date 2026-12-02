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

/**
 * Sealed result hierarchy for [ContentDirectoryClient.browse].
 *
 * Every Browse invocation produces exactly one of these outcomes. Silent failure
 * is structurally impossible: callers must exhaustively handle the sealed hierarchy
 * (`charter.§I.1` — no silent fallback).
 *
 * [AuthRequired] is reached by the DLNA/UPnP browse lane, which has no credential
 * concept of its own. Enrolled native-tongue servers (Subsonic, Jellyfin, Plex) take
 * credential entry via Settings → Servers; [BrowseOutcome.AUTH_REQUIRED_USER_COPY]
 * steers the listener there rather than asserting a blanket incapacity.
 */
public sealed class BrowseOutcome {

    public companion object {
        /**
         * Canonical text for the credential-required UX message. Mirrored verbatim by
         * `R.string.network_browse_auth_required` in `strings.xml` for resource-based rendering
         * surfaces; the constant and the resource must be kept identical by hand. Update both
         * atomically.
         *
         * The [AuthRequired] path is reached by the DLNA/UPnP browse lane, which has no
         * credential concept of its own. Enrolled native-tongue servers (Subsonic, Jellyfin,
         * Plex) DO support credential entry, via Settings → Servers; the copy steers the
         * listener toward that path.
         */
        public const val AUTH_REQUIRED_USER_COPY: String =
            "This server requires credentials. If it speaks Subsonic, Jellyfin or Plex, enroll it in Settings under Servers. Otherwise, configure the server to allow anonymous access on the LAN."
    }

    /**
     * Browse succeeded; [result] contains items and containers for this page.
     */
    public data class Success(val result: BrowseResult) : BrowseOutcome()

    /**
     * The server returned an HTTP 500 response with a SOAP `<s:Fault>` body.
     *
     * [faultString] is the text of `<faultstring>` (per §XI.C.7).
     * [faultCode] is the text of `<faultcode>`, or null if absent/unparseable.
     *
     * **UPnP error detail (UDA §3.2.5):**
     * When the fault body contains a `<detail>/<UPnPError>` element in namespace
     * `urn:schemas-upnp-org:control-1-0`, the numeric [upnpErrorCode] and
     * descriptive [upnpErrorDescription] are extracted and populated. These fields
     * are null when the fault body lacks the `<UPnPError>` element (older servers
     * or non-UPnP SOAP endpoints).
     *
     * Use [userMessage] for a human-readable diagnostic string — it maps well-known
     * UPnP error codes to descriptive copy and falls back to [faultString] when
     * [upnpErrorCode] is absent.
     *
     * Surface to user as: `fault.userMessage()`.
     */
    public data class Fault(
        val faultString: String,
        val faultCode: String?,
        val upnpErrorCode: Int? = null,
        val upnpErrorDescription: String? = null,
    ) : BrowseOutcome()

    /**
     * A network-level failure occurred, or the server returned an unexpected
     * HTTP status or Content-Type.
     *
     * [message] is a human-readable description of the failure.
     * [httpCode] is the HTTP response code if the failure was at the HTTP layer
     * (e.g. 404, 503); null if the failure was below HTTP (timeout, connection
     * refused) or if no HTTP response was received.
     */
    public data class NetworkError(
        val message: String,
        val httpCode: Int?,
    ) : BrowseOutcome()

    /**
     * The response stream was partially parsed before a SAX error occurred.
     * [result] contains the fully-parsed items and containers collected before
     * the fault. [cause] describes the SAX error.
     *
     * The partially-built item/container in progress at the time of the fault
     * is discarded and never included in [result].
     */
    public data class Truncated(
        val result: BrowseResult,
        val cause: String,
    ) : BrowseOutcome()

    /**
     * The server returned HTTP 401 with a `WWW-Authenticate` header.
     *
     * [realm] is extracted from the `WWW-Authenticate` header if present.
     * Credential storage and auth retry are not handled here.
     */
    public data class AuthRequired(val realm: String?) : BrowseOutcome()
}

/**
 * Returns the USER-FACING copy for this SOAP fault — this string lands on
 * the browse screen's full-screen error state verbatim (it is not a
 * diagnostics-only string).
 *
 * **UDA §3.2.5:** When [BrowseOutcome.Fault.upnpErrorCode] is present,
 * the code is mapped to a descriptive string per the ContentDirectory:1 service
 * error-code table (Annex A) and UDA §3.2.5 common error codes.
 *
 * Falls back to [BrowseOutcome.Fault.faultString] when [BrowseOutcome.Fault.upnpErrorCode]
 * is null (servers that return SOAP faults without `<UPnPError>` detail).
 */
public fun BrowseOutcome.Fault.userMessage(): String {
    // The whole table is authored
    // user copy — complete sentences, no protocol vocabulary (object/container
    // ID/action/argument/UPnP), no raw server-supplied text. The raw fault
    // detail (faultString, code, description) is logged at the emission site
    // in NetworkLibrarySource — glass teaches, the log testifies.
    // No <UPnPError> detail: the raw faultString is server-supplied text and
    // stays in the log (emission-site Log.w) — glass gets the authored fallback.
    val code = upnpErrorCode
        ?: return "The server reported an error it could not recover from."
    return when (code) {
        401 -> "This server does not support browsing its folders."
        402 -> "The server rejected the browse request."
        403 -> "The server's state is out of step. Try the folder again."
        501 -> "The server could not complete the request."
        600 -> "The server rejected the request. Try the folder again."
        601 -> "The server rejected the request. Try the folder again."
        602 -> "The server does not support this operation."
        701 -> "This folder no longer exists on the server. Return to the library and scan again."
        709 -> "The server could not sort this folder's entries."
        720 -> "The server cannot process this folder."
        else -> "The server reported an error it could not recover from (code $code)."
    }
}

/**
 * Returns a user-visible copy string for this [BrowseOutcome].
 *
 * Exhaustive over all 5 variants. Callers MUST NOT invoke this function on
 * [BrowseOutcome.Success] — it throws [IllegalStateException] to enforce the contract.
 */
public fun BrowseOutcome.userVisibleCopy(): String = when (this) {
    is BrowseOutcome.Success ->
        error("userVisibleCopy() must not be called on BrowseOutcome.Success — it is not an error path")
    is BrowseOutcome.AuthRequired ->
        BrowseOutcome.AUTH_REQUIRED_USER_COPY
    is BrowseOutcome.NetworkError -> when (httpCode) {
        416 -> "Server can't fulfill this range request."
        in 500..599 -> "Server returned an error ($httpCode)."
        null -> "Network error — server unreachable or timed out."
        else -> "Server returned an error ($httpCode)."
    }
    is BrowseOutcome.Fault ->
        userMessage()
    is BrowseOutcome.Truncated ->
        "Some entries couldn't be loaded."
}
