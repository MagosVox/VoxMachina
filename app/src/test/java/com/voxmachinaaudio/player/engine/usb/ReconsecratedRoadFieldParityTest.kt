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

package com.voxmachinaaudio.player.engine.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Reconsecrated Road — Gate C, Obligation 1: field-parity assertion.
 *
 * **Source-structural test, by necessity.** [UsbConnectionManager] is a heavyweight
 * Android service component that wires a [android.hardware.usb.UsbManager], a coroutine
 * scope, and live broadcast receivers. Instantiating it in a pure JVM test would require
 * the full Android framework stub plus a working coroutine dispatcher — adding Robolectric
 * to a test that only needs to read a source file is disproportionate. The identical
 * source-grep pattern is established in this codebase:
 * [com.voxmachinaaudio.player.heretical.ReleasedTrackTeardownSourceGrepTest],
 * [com.voxmachinaaudio.player.data.StilledVigilG1WiringSourceGrepTest].
 *
 * **What this test proves:** the shared clear-set between [UsbConnectionManager.onDeviceDetached]
 * and [UsbConnectionManager.invalidateUsbIdentity] is exactly the set documented in the
 * campaign spec:
 *
 *   Shared (must appear in BOTH methods):
 *     - `currentDevice = null`
 *     - `_connectedDeviceName.value = null`
 *     - `manifestDialogExpected = false`
 *     - `permissionPollJob?.cancel()`
 *     - `permissionPollJob = null`
 *     - `setProfiles(emptyList())`
 *     - `currentSpec = null`
 *     - `currentScannerResult = null`
 *     - `_hvcVolumeRange.value = null`
 *     - `currentDsdProfile = null`
 *
 *   Deliberately EXCLUDED from [invalidateUsbIdentity] (must be absent):
 *     - `CoordinatorEvent.DeviceDetached` dispatch — would surface spurious "DAC disconnected"
 *     - `onDeviceCapabilitiesChanged(null)` — already cleared by prepareUsbHandoff on flip-out
 *
 * Every assertion is RED against a pre-Gate-A source where [invalidateUsbIdentity] did not
 * exist, and would fail if any shared clear were accidentally dropped from either method —
 * load-bearing.
 *
 * Cross-reference: [UsbConnectionManager.onDeviceDetached] KDoc "FIELD-PARITY NOTE" and
 * [UsbConnectionManager.invalidateUsbIdentity] KDoc "Derived from [onDeviceDetached]".
 */
class ReconsecratedRoadFieldParityTest {

    // ── Shared clears — must appear in BOTH methods ───────────────────────────────────────

    /**
     * TA1 (what tested): Reads the extracted bodies of onDeviceDetached() and
     *   invalidateUsbIdentity() from UsbConnectionManager.kt source; asserts that both
     *   contain the literal assignment `currentDevice = null`.
     *
     * TA2 (user-observable): After flipping back from the heretical path to the USB DAC,
     *   the DAC is recognised as a fresh attach rather than silently blocked by the
     *   idempotency guard. The DAC name, volume control, and playback resume correctly.
     *   Without this clear in both methods, flip-back leaves a stale device reference and
     *   the guard in onDeviceAttached fires — resulting in no resume, no HVC re-push, and
     *   the wrong (or absent) DAC name shown in the UI.
     *
     * TA3 (semantics): Preserves the Reconsecrated Road Gate A invariant — both the
     *   full-detach path (onDeviceDetached) and the flip-back narrow-clear path
     *   (invalidateUsbIdentity) must null currentDevice so the idempotency guard is
     *   disarmed on reattach. Governed by the Rite of the Reconsecrated Road campaign
     *   document §III.A (shared-clear set) and attestation.charter.
     */
    @Test
    fun both_methods_clear_currentDevice() {
        val detach = onDeviceDetachedBody()
        val invalidate = invalidateUsbIdentityBody()

        assertTrue(
            "onDeviceDetached must null currentDevice (identity clear, step 1 of §III.A).",
            detach.contains("currentDevice = null"),
        )
        assertTrue(
            "invalidateUsbIdentity must null currentDevice — parity with onDeviceDetached. " +
                "The idempotency guard (UCM:284) tests currentDevice == null to decide whether " +
                "the guard is disarmed; if this clear is missing, flip-back still hits the guard.",
            invalidate.contains("currentDevice = null"),
        )
    }

