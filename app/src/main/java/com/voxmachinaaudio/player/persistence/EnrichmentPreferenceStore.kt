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

package com.voxmachinaaudio.player.persistence

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private val Context.enrichmentPreferenceDataStore by preferencesDataStore(
    name = "enrichment_preference",
)

/**
 * DataStore-backed persistence for the two enrichment consent/toggle flags.
 *
 * **Two independent booleans, mirroring
 * [com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore]'s
 * own DataStore-per-feature idiom.**
 * BOTH default **false**; no writer is wired yet. The intended writer is the onboarding and consent flow; the flags exist so admission can gate on a real artifact.
 *
 * - [egressConsentEnabled] — the network-egress consent flag.
 *   Gates ALL `ENRICHMENT_FETCH` work admission (no fingerprint upload, no
 *   AcoustID/MusicBrainz/CAA lookup) — written true only by the consented
 *   onboarding/toggle. Consent lives WITH the trigger, same posture as
 *   the loudness scan's own consent gate
 *   ([LoudnessAcquisitionPreferenceStore.consentAcknowledged]). **Distinct
 *   axis from [enrichmentEnabled]** — this is the NETWORK question.
 * - [enrichmentEnabled] — the LOCAL `enrichment-enabled` toggle.
 *   Gates the native fingerprint COMPUTATION (the ~120s local decode) —
 *   a real thermal/battery cost independent of network egress. A listener
 *   could in principle consent to egress without ever flipping this local
 *   toggle (no fetch work is ever admitted without BOTH a fingerprint AND
 *   consent, so that combination is inert either way); the two flags are
 *   stored independently, mirroring
 *   [LoudnessAcquisitionPreferenceStore.acquisitionEnabled] /
 *   `fullSpeedEnabled`'s own "independent in storage, composed by the UI/
 *   admission logic" split.
 *
 * **Nothing reads these yet.** No `ScanGovernor`
 * admission check, no UI toggle, no onboarding screen exists yet — this
 * store is schema-and-flags only, exactly as
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentDao] /
 * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao] are
 * dormant DAOs. The one-shot readers below exist now so the
 * `ScanGovernor` admission gate needs no new read primitive
 * when it lands — same "declare early, wire later" posture as
 * [LoudnessAcquisitionPreferenceStore.readAcquisitionEnabledOnce].
 */
