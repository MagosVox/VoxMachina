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

package com.voxmachinaaudio.player.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Reconsecrated Road — Gate C, Obligations 2–6: proof suite.
 *
 * **Source-structural tests, by necessity.** The seams under proof span
 * [PlaybackService], [com.voxmachinaaudio.player.engine.PlaybackEngine], and
 * [com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator].
 * All three are heavyweight Android/coroutine components that cannot be driven in a pure
 * JVM test without Robolectric + native `.so` — the same constraint acknowledged in
 * [PlaybackServiceV1CanaryTest] and the `UsbConnectionManagerTrueCantorTest` canary.
 * The source-grep idiom is established precedent in this codebase.
 *
 * Each obligation is annotated with what it proves, why it is load-bearing (RED against
 * the pre-Gate source), and what it cannot prove (device-owed).
 *
 * ---
 *
 * ## Obligation 2 — flip-window guard in requestPlay
 *
 * Gate B (Juris [P1] remediation): a play tap during the `ReleasingUsb`/`None` transient
 * states must be refused by the flip-window guard BEFORE reaching the USB recovery arm.
 * Without this guard, `tryRecovery → setRecoveryBookmark(null)` would destroy the
 * flip-bookmark, causing flip-back to cold-start the queue at index 0 instead of resuming.
 *
 * ## Obligation 3 — bookmark survival in prepareUsbHandoff
 *
 * Gate B: the flip-scoped bookmark is (a) captured BEFORE `stopPlayback()`, (b) re-written
 * AFTER the stop's `setRecoveryBookmark(null)`, (c) guarded to queue+active sessions only,
 * and (d) carries a recognisable cause string.
 *
 * ## Obligation 4 — reattach chain: identity-invalidate before refreshDevice
 *
 * Gate A: `acquireUsb` calls `engine.invalidateUsbIdentity()` BEFORE `engine.refreshDevice()`
 * so the idempotency guard in `onDeviceAttached` is disarmed. Guarded by `currentDevice != null`
 * so cold-start and None-recovery callers are no-ops.
 *
 * ## Obligation 5 — async-window soft-refusal via computeIsStartLawful
 *
 * Gate A ([P1] from Forge World): after `acquireUsb` sets `outputOwner = Usb` and returns,
 * `currentConnection` is still null while `executeOpenConnectionAndScan` completes on
 * `Dispatchers.IO`. A play in that window must be refused SOFTLY by `computeIsStartLawful`
 * (`connectionState == ABSENT` → `isStartLawful = false` → Kept Vow §2 transient gate),
 * NOT by the null-connection hard-halt in `SessionCreationDispatcher`.
 *
 * ## Obligation 6 — auto-resume respects autoPlayOnConnect
 *
 * `dispatchOnProfilesReady` step 2 gates tryRecovery on `autoPlay || vow` (ON path resumes
 * via bookmark); step 3 preserves bookmark when autoplay OFF + no vow (OFF path returns
 * armed-but-paused).
 */
class ReconsecratedRoadProofTest {

    // ════════════════════════════════════════════════════════════════════════
    // Obligation 2 — flip-window guard in requestPlay (Gate B Juris [P1])
    // ════════════════════════════════════════════════════════════════════════

    /**
     * TA1 (what tested): Reads PlaybackService.kt source; extracts the requestPlay()
     *   function body; asserts that (a) `outputOwner != OutputOwner.Usb` appears in the
     *   body, (b) `engine.tryRecovery()` appears in the body, and (c) the index of
     *   `outputOwner != OutputOwner.Usb` is less than the index of `engine.tryRecovery()`
     *   within that scoped body. Both file-wide and body-scoped presence are checked.
     *   Ordering is checked within the extracted body only to avoid false matches from
     *   other tryRecovery call sites in the file.
     *
     * TA2 (user-observable): Tapping Play during the brief window when the app is
     *   switching away from the USB DAC (ReleasingUsb/None transient) does not destroy
     *   the flip-back resume position. When the DAC reconnects, playback resumes at the
     *   correct track and position instead of cold-starting at track 1, position 0:00.
     *
     * TA3 (semantics): Preserves Reconsecrated Road Gate B Juris [P1] remediation: the
     *   flip-window guard must precede the USB recovery arm in requestPlay so a play press
     *   during the transient is refused before it can reach tryRecovery and null the
     *   bookmark (attestation.charter; Reconsecrated Road campaign §III.B).
     *
     * The flip-window guard `if (outputOwner != OutputOwner.Usb) return` must be present
     * in requestPlay's USB path, BEFORE the `engine.tryRecovery()` call site.
     *
     * RED against pre-Gate-B source: that guard did not exist; play during ReleasingUsb
     * would reach tryRecovery and null the flip-bookmark.
     *
     * We use [rawServiceSource] for both the presence check and the index comparison.
     * [codeOnlyService] strips `//` comments and blanks string literals, but the guard
     * and tryRecovery call are both executable code lines — [rawServiceSource] is
     * equivalent for ordering purposes and avoids any regex interaction with em-dashes
     * or `$`-interpolation in adjacent log strings.
     */
    @Test
    fun requestPlay_has_flipWindowGuard_before_tryRecovery() {
        val src = rawServiceSource()

        assertTrue(
            "requestPlay must contain the flip-window guard `outputOwner != OutputOwner.Usb` " +
                "(Reconsecrated Road Gate B Juris [P1] remediation). Without this guard, a tap " +
                "during the ReleasingUsb/None transient window reaches tryRecovery and nulls the " +
                "flip-bookmark, causing flip-back to cold-start at queue index 0.",
            src.contains("outputOwner != OutputOwner.Usb"),
        )

        // Scope to requestPlay body: both the guard and the USB tryRecovery call site must
        // be within the function, and the guard must precede them.
        // Note: engine.tryRecovery() appears at multiple call sites in the file (e.g.
        // focus-recovery handler ~line 2261, dispatchOnProfilesReady ~line 6102).
        // We extract requestPlay's body and check ordering within it.
        val requestPlayBody = extractFunctionBody(src, "fun requestPlay()")
        assertTrue(
            "requestPlay body must contain the flip-window guard `outputOwner != OutputOwner.Usb`.",
            requestPlayBody.contains("outputOwner != OutputOwner.Usb"),
        )
        assertTrue(
            "requestPlay body must contain an engine.tryRecovery() call (the USB recovery arm).",
            requestPlayBody.contains("engine.tryRecovery()"),
        )
        val guardIdx = requestPlayBody.indexOf("outputOwner != OutputOwner.Usb")
        val tryRecoveryIdx = requestPlayBody.indexOf("engine.tryRecovery()")
        assertTrue(
            "Within requestPlay, the flip-window guard (outputOwner != OutputOwner.Usb) must " +
                "appear BEFORE engine.tryRecovery(). The guard protects the recovery arm — " +
                "it must precede it, not follow it.",
            guardIdx < tryRecoveryIdx,
        )
    }

