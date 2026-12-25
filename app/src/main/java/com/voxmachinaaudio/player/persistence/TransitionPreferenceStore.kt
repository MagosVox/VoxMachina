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
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.voxmachinaaudio.player.engine.session.PassageConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private val Context.transitionPreferenceDataStore by preferencesDataStore(
    name = "transition_preference",
)

/**
 * DataStore-backed persistence for the two Passage lengths.
 *
 * **Two independent whole-second values, in the shape of [LoudnessAcquisitionPreferenceStore]**
 * (the same DataStore-per-feature idiom, instance `StateFlow`s plus
 * companion one-shot readers for the process-start seed).
 *
 * - [transitionSeconds] - the natural crossfade length L, 0-[MAX_TRANSITION_SECONDS]. **Default 0**
 *   ("Seamless"): nothing is built for the fade and nothing changes from today.
 * - [skipSeconds] - the skip crossfade length S, 0-[MAX_SKIP_SECONDS]. **Default 0**, likewise.
 *
 * The two are independent in storage and in meaning. Neither is consulted off Wide and Heretical: the
 * USB session's eligibility test ([com.voxmachinaaudio.player.engine.session.PassageEligibility]) reads the
 * session's policy before it reads either length. This store only remembers what the listener chose.
 *
 * **Out-of-range values are clamped on read** (a stale, hand-edited or future-version file never
 * yields a length the mixer was not built for); an absent key reads as the default 0. Storage is
 * dumb and the UI composes, the posture of [LoudnessAcquisitionPreferenceStore].
 *
 * Seeded into the engine at the next process's `PlaybackService.onCreate` through
 * [readTransitionSecondsOnce] / [readSkipSecondsOnce], BEFORE the first session builds, beside the
 * normalization seeds. The engine republishes the Passage config on a change
 * ([com.voxmachinaaudio.player.engine.PlaybackEngine.setPassageSliders]). The settings surface (Transition Policy)
 * writes both lengths here through the view model's slider mirror, in the same gesture as the engine.
 */
class TransitionPreferenceStore(
    private val context: Context,
    scope: CoroutineScope,
) {
    private val keyTransitionSeconds = intPreferencesKey(KEY_NAME_TRANSITION_SECONDS)
    private val keySkipSeconds = intPreferencesKey(KEY_NAME_SKIP_SECONDS)

    /** Natural crossfade length L in whole seconds, clamped to 0-[MAX_TRANSITION_SECONDS]. Default 0. */
    val transitionSeconds: StateFlow<Int> = context.transitionPreferenceDataStore.data
        .map { prefs -> clampTransitionSeconds(prefs[keyTransitionSeconds]) }
        .stateIn(scope, SharingStarted.Eagerly, DEFAULT_SECONDS)

    /** Skip crossfade length S in whole seconds, clamped to 0-[MAX_SKIP_SECONDS]. Default 0. */
    val skipSeconds: StateFlow<Int> = context.transitionPreferenceDataStore.data
        .map { prefs -> clampSkipSeconds(prefs[keySkipSeconds]) }
        .stateIn(scope, SharingStarted.Eagerly, DEFAULT_SECONDS)

    /** Persist the natural crossfade length. Read back clamped to 0-[MAX_TRANSITION_SECONDS]. */
    suspend fun setTransitionSeconds(seconds: Int) {
        context.transitionPreferenceDataStore.edit { prefs ->
            prefs[keyTransitionSeconds] = seconds
        }
    }

    /** Persist the skip crossfade length. Read back clamped to 0-[MAX_SKIP_SECONDS]. */
    suspend fun setSkipSeconds(seconds: Int) {
        context.transitionPreferenceDataStore.edit { prefs ->
            prefs[keySkipSeconds] = seconds
        }
    }

    companion object {
        /** The natural crossfade's ceiling, whole seconds; defined once, in [PassageConfig]. */
        const val MAX_TRANSITION_SECONDS = PassageConfig.MAX_TRANSITION_SECONDS

        /** The skip crossfade's ceiling, whole seconds; defined once, in [PassageConfig]. */
        const val MAX_SKIP_SECONDS = PassageConfig.MAX_SKIP_SECONDS

        /** Both lengths default to 0: "Seamless", today's behaviour. */
        const val DEFAULT_SECONDS = 0

        // Key-name literals hoisted to one derivation point, as in LoudnessAcquisitionPreferenceStore:
        // the instance keys and the one-shot readers below both reference these.
        private const val KEY_NAME_TRANSITION_SECONDS = "transition_seconds"
        private const val KEY_NAME_SKIP_SECONDS = "skip_seconds"

        /** Clamp a stored or supplied natural length to 0-[MAX_TRANSITION_SECONDS]; null (absent) is the default. */
        fun clampTransitionSeconds(stored: Int?): Int =
            (stored ?: DEFAULT_SECONDS).coerceIn(0, MAX_TRANSITION_SECONDS)

        /** Clamp a stored or supplied skip length to 0-[MAX_SKIP_SECONDS]; null (absent) is the default. */
        fun clampSkipSeconds(stored: Int?): Int =
            (stored ?: DEFAULT_SECONDS).coerceIn(0, MAX_SKIP_SECONDS)

        /**
         * One-shot direct read of the persisted natural length - no [StateFlow]/[CoroutineScope]
         * construction needed. Intended for `PlaybackService.onCreate`'s synchronous seed, the same
         * shape as [LoudnessAcquisitionPreferenceStore.readNormalizationSourceOnce].
         */
        suspend fun readTransitionSecondsOnce(context: Context): Int {
            val key = intPreferencesKey(KEY_NAME_TRANSITION_SECONDS)
            return clampTransitionSeconds(context.transitionPreferenceDataStore.data.first()[key])
        }

        /** One-shot direct read of the persisted skip length; sibling of [readTransitionSecondsOnce]. */
        suspend fun readSkipSecondsOnce(context: Context): Int {
            val key = intPreferencesKey(KEY_NAME_SKIP_SECONDS)
            return clampSkipSeconds(context.transitionPreferenceDataStore.data.first()[key])
        }

        /**
         * Test-only teardown seam - clears every persisted key. Mirrors
         * [LoudnessAcquisitionPreferenceStore.clearAllForTest]: the `preferencesDataStore` delegate is
         * a `Context`-scoped singleton, so a suite asserting on defaults must reset explicitly.
         */
        suspend fun clearAllForTest(context: Context) {
            context.transitionPreferenceDataStore.edit { prefs -> prefs.clear() }
        }
    }
}
