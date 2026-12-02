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
 * Authored user-visible copy for the TLS trust ladder's two operator-facing
 * moments (ladder rungs 3 and 4). Mirrors the house idiom set by
 * [com.voxmachinaaudio.player.network.enrollment.EnrollOutcomeUserVisibleCopy]:
 * authored, teaching-register strings, pinned VERBATIM by
 * `TlsTrustCopyTest`, never assembled from raw protocol/server text.
 *
 * **Never the openssl `-fingerprint` cross-check phrasing (see
 * [TlsFingerprint]).**
 * SPKI ≠ whole-cert digest; this copy never tells an operator to run
 * `openssl x509 -fingerprint` against this value.
 *
 * **Never crying compromise (the Docker cert-regen benign case).**
 * [TRUST_CHANGED_CARD_LINE]/[TRUST_CHANGED_EXPLANATION] name the routine,
 * benign trigger (a container recreate without a persistent cert volume)
 * before any darker possibility, and never use words like "attack",
 * "compromised", or "unsafe".
 */
internal object TlsTrustCopy {

    /**
     * Enroll dialog — shown alongside the rendered fingerprint
     * on an [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact]
     * outcome. "What it is + the listener may verify it on the server".
     */
    // "fingerprint" is the ONE term
    // for this value across all TlsTrustCopy strings (never "signature"),
    // and the promise is stated truthfully — a pin verifies identity on
    // future connections; it does not guarantee every future connection
    // succeeds.
    const val FIRST_CONTACT_EXPLANATION: String =
        "This server's identity could not be confirmed by a public certificate authority — " +
            "common for a self-hosted server. The fingerprint below identifies the certificate " +
            "the server presented; if you have access to the server, its own admin console or " +
            "logs can confirm this same value. Trusting it here teaches the Engine to verify " +
            "that future connections reach this exact server."

    /** Server-card status row — the [com.voxmachinaaudio.player.ui.screens.ServerRowStatus.TRUST_CHANGED]
     *  short line. Single line, warning-glyph adjacent, same idiom as the
     *  shipped `ServerStatusRow`. */
    const val TRUST_CHANGED_CARD_LINE: String =
        "This server's certificate fingerprint has changed. Often just the server restarting with a " +
            "freshly generated certificate. Tap to re-confirm."

    /** Re-confirm dialog — the longer explanation shown once the operator
     *  taps the card's affordance, alongside the newly captured fingerprint. */
    const val TRUST_CHANGED_EXPLANATION: String =
        "Here is the server's new fingerprint. This usually happens after a routine restart of a " +
            "self-hosted server without a saved certificate — the same benign event that produces a " +
            "new self-signed certificate every time. If you have access to the server, its own admin " +
            "console can confirm this matches. Re-confirming teaches the Engine to recognize this " +
            "certificate going forward."

    /** Re-confirm dialog — shown when [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.ReConfirmOutcome.NowSystemTrusted]
     *  clears the flag with no accept step needed. */
    const val TRUST_CHANGED_NOW_SYSTEM_TRUSTED: String =
        "This server's certificate is now issued by a publicly trusted authority — the Engine " +
            "confirmed it automatically. Nothing else to do."

    /** Re-confirm dialog — shown on [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.ReConfirmOutcome.OpsFailure]. */
    const val TRUST_CHANGED_OPS_FAILURE: String =
        "The server could not be reached to confirm its certificate. Check that it is reachable and try again."
}