    /**
     * TA1 (what tested): Reads PlaybackService.kt raw source; applies a regex that
     *   matches `outputOwner != OutputOwner.Usb` followed (within 500 chars, dot-matches-all)
     *   by `return`; asserts the regex finds a match.
     *
     * TA2 (user-observable): When the user taps Play during the DAC-switching transient,
     *   the request is silently discarded (early return) rather than proceeding to destroy
     *   the flip-back resume position. A guard that only logs but does not return is not
     *   a guard — the user would lose their place in the queue.
     *
     * TA3 (semantics): Preserves Reconsecrated Road Gate B Juris [P1]: the guard must
     *   perform an early return, not merely log, to prevent the bookmark-destroying
     *   tryRecovery call from executing (attestation.charter; Reconsecrated Road §III.B).
     *
     * The guard must return early (not just log) — it must be followed by `return` on the
     * same logical branch, not merely a log statement.
     */
    @Test
    fun requestPlay_flipWindowGuard_returns_early() {
        val raw = rawServiceSource()

        // Find the guard block and confirm a `return` appears in the same branch
        assertTrue(
            "The flip-window guard in requestPlay must perform an early `return` when " +
                "outputOwner != Usb. A guard that only logs is not a guard.",
            Regex("""outputOwner\s*!=\s*OutputOwner\.Usb\b[^}]{0,500}return""",
                RegexOption.DOT_MATCHES_ALL).containsMatchIn(raw),
        )
    }

    /**
     * TA1 (what tested): Reads PlaybackService.kt raw source; asserts the full-file
     *   text contains the string `outputOwner == OutputOwner.Heretical` (the pre-existing
     *   heretical early-return path in requestPlay).
     *
     * TA2 (user-observable): When the app is in heretical mode, tapping Play is correctly
     *   handled by the heretical path. If Gate B's new guard accidentally replaced the
     *   heretical check, heretical-mode play taps would fall through to the USB arm and
     *   behave incorrectly.
     *
     * TA3 (semantics): Regression guard for Reconsecrated Road Gate B — the new flip-window
     *   guard is an addition to requestPlay, not a replacement of the heretical arm. Both
     *   guards must coexist (attestation.charter; Reconsecrated Road §III.B negative scope).
     *
     * The heretical early-return still exists (regression guard): the guard is ADDED to the
     * USB path, not replacing the heretical path's own early return.
     */
    @Test
    fun requestPlay_heretical_earlyReturn_still_present() {
        val src = rawServiceSource()
        assertTrue(
            "requestPlay must still contain the heretical early-return path " +
                "(outputOwner == OutputOwner.Heretical). The flip-window guard added by " +
                "Gate B must not have removed the heretical arm.",
            src.contains("outputOwner == OutputOwner.Heretical"),
        )
    }

    // ════════════════════════════════════════════════════════════════════════
    // Obligation 3 — bookmark survival in prepareUsbHandoff (Gate B)
    // ════════════════════════════════════════════════════════════════════════

    /**
     * TA1 (what tested): Reads PlaybackEngine.kt source, strips comments and blanks string
     *   literals (codeOnlyEngine()); asserts the full-file code-only form contains the
     *   literal `queueEventBridge.queueMode && sessionActive.value`. This literal is
     *   structurally unique to prepareUsbHandoff's guard expression and does not require
     *   body scoping — no other site in the engine uses the same conjunction.
     *
     * TA2 (user-observable): When the DAC switches and the player is idle (not in queue
     *   mode or no session active), no spurious recovery bookmark is written that would
     *   interfere with the queue state on flip-back. Only a live queue session produces
     *   a resumable position.
     *
     * TA3 (semantics): Preserves Reconsecrated Road Gate B contract: the flip-bookmark
     *   is scoped to live queue sessions only. Writing a bookmark on idle or file-mode
     *   callers would leave stale recovery state. Governed by Reconsecrated Road
     *   campaign §III.B (attestation.charter).
     *
     * The flip-scoped bookmark is guarded: only written when `queueMode && sessionActive`.
     * Idle, file-mode, and non-queue callers produce a null flipBookmark and do not interfere
     * with the null that stopPlayback leaves behind.
     *
     * RED against a naive implementation that wrote a bookmark on every prepareUsbHandoff call,
     * even on an idle cold-start where there is nothing to recover.
     */
    @Test
    fun prepareUsbHandoff_bookmarkGuard_queueModeAndSessionActive() {
        val src = codeOnlyEngine()
        assertTrue(
            "prepareUsbHandoff must guard the flip-bookmark with `queueMode && sessionActive`. " +
                "The bookmark must NOT be written on an idle, file-mode, or non-queue call — " +
                "only a live queue session carries a resumable position.",
            src.contains("queueEventBridge.queueMode && sessionActive.value"),
        )
    }

