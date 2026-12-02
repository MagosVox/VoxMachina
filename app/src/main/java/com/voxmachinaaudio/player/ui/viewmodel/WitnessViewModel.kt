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

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.IdentityKey
import com.voxmachinaaudio.player.audio.diagnostics.ProfileMapper
import com.voxmachinaaudio.player.audio.witness.WitnessWorker
import com.voxmachinaaudio.player.persistence.WitnessStore
import com.voxmachinaaudio.player.persistence.WitnessedModelsStore
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Thin interface over [WorkManager.enqueueUniqueWork] for test injection.
 *
 * Production code uses [RealWorkEnqueuer] wrapping an actual [WorkManager]
 * instance. Tests inject a recording or throwing fake without needing the
 * full WorkManager harness.
 */
public fun interface WorkEnqueuer {
    /** Enqueues a unique one-time work request with [ExistingWorkPolicy.KEEP]. */
    fun enqueueUnique(uniqueName: String, request: OneTimeWorkRequest)
}

/** Production [WorkEnqueuer] backed by [WorkManager]. */
internal class RealWorkEnqueuer(private val workManager: WorkManager) : WorkEnqueuer {
    override fun enqueueUnique(uniqueName: String, request: OneTimeWorkRequest) {
        workManager.enqueueUniqueWork(uniqueName, ExistingWorkPolicy.KEEP, request)
    }
}

/**
 * Owns the Witnessing commit sequence.
 *
 * Activity-scoped via `viewModel()` at `MainActivity.setContent {}` level —
 * mirrors [PlaybackViewModel] precedent at `MainActivity.kt:674`. NOT
 * NavGraph-scoped: NavGraph scope cancels on Settings dismiss, which would
 * silently abort an in-flight DataStore write.
 *
 * **Process-death durability contract:** The listener-facing success
 * state (glyph removal via [witnessedModels] update + [flourishEvents] emit)
 * is gated on WorkManager [ExistingWorkPolicy.KEEP] enqueue completion.
 * WorkManager's Room-backed enqueue is the durability boundary — once
 * `enqueueUniqueWork` returns, the WorkRequest survives process death.
 * [flourishEvents] is emitted ONLY after that boundary is crossed.
 *
 * **Enqueue failure posture:** If WorkManager throws on
 * enqueue (extreme edge — harness uninitialized), the DataStore write is NOT
 * rolled back. The phantom local entry is logged at WARN with structured event
 * `witness_enqueue_failure_v1`. No flourish emitted in this case.
 */
public class WitnessViewModel(
    application: Application,
    workManager: WorkManager,
    private val storeOverride: WitnessStore? = null,
    private val enqueuerOverride: WorkEnqueuer? = null,
) : AndroidViewModel(application) {

    private val enqueuer: WorkEnqueuer = enqueuerOverride ?: RealWorkEnqueuer(workManager)

    private val store: WitnessStore by lazy {
        storeOverride ?: WitnessedModelsStore(
            context = application,
            scope = viewModelScope,
        )
    }

    /**
     * Set of DAC identity keys already witnessed on this device.
     *
     * `null` = DataStore load sentinel — glyph hides until this resolves to
     * a non-null value to prevent cold-start flicker.
     *
     * Delegates to [store.witnessedModels]. The store is initialized lazily
     * so this accessor evaluates the lazy store.
     */
    public val witnessedModels: StateFlow<Set<String>?> get() = store.witnessedModels

    private val _flourishEvents = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Emits [Unit] once after a successful commit sequence (DataStore write →
     * WorkManager enqueue). Collectors translate this into a position-anchored
     * flourish animation using the locally-tracked glyph center.
     *
     * Never emitted on enqueue failure.
     */
    public val flourishEvents: SharedFlow<Unit> = _flourishEvents.asSharedFlow()

    /**
     * Commits the Witnessing rite for [device].
     *
     * Launched in [viewModelScope] (activity-scoped) so the work survives
     * Settings screen dismissal. Delegates to [executeWitnessCommit].
     */
    public fun commitWitness(device: DeviceDiagnostics) {
        viewModelScope.launch {
            executeWitnessCommit(device, store, enqueuer, _flourishEvents)
        }
    }

    private companion object {
        private const val TAG = "WitnessViewModel"
    }
}


private const val WITNESS_TAG = "WitnessViewModel"
private const val WITNESS_ALT_SKIPPED = "witness_alt_skipped_v1"
private const val WITNESS_PROFILE_TRUNCATION = "witness_profile_truncation_v1"
private const val WITNESS_ENQUEUE_FAILURE = "witness_enqueue_failure_v1"

/**
 * Core commit sequence for the Witnessing.
 *
 * Internal and top-level so tests can call it directly without constructing
 * an [AndroidViewModel]. All external dependencies are explicit parameters.
 *
 * Sequence per the process-death contract:
 * 1. Derive identity key.
 * 2. Synthesize wire VID/PID.
 * 3. Generate nonce.
 * 4. Map descriptor profiles; cap at 16; log truncation.
 * 5. DataStore write (suspend) — on failure: return.
 * 6. WorkManager enqueue — on success: emit flourish. On throw: log WARN, no flourish,
 *    no rollback.
 */
