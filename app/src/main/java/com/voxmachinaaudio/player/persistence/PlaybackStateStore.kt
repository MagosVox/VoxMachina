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
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.CreedConsumedCause
import com.voxmachinaaudio.player.common.FidelityPolicy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "playback_state",
)

/**
 * DataStore-backed persistence for playback settings.
 *
 * Stores fidelity policy, auto-play preference, and keep-screen-on preference.
 */
class PlaybackStateStore(private val context: Context) {

    companion object {
        private const val TAG = "StateStore"
        private val KEY_FIDELITY_POLICY = stringPreferencesKey("fidelity_policy")
        // The global target DSD rate for the MODULATED_DSD creed.
        // Persisted verbatim as the DsdRate enum NAME (never an ordinal). ABSENT = UNSET :
        // there is no stored default; the derivation resolves an unset rate to the connected DAC's
        // lowest and the listener's first explicit selection writes the key.
        private val KEY_MODULATED_TARGET_DSD_RATE = stringPreferencesKey("modulated_target_dsd_rate")
        // The durable notice that the stored MODULATED_DSD creed was
        // consumed (rewritten to BIT_PERFECT) because the witnessed DAC has no native DSD. Written in the SAME
        // DataStore edit as the policy rewrite; cleared only after the toast has been shown. ABSENT = false.
        private val KEY_CREED_CONSUMED_NOTICE_PENDING = booleanPreferencesKey("creed_consumed_notice_pending")
        // The cause the witness SAW, raised and cleared with the flag above (one edit). ABSENT beside a
        // raised flag = a flag from an older build = CreedConsumedCause.NO_NATIVE_DSD.
        private val KEY_CREED_CONSUMED_NOTICE_CAUSE = stringPreferencesKey("creed_consumed_notice_cause")
        // The notice is a SET of causes. The creed's consumption owns the two
        // keys above (its cause slot is never touched by the cause below); the retired Annex pins own these three, so
        // neither cause can overwrite the other. PENDING = the cause is owed; PINS = the union of the pins found
        // ("bellows:VID:PID:RATE", "gauge:VID:PID:DEPTH"), only ever added to; ACKNOWLEDGED = the separate marker the
        // sweep reads so it never re-raises a cause the listener has already been shown.
        private val KEY_PINS_RETIRED_PENDING = booleanPreferencesKey("pins_retired_notice_pending")
        private val KEY_PINS_RETIRED_PINS = stringSetPreferencesKey("pins_retired_notice_pins")
        private val KEY_PINS_RETIRED_ACKNOWLEDGED = booleanPreferencesKey("pins_retired_notice_acknowledged")
        // Written in the same edit as the one-time rewrite of a stored WIDE to
        // SOURCE_MATCHING, so a Wide chosen afterwards is never moved again.
        private val KEY_WIDE_MIGRATED_TO_SOURCE_MATCHING = booleanPreferencesKey("wide_migrated_to_source_matching")
        private val KEY_AUTO_PLAY = booleanPreferencesKey("auto_play_on_connect")
        private val KEY_KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        // The live thread on the player's seekbar, on by default; absent reads true.
        private val KEY_PLAYER_VISUALIZER = booleanPreferencesKey("player_visualizer")
        private val KEY_LIBRARY_SORT = stringPreferencesKey("library_sort_mode")
        // The playlist sort chip the listener last tapped, absent until the first tap.
        private val KEY_PLAYLIST_DETAIL_SORT = stringPreferencesKey("playlist_detail_sort_mode")
        private val KEY_LIBRARY_VIEW = stringPreferencesKey("library_view_mode")
        private val KEY_NETWORK_BROWSE_VIEW = stringPreferencesKey("network_browse_view_mode")
        private val KEY_LAST_KNOWN_OUTPUT_RATE = intPreferencesKey("last_known_output_rate")
        private val KEY_POST_SET_CUR_DELAY_MS = intPreferencesKey("post_set_cur_delay_ms")
        private val KEY_POST_SET_INTERFACE_DELAY_MS = intPreferencesKey("post_set_interface_delay_ms")
        private val KEY_SET_INTERFACE_RETRY_COUNT = intPreferencesKey("set_interface_retry_count")
        private val KEY_FORCE_IFACE_RESET = booleanPreferencesKey("force_iface_reset")
        private val KEY_DIGITAL_VOLUME_ENABLED = booleanPreferencesKey("digital_volume_enabled")
        private val KEY_DIGITAL_VOLUME_LEVEL = intPreferencesKey("digital_volume_level")
        // Channel balance: per-channel attenuation in dB.
        // Range: -24.0 to 0.0 dB. 0.0 means centered (no attenuation).
        private val KEY_CHANNEL_BALANCE_LEFT_DB = floatPreferencesKey("channel_balance_left_db")
        private val KEY_CHANNEL_BALANCE_RIGHT_DB = floatPreferencesKey("channel_balance_right_db")
        private val KEY_RESERVOIR_SIZE_MB = intPreferencesKey("reservoir_size_mb")
        private val KEY_AMBIENT_STYLE = stringPreferencesKey("ambient_style")
        // The LUMINOUS mode's own background slot, never the normal style.
        private val KEY_LUMINOUS_AMBIENT_STYLE = stringPreferencesKey("luminous_ambient_style")
        // The LUMINOUS mode's own renderer pick, beside its background slot.
        private val KEY_LUMINOUS_VARIANT = stringPreferencesKey("luminous_variant")
        private val KEY_RESAMPLE_FILTER_MODE = stringPreferencesKey("resample_filter_mode")
        // Scrobble service enable toggles.
        private val KEY_LASTFM_ENABLED = booleanPreferencesKey("lastfm_enabled")
        private val KEY_LISTENBRAINZ_ENABLED = booleanPreferencesKey("listenbrainz_enabled")
        // ReplayGain policy persistence.
        private val KEY_REPLAY_GAIN_ENABLED = booleanPreferencesKey("replay_gain_enabled")
        private val KEY_REPLAY_GAIN_MODE = stringPreferencesKey("replay_gain_mode")
        // HVC volume setpoint.
        // Distinct from KEY_DIGITAL_VOLUME_LEVEL (integer 0–100 DVC scale).
        // HVC persists as a dB float (e.g. -20.0f = initial safe default).
        // Stored in the same "playback_state" DataStore file; namespace collision is
        // avoided by the distinct key string "hvc_volume_db".
        internal val KEY_HVC_VOLUME_DB = floatPreferencesKey("hvc_volume_db")
        // Persisted Text Contrast ordinal level.
        // Default 0 = Standard.
        private val KEY_TEXT_CONTRAST_LEVEL = intPreferencesKey("text_contrast_level")
        /** The policy of a listener with no (or an unreadable) stored choice: the output follows the source. */
        val DEFAULT_FIDELITY_POLICY: FidelityPolicy = FidelityPolicy.SOURCE_MATCHING
        const val DEFAULT_POST_SET_CUR_DELAY_MS = 50
        const val DEFAULT_RESERVOIR_SIZE_MB = 0  // 0 = use budget default

        /** The Reservoir Depth slider's upper bound in MB. Persistence does not import `audio`, so the bound is held here;
         *  a source pin ties it to native kMaxReservoirBytes. */
        const val MAX_RESERVOIR_SIZE_MB = 50
        // Settle delay after SET_INTERFACE, ms (see usb_iso_transport.cpp kAltIdleSettleMs):
        // the TC44Grip native DSD is silent at exactly 100 ms and plays at 50 and >=150 ms.
        const val DEFAULT_POST_SET_INTERFACE_DELAY_MS = 150
        const val DEFAULT_SET_INTERFACE_RETRY_COUNT = 5
        const val DEFAULT_FORCE_IFACE_RESET = true

        /**
         * Test-only teardown seam — clears all persisted playback-state keys.
         * `preferencesDataStore` is a `Context`-scoped singleton delegate: under
         * Robolectric, the underlying file persists across `@Test` methods within
         * the same class run, so a suite asserting on defaults must reset
         * explicitly in `@Before`/`@After` or an earlier test's write leaks into a
         * later one's "defaults" assertion. Mirrors
         * [QuietSurfacePreferenceStore.clearAllForTest] /
         * [LoudnessAcquisitionPreferenceStore.clearAllForTest]'s own
         * test-isolation convention.
         */
        suspend fun clearAllForTest(context: Context) {
            context.dataStore.edit { it.clear() }
        }
    }