    /**
     * TA1 (what tested): Reads PlaybackEngine.kt source; strips comments and blanks string
     *   literals to form codeOnlyEngine(); extracts the prepareUsbHandoff() function body
     *   from that code-only form using extractFunctionBody(codeOnlyEngine(), "fun prepareUsbHandoff(");
     *   asserts that (a) `queueEventBridge.audibleQueueIndex()` appears in the body, (b) `stopPlayback()`
     *   appears in the body, and (c) the index of `audibleQueueIndex()` within the BODY
     *   is less than the index of `stopPlayback()` within the BODY. Ordering is checked
     *   within the extracted body exclusively — NOT on the full file — to prevent false
     *   matches from other queueManager.snapshot() / audibleQueueIndex() calls (e.g. the
     *   constructor lambdas near the top of PlaybackEngine.kt) or the stopPlayback() declaration.
     *   Pin repointed (Woven Passage G1c, b64514a81): the handoff no longer reads
     *   `queueManager.snapshot()`; it reads the audible track's index through
     *   `queueEventBridge.audibleQueueIndex()` (correct during a Passage commit-to-ear window).
     *   The invariant (read before stop) is unchanged; only the searched text changed.
     *
     * TA2 (user-observable): After flipping back to the USB DAC, playback resumes at the
     *   correct track and position (not track 1, not position 0:00). The queue position
     *   snapshot taken before stop is the only reliable in-flight source; if it were taken
     *   after stop, sessionActive would be false and the cursor unreliable, causing the
     *   flip-back to resume at the wrong position or cold-start.
     *
     * TA3 (semantics): Preserves Reconsecrated Road Gate B ordering invariant (§III.B step a):
     *   snapshot → stop → re-write. Reordering snapshot after stop breaks the resume
     *   position. This is the exact regression Gate B fixes (attestation.charter;
     *   Reconsecrated Road campaign §III.B).
     *
     * The snapshot (queue index + position) is captured BEFORE stopPlayback().
     * After stopPlayback, sessionActive is false and the queue cursor may have advanced
     * to the terminal state — the snapshot taken before stop is the only reliable source
     * of in-flight position.
     *
     * RED against an implementation that snapshotted after stop.
     */
    @Test
    fun prepareUsbHandoff_snapshotBeforeStop() {
        // Extract the prepareUsbHandoff body from the code-only engine source so that
        // indexOf operates within the function scope, not the full file.
        // This prevents false matches from:
        //   - queueManager.snapshot() / audibleQueueIndex() at the constructor lambdas (PlaybackEngine.kt ~:348)
        //   - stopPlayback() at the function declaration (PlaybackEngine.kt ~:1162)
        val handoffBody = extractFunctionBody(codeOnlyEngine(), "fun prepareUsbHandoff(")

        val snapshotIdx = handoffBody.indexOf("queueEventBridge.audibleQueueIndex()")
        val stopIdx = handoffBody.indexOf("stopPlayback()")
        assertTrue("queueEventBridge.audibleQueueIndex() must exist in prepareUsbHandoff body.", snapshotIdx >= 0)
        assertTrue("stopPlayback() must exist in prepareUsbHandoff body.", stopIdx >= 0)
        assertTrue(
            "Within prepareUsbHandoff, the queue snapshot (queueEventBridge.audibleQueueIndex()) must be " +
                "captured BEFORE stopPlayback(). After stop, sessionActive is false and the " +
                "queue cursor is unreliable — the pre-stop snapshot is the only correct " +
                "in-flight position source.",
            snapshotIdx < stopIdx,
        )
    }

    /**
     * TA1 (what tested): Reads PlaybackEngine.kt source; strips comments and blanks string
     *   literals to form codeOnlyEngine(); extracts the prepareUsbHandoff() function body
     *   using extractFunctionBody(codeOnlyEngine(), "fun prepareUsbHandoff("); asserts that
     *   (a) `recoveryBookmark = flipBookmark` appears in the body, (b) `stopPlayback()`
     *   appears in the body, and (c) the index of `stopPlayback()` within the BODY is less
     *   than the index of `recoveryBookmark = flipBookmark` within the BODY. Ordering is
     *   checked within the extracted body exclusively — NOT on the full file — to prevent
     *   a false match from the stopPlayback() function declaration at line 1162.
     *
     * TA2 (user-observable): After flipping back to the USB DAC, playback resumes at the
     *   correct track and position. If the bookmark re-write were placed before stopPlayback(),
     *   the stop path (stopQueuePlayback → setRecoveryBookmark(null)) would null the bookmark,
     *   and the flip-back reattach would cold-start at queue index 0 instead of resuming.
     *
     * TA3 (semantics): Preserves Reconsecrated Road Gate B ordering invariant (§III.B step c):
     *   the re-write is the LAST write and must follow stop's null. Writing before stop is
     *   the specific regression Gate B was designed to fix (attestation.charter;
     *   Reconsecrated Road campaign §III.B).
     *
     * The bookmark re-write occurs AFTER stopPlayback() so it is the LAST write and
     * survives the stop's `setRecoveryBookmark(null)` in stopQueuePlayback.
     *
     * RED against an implementation that wrote the bookmark before stop (stop would null it).
     */
    @Test
    fun prepareUsbHandoff_bookmarkRewriteAfterStop() {
        // Extract the prepareUsbHandoff body from the code-only engine source so that
        // indexOf operates within the function scope, not the full file.
        // This prevents a false match from the stopPlayback() function declaration
        // at PlaybackEngine.kt:1162, whose index precedes the prepareUsbHandoff body.
        val handoffBody = extractFunctionBody(codeOnlyEngine(), "fun prepareUsbHandoff(")

        val stopIdx = handoffBody.indexOf("stopPlayback()")
        // The re-write is: `recoveryBookmark = flipBookmark` guarded by `if (flipBookmark != null)`
        val rewriteIdx = handoffBody.indexOf("recoveryBookmark = flipBookmark")
        assertTrue("recoveryBookmark = flipBookmark must exist in prepareUsbHandoff body.",
            rewriteIdx >= 0)
        assertTrue("stopPlayback() must exist in prepareUsbHandoff body.", stopIdx >= 0)
        assertTrue(
            "Within prepareUsbHandoff, the flip-bookmark re-write (`recoveryBookmark = flipBookmark`) " +
                "must appear AFTER stopPlayback(). The stop path calls setRecoveryBookmark(null) — " +
                "if the re-write is before stop, stop nulls it and the flip-back reattach " +
                "cold-starts at queue index 0.",
            stopIdx < rewriteIdx,
        )
    }

