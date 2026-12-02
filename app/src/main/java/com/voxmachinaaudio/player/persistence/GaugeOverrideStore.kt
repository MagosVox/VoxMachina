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
 * RETIRED: the Vernier Gauge forced bit depth no longer exists as a setting.
 * This file survives only as the [AnnexPinRetirementSweep]'s reader - the DataStore file the pins were kept in
 * and the shape of their keys (`gauge_depth:VID:PID`, an Int of 16, 24 or 32) - and is deleted, with the sweep,
 * in a later release. Nothing else may reference it.
 */
private val Context.gaugeOverrideStore: DataStore<Preferences> by preferencesDataStore(
    name = "gauge_overrides",
)

/** The retired Gauge DataStore, for the sweep alone. */
internal fun retiredGaugePinStore(context: Context): DataStore<Preferences> = context.gaugeOverrideStore

/** Every Gauge pin key starts with this; the rest is `VID:PID`. */
internal const val GAUGE_PIN_KEY_PREFIX = "gauge_depth:"

/** A stored Gauge value is a live pin when it is a recognised bit depth (the retired store's own decode). */
internal fun isGaugePinValue(raw: Any?): Boolean = raw is Int && raw in setOf(16, 24, 32)