    /**
     * Load persisted fidelity policy. Returns [DEFAULT_FIDELITY_POLICY] (Source Matching) if not set, and for a
     * corrupt or unreadable stored value (disclosed as today's fallback is: a log line).
     */
    suspend fun loadFidelityPolicy(): FidelityPolicy {
        return try {
            val prefs = context.dataStore.data.first()
            try {
                FidelityPolicy.valueOf(prefs[KEY_FIDELITY_POLICY] ?: DEFAULT_FIDELITY_POLICY.name)
            } catch (_: IllegalArgumentException) {
                Log.w(TAG, "Stored fidelity policy '${prefs[KEY_FIDELITY_POLICY]}' is not a policy - using $DEFAULT_FIDELITY_POLICY")
                DEFAULT_FIDELITY_POLICY
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load fidelity policy: ${e.message}")
            DEFAULT_FIDELITY_POLICY
        }
    }

    /**
     * The one-time move of a stored WIDE to SOURCE_MATCHING : Source Matching
     * is the default policy now and Wide has a new creed, so no listener stays on Wide through the update.
     * The migration-done marker is written in the SAME edit as the rewrite, so a Wide the listener chooses
     * afterwards is kept. Idempotent: once the marker is set, nothing is rewritten. Every other stored policy is
     * kept, and an absent key stays absent (the default applies). The marker is written on the first run even when
     * no WIDE was stored, so a Wide chosen later is never mistaken for a pre-update one.
     *
     * Runs once at service start, before the first session ([loadFidelityPolicy]).
     *
     * @return true when this call rewrote a stored WIDE.
     */
    suspend fun migrateStoredWideToSourceMatching(): Boolean {
        var rewrote = false
        try {
            context.dataStore.edit { prefs ->
                if (prefs[KEY_WIDE_MIGRATED_TO_SOURCE_MATCHING] != true) {
                    if (prefs[KEY_FIDELITY_POLICY] == FidelityPolicy.WIDE.name) {
                        prefs[KEY_FIDELITY_POLICY] = FidelityPolicy.SOURCE_MATCHING.name
                        rewrote = true
                    }
                    prefs[KEY_WIDE_MIGRATED_TO_SOURCE_MATCHING] = true
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "Failed to migrate a stored Wide policy: ${e.message}")
            return false
        }
        return rewrote
    }

    /**
     * Persist fidelity policy change.
     *
     * @param creedConsumedNotice non-null ONLY for the creed's consumption : the durable notice flag
     *   ([creedConsumedNotice] flow) and the cause the witness saw are raised in the SAME DataStore edit as the
     *   policy rewrite, so a rewrite can never outlive the notice that explains it, nor the notice its cause (a
     *   process death between two edits would have lost the toast; one edit cannot be split).
     */
    suspend fun saveFidelityPolicy(policy: FidelityPolicy, creedConsumedNotice: CreedConsumedCause? = null) {
        try {
            context.dataStore.edit { prefs ->
                prefs[KEY_FIDELITY_POLICY] = policy.name
                if (creedConsumedNotice != null) {
                    prefs[KEY_CREED_CONSUMED_NOTICE_PENDING] = true
                    prefs[KEY_CREED_CONSUMED_NOTICE_CAUSE] = creedConsumedNotice.name
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save fidelity policy: ${e.message}")
        }
    }

    /**
     * Non-null while the listener has not yet been shown the one toast that explains the creed's consumption;
     * the value is the CAUSE the witness saw at the consume instant. The policy rewrite is persisted, so its
     * notice is at least as durable: it survives process, Activity and ViewModel death, and is cleared only by
     * [acknowledgeCreedConsumedNotice] AFTER the toast was shown (a death between show and clear repeats the
     * toast; it can never lose it). One snapshot yields flag and cause together, so they can never disagree.
     * A raised flag with no readable cause (an older build's flag) reads as [CreedConsumedCause.NO_NATIVE_DSD].
     */
    val creedConsumedNotice: kotlinx.coroutines.flow.Flow<CreedConsumedCause?> =
        context.dataStore.data.map { prefs -> pendingNoticeCauses(prefs).firstOrNull() }

    /**
     * Every cause still owed, in the order they are shown (Chosen Measure, I-7: the notice is a set of causes,
     * and none hides another). The creed's own consumption leads - it was raised by an older build or an earlier
     * session and is unseen - then [CreedConsumedCause.PINS_RETIRED]. [creedConsumedNotice] is the head.
     */
    val pendingNoticeCauses: kotlinx.coroutines.flow.Flow<List<CreedConsumedCause>> =
        context.dataStore.data.map { prefs -> pendingNoticeCauses(prefs) }

    private fun pendingNoticeCauses(prefs: Preferences): List<CreedConsumedCause> = buildList {
        if (prefs[KEY_CREED_CONSUMED_NOTICE_PENDING] == true) {
            add(decodeCreedConsumedCause(prefs[KEY_CREED_CONSUMED_NOTICE_CAUSE]))
        }
        if (prefs[KEY_PINS_RETIRED_PENDING] == true) add(CreedConsumedCause.PINS_RETIRED)
    }

    /** The stored cause name -> the cause; a missing or unrecognised name (an older build's flag) is [CreedConsumedCause.NO_NATIVE_DSD]. */
    internal fun decodeCreedConsumedCause(stored: String?): CreedConsumedCause =
        CreedConsumedCause.entries.firstOrNull { it.name == stored } ?: CreedConsumedCause.NO_NATIVE_DSD

    /**
     * Clears the cause the listener was SHOWN, in one read-modify-write edit; called by the Activity's collector
     * only after the toast has been shown. [shown] null = the head of [pendingNoticeCauses]. A cause that is not
     * the one shown is never touched: a creed consumption raised after the show (a different cause in the slot)
     * stays owed, and the other cause of the set stays owed.
     *
     * Acknowledging [CreedConsumedCause.PINS_RETIRED] writes the sweep's acknowledged marker in the SAME edit,
     * so the sweep (which re-runs at every start until both retired stores are empty) never raises it again.
     */
    suspend fun acknowledgeCreedConsumedNotice(shown: CreedConsumedCause? = null) {
        try {
            context.dataStore.edit { prefs ->
                val cause = shown ?: pendingNoticeCauses(prefs).firstOrNull() ?: return@edit
                if (cause == CreedConsumedCause.PINS_RETIRED) {
                    prefs.remove(KEY_PINS_RETIRED_PENDING)
                    prefs.remove(KEY_PINS_RETIRED_PINS)
                    prefs[KEY_PINS_RETIRED_ACKNOWLEDGED] = true
                } else if (prefs[KEY_CREED_CONSUMED_NOTICE_PENDING] == true &&
                    decodeCreedConsumedCause(prefs[KEY_CREED_CONSUMED_NOTICE_CAUSE]) == cause
                ) {
                    prefs.remove(KEY_CREED_CONSUMED_NOTICE_PENDING)
                    prefs.remove(KEY_CREED_CONSUMED_NOTICE_CAUSE)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to clear the creed-consumed notice: ${e.message}")
        }
    }

    /**
     * Raises [CreedConsumedCause.PINS_RETIRED] (the Annex pins removed) carrying [pins], in one edit - the sweep's
     * FIRST step, before any pin key is removed. The pins found are the UNION of every raise: a later partial run
     * (the first removed one store's keys and died) never lowers what an earlier run recorded. A raise is refused
     * (returns false) once the cause was acknowledged: the listener has been told. A write failure PROPAGATES - the
     * sweep must not remove a key it could not first record.
     *
     * @param pins records "bellows:VID:PID:RATE" / "gauge:VID:PID:DEPTH".
     * @return true when the cause is (still) owed after this call; false when it was already acknowledged.
     */
    suspend fun raisePinsRetiredNotice(pins: Set<String>): Boolean {
        var owed = false
        context.dataStore.edit { prefs ->
            if (prefs[KEY_PINS_RETIRED_ACKNOWLEDGED] == true) return@edit
            prefs[KEY_PINS_RETIRED_PENDING] = true
            prefs[KEY_PINS_RETIRED_PINS] = (prefs[KEY_PINS_RETIRED_PINS] ?: emptySet()) + pins
            owed = true
        }
        return owed
    }

    /** The pins the pending [CreedConsumedCause.PINS_RETIRED] notice records (empty when none is owed). */
    suspend fun pinsRetiredNoticePins(): Set<String> =
        try {
            context.dataStore.data.first()[KEY_PINS_RETIRED_PINS] ?: emptySet()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read the retired-pins notice: ${e.message}")
            emptySet()
        }

    /** True once the pins-retired notice was acknowledged and the sweep has not yet cleared its marker. */
    suspend fun pinsRetiredNoticeAcknowledged(): Boolean =
        try {
            context.dataStore.data.first()[KEY_PINS_RETIRED_ACKNOWLEDGED] == true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read the retired-pins acknowledgement: ${e.message}")
            false
        }

    /** Removes the sweep's acknowledged marker - only once both retired stores are empty. A failure propagates (the next start re-sweeps). */
    suspend fun clearPinsRetiredAcknowledgedMarker() {
        context.dataStore.edit { it.remove(KEY_PINS_RETIRED_ACKNOWLEDGED) }
    }

    /**
     * The global target DSD rate for the `MODULATED_DSD` creed - ONE rate for every DAC (GLOBAL
     * intent, not per-DAC), the DVC-master family shape. Decoded by [DsdRate] NAME; an absent or
     * unrecognised stored string yields null = UNSET (the `valueOf` guard mirrors [loadFidelityPolicy]'s),
     * so a renamed or removed rate never throws. UNSET is meaningful, not a default: the Engine's one
     * derivation resolves it to the DAC's lowest rate and the first explicit selection sets the store. The
     * Engine never writes this key; only [saveModulatedTargetDsdRate], called by the listener's selection.
     */
    val modulatedTargetDsdRate: kotlinx.coroutines.flow.Flow<DsdRate?> =
        context.dataStore.data.map { decodeModulatedTargetDsdRate(it[KEY_MODULATED_TARGET_DSD_RATE]) }

    suspend fun loadModulatedTargetDsdRate(): DsdRate? {
        return try {
            decodeModulatedTargetDsdRate(context.dataStore.data.first()[KEY_MODULATED_TARGET_DSD_RATE])
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load modulated target DSD rate: ${e.message}")
            null
        }
    }

    suspend fun saveModulatedTargetDsdRate(rate: DsdRate) {
        try {
            context.dataStore.edit { it[KEY_MODULATED_TARGET_DSD_RATE] = rate.name }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save modulated target DSD rate: ${e.message}")
        }
    }

    internal fun decodeModulatedTargetDsdRate(stored: String?): DsdRate? =
        try {
            if (stored == null) null else DsdRate.valueOf(stored)
        } catch (_: IllegalArgumentException) {
            null
        }

    val autoPlayOnConnect: kotlinx.coroutines.flow.Flow<Boolean> =
        context.dataStore.data.map { it[KEY_AUTO_PLAY] ?: false }

    suspend fun setAutoPlayOnConnect(enabled: Boolean) {
        try {
            context.dataStore.edit { it[KEY_AUTO_PLAY] = enabled }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save auto-play setting: ${e.message}")
        }
    }

    val keepScreenOn: kotlinx.coroutines.flow.Flow<Boolean> =
        context.dataStore.data.map { it[KEY_KEEP_SCREEN_ON] ?: false }

    suspend fun setKeepScreenOn(enabled: Boolean) {
        try {
            context.dataStore.edit { it[KEY_KEEP_SCREEN_ON] = enabled }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save keep-screen-on setting: ${e.message}")
        }
    }

    val playerVisualizer: kotlinx.coroutines.flow.Flow<Boolean> =
        context.dataStore.data.map { it[KEY_PLAYER_VISUALIZER] ?: true }

    suspend fun setPlayerVisualizer(enabled: Boolean) {
        try {
            context.dataStore.edit { it[KEY_PLAYER_VISUALIZER] = enabled }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save player-visualizer setting: ${e.message}")
        }
    }

    val librarySortMode: kotlinx.coroutines.flow.Flow<String> =
        context.dataStore.data.map { it[KEY_LIBRARY_SORT] ?: "TITLE" }

    suspend fun setLibrarySortMode(mode: String) {
        try {
            context.dataStore.edit { it[KEY_LIBRARY_SORT] = mode }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save library sort mode: ${e.message}")
        }
    }

    /** The playlist chip the listener last tapped on any playlist's page, or null while they have never chosen one. */
    val playlistDetailSortMode: kotlinx.coroutines.flow.Flow<String?> =
        context.dataStore.data.map { it[KEY_PLAYLIST_DETAIL_SORT] }

    suspend fun setPlaylistDetailSortMode(mode: String) {
        try {
            context.dataStore.edit { it[KEY_PLAYLIST_DETAIL_SORT] = mode }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save playlist detail sort mode: ${e.message}")
        }
    }

    val libraryViewMode: kotlinx.coroutines.flow.Flow<String> =
        context.dataStore.data.map { it[KEY_LIBRARY_VIEW] ?: "TRACKS" }

    suspend fun setLibraryViewMode(mode: String) {
        try {
            context.dataStore.edit { it[KEY_LIBRARY_VIEW] = mode }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save library view mode: ${e.message}")
        }
    }

    /** The view the listener last chose in a server browse (a [com.voxmachinaaudio.player.data.LibraryViewMode] name). */
    val networkBrowseViewMode: kotlinx.coroutines.flow.Flow<String> =
        context.dataStore.data.map { it[KEY_NETWORK_BROWSE_VIEW] ?: "ALBUMS" }

    suspend fun setNetworkBrowseViewMode(mode: String) {
        try {
            context.dataStore.edit { it[KEY_NETWORK_BROWSE_VIEW] = mode }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save network browse view mode: ${e.message}")
        }
    }

    suspend fun loadLastKnownOutputRate(): Int {
        return try {
            val prefs = context.dataStore.data.first()
            prefs[KEY_LAST_KNOWN_OUTPUT_RATE] ?: 48000
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load last known output rate: ${e.message}")
            48000
        }
    }

    suspend fun saveLastKnownOutputRate(rateHz: Int) {
        try {
            context.dataStore.edit { it[KEY_LAST_KNOWN_OUTPUT_RATE] = rateHz }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save last known output rate: ${e.message}")
        }
    }

    val postSetCurDelayMs: kotlinx.coroutines.flow.Flow<Int> =
        context.dataStore.data.map { it[KEY_POST_SET_CUR_DELAY_MS] ?: DEFAULT_POST_SET_CUR_DELAY_MS }

    suspend fun setPostSetCurDelayMs(delayMs: Int) {
        try {
            context.dataStore.edit { it[KEY_POST_SET_CUR_DELAY_MS] = delayMs.coerceIn(0, 500) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save post-SET_CUR delay: ${e.message}")
        }
    }

    val postSetInterfaceDelayMs: kotlinx.coroutines.flow.Flow<Int> =
        context.dataStore.data.map { it[KEY_POST_SET_INTERFACE_DELAY_MS] ?: DEFAULT_POST_SET_INTERFACE_DELAY_MS }

    suspend fun setPostSetInterfaceDelayMs(delayMs: Int) {
        try {
            context.dataStore.edit { it[KEY_POST_SET_INTERFACE_DELAY_MS] = delayMs.coerceIn(0, 500) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save post-SET_INTERFACE delay: ${e.message}")
        }
    }

    val setInterfaceRetryCount: kotlinx.coroutines.flow.Flow<Int> =
        context.dataStore.data.map { it[KEY_SET_INTERFACE_RETRY_COUNT] ?: DEFAULT_SET_INTERFACE_RETRY_COUNT }

    suspend fun setSetInterfaceRetryCount(count: Int) {
        try {
            context.dataStore.edit { it[KEY_SET_INTERFACE_RETRY_COUNT] = count.coerceIn(1, 5) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save SET_INTERFACE retry count: ${e.message}")
        }
    }

    val forceIfaceReset: kotlinx.coroutines.flow.Flow<Boolean> =
        context.dataStore.data.map { it[KEY_FORCE_IFACE_RESET] ?: DEFAULT_FORCE_IFACE_RESET }

    suspend fun setForceIfaceReset(enabled: Boolean) {
        try {
            context.dataStore.edit { it[KEY_FORCE_IFACE_RESET] = enabled }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save force iface reset: ${e.message}")
        }
    }

    val reservoirSizeMb: kotlinx.coroutines.flow.Flow<Int> =
        context.dataStore.data.map {
            (it[KEY_RESERVOIR_SIZE_MB] ?: DEFAULT_RESERVOIR_SIZE_MB).coerceIn(0, MAX_RESERVOIR_SIZE_MB)
        }

    suspend fun setReservoirSizeMb(sizeMb: Int) {
        try {
            context.dataStore.edit { it[KEY_RESERVOIR_SIZE_MB] = sizeMb.coerceIn(0, MAX_RESERVOIR_SIZE_MB) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save reservoir size: ${e.message}")
        }
    }

    val digitalVolumeEnabled: kotlinx.coroutines.flow.Flow<Boolean> =
        context.dataStore.data.map { it[KEY_DIGITAL_VOLUME_ENABLED] ?: false }

    val digitalVolumeLevel: kotlinx.coroutines.flow.Flow<Int> =
        context.dataStore.data.map { it[KEY_DIGITAL_VOLUME_LEVEL] ?: 66 }

    suspend fun setDigitalVolumeEnabled(enabled: Boolean) {
        try {
            context.dataStore.edit { it[KEY_DIGITAL_VOLUME_ENABLED] = enabled }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save digital volume enabled: ${e.message}")
        }
    }

    suspend fun loadDigitalVolumeLevel(): Int {
        return try {
            val prefs = context.dataStore.data.first()
            prefs[KEY_DIGITAL_VOLUME_LEVEL] ?: 66  // default: -20.4 dB
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load digital volume level: ${e.message}")
            66
        }
    }

    suspend fun saveDigitalVolumeLevel(level: Int) {
        try {
            context.dataStore.edit { it[KEY_DIGITAL_VOLUME_LEVEL] = level.coerceIn(0, 100) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save digital volume level: ${e.message}")
        }
    }

    // Per-channel attenuation in dB. Range: -24.0 to 0.0. 0.0 = centered.
    // Filed under the existing DVC contained heresy: when either trim is
    // engaged (|value| > 0.05 dB), the session badge becomes LP_ATT.

    val channelBalanceLeftDb: kotlinx.coroutines.flow.Flow<Float> =
        context.dataStore.data.map { it[KEY_CHANNEL_BALANCE_LEFT_DB] ?: 0f }

    val channelBalanceRightDb: kotlinx.coroutines.flow.Flow<Float> =
        context.dataStore.data.map { it[KEY_CHANNEL_BALANCE_RIGHT_DB] ?: 0f }

    suspend fun setChannelBalance(leftDb: Float, rightDb: Float) {
        try {
            context.dataStore.edit {
                it[KEY_CHANNEL_BALANCE_LEFT_DB] = leftDb.coerceIn(-24f, 0f)
                it[KEY_CHANNEL_BALANCE_RIGHT_DB] = rightDb.coerceIn(-24f, 0f)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save channel balance: ${e.message}")
        }
    }

    // Persists the last HVC volume setpoint in dB. Default: -20.0 dB (safe attach level).
    // Distinct from digitalVolumeLevel (integer 0–100 DVC scale) — never share a write path.

    /** Current HVC volume setpoint in dB. Default -20.0 dB = safe initial level. */
    val hvcVolumeDb: kotlinx.coroutines.flow.Flow<Float> =
        context.dataStore.data.map { it[KEY_HVC_VOLUME_DB] ?: -20.0f }

    suspend fun saveHvcVolumeDb(db: Float) {
        try {
            context.dataStore.edit { it[KEY_HVC_VOLUME_DB] = db }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save HVC volume dB: ${e.message}")
        }
    }

    val resampleFilterMode: kotlinx.coroutines.flow.Flow<String> =
        context.dataStore.data.map { it[KEY_RESAMPLE_FILTER_MODE] ?: "MATHEMATICAL" }

    /**
     * The persisted mode INTERPRETED: the mode to run and, when the stored value was unknown or corrupt, the typed
     * confession of the fallback ([PersistedModeFallback]: the raw value and the mode substituted). An absent key is
     * the default, not a fallback. Emits on every change of the stored value; consumers publish the fallback once.
     */
    val resampleFilterModeResolved: kotlinx.coroutines.flow.Flow<PersistedResamplerMode> =
        context.dataStore.data.map { interpretPersistedResamplerMode(it[KEY_RESAMPLE_FILTER_MODE]) }

    suspend fun setResampleFilterMode(mode: String) {
        try {
            context.dataStore.edit { it[KEY_RESAMPLE_FILTER_MODE] = mode }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save resample filter mode: ${e.message}")
        }
    }

    // Nothing stored reads as Vesper Smoke, the default ambient style (the name of AmbientStyle.VESPER_SMOKE);
    // a stored choice is kept.
    val ambientStyle: kotlinx.coroutines.flow.Flow<String> =
        context.dataStore.data.map { it[KEY_AMBIENT_STYLE] ?: "VESPER_SMOKE" }

    suspend fun setAmbientStyle(style: String) {
        try {
            context.dataStore.edit { it[KEY_AMBIENT_STYLE] = style }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save ambient style: ${e.message}")
        }
    }

    /** The LUMINOUS background's own remembered style name, or null before it has been seeded. */
    val luminousAmbientStyle: kotlinx.coroutines.flow.Flow<String?> =
        context.dataStore.data.map { it[KEY_LUMINOUS_AMBIENT_STYLE] }

    suspend fun setLuminousAmbientStyle(style: String) {
        try {
            context.dataStore.edit { it[KEY_LUMINOUS_AMBIENT_STYLE] = style }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save luminous ambient style: ${e.message}")
        }
    }

    /** The LUMINOUS stage's remembered renderer name, or null while the listener has never chosen (the Emblem). */
    val luminousVariant: kotlinx.coroutines.flow.Flow<String?> =
        context.dataStore.data.map { it[KEY_LUMINOUS_VARIANT] }

    suspend fun setLuminousVariant(variant: String) {
        try {
            context.dataStore.edit { it[KEY_LUMINOUS_VARIANT] = variant }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save luminous variant: ${e.message}")
        }
    }

    val lastFmEnabled: kotlinx.coroutines.flow.Flow<Boolean> =
        context.dataStore.data.map { it[KEY_LASTFM_ENABLED] ?: false }

    suspend fun setLastFmEnabled(enabled: Boolean) {
        try {
            context.dataStore.edit { it[KEY_LASTFM_ENABLED] = enabled }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save Last.fm enabled: ${e.message}")
        }
    }

    val listenBrainzEnabled: kotlinx.coroutines.flow.Flow<Boolean> =
        context.dataStore.data.map { it[KEY_LISTENBRAINZ_ENABLED] ?: false }

    suspend fun setListenBrainzEnabled(enabled: Boolean) {
        try {
            context.dataStore.edit { it[KEY_LISTENBRAINZ_ENABLED] = enabled }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save ListenBrainz enabled: ${e.message}")
        }
    }

    // Two independent keys — enabled (on/off) and mode (Track/Album).
    // Mode persists across disable/re-enable cycles; disabling RG does not reset
    // the mode preference. Default: disabled, TRACK mode.
    // Serialisation: mode stored as enum name string (ordinals forbidden —
    // upgrade fragility). Deserialization uses valueOf + catch fallback to TRACK,
    // mirroring the FidelityPolicy pattern at PlaybackStateStore:79-82.

    val replayGainEnabled: kotlinx.coroutines.flow.Flow<Boolean> =
        context.dataStore.data.map { it[KEY_REPLAY_GAIN_ENABLED] ?: false }

    suspend fun setReplayGainEnabled(enabled: Boolean) {
        try {
            context.dataStore.edit { it[KEY_REPLAY_GAIN_ENABLED] = enabled }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save replay gain enabled: ${e.message}")
        }
    }

    val replayGainMode: kotlinx.coroutines.flow.Flow<ReplayGainMode> =
        context.dataStore.data.map { prefs ->
            try {
                ReplayGainMode.valueOf(prefs[KEY_REPLAY_GAIN_MODE] ?: "TRACK")
            } catch (_: IllegalArgumentException) {
                ReplayGainMode.TRACK
            }
        }

    suspend fun setReplayGainMode(mode: ReplayGainMode) {
        try {
            context.dataStore.edit { it[KEY_REPLAY_GAIN_MODE] = mode.name }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save replay gain mode: ${e.message}")
        }
    }

    // Ordinal stop into the authored 5-stop (base, α) ladder :
    // 0 = Standard (current appearance), 1-4 = progressively higher-contrast
    // stops. Default 0 so every fresh install resolves Standard,
    // leaving the appearance byte-identical. The Display-subpage Slider
    // commits through [setTextContrastLevel]; the app-wide `LocalTextContrastColors`
    // provider reacts to this Flow (`MainActivity`).

    val textContrastLevel: kotlinx.coroutines.flow.Flow<Int> =
        context.dataStore.data.map { it[KEY_TEXT_CONTRAST_LEVEL] ?: 0 }

    /**
     * Persists the Text Contrast stop.
     * `coerceIn(0, 4)` bounds it to the authored ladder's five stops, matching
     * the fail-quiet `textContrastColorsFor` clamp and the sibling bounded-ordinal
     * setter idiom ([setSetInterfaceRetryCount]). Mirrors that idiom verbatim.
     */
    suspend fun setTextContrastLevel(level: Int) {
        try {
            context.dataStore.edit { it[KEY_TEXT_CONTRAST_LEVEL] = level.coerceIn(0, 4) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save text contrast level: ${e.message}")
        }
    }

}

/**
 * A persisted resampler filter-mode name that is not one of the enum's names (a corrupt value, a restore from a
 * build that named it otherwise): the mode that was run in its place is [fallback].
 * The substitution is a confessed typed state, never silent. The listener-facing words are the
 * surfaces' own.
 */
data class PersistedModeFallback(
    val raw: String,
    val fallback: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode,
)

/** The interpreted persisted mode and, when the stored value was unknown, the confession of the fallback. */
data class PersistedResamplerMode(
    val mode: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode,
    val fallback: PersistedModeFallback?,
)

/**
 * THE one interpretation of a stored mode name (the service's read, the ViewModel's, `parseResamplerFilterMode`).
 * Null (key absent) is the default [ResamplerFilterMode.MATHEMATICAL] with no fallback. A name that is not an enum
 * name falls back to MATHEMATICAL and says so.
 */
internal fun interpretPersistedResamplerMode(raw: String?): PersistedResamplerMode {
    val default = com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.MATHEMATICAL
    if (raw == null) return PersistedResamplerMode(default, null)
    val parsed = runCatching {
        com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.valueOf(raw)
    }.getOrNull()
    return if (parsed != null) PersistedResamplerMode(parsed, null)
    else PersistedResamplerMode(default, PersistedModeFallback(raw, default))
}