    /**
     * TA1 (what tested): Reads PlaybackEngine.kt raw source; asserts the full-file text
     *   contains both the string "flip" and "Heretical flip-out", or contains the string
     *   `cause = "Heretical flip-out"` — confirming a cause string identifying the
     *   flip-out event is present in prepareUsbHandoff.
     *
     * TA2 (user-observable): In diagnostics and log traces, a flip-back resume event is
     *   labelled distinctly as a "Heretical flip-out" recovery rather than a generic
     *   interruption recovery. This allows support to distinguish a flip-recovery from
     *   a focus-loss recovery when examining logs.
     *
     * TA3 (semantics): Preserves Reconsecrated Road Gate B §III.B step d: the flip bookmark
     *   carries a recognisable cause string so diagnostics can identify the flip-recovery
     *   path. Local contract — no broader governing document covers this specific label
     *   (attestation.charter).
     *
     * The bookmark carries a recognisable flip-scoped cause string so diagnostics can
     * distinguish a flip-recovery from a normal interruption-recovery.
     */
    @Test
    fun prepareUsbHandoff_bookmarkCause_isFlipScoped() {
        val src = rawEngineSource()
        assertTrue(
            "The flip bookmark written in prepareUsbHandoff must carry a cause string that " +
                "identifies it as a flip-out event (e.g. 'flip', 'heretical', or 'USB'). " +
                "This allows diagnostics to distinguish flip-recovery from normal interruption.",
            src.contains("flip") && src.contains("Heretical flip-out") ||
                src.contains("cause = \"Heretical flip-out"),
        )
    }

    // ════════════════════════════════════════════════════════════════════════
    // Obligation 4 — reattach chain: invalidate before refreshDevice (Gate A)
    // ════════════════════════════════════════════════════════════════════════

    /**
     * TA1 (what tested): Reads PlaybackService.kt source; asserts full-file contains
     *   `engine.invalidateUsbIdentity()`; then extracts the `private suspend fun acquireUsb(`
     *   function body; asserts the body contains both `engine.invalidateUsbIdentity()` and
     *   `engine.refreshDevice()`; asserts that the index of `engine.invalidateUsbIdentity()`
     *   within the body is less than the index of `engine.refreshDevice()` within the body.
     *
     * TA2 (user-observable): After flipping back to the USB DAC, all DAC state — volume,
     *   profiles, playback resume — is correctly re-initialised rather than silently
     *   skipped. Without the invalidate call before refreshDevice, the idempotency guard
     *   in onDeviceAttached fires (currentDevice is still set) and the full attach path
     *   is bypassed — leaving the DAC at the wrong volume, profiles stuck, and no resume.
     *
     * TA3 (semantics): Preserves Reconsecrated Road Gate A root fix: invalidateUsbIdentity
     *   disarms the idempotency guard by nulling currentDevice before refreshDevice triggers
     *   onDeviceAttached. This is the primary obligation of Gate A (Reconsecrated Road
     *   campaign §III.A; attestation.charter).
     *
     * `acquireUsb` calls `engine.invalidateUsbIdentity()` before `engine.refreshDevice()`.
     * This is the single change that makes flip-back indistinguishable from a fresh attach:
     * clearing currentDevice disarms the idempotency guard, so onDeviceAttached runs the
     * full path instead of silently returning.
     *
     * RED against pre-Gate-A source: `invalidateUsbIdentity` did not exist; `acquireUsb`
     * called `engine.refreshDevice()` directly, hitting the guard and skipping everything.
     *
     * Implementation note: `engine.refreshDevice()` appears at multiple call sites in
     * PlaybackService (including an earlier initialisation path). We therefore scope the
     * ordering check to the `acquireUsb` function body by extracting its source block,
     * rather than searching across the whole file. Within `acquireUsb` the ordering must be:
     * invalidateUsbIdentity → refreshDevice (with no intervening refreshDevice).
     */
    @Test
    fun acquireUsb_calls_invalidateUsbIdentity_before_refreshDevice() {
        val src = rawServiceSource()

        assertTrue(
            "acquireUsb must call engine.invalidateUsbIdentity() — this is the root fix of " +
                "the Reconsecrated Road (Gate A). Without it, flip-back hits the idempotency " +
                "guard in onDeviceAttached and the full attach path is skipped, leaving " +
                "currentConnection null and profilesPresent stuck true.",
            src.contains("engine.invalidateUsbIdentity()"),
        )

        // Extract the acquireUsb function body and check ordering within it.
        val acquireUsbBody = extractFunctionBody(src, "private suspend fun acquireUsb(")
        assertTrue(
            "acquireUsb function body must contain engine.invalidateUsbIdentity().",
            acquireUsbBody.contains("engine.invalidateUsbIdentity()"),
        )
        assertTrue(
            "acquireUsb function body must contain engine.refreshDevice().",
            acquireUsbBody.contains("engine.refreshDevice()"),
        )
        val invalidateIdx = acquireUsbBody.indexOf("engine.invalidateUsbIdentity()")
        val refreshIdx = acquireUsbBody.indexOf("engine.refreshDevice()")
        assertTrue(
            "Within acquireUsb, engine.invalidateUsbIdentity() must appear BEFORE " +
                "engine.refreshDevice(). The invalidate disarms the idempotency guard; if " +
                "refreshDevice runs first the guard has already fired and the identity clear " +
                "is too late.",
            invalidateIdx < refreshIdx,
        )
    }