    /**
     * TA1 (what tested): Reads the extracted bodies of onDeviceDetached() and
     *   invalidateUsbIdentity(); asserts that both contain the literal assignment
     *   `_connectedDeviceName.value = null`.
     *
     * TA2 (user-observable): During the flip window (after invalidate, before reattach
     *   completes), the UI does not display a stale DAC name from the prior session. After
     *   reattach the correct DAC name is shown. If either method omits this clear, the
     *   stale name persists through the transient window and a fast UI poll would read it.
     *
     * TA3 (semantics): Preserves field-parity between the full-detach and narrow-clear
     *   paths per Reconsecrated Road §III.A. Both paths own the same UI-observable clear;
     *   the parity contract is pinned by Gate C (attestation.charter).
     */
    @Test
    fun both_methods_clear_connectedDeviceName() {
        val detach = onDeviceDetachedBody()
        val invalidate = invalidateUsbIdentityBody()

        assertTrue(
            "onDeviceDetached must null _connectedDeviceName.value.",
            detach.contains("_connectedDeviceName.value = null"),
        )
        assertTrue(
            "invalidateUsbIdentity must null _connectedDeviceName.value — parity with " +
                "onDeviceDetached. The flip window between invalidate and the new reattach's " +
                "onDeviceAttached must not show a stale DAC name in the UI.",
            invalidate.contains("_connectedDeviceName.value = null"),
        )
    }

    /**
     * TA1 (what tested): Reads the extracted bodies of onDeviceDetached() and
     *   invalidateUsbIdentity(); asserts that both contain the literal assignment
     *   `manifestDialogExpected = false`.
     *
     * TA2 (user-observable): After the DAC is reconnected (flip-back or fresh plug), the
     *   USB permission dialog is shown when needed rather than being silently deferred forever.
     *   A stale `manifestDialogExpected = true` causes the permission-request path to wait
     *   for a manifest dialog that will never arrive — the user is never asked for permission
     *   and playback never starts.
     *
     * TA3 (semantics): Preserves Reconsecrated Road §III.A field-parity. The flag guards
     *   the executeRequestPermission decision tree; both detach paths must reset it to
     *   restore predictable permission flow (attestation.charter).
     */
    @Test
    fun both_methods_clear_manifestDialogExpected() {
        val detach = onDeviceDetachedBody()
        val invalidate = invalidateUsbIdentityBody()

        assertTrue("onDeviceDetached must reset manifestDialogExpected to false.",
            detach.contains("manifestDialogExpected = false"))
        assertTrue(
            "invalidateUsbIdentity must reset manifestDialogExpected to false — parity with " +
                "onDeviceDetached. A stale true here causes the new reacquire to defer the " +
                "permission request, waiting for a manifest dialog that will never arrive.",
            invalidate.contains("manifestDialogExpected = false"),
        )
    }

    /**
     * TA1 (what tested): Reads the extracted bodies of onDeviceDetached() and
     *   invalidateUsbIdentity(); asserts that both contain `permissionPollJob?.cancel()`
     *   AND `permissionPollJob = null`.
     *
     * TA2 (user-observable): After reconnecting the DAC, permission polling behaves
     *   predictably — a single permission-request completes cleanly without a stale job
     *   from the prior session firing an unexpected PermissionGranted event mid-reattach.
     *   A ghost poll job could cause a double-dispatch: the reattach initiates a new
     *   permission request while the stale job fires on its own schedule.
     *
     * TA3 (semantics): Preserves Reconsecrated Road §III.A field-parity ([P1] from
     *   Forge World — permissionPollJob cancel+null were the two missing clears surfaced
     *   at audit). Both detach paths must cancel-then-null the job to avoid the double-
     *   dispatch hazard (attestation.charter).
     */
    @Test
    fun both_methods_cancel_and_null_permissionPollJob() {
        val detach = onDeviceDetachedBody()
        val invalidate = invalidateUsbIdentityBody()

        assertTrue("onDeviceDetached must cancel permissionPollJob.",
            detach.contains("permissionPollJob?.cancel()"))
        assertTrue("onDeviceDetached must null permissionPollJob after cancel.",
            detach.contains("permissionPollJob = null"))

        assertTrue(
            "invalidateUsbIdentity must cancel permissionPollJob — parity with " +
                "onDeviceDetached ([P1] from Forge World). A stale poll job left running could " +
                "fire PermissionGranted into the new reacquire at an unexpected moment, causing " +
                "a double-dispatch.",
            invalidate.contains("permissionPollJob?.cancel()"),
        )
        assertTrue(
            "invalidateUsbIdentity must null permissionPollJob after cancel — parity with " +
                "onDeviceDetached. The null guards the executeRequestPermission path from " +
                "calling cancel on an already-cancelled job.",
            invalidate.contains("permissionPollJob = null"),
        )
    }