class EnrichmentPreferenceStore(
    private val context: Context,
    scope: CoroutineScope,
) {
    private val keyEgressConsentEnabled = booleanPreferencesKey(KEY_NAME_EGRESS_CONSENT_ENABLED)
    private val keyEnrichmentEnabled = booleanPreferencesKey(KEY_NAME_ENRICHMENT_ENABLED)
    private val keySubmissionConsentEnabled = booleanPreferencesKey(KEY_NAME_SUBMISSION_CONSENT_ENABLED)
    private val keyDiscogsEgressConsentEnabled = booleanPreferencesKey(KEY_NAME_DISCOGS_EGRESS_CONSENT_ENABLED)

    /** Network-egress consent: default OFF (default-DENY).
     * No writer yet. */
    val egressConsentEnabled: StateFlow<Boolean> = context.enrichmentPreferenceDataStore.data
        .map { prefs -> prefs[keyEgressConsentEnabled] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** Local fingerprint-decode toggle — default OFF. No writer yet. */
    val enrichmentEnabled: StateFlow<Boolean> = context.enrichmentPreferenceDataStore.data
        .map { prefs -> prefs[keyEnrichmentEnabled] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** Persist the network-egress consent flag. No call site yet —
     *  the onboarding/toggle is the sole intended writer. */
    suspend fun setEgressConsentEnabled(enabled: Boolean) {
        context.enrichmentPreferenceDataStore.edit { prefs ->
            prefs[keyEgressConsentEnabled] = enabled
        }
    }

    /** Persist the local enrichment-enabled toggle. No call site yet —
     *  the onboarding/toggle is the sole intended writer. */
    suspend fun setEnrichmentEnabled(enabled: Boolean) {
        context.enrichmentPreferenceDataStore.edit { prefs ->
            prefs[keyEnrichmentEnabled] = enabled
        }
    }

    /** **The signature flag's OWN default-DENY
     *  consent flag, distinct from [egressConsentEnabled] (a materially
     *  different act — a permanent public write under the listener's own
     *  account, not a read-only lookup).** Sibling of [egressConsentEnabled]/
     *  [enrichmentEnabled] in the SAME store (no new DataStore file) — same
     *  "independent flags, composed by the UI/admission logic" idiom this
     *  store's own class KDoc already documents. Default OFF. Written by
     *  [MetadataArtworkScreen][com.voxmachinaaudio.player.ui.screens.enrichment.MetadataArtworkScreen]'s
     *  new toggle. */
    val submissionConsentEnabled: StateFlow<Boolean> = context.enrichmentPreferenceDataStore.data
        .map { prefs -> prefs[keySubmissionConsentEnabled] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** Persist the submission-consent flag. */
    suspend fun setSubmissionConsentEnabled(enabled: Boolean) {
        context.enrichmentPreferenceDataStore.edit { prefs ->
            prefs[keySubmissionConsentEnabled] = enabled
        }
    }

    /**
     * **The Discogs path's OWN default-DENY
     * consent flag, distinct from [egressConsentEnabled]/[submissionConsentEnabled].**
     * `Doctrine/bounded_egress_paths.md` Path V "Listener
     * authorization" — "a dedicated network-egress consent flag for the
     * Discogs path, never bundled with the Path III/IV enrichment
     * consents." Sibling of [egressConsentEnabled] in the SAME store (no new
     * DataStore file) — same "independent flags, composed by the UI/
     * admission logic" idiom this store's own class KDoc already documents.
     * Default OFF. [DiscogsFetchPass.run]'s own FIRST check
     * ([DiscogsFetchPass] class KDoc). No writer yet.
     * A settings toggle is the intended writer.
     */
    val discogsEgressConsentEnabled: StateFlow<Boolean> = context.enrichmentPreferenceDataStore.data
        .map { prefs -> prefs[keyDiscogsEgressConsentEnabled] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** Persist the Discogs egress-consent flag. No call site yet. */
    suspend fun setDiscogsEgressConsentEnabled(enabled: Boolean) {
        context.enrichmentPreferenceDataStore.edit { prefs ->
            prefs[keyDiscogsEgressConsentEnabled] = enabled
        }
    }

    companion object {
        private const val KEY_NAME_EGRESS_CONSENT_ENABLED = "egress_consent_enabled"
        private const val KEY_NAME_ENRICHMENT_ENABLED = "enrichment_enabled"

        /** The signature flag's own consent key,
         *  reusing this store rather than standing up a new DataStore file
         *  (same reuse rationale [KEY_NAME_LEGACY_RESET_V1_DONE] already
         *  documents). */
        private const val KEY_NAME_SUBMISSION_CONSENT_ENABLED = "submission_consent_enabled"

        /** The Discogs path's own dedicated
         *  Discogs egress-consent key. */
        private const val KEY_NAME_DISCOGS_EGRESS_CONSENT_ENABLED = "discogs_egress_consent_enabled"

        /** One-shot direct read of [egressConsentEnabled] — no live
         *  collecting scope needed, mirrors
         *  [LoudnessAcquisitionPreferenceStore.readAcquisitionEnabledOnce]'s
         *  own shape. Intended for the future `ScanGovernor` admission gate:
         *  a single suspend function wanting one fresh value. No
         *  call site yet. */
        suspend fun readEgressConsentEnabledOnce(context: Context): Boolean {
            val key = booleanPreferencesKey(KEY_NAME_EGRESS_CONSENT_ENABLED)
            return context.enrichmentPreferenceDataStore.data.first()[key] ?: false
        }

        /** One-shot direct read of [enrichmentEnabled] — same shape as
         *  [readEgressConsentEnabledOnce]. Intended for the future
         *  fingerprint-decode admission gate. No call site yet. */
        suspend fun readEnrichmentEnabledOnce(context: Context): Boolean {
            val key = booleanPreferencesKey(KEY_NAME_ENRICHMENT_ENABLED)
            return context.enrichmentPreferenceDataStore.data.first()[key] ?: false
        }

        /** Test-only teardown seam — clears every persisted key. Mirrors
         *  [LoudnessAcquisitionPreferenceStore.clearAllForTest]'s own
         *  Robolectric-survives-across-tests rationale. */
        suspend fun clearAllForTest(context: Context) {
            context.enrichmentPreferenceDataStore.edit { prefs -> prefs.clear() }
        }

        /** One-shot direct read of [submissionConsentEnabled] — same shape
         *  as [readEgressConsentEnabledOnce]/[readEnrichmentEnabledOnce].
         *  Race-free cross-instance persistence check: a fresh instance's
         *  `stateIn(Eagerly)` `.value` is not guaranteed to reflect a just-
         *  written value the instant the instance is constructed (DataStore
         *  dispatches its own disk I/O internally); this suspends until the
         *  real value is read. */
        suspend fun readSubmissionConsentEnabledOnce(context: Context): Boolean {
            val key = booleanPreferencesKey(KEY_NAME_SUBMISSION_CONSENT_ENABLED)
            return context.enrichmentPreferenceDataStore.data.first()[key] ?: false
        }

        /** One-shot direct read of [discogsEgressConsentEnabled] — same shape
         *  as [readEgressConsentEnabledOnce]. [DiscogsFetchWorker]'s own
         *  admission-time read. */
        suspend fun readDiscogsEgressConsentEnabledOnce(context: Context): Boolean {
            val key = booleanPreferencesKey(KEY_NAME_DISCOGS_EGRESS_CONSENT_ENABLED)
            return context.enrichmentPreferenceDataStore.data.first()[key] ?: false
        }
    }
}