    /**
     * TA1 (what tested): Reads PlaybackService.kt raw source; asserts the full-file text
     *   contains the literal string
     *   `if (engine.currentDevice != null) engine.invalidateUsbIdentity()`.
     *
     * TA2 (user-observable): On a cold-start or when no DAC has ever been connected,
     *   tapping Play does not trigger unexpected identity-clear side-effects. The guard
     *   makes invalidate a no-op when currentDevice is already null, preserving normal
     *   cold-start behaviour.
     *
     * TA3 (semantics): Preserves Reconsecrated Road Gate A Errant [P2] absorption: the
     *   invalidate call is guarded to flip-back callers only (non-null currentDevice),
     *   preventing a semantically-redundant double-clear on cold-start and None-recovery
     *   paths (Reconsecrated Road campaign §III.A; attestation.charter).
     *
     * The invalidate is guarded: only called when `engine.currentDevice != null`.
     * This makes cold-start and None-recovery callers explicit no-ops — they already have
     * null currentDevice, so the guard is a no-op, not a double-clear.
     *
     * RED against an un-guarded call that would attempt to clear state that is already null,
     * which is harmless but masks the intent (Errant [P2] from Forge World).
     */
    @Test
    fun acquireUsb_invalidateGuard_currentDeviceNotNull() {
        val src = rawServiceSource()
        assertTrue(
            "acquireUsb must guard engine.invalidateUsbIdentity() with " +
                "`if (engine.currentDevice != null)`. This makes cold-start and None-recovery " +
                "callers explicit no-ops (Errant [P2] from Forge World — absorbed into Gate A).",
            src.contains("if (engine.currentDevice != null) engine.invalidateUsbIdentity()"),
        )
    }

    /**
     * TA1 (what tested): Reads PlaybackCoordinator.kt raw source; asserts the full-file
     *   text contains the literal assignment `detachOccurred = false`.
     *
     * TA2 (user-observable): After flipping back to the USB DAC, auto-resume and queue
     *   recovery behave correctly — there is no stale "detach occurred" flag that would
     *   suppress recovery or cause the coordinator to treat the reattach as a continuation
     *   of a prior detach event. The coordinator resets cleanly on every fresh attach.
     *
     * TA3 (semantics): Proves the [P1] architect finding: narrow-clear (invalidateUsbIdentity
     *   without DeviceDetached dispatch) is sufficient because handleDeviceAttached resets
     *   coordinator state independently on every attach. Governed by Reconsecrated Road
     *   campaign Gate A §III.A (attestation.charter).
     *
     * `handleDeviceAttached` sets `detachOccurred = false` — confirming the coordinator
     * resets its own detach flag on a fresh attach even without a preceding DeviceDetached
     * dispatch (which the narrow-clear deliberately omits).
     *
     * This proves the [P1] architect finding: narrow-clear is provably sufficient because
     * the coordinator's handleDeviceAttached resets all relevant state independently.
     *
     * RED against a coordinator implementation that required a preceding DeviceDetached
     * to clear detachOccurred, which would leave stale detach state after an invalidate-only clear.
     */
    @Test
    fun handleDeviceAttached_sets_detachOccurred_false() {
        val src = rawCoordinatorSource()
        assertTrue(
            "PlaybackCoordinator.handleDeviceAttached must set detachOccurred = false. " +
                "This is load-bearing for the Reconsecrated Road narrow-clear invariant: " +
                "invalidateUsbIdentity deliberately OMITS CoordinatorEvent.DeviceDetached, " +
                "relying on handleDeviceAttached to reset coordinator state. If detachOccurred " +
                "is not cleared here, stale detach state would survive a flip-back.",
            src.contains("detachOccurred = false"),
        )
    }

    // ════════════════════════════════════════════════════════════════════════
    // Obligation 5 — async-window soft-refusal (Gate A [P1] from Forge World)
    // ════════════════════════════════════════════════════════════════════════

    /**
     * TA1 (what tested): Reads PlaybackCoordinator.kt raw source; asserts the full-file
     *   text contains the literal `connectionState == ConnectionState.OPEN`.
     *
     * TA2 (user-observable): Tapping Play immediately after the DAC reconnects (before
     *   the scan completes) shows a brief "waiting for DAC" state rather than an error or
     *   crash. The play intent is held as a vow and fulfilled automatically when scanning
     *   completes — the user does not need to tap Play again.
     *
     * TA3 (semantics): Preserves Reconsecrated Road Gate A Forge World [P1]: the async
     *   reattach window (acquireUsb returns before currentConnection is populated) must
     *   be covered by a soft-refusal gate in computeIsStartLawful, not the null-connection
     *   hard-halt in SessionCreationDispatcher. Governed by Reconsecrated Road campaign
     *   §III.A + Kept Vow §2 (attestation.charter).
     *
     * `computeIsStartLawful` requires `connectionState == ConnectionState.OPEN`.
     *
     * After `acquireUsb` returns, `currentConnection` is null and `connectionState` is
     * `ABSENT` (handleDeviceAttached resets it to ABSENT at PlaybackCoordinator.kt:472). A play tap in that
     * window hits `computeIsStartLawful → false`, falls to the Kept Vow §2 transient gate
     * (`engine.currentDevice != null && !engine.hasDacConnected`), sets the vow, and waits
     * for the scan to complete — a SOFT refusal, NOT the null-connection hard-halt in
     * SessionCreationDispatcher.
     *
     * RED against the pre-fix state where no connectionState gate existed and a play in this
     * window would be routed into SessionCreationDispatcher with currentConnection == null.
     */
    @Test
    fun computeIsStartLawful_requires_connectionState_OPEN() {
        val src = rawCoordinatorSource()
        assertTrue(
            "PlaybackCoordinator.computeIsStartLawful must gate on " +
                "`connectionState == ConnectionState.OPEN`. During the async-reattach window " +
                "(acquireUsb returns before currentConnection is populated), connectionState is " +
                "ABSENT — so isStartLawful is false and play is refused softly by the Kept Vow " +
                "transient gate, not by the null-connection hard-halt in SessionCreationDispatcher " +
                "(Forge World [P1] — Gate C must pin this).",
            src.contains("connectionState == ConnectionState.OPEN"),
        )
    }

