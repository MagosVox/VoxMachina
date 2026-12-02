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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.engine.session.SessionSnapshot
import com.voxmachinaaudio.player.engine.session.SessionState
import com.voxmachinaaudio.player.engine.session.StreamingSession
import com.voxmachinaaudio.player.engine.session.SessionDiagnostics
import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.ErrorCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure Kotlin tests for [PlaybackCoordinator].
 *
 * No Android dependencies, no mocking framework.
 * Tests feed events and assert state transitions, snapshots, and emitted commands.
 */
class PlaybackCoordinatorTest {

    // ---- Helpers ----

    private fun newCoordinator() = PlaybackCoordinator()

    private fun fakeProfile() = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 1,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        maxPacketSize = 294,
        sampleRates = setOf(48000),
    )

    private fun fakeSpec() = StreamSpec(
        sampleRateHz = 48000,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 294,
    )

    private fun fakeSession() = object : StreamingSession {
        override val state: StateFlow<SessionState> = MutableStateFlow(SessionState.IDLE)
        override val snapshots: StateFlow<SessionSnapshot?> = MutableStateFlow(null)
        override fun start() {}
        override fun stop() {}
        override fun pause() {}
        override fun resume() {}
        override fun seekTo(framePosition: Long) {}
        override fun terminalOutcome(): SessionOutcome? = null
        override fun lastError(): String? = null
    }

    private fun fakeSessionSnapshot() = SessionSnapshot(
        transport = TransportDiagnostics(
            packetLengthBytes = 288,
            totalBytesWritten = 1000L,
            totalFramesWritten = 500L,
            writeCount = 10L,
            lastError = "",
        ),
        session = SessionDiagnostics(
            framesEmitted = 500,
            targetFrames = 48000,
            elapsedMs = 100,
            framesPerChunk = 480, // 48kHz / 100 — matches PacedStreamingSession.framesPerChunkForSampleRate(48000)
            driftNs = 0,
            peakDriftNs = 0,
            lateChunkCount = 0,
        ),
    )

    /** Drive coordinator through attach → permission → scan → ready. */
    private fun driveToReady(c: PlaybackCoordinator): PlaybackCoordinator {
        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))
        c.onEvent(CoordinatorEvent.PermissionGranted)
        c.onEvent(CoordinatorEvent.ScanCompleted(listOf(fakeProfile()), fakeSpec()))
        return c
    }

    /** Drive coordinator through attach → permission → scan → start → created → running. */
    private fun driveToRunning(c: PlaybackCoordinator): PlaybackCoordinator {
        driveToReady(c)
        c.onEvent(CoordinatorEvent.StartRequested)
        c.onEvent(CoordinatorEvent.SessionCreated(fakeSession()))
        return c
    }

    // ==== A. Attach/detach tests ====

    @Test
    fun `initial state is NO_DEVICE, ABSENT, NOT_SCANNED, ABSENT`() {
        val c = newCoordinator()
        val s = c.snapshot()
        assertEquals(HardwareState.NO_DEVICE, s.hardwareState)
        assertEquals(ConnectionState.ABSENT, s.connectionState)
        assertEquals(ProfileState.NOT_SCANNED, s.profileState)
        assertEquals(CoordinatorSessionState.ABSENT, s.sessionState)
        assertNull(s.deviceId)
        assertNull(s.deviceName)
        assertFalse(s.isStartLawful)
        assertFalse(s.detachOccurred)
        assertTrue(s.errors.isEmpty())
    }

    @Test
    fun `DeviceAttached transitions to NO_PERMISSION and emits RequestPermission`() {
        val c = newCoordinator()
        val cmds = c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))
        val s = c.snapshot()

        assertEquals(listOf(CoordinatorCommand.RequestPermission), cmds)
        assertEquals(HardwareState.DEVICE_ATTACHED_NO_PERMISSION, s.hardwareState)
        assertEquals("dev1", s.deviceId)
        assertEquals("Test Device", s.deviceName)
    }

    @Test
    fun `DeviceDetached from NO_DEVICE is idempotent`() {
        val c = newCoordinator()
        val cmds = c.onEvent(CoordinatorEvent.DeviceDetached)
        val s = c.snapshot()

        assertTrue(cmds.isEmpty())
        assertEquals(HardwareState.NO_DEVICE, s.hardwareState)
        assertTrue(s.detachOccurred)
    }

    @Test
    fun `DeviceDetached from PERMITTED sets NO_DEVICE and detachOccurred`() {
        val c = newCoordinator()
        driveToReady(c)
        val cmds = c.onEvent(CoordinatorEvent.DeviceDetached)
        val s = c.snapshot()

        assertTrue(cmds.contains(CoordinatorCommand.CloseConnection))
        assertEquals(HardwareState.NO_DEVICE, s.hardwareState)
        assertTrue(s.detachOccurred)
    }

    @Test
    fun `DeviceDetached clears profiles and spec`() {
        val c = newCoordinator()
        driveToReady(c)

        // Verify profiles exist before detach
        val before = c.snapshot()
        assertTrue(before.hasProfiles)
        assertTrue(before.profileCount > 0)
        assertNotNull(before.specSummary)

        c.onEvent(CoordinatorEvent.DeviceDetached)
        val after = c.snapshot()

        assertEquals(ProfileState.NOT_SCANNED, after.profileState)
        assertFalse(after.hasProfiles)
        assertEquals(0, after.profileCount)
        assertNull(after.specSummary)
    }

    @Test
    fun `reattach after detach yields fresh state`() {
        val c = newCoordinator()
        driveToReady(c)
        c.onEvent(CoordinatorEvent.DeviceDetached)

        // Reattach — includes defensive CloseConnection for stale INVALID connection
        val cmds = c.onEvent(CoordinatorEvent.DeviceAttached("dev2", "New Device"))
        val s = c.snapshot()

        assertTrue(cmds.contains(CoordinatorCommand.CloseConnection))
        assertTrue(cmds.contains(CoordinatorCommand.RequestPermission))
        assertEquals(HardwareState.DEVICE_ATTACHED_NO_PERMISSION, s.hardwareState)
        assertEquals(ConnectionState.ABSENT, s.connectionState)
        assertEquals(ProfileState.NOT_SCANNED, s.profileState)
        assertEquals(CoordinatorSessionState.ABSENT, s.sessionState)
        assertFalse(s.detachOccurred)
        assertTrue(s.errors.isEmpty())
        assertEquals("dev2", s.deviceId)
        assertEquals("New Device", s.deviceName)
    }

    // ==== B. Permission tests ====

    @Test
    fun `PermissionGranted transitions to PERMITTED and emits OpenConnectionAndScan`() {
        val c = newCoordinator()
        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))
        val cmds = c.onEvent(CoordinatorEvent.PermissionGranted)
        val s = c.snapshot()

        assertEquals(listOf(CoordinatorCommand.OpenConnectionAndScan), cmds)
        assertEquals(HardwareState.DEVICE_ATTACHED_PERMITTED, s.hardwareState)
    }

    @Test
    fun `PermissionDenied transitions to PERMISSION_DENIED with error`() {
        val c = newCoordinator()
        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))
        val cmds = c.onEvent(CoordinatorEvent.PermissionDenied)
        val s = c.snapshot()

        assertTrue(cmds.isEmpty())
        assertEquals(HardwareState.DEVICE_ATTACHED_PERMISSION_DENIED, s.hardwareState)
        assertTrue(s.errors.any { it.summary.contains("Sacred Engine") })
    }

    @Test
    fun `PermissionGranted while NO_DEVICE is no-op`() {
        val c = newCoordinator()
        val cmds = c.onEvent(CoordinatorEvent.PermissionGranted)

        assertTrue(cmds.isEmpty())
        assertEquals(HardwareState.NO_DEVICE, c.snapshot().hardwareState)
    }

    @Test
    fun `PermissionDenied while NO_DEVICE is no-op`() {
        val c = newCoordinator()
        val cmds = c.onEvent(CoordinatorEvent.PermissionDenied)

        assertTrue(cmds.isEmpty())
        assertEquals(HardwareState.NO_DEVICE, c.snapshot().hardwareState)
        assertTrue(c.snapshot().errors.isEmpty())
    }

    // ==== C. Connection/scanning tests ====

    @Test
    fun `ScanCompleted with profiles sets SCANNED, OPEN, isStartLawful`() {
        val c = newCoordinator()
        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))
        c.onEvent(CoordinatorEvent.PermissionGranted)
        val cmds = c.onEvent(CoordinatorEvent.ScanCompleted(listOf(fakeProfile()), fakeSpec()))
        val s = c.snapshot()

        assertTrue(cmds.isEmpty())
        assertEquals(ProfileState.SCANNED, s.profileState)
        assertEquals(ConnectionState.OPEN, s.connectionState)
        assertTrue(s.hasProfiles)
        assertEquals(1, s.profileCount)
        assertNotNull(s.specSummary)
        assertTrue(s.isStartLawful)
        assertTrue(s.errors.isEmpty())
    }

    @Test
    fun `ScanCompleted with empty profiles sets SCANNED but not startLawful`() {
        val c = newCoordinator()
        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))
        c.onEvent(CoordinatorEvent.PermissionGranted)
        c.onEvent(CoordinatorEvent.ScanCompleted(emptyList(), null))
        val s = c.snapshot()

        assertEquals(ProfileState.SCANNED, s.profileState)
        assertEquals(ConnectionState.OPEN, s.connectionState)
        assertFalse(s.hasProfiles)
        assertEquals(0, s.profileCount)
        assertFalse(s.isStartLawful)
        assertTrue(s.errors.any { it.summary.contains("No compatible") })
    }

    @Test
    fun `ScanFailed sets SCAN_FAILED with error`() {
        val c = newCoordinator()
        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))
        c.onEvent(CoordinatorEvent.PermissionGranted)
        c.onEvent(CoordinatorEvent.ScanFailed("Descriptor parse error"))
        val s = c.snapshot()

        assertEquals(ProfileState.SCAN_FAILED, s.profileState)
        assertTrue(s.errors.any { it.summary.contains("scan failed") && it.detail?.contains("Descriptor parse error") == true })
        assertFalse(s.isStartLawful)
    }

    // ==== D. Session lifecycle tests ====

    @Test
    fun `StartRequested when lawful transitions to STARTING and emits CreateSession`() {
        val c = newCoordinator()
        driveToReady(c)
        val cmds = c.onEvent(CoordinatorEvent.StartRequested)
        val s = c.snapshot()

        assertEquals(listOf(CoordinatorCommand.CreateSession(epoch = 1L)), cmds)
        assertEquals(CoordinatorSessionState.STARTING, s.sessionState)
    }

    @Test
    fun `StartRequested when not lawful is refused with error`() {
        val c = newCoordinator()
        // No device attached — not lawful
        val cmds = c.onEvent(CoordinatorEvent.StartRequested)
        val s = c.snapshot()

        assertTrue(cmds.isEmpty())
        assertEquals(CoordinatorSessionState.ABSENT, s.sessionState)
        assertTrue(s.errors.isNotEmpty())
        assertTrue(s.errors.any { it.summary.contains("DAC") || it.summary.contains("not possible") || it.summary.contains("session") })
    }

    @Test
    fun `SessionCreated transitions to RUNNING and emits StartSession`() {
        val c = newCoordinator()
        driveToReady(c)
        c.onEvent(CoordinatorEvent.StartRequested)
        val cmds = c.onEvent(CoordinatorEvent.SessionCreated(fakeSession()))
        val s = c.snapshot()

        assertEquals(listOf(CoordinatorCommand.StartSession), cmds)
        assertEquals(CoordinatorSessionState.RUNNING, s.sessionState)
    }

    @Test
    fun `StopRequested when RUNNING transitions to STOPPING and emits StopSession`() {
        val c = newCoordinator()
        driveToRunning(c)
        val cmds = c.onEvent(CoordinatorEvent.StopRequested)
        val s = c.snapshot()

        assertEquals(listOf(CoordinatorCommand.StopSession), cmds)
        assertEquals(CoordinatorSessionState.STOPPING, s.sessionState)
    }

    @Test
    fun `StopRequested when ABSENT is idempotent`() {
        val c = newCoordinator()
        val cmds = c.onEvent(CoordinatorEvent.StopRequested)

        assertTrue(cmds.isEmpty())
        assertEquals(CoordinatorSessionState.ABSENT, c.snapshot().sessionState)
    }

    @Test
    fun `duplicate StartRequested while RUNNING is refused`() {
        val c = newCoordinator()
        driveToRunning(c)
        val cmds = c.onEvent(CoordinatorEvent.StartRequested)
        val s = c.snapshot()

        assertTrue(cmds.isEmpty())
        assertEquals(CoordinatorSessionState.RUNNING, s.sessionState)
        assertTrue(s.errors.isNotEmpty())
        assertTrue(s.errors.any { it.summary.contains("DAC") || it.summary.contains("not possible") || it.summary.contains("session") })
    }

    // ==== E. Detach during session tests ====

    @Test
    fun `DeviceDetached while RUNNING emits InvalidateSession and CloseConnection`() {
        val c = newCoordinator()
        driveToRunning(c)
        val cmds = c.onEvent(CoordinatorEvent.DeviceDetached)
        val s = c.snapshot()

        assertTrue(cmds.contains(CoordinatorCommand.InvalidateSession))
        assertTrue(cmds.contains(CoordinatorCommand.CloseConnection))
        assertEquals(CoordinatorSessionState.TERMINAL_ERROR, s.sessionState)
        assertEquals(HardwareState.NO_DEVICE, s.hardwareState)
        assertTrue(s.detachOccurred)
    }

    @Test
    fun `DeviceDetached while STARTING emits InvalidateSession and CloseConnection`() {
        val c = newCoordinator()
        driveToReady(c)
        c.onEvent(CoordinatorEvent.StartRequested)
        // Session is STARTING but not yet RUNNING
        val cmds = c.onEvent(CoordinatorEvent.DeviceDetached)
        val s = c.snapshot()

        assertTrue(cmds.contains(CoordinatorCommand.InvalidateSession))
        assertTrue(cmds.contains(CoordinatorCommand.CloseConnection))
        assertEquals(CoordinatorSessionState.TERMINAL_ERROR, s.sessionState)
        assertEquals(HardwareState.NO_DEVICE, s.hardwareState)
    }

    @Test
    fun `after detach during session snapshot shows correct state`() {
        val c = newCoordinator()
        driveToRunning(c)
        c.onEvent(CoordinatorEvent.DeviceDetached)
        val s = c.snapshot()

        assertTrue(s.detachOccurred)
        assertEquals(CoordinatorSessionState.TERMINAL_ERROR, s.sessionState)
        assertEquals(HardwareState.NO_DEVICE, s.hardwareState)
        assertEquals(ConnectionState.INVALID, s.connectionState)
        assertFalse(s.isStartLawful)
    }

    @Test
    fun `StartRequested after detach is refused`() {
        val c = newCoordinator()
        driveToRunning(c)
        c.onEvent(CoordinatorEvent.DeviceDetached)
        val cmds = c.onEvent(CoordinatorEvent.StartRequested)

        assertTrue(cmds.isEmpty())
        assertTrue(c.snapshot().errors.isNotEmpty())
    }

    @Test
    fun `reattach after detach during session yields clean state`() {
        val c = newCoordinator()
        driveToRunning(c)
        c.onEvent(CoordinatorEvent.DeviceDetached)

        val cmds = c.onEvent(CoordinatorEvent.DeviceAttached("dev2", "New Device"))
        val s = c.snapshot()

        assertTrue(cmds.contains(CoordinatorCommand.RequestPermission))
        assertEquals(HardwareState.DEVICE_ATTACHED_NO_PERMISSION, s.hardwareState)
        assertEquals(ConnectionState.ABSENT, s.connectionState)
        assertEquals(ProfileState.NOT_SCANNED, s.profileState)
        assertEquals(CoordinatorSessionState.ABSENT, s.sessionState)
        assertFalse(s.detachOccurred)
        assertTrue(s.errors.isEmpty())
    }

    // ==== F. Completion/failure tests ====

    @Test
    fun `SessionTerminated COMPLETED sets TERMINAL_COMPLETED, hardware unchanged`() {
        val c = newCoordinator()
        driveToRunning(c)
        val cmds = c.onEvent(
            CoordinatorEvent.SessionTerminated(SessionOutcome.COMPLETED, null)
        )
        val s = c.snapshot()

        assertTrue(cmds.isEmpty())
        assertEquals(CoordinatorSessionState.TERMINAL_COMPLETED, s.sessionState)
        assertEquals(HardwareState.DEVICE_ATTACHED_PERMITTED, s.hardwareState)
        assertEquals(ConnectionState.OPEN, s.connectionState)
        assertEquals(ProfileState.SCANNED, s.profileState)
    }

    @Test
    fun `SessionTerminated ERROR sets TERMINAL_ERROR with error`() {
        val c = newCoordinator()
        driveToRunning(c)
        val cmds = c.onEvent(
            CoordinatorEvent.SessionTerminated(SessionOutcome.ERROR, "Write failed")
        )
        val s = c.snapshot()

        assertTrue(cmds.isEmpty())
        assertEquals(CoordinatorSessionState.TERMINAL_ERROR, s.sessionState)
        assertTrue(s.errors.any { it.detail?.contains("Write failed") == true || it.summary.contains("Playback error") })
        // Hardware still present
        assertEquals(HardwareState.DEVICE_ATTACHED_PERMITTED, s.hardwareState)
    }

    @Test
    fun `after completion with device present isStartLawful is true`() {
        val c = newCoordinator()
        driveToRunning(c)
        c.onEvent(CoordinatorEvent.SessionTerminated(SessionOutcome.COMPLETED, null))
        val s = c.snapshot()

        assertTrue(s.isStartLawful)
    }

    @Test
    fun `SessionTerminated CANCELLED sets TERMINAL_CANCELLED`() {
        val c = newCoordinator()
        driveToRunning(c)
        c.onEvent(CoordinatorEvent.SessionTerminated(SessionOutcome.CANCELLED, null))
        val s = c.snapshot()

        assertEquals(CoordinatorSessionState.TERMINAL_CANCELLED, s.sessionState)
        assertTrue(s.isStartLawful)
    }

    // ==== G. Snapshot truth tests ====

    @Test
    fun `snapshot reflects correct state at each transition`() {
        val c = newCoordinator()

        // Initial
        var s = c.snapshot()
        assertEquals(HardwareState.NO_DEVICE, s.hardwareState)
        assertFalse(s.isStartLawful)

        // After attach
        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))
        s = c.snapshot()
        assertEquals(HardwareState.DEVICE_ATTACHED_NO_PERMISSION, s.hardwareState)
        assertFalse(s.isStartLawful)

        // After permission
        c.onEvent(CoordinatorEvent.PermissionGranted)
        s = c.snapshot()
        assertEquals(HardwareState.DEVICE_ATTACHED_PERMITTED, s.hardwareState)
        assertFalse(s.isStartLawful) // Not yet scanned

        // After scan
        c.onEvent(CoordinatorEvent.ScanCompleted(listOf(fakeProfile()), fakeSpec()))
        s = c.snapshot()
        assertTrue(s.isStartLawful)

        // After start
        c.onEvent(CoordinatorEvent.StartRequested)
        s = c.snapshot()
        assertEquals(CoordinatorSessionState.STARTING, s.sessionState)
        assertFalse(s.isStartLawful) // Active session

        // After session created
        c.onEvent(CoordinatorEvent.SessionCreated(fakeSession()))
        s = c.snapshot()
        assertEquals(CoordinatorSessionState.RUNNING, s.sessionState)
        assertFalse(s.isStartLawful) // Active session

        // After completion
        c.onEvent(CoordinatorEvent.SessionTerminated(SessionOutcome.COMPLETED, null))
        s = c.snapshot()
        assertEquals(CoordinatorSessionState.TERMINAL_COMPLETED, s.sessionState)
        assertTrue(s.isStartLawful) // Ready for new session
    }

    @Test
    fun `isStartLawful only true under correct preconditions`() {
        val c = newCoordinator()

        // No device
        assertFalse(c.snapshot().isStartLawful)

        // Attached, no permission
        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test"))
        assertFalse(c.snapshot().isStartLawful)

        // Permission denied
        c.onEvent(CoordinatorEvent.PermissionDenied)
        assertFalse(c.snapshot().isStartLawful)
    }

    @Test
    fun `deviceId and deviceName set and cleared correctly`() {
        val c = newCoordinator()

        // Initially null
        assertNull(c.snapshot().deviceId)
        assertNull(c.snapshot().deviceName)

        // Set on attach
        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Device One"))
        assertEquals("dev1", c.snapshot().deviceId)
        assertEquals("Device One", c.snapshot().deviceName)

        // Preserved on detach (device identity remains for diagnostics)
        c.onEvent(CoordinatorEvent.DeviceDetached)
        assertEquals("dev1", c.snapshot().deviceId)

        // Overwritten on new attach
        c.onEvent(CoordinatorEvent.DeviceAttached("dev2", "Device Two"))
        assertEquals("dev2", c.snapshot().deviceId)
        assertEquals("Device Two", c.snapshot().deviceName)
    }

    @Test
    fun `sessionSnapshot passthrough works`() {
        val c = newCoordinator()
        assertNull(c.snapshot().sessionSnapshot)

        val snap = fakeSessionSnapshot()
        c.updateSessionSnapshot(snap)
        assertEquals(snap, c.snapshot().sessionSnapshot)

        c.updateSessionSnapshot(null)
        assertNull(c.snapshot().sessionSnapshot)
    }

    // ==== H. Non-regression ====

    @Test
    fun `StopRequested during STOPPING is idempotent`() {
        val c = newCoordinator()
        driveToRunning(c)
        c.onEvent(CoordinatorEvent.StopRequested) // → STOPPING
        val cmds = c.onEvent(CoordinatorEvent.StopRequested) // duplicate

        assertTrue(cmds.isEmpty())
        assertEquals(CoordinatorSessionState.STOPPING, c.snapshot().sessionState)
    }

    @Test
    fun `PermissionGranted after already PERMITTED is no-op`() {
        val c = newCoordinator()
        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test"))
        c.onEvent(CoordinatorEvent.PermissionGranted) // → PERMITTED
        val cmds = c.onEvent(CoordinatorEvent.PermissionGranted) // duplicate

        assertTrue(cmds.isEmpty())
        assertEquals(HardwareState.DEVICE_ATTACHED_PERMITTED, c.snapshot().hardwareState)
    }

    @Test
    fun `DeviceAttached while session active defensively invalidates`() {
        val c = newCoordinator()
        driveToRunning(c)
        val cmds = c.onEvent(CoordinatorEvent.DeviceAttached("dev2", "New Device"))

        assertTrue(cmds.contains(CoordinatorCommand.InvalidateSession))
        assertTrue(cmds.contains(CoordinatorCommand.CloseConnection))
        assertTrue(cmds.contains(CoordinatorCommand.RequestPermission))
        assertEquals(CoordinatorSessionState.ABSENT, c.snapshot().sessionState)
    }

    @Test
    fun `second session after first completes works correctly`() {
        val c = newCoordinator()
        driveToRunning(c)

        // Complete first session
        c.onEvent(CoordinatorEvent.SessionTerminated(SessionOutcome.COMPLETED, null))
        assertTrue(c.snapshot().isStartLawful)

        // Start second session
        val cmds = c.onEvent(CoordinatorEvent.StartRequested)
        assertEquals(listOf(CoordinatorCommand.CreateSession(epoch = 2L)), cmds)
        assertEquals(CoordinatorSessionState.STARTING, c.snapshot().sessionState)

        // Created and running
        c.onEvent(CoordinatorEvent.SessionCreated(fakeSession()))
        assertEquals(CoordinatorSessionState.RUNNING, c.snapshot().sessionState)

        // Complete second session
        c.onEvent(CoordinatorEvent.SessionTerminated(SessionOutcome.COMPLETED, null))
        assertEquals(CoordinatorSessionState.TERMINAL_COMPLETED, c.snapshot().sessionState)
        assertTrue(c.snapshot().isStartLawful)
    }

    @Test
    fun `ScanCompleted with profiles but null spec sets error`() {
        val c = newCoordinator()
        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test"))
        c.onEvent(CoordinatorEvent.PermissionGranted)
        c.onEvent(CoordinatorEvent.ScanCompleted(listOf(fakeProfile()), null))
        val s = c.snapshot()

        assertTrue(s.errors.any { it.summary.contains("No compatible") })
        assertFalse(s.isStartLawful)
    }

    @Test
    fun `StopRequested during STARTING transitions to STOPPING`() {
        val c = newCoordinator()
        driveToReady(c)
        c.onEvent(CoordinatorEvent.StartRequested)
        assertEquals(CoordinatorSessionState.STARTING, c.snapshot().sessionState)

        val cmds = c.onEvent(CoordinatorEvent.StopRequested)
        assertEquals(listOf(CoordinatorCommand.StopSession), cmds)
        assertEquals(CoordinatorSessionState.STOPPING, c.snapshot().sessionState)
    }

    // ---- The Clear Voice II: Litany of Clarity — humanization gap tests ----

    @Test
    fun `class-prefixed native transport write is humanized to DAC lost`() {
        val c = newCoordinator()
        c.addError("IllegalStateException: Native transport write failed: submit_failed_errno=19")
        val err = c.snapshot().errors.first()
        assertTrue(err.summary.contains("Connection to DAC lost"))
        assertTrue(err.summary.contains(ErrorCode.DAC_DISCONNECTED))
    }

    @Test
    fun `class-prefixed decoder starvation is humanized to file unreadable`() {
        val c = newCoordinator()
        c.addError("IllegalStateException: Decoder starvation: no frames for 5.0s")
        val err = c.snapshot().errors.first()
        assertTrue(err.summary.contains("File unreadable"))
        assertTrue(err.summary.contains(ErrorCode.FILE_UNREADABLE))
    }

    @Test
    fun `DoP write failure is humanized to DAC lost`() {
        val c = newCoordinator()
        c.addError("IllegalStateException: Native DoP write failed: submit error")
        val err = c.snapshot().errors.first()
        assertTrue(err.summary.contains("Connection to DAC lost"))
        assertTrue(err.summary.contains(ErrorCode.DAC_DISCONNECTED))
    }

    @Test
    fun `transport open failure is humanized to DAC lost`() {
        val c = newCoordinator()
        c.addError("IllegalStateException: Native transport open failed: claim error")
        val err = c.snapshot().errors.first()
        assertTrue(err.summary.contains("Connection to DAC lost"))
        assertTrue(err.summary.contains(ErrorCode.DAC_DISCONNECTED))
    }

    @Test
    fun `DSD producer starvation is humanized to file unreadable`() {
        val c = newCoordinator()
        c.addError("IllegalStateException: B7: producer starvation — 5000 ms with zero frames from upstream")
        val err = c.snapshot().errors.first()
        assertTrue(err.summary.contains("File unreadable"))
        assertTrue(err.summary.contains(ErrorCode.FILE_UNREADABLE))
    }

    @Test
    fun `internal error from coroutine handler is humanized`() {
        val c = newCoordinator()
        c.addError("Internal error: NullPointerException")
        val err = c.snapshot().errors.first()
        assertTrue(err.summary.contains("Unexpected internal error"))
        assertTrue(err.summary.contains(ErrorCode.PLAYBACK_ERROR))
    }

    @Test
    fun `DSF parse exception is humanized to DSD file unreadable`() {
        val c = newCoordinator()
        c.addError("DsfParseException: Not a DSF file: magic='RIFF' (expected 'DSD ')")
        val err = c.snapshot().errors.first()
        assertTrue(err.summary.contains("DSD file could not be read"))
        assertTrue(err.summary.contains(ErrorCode.TRANSPORT_ERROR))
    }

    @Test
    fun `DFF parse exception is humanized to DSD file unreadable`() {
        val c = newCoordinator()
        c.addError("DffParseException: Not a DSDIFF file: magic='RIFF' (expected 'FRM8')")
        val err = c.snapshot().errors.first()
        assertTrue(err.summary.contains("DSD file could not be read"))
        assertTrue(err.summary.contains(ErrorCode.TRANSPORT_ERROR))
    }

    @Test
    fun `FFmpeg open failure is humanized to file could not be decoded`() {
        val c = newCoordinator()
        c.addError("IllegalStateException: FFmpeg open failed: codec not found")
        val err = c.snapshot().errors.first()
        assertTrue(err.summary.contains("could not be decoded"))
        assertTrue(err.summary.contains(ErrorCode.TRANSPORT_ERROR))
    }

    @Test
    fun `file not found is humanized to moved or deleted`() {
        val c = newCoordinator()
        c.addError("IllegalStateException: File not found: /storage/music/track.flac")
        val err = c.snapshot().errors.first()
        assertTrue(err.summary.contains("File not found"))
        assertTrue(err.summary.contains("moved or deleted"))
        assertTrue(err.summary.contains(ErrorCode.TRANSPORT_ERROR))
    }

    @Test
    fun `baseline rejection fallback passes through as Track skipped`() {
        val c = newCoordinator()
        c.addError("Track skipped — incompatible with current DAC configuration (SongName)")
        val err = c.snapshot().errors.first()
        assertTrue(err.summary.contains("Track skipped"))
        assertTrue(err.summary.contains(ErrorCode.SKIP_UNSUPPORTED))
    }

    // ==== Self-publishing error inbox (Law I.1) ====
    //
    // Charter: error inbox mutations must publish mechanically, not by
    // convention. Without this, queue-rejection errors are stranded inside
    // the coordinator until some unrelated event happens to republish.

    @Test
    fun `addError raw fires onErrorsChanged callback`() {
        var fired = 0
        val c = PlaybackCoordinator(onErrorsChanged = { fired++ })
        c.addError("Track skipped — incompatible with current DAC configuration (Foo)")
        assertEquals(1, fired)
    }

    @Test
    fun `addError pre-built fires onErrorsChanged callback`() {
        var fired = 0
        val c = PlaybackCoordinator(onErrorsChanged = { fired++ })
        c.addError(com.voxmachinaaudio.player.engine.EngineError(
            id = 0L, code = ErrorCode.PLAYBACK_ERROR, summary = "test [E07]", detail = null,
        ))
        assertEquals(1, fired)
    }

    @Test
    fun `dismissError fires onErrorsChanged callback`() {
        var fired = 0
        val c = PlaybackCoordinator(onErrorsChanged = { fired++ })
        c.addError("Track skipped — incompatible with current DAC configuration (Foo)")
        val id = c.snapshot().errors.first().id
        fired = 0
        c.dismissError(id)
        assertEquals(1, fired)
    }

    @Test
    fun `clearErrorsMatching via DeviceAttached fires onErrorsChanged when a halt-claim is cleared`() {
        // Tallied Voice R6-B: DeviceAttached no longer bulk-clearErrors() — it
        // selectively clearErrorsMatching { it.isHaltClaim }. A halt-claim error
        // (the case this selective clear exists to falsify) must still
        // self-publish through the event-handler-driven path.
        var fired = 0
        val c = PlaybackCoordinator(onErrorsChanged = { fired++ })
        c.addError("Playback halted — connect a DAC to resume.")
        fired = 0
        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))
        assertTrue("clearErrorsMatching should fire callback when a halt-claim is removed", fired >= 1)
        assertTrue("the halt-claim must actually be gone", c.snapshot().errors.isEmpty())
    }

    @Test
    fun `DeviceAttached does NOT fire onErrorsChanged when no halt-claim is present (no-op stays silent)`() {
        // Tallied Voice R6-B companion case: a non-halt-claim error (skip
        // evidence, historical report, etc.) must SURVIVE attach — and since
        // nothing was removed, clearErrorsMatching must not fire a spurious
        // onErrorsChanged.
        var fired = 0
        val c = PlaybackCoordinator(onErrorsChanged = { fired++ })
        c.addError("Track skipped — incompatible with current DAC configuration (Foo)")
        fired = 0
        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))
        assertEquals("no halt-claim to clear — must not fire", 0, fired)
        assertTrue("the surviving skip entry must remain", c.snapshot().errors.isNotEmpty())
    }

    @Test
    fun `default no-op callback preserves test constructibility`() {
        // Existing tests use the no-arg constructor; this asserts mutators
        // are still safe to call without a callback wired.
        val c = PlaybackCoordinator()
        c.addError("Track skipped — incompatible with current DAC configuration (Foo)")
        c.dismissError(c.snapshot().errors.first().id)
        // No exception, no observable change to non-error state.
        assertTrue(c.snapshot().errors.isEmpty())
    }

    // ==== Rite of the Single Lifecycle — A2 / A5 / A6 ====

    /**
     * A2: every lawful StartRequested mints a fresh, increasing launch epoch on its
     * `CreateSession`; a live launch's epoch is never reported aborted.
     */
    @Test
    fun `A2 - StartRequested mints an increasing launch epoch and a live launch is not aborted`() {
        val c = newCoordinator()
        driveToReady(c)

        val first = c.onEvent(CoordinatorEvent.StartRequested)
        assertEquals(listOf(CoordinatorCommand.CreateSession(epoch = 1L)), first)
        assertFalse("a live launch is never aborted", c.isLaunchAborted(1L))
        assertFalse("epoch 0 is no launch at all", c.isLaunchAborted(0L))

        c.onEvent(CoordinatorEvent.SessionCreated(fakeSession()))
        c.onEvent(CoordinatorEvent.SessionTerminated(SessionOutcome.COMPLETED, null))

        val second = c.onEvent(CoordinatorEvent.StartRequested)
        assertEquals(listOf(CoordinatorCommand.CreateSession(epoch = 2L)), second)
        assertFalse(c.isLaunchAborted(2L))
    }

    /**
     * A2: a StopRequested while STARTING marks exactly the launch it interrupted; a
     * StopRequested while RUNNING marks nothing (the pacing loop owns that stop), and a
     * successor epoch is never marked by an older stop.
     */
    @Test
    fun `A2 - isLaunchAborted names only the launch a StopSession interrupted while STARTING`() {
        val c = newCoordinator()
        driveToReady(c)

        // Launch 1 is interrupted while STARTING.
        c.onEvent(CoordinatorEvent.StartRequested)
        assertEquals(CoordinatorSessionState.STARTING, c.snapshot().sessionState)
        assertEquals(listOf(CoordinatorCommand.StopSession), c.onEvent(CoordinatorEvent.StopRequested))
        assertTrue("the interrupted launch is aborted", c.isLaunchAborted(1L))

        // Its CANCELLED terminal unwinds the FSM; launch 2 is a fresh epoch, unmarked.
        c.onEvent(CoordinatorEvent.SessionTerminated(SessionOutcome.CANCELLED, null))
        assertEquals(listOf(CoordinatorCommand.CreateSession(epoch = 2L)), c.onEvent(CoordinatorEvent.StartRequested))
        assertFalse("a successor is never marked by an older stop", c.isLaunchAborted(2L))
        assertTrue("the older mark is not rewritten by a fresh start", c.isLaunchAborted(1L))

        // A RUNNING stop marks nothing: launch 2 reaches RUNNING, then is stopped.
        c.onEvent(CoordinatorEvent.SessionCreated(fakeSession()))
        assertEquals(CoordinatorSessionState.RUNNING, c.snapshot().sessionState)
        c.onEvent(CoordinatorEvent.StopRequested)
        assertFalse("a stop of a RUNNING session is the pacing loop's, not an abort mark", c.isLaunchAborted(2L))
    }

    /**
     * A5: a StartRequested during STOPPING is held — no refusal, no error, no command —
     * and the terminal that ends the stop issues the held launch's `CreateSession`
     * (with the next epoch) from inside the same `onEvent`.
     */
    @Test
    fun `A5 - StartRequested during STOPPING is held and issues CreateSession from the terminal`() {
        val c = newCoordinator()
        driveToRunning(c)
        c.onEvent(CoordinatorEvent.StopRequested)
        assertEquals(CoordinatorSessionState.STOPPING, c.snapshot().sessionState)

        val held = c.onEvent(CoordinatorEvent.StartRequested)
        assertTrue("a held start issues no command", held.isEmpty())
        assertEquals("the FSM stays in STOPPING while the start is held", CoordinatorSessionState.STOPPING, c.snapshot().sessionState)
        assertTrue("a held start is never a refusal", c.snapshot().errors.none { it.summary.contains(ErrorCode.START_REFUSED) })

        val fromTerminal = c.onEvent(CoordinatorEvent.SessionTerminated(SessionOutcome.CANCELLED, null))
        assertEquals(listOf(CoordinatorCommand.CreateSession(epoch = 2L)), fromTerminal)
        assertEquals(CoordinatorSessionState.STARTING, c.snapshot().sessionState)
        assertFalse(c.isLaunchAborted(2L))

        // The hold is consumed: the next terminal issues nothing.
        c.onEvent(CoordinatorEvent.SessionCreated(fakeSession()))
        assertTrue(c.onEvent(CoordinatorEvent.SessionTerminated(SessionOutcome.COMPLETED, null)).isEmpty())
    }

    /**
     * A5: the hold is cleared by a StopRequested and by a device detach — the terminal
     * that follows issues no `CreateSession`.
     */
    @Test
    fun `A5 - a held start is cleared by StopRequested and by DeviceDetached`() {
        // Cleared by StopRequested.
        val c1 = newCoordinator()
        driveToRunning(c1)
        c1.onEvent(CoordinatorEvent.StopRequested)
        assertTrue(c1.onEvent(CoordinatorEvent.StartRequested).isEmpty())
        c1.onEvent(CoordinatorEvent.StopRequested)
        val afterStop = c1.onEvent(CoordinatorEvent.SessionTerminated(SessionOutcome.CANCELLED, null))
        assertTrue("a StopRequested clears the held start", afterStop.isEmpty())
        assertEquals(CoordinatorSessionState.TERMINAL_CANCELLED, c1.snapshot().sessionState)

        // Cleared by DeviceDetached.
        val c2 = newCoordinator()
        driveToRunning(c2)
        c2.onEvent(CoordinatorEvent.StopRequested)
        assertTrue(c2.onEvent(CoordinatorEvent.StartRequested).isEmpty())
        val detach = c2.onEvent(CoordinatorEvent.DeviceDetached)
        assertTrue(detach.contains(CoordinatorCommand.InvalidateSession))
        val afterDetach = c2.onEvent(CoordinatorEvent.SessionTerminated(SessionOutcome.CANCELLED, null))
        assertTrue("a detach clears the held start — there is no DAC to start on", afterDetach.isEmpty())
        assertFalse(c2.snapshot().isStartLawful)
    }

    /**
     * A6: the FSM is the filter — a `SessionCreated` arriving outside STARTING (here,
     * during STOPPING, from a launch that published before its cancel took the lock)
     * is dropped: no `StartSession`, no state change.
     */
    @Test
    fun `A6 - SessionCreated outside STARTING is dropped by the FSM`() {
        val c = newCoordinator()
        driveToRunning(c)
        c.onEvent(CoordinatorEvent.StopRequested)
        assertEquals(CoordinatorSessionState.STOPPING, c.snapshot().sessionState)

        val dropped = c.onEvent(CoordinatorEvent.SessionCreated(fakeSession()))
        assertTrue("SessionCreated outside STARTING issues nothing", dropped.isEmpty())
        assertEquals("the FSM stays in STOPPING", CoordinatorSessionState.STOPPING, c.snapshot().sessionState)

        // Likewise from a terminal state (a stale SessionCreated after the terminal).
        c.onEvent(CoordinatorEvent.SessionTerminated(SessionOutcome.CANCELLED, null))
        assertTrue(c.onEvent(CoordinatorEvent.SessionCreated(fakeSession())).isEmpty())
        assertEquals(CoordinatorSessionState.TERMINAL_CANCELLED, c.snapshot().sessionState)
    }
}
