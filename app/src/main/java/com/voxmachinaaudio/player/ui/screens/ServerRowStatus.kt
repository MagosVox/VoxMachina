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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity

/**
 * Servers-list row display status — a pure derivation from
 * [ServerEnrollmentEntity]'s two store-backed fields
 * ([ServerEnrollmentEntity.needsCredentials] / [ServerEnrollmentEntity.credentialRejected]).
 *
 * No Compose dependency — unit-testable in isolation from the row composable
 * that reads it.
 */
enum class ServerRowStatus {
    /** Enrolled, credentialed, no known rejection. The common case. */
    OK,

    /**
     * The startup orphan sweep found no keystore entry for this row (e.g. an
     * install restored without the encrypted keystore, or a legacy row).
     * Cure: Edit credentials.
     */
    NEEDS_CREDENTIALS,

    /**
     * The R-NT-3 positive-rejection path: an attested `error.code=40`
     * survived one ladder renegotiation. Cure: Edit credentials.
     */
    CREDENTIAL_REJECTED,

    /**
     * A live browse call observed
     * [com.voxmachinaaudio.player.network.trust.TlsTrustLadder.PinMismatchException]:
     * the recorded TOFU pin no longer matches this endpoint's live
     * certificate. Cure: the row's inline re-confirm affordance (settings-
     * only, never a prompt). **Transient, not DAO-backed** — see
     * [com.voxmachinaaudio.player.network.trust.TrustChangedRegistry]'s
     * own class KDoc for why this status is derived from that in-memory
     * signal rather than a new [ServerEnrollmentEntity] column.
     */
    TRUST_CHANGED,
}

/**
 * [row]'s display status (DAO-backed fields only). [ServerRowStatus.CREDENTIAL_REJECTED]
 * takes priority over [ServerRowStatus.NEEDS_CREDENTIALS] when (defensively)
 * both are somehow set — a positive rejection is the more specific, more
 * recent signal (it can only be set on a row that HAD a credential to
 * reject), and both share the identical cure path so the priority choice is
 * cosmetic only, not a behavior fork. See [serverRowStatusOf] overload
 * (`row`, `trustChanged`) for the [ServerRowStatus.TRUST_CHANGED]-aware
 * caller — this single-arg overload is kept for
 * every caller/test that has no [com.voxmachinaaudio.player.network.trust.TrustChangedRegistry]
 * snapshot to hand.
 */
fun serverRowStatusOf(row: ServerEnrollmentEntity): ServerRowStatus = when {
    row.credentialRejected -> ServerRowStatus.CREDENTIAL_REJECTED
    row.needsCredentials -> ServerRowStatus.NEEDS_CREDENTIALS
    else -> ServerRowStatus.OK
}

/**
 * [row]'s display status, [ServerRowStatus.TRUST_CHANGED]-aware.
 * [trustChanged] is the caller's own read of
 * [com.voxmachinaaudio.player.network.trust.TrustChangedRegistry.flagged]
 * for this row's `serverId` — this function stays Compose-free and DAO-free
 * exactly like the single-arg overload; the composable reading it collects
 * the registry's `StateFlow` and passes the membership test in.
 * [ServerRowStatus.TRUST_CHANGED] takes PRIORITY over both DAO-backed
 * statuses: a live rung-4 mismatch means every authenticated call against
 * this endpoint is failing right now (a stronger, more urgent signal than a
 * missing/rejected credential, which at least still negotiates a TLS
 * session).
 */
fun serverRowStatusOf(row: ServerEnrollmentEntity, trustChanged: Boolean): ServerRowStatus =
    if (trustChanged) ServerRowStatus.TRUST_CHANGED else serverRowStatusOf(row)

/**
 * Plain-HTTP honest indicator — a pure, Compose-free predicate over a [ServerEnrollmentEntity.hostAuthority]/
 * candidate address string. [ServerEnrollmentEntity.hostAuthority] is always
 * [com.voxmachinaaudio.player.network.util.EgressPolicy.authorityOf]-canonical
 * (lower-cased scheme, that entity's own KDoc), so a plain (case-insensitive,
 * defensively) `startsWith("http://")` check is exact — never a substring
 * search that could false-positive on a host literally named `http`
 * somewhere mid-string. Truthful, not alarmist (LAN-only plain-HTTP use is a
 * legitimate, doctrine-declared posture) — callers must
 * render this with a neutral, not warning, color.
 */
fun isPlainHttpAuthority(authority: String): Boolean =
    authority.trim().startsWith("http://", ignoreCase = true)
