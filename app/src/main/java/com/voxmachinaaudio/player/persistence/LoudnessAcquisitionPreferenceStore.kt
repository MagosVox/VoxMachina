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
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private val Context.loudnessAcquisitionDataStore by preferencesDataStore(
    name = "loudness_acquisition_preference",
)

/**
 * DataStore-backed persistence for the Loudness Normalization activation
 * model.
 *
 * **Three independent booleans, mirroring [LogicalViewPreferenceStore]'s own
 * shape** (the same DataStore-per-feature idiom the
 * codebase already uses for a small persisted-preference surface with no
 * library-scale row count, e.g. [ConvolverConfigStore]/[EqConfigStore]).
 *
 * - [acquisitionEnabled] — the visible-state + kill-switch. **Default
 *   OFF** (acquisition is opt-in: it eats battery, so
 *   it never runs unbidden). Normally first flipped ON by the consent
 *   dialog's Accept action; standing here afterward as the Library
 *   Management toggle + later kill-switch. Disabling it after measurement
 *   freezes coverage but leaves leveling running on store + tag-bootstrap +
 *   safe-duck (after consent, the switches are independent).
 * - [fullSpeedEnabled] — the politeness-off/safety-on accelerator.
 *   Independent of [acquisitionEnabled] in storage (a listener could in
 *   principle flip it while acquisition is off — the toggle's own enablement
 *   in the UI is gated on [acquisitionEnabled] being true, but this store
 *   does not enforce that coupling itself; it is a UI-layer concern, same
 *   posture as [LogicalViewPreferenceStore]'s own "storage is dumb, UI
 *   composes" split).
 * - [consentAcknowledged] — the one-time consent gate. Once true, no
 *   further consent dialog fires on subsequent LN toggle flips; the first flip
 *   presents one consent dialog (Accept: acquisition
 *   enabled + LN active immediately). Never reset by this store — there is
 *   no "revoke consent" surface; a listener who disables
 *   [acquisitionEnabled] and re-enables it later does not see the dialog
 *   again, since there is no gate on scan COMPLETION (the
 *   dialog is a first-flip ceremony, not a standing condition).
 * - [normalizationSource] — the FOURTH key, the process-restart cure.
 *    [com.voxmachinaaudio.player.engine.gain.GainController.normalizationSource]
 *   is in-memory only — a process death silently reverts application to
 *   REPLAYGAIN while the persisted [acquisitionEnabled] preference keeps the
 *   battery-costing scanner running, an incoherent state no listener chose
 *   (leveling silently turns off after reboot while
 *   acquisition keeps spending battery). Persisted here as the selector's
 *   own enum name string; written by the SAME sibling-flip writer that calls
 *   [com.voxmachinaaudio.player.engine.gain.GainController.setNormalizationSource]
 *   ([com.voxmachinaaudio.player.ui.viewmodel.SettingsViewModel.setNormalizationSource]),
 *   re-applied at the NEXT process's `PlaybackService.onCreate` — BEFORE the
 *   first session build/`computeLinearGain` call — via [readNormalizationSourceOnce].
 *   A legacy install with no key (or a fresh install that
 *   has never flipped either toggle) resolves to
 *   [NormalizationSource.REPLAYGAIN] — the SAME default
 *   [com.voxmachinaaudio.player.engine.gain.GainController]'s own
 *   in-memory field already carries, so this persistence changes NOTHING for a
 *   listener who never touched the LN/RG toggles. Both-on remains impossible
 *   by construction — a single persisted enum string can only ever name one
 *   value, mirroring the in-memory selector's own single-`MutableStateFlow`
 *   exclusivity.
 * - [setRgSink]/[readRgSinkOnce] — the FIFTH key.
 *   The [com.voxmachinaaudio.player.engine.gain.RgSink] selector
 *   (DISABLED/DIGITAL/HARDWARE — which sink carries normalization) is likewise
 *   in-memory only and defaults to DIGITAL every process; its own restart cure,
 *   sibling to the fourth key. Persisted and re-applied together with
 *   [normalizationSource] at the same `PlaybackService.onCreate` seam so the
 *   (sink, source) PAIR rehydrates coherently — the defect this closes was
 *   precisely the pair splitting (source remembered, sink forgotten). Legacy
 *   default DIGITAL = the in-memory field's own default (no-op for the
 *   untouched cohort). Orthogonal to the sink's live-transition resync:
 *   persistence and live-resync are separate concerns on
 *   the one field.
 */
