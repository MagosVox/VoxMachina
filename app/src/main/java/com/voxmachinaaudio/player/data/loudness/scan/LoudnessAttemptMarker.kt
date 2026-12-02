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

package com.voxmachinaaudio.player.data.loudness.scan

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Process
import android.os.SystemClock
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A file whose decode ends the process is counted.
 *
 * A decode that crashes or exhausts the process never returns to the arm that started it, so it never reaches the
 * ledger's charge sites, and the same file would be decoded again at every launch. The arm therefore marks the attempt
 * BEFORE it decodes ([guarding]) in a persisted in-flight set, one entry per song id carrying the time of the write, and
 * removes the entry in `finally`. An entry that is still there at the next process start is a decode the process did not
 * survive; [LoudnessAttemptRecovery] decides from the system's exit record whether to charge it.
 *
 * The shape is `VoxMachinaApplication.launchFirstCriticalPhase`: count before the work, reset on success. The store is
 * SharedPreferences, written with `commit()` (never `apply()`, which a native crash can lose). Only the two scanning
 * arms mark. The assay is not marked: it does not charge, and marking it would only charge a co-runner.
 */
internal interface ScanAttemptMarkers {
    /**
     * Persist [songId] as in flight, durably, with the current time. A failed commit is logged, not thrown; the call
     * suspends on the IO dispatcher, so it can still throw [CancellationException] (which [guarding] answers by clearing).
     */
    suspend fun mark(songId: Long)

    /** Remove [songId]'s entry, durably. A failed commit is logged, not thrown; idempotent. */
    suspend fun clear(songId: Long)

    /** Every entry still in the set: song id to the time of its write (epoch ms). */
    fun snapshot(): Map<Long, Long>

    /** Remove [songId]'s entry only if it is still the one written at [writeMs] (a newer write is another attempt). */
    fun clearIfWrittenAt(songId: Long, writeMs: Long)
}

/** The default for a caller that does not mark (the assay). */
internal object NoOpScanAttemptMarkers : ScanAttemptMarkers {
    override suspend fun mark(songId: Long) = Unit
    override suspend fun clear(songId: Long) = Unit
    override fun snapshot(): Map<Long, Long> = emptyMap()
    override fun clearIfWrittenAt(songId: Long, writeMs: Long) = Unit
}

/**
 * Mark [songId] in flight, run [block] (the decode), and remove the mark in `finally`, under [NonCancellable] so a
 * cancelled decode still clears its own entry.
 */
internal suspend inline fun <T> ScanAttemptMarkers.guarding(songId: Long, block: () -> T): T {
    try {
        mark(songId) // inside the try: a cancellation after the commit must still reach the clear (clear is idempotent)
        return block()
    } finally {
        withContext(NonCancellable) { clear(songId) }
    }
}

/**
 * SharedPreferences-backed [ScanAttemptMarkers]: one `long` per song id (key = the id, value = the write time). Every
 * write is a `commit()`, on the IO dispatcher, and a failed commit is logged and never thrown (a lost marker degrades to
 * no marking for that attempt). Entries are independent keys, so two workers marking at once never overwrite
 * one another; [LOCK] orders the read-compare-remove of [clearIfWrittenAt].
 */
internal class SharedPrefsScanAttemptMarkers(
    private val prefs: SharedPreferences,
    private val clock: () -> Long = System::currentTimeMillis,
) : ScanAttemptMarkers {

    override suspend fun mark(songId: Long) {
        withContext(Dispatchers.IO) {
            val ok = synchronized(LOCK) { prefs.edit().putLong(songId.toString(), clock()).commit() }
            if (!ok) android.util.Log.w(TAG, "in-flight marker write failed for songId=$songId")
        }
    }

    override suspend fun clear(songId: Long) {
        withContext(Dispatchers.IO) {
            val ok = synchronized(LOCK) { prefs.edit().remove(songId.toString()).commit() }
            if (!ok) android.util.Log.w(TAG, "in-flight marker clear failed for songId=$songId")
        }
    }

    override fun snapshot(): Map<Long, Long> = synchronized(LOCK) {
        val out = HashMap<Long, Long>()
        for ((key, value) in prefs.all) {
            val id = key.toLongOrNull() ?: continue
            val writeMs = value as? Long ?: continue
            out[id] = writeMs
        }
        out
    }

    override fun clearIfWrittenAt(songId: Long, writeMs: Long) {
        synchronized(LOCK) {
            val key = songId.toString()
            if (prefs.contains(key) && prefs.getLong(key, Long.MIN_VALUE) == writeMs) {
                prefs.edit().remove(key).commit()
            }
        }
    }

    companion object {
        private const val TAG = "ScanAttemptMarkers"

        /** The preference file's name. */
        const val PREFS_NAME = "loudness_inflight_scan"

        /** Process-wide: both arms and the recovery may hold a store over the same file. */
        private val LOCK = Any()

        fun of(context: Context): SharedPrefsScanAttemptMarkers =
            SharedPrefsScanAttemptMarkers(
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
            )
    }
}

/** What the system's exit history says about the previous run of the main process. */
internal sealed interface ProcessExitLookup {
    /** No exit information on this device (API 29 only): every remaining marker is charged. */
    data object Unsupported : ProcessExitLookup

    /** Exit information exists but holds no record for the main process: nothing is charged. */
    data object None : ProcessExitLookup

    /** The newest record for the main process: why it ended and when ([timestampMs], epoch ms). */
    data class Found(val reason: Int, val timestampMs: Long) : ProcessExitLookup
}

