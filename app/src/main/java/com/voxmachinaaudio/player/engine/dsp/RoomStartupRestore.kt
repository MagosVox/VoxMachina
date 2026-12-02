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

package com.voxmachinaaudio.player.engine.dsp

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.InputStream

private const val TAG = "RoomStartupRestore"

/** The one fallback name for an IR whose own name is absent or unreadable; the picker's `PICKER_FALLBACK_IR_NAME` is this constant. */
internal const val RESTORE_FALLBACK_IR_NAME = "Impulse Response"

/**
 * The one IR read-and-decode body, shared by the picker (`restore` false) and the startup restore (`restore` true): opens the
 * document through [open], reads it capped at [MAX_IR_FILE_BYTES], decodes it with [loader] fitted to [targetRateHz], and answers
 * the [ConvolverIrLoader.LoadResult]. It publishes nothing: the caller owns every publish.
 *
 * With [restore] false (the picker) a throw from opening or reading propagates to the caller's own catch, and a null from opening
 * is [ConvolverIrLoader.FailureReason.UNREADABLE]. With [restore] true a throw or null from opening, or any throw while reading,
 * is [ConvolverIrLoader.FailureReason.UNAVAILABLE]; each failure is stamped with [storedName]. [CancellationException] is
 * always rethrown.
 */
internal suspend fun readAndDecode(
    open: (String) -> InputStream?,
    loader: ConvolverIrLoader,
    uri: String,
    name: String,
    targetRateHz: Int,
    restore: Boolean,
    storedName: String?,
): ConvolverIrLoader.LoadResult {
    currentCoroutineContext().ensureActive()
    fun failure(reason: ConvolverIrLoader.FailureReason, detail: String) =
        ConvolverIrLoader.LoadResult.Failure(reason, detail, restore = restore, name = if (restore) storedName else null)

    // Bound the read at MAX_IR_FILE_BYTES (16 MiB). Reading a whole URI stream with readBytes() risks OOM on a
    // misbehaving provider or a malicious file; read into a fixed buffer with a hard cap and report TOO_MANY_BYTES past it.
    val input = if (restore) {
        try {
            open(uri)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            null
        }
    } else {
        open(uri)
    }
    if (input == null) {
        return failure(
            if (restore) ConvolverIrLoader.FailureReason.UNAVAILABLE else ConvolverIrLoader.FailureReason.UNREADABLE,
            "IR file could not be opened",
        )
    }
    val bytes = try {
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val n = stream.read(chunk)
                if (n == -1) break
                total += n
                if (total > MAX_IR_FILE_BYTES) {
                    return@use null  // signal "exceeded cap" to the caller
                }
                out.write(chunk, 0, n)
            }
            out.toByteArray()
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        if (!restore) throw t  // the picker's own catch
        return failure(ConvolverIrLoader.FailureReason.UNAVAILABLE, "IR file could not be read: ${t.message}")
    }
    if (bytes == null) {
        return failure(
            ConvolverIrLoader.FailureReason.TOO_MANY_BYTES,
            "IR file exceeds ${MAX_IR_FILE_BYTES / (1024 * 1024)} MiB cap",
        )
    }
    currentCoroutineContext().ensureActive()
    val result = loader.load(
        bytes = bytes,
        displayName = name,
        sourceUri = uri,
        targetRateHz = targetRateHz,
        signalChannelCount = 2,  // Vox sessions are stereo by default
    )
    return if (restore && result is ConvolverIrLoader.LoadResult.Failure) result.copy(restore = true, name = storedName) else result
}

/**
 * The startup restore's body, run by the service on `Dispatchers.IO` as a job on its scope: reads the saved file named by the engine's own intent through [readAndDecode]
 * (`restore = true`), fitted to [fitRateHz], then commits it ([DspChainManager.restoreRoom]) or states its failure
 * ([DspChainManager.failRoomRestore]). Both act only while the restore is still pending, so a result that lost (an abandon, a
 * pick, a Clear) is discarded and publishes nothing. It never marks the Apply Now overlay dirty: the user changed nothing.
 * The IR is named [RESTORE_FALLBACK_IR_NAME] when the saved name is absent.
 */
internal suspend fun runStartupRoomRestore(
    dsp: DspChainManager,
    loader: ConvolverIrLoader,
    open: (String) -> InputStream?,
    fitRateHz: () -> Int,
) {
    val config = dsp.convolverConfiguration ?: return
    val uri = config.activeIrUri ?: return
    val storedName = config.activeIrDisplayName
    try {
        when (val result = readAndDecode(open, loader, uri, storedName ?: RESTORE_FALLBACK_IR_NAME, fitRateHz(), restore = true, storedName = storedName)) {
            is ConvolverIrLoader.LoadResult.Success -> dsp.restoreRoom(result.ir)
            is ConvolverIrLoader.LoadResult.Failure -> dsp.failRoomRestore(result)
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        dsp.failRoomRestore(
            ConvolverIrLoader.LoadResult.Failure(
                ConvolverIrLoader.FailureReason.UNAVAILABLE, "IR file could not be read: ${t.message}", restore = true, name = storedName,
            ),
        )
    }
}

/**
 * The service's one cold seed of the four saved DSP settings, callable from JVM tests with injected
 * readers. ONE `runBlocking` reads the four stores, each in its own try/catch: a throw is logged and leaves that setting at
 * the engine default (nothing is written over the unread store); [CancellationException] is rethrown. The values are then handed
 * to [seed] ([DspChainManager.seedDspSettings]) in one act. Answers the room configuration seeded, or null when its read failed.
 */
internal fun seedSavedDspSettings(
    seed: (EqConfiguration?, CrossfeedConfiguration?, AuditoryCompConfiguration?, ConvolverConfiguration?) -> Unit,
    readEq: suspend () -> EqConfiguration,
    readCrossfeed: suspend () -> CrossfeedConfiguration,
    readAuditoryComp: suspend () -> AuditoryCompConfiguration,
    readRoom: suspend () -> ConvolverConfiguration,
): ConvolverConfiguration? {
    var eq: EqConfiguration? = null
    var crossfeed: CrossfeedConfiguration? = null
    var auditoryComp: AuditoryCompConfiguration? = null
    var room: ConvolverConfiguration? = null
    runBlocking {
        eq = readSaved("EQ", readEq)
        crossfeed = readSaved("crossfeed", readCrossfeed)
        auditoryComp = readSaved("auditory compensation", readAuditoryComp)
        room = readSaved("convolver room", readRoom)
    }
    seed(eq, crossfeed, auditoryComp, room)
    return room
}

private suspend fun <T> readSaved(what: String, read: suspend () -> T): T? =
    try {
        read()
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Log.w(TAG, "Cold seed: the saved $what could not be read; it stays at the engine default and the store is left unwritten", t)
        null
    }
