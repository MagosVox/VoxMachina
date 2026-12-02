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

private val Context.quietSurfaceDataStore by preferencesDataStore(
    name = "quiet_surface_prefs",
)

/**
 * DataStore-backed persistence for the one-shot
 * "has the first-run concealed-interactions disclosure dialog been shown"
 * flag.
 *
 * **Single-boolean DataStore idiom, mirroring [LoudnessAcquisitionPreferenceStore]'s
 * own shape** (the same
 * DataStore-per-small-feature idiom the codebase already uses for
 * [LogicalViewPreferenceStore]/[ConvolverConfigStore]/[EqConfigStore]-style
 * single/small preference surfaces). Own DataStore file (`quiet_surface_prefs`)
 * — deliberately NOT sharing the loudness store's file; this is an unrelated
 * feature and the two persisted flags must never be able to collide on a key
 * name or a shared file schema.
 *
 * [seen] is a plain, install-scoped, **never-reset** disclosure flag — a
 * one-time ceremony, not a standing user setting. There is deliberately no
 * revoke/reset method: once the invitation has been shown and dismissed, it
 * does not reappear for the life of the install (strict once-per-install,
 * matching the loudness consent store's own
 * never-reset [LoudnessAcquisitionPreferenceStore.consentAcknowledged] posture).
 *
 * [markSeen] is idempotent by construction — writing `true` when the stored
 * value is already `true` observably changes nothing (same boolean, same
 * DataStore entry, no side channel).
 */
class QuietSurfacePreferenceStore(
    private val context: Context,
    scope: CoroutineScope,
) {
    private val keySeen = booleanPreferencesKey(KEY_NAME_SEEN)

    /** True once the first-run disclosure dialog has been shown and
     *  explicitly dismissed at least once. Defaults to false for a fresh
     *  install. Never reset by this store (class KDoc). */
    val seen: StateFlow<Boolean> = context.quietSurfaceDataStore.data
        .map { prefs -> prefs[keySeen] ?: false }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /**
     * Flips `true` on the FIRST real emission of the underlying DataStore
     * flow — i.e. once the async disk read has actually landed at least
     * once. Seeded `false`.
     *
     * **Why this exists:** [seen] is `stateIn(scope, Eagerly, false)` — its
     * `.value` is seeded `false` at construction and only asynchronously
     * catches up once the disk read resolves. On a cold, second-or-later
     * launch by a RETURNING listener who already dismissed the dialog
     * (`quiet_surface_seen == true` on disk), a caller that consults
     * `seen.value` before that first emission lands reads a STALE `false` —
     * indistinguishable from a genuine fresh install. A trigger gated only
     * on `!seen` can therefore re-fire for someone who already saw it,
     * if something (e.g. a widget deep-link auto-reconnecting a session)
     * races ahead of the DataStore read. The fix is NOT to guess at a
     * beat/delay long enough to "usually" outlast the read — it is to gate
     * the trigger on this explicit hydration signal and never consult
     * [seen] before it flips true. This flag is purely additive: [seen]'s
     * own contract is unchanged.
     *
     * **Closure is by timing margin, not by construction.**
     *  [seenHydrated] and [seen] are two
     * INDEPENDENT `StateFlow`s with no atomic-update guarantee between
     * them — a caller collecting both can observe a split-frame window
     * where [seenHydrated] has already flipped `true` for one recomposition
     * while [seen]'s own catch-up from the same underlying disk read has
     * not yet landed (`seen` still stale `false`). This window is real, but
     * it is absorbed, not eliminated: `QuietSurfaceTriggerHost`'s
     * `LaunchedEffect` keys on `seen` itself, so a lagging `seen` catch-up
     * cancels an incorrectly-started beat — and does so from far inside the
     * beat's 1400ms margin (`QUIET_SURFACE_BEAT_MS`), since both flows are
     * backed by the same DataStore read and land within microseconds of
     * each other in practice. Only a main-thread stall exceeding that
     * margin — itself ANR-class, a far worse failure already — could widen
     * the split-frame window enough to bite. The
     * margin, not a tri-state redesign, is the correct closure for this
     * case.
     */
    val seenHydrated: StateFlow<Boolean> = context.quietSurfaceDataStore.data
        .map { true }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /**
     * Record that the disclosure dialog has been shown and dismissed.
     * Idempotent — safe to call even if already `true` (class KDoc). There is
     * intentionally no corresponding "unmark"/reset method; this is a one-way
     * one-shot flag for the life of the install.
     */
    suspend fun markSeen() {
        context.quietSurfaceDataStore.edit { prefs ->
            prefs[keySeen] = true
        }
    }

    companion object {
        private const val KEY_NAME_SEEN = "quiet_surface_seen"

        /**
         * Test-only teardown seam — clears the persisted key. `preferencesDataStore`
         * is a `Context`-scoped singleton delegate: under Robolectric, the
         * underlying file persists across `@Test` methods within the same
         * class run, so a suite asserting on the DEFAULT value must reset
         * explicitly in `@Before`/`@After` or an earlier test's write leaks
         * into a later one's "defaults" assertion. Mirrors
         * [LoudnessAcquisitionPreferenceStore.clearAllForTest]'s own
         * test-isolation convention.
         */
        suspend fun clearAllForTest(context: Context) {
            context.quietSurfaceDataStore.edit { prefs -> prefs.clear() }
        }

        /**
         * One-shot direct read of the persisted `seen` flag — no
         * [StateFlow]/[CoroutineScope] construction needed (unlike the
         * instance-level [seen], which requires a live collecting scope
         * before `.value` reflects the persisted state — a freshly
         * constructed `stateIn(..., Eagerly, initial)` seeds `.value` with
         * `initial` and only asynchronously catches up). Mirrors
         * [LoudnessAcquisitionPreferenceStore.readAcquisitionEnabledOnce]'s
         * own no-live-scope-needed shape; intended for any caller wanting a
         * single fresh value with no ongoing subscription (e.g. verifying a
         * "survives a re-read" claim without racing a second `stateIn`).
         */
        suspend fun readSeenOnce(context: Context): Boolean {
            val key = booleanPreferencesKey(KEY_NAME_SEEN)
            return context.quietSurfaceDataStore.data.first()[key] ?: false
        }
    }
}
