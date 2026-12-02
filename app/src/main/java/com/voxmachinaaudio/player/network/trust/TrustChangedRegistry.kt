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

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Transient, process-wide "this enrolled endpoint's TLS pin no longer
 * matches its live handshake" signal (trust ladder rung 4).
 *
 * **In-memory, not a new Room column.** A transient row flag is sufficient for the card's teaching line
 * and inline re-confirm affordance, with no schema change.
 * This mirrors [com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity.credentialRejected]'s
 * DAO-backed persistence SHAPE ("a live call observed a positive, attested
 * refusal; surface it on the row until the operator acts") without its
 * DURABILITY: a process restart clears this signal, and the very next live
 * call against the endpoint re-raises [TlsTrustLadder.PinMismatchException]
 * and re-flags it within one browse cycle if the mismatch is still live.
 * This is an accepted, DECLARED residual — not a claim
 * that this signal is durable across a cold start.
 *
 * **Written from exactly two call sites.**
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s
 * and [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource]'s
 * own generic browse-failure mapping functions — the SAME two chokepoints
 * that already surface [com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity.credentialRejected]'s
 * positive-rejection signal via their `onPositiveCredentialRejection`
 * callback — never a new consumer surface, mirroring that machine's own
 * scope exactly. Streaming ([com.voxmachinaaudio.player.network.stream.NetworkInputStream])
 * is deliberately NOT a writer here: a rung-4 refusal mid-stream already
 * surfaces as an immediate typed open/seek refusal to the player
 * — louder and faster than a settings-card
 * flag, so this registry does not duplicate that path.
 *
 * **Thread safety:** [MutableStateFlow.update] is atomic; no external
 * synchronisation required.
 */
internal object TrustChangedRegistry {

    private val _flagged = MutableStateFlow<Set<String>>(emptySet())

    /** ServerIds currently showing [com.voxmachinaaudio.player.ui.screens.ServerRowStatus.TRUST_CHANGED]. */
    val flagged: StateFlow<Set<String>> = _flagged.asStateFlow()

    /** Marks [serverId] TRUST_CHANGED — idempotent. */
    fun markTrustChanged(serverId: String) {
        _flagged.update { it + serverId }
    }

    /**
     * Clears [serverId]'s flag. This registry never decides WHETHER to
     * clear — it only reflects a decision already made elsewhere:
     * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.confirmReConfirmedPin]
     * calls this AFTER [TlsTrustLadderRegistry.recordOrConfirmPin] has
     * already persisted the new pin (ownership-preserving — that method's
     * own KDoc), and [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.reConfirmPin]
     * calls this directly when the endpoint's chain now validates against
     * system trust with no accept step needed at all.
     */
    fun clear(serverId: String) {
        _flagged.update { it - serverId }
    }

    /** Test-only reset — mirrors every sibling process-wide singleton in this
     *  package's own `resetForTest()` idiom. */
    @VisibleForTesting
    fun resetForTest() {
        _flagged.value = emptySet()
    }
}