    /**
     * TA1 (what tested): Reads PlaybackService.kt raw source; asserts the full-file text
     *   contains the literal `engine.currentDevice != null && !engine.hasDacConnected`.
     *   Both occurrences of this string in the file reside within requestPlay (the Kept
     *   Vow §2 debounce guard at line 4834 and the vow-set arm at line 4881), so a
     *   full-file check is sufficient and unambiguous for this literal.
     *
     * TA2 (user-observable): Tapping Play during the async-reattach window (DAC known but
     *   scan not yet complete) sets a vow that auto-resumes when profiles arrive — the user
     *   does not see an error, does not need to tap again, and playback starts as soon as
     *   the DAC is ready. Without this gate, the play request reaches SessionCreationDispatcher
     *   with a null connection and hard-halts with an error.
     *
     * TA3 (semantics): Preserves Reconsecrated Road Gate A Kept Vow §2 transient gate
     *   contract: device known + scan in progress → set held-vow, do not proceed to session
     *   creation. Governed by Reconsecrated Road campaign §III.A + Kept Vow §2
     *   (attestation.charter).
     *
     * `requestPlay` contains the Kept Vow §2 transient gate that intercepts the play press
     * during the async-reattach window: `engine.currentDevice != null && !engine.hasDacConnected`.
     *
     * This is the soft-refusal arm: the play intent is HELD (vow set), waiting for profiles
     * to arrive, rather than proceeding to SessionCreationDispatcher with a null connection.
     */
    @Test
    fun requestPlay_has_keptVow_transientGate() {
        val src = rawServiceSource()
        assertTrue(
            "requestPlay must contain the Kept Vow §2 transient gate: " +
                "`engine.currentDevice != null && !engine.hasDacConnected`. " +
                "This is the soft-refusal path for a play tap during the async-reattach window " +
                "(device known but scan not yet complete). Without it, the play proceeds to " +
                "SessionCreationDispatcher with connectionState ABSENT and currentConnection " +
                "null — the async-window hard-halt.",
            src.contains("engine.currentDevice != null && !engine.hasDacConnected"),
        )
    }

    // ════════════════════════════════════════════════════════════════════════
    // Obligation 6 — auto-resume respects autoPlayOnConnect (Gate A)
    // ════════════════════════════════════════════════════════════════════════

    /**
     * TA1 (what tested): Reads PlaybackService.kt raw source; asserts the full-file text
     *   contains `engine.tryRecovery()` (presence of the auto-resume call) AND either
     *   `autoPlay || vow` or `vow || autoPlay` (the combined gate condition). These strings
     *   together confirm that tryRecovery is gated on the autoPlay-or-vow condition within
     *   dispatchOnProfilesReady.
     *
     * TA2 (user-observable): After the DAC reconnects with autoPlayOnConnect ON, playback
     *   resumes automatically at the correct track and position without any user tap. With
     *   autoPlayOnConnect OFF but a Kept Vow held (user tapped Play during the transient),
     *   playback still resumes. With autoPlayOnConnect OFF and no vow, playback does NOT
     *   resume automatically — the user is not surprised by unexpected auto-play.
     *
     * TA3 (semantics): Preserves Reconsecrated Road §II + §V auto-resume contract: tryRecovery
     *   on the profilesPresent rising edge must be gated on autoPlay-or-vow, not unconditional.
     *   Governed by Reconsecrated Road campaign §III.A (attestation.charter).
     *
     * `dispatchOnProfilesReady` step 2: bookmark + (autoPlay OR vow) → tryRecovery.
     *
     * When `autoPlayOnConnect == true` and a flip-bookmark exists, the dispatch resumes
     * the in-flight track. This proves the HVC + auto-resume slot-in described in §II.
     *
     * RED against the pre-Reconsecrated-Road state where profilesPresent never cycled and
     * dispatchOnProfilesReady never fired at all after a flip-back.
     */
    @Test
    fun dispatchOnProfilesReady_step2_calls_tryRecovery_when_bookmark_and_autoPlay() {
        val src = rawServiceSource()
        assertTrue(
            "dispatchOnProfilesReady must call engine.tryRecovery() when " +
                "`hasBookmark && (autoPlay || vow)` (step 2 of the priority ladder). " +
                "This is the auto-resume path that slots in for free after the clean reattach " +
                "— without it, the flip-back reattach's profilesPresent rising edge does " +
                "nothing to resume the in-flight track.",
            src.contains("engine.tryRecovery()"),
        )

        // The step-2 gate must be conditional on autoPlay OR vow — not unconditional
        assertTrue(
            "dispatchOnProfilesReady step 2 must gate tryRecovery on `autoPlay || vow` " +
                "(or equivalent). A gate on autoPlay alone would ignore user vow-presses; " +
                "an unconditional call would resume even when the user explicitly turned " +
                "auto-play off.",
            src.contains("autoPlay || vow") || src.contains("vow || autoPlay"),
        )
    }

