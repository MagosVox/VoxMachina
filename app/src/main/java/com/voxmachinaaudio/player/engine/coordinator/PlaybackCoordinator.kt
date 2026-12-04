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

package com.voxmachinaaudio.player.engine.coordinator

import com.voxmachinaaudio.player.audio.SetInterfaceRefusal
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.session.SessionSnapshot
import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.workflow.ENROLLED_SERVER_AUTH_DECLINED_COPY
import com.voxmachinaaudio.player.engine.workflow.NETWORK_AUTH_REALM_DECLINED_LEAD
import com.voxmachinaaudio.player.engine.workflow.TERMINAL_AUTH_HALT_RECAP
import com.voxmachinaaudio.player.engine.workflow.collapsedLeadingSentence

/**
 * Pure event-driven state machine governing device and session lifecycle.
 *
 * No Android framework dependencies. Receives [CoordinatorEvent] instances,
 * updates internal state, and returns [CoordinatorCommand] lists for the
 * adapter layer to execute.
 *
 * All state transitions are synchronous and deterministic.
 * The adapter layer is responsible for translating Android USB events into
 * coordinator events and executing coordinator commands using real APIs.
 *
 * ## Threading contract (diag.Th1 publication; diag.Th3 + tc.Th5 admission)
 *
 * The coordinator is called from both the main thread (device attach/detach,
 * permission events) and IO threads (scan, session lifecycle). FSM methods
 * ([onEvent], [snapshot]) are `@Synchronized`; the error-inbox mutators
 * ([addError], [dismissError], [clearErrors]) take the same monitor via
 * `synchronized(this)` blocks around the mutation only, so [onErrorsChanged]
 * fires lock-free per the contract below.
 *
 * ## Error inbox publish discipline (charter.§I.1)
 *
 * Mutations to the error inbox ([addError], [dismissError], [clearErrors])
 * fire [onErrorsChanged] after the mutation. The adapter wires this to its
 * snapshot publish path so the law "errors must not be silenced" is enforced
 * mechanically rather than by convention. Without this, error mutations that
 * occur outside the [onEvent] path (e.g. queue-event-driven track skips)
 * leave the published snapshot stale until some unrelated event happens to
 * republish it (a silent fallback).
 *
 * The callback fires synchronously on the calling thread, after the mutation,
 * with no internal lock held by this class. The adapter's publish path is
 * permitted to call back into [snapshot] (it is `@Synchronized` and JVM
 * monitors are reentrant).
 */
