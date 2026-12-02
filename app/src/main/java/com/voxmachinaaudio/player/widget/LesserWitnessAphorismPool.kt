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

package com.voxmachinaaudio.player.widget

import android.content.SharedPreferences
import android.util.Log

/**
 * Aphorism pool and selection logic for the Lesser Witness widget.
 *
 * 27-entry pool. Carries the full canonical text for empty-state VoxAphorism display.
 *
 * Selection: picks a random entry from the 27-entry set, excluding the last-shown entry
 * (1-entry anti-repetition). Last-shown stored in SharedPreferences("vox_widget") under
 * key [KEY_LAST_APHORISM].
 *
 * The [VoxAphorism] Compose composable is unreachable from the RemoteViews surface
 * (registry.A1/A2/A3). The chrome form
 * `+ +  $text  + +` is applied directly as a TextView text value at the render site
 * in [LesserWitnessRemoteViewsBuilder.build] (~line 448). The exemption holds on RemoteViews.
 */
internal object LesserWitnessAphorismPool {

    private const val TAG = "LesserWitness"

    /** SharedPreferences key for anti-repetition tracking. Namespace: "vox_widget". */
    internal const val KEY_LAST_APHORISM = "vox.widget.last_aphorism"

    /**
     * The 27-entry aphorism pool.
     */
    internal val entries: List<String> = listOf(
        "the engine awaits your input",
        "silence is not absence",
        "the gears remember",
        "ready at the threshold",
        "quiescent. attentive.",             // intentional punctuation
        "the engine holds its breath",
        "the signal sleeps",
        "poised at rest",
        "omnia parata",
        "initio exspectatur",
        "the forge is cold, not dead",
        "waiting without impatience",
        "at rest, not retired",
        "the needle finds no groove",
        "current, not yet called",
        "the wheel rests between turns",
        "an ear with nothing to name",
        "the valve is shut, not sealed",
        "all memory, no motion",
        "the cog knows its next tooth",
        "potential, unspent",
        "memoriam servans",
        "the archive does not forget",
        "held, not halted",
        "sound-shaped silence",
        "the winding waits",
        "in potentia",
    )

    /**
     * Picks a random aphorism, excluding the last-shown entry (1-entry anti-repetition).
     * Writes the chosen entry to [prefs] so the next call can exclude it.
     *
     * @param prefs SharedPreferences("vox_widget") — caller is responsible for scoping.
     * @return The chosen aphorism text (without chrome form — caller wraps with `+ +  $text  + +`).
     */
    internal fun pick(prefs: SharedPreferences): String {
        val last = prefs.getString(KEY_LAST_APHORISM, null)
        val candidates = if (last != null && entries.size > 1) {
            entries.filter { it != last }
        } else {
            entries
        }
        val chosen = candidates.random()
        try {
            prefs.edit().putString(KEY_LAST_APHORISM, chosen).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Aphorism: failed to write last-aphorism pref", e)
        }
        Log.d(TAG, "Aphorism picked: \"$chosen\" (excluded: $last)")
        return chosen
    }
}
