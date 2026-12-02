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

package com.voxmachinaaudio.player.network.trust

/**
 * Cause-chain scanner for [TlsTrustLadder]'s two typed refusals. Both consumers (the live
 * rung-4 → [com.voxmachinaaudio.player.ui.screens.ServerRowStatus.TRUST_CHANGED]
 * translation at the two `LibrarySource` chokepoints) need to find
 * [TlsTrustLadder.PinMismatchException]/[TlsTrustLadder.PinRequiredException]
 * somewhere inside an arbitrary caught exception's cause chain — JSSE wraps
 * the original [java.security.cert.CertificateException] in an
 * [javax.net.ssl.SSLHandshakeException], and this codebase's own
 * [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient.executeAndReadBody]
 * further wraps THAT in a [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiException.OpsFailure]
 * — so the typed refusal is never the OUTERMOST exception a caller sees on
 * either lane (`JellyfinApiException.OpsFailure`
 * threads `cause` through, the seam this scanner
 * depends on; the Subsonic lane's [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient]
 * never wrapped [java.io.IOException] to begin with, so its own chain was
 * already intact).
 *
 * Bounded walk — [Throwable.cause] chains are finite in every JDK/Conscrypt
 * implementation encountered on this project's floor; [MAX_CAUSE_DEPTH] is a
 * defensive cap against a pathological self-referential chain, not an
 * expected case.
 */
internal object TlsRefusalClassifier {

    private const val MAX_CAUSE_DEPTH = 12

    /** The [TlsTrustLadder.PinMismatchException] in [error]'s cause chain, if
     *  any — the rung-4 "cert changed" refusal. */
    fun pinMismatch(error: Throwable?): TlsTrustLadder.PinMismatchException? =
        walk(error).filterIsInstance<TlsTrustLadder.PinMismatchException>().firstOrNull()

    // There is no classifier for PinRequiredException (the rung-3 "no pin yet" case): it would
    // have no production caller. Rung 3 is
    // reachable (a public-CA-enrolled Subsonic/Jellyfin host carries a
    // null-pin ladder entry and hits it if its chain later fails system
    // trust) but ALWAYS fail-closed: PinRequiredException extends
    // CertificateException, so the handshake is refused, never silently
    // accepted. See
    // TlsTrustLadder's own rung-3 KDoc.
    // Plex has no
    // TOFU capability for any address shape, so it is never registered with
    // the trust ladder at all.

    private fun walk(error: Throwable?): List<Throwable> {
        val seen = mutableListOf<Throwable>()
        var current = error
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH && current !in seen) {
            seen.add(current)
            current = current.cause
            depth++
        }
        return seen
    }
}