    /**
     * TA1 (what tested): Reads the extracted bodies of onDeviceDetached() and
     *   invalidateUsbIdentity(); asserts that both contain the literal call
     *   `setProfiles(emptyList())`.
     *
     * TA2 (user-observable): After flipping back to the USB DAC, volume control (HVC)
     *   is re-applied correctly and the player resumes at the right track/position. This
     *   depends on a profilesPresent falling-then-rising edge: the drop (setProfiles empty)
     *   fires the rising edge on the subsequent rescan, which triggers dispatchHvcFirstAttach
     *   (volume re-push) and dispatchOnProfilesReady (auto-resume). Without the drop in
     *   invalidateUsbIdentity, profilesPresent stays true, the rising edge never fires,
     *   and the DAC stays at the wrong volume with no auto-resume — the original bug.
     *
     * TA3 (semantics): Preserves the LOAD-BEARING Reconsecrated Road invariant: the
     *   profilesPresent falling edge is the trigger mechanism for the entire flip-back
     *   recovery chain (§III.A + §II). Both detach paths must drop profiles to restore
     *   the rising-edge trigger (attestation.charter).
     */
    @Test
    fun both_methods_call_setProfiles_emptyList() {
        val detach = onDeviceDetachedBody()
        val invalidate = invalidateUsbIdentityBody()

        assertTrue(
            "onDeviceDetached must route through setProfiles(emptyList()) so _profilesPresent " +
                "falls to false (Kept Vow §4).",
            detach.contains("setProfiles(emptyList())"),
        )
        assertTrue(
            "invalidateUsbIdentity must route through setProfiles(emptyList()) — parity with " +
                "onDeviceDetached. This drop is LOAD-BEARING: the rising edge on the subsequent " +
                "rescan is what triggers dispatchHvcFirstAttach (HVC setpoint re-push) and " +
                "dispatchOnProfilesReady (auto-resume). Without this drop, profilesPresent stays " +
                "true and no rising edge fires — the original bug.",
            invalidate.contains("setProfiles(emptyList())"),
        )
    }

    /**
     * TA1 (what tested): Reads the extracted bodies of onDeviceDetached() and
     *   invalidateUsbIdentity(); asserts that both contain `currentSpec = null`.
     *
     * TA2 (user-observable): After reconnecting the DAC, audio opens with the correct
     *   stream parameters for the newly scanned device — not stale parameters from the
     *   prior session. A stale spec could cause the new session to be opened at the wrong
     *   sample rate or bit depth from the previous DAC configuration.
     *
     * TA3 (semantics): Preserves Reconsecrated Road §III.A field-parity. currentSpec
     *   drives session-creation parameters; both detach paths must clear it so the next
     *   scan populates a fresh spec (attestation.charter).
     */
    @Test
    fun both_methods_null_currentSpec() {
        val detach = onDeviceDetachedBody()
        val invalidate = invalidateUsbIdentityBody()

        assertTrue("onDeviceDetached must null currentSpec.", detach.contains("currentSpec = null"))
        assertTrue(
            "invalidateUsbIdentity must null currentSpec — parity with onDeviceDetached. " +
                "A stale spec could cause the next session creation to use obsolete stream " +
                "parameters from the prior flip.",
            invalidate.contains("currentSpec = null"),
        )
    }

    /**
     * TA1 (what tested): Reads the extracted bodies of onDeviceDetached() and
     *   invalidateUsbIdentity(); asserts that both contain `currentScannerResult = null`.
     *
     * TA2 (user-observable): After reconnecting the DAC, the HVC volume control uses
     *   the correct capability range for the actual device — not a range from a prior
     *   scan. A stale scanner result feeding a wrong capability range into
     *   dispatchHvcFirstAttach would push the wrong HVC setpoint to the DAC on flip-back.
     *
     * TA3 (semantics): Preserves Reconsecrated Road §III.A field-parity. Scanner results
     *   supply HVC capability data; both detach paths must clear them so the fresh rescan
     *   supplies the correct data (attestation.charter).
     */
    @Test
    fun both_methods_null_currentScannerResult() {
        val detach = onDeviceDetachedBody()
        val invalidate = invalidateUsbIdentityBody()

        assertTrue("onDeviceDetached must null currentScannerResult.",
            detach.contains("currentScannerResult = null"))
        assertTrue(
            "invalidateUsbIdentity must null currentScannerResult — parity with " +
                "onDeviceDetached. A stale scanner result could supply a wrong HVC capability " +
                "to dispatchHvcFirstAttach on the fresh rescan.",
            invalidate.contains("currentScannerResult = null"),
        )
    }

