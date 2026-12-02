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

import com.voxmachinaaudio.player.persistence.TemperedPreferenceStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The surface's mirror of the Benediction's toggle and notch: pure, no Android, no
 * coroutines, single-threaded by contract (the main thread, where the view model runs it). A sibling of
 * [PassageSliderMirror], with its seed rule.
 *
 * The mirror is the surface's source of truth and the engine's feed. [feed] receives the notch the engine is handed,
 * `enabled AND gateOpen ? notch : 0` ([TemperedPreferenceStore.effectiveNotch]). The gate ([commitGate]) is
 * the mirror's third input, fed from the normalization source in force; the Penitent term is NOT fed here (the policy is not a feed to
 * the engine's one field: the heretical lane applies it at its per-create read), and the gate never changes the stored
 * toggle or notch (I2).
 *
 * **The seed rule (the race this class exists to close).** The persisted pair arrives asynchronously. Until [seed] has
 * landed, a commit updates the mirror and is NOT fed: feeding then would hand the engine the sibling's unseeded default
 * and erase the persisted value. [seed] fills each value the listener has not already committed; it feeds the settled
 * value ONLY if a commit landed before it, since with no touch the engine already holds the stored pair, seeded by
 * `PlaybackService.onCreate`. After [seed], every commit feeds the value read from the mirror itself. A gate change that lands
 * before the seed is held the same way: it is fed once at the seed, with the settled pair.
 *
 * The notch is clamped to 1 … 10 on every path ([TemperedPreferenceStore.clampNotch]); the toggle owns off. The store
 * write is the caller's, after the commit.
 */
internal class TemperedSliderMirror(private val feed: (Int) -> Unit) {
    private val _enabled = MutableStateFlow(TemperedPreferenceStore.DEFAULT_ENABLED)
    private val _notch = MutableStateFlow(TemperedPreferenceStore.DEFAULT_NOTCH)

    /** The toggle (false = off). */
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    /** The remembered notch, 1 … 10; it survives the toggle. */
    val notch: StateFlow<Int> = _notch.asStateFlow()

    // The gate starts closed (the source's default is ReplayGain); the view model commits the engine's source in force synchronously at bind.
    private var gateOpen = false
    private var seeded = false
    private var enabledTouched = false
    private var notchTouched = false
    private var gateTouched = false

    /** What the engine is handed now: the notch while on and the gate is open, 0 otherwise. */
    val effectiveNotch: Int get() = TemperedPreferenceStore.effectiveNotch(_enabled.value, _notch.value, gateOpen)

    /**
     * Commit the gate ([TemperedPreferenceStore.gateOpen] of the source in force). Fed to the engine only once seeded, and only on a change.
     * Returns whether the gate changed (the caller applies a change at once, as a slider release is).
     */
    fun commitGate(open: Boolean): Boolean {
        if (open == gateOpen) return false
        gateTouched = true
        gateOpen = open
        if (seeded) feed(effectiveNotch)
        return true
    }

    /** Commit the toggle. Fed to the engine only once seeded. */
    fun commitEnabled(enabled: Boolean) {
        enabledTouched = true
        _enabled.value = enabled
        if (seeded) feed(effectiveNotch)
    }

    /** Commit the notch (clamped). Fed to the engine only once seeded. Returns the clamped value. */
    fun commitNotch(notch: Int): Int {
        val clamped = TemperedPreferenceStore.clampNotch(notch)
        notchTouched = true
        _notch.value = clamped
        if (seeded) feed(effectiveNotch)
        return clamped
    }

    /**
     * Land the persisted pair. A value the listener already committed is kept; the other is filled from the store, and
     * marks the mirror seeded. The settled value is fed once, and only if a commit or a gate change preceded the seed. A second call is
     * ignored.
     */
    fun seed(storedEnabled: Boolean, storedNotch: Int) {
        if (seeded) return
        if (!enabledTouched) _enabled.value = storedEnabled
        if (!notchTouched) _notch.value = TemperedPreferenceStore.clampNotch(storedNotch)
        seeded = true
        if (enabledTouched || notchTouched || gateTouched) feed(effectiveNotch)
    }
}