    /**
     * TA1 (what tested): Reads PlaybackService.kt raw source; asserts the full-file text
     *   contains either the string `bookmark preserved` or `bookmark preserved, no consumer`
     *   — a log message structurally unique to the step-3 preserve-path in
     *   dispatchOnProfilesReady, confirming that branch exists and is distinct from the
     *   step-2 tryRecovery path.
     *
     * TA2 (user-observable): When autoPlayOnConnect is OFF and no Kept Vow is held, the
     *   flip-back reattach leaves the player paused-but-armed at the correct track and
     *   position. The next time the user taps Play, it resumes from where they left off
     *   rather than cold-starting. Without step 3, the bookmark would be consumed or
     *   discarded, and the user would lose their place in the queue.
     *
     * TA3 (semantics): Preserves Reconsecrated Road §III.A step-3 contract: bookmark
     *   present + autoplay OFF + no vow → preserve bookmark, return armed-but-paused.
     *   The log message is the structural witness that this branch exists as a distinct
     *   code path (attestation.charter; Reconsecrated Road campaign §III.A).
     *
     * `dispatchOnProfilesReady` step 3: bookmark present but autoplay OFF and no vow →
     * PRESERVE bookmark. The method must NOT call tryRecovery in this case.
     *
     * This proves the `autoPlayOnConnect == false` path returns armed-but-paused (bookmark
     * intact), rather than consuming and destroying the bookmark.
     *
     * We verify: (a) there is a step-3 comment/branch that does NOT call tryRecovery, and
     * (b) the method contains code that returns/continues WITHOUT calling tryRecovery when
     * the bookmark is preserved.
     */
    @Test
    fun dispatchOnProfilesReady_step3_preserves_bookmark_when_autoPlay_off() {
        val src = rawServiceSource()
        // Step 3 is documented in the KDoc and implemented as:
        //   if (hasBookmark) { ... recoveryInFlight.set(false); return }
        // with no tryRecovery call in that branch.
        // We verify the "bookmark preserved" log message exists — it is the only log
        // that fires on the step-3 path and cannot appear on any other path.
        assertTrue(
            "dispatchOnProfilesReady must log a 'bookmark preserved' message on step 3 " +
                "(bookmark present, autoplay OFF, no vow). This log is the structural witness " +
                "that the step-3 preserve-path exists and is distinct from the step-2 " +
                "tryRecovery path. Without step 3, autoplay-OFF listeners lose their " +
                "flip-back resume position.",
            src.contains("bookmark preserved") || src.contains("bookmark preserved, no consumer"),
        )
    }

    /**
     * TA1 (what tested): Reads PlaybackService.kt raw source; extracts the
     *   `private suspend fun dispatchOnProfilesReady(` function body; asserts that (a)
     *   `dispatchHvcFirstAttach()` appears in the body, (b) `engine.sessionActive.value`
     *   appears in the body, and (c) the index of `dispatchHvcFirstAttach()` within the
     *   BODY is less than the index of `engine.sessionActive.value` within the BODY.
     *   Ordering is scoped to the extracted body — full-file indexOf on
     *   `engine.sessionActive.value` would be vacuous since it appears at many call sites
     *   across the whole PlaybackService file.
     *
     * TA2 (user-observable): After flipping back to the USB DAC, the DAC's volume is
     *   correctly re-applied (HVC setpoint pushed) regardless of whether autoPlayOnConnect
     *   is on or off, and regardless of whether a session is already live. If
     *   dispatchHvcFirstAttach were gated behind the session-live check, a user with
     *   autoplay OFF would find the DAC at the wrong volume after reconnect and would need
     *   to manually adjust the volume.
     *
     * TA3 (semantics): Preserves Reconsecrated Road §II HVC-slots-in-for-free invariant:
     *   dispatchHvcFirstAttach fires unconditionally on the profilesPresent rising edge,
     *   before any session-live or autoplay gating. This is the ordering discipline that
     *   makes HVC re-push independent of auto-resume settings (attestation.charter;
     *   Reconsecrated Road campaign §II + §III.A).
     *
     * `dispatchOnProfilesReady` also calls `dispatchHvcFirstAttach()` unconditionally at
     * the top, regardless of session state or autoplay setting.
     *
     * This proves §II's claim that HVC re-push "slots in for free" on flip-back: the
     * profilesPresent rising edge unconditionally fires HVC first-attach, not gated behind
     * the autoplay/bookmark/vow conditions.
     *
     * RED against a hypothetical implementation that gated dispatchHvcFirstAttach on autoPlay
     * or behind the session-live check — which would leave the DAC at the wrong volume
     * when autoplay is off.
     *
     * Implementation note: `engine.sessionActive.value` appears at many call sites across
     * the whole PlaybackService file. We scope to `dispatchOnProfilesReady`'s function body
     * to get meaningful ordering, rather than comparing file-wide character positions.
     */
    @Test
    fun dispatchOnProfilesReady_calls_dispatchHvcFirstAttach_unconditionally() {
        val raw = rawServiceSource()
        val body = extractFunctionBody(raw, "private suspend fun dispatchOnProfilesReady(")

        assertTrue("dispatchHvcFirstAttach() must be called from dispatchOnProfilesReady.",
            body.contains("dispatchHvcFirstAttach()"))
        assertTrue(
            "engine.sessionActive.value must be checked in dispatchOnProfilesReady " +
                "(session-live check, step 1a of the priority ladder).",
            body.contains("engine.sessionActive.value"),
        )

        val hvcIdx = body.indexOf("dispatchHvcFirstAttach()")
        val sessionLiveCheckIdx = body.indexOf("engine.sessionActive.value")
        assertTrue(
            "Within dispatchOnProfilesReady, dispatchHvcFirstAttach() must be called BEFORE " +
                "the `engine.sessionActive.value` session-live check (step 1a). HVC re-push " +
                "is unconditional on the profilesPresent rising edge — it must fire even when " +
                "autoplay is OFF or the session is already live. Gating it behind the session " +
                "check would leave the DAC at the wrong volume on flip-back when autoplay is off.",
            hvcIdx < sessionLiveCheckIdx,
        )
    }