/** The exit-reason source, behind an interface so a test can drive every reason. */
internal interface ProcessExitReasonSource {
    /** The newest exit record whose `processName` is [mainProcessName] (a `:tagworker` exit is never it). */
    fun newestMainProcessExit(mainProcessName: String): ProcessExitLookup
}

/**
 * [ApplicationExitInfo] on API 30+; [ProcessExitLookup.Unsupported] below it (minSdk is 29). A lookup that throws on
 * API 30+ is [ProcessExitLookup.None]: only API 29 charges every marker, an unreadable record charges nothing.
 */
internal class AndroidProcessExitReasonSource(context: Context) : ProcessExitReasonSource {
    private val app: Context = context.applicationContext

    override fun newestMainProcessExit(mainProcessName: String): ProcessExitLookup {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return ProcessExitLookup.Unsupported
        return try {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val newest = am.getHistoricalProcessExitReasons(app.packageName, 0, 0)
                .filter { it.processName == mainProcessName }
                .maxByOrNull { it.timestamp }
            if (newest == null) ProcessExitLookup.None else ProcessExitLookup.Found(newest.reason, newest.timestamp)
        } catch (e: Exception) {
            ProcessExitLookup.None
        }
    }
}

/**
 * At process start, in the MAIN process only, decide what the entries the previous run left behind mean.
 */
internal object LoudnessAttemptRecovery {
    private const val TAG = "LoudnessAttemptRecovery"

    /**
     * The exits that count against the track in flight: a crash, a native crash, and the resource kills.
     * Any other exit (a user swipe, the system stopping an idle process, an ANR the user ended) charges nothing.
     */
    internal val QUALIFYING_EXIT_REASONS: Set<Int> = setOf(
        ApplicationExitInfo.REASON_CRASH,
        ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_SIGNALED,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
    )

    /**
     * Charge each entry the previous run left in [markers], once, through [LoudnessFailureLedger.recordFailure], when
     * the newest exit record of the main process qualifies, then clear it; otherwise charge nothing and clear it.
     *
     * - **Main process only**: a [currentProcessName] other than [mainProcessName] (the `:tagworker` process also runs
     *   `Application.onCreate`) returns at once, touching nothing.
     * - **Previous run only**: only entries written before [processStartMs] are read; an entry this process wrote
     *   itself is another attempt's and is left alone.
     * - **A qualifying exit** is [ProcessExitLookup.Found] with a reason in [QUALIFYING_EXIT_REASONS] and a timestamp
     *   later than the entry's write time. [ProcessExitLookup.Unsupported] (API 29) charges every remaining entry;
     *   [ProcessExitLookup.None] charges none.
     * - **[shouldCharge]** is consulted per id before a charge (production: a deleted song and the volume guard, so a crash on an unplugged
     *   volume charges nothing). It defaults to charging.
     * - An entry whose charge throws is left in place (logged); the rest proceed.
     *
     * @return how many entries were charged.
     */
    suspend fun recover(
        currentProcessName: String?,
        mainProcessName: String,
        markers: ScanAttemptMarkers,
        exits: ProcessExitReasonSource,
        failureDao: LoudnessScanFailureDao,
        processStartMs: Long,
        shouldCharge: suspend (songId: Long) -> Boolean = { true },
    ): Int {
        if (currentProcessName != mainProcessName) return 0
        val leftBehind = markers.snapshot().filterValues { it < processStartMs }
        if (leftBehind.isEmpty()) return 0
        val lookup = exits.newestMainProcessExit(mainProcessName)
        var charged = 0
        for ((songId, writeMs) in leftBehind) {
            val qualifies = when (lookup) {
                ProcessExitLookup.Unsupported -> true
                ProcessExitLookup.None -> false
                is ProcessExitLookup.Found -> lookup.reason in QUALIFYING_EXIT_REASONS && lookup.timestampMs > writeMs
            }
            try {
                if (qualifies && shouldCharge(songId)) {
                    val prior = failureDao.findBySongId(songId)
                    LoudnessFailureLedger.recordFailure(failureDao, songId, prior?.failCount ?: 0)
                    charged++
                }
                markers.clearIfWrittenAt(songId, writeMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(TAG, "in-flight recovery failed for songId=$songId: ${e.message}")
            }
        }
        return charged
    }

    /**
     * Production entry, called once from `VoxMachinaApplication.onCreate` below its main-process guard (the guard is repeated in
     * [recover]). Runs on its own IO scope; never throws into startup.
     */
    fun launch(app: android.app.Application) {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val markers = SharedPrefsScanAttemptMarkers.of(app)
                val processStartMs = System.currentTimeMillis() -
                    (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
                // Nothing left by a previous run: return before Room or the volume provider is touched.
                if (markers.snapshot().none { (_, writeMs) -> writeMs < processStartMs }) return@launch
                val db = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(app)
                val volumeProvider by lazy { com.voxmachinaaudio.player.data.saf.AndroidStorageVolumeProvider(app) }
                recover(
                    currentProcessName = android.app.Application.getProcessName(),
                    mainProcessName = app.packageName,
                    markers = markers,
                    exits = AndroidProcessExitReasonSource(app),
                    failureDao = db.loudnessScanFailureDao(),
                    processStartMs = processStartMs,
                    shouldCharge = { songId ->
                        val song = db.songDao().findSongById(songId)
                        song != null && !LoudnessVolumeGuard.isVolumeAbsent(song.canonicalLocation, volumeProvider)
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.w(TAG, "in-flight recovery aborted: ${e.message}")
            }
        }
    }
}
