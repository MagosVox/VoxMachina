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
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import kotlinx.coroutines.flow.first

/**
 * The one-time sweep of the retired Bellows and Vernier Gauge pins: the stored values are dropped, with a notice.
 *
 * The pins lived in two DataStore files and the listener's notice lives in a third (the playback-state store), so
 * no single edit can do it all. The ORDER is the safety:
 *
 *  1. **Raise the notice first** ([PlaybackStateStore.raisePinsRetiredNotice]): an idempotent entry carrying the
 *     cause and the UNION of the pins found, never overwritten downward by a later partial run. If this write
 *     fails nothing is removed.
 *  2. **Then remove the keys** from each retired store.
 *  3. **Re-run until both stores are empty.** [run] is called at every service start. It re-raises the cause only
 *     while the separate acknowledged marker is absent (the marker is written in the same edit that clears the
 *     shown cause), and removes that marker once both stores are empty.
 *
 * A crash at any point leaves either the notice raised with keys still present (re-swept; not shown again once
 * acknowledged) or both done. It never leaves the keys gone and the listener untold.
 *
 * This class is the one permitted reference to the retired stores (a CI-5 exemption) and is deleted in a later
 * release. The stores are injected as plain DataStores so the order is provable on the JVM with a failure-injecting
 * fake.
 */
class AnnexPinRetirementSweep(
    private val bellowsStore: DataStore<Preferences>,
    private val gaugeStore: DataStore<Preferences>,
    private val stateStore: PlaybackStateStore,
) {
    companion object {
        private const val TAG = "AnnexPinSweep"

        /** The record tags the sweep writes (`"<tag>:VID:PID:VALUE"`); the pins-retired notice reads the same pair. */
        const val BELLOWS_RECORD_TAG = "bellows"
        const val GAUGE_RECORD_TAG = "gauge"

        /** Bounds the re-run: a store that will not empty is left to the next start rather than spun on. */
        private const val MAX_PASSES = 3

        /** The sweep over the app's real retired stores. */
        fun forContext(context: Context, stateStore: PlaybackStateStore): AnnexPinRetirementSweep =
            AnnexPinRetirementSweep(retiredBellowsPinStore(context), retiredGaugePinStore(context), stateStore)
    }

    /**
     * Runs the sweep. Never throws (cancellation aside): a failed edit is logged and the next start re-runs the
     * sweep, which is safe at any point by the order above.
     */
    suspend fun run() {
        try {
            var pass = 0
            while (pass < MAX_PASSES) {
                pass++
                val bellows = readPins(bellowsStore, BELLOWS_PIN_KEY_PREFIX, BELLOWS_RECORD_TAG, ::isBellowsPinValue)
                val gauge = readPins(gaugeStore, GAUGE_PIN_KEY_PREFIX, GAUGE_RECORD_TAG, ::isGaugePinValue)
                if (bellows.keyNames.isEmpty() && gauge.keyNames.isEmpty()) break

                // 1. The notice first. Only a live pin earns it (a corrupt value was never in force).
                val records = bellows.records + gauge.records
                if (records.isNotEmpty()) stateStore.raisePinsRetiredNotice(records)

                // 2. Then the keys, each store in its own edit.
                removeKeys(bellowsStore, bellows.keyNames)
                removeKeys(gaugeStore, gauge.keyNames)
            }
            // 3. Both empty: the acknowledged marker has done its work.
            if (isEmpty(bellowsStore, BELLOWS_PIN_KEY_PREFIX) && isEmpty(gaugeStore, GAUGE_PIN_KEY_PREFIX) &&
                stateStore.pinsRetiredNoticeAcknowledged()
            ) {
                stateStore.clearPinsRetiredAcknowledgedMarker()
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "The Annex pin sweep did not finish; the next start re-runs it: ${e.message}")
        }
    }

    private class Found(val keyNames: Set<String>, val records: Set<String>)

    private suspend fun readPins(
        store: DataStore<Preferences>,
        prefix: String,
        label: String,
        isLive: (Any?) -> Boolean,
    ): Found {
        val pinKeys = store.data.first().asMap().filterKeys { it.name.startsWith(prefix) }
        return Found(
            keyNames = pinKeys.keys.mapTo(mutableSetOf()) { it.name },
            records = pinKeys.filter { isLive(it.value) }
                .map { (key, value) -> "$label:${key.name.removePrefix(prefix)}:$value" }
                .toSet(),
        )
    }

    private suspend fun removeKeys(store: DataStore<Preferences>, keyNames: Set<String>) {
        if (keyNames.isEmpty()) return
        store.edit { prefs -> keyNames.forEach { prefs.remove(intPreferencesKey(it)) } }
    }

    private suspend fun isEmpty(store: DataStore<Preferences>, prefix: String): Boolean =
        store.data.first().asMap().keys.none { it.name.startsWith(prefix) }
}