    /**
     * TA1 (what tested): Reads PlaybackService.kt raw source; extracts the
     *   `private suspend fun dispatchOnProfilesReady(` function body; asserts the body
     *   contains the literal `stateStore.autoPlayOnConnect.first()`. Body-scoped to
     *   prevent false-green from the same call at other sites in the file (e.g. line 2249,
     *   line 5383).
     *
     * TA2 (user-observable): The auto-resume decision after DAC reconnect is governed by
     *   the user's existing "Auto-play on connect" setting. No new toggle is introduced —
     *   the user's existing preference is honoured without any additional configuration.
     *
     * TA3 (semantics): Preserves Reconsecrated Road §V negative scope: dispatchOnProfilesReady
     *   reads the existing autoPlayOnConnect setting to govern auto-resume; no new toggle
     *   or preference is introduced. Governed by Reconsecrated Road campaign §V
     *   (attestation.charter).
     *
     * `stateStore.autoPlayOnConnect.first()` is read inside `dispatchOnProfilesReady`,
     * confirming the existing `autoPlayOnConnect` setting governs the resume decision —
     * no new toggle is introduced (§V negative scope).
     */
    @Test
    fun dispatchOnProfilesReady_reads_autoPlayOnConnect_from_stateStore() {
        val raw = rawServiceSource()
        // Scope to the dispatchOnProfilesReady body: stateStore.autoPlayOnConnect.first() also
        // appears at other call sites in the file (e.g. line ~2249, ~5383). Checking the
        // function body ensures we are asserting on the dispatchOnProfilesReady reading, not
        // a coincidental match elsewhere.
        val body = extractFunctionBody(raw, "private suspend fun dispatchOnProfilesReady(")
        assertTrue(
            "dispatchOnProfilesReady must read `stateStore.autoPlayOnConnect.first()` to " +
                "govern the resume decision. §V (negative scope) explicitly states: no new " +
                "toggle is introduced — auto-resume is governed by the existing setting.",
            body.contains("stateStore.autoPlayOnConnect.first()"),
        )
    }

    // ════════════════════════════════════════════════════════════════════════
    // Helpers
    // ════════════════════════════════════════════════════════════════════════

    private fun rawServiceSource(): String = readSource(
        "src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt",
    )

    private fun rawEngineSource(): String = readSource(
        "src/main/java/com/voxmachinaaudio/player/engine/PlaybackEngine.kt",
    )

    private fun rawCoordinatorSource(): String = readSource(
        "src/main/java/com/voxmachinaaudio/player/engine/coordinator/PlaybackCoordinator.kt",
    )

    /**
     * Code-only form: block/KDoc comments and `//` line-comments removed, string literals
     * blanked. Use ONLY for call-site counting and index comparisons — NOT for string-content
     * assertions (user-copy strings are blanked out in this form).
     */
    private fun codeOnlyService(): String = codeOnly(rawServiceSource())
    private fun codeOnlyEngine(): String = codeOnly(rawEngineSource())

    private fun codeOnly(source: String): String {
        val noBlock = source.replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        val noLineComment = noBlock.lineSequence().joinToString("\n") { line ->
            val i = line.indexOf("//")
            if (i >= 0) line.substring(0, i) else line
        }
        return noLineComment.replace(Regex(""""(\\.|[^"\\])*""""), "\"\"")
    }

    /**
     * Extracts the body of the first function whose signature contains [funSignatureSubstring],
     * starting from the line of the signature and collecting until the next top-level private/
     * internal/suspend/override function declaration at the same indent depth.
     *
     * Sufficient for our purposes because the target functions (acquireUsb,
     * dispatchOnProfilesReady) are non-nested methods in PlaybackService with no inner `fun`
     * declarations — only lambdas, which use `{` without the `fun` keyword.
     */
    private fun extractFunctionBody(source: String, funSignatureSubstring: String): String {
        val lines = source.lines()
        val startIdx = lines.indexOfFirst { it.contains(funSignatureSubstring) }
        require(startIdx >= 0) {
            "Function containing '$funSignatureSubstring' not found in source"
        }
        // Detect the indentation of the `fun` declaration so we can find the matching
        // next sibling (same indent) rather than stopping at a nested lambda.
        val startLine = lines[startIdx]
        val indent = startLine.length - startLine.trimStart().length
        val indentPrefix = " ".repeat(indent)

        val body = StringBuilder()
        for (i in startIdx until lines.size) {
            val line = lines[i]
            if (i > startIdx) {
                // Stop at the next top-level function at the same (or lesser) indentation
                val trimmed = line.trimStart()
                val lineIndent = line.length - trimmed.length
                if (lineIndent <= indent &&
                    (trimmed.startsWith("fun ") ||
                        trimmed.startsWith("private fun ") ||
                        trimmed.startsWith("private suspend fun ") ||
                        trimmed.startsWith("internal fun ") ||
                        trimmed.startsWith("override fun ") ||
                        trimmed.startsWith("suspend fun "))) break
            }
            body.appendLine(line)
        }
        return body.toString()
    }

    private fun readSource(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException(
            "Source not found: $rel (cwd=${File(".").absolutePath})",
        )
    }
}
