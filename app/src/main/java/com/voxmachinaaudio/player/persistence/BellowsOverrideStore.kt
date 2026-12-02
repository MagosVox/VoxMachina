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
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore

/**
 * RETIRED: the Bellows forced PCM sample rate no longer exists as a setting.
 * This file survives only as the [AnnexPinRetirementSweep]'s reader - the DataStore file the pins were kept in
 * and the shape of their keys (`bellows_rate:VID:PID`, an Int in Hz) - and is deleted, with the sweep, in a later
 * release. Nothing else may reference it.
 */
private val Context.bellowsOverrideStore: DataStore<Preferences> by preferencesDataStore(
    name = "bellows_overrides",
)

/** The retired Bellows DataStore, for the sweep alone. */
internal fun retiredBellowsPinStore(context: Context): DataStore<Preferences> = context.bellowsOverrideStore

/** Every Bellows pin key starts with this; the rest is `VID:PID`. */
internal const val BELLOWS_PIN_KEY_PREFIX = "bellows_rate:"

/** A stored Bellows value is a live pin when it is a positive rate in Hz (the retired store's own decode). */
internal fun isBellowsPinValue(raw: Any?): Boolean = raw is Int && raw > 0
