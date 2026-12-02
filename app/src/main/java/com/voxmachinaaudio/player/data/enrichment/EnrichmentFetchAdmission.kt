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
 * Egress admission core. See `Doctrine/bounded_egress_paths.md` Path III.
 *
 * **Side-effect-free, testable in isolation** — mirrors
 * [EnrichmentFingerprintGate]'s own "pure decision core, thin shell" split
 * (that object's own KDoc; itself mirroring
 * [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor]'s
 * pattern). The "shell" here is
 * [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.egressConsentEnabled] /
 * `.readEgressConsentEnabledOnce` — this object owns none of that reading,
 * only the admission decision.
 *
 * **Single named derivation point (house doctrine) — the ONE place
 * `ScanWorkClass.ENRICHMENT_FETCH` admission is decided.** Every caller of
 * network egress routes through here:
 * [EnrichmentFetchWorker]'s own `doWork` entry (the scheduled pass) — every egress
 * caller "routes through the same admission gate rather than firing egress or
 * silently no-op'ing." Any manual entry point must route through it too.
 * Neither this gate nor [EnrichmentFingerprintGate] is inlined per-caller; a future
 * caller that inlined `if (egressConsentEnabled) { ... }` instead of calling
 * [isFetchAdmitted] would defeat the single point a "named test
 * asserts ZERO admission" needs to assert against.
 *
 * **Distinct axis from [EnrichmentFingerprintGate].** This gate
 * knows nothing about the LOCAL fingerprint-decode toggle — a caller that
 * needs both (the fetch worker technically does not decode, it only reads
 * the fingerprint already written and persisted to
 * [PendingEnrichmentEntity.fingerprint], so in practice only THIS gate
 * matters for the fetch) composes them independently, exactly as
 * [EnrichmentFingerprintGate]'s own KDoc states for its own composition
 * partner.
 */
object EnrichmentFetchAdmission {
    /**
     * True when `ScanWorkClass.ENRICHMENT_FETCH` work (fingerprint upload,
     * AcoustID lookup, MusicBrainz query, Cover Art Archive fetch) may
     * proceed for the caller's current [egressConsentEnabled] reading.
     *
     * **Default-DENY by construction** — a caller that never reads a real
     * persisted value (a bug, a fresh install pre-onboarding, or a build
     * with no writer of the preference) passes `false` through
     * [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore]'s
     * own documented default, and this function denies. There is no
     * fail-open branch anywhere in this object.
     */
    fun isFetchAdmitted(egressConsentEnabled: Boolean): Boolean = egressConsentEnabled
}