    /**
     * TA1 (what tested): Reads the extracted bodies of onDeviceDetached() and
     *   invalidateUsbIdentity(); asserts that both contain `_hvcVolumeRange.value = null`.
     *
     * TA2 (user-observable): While the DAC is being reconnected (the flip-back transient
     *   window), the Settings HVC volume slider does not show a stale range that no longer
     *   reflects the device's real capabilities. Without this clear, the slider could allow
     *   the user to command a volume outside the DAC's actual range during the transient.
     *
     * TA3 (semantics): Preserves Reconsecrated Road §III.A field-parity (I-NULL-RANGE-
     *   CONSERVATIVE decision). The HVC range is a UI-observable state; both detach paths
     *   must clear it so the transient window shows no range rather than a stale one
     *   (attestation.charter).
     */
    @Test
    fun both_methods_null_hvcVolumeRange() {
        val detach = onDeviceDetachedBody()
        val invalidate = invalidateUsbIdentityBody()

        assertTrue("onDeviceDetached must null _hvcVolumeRange.value.",
            detach.contains("_hvcVolumeRange.value = null"))
        assertTrue(
            "invalidateUsbIdentity must null _hvcVolumeRange.value — parity with " +
                "onDeviceDetached (I-NULL-RANGE-CONSERVATIVE). Without this, the Settings " +
                "HVC slider keeps the stale range during the invalidate→rescan window, " +
                "potentially allowing the user to command a volume outside the DAC's real range.",
            invalidate.contains("_hvcVolumeRange.value = null"),
        )
    }

    /**
     * TA1 (what tested): Reads the extracted bodies of onDeviceDetached() and
     *   invalidateUsbIdentity(); asserts that both contain `currentDsdProfile = null`.
     *
     * TA2 (user-observable): After reconnecting the DAC, DSD playback uses the correct
     *   transport profile (DoP vs native) for the device as re-scanned — not a cached
     *   profile from the prior session. A stale DSD profile from a prior alt-setting
     *   layout could route DSD incorrectly on reconnect.
     *
     * TA3 (semantics): Preserves Reconsecrated Road §III.A field-parity. The DSD profile
     *   determines transport selection; both detach paths must clear it so the next
     *   onDeviceAttached scan determines the correct profile fresh (attestation.charter).
     */
    @Test
    fun both_methods_null_currentDsdProfile() {
        val detach = onDeviceDetachedBody()
        val invalidate = invalidateUsbIdentityBody()

        assertTrue("onDeviceDetached must null currentDsdProfile.",
            detach.contains("currentDsdProfile = null"))
        assertTrue(
            "invalidateUsbIdentity must null currentDsdProfile — parity with onDeviceDetached. " +
                "A stale DSD profile could cause the reattach to serve DoP on a DAC that has " +
                "since changed its alt-setting layout.",
            invalidate.contains("currentDsdProfile = null"),
        )
    }

    // ── Deliberate exclusions — must be ABSENT from invalidateUsbIdentity ────────────────

    /**
     * TA1 (what tested): Reads the code-only (comment-stripped, string-blanked) body of
     *   invalidateUsbIdentity(); asserts that the string "DeviceDetached" does NOT appear
     *   in executable code within that function.
     *
     * TA2 (user-observable): When the user flips from USB to the heretical path and back,
     *   no spurious "DAC disconnected" notification appears in the UI or error stream, and
     *   the scrobble session for the in-flight track is not prematurely ended. The
     *   reattach's own DeviceAttached event resets coordinator state completely on its own.
     *
     * TA3 (semantics): Preserves Reconsecrated Road §III.A deliberate-exclusion contract:
     *   invalidateUsbIdentity is a NARROW clear (identity fields only), not a full detach.
     *   Dispatching DeviceDetached would violate the narrow-clear intent and produce
     *   observable side-effects the campaign explicitly excluded (attestation.charter).
     */
    @Test
    fun invalidateUsbIdentity_does_NOT_dispatch_DeviceDetached() {
        val invalidateCode = codeOnlyBody(invalidateUsbIdentityBody())

        assertFalse(
            "invalidateUsbIdentity must NOT dispatch CoordinatorEvent.DeviceDetached. " +
                "EXCLUDED BY DESIGN (§III.A annotation): dispatching DeviceDetached would " +
                "surface a spurious 'DAC disconnected' notification to the UI/error stream and " +
                "prematurely end the scrobble session mid-flip. The reattach's DeviceAttached " +
                "→ handleDeviceAttached fully resets coordinator state on its own.",
            invalidateCode.contains("DeviceDetached"),
        )
    }

