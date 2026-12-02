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

package com.voxmachinaaudio.player.data.enrichment

/**
 * Admission core for the native fingerprint decode.
 *
 * **Side-effect-free, testable in isolation from DataStore/coroutines** —
 * mirrors
 * [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor]'s own
 * "pure decision core, thin shell" split (that object's `decide` takes a
 * plain [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.ScanGovernorInputs]
 * value; the Android-API read lives entirely in
 * [com.voxmachinaaudio.player.data.loudness.scan.AndroidScanGovernorInputs]).
 * Here the "shell" is simply
 * [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.enrichmentEnabled] /
 * [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.readEnrichmentEnabledOnce] —
 * this object owns none of that reading, only the admission decision itself.
 *
 * **Single named derivation point, not an inlined `if` at every call
 * site (house doctrine).** The decision is a one-line boolean today, but
 * every caller of the ~120s native fingerprint decode — the enrichment fetch
 * worker, and any manual entry point (routed through the identical admission
 * gate, never inlined per-caller) — routes through THIS function, so the
 * named test asserting ZERO fingerprint-decode admission when the toggle is
 * off has one place to assert against rather than N duplicated `if`
 * checks that could drift.
 */
object EnrichmentFingerprintGate {
    /**
     * True when the native fingerprint COMPUTE (the ~120s local decode-tap)
     * may proceed for the caller's current [enrichmentEnabled] reading.
     *
     * **Distinct from network-egress consent** (local compute cost ≠ network
     * egress) — this function knows nothing about
     * [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.egressConsentEnabled]
     * and never should; a caller composing BOTH gates (as the fetch worker
     * does, since a fingerprint is a prerequisite for the AcoustID
     * lookup) evaluates them independently and ANDs the results itself.
     */
    fun isFingerprintDecodeAdmitted(enrichmentEnabled: Boolean): Boolean = enrichmentEnabled
}
