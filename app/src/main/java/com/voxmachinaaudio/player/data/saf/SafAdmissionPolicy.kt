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

package com.voxmachinaaudio.player.data.saf

/**
 * SAF-walker / observer admission policy for VoxMachinaSecundus.
 *
 * Single doctrinal purpose: gate which SAF authorities the SAF walker
 * ([com.voxmachinaaudio.player.data.SafFilesystemScanner]) and the SAF
 * observer registration ([com.voxmachinaaudio.player.data.LibrarySyncManager])
 * are permitted to operate on.
 *
 * Distinct from [SafConstants], which hosts walker-cache-skip predicates
 * ([SafConstants.HIERARCHICAL_DOCID_AUTHORITIES]) and the revoke-cascade SQL
 * sentinel ([SafConstants.EMPTY_RANGE_SENTINEL]). Admission gating is a policy
 * concern that field-evolves independently of cache-skip authority and SQL
 * sentinel values; placing it here avoids junk-drawer drift in [SafConstants]
 * whose KDoc scope is restricted to walker + revoke-cascade predicates.
 *
 * Cross-reference: [SafConstants.HIERARCHICAL_DOCID_AUTHORITIES] is a
 * sibling-policy object governing a different scope (dir-mtime cache-skip
 * safety and revoke-cascade prefix resolution), not admission.
 */
internal object SafAdmissionPolicy {

    /**
     * Classification of why a SAF authority was rejected.
     *
     * First [enum class] in the `data/saf/` package (chosen over `sealed class`
     * because the variant set is finite, value-only, and carries no per-variant
     * state; sealed-class allocation cost is unnecessary here).
     *
     * Categorical note: [BLANK_AUTHORITY] is INPUT_INVALID-class (the caller
     * supplied a malformed / empty authority string). [CLOUD_PROVIDER] and
     * [FD_PATH_UNRELIABLE] are WHY_REJECTED-class (the authority is well-formed
     * but denylisted for a specific operational reason). Downstream toast and
     * telemetry mappers MUST NOT map [BLANK_AUTHORITY] to a "this cloud provider
     * isn't supported" user-facing string — the blank case is not a cloud-provider
     * rejection.
     */
    enum class RejectReason {
        /** Authority is a cloud DocumentsProvider (Drive, Dropbox, OneDrive, Box, MEGA). */
        CLOUD_PROVIDER,

        /**
         * Authority exposes storage via a protocol where file-descriptor acquisition
         * is unreliable (e.g. MTP — phone-as-MTP-source; FD semantics on MTP-backed
         * documents are not guaranteed by the Android SAF contract).
         */
        FD_PATH_UNRELIABLE,

        /**
         * Authority string is blank (empty or whitespace-only). INPUT_INVALID-class;
         * not a cloud-provider rejection. See categorical note on [RejectReason].
         */
        BLANK_AUTHORITY,
    }

    /**
     * Authorities that are explicitly denied SAF walker / observer admission,
     * mapped to their [RejectReason] classification.
     *
     * Seed covers the six authorities verified in field use:
     *  - Google Drive, Dropbox, Microsoft OneDrive, Box, MEGA — cloud DocumentProviders
     *    whose documents cannot be opened as local file descriptors for FFmpeg processing.
     *  - MTP (`com.android.mtp.documents`) — phone-as-MTP-source; FD path unreliable.
     *
     * Network/SMB providers (Solid Explorer, CX, FX) are NOT seeded — they expose
     * distinguishable authorities only on a per-provider basis and their failure mode
     * is admit-then-fail-at-FFmpeg-FD-time (surfaces as a toast at first play, not
     * silent data corruption).
     */
    val CLOUD_DENYLIST: Map<String, RejectReason> = mapOf(
        "com.google.android.apps.docs.storage" to RejectReason.CLOUD_PROVIDER,
        "com.dropbox.product.android.dbapp.document_provider.LocalStorage" to RejectReason.CLOUD_PROVIDER,
        "com.microsoft.skydrive.content.StorageAccessProvider" to RejectReason.CLOUD_PROVIDER,
        "com.box.android.documentsprovider.BoxDocumentsProvider" to RejectReason.CLOUD_PROVIDER,
        "mega.privacy.android.app.providers.FileProvider" to RejectReason.CLOUD_PROVIDER,
        "com.android.mtp.documents" to RejectReason.FD_PATH_UNRELIABLE,
    )

    /**
     * Returns `true` iff [authority] is admissible for SAF walker / observer use.
     *
     * Rejects when [authority] is blank (guards against empty-authority silent-admission)
     * or when [authority] is a key in [CLOUD_DENYLIST]. No other rejection logic exists
     * at this predicate.
     */
    fun isAdmissibleAuthority(authority: String): Boolean =
        authority.isNotBlank() && authority !in CLOUD_DENYLIST.keys

    /**
     * Returns the [RejectReason] for [authority], or `null` if [authority] is admitted.
     *
     * Returns [RejectReason.BLANK_AUTHORITY] for blank input (symmetric with
     * [isAdmissibleAuthority]'s blank-reject guard). Returns the denylist classification
     * for any [CLOUD_DENYLIST] entry. Returns `null` for all other (admitted) authorities.
     *
     * Intended for downstream toast and telemetry surfaces that need to differentiate
     * rejection classes (e.g. "cloud provider not supported" vs "MTP FD unreliable").
     */
    fun rejectionReason(authority: String): RejectReason? = when {
        authority.isBlank() -> RejectReason.BLANK_AUTHORITY
        else -> CLOUD_DENYLIST[authority]
    }
}