    /**
     * TA1 (what tested): Reads the code-only body of invalidateUsbIdentity(); asserts
     *   that the string "onDeviceCapabilitiesChanged" does NOT appear in executable code
     *   within that function.
     *
     * TA2 (user-observable): The Artificer's Annex diagnostics display does not receive
     *   a redundant null observer-event during the flip transient. prepareUsbHandoff
     *   already clears device capabilities proactively before the flip; a second clear
     *   here would be a no-op at best, or could confuse diagnostics consumers observing
     *   a second unexpected null event.
     *
     * TA3 (semantics): Preserves Reconsecrated Road §III.A deliberate-exclusion contract:
     *   diagnostics are cleared by prepareUsbHandoff on flip-out (not by the narrow-clear
     *   path). Calling onDeviceCapabilitiesChanged(null) in invalidateUsbIdentity would
     *   duplicate that clear and violate the narrow-clear boundary (attestation.charter).
     */
    @Test
    fun invalidateUsbIdentity_does_NOT_call_onDeviceCapabilitiesChanged() {
        val invalidateCode = codeOnlyBody(invalidateUsbIdentityBody())

        assertFalse(
            "invalidateUsbIdentity must NOT call onDeviceCapabilitiesChanged(null). " +
                "EXCLUDED BY DESIGN (§III.A annotation): diagnostics are already cleared " +
                "proactively by prepareUsbHandoff on the flip-out leg " +
                "(diagnosticsPublisher.clearDeviceCapabilities()); calling it again here " +
                "would be a redundant no-op at best, or an unexpected null observer-event " +
                "that confuses diagnostics consumers at worst.",
            invalidateCode.contains("onDeviceCapabilitiesChanged"),
        )
    }

    // ── Helpers ───────────────────────────────────────────────────────────────────────────

    /**
     * Returns only the body of [UsbConnectionManager.onDeviceDetached] —
     * from the opening `{` of the function to the matching `}` (naively: to the
     * next blank-line-separated top-level fun). We extract the text between
     * "fun onDeviceDetached()" and the next "fun " at column 4 to avoid
     * matching nested lambdas as a function boundary.
     */
    private fun onDeviceDetachedBody(): String =
        extractFunctionBody(rawUcmSource(), "fun onDeviceDetached()")

    private fun invalidateUsbIdentityBody(): String =
        extractFunctionBody(rawUcmSource(), "fun invalidateUsbIdentity()")

    /**
     * Extract code-only form of a body: removes block/KDoc comments and `//` line-comments,
     * then blanks string literals. Use only for call-site counting / absence checks — NOT
     * for string-content assertions.
     */
    private fun codeOnlyBody(body: String): String {
        val noBlock = body.replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        val noLineComment = noBlock.lineSequence().joinToString("\n") { line ->
            val i = line.indexOf("//")
            if (i >= 0) line.substring(0, i) else line
        }
        return noLineComment.replace(Regex(""""(\\.|[^"\\])*""""), "\"\"")
    }

    /**
     * Naive function-body extractor: finds [funSignature] in the source, then collects
     * lines until the next top-level (4-space or no-indent) `fun ` declaration.
     * Sufficient for our purposes because both target methods are simple, flat bodies
     * with no nested fun declarations.
     */
    private fun extractFunctionBody(source: String, funSignature: String): String {
        val lines = source.lines()
        val startIdx = lines.indexOfFirst { it.trimStart().startsWith(funSignature.trimStart()) }
        require(startIdx >= 0) { "$funSignature not found in UsbConnectionManager.kt" }

        // Collect from the function line until the next top-level fun (indented 4 spaces at most)
        val body = StringBuilder()
        for (i in startIdx until lines.size) {
            val line = lines[i]
            if (i > startIdx && Regex("""^    fun |^    (private|internal|override|suspend) """)
                    .containsMatchIn(line)) break
            body.appendLine(line)
        }
        return body.toString()
    }

    private fun rawUcmSource(): String {
        val rel = "src/main/java/com/voxmachinaaudio/player/engine/usb/UsbConnectionManager.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("UsbConnectionManager.kt not found (cwd=${File(".").absolutePath})")
    }
}
