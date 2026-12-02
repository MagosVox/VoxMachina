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

// Penitent triplet + deviceKey parameter on all six methods.
// sourceFormatLabel on the two listening methods.
// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical

/**
 * Emission seam for heretical-pipeline Sanctum writes — both Heretical and Penitent families.
 *
 * Abstracts the six [com.voxmachinaaudio.player.data.sanctum.SanctumWriter]
 * helper calls so [HereticalLifecycleManager] can be tested without an Android
 * `Context` or Room database. Production code wires this via
 * [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.asHereticalEmitter];
 * tests inject a fake implementation.
 *
 * ## Credit routing
 *
 * [HereticalLifecycleManager] routes all calls through the two shared helpers
 * [HereticalLifecycleManager.emitWaywardSessionStart] and
 * [HereticalLifecycleManager.emitWaywardTelemetry], which branch exclusively on
 * [WaywardCredit] — `HERETICAL` sessions call only the `recordHeretical*` methods;
 * `PENITENT` sessions call only the `recordPenitent*` methods.
 *
 * ## deviceKey threading
 *
 * All six methods receive `deviceKey: String?` — the covenant-witnessed canonical
 * device key resolved by [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory.create]
 * via `selectCanonicalDeviceKeyByName`. Null for non-USB routes or un-witnessed USB DACs.
 *
 * **Hermeticity (charter.H1):** this interface lives in `heretical/` and carries no
 * `engine.*` or `audio.*` types — it is safe to import from [HereticalLifecycleManager].
 */
public interface HereticalSanctumEmitter {


    /**
     * Emit one `axis='heretical_listening'` interval row for the completed session,
     * and — when [sourceFormatLabel] is non-null and non-blank — a companion
     * `axis='codec'` row spanning the same `[startTs, endTs]` interval, folding
     * this heretical session's hours into the Format histogram.
     *
     * The codec row inherits [deviceKey] so it appears on per-DAC Hardware Annal
     * cards (correct by design; the DAC did play that format).
     *
     * **Honest-null:** when [sourceFormatLabel] is null or blank, no codec row is
     * written — the listening duration still counts toward the Long Vigil union and
     * the Fidelity sub-table, but carries no format claim (honest-null).
     *
     * **No double-count:** the `*_listening` rows are summed by [sumAllAudibleDurationMsUnion];
     * the `codec` rows are summed by [durationHistogramByAxis("codec")]. The two axes are
     * disjoint — a `codec` row MUST NOT use a `*_listening` axis value.
     *
     * @param startTs Session-open epoch-ms.
     * @param endTs Session-end epoch-ms. Must satisfy `endTs >= startTs`.
     * @param deviceKey Covenant-witnessed canonical device key (`VVVV:PPPP`), or null for
     *   non-USB routes or un-witnessed USB DACs.
     * @param sourceFormatLabel Canonical source-codec label (e.g. `"FLAC"`, `"Vorbis"`,
     *   `"WavPack"`), or null when unknown. Carried as a `String?` primitive — charter.H1-clean.
     */
    public fun recordHereticalListening(
        startTs: Long,
        endTs: Long,
        deviceKey: String?,
        sourceFormatLabel: String?,
    )

    /**
     * Emit one `axis='heretical_session_start'` point row on heretical session-open.
     *
     * @param ts Session-open epoch-ms. Point event: `startTs == endTs == ts`.
     * @param deviceKey Covenant-witnessed canonical device key, or null.
     */
    public fun recordHereticalSessionStart(ts: Long, deviceKey: String?)

    /**
     * Emit one `axis='heretical_completion' value='whole_track'` row on natural-EOS.
     *
     * Called ONLY when the session reached [com.voxmachinaaudio.player.heretical.session.SessionState.COMPLETED]. Skip / error / cancel / policy-switch MUST NOT call this.
     *
     * @param naturalEosTs The epoch-ms at which natural-EOS was observed.
     * @param songId The library song ID of the completed track, or null if unavailable.
     * @param deviceKey Covenant-witnessed canonical device key, or null.
     */
    public fun recordHereticalCompletion(naturalEosTs: Long, songId: Long?, deviceKey: String?)


    /**
     * Emit one `axis='penitent_session_start'` point row on Penitent session-open.
     *
     * Drives P-S1 (The First Petition one-shot). Called ONLY when [WaywardCredit.PENITENT] is active.
     *
     * @param ts Session-open epoch-ms.
     * @param deviceKey Covenant-witnessed canonical device key, or null (honest-null for
     *   un-witnessed USB DACs — P-S6 counts only non-null distinct keys).
     */
    public fun recordPenitentSessionStart(ts: Long, deviceKey: String?)

    /**
     * Emit one `axis='penitent_listening'` interval row for the completed Penitent session,
     * and — when [sourceFormatLabel] is non-null and non-blank — a companion
     * `axis='codec'` row spanning the same `[startTs, endTs]` interval, folding
     * this Penitent session's hours into the Format histogram.
     *
     * The `value` column of the listening row carries [PenitentGrantState.telemetryValue]
     * (`strict | repack | resample | dsp | native | denied`) — derived from `session.terminalPosture`. The codec row's `value` is [sourceFormatLabel].
     *
     * See [recordHereticalListening] for the honest-null and no-double-count contracts —
     * identical policy applies here.
     *
     * @param startTs Session-open epoch-ms.
     * @param endTs Session-end epoch-ms.
     * @param deviceKey Covenant-witnessed canonical device key, or null.
     * @param grantState Grant-state at session-end (from [PenitentGrantState.fromPosture]).
     * @param sourceFormatLabel Canonical source-codec label, or null (honest-null — charter.H1-clean
     *   `String?` primitive).
     */
    public fun recordPenitentListening(
        startTs: Long,
        endTs: Long,
        deviceKey: String?,
        grantState: PenitentGrantState,
        sourceFormatLabel: String?,
    )

    /**
     * Emit one `axis='penitent_completion'` row on natural-EOS for a Penitent session.
     *
     * The `value` column carries the grant-state token (NOT the literal `'whole_track'` —
     * the axis name already implies natural-EOS).
     *
     * Called ONLY on natural-EOS. Skip / error / cancel MUST NOT call this.
     *
     * @param naturalEosTs The epoch-ms at which natural-EOS was observed.
     * @param songId The library song ID of the completed track, or null if unavailable.
     * @param deviceKey Covenant-witnessed canonical device key, or null.
     * @param grantState Grant-state at session-end (from [PenitentGrantState.fromPosture]).
     */
    public fun recordPenitentCompletion(
        naturalEosTs: Long,
        songId: Long?,
        deviceKey: String?,
        grantState: PenitentGrantState,
    )
}