class PlaybackCoordinator(
    private val onErrorsChanged: () -> Unit = {},
) {


    private var hardwareState: HardwareState = HardwareState.NO_DEVICE
    private var connectionState: ConnectionState = ConnectionState.ABSENT
    private var profileState: ProfileState = ProfileState.NOT_SCANNED
    private var sessionState: CoordinatorSessionState = CoordinatorSessionState.ABSENT

    private var deviceId: String? = null
    private var deviceName: String? = null
    private var profileCount: Int = 0
    private var specSummary: String? = null
    private val _errors = mutableListOf<EngineError>()
    private var detachOccurred: Boolean = false
    private var sessionSnapshot: SessionSnapshot? = null
    private var errorIdCounter = 0L


    /**
     * Monotonic launch epoch. Incremented by every STARTING transition and
     * carried on [CoordinatorCommand.CreateSession] so the dispatcher can name the
     * launch it is running. Epochs begin at 1; 0 is never a live launch.
     */
    private var launchEpoch: Long = 0L

    /**
     * The epoch of the launch a StopSession interrupted while it was still
     * STARTING. Read by [isLaunchAborted]. Only the coordinator's own
     * serialized StopRequested transition writes it, so it can mark exactly the
     * launch the stop interrupted — never a RUNNING stop that raced the pacing
     * loop's cleanup (a "cancel found nothing" flag would). 0 = none.
     */
    @Volatile private var abortedLaunchEpoch: Long = 0L

    /**
     * A StartRequested that arrived while STOPPING is held here rather than
     * refused. Honoured by [handleSessionTerminated] after the
     * terminal transition; cleared by [handleStopRequested], device detach, and
     * every transition to ABSENT.
     */
    private var startPendingAfterStop: Boolean = false

    companion object {
        /** Maximum queued error/notification messages shown to user. */
        const val MAX_ERRORS = 6
    }

    /**
     * Append a raw error string. The coordinator humanizes, assigns a code,
     * and wraps in [EngineError]. Used by most error paths.
     * The coordinator is the sole EngineError factory for raw strings.
     * Fold-with-count: see [foldOrInsert].
     * Fires [onErrorsChanged] after the mutation (charter.§I.1).
     */
    fun addError(raw: String) {
        // The inbox mutation runs under the
        // same monitor as the @Synchronized FSM methods; the callback stays
        // OUTSIDE the lock per the class contract above (:53-56). Humanization
        // is inside the lock because it consumes errorIdCounter (shared state).
        synchronized(this) {
            val error = humanizeRawError(raw)
            foldOrInsert(error)
        }
        onErrorsChanged()
    }

    /**
     * Append a pre-built [EngineError]. Used by the ONE engine catch path
     * that needs the full Exception object for classification (PlaybackEngine `addError(EngineError)`).
     * Fold-with-count: see [foldOrInsert].
     * Fires [onErrorsChanged] after the mutation (charter.§I.1).
     */
    fun addError(error: EngineError) {
        synchronized(this) { foldOrInsert(error) }
        onErrorsChanged()
    }

    /**
     * Insert [candidate] at the head of the error inbox, folding it into an
     * existing byte-identical entry (same [EngineError.code], [EngineError.summary],
     * [EngineError.detail]) when one exists and the code is not a track-rejection
     * code (those are exempt — see [ErrorCode.isTrackRejection] — because the
     * humanized `shortName` truncation can make two distinct skipped files collapse
     * to the same triple, which must stay distinct).
     *
     * On fold: the matched entry is removed and a copy with `count + 1` is
     * reinserted at index 0 (refresh recency — a repeating condition is current
     * news, and this also keeps the folded tally furthest from tail eviction). The
     * candidate's freshly allocated id is discarded; the MATCHED entry's original
     * id is retained (Compose keys on [EngineError.id]; a fresh id would
     * replay the entrance animation and invalidate in-flight dismiss gestures).
     *
     * Otherwise (no fold), behavior is byte-identical to the prior unconditional
     * insert-at-0 + tail-trim at [MAX_ERRORS].
     */
    private fun foldOrInsert(candidate: EngineError) {
        if (!ErrorCode.isTrackRejection(candidate.code)) {
            val matchIndex = _errors.indexOfFirst {
                it.code == candidate.code && it.summary == candidate.summary && it.detail == candidate.detail
            }
            if (matchIndex >= 0) {
                val matched = _errors.removeAt(matchIndex)
                _errors.add(0, matched.copy(count = matched.count + 1))
                return
            }
        }
        _errors.add(0, candidate)
        if (_errors.size > MAX_ERRORS) _errors.removeAt(_errors.lastIndex)
    }

    /** Remove a specific error by unique id (user dismissed it).
     *  Fires [onErrorsChanged] after the mutation (charter.§I.1). */
    fun dismissError(id: Long) {
        synchronized(this) { _errors.removeAll { it.id == id } }
        onErrorsChanged()
    }

    /** Clear all queued messages (categorical state reset, or recovery cleanup).
     * Fires [onErrorsChanged] after the mutation (charter.§I.1). Used only by
     * `PlaybackEngine.kt` recovery-cleanup call-sites (`:461`);
     * attach (`handleDeviceAttached`) and scan-success (`handleScanCompleted`)
     * use the selective [clearErrorsMatching] instead (replug/rescan must not
     * wipe skip evidence or historical reports).
     */
    internal fun clearErrors() {
        synchronized(this) { _errors.clear() }
        onErrorsChanged()
    }

    /**
     * Selectively clear only errors matching [predicate] (supersede-clear).
     * Same locking discipline as [clearErrors]: mutation under `synchronized(this)`,
     * [onErrorsChanged] fired lock-free afterward — and ONLY if something was
     * actually removed, so events that find nothing to clear stay silent.
     *
     * Used by [handleDeviceAttached] and the scan-success arm of [handleScanCompleted]
     * to clear falsified halt-claim errors ([EngineError.isHaltClaim]) (plus, on
     * scan-success, the now-stale [ErrorCode.NO_PROFILES]/[ErrorCode.SCAN_FAILED]
     * claims) without touching skip evidence or historical event reports.
     */
    internal fun clearErrorsMatching(predicate: (EngineError) -> Boolean) {
        val removed = synchronized(this) { _errors.removeAll(predicate) }
        if (removed) onErrorsChanged()
    }


    /**
     * Humanize a raw error string into an [EngineError] with stable code.
     * Pattern-matches on string content. Unknown patterns fall through to
     * generic "Playback error [E07]" with the raw text as detail.
     */
    private fun humanizeRawError(raw: String): EngineError {
        val id = errorIdCounter++
        val (summary, code) = when {
            // The transport's under-one-frame refusal is a typed
            // transport error, NOT a lost connection. Checked BEFORE the generic open-failed arm below, whose
            // text this raw message carries too ("Native transport open failed: <marker>"). The detail stays raw.
            raw.contains(ErrorCode.TRANSPORT_PACKET_BELOW_FRAME_MARKER)
                -> ErrorCode.TRANSPORT_PACKET_BELOW_FRAME_SUMMARY to ErrorCode.TRANSPORT_ERROR
            // A SET_INTERFACE refusal whose errno is not device-gone is a refused
            // open of the stream (the sentence names no culprit), not a lost connection. Checked BEFORE the generic open-failed arm below,
            // whose text the raw message carries too; a device-gone refusal falls through to it (E01).
            SetInterfaceRefusal.parse(raw)?.kind.let { it != null && it != SetInterfaceRefusal.Kind.DEVICE_GONE }
                -> ErrorCode.SET_INTERFACE_REFUSED_SUMMARY to ErrorCode.TRANSPORT_ERROR
            raw.contains("Native transport write failed:") || raw.contains("Native DoP write failed:")
                || raw.contains("Native transport open failed:") || raw.contains("Transport is not open")
                -> "Connection to DAC lost" to ErrorCode.DAC_DISCONNECTED
            // The admission floor (a modulated launch whose first fill proved its
            // rate unsustainable with no lower DSD rate available). The dispatcher's table keys this by
            // CLASS (`ModulatorUnsustainableAtAdmission`); this raw-text twin keys on the floor marker the
            // same exception's text carries, and is checked BEFORE the generic stall arm below because the
            // text carries that marker too.
            raw.contains(ErrorCode.MODULATED_ADMISSION_FLOOR_MARKER)
                -> com.voxmachinaaudio.player.engine.regime.modulatedAdmissionFloorSummary(
                    com.voxmachinaaudio.player.engine.regime.admissionFloorRateNameIn(raw),
                ) to ErrorCode.MODULATED_STALL
            // The modulated-stream stall fuse. Checked BEFORE the E02
            // "starvation" arm and keyed on a marker that shares no text with it. CAUSE-NEUTRAL by
            // design: it says the stream stalled, never why (the cause is not known here).
            // Thrown by the modulated session's stall fuse
            // (PacedStreamingSession.starvationMessageFor) and by the producer-failure raise.
            raw.contains(ErrorCode.MODULATED_STALL_MARKER)
                -> "The modulated stream stalled — playback stopped." to ErrorCode.MODULATED_STALL
            raw.contains("starvation")
                -> "File unreadable — no audio data produced" to ErrorCode.FILE_UNREADABLE
            raw.contains("Frame law violation:")
                -> "Transport error — packet size mismatch" to ErrorCode.TRANSPORT_ERROR
            raw.contains("Integer bypass requires") || raw.contains("Source still not admissible")
                -> "Format mismatch — track incompatible with current session" to ErrorCode.FORMAT_MISMATCH
            raw.contains("USB claim interface failed") || raw.contains("claimInterface")
                -> "Cannot access DAC — another app may be using it" to ErrorCode.DAC_BUSY
            // The ONE shared three-state summary (no
            // answer / refused / reported a different rate), decoded by `contains` on the
            // kind marker behind the "IllegalStateException: " prefix.
            com.voxmachinaaudio.player.engine.SetCurRefusalCopy.matches(raw)
                -> com.voxmachinaaudio.player.engine.SetCurRefusalCopy.summarize(raw)
            // Already-humanized messages pass through (e.g., "The Sacred Engine...")
            raw.contains("Sacred Engine") || raw.contains("No compatible profile")
                || raw.contains("No compatible tracks") || raw.contains("Trial Canticle")
                || raw.contains("Track skipped") || raw.contains("Audio focus denied")
                || raw.startsWith("Playback halted")
                -> raw to inferCodeFromHumanized(raw)
            // DSD fallback errors
            raw == "No prepared source"
                -> "Playback error — source not available" to ErrorCode.PLAYBACK_ERROR
            // A DSD-file producer's Error, raised at the consumer (ErrorCode.DSD_FILE_READ_FAILED_MARKER), is no
            // evidence that the file is unsupported or corrupt (an AssertionError, a LinkageError and an OOM say
            // nothing of the file): it takes this CAUSE-NEUTRAL sentence, never the parse-failure one below.
            raw == "Cannot open DSD stream for PCM fallback" || raw.contains(ErrorCode.DSD_FILE_READ_FAILED_MARKER)
                -> "DSD file could not be processed" to ErrorCode.TRANSPORT_ERROR
            // DSD container parse failures
            raw.contains("ParseException") || raw.contains("Not a DSF") || raw.contains("Not a DSDIFF")
                -> "DSD file could not be read — unsupported or corrupt" to ErrorCode.TRANSPORT_ERROR
            // Decoder / file access failures (class-prefixed from lastError())
            raw.contains("File not found")
                -> "File not found — may have been moved or deleted" to ErrorCode.TRANSPORT_ERROR
            raw.contains("open failed:")
                -> "File could not be decoded" to ErrorCode.TRANSPORT_ERROR
            // Coroutine handler internal errors
            raw.contains("Internal error:")
                -> "Unexpected internal error" to ErrorCode.PLAYBACK_ERROR
            // SessionCreationDispatcher's DSD cold-start refusal doors dispatch the
            // full ratified teaching copy (ProbeFailureReason.userVisibleCopy) as the
            // SessionTerminated error payload. The collapsed bubble line is the copy's
            // standalone leading sentence; the full teaching copy is
            // preserved as `detail` below (summary != raw ⇒ detail = raw), reachable
            // by tap-to-expand. Three recognized leading phrasings: the conversion
            // refusal, the catalog-mismatch refusal (symmetric witness), and the
            // compressed-DSD-over-HTTP refusal (SessionCreationDispatcher door). E15 matches the QueueEventBridge
            // doors' typed-reason routing for the same failure class.
            raw.startsWith("This server is converting the stream")
                || raw.startsWith("The stream delivered does not match")
                || raw.startsWith("Compressed DSD (")
                -> collapsedLeadingSentence(raw) to ErrorCode.NETWORK_PROBE_FAILED
            // The DSD cold-start door (SessionCreationDispatcher) dispatches ProbeFailureReason.userVisibleCopy()
            // for a StreamOpenOutcome.AuthRejected outcome — without this prefix
            // rule the copy fell through to the generic "Playback error [E07]"
            // fallback below, silently swallowing the auth fact. Three leading
            // sentences, one per auth-fact cohort (isAuthRejectionFact()): the
            // 401 copy ("declined this stream's authentication"), its 403 sibling
            // ("refused access to this stream"), and the realm-bearing
            // NetworkAuthRequired copy ("Authentication was declined by '$realm'")
            // — see ProbeFailureReason.NetworkAuthRejected's and
            // ProbeFailureReason.NetworkAuthRequired's own userVisibleCopy KDoc.
            // NETWORK_PROBE_FAILED per ErrorCode's own KDoc ("Network probe
            // failure (open, auth, codec, SSRF, transcoding)") — the same code
            // this door's TranscodingRejected sibling above already uses.
            // The 401 leading sentence is matched via ENROLLED_SERVER_AUTH_DECLINED_COPY
            // (collapsed to its own leading sentence) rather than a fourth
            // hand-rolled copy of the literal — this site, and the three
            // ProbeFailureReason.userVisibleCopy branches that share the
            // constant, cannot drift from each other.
            // The realm-bearing sentence matches neither arm above:
            // without this arm a realm-bearing NetworkAuthRequired halt collapsed to the generic
            // "Playback error [E07]" fallback, misreporting a genuine auth fact
            // as an unclassified error. Matched here via NETWORK_AUTH_REALM_DECLINED_LEAD
            // (the invariant fragment before the interpolated realm) for the same
            // drift-proofing reason as the 401 arm above.
            raw.startsWith(collapsedLeadingSentence(ENROLLED_SERVER_AUTH_DECLINED_COPY))
                || raw.startsWith("The server refused access to this stream.")
                || raw.startsWith(NETWORK_AUTH_REALM_DECLINED_LEAD)
                // The rejection-ladder's terse terminal
                // recap (TERMINAL_AUTH_HALT_RECAP, "Authentication continues to be
                // declined.") is a FOURTH auth-fact leading sentence this arm must
                // recognize. Without it the terse recap matched no arm and fell to
                // the generic "Playback error [E07]" else below — demoting a genuine
                // three-consecutive-auth-rejection halt to an unclassified error.
                // Keyed via collapsedLeadingSentence
                // for the same drift-proofing as the three siblings above.
                || raw.startsWith(collapsedLeadingSentence(TERMINAL_AUTH_HALT_RECAP))
                -> collapsedLeadingSentence(raw) to ErrorCode.NETWORK_PROBE_FAILED
            // Transport drain failure
            raw.contains("drain timeout") || raw.contains("drain_urb_wedged")
                || raw.contains("drain_device_lost")
                -> "USB transport stalled — restarting playback" to ErrorCode.DRAIN_TIMEOUT
            // Generic fallback — never show raw exception class name
            else -> "Playback error" to ErrorCode.PLAYBACK_ERROR
        }
        // Only include detail if the summary differs from raw (i.e., we actually humanized)
        val detail = if (summary == raw) null else raw
        // Stamp the structural halt-claim discriminator
        // ONCE, here, at the single derivation point. Matches ONLY the present-tense
        // halt-imperative family that infers to DAC_DISCONNECTED — both conditions
        // required so "No compatible tracks found. Playback halted." (which does NOT
        // start with "Playback halted" — it starts with "No compatible tracks" — and
        // infers to SKIP_ALL_EXHAUSTED) is never stamped. "Connection to DAC lost"
        // (also E01, a historical report) fails the startsWith check and stays false.
        val isHaltClaim = summary.startsWith("Playback halted") && code == ErrorCode.DAC_DISCONNECTED
        return EngineError(
            id = id,
            code = code,
            summary = "$summary [$code]",
            detail = detail,
            isHaltClaim = isHaltClaim,
        )
    }

    /** Infer error code from already-humanized messages that pass through. */
    private fun inferCodeFromHumanized(msg: String): String = when {
        msg.contains("Sacred Engine") -> ErrorCode.PERMISSION_DENIED
        msg.contains("No compatible profile") -> ErrorCode.NO_PROFILES
        msg.contains("No compatible tracks") -> ErrorCode.SKIP_ALL_EXHAUSTED
        msg.contains("Trial Canticle") -> ErrorCode.TRIAL_EXPIRED
        msg.contains("Audio focus") -> ErrorCode.AUDIO_FOCUS_DENIED
        // Fast-halt carve-out: DAC-disconnect halt messages
        // route to DAC_DISCONNECTED rather than falling through to generic PLAYBACK_ERROR.
        // Three message forms emitted by QEB:1936, SCD:484, SCD:485.
        msg.startsWith("Playback halted — connect a DAC") -> ErrorCode.DAC_DISCONNECTED
        msg.startsWith("Playback halted — DAC") -> ErrorCode.DAC_DISCONNECTED
        msg.contains("Track skipped") -> inferSkipCode(msg)
        else -> ErrorCode.PLAYBACK_ERROR
    }

    /** Infer skip code from track rejection message. */
    private fun inferSkipCode(msg: String): String = when {
        // The UNTYPED fallback for the creed's refusals, keyed on the shared
        // phrase every humanizeRejection arm of the creed carries ([ErrorCode.MODULATED_POLICY_PHRASE]);
        // first so no sibling substring can claim it. NOT retired: the typed door covers every
        // card the Engine builds from a track rejection, but `skipTrackAfterSourceRateRefusal` still
        // raises an untyped string when the launch's metadata is gone, and that string rides this arm.
        msg.contains(ErrorCode.MODULATED_POLICY_PHRASE) -> ErrorCode.SKIP_MODULATED_DSD
        // The Bit Perfect skip for a DAC whose advertised native DSD is all in a container the Engine cannot
        // send: its sentence carries no "native DSD" substring for the generic arm below, so it is bound to
        // E28 by the shared constant - ahead of the generic arms so none can claim it first.
        msg.contains(ErrorCode.UNSENDABLE_NATIVE_DSD_PHRASE) -> ErrorCode.SKIP_NO_NATIVE_DSD
        // The Wide output-choice skip (rate, depth or both), bound to E37 by the shared phrase;
        // before the generic arms so none can claim it (it would otherwise fall to SKIP_UNSUPPORTED).
        msg.contains(ErrorCode.WIDE_OUTPUT_TARGET_PHRASE) -> ErrorCode.SKIP_WIDE_OUTPUT_TARGET
        // The Wide policy's two typed refusals, bound to E38 / E39 by their shared phrases;
        // likewise ahead of the generic arms ("... ${n}-channel layout" and "native"/"DSD" wording must not reach them).
        msg.contains(ErrorCode.WIDE_NO_PCM_OUTPUT_PHRASE) -> ErrorCode.SKIP_WIDE_NO_PCM_OUTPUT
        msg.contains(ErrorCode.WIDE_NO_STEREO_MIXDOWN_PHRASE) -> ErrorCode.SKIP_WIDE_NO_STEREO_MIXDOWN
        msg.contains("does not support") && msg.contains("kHz") -> ErrorCode.SKIP_NO_RATE
        msg.contains("does not support") && msg.contains("ch") -> ErrorCode.SKIP_NO_CHANNEL
        msg.contains("Lossy sources") -> ErrorCode.SKIP_LOSSY_BIT_PERFECT
        msg.contains("no exact") -> ErrorCode.SKIP_NO_REGIME
        msg.contains("unsupported format") -> ErrorCode.SKIP_UNSUPPORTED
        msg.contains("packet capacity") -> ErrorCode.SKIP_PACKET_EXCEEDED
        msg.contains("blacklisted") -> ErrorCode.SKIP_BLACKLISTED
        msg.contains("no device profiles") -> ErrorCode.SKIP_NO_PROFILES
        msg.contains("buffer headroom") -> ErrorCode.SKIP_NO_HEADROOM
        // Multichannel-DSD-under-BP
        // rejection. Distinct from SKIP_NO_NATIVE_DSD for diagnostic clarity
        // (policy-doctrine mismatch vs. DAC-capability mismatch). MUST precede
        // the `native DSD` arm because the message contains the substring "DSD".
        msg.contains("Multichannel DSD") -> ErrorCode.SKIP_MULTICHANNEL_DSD
        msg.contains("native DSD") -> ErrorCode.SKIP_NO_NATIVE_DSD
        msg.contains("DoP carrier") -> ErrorCode.SKIP_NO_DOP
        else -> ErrorCode.SKIP_UNSUPPORTED
    }


    /**
     * Process an event and return commands for the adapter to execute.
     *
     * Usually returns 0 or 1 commands. Compound transitions (e.g. detach
     * during active session) may return 2.
     */
    @Synchronized
    fun onEvent(event: CoordinatorEvent): List<CoordinatorCommand> = when (event) {
        is CoordinatorEvent.DeviceAttached -> handleDeviceAttached(event)
        is CoordinatorEvent.DeviceDetached -> handleDeviceDetached()
        is CoordinatorEvent.PermissionGranted -> handlePermissionGranted()
        is CoordinatorEvent.PermissionDenied -> handlePermissionDenied()
        is CoordinatorEvent.ScanCompleted -> handleScanCompleted(event)
        is CoordinatorEvent.ScanFailed -> handleScanFailed(event)
        is CoordinatorEvent.StartRequested -> handleStartRequested()
        is CoordinatorEvent.StopRequested -> handleStopRequested()
        is CoordinatorEvent.SessionCreated -> handleSessionCreated()
        is CoordinatorEvent.SessionTerminated -> handleSessionTerminated(event)
    }

    /**
     * Build and return an immutable snapshot of the coordinator's current state.
     */
    @Synchronized
    fun snapshot(): CoordinatorSnapshot = CoordinatorSnapshot(
        hardwareState = hardwareState,
        connectionState = connectionState,
        profileState = profileState,
        sessionState = sessionState,
        deviceId = deviceId,
        deviceName = deviceName,
        hasProfiles = profileCount > 0,
        profileCount = profileCount,
        specSummary = specSummary,
        sessionSnapshot = sessionSnapshot,
        errors = _errors.toList(),
        detachOccurred = detachOccurred,
        isStartLawful = computeIsStartLawful(),
    )

    /**
     * Update the session snapshot passthrough.
     *
     * Called by the adapter when live session snapshots arrive.
     * The coordinator does not interpret session diagnostics —
     * this is a pure passthrough for inclusion in [snapshot].
     */
    @Synchronized
    fun updateSessionSnapshot(snapshot: SessionSnapshot?) {
        sessionSnapshot = snapshot
    }


    private fun handleDeviceAttached(event: CoordinatorEvent.DeviceAttached): List<CoordinatorCommand> {
        val commands = mutableListOf<CoordinatorCommand>()

        // Defensive: invalidate active session if somehow still running
        if (sessionState.isActive) {
            sessionState = CoordinatorSessionState.TERMINAL_ERROR
            commands += CoordinatorCommand.InvalidateSession
        }

        if (connectionState == ConnectionState.OPEN || connectionState == ConnectionState.INVALID) {
            commands += CoordinatorCommand.CloseConnection
        }

        hardwareState = HardwareState.DEVICE_ATTACHED_NO_PERMISSION
        connectionState = ConnectionState.ABSENT
        profileState = ProfileState.NOT_SCANNED

        if (sessionState.isTerminal) {
            sessionState = CoordinatorSessionState.ABSENT
        }
        // A held start does not survive a new device.
        startPendingAfterStop = false

        detachOccurred = false
        // Attach genuinely falsifies "connect a DAC to resume" state claims — the DAC
        // is physically back. Selective clear ONLY, not a bulk clearErrors():
        // skip evidence, historical reports ("Connection to DAC lost"), and all
        // other entries SURVIVE replug (the error bubbles exist to preserve the
        // per-file skip ledger and historical reports).
        clearErrorsMatching { it.isHaltClaim }
        specSummary = null
        profileCount = 0
        sessionSnapshot = null

        deviceId = event.deviceId
        deviceName = event.deviceName

        commands += CoordinatorCommand.RequestPermission
        return commands
    }

    private fun handleDeviceDetached(): List<CoordinatorCommand> {
        val commands = mutableListOf<CoordinatorCommand>()

        hardwareState = HardwareState.NO_DEVICE
        detachOccurred = true

        if (connectionState == ConnectionState.OPEN) {
            connectionState = ConnectionState.INVALID
            commands += CoordinatorCommand.CloseConnection
        }

        if (sessionState.isActive) {
            sessionState = CoordinatorSessionState.TERMINAL_ERROR
            commands += CoordinatorCommand.InvalidateSession
        }
        // The DAC is gone; a held start has nothing to start.
        startPendingAfterStop = false

        profileState = ProfileState.NOT_SCANNED
        specSummary = null
        profileCount = 0

        return commands
    }

    private fun handlePermissionGranted(): List<CoordinatorCommand> {
        // Guard: only valid when device is attached and awaiting permission
        if (hardwareState != HardwareState.DEVICE_ATTACHED_NO_PERMISSION) {
            return emptyList()
        }
        hardwareState = HardwareState.DEVICE_ATTACHED_PERMITTED
        return listOf(CoordinatorCommand.OpenConnectionAndScan)
    }

    private fun handlePermissionDenied(): List<CoordinatorCommand> {
        // Guard: only valid when device is attached and awaiting permission
        if (hardwareState != HardwareState.DEVICE_ATTACHED_NO_PERMISSION) {
            return emptyList()
        }
        hardwareState = HardwareState.DEVICE_ATTACHED_PERMISSION_DENIED
        addError(EngineError(
            id = errorIdCounter++,
            code = ErrorCode.PERMISSION_DENIED,
            summary = "The Sacred Engine has been denied communion with your device [${ErrorCode.PERMISSION_DENIED}]",
        ))
        return emptyList()
    }

    private fun handleScanCompleted(event: CoordinatorEvent.ScanCompleted): List<CoordinatorCommand> {
        connectionState = ConnectionState.OPEN
        profileState = ProfileState.SCANNED
        profileCount = event.profiles.size
        specSummary = event.spec?.let {
            "rate=${it.sampleRateHz} ch=${it.channelCount} " +
                "sub=${it.subslotSize} bit=${it.bitResolution} " +
                "sync=${it.syncType}"
        }

        if (event.profiles.isEmpty() || event.spec == null) {
            addError(EngineError(
                id = errorIdCounter++,
                code = ErrorCode.NO_PROFILES,
                summary = "No compatible profile [${ErrorCode.NO_PROFILES}]",
            ))
        } else {
            // A successful scan falsifies
            // no-profile/scan-failure claims and any surviving halt claims;
            // everything else (skip evidence, historical reports) persists
            // until dismissed — selective clear, not a bulk clearErrors().
            clearErrorsMatching {
                it.isHaltClaim || it.code == ErrorCode.NO_PROFILES || it.code == ErrorCode.SCAN_FAILED
            }
        }

        return emptyList()
    }

    private fun handleScanFailed(event: CoordinatorEvent.ScanFailed): List<CoordinatorCommand> {
        profileState = ProfileState.SCAN_FAILED
        addError(EngineError(
            id = errorIdCounter++,
            code = ErrorCode.SCAN_FAILED,
            summary = "Device scan failed [${ErrorCode.SCAN_FAILED}]",
            detail = event.reason,
        ))
        return emptyList()
    }

    /**
     * StartRequested.
     *
     * In STOPPING the request is HELD, not refused: the predecessor's terminal
     * has not arrived yet, so the machine cannot lawfully start, but the tap is
     * the listener's and must not be lost. [handleSessionTerminated] re-issues
     * it after the terminal transition. The hold is taken before the lawfulness
     * check — every other refusal reason is evaluated at re-issue time, when it
     * is current. Refusal in STARTING / RUNNING is unchanged.
     *
     * A lawful start mints the next launch epoch and carries it on the command;
     * the dispatcher names its `Launch` by it and asks [isLaunchAborted] at entry.
     */
    private fun handleStartRequested(): List<CoordinatorCommand> {
        if (sessionState == CoordinatorSessionState.STOPPING) {
            startPendingAfterStop = true
            return emptyList()
        }
        if (!computeIsStartLawful()) {
            val reason = startRefusalReason()
            addError(EngineError(
                id = errorIdCounter++,
                code = ErrorCode.START_REFUSED,
                summary = "$reason [${ErrorCode.START_REFUSED}]",
                detail = null,
            ))
            return emptyList()
        }
        sessionState = CoordinatorSessionState.STARTING
        launchEpoch += 1
        return listOf(CoordinatorCommand.CreateSession(launchEpoch))
    }

    /**
     * StopRequested.
     *
     * A stop that interrupts a STARTING launch records that launch's epoch as
     * aborted, so a `CreateSession` whose synchronous entry has not yet run (or
     * whose guard did not yet exist when the StopSession's cancel swept) learns
     * at entry that it is already superseded. A stop in any state clears a held
     * start: the listener's latest intent is to stop.
     */
    private fun handleStopRequested(): List<CoordinatorCommand> {
        startPendingAfterStop = false
        if (sessionState == CoordinatorSessionState.RUNNING ||
            sessionState == CoordinatorSessionState.STARTING
        ) {
            if (sessionState == CoordinatorSessionState.STARTING) {
                abortedLaunchEpoch = launchEpoch
            }
            sessionState = CoordinatorSessionState.STOPPING
            return listOf(CoordinatorCommand.StopSession)
        }
        return emptyList()
    }

    /**
     * SessionCreated (the FSM is the filter).
     *
     * Accepted only in STARTING. A build that published after its launch was
     * stopped (STOPPING) or after the machine already moved on is dropped here:
     * no transition, no `StartSession`. The launch itself reports CANCELLED
     * through its own terminal gate; the SLM's stop already reached the session.
     * The coordinator carries no Android framework dependency (class contract),
     * so the drop is witnessed in the log by the dispatcher's CANCELLED
     * publication (section 5 of `installBuild`), not here.
     */
    private fun handleSessionCreated(): List<CoordinatorCommand> {
        if (sessionState != CoordinatorSessionState.STARTING) {
            return emptyList()
        }
        sessionState = CoordinatorSessionState.RUNNING
        return listOf(CoordinatorCommand.StartSession)
    }

    /**
     * Whether the launch named by [epoch] was interrupted by a StopSession while
     * it was still STARTING. True only for that one epoch;
     * a later launch is a fresh epoch and is never marked by an older stop.
     */
    @Synchronized
    fun isLaunchAborted(epoch: Long): Boolean = epoch != 0L && epoch == abortedLaunchEpoch

    /**
     * SessionTerminated. After the terminal transition, a start held during
     * STOPPING is re-issued through [handleStartRequested], so the
     * successor's `CreateSession(epoch + 1)` is emitted from inside the same
     * `onEvent` that consumed the predecessor's terminal — on the caller's
     * thread, outside every engine lock (the dispatcher's `publishTerminal`
     * is never invoked under `installLock`).
     */
    private fun handleSessionTerminated(event: CoordinatorEvent.SessionTerminated): List<CoordinatorCommand> {
        sessionState = when (event.outcome) {
            SessionOutcome.COMPLETED -> CoordinatorSessionState.TERMINAL_COMPLETED
            SessionOutcome.CANCELLED -> CoordinatorSessionState.TERMINAL_CANCELLED
            SessionOutcome.ERROR -> CoordinatorSessionState.TERMINAL_ERROR
            SessionOutcome.PAUSE_DRAIN_FAILURE -> CoordinatorSessionState.TERMINAL_ERROR
            // SKIPPED arrives via CoordinatorEvent from
            // six production sites that dispatch post-StartRequested in the
            // rejection-counted ladder:
            //   First three sites:
            //   - QueueEventBridge outer-catch — below-threshold arm only (the halt arm
            //     dispatches CoordinatorEvent.SessionTerminated(ERROR) instead)
            //   - SessionCreationDispatcher DSD-DSP-override rejection (below-threshold)
            //   - SessionCreationDispatcher baseline-reclassify rejection (below-threshold)
            //   Last three sites (all in SessionCreationDispatcher.executeCreateSession):
            //   - spec null guard (getSessionOverrideSpec ?: currentSpec)
            //   - matching USB profile null guard
            //   - post-SET_CUR scanRate null guard
            // The currentDevice + currentConnection null guards (SCD:1325, :1333) and
            // QEB:1925 null-spec entry guard fast-halt instead of laddering — they dispatch
            // CoordinatorEvent.SessionTerminated(ERROR) directly on first occurrence (DAC
            // truly gone = terminal for the queue, no point trying the next track). They
            // do NOT emit CoordinatorEvent SKIPPED at all. See fast-halt carve-out at
            // QueueEventBridge.kt:1928, SessionCreationDispatcher.kt:1325/1333.
            // Pre-StartRequested QEB sites (probe-fail, pipeline-fail, the QueueEventBridge reclassify rejection)
            // dispatch QueueEvent.SessionTerminated(SKIPPED) ONLY on below-threshold —
            // they do NOT emit CoordinatorEvent SKIPPED, since sessionState == ABSENT
            // and there is no FSM to unwind. Routing here only fires for the six
            // post-StartRequested SKIPPED emitters above.
            // Routing to TERMINAL_COMPLETED unwinds the FSM identically to natural
            // completion — same isTerminal semantics, same computeIsStartLawful behavior.
            SessionOutcome.SKIPPED -> CoordinatorSessionState.TERMINAL_COMPLETED
        }
        if (event.error != null) {
            addError(event.error)
        }
        if (startPendingAfterStop) {
            startPendingAfterStop = false
            return handleStartRequested()
        }
        return emptyList()
    }


    private fun computeIsStartLawful(): Boolean =
        hardwareState == HardwareState.DEVICE_ATTACHED_PERMITTED &&
            connectionState == ConnectionState.OPEN &&
            profileState == ProfileState.SCANNED &&
            profileCount > 0 &&
            specSummary != null &&
            (sessionState == CoordinatorSessionState.ABSENT || sessionState.isTerminal)

    private fun startRefusalReason(): String = when {
        hardwareState != HardwareState.DEVICE_ATTACHED_PERMITTED ->
            "DAC not connected or permission not granted"
        connectionState != ConnectionState.OPEN ->
            "DAC connection not established"
        profileState != ProfileState.SCANNED ->
            "DAC profiles not yet loaded"
        profileCount <= 0 ->
            "No compatible audio profiles found"
        specSummary == null ->
            "No format compatible with current track"
        sessionState.isActive ->
            "A session is already running"
        else -> "Playback not possible"
    }
}
