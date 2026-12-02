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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.persistence.TransitionPreferenceStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The settings surface's mirror of the two crossfade lengths: pure, no Android,
 * no coroutines, single-threaded by contract (the main thread, where the view model runs it).
 *
 * The mirror is the surface's source of truth and the engine's feed. [feed] receives `(transition, skip)` in
 * whole seconds and is the engine's `setPassageSliders`.
 *
 * **The seed rule (the race this class exists to close).** The persisted values arrive asynchronously. Until
 * [seed] has landed, a commit updates the mirror and is NOT fed to the engine: feeding then would hand the
 * engine the sibling's unseeded 0 and erase its persisted value. [seed] fills each value the listener has not
 * already committed. It feeds the settled pair ONLY if a commit landed before it (either value touched): with no
 * touch the engine already holds the stored pair, seeded by `PlaybackService.onCreate`, so a feed would be
 * redundant (and may reach an engine whose bridge is not yet built). After [seed], every commit feeds
 * `(transition, skip)` read from the mirror itself, never from a flow's lagging `.value`.
 *
 * Values are clamped with the store's clamps, so the mirror, the engine and the store agree on the range.
 * The store write is the caller's, after the commit.
 */
internal class PassageSliderMirror(private val feed: (Int, Int) -> Unit) {
    private val _transition = MutableStateFlow(TransitionPreferenceStore.DEFAULT_SECONDS)
    private val _skip = MutableStateFlow(TransitionPreferenceStore.DEFAULT_SECONDS)

    /** Transition length L in whole seconds (0 = Seamless). */
    val transition: StateFlow<Int> = _transition.asStateFlow()

    /** Skip length S in whole seconds (0 = Seamless). */
    val skip: StateFlow<Int> = _skip.asStateFlow()

    private var seeded = false
    private var transitionTouched = false
    private var skipTouched = false

    /** Commit the transition length (clamped). Fed to the engine only once seeded. Returns the clamped value. */
    fun commitTransition(seconds: Int): Int {
        val clamped = TransitionPreferenceStore.clampTransitionSeconds(seconds)
        transitionTouched = true
        _transition.value = clamped
        if (seeded) feed(_transition.value, _skip.value)
        return clamped
    }

    /** Commit the skip length (clamped). Fed to the engine only once seeded. Returns the clamped value. */
    fun commitSkip(seconds: Int): Int {
        val clamped = TransitionPreferenceStore.clampSkipSeconds(seconds)
        skipTouched = true
        _skip.value = clamped
        if (seeded) feed(_transition.value, _skip.value)
        return clamped
    }

    /**
     * Land the persisted pair. A value the listener already committed is kept; the other is filled from the
     * store (clamped), and marks the mirror seeded. The settled pair is fed once, and only if a commit preceded the seed;
     * otherwise nothing is fed. A second call is ignored.
     */
    fun seed(storedTransition: Int, storedSkip: Int) {
        if (seeded) return
        if (!transitionTouched) _transition.value = TransitionPreferenceStore.clampTransitionSeconds(storedTransition)
        if (!skipTouched) _skip.value = TransitionPreferenceStore.clampSkipSeconds(storedSkip)
        seeded = true
        if (transitionTouched || skipTouched) feed(_transition.value, _skip.value)
    }
}