class LoudnessAcquisitionPreferenceStore(
    private val context: Context,
    scope: CoroutineScope,
) {
    private val keyAcquisitionEnabled = booleanPreferencesKey(KEY_NAME_ACQUISITION_ENABLED)
    private val keyFullSpeedEnabled = booleanPreferencesKey(KEY_NAME_FULL_SPEED_ENABLED)
    private val keyConsentAcknowledged = booleanPreferencesKey(KEY_NAME_CONSENT_ACKNOWLEDGED)
    private val keyNormalizationSource = stringPreferencesKey(KEY_NAME_NORMALIZATION_SOURCE)
    private val keyRgSink = stringPreferencesKey(KEY_NAME_RG_SINK)

    /** Acquisition enable — default OFF (opt-in). */
    val acquisitionEnabled: StateFlow<Boolean> = context.loudnessAcquisitionDataStore.data
        .map { prefs -> prefs[keyAcquisitionEnabled] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** §9.3 full-speed toggle — default OFF (politeness gates apply unless
     *  explicitly lifted by listener choice). */
    val fullSpeedEnabled: StateFlow<Boolean> = context.loudnessAcquisitionDataStore.data
        .map { prefs -> prefs[keyFullSpeedEnabled] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** §6.7 one-time consent gate — true once the listener has accepted the
     *  consent dialog at least once. Never reset (class KDoc). */
    val consentAcknowledged: StateFlow<Boolean> = context.loudnessAcquisitionDataStore.data
        .map { prefs -> prefs[keyConsentAcknowledged] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** Live-mirrored persisted [NormalizationSource] — see class KDoc's
     *  fourth-key section. Defaults to [NormalizationSource.REPLAYGAIN] for
     *  a legacy/never-flipped install — the identical default
     *  [com.voxmachinaaudio.player.engine.gain.GainController]'s own
     *  in-memory field carries. */
    val normalizationSource: StateFlow<NormalizationSource> = context.loudnessAcquisitionDataStore.data
        .map { prefs -> parseNormalizationSource(prefs[keyNormalizationSource]) }
        .stateIn(scope, SharingStarted.Eagerly, NormalizationSource.REPLAYGAIN)

    /**
     * Persist the acquisition enable/disable state (§9.1). Does NOT touch
     * [consentAcknowledged] — a listener re-disabling/re-enabling after
     * having already consented once does not need to re-consent (class
     * KDoc).
     */
    suspend fun setAcquisitionEnabled(enabled: Boolean) {
        context.loudnessAcquisitionDataStore.edit { prefs ->
            prefs[keyAcquisitionEnabled] = enabled
        }
    }

    /** Persist the full-speed toggle state (§9.3). */
    suspend fun setFullSpeedEnabled(enabled: Boolean) {
        context.loudnessAcquisitionDataStore.edit { prefs ->
            prefs[keyFullSpeedEnabled] = enabled
        }
    }

    /**
     * Persist the active [NormalizationSource] (class
     * KDoc's fourth-key section). Called by the SAME sibling-flip writer
     * that calls [com.voxmachinaaudio.player.engine.gain.GainController.setNormalizationSource]
     * ([com.voxmachinaaudio.player.ui.viewmodel.SettingsViewModel.setNormalizationSource]),
     * in the same gesture — the in-memory selector and the persisted mirror
     * are written together so they can never observably diverge within a
     * live process (only across a process boundary, where [readNormalizationSourceOnce]
     * re-applies the persisted value before any session builds).
     */
    suspend fun setNormalizationSource(source: NormalizationSource) {
        context.loudnessAcquisitionDataStore.edit { prefs ->
            prefs[keyNormalizationSource] = source.name
        }
    }

    /**
     * Persist the active [RgSink] (the
     * process-restart cure for the sink selector, sibling to
     * [setNormalizationSource]'s own). [com.voxmachinaaudio.player.engine.gain.GainController.rgSink]
     * is in-memory only and defaults to [RgSink.DIGITAL] on every fresh
     * process; without this persistence a process death silently resets the
     * sink to DIGITAL, orphaning a persisted [NormalizationSource.LOUDNESS]
     * onto a sink the listener never chose (worst case: a DVC-off listener,
     * whose only route to Loudness Normalization is the HARDWARE sink, loses
     * it entirely across restart — both LN toggles read OFF and no gain
     * applies). Written by the SAME single-writer gesture that calls
     * [com.voxmachinaaudio.player.engine.gain.GainController.setRgSink]
     * ([com.voxmachinaaudio.player.ui.viewmodel.SettingsViewModel.setRgSink]),
     * in the same gesture — the in-memory selector and the persisted mirror
     * are written together so they can never observably diverge within a live
     * process (only across a process boundary, where [readRgSinkOnce] re-applies
     * the persisted value before any session builds). Persisted as the enum's
     * own name string, exactly as [setNormalizationSource] does.
     *
     * **"Written together" scope.** This
     * describes the SINK's own two representations — its in-memory
     * [com.voxmachinaaudio.player.engine.gain.GainController] field and this
     * persisted mirror — which cannot diverge within a live process (`_rgSink`
     * is set synchronously before this async persist is even launched). It does
     * NOT claim write-atomicity of the (sink, source) PAIR: a composed toggle
     * fires two independent `viewModelScope.launch` persists, so a process death
     * between them can leave one half written and the other not. That torn state
     * is nonetheless SAFE — every reachable `(rgSink × normalizationSource)`
     * combination is gain-coherent because `normalizationSource == NONE`
     * universally zeroes gain regardless of sink (verified by
     * enumeration). The pair's cross-restart coherence rests on that
     * combinatorial safety, not on atomic co-persistence.
     */
    suspend fun setRgSink(sink: RgSink) {
        context.loudnessAcquisitionDataStore.edit { prefs ->
            prefs[keyRgSink] = sink.name
        }
    }

    /**
     * Record consent acceptance AND enable acquisition in one atomic write —
     * the §6.7 consent dialog's Accept action ("Accept → acquisition enabled
     * + LN active immediately"). A single DataStore transaction so a process
     * death between the two writes can never leave consent recorded but
     * acquisition still off (or vice versa).
     */
    suspend fun acceptConsentAndEnableAcquisition() {
        context.loudnessAcquisitionDataStore.edit { prefs ->
            prefs[keyConsentAcknowledged] = true
            prefs[keyAcquisitionEnabled] = true
        }
    }

    companion object {
        // DataStore key name literals
        // hoisted to a single derivation point. These four strings would otherwise be
        // duplicated between the instance-level
        // `booleanPreferencesKey(...)`/`stringPreferencesKey(...)` calls
        // above and the companion object's one-shot readers below — a
        // future rename of one site without the other would silently split
        // the store in two (the renamed site would read/write a DIFFERENT
        // DataStore entry, degrading to that key's default forever). Every
        // `*PreferencesKey(...)` call in this class references one of
        // these constants.
        private const val KEY_NAME_ACQUISITION_ENABLED = "acquisition_enabled"
        private const val KEY_NAME_FULL_SPEED_ENABLED = "full_speed_enabled"
        private const val KEY_NAME_CONSENT_ACKNOWLEDGED = "consent_acknowledged"
        private const val KEY_NAME_NORMALIZATION_SOURCE = "normalization_source"
        private const val KEY_NAME_RG_SINK = "rg_sink"

        /**
         * One-shot direct read of the §9.3 full-speed preference — no
         * [StateFlow]/[CoroutineScope] construction needed (unlike the
         * instance-level [fullSpeedEnabled], which requires a live collecting
         * scope before `.value` reflects the persisted state). Intended for
         * exactly the [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorker.doWork]
         * shape: a single suspend function already running inside a
         * coroutine, wanting one fresh value with no ongoing subscription.
         */
        suspend fun readFullSpeedEnabledOnce(context: Context): Boolean {
            val key = booleanPreferencesKey(KEY_NAME_FULL_SPEED_ENABLED)
            return context.loudnessAcquisitionDataStore.data.first()[key] ?: false
        }

        /**
         * One-shot direct read of the acquisition-enabled preference —
         * same no-live-scope-needed shape as [readFullSpeedEnabledOnce].
         * Authoritative disable:
         *  [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorker.doWork]
         * reads this fresh at every pass-start so a pass honors the LIVE
         * enable state directly, rather than relying entirely on WorkManager
         * cancellation timing (see [com.voxmachinaaudio.player.data.loudness.scan.BackfillPass.run]'s
         * `acquisitionEnabled` parameter KDoc for the raced-continuation leak
         * this closes).
         */
        suspend fun readAcquisitionEnabledOnce(context: Context): Boolean {
            val key = booleanPreferencesKey(KEY_NAME_ACQUISITION_ENABLED)
            return context.loudnessAcquisitionDataStore.data.first()[key] ?: false
        }

        /**
         * One-shot direct read of the persisted [NormalizationSource] —
         * The process-restart cure's own re-application
         * seam. Intended for [com.voxmachinaaudio.player.service.PlaybackService.onCreate]:
         * a single suspend read, BEFORE any session can build/call
         * `computeLinearGain`, that seeds [com.voxmachinaaudio.player.engine.gain.GainController.setNormalizationSource]
         * for the new process. Same no-live-scope-needed shape as
         * [readFullSpeedEnabledOnce].
         */
        suspend fun readNormalizationSourceOnce(context: Context): NormalizationSource {
            val key = stringPreferencesKey(KEY_NAME_NORMALIZATION_SOURCE)
            return parseNormalizationSource(context.loudnessAcquisitionDataStore.data.first()[key])
        }

        /**
         * One-shot direct read of the persisted [RgSink] —
         * the sink selector's process-restart re-application
         * seam. Intended for [com.voxmachinaaudio.player.service.PlaybackService.onCreate]:
         * a single suspend read, BEFORE any session can build / call
         * `computeLinearGain` / dispatch the first HVC `SET_CUR`, that seeds
         * [com.voxmachinaaudio.player.engine.gain.GainController.setRgSink]
         * for the new process. Same no-live-scope-needed shape as
         * [readNormalizationSourceOnce]; sited beside its sibling seed so the
         * (sink, source) pair rehydrates coherently.
         */
        suspend fun readRgSinkOnce(context: Context): RgSink {
            val key = stringPreferencesKey(KEY_NAME_RG_SINK)
            return parseRgSink(context.loudnessAcquisitionDataStore.data.first()[key])
        }

        /** Side-effect-free parse — an unrecognized/absent/corrupted stored
         *  name degrades to [RgSink.DIGITAL] (the same default
         *  [com.voxmachinaaudio.player.engine.gain.GainController]'s own
         *  in-memory `_rgSink` field already carries, so a legacy/never-flipped
         *  install is a structural no-op), never a throw. Mirrors
         *  [parseNormalizationSource] exactly. */
        private fun parseRgSink(stored: String?): RgSink =
            stored?.let { name ->
                try {
                    RgSink.valueOf(name)
                } catch (_: IllegalArgumentException) {
                    null
                }
            } ?: RgSink.DIGITAL

        /** Side-effect-free parse — an unrecognized/absent/corrupted stored
         *  name degrades to [NormalizationSource.REPLAYGAIN] (the legacy
         *  default, class KDoc), never a throw. Shared by the instance-level
         *  [normalizationSource] StateFlow and [readNormalizationSourceOnce]
         *  so both read paths resolve identically. */
        private fun parseNormalizationSource(stored: String?): NormalizationSource =
            stored?.let { name ->
                try {
                    NormalizationSource.valueOf(name)
                } catch (_: IllegalArgumentException) {
                    null
                }
            } ?: NormalizationSource.REPLAYGAIN

        /**
         * Test-only teardown seam — clears every persisted key. `preferencesDataStore`
         * is a `Context`-scoped singleton delegate: under Robolectric, the
         * underlying file persists across `@Test` methods within the same
         * class run (Robolectric does not wipe app-private storage between
         * methods by default), so a suite asserting on DEFAULT values must
         * reset explicitly in `@Before`/`@After` or an earlier test's write
         * leaks into a later one's "defaults" assertion. Mirrors
         * [com.voxmachinaaudio.player.data.db.AppDatabase.resetForTest]'s
         * own "test-only teardown seam" naming convention.
         */
        suspend fun clearAllForTest(context: Context) {
            context.loudnessAcquisitionDataStore.edit { prefs -> prefs.clear() }
        }
    }
}