internal suspend fun executeWitnessCommit(
    device: DeviceDiagnostics,
    store: WitnessStore,
    enqueuer: WorkEnqueuer,
    flourishSink: MutableSharedFlow<Unit>,
) {
    val identityKey = IdentityKey.of(device)
    val wireVid: Int? = device.vendorId.takeIf { it != 0 }
    val wirePid: Int? = device.productId.takeIf { it != 0 }
    val nonce = UUID.randomUUID().toString()

    val rawProfiles = device.dacCapabilities?.descriptorProfiles ?: emptyList()
    val mappedResults = rawProfiles.map { profile ->
        ProfileMapper.toPublicSlice(profile)
    }

    // Log skipped alts at INFO for operational observability.
    mappedResults.forEachIndexed { index, result ->
        if (result.isFailure) {
            val failure = result as com.voxmachinaaudio.player.audio.diagnostics.Result.Failure
            Log.i(
                WITNESS_TAG,
                buildString {
                    append("{\"event\":\"$WITNESS_ALT_SKIPPED\",")
                    append("\"identity_key\":\"$identityKey\",")
                    append("\"device_name\":\"${device.deviceName}\",")
                    append("\"interface\":${rawProfiles[index].interfaceNumber},")
                    append("\"alt\":${rawProfiles[index].alternateSetting},")
                    append("\"reason\":\"${failure.error.javaClass.simpleName}\"}")
                },
            )
        }
    }

    // Filter to only successful mappings.
    val validProfiles = mappedResults
        .filterIsInstance<com.voxmachinaaudio.player.audio.diagnostics.Result.Success<ProfileMapper.PublicProfile>>()
        .map { it.value }

    // Cap at 16 alts; log truncation if needed.
    val cappedProfiles = if (validProfiles.size > 16) {
        val sorted = validProfiles.sortedWith(
            compareBy({ it.interfaceNumber }, { it.alternateSetting }),
        )
        val taken = sorted.take(16)
        val dropped = sorted.drop(16).map { it.interfaceNumber to it.alternateSetting }
        val droppedAltsJson = dropped.joinToString(",", prefix = "[", postfix = "]") {
            "[${it.first},${it.second}]"
        }
        Log.w(
            WITNESS_TAG,
            buildString {
                append("{\"event\":\"$WITNESS_PROFILE_TRUNCATION\",")
                append("\"identity_key\":\"$identityKey\",")
                append("\"device_name\":\"${device.deviceName}\",")
                append("\"total_alts_reported\":${validProfiles.size},")
                append("\"alts_transmitted\":16,")
                append("\"dropped_alts\":$droppedAltsJson}")
            },
        )
        taken
    } else {
        validProfiles
    }

    val profilesJson = serializeProfiles(cappedProfiles)

    try {
        store.markWitnessed(identityKey)
    } catch (e: Exception) {
        Log.e(WITNESS_TAG, "DataStore write failed for identity_key=$identityKey: ${e.message}")
        return
    }

    try {
        val request = WitnessWorker.buildRequest(
            rawDevice = device.deviceName,
            vid = wireVid,
            pid = wirePid,
            nonce = nonce,
            profilesJson = profilesJson,
        )
        enqueuer.enqueueUnique("witness:$identityKey", request)
        flourishSink.emit(Unit)
    } catch (e: Exception) {
        Log.w(
            WITNESS_TAG,
            buildString {
                append("{\"event\":\"$WITNESS_ENQUEUE_FAILURE\",")
                append("\"identity_key\":\"$identityKey\",")
                append("\"exception_class_name\":\"${e.javaClass.name}\",")
                append("\"exception_message\":\"${e.message}\"}")
            },
        )
        // No flourish; no rollback (the phantom local entry is benign under the
        // approximate-by-construction contract).
    }
}

/**
 * Serializes a [List] of [ProfileMapper.PublicProfile] to a JSON array string
 * using the deterministic canonical form required for cross-language hash parity.
 *
 * **Canonical form:**
 * 1. Profiles sorted by `(interfaceNumber, alternateSetting)` ascending.
 * 2. Per profile: `rates` sorted ascending; keys emitted in ASCII-alphabetical
 *    order: `alt, bits, channels, fmt, if, range, rates, speed, subslot, sync, uac`.
 * 3. `range: null` emitted as the literal `null` token — NEVER omitted.
 * 4. No whitespace between tokens — load-bearing for hash determinism.
 *
 * Returns `"[]"` for an empty list.
 */
internal fun serializeProfiles(profiles: List<ProfileMapper.PublicProfile>): String {
    if (profiles.isEmpty()) return "[]"

    val sorted = profiles.sortedWith(
        compareBy({ it.interfaceNumber }, { it.alternateSetting }),
    )

    val sb = StringBuilder("[")
    sorted.forEachIndexed { index, p ->
        if (index > 0) sb.append(",")
        sb.append("{")
        // Keys in strict ASCII-alphabetical order:
        // alt, bits, channels, fmt, if, range, rates, speed, subslot, sync, uac
        sb.append("\"alt\":${p.alternateSetting},")
        sb.append("\"bits\":${p.bitResolution},")
        sb.append("\"channels\":${p.channelCount},")
        sb.append("\"fmt\":\"${p.formatType}\",")
        sb.append("\"if\":${p.interfaceNumber},")
        // range: null token when null, [lower,upper] when present — load-bearing for hash.
        if (p.continuousRange != null) {
            sb.append("\"range\":[${p.continuousRange.first},${p.continuousRange.last}],")
        } else {
            sb.append("\"range\":null,")
        }
        // rates already sorted ascending by ProfileMapper.toPublicSlice.
        sb.append("\"rates\":[${p.sampleRates.joinToString(",")}],")
        sb.append("\"speed\":\"${p.usbSpeedClass}\",")
        sb.append("\"subslot\":${p.subslotSize},")
        sb.append("\"sync\":\"${p.syncType}\",")
        sb.append("\"uac\":${p.uac}")
        sb.append("}")
    }
    sb.append("]")
    return sb.toString()
}
