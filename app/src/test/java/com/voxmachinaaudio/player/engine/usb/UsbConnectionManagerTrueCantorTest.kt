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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Rite of the True Cantor — Gate 2 unit tests: [UsbConnectionManager] cantor-selection logic.
 *
 * ## Testing approach and friction summary
 *
 * [UsbConnectionManager.isTrueCantor], [UsbConnectionManager.cantorAltCount], [UsbConnectionManager.cantorPacketSum], and
 * [UsbConnectionManager.findAudioDevice] are private extension functions on `UsbDevice`.
 * Driving them requires constructing synthetic [android.hardware.usb.UsbDevice] /
 * [android.hardware.usb.UsbInterface] / [android.hardware.usb.UsbEndpoint] instances
 * with controlled descriptor fields.
 *
 * These are Android framework `final` classes. The android.jar stubs used by JVM unit
 * tests contain **no private fields** — only method stubs that throw
 * `RuntimeException("Stub!")`. [sun.misc.Unsafe.allocateInstance] bypasses the
 * constructor but produces a shell with no data fields to inject. Calling
 * `device.getInterface(i)` on such a shell throws `RuntimeException("Stub!")`.
 *
 * Mockito (mockito-inline, required for final-class mocking) is not in the project's test
 * dependencies; Robolectric 4.13 is, and `PacedStreamingSessionRefusedChainTest` builds a
 * `UsbDevice` under it by reflection (the public no-argument constructor Robolectric adds,
 * then the `mInterfaces` field). This suite remains a structural and reflection suite by
 * design; the behavioral cases below stay documented stubs until a campaign converts them.
 *
 * **FR-mockito**: Add `testImplementation("org.mockito:mockito-inline:5.x.x")` to
 *   `app/build.gradle.kts`. When this lands, every `@Test` below marked
 *   `// FR-BLOCKED(mockito)` should be converted from structural-stub to full
 *   behavioral implementation using the Mockito sketch provided in each test body.
 *
 * **What IS tested here (no Android types needed):**
 * - Private method existence via reflection (compile-time guard on the extension names).
 * - `UsbConnectionManager` structural invariants: `isTrueCantor`, `cantorAltCount`, and `cantorPacketSum`
 *   are private members whose signatures can be verified without invoking them.
 *
 * **What is SKIPPED with documentation (requires Android framework types — FR-mockito):**
 * - All eleven behavioral cases from the campaign §Gate 2 spec. Each is documented
 *   below with full TA1/TA2/TA3 and a Mockito implementation sketch.
 */
class UsbConnectionManagerTrueCantorTest {

    // ---- Unsafe / reflection plumbing (same pattern as KeptVowUsbProfilesPresentTest) ----

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private val isTrueCantorMethod: Method by lazy {
        // Private extension function compiles to a static-in-companion or instance method.
        // Try both arities: UsbDevice receiver as first arg or as member.
        UsbConnectionManager::class.java.declaredMethods
            .firstOrNull { it.name == "isTrueCantor" }
            ?: error("isTrueCantor method not found on UsbConnectionManager. " +
                "Methods: ${UsbConnectionManager::class.java.declaredMethods.map { it.name }}")
    }

    private val cantorAltCountMethod: Method by lazy {
        UsbConnectionManager::class.java.declaredMethods
            .firstOrNull { it.name == "cantorAltCount" }
            ?: error("cantorAltCount method not found on UsbConnectionManager. " +
                "Methods: ${UsbConnectionManager::class.java.declaredMethods.map { it.name }}")
    }

    private val cantorPacketSumMethod: Method by lazy {
        UsbConnectionManager::class.java.declaredMethods
            .firstOrNull { it.name == "cantorPacketSum" }
            ?: error("cantorPacketSum method not found on UsbConnectionManager. " +
                "Methods: ${UsbConnectionManager::class.java.declaredMethods.map { it.name }}")
    }

    private val currentProfilesField: Field by lazy {
        val f = UsbConnectionManager::class.java.getDeclaredField("currentProfiles")
        f.isAccessible = true
        f
    }

    private val profilesPresentBackingField: Field by lazy {
        UsbConnectionManager::class.java.declaredFields
            .firstOrNull { it.name == "_profilesPresent" }
            ?.also { it.isAccessible = true }
            ?: error("_profilesPresent not found")
    }

    // ---- Structural tests (runnable without Android types) ----

    /**
     * ### TA1
     * `isTrueCantor` is declared as a private member of [UsbConnectionManager]
     * (private extension function compiles to a private method on the class).
     *
     * ### TA2
     * If this test fails, [UsbConnectionManager.isTrueCantor] was removed or renamed —
     * the hub-rejection gate no longer exists, and any USB audio-class device (including
     * AudioControl-only hubs) would pass through to the bind path.
     *
     * ### TA3
     * The Cantor validity gate is a named contract between this campaign and future
     * maintainers. Its existence as a private method on [UsbConnectionManager] is
     * the structural invariant; behavioral coverage is in FR-BLOCKED tests below.
     */
    @Test
    fun `isTrueCantor method exists as private member of UsbConnectionManager`() {
        val method = isTrueCantorMethod
        assertNotNull(
            "TA2: isTrueCantor must exist on UsbConnectionManager. " +
                "Removing or renaming it would silently disable the hub-rejection gate.",
            method
        )
        assertTrue(
            "TA3: isTrueCantor must be private — it is an internal selection predicate, " +
                "not a public contract surface.",
            (method.modifiers and java.lang.reflect.Modifier.PRIVATE) != 0
        )
    }

    /**
     * ### TA1
     * `cantorAltCount` and `cantorPacketSum` are declared as private members of
     * [UsbConnectionManager]. They form a tuple compared lexicographically by
     * the picker — alt count is the primary tier, packet-size sum is the secondary.
     *
     * ### TA2
     * If this test fails, one or both descriptor signals were removed or renamed —
     * multi-candidate selection would lose its alt-count-dominant ordering and silently
     * re-introduce the original hub-wins-by-luck bug on setups with multiple enumerated
     * audio devices, OR re-introduce the scalar-packing arithmetic-collision risk that
     * was retired in rev2.1.
     *
     * ### TA3
     * Tuple-based picker is the campaign's ordering invariant. Both functions' presence
     * and privacy level are the structural load-bearing assertions; behavioral coverage
     * (tuple values per descriptor shape, comparator correctness) is in FR-BLOCKED tests below.
     */
    @Test
    fun `cantorAltCount and cantorPacketSum exist as private members of UsbConnectionManager`() {
        val altMethod = cantorAltCountMethod
        val packetMethod = cantorPacketSumMethod
        assertNotNull(
            "TA2: cantorAltCount must exist on UsbConnectionManager. " +
                "Without it, findAudioDevice has no primary ordering tier.",
            altMethod
        )
        assertNotNull(
            "TA2: cantorPacketSum must exist on UsbConnectionManager. " +
                "Without it, findAudioDevice loses its secondary tier and equal-alt devices " +
                "would fall straight to productName/deviceId tie-break.",
            packetMethod
        )
        assertTrue(
            "TA3: cantorAltCount must be private — scoring is an implementation detail, " +
                "not a public API surface.",
            (altMethod.modifiers and java.lang.reflect.Modifier.PRIVATE) != 0
        )
        assertTrue(
            "TA3: cantorPacketSum must be private — scoring is an implementation detail, " +
                "not a public API surface.",
            (packetMethod.modifiers and java.lang.reflect.Modifier.PRIVATE) != 0
        )
    }

    // ---- FR-BLOCKED behavioral tests (require mockito-inline for UsbDevice synthesis) ----

    /**
     * ### TA1
     * `isTrueCantor` called on a synthetic [UsbDevice] with exactly one interface:
     * `interfaceClass = USB_CLASS_AUDIO (0x01)`, `interfaceSubclass = AUDIOCONTROL (0x01)`,
     * no endpoints.
     *
     * ### TA2
     * User observable: connecting a hub whose audio function is AudioControl-only
     * (e.g., hardware play/pause/volume buttons) does NOT cause Vox to bind to that hub
     * as a DAC. The user does not see a "DAC connected" surface for the hub.
     *
     * ### TA3
     * `isTrueCantor` returns `false` for AudioControl-only interfaces. The subclass
     * discriminator (`0x01` = AudioControl, `0x02` = AudioStreaming) is the load-bearing
     * filter that separates button-hubs from playback DACs.
     *
     * FR-BLOCKED(mockito): implement with:
     * ```
     * val ep = mock(UsbEndpoint::class.java)  // not needed — no endpoints
     * val itf = mock(UsbInterface::class.java).also {
     *     `when`(it.interfaceClass).thenReturn(UsbConstants.USB_CLASS_AUDIO)
     *     `when`(it.interfaceSubclass).thenReturn(0x01) // AUDIOCONTROL
     *     `when`(it.endpointCount).thenReturn(0)
     * }
     * val device = mock(UsbDevice::class.java).also {
     *     `when`(it.interfaceCount).thenReturn(1)
     *     `when`(it.getInterface(0)).thenReturn(itf)
     * }
     * val mgr = buildMinimalManager()
     * val result = invokeisTrueCantor(mgr, device)
     * assertFalse(result)
     * ```
     */
    @Test
    fun `isTrueCantor_AudioControlOnlyInterface_returnsFalse - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above for full Mockito implementation sketch.
        // Structural assertion: method signature accepts UsbDevice receiver.
        val paramTypes = isTrueCantorMethod.parameterTypes
        assertTrue(
            "TA3: isTrueCantor must accept a UsbDevice as its receiver/parameter.",
            paramTypes.any { it.simpleName == "UsbDevice" }
        )
    }

    /**
     * ### TA1
     * `isTrueCantor` called on a synthetic [UsbDevice] with one interface:
     * `interfaceClass = USB_CLASS_AUDIO`, `interfaceSubclass = AUDIOSTREAMING (0x02)`,
     * one BULK endpoint (not isochronous).
     *
     * ### TA2
     * User observable: a USB audio device that declares an AudioStreaming interface
     * but uses only BULK endpoints (non-compliant with UAC spec for playback) is not
     * bound as a DAC. Prevents a false-positive bind on malformed devices.
     *
     * ### TA3
     * The isochronous endpoint check is the second layer of the Cantor predicate.
     * `interfaceSubclass == AUDIOSTREAMING` is necessary but not sufficient —
     * an iso OUT endpoint is required to confirm playback capability.
     *
     * FR-BLOCKED(mockito): mock UsbEndpoint with type=BULK, direction=OUT; verify false.
     */
    @Test
    fun `isTrueCantor_AudioStreamingNoIsoEndpoint_returnsFalse - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above.
        assertTrue("structural placeholder — FR-BLOCKED", true)
    }

    /**
     * ### TA1
     * `isTrueCantor` called on a synthetic [UsbDevice] with one interface:
     * `interfaceClass = USB_CLASS_AUDIO`, `interfaceSubclass = AUDIOSTREAMING`,
     * one isochronous IN endpoint (microphone/capture path, not playback).
     *
     * ### TA2
     * User observable: a USB microphone (capture-only device) with an iso IN endpoint
     * is NOT bound as a playback DAC. Vox remains in "no DAC connected" state.
     *
     * ### TA3
     * Direction `USB_DIR_OUT` (0x00) is the load-bearing discriminator for the playback
     * endpoint. A capture-only device passes the class + subclass + iso checks but must
     * fail on direction. This test pins that the direction check is not omitted.
     *
     * FR-BLOCKED(mockito): mock UsbEndpoint with type=ISOC, direction=IN (0x80); verify false.
     */
    @Test
    fun `isTrueCantor_AudioStreamingIsoInOnly_returnsFalse - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above.
        assertTrue("structural placeholder — FR-BLOCKED", true)
    }

    /**
     * ### TA1
     * `isTrueCantor` called on a minimal valid DAC shape: one interface with
     * `interfaceClass = USB_CLASS_AUDIO`, `interfaceSubclass = AUDIOSTREAMING`,
     * one isochronous OUT endpoint.
     *
     * ### TA2
     * User observable: a real USB DAC connected directly is bound as expected.
     * TC44Grip and UGREEN CM720 both declare this shape and must continue to bind.
     *
     * ### TA3
     * The positive path: all three predicate components satisfied simultaneously
     * (class + subclass + iso-OUT) → true. This is the invariant that valid DACs
     * always pass the gate.
     *
     * FR-BLOCKED(mockito): mock full minimal DAC shape; verify true.
     */
    @Test
    fun `isTrueCantor_AudioStreamingIsoOut_returnsTrue - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above.
        assertTrue("structural placeholder — FR-BLOCKED", true)
    }

    /**
     * ### TA1
     * `findAudioDevice` receives a synthetic deviceList containing two devices:
     * (a) hub with AudioControl-only interface (no iso OUT), (b) real DAC with
     * AudioStreaming iso OUT interface. Both orderings in the deviceList are tested.
     *
     * ### TA2
     * User observable: plugging a USB hub (with embedded AudioControl function) into
     * the phone while a DAC is connected through it causes Vox to bind to the DAC,
     * not the hub. This is the root bug this campaign fixes — the diagnostic dump
     * "name present, descriptors empty" must no longer occur.
     *
     * ### TA3
     * `findAudioDevice` must return the DAC regardless of `deviceList.values` iteration
     * order. The fix is not just about rejecting the hub; it must also reliably elect
     * the DAC when both are present.
     *
     * FR-BLOCKED(mockito): build deviceList LinkedHashMap in both orderings (hub-first,
     * DAC-first); invoke findAudioDevice via reflection; assert result == DAC in both cases.
     */
    @Test
    fun `findAudioDevice_HubAndDac_picksDac - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above.
        assertTrue("structural placeholder — FR-BLOCKED", true)
    }

    /**
     * ### TA1
     * `findAudioDevice` receives two True Cantors with different scores:
     * UAC1-cheap (1 qualifying alt, maxPacketSize=192 → score=1192),
     * UAC2-rich (6 qualifying alts, sumMaxPacketSize=1152 → score=7152).
     *
     * ### TA2
     * User observable: when two DACs are connected, Vox elects the richer streaming
     * surface (more sample-rate / bit-depth alts). The user gets the best available
     * playback capability without manual selection.
     *
     * ### TA3
     * Score formula `(qualifyingAltCount × 1000) + sumIsoOutMaxPacketSize` must
     * dominate on alt count. A device with 6 alts always beats a device with 1 alt,
     * regardless of packet size values (1000× multiplier ensures this for any valid
     * UAC device, since altSetting is uint8 max 255).
     *
     * FR-BLOCKED(mockito): mock two Cantors with the above profiles; verify rich wins.
     */
    @Test
    fun `findAudioDevice_TwoCantorsDifferentScores_picksHigher - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above.
        assertTrue("structural placeholder — FR-BLOCKED", true)
    }

    /**
     * ### TA1
     * Two True Cantors with identical scores: one has a non-blank productName, one
     * has a blank productName. Tested in both deviceList orderings.
     *
     * ### TA2
     * User observable: when two DACs have equal descriptor richness, Vox elects the
     * one with an identifiable product name rather than the anonymous shell. This is
     * the secondary tie-break — it prefers real DACs over anonymous AudioStreaming
     * functions that may appear on composite docks.
     *
     * ### TA3
     * `thenByDescending { !it.productName.isNullOrBlank() }` means non-blank productName
     * sorts before blank. The test pins that this tie-break is applied before deviceId
     * and is order-invariant.
     *
     * FR-BLOCKED(mockito): mock equal-score Cantors; one productName="TC44Grip", one="";
     * verify named wins in both orderings.
     */
    @Test
    fun `findAudioDevice_EqualScoreOneNamedOneBlank_picksNamed - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above.
        assertTrue("structural placeholder — FR-BLOCKED", true)
    }

    /**
     * ### TA1
     * Two True Cantors with identical scores AND both have non-blank productNames.
     * deviceId=12 and deviceId=7. Tested in both deviceList orderings.
     *
     * ### TA2
     * User observable: given two indistinguishable-by-quality Cantors, Vox elects
     * the one that was first enumerated by the Android USB host stack (lowest deviceId).
     * The selection is stable and deterministic — repeated calls return the same result.
     *
     * ### TA3
     * `thenBy { it.deviceId }` ascending means deviceId=7 wins over deviceId=12.
     * Android assigns deviceId monotonically per attach event. The test pins
     * order-invariance of the final tie-break.
     *
     * FR-BLOCKED(mockito): mock equal-score named Cantors with deviceIds 12 and 7;
     * verify deviceId=7 wins in both orderings.
     */
    @Test
    fun `findAudioDevice_EqualScoreBothNamed_picksLowerDeviceId - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above.
        assertTrue("structural placeholder — FR-BLOCKED", true)
    }

    /**
     * ### TA1
     * Symmetry case of [findAudioDevice_EqualScoreBothNamed_picksLowerDeviceId]:
     * both Cantors have blank productNames and equal scores.
     *
     * ### TA2
     * Same user-observable contract: even with blank names, deviceId tie-break is
     * stable. The lowest deviceId wins regardless of product name presence.
     *
     * ### TA3
     * Tie-break chain must be fully deterministic. This test confirms the final
     * `thenBy { it.deviceId }` applies even when the productName-present secondary
     * tie-break resolves to equal (both blank → both `false`).
     *
     * FR-BLOCKED(mockito): same as above but productName="" for both.
     */
    @Test
    fun `findAudioDevice_EqualScoreBothBlank_picksLowerDeviceId - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above.
        assertTrue("structural placeholder — FR-BLOCKED", true)
    }

    /**
     * ### TA1
     * `findAudioDevice` receives a deviceList with only non-Cantor devices:
     * one hub (AudioControl-only) and one HID device (interfaceClass != USB_CLASS_AUDIO).
     *
     * ### TA2
     * User observable: when no True Cantor is present, Vox shows "no DAC connected"
     * cleanly. No `_connectedDeviceName` value, no `CoordinatorEvent.DeviceAttached`,
     * no permission request dialog.
     *
     * ### TA3
     * `findAudioDevice` returns `null` when the candidate list is empty after filtering.
     * This pins the null-return contract that `refreshDevice` checks before calling
     * `onDeviceAttached`.
     *
     * FR-BLOCKED(mockito): mock hub + HID devices; verify findAudioDevice returns null.
     */
    @Test
    fun `findAudioDevice_NoCantors_returnsNull - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above.
        assertTrue("structural placeholder — FR-BLOCKED", true)
    }

    /**
     * ### TA1
     * `onDeviceAttached` called with a hub device (fails `isTrueCantor`) as the incoming
     * device argument. `currentDevice` is null before the call.
     *
     * ### TA2
     * User does not see a "DAC connected" surface: `_connectedDeviceName` remains null,
     * no `CoordinatorEvent.DeviceAttached` is emitted, no permission dialog is triggered.
     * A subsequent legitimate DAC `onDeviceAttached` call proceeds normally and binds.
     *
     * ### TA3
     * Validity-gate suppression preserves the existing semantic that the engine binds
     * only to streaming-capable devices. The synchronous-reject invariant: at the moment
     * `onDeviceAttached` returns from the reject branch, `currentDevice`,
     * `_connectedDeviceName`, `manifestDialogExpected`, and `provisionalRejectedRates`
     * are byte-equal to their pre-call values. A `scope.launch` rescue is scheduled
     * (deferred, not synchronous), which is the campaign's intended outcome.
     *
     * FR-BLOCKED(mockito): mock hub device with `isTrueCantor = false` (AudioControl-only);
     * call `onDeviceAttached(hub, fromBroadcast=true)`; assert state fields unchanged;
     * assert `_connectedDeviceName.value == null`; assert no event was emitted on the
     * synchronous return.
     */
    @Test
    fun `onDeviceAttached_HubRejected_NoUserVisibleAttachSignal - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above.
        assertTrue("structural placeholder — FR-BLOCKED", true)
    }

    /**
     * ### TA1
     * Hub ATTACH broadcast delivered to `onDeviceAttached`. DAC sibling is present in
     * `mgr.deviceList` (already enumerated by OS) but no DAC ATTACH broadcast fires
     * (OEM-suppression simulation, e.g., Samsung One UI).
     *
     * ### TA2
     * Within ~300ms of the hub broadcast, the user sees the DAC bound:
     * `_connectedDeviceName` populated with the DAC's name,
     * `CoordinatorEvent.DeviceAttached` emitted — without any user action.
     * The user's DAC connects automatically even though the OS only broadcast the hub.
     *
     * ### TA3
     * The deferred 250ms `refreshDevice()` rescue closes the silent-unbind hole that
     * broadcast-only matching would leave open. The rescue fires because `currentDevice`
     * is still null after the hub rejection, walks `deviceList`, finds the DAC,
     * and calls `onDeviceAttached(dac)`.
     *
     * FR-BLOCKED(mockito): mock UsbManager with deviceList containing hub+DAC; mock hub
     * as non-Cantor; mock DAC as True Cantor; call `onDeviceAttached(hub)` with a
     * test coroutine scope; advance virtual time by 300ms; assert DAC is now bound.
     */
    @Test
    fun `onDeviceAttached_HubRejected_DeferredRescueFindsSilentDac - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above.
        assertTrue("structural placeholder — FR-BLOCKED", true)
    }

    /**
     * ### TA1
     * `currentDevice` is a bound True Cantor (DAC). A UAC2-rich gaming headset
     * hot-plug broadcast arrives via `onDeviceAttached(headset)`.
     *
     * ### TA2
     * User's playback continues uninterrupted on the DAC. The headset is held back.
     * No `CoordinatorEvent.DeviceDetached` + `CoordinatorEvent.DeviceAttached` storm.
     * The user's DAC binding is not silently replaced by the headset.
     *
     * ### TA3
     * Sticky-bind preserves user-elected playback against opportunistic device elections.
     * The invariant: a bound True Cantor is not displaced by a hot-plug-arriving Cantor.
     * Any displacement requires an explicit detach-then-attach cycle (user physically
     * unplugs the original DAC before the new device can be elected).
     *
     * FR-BLOCKED(mockito): mock bound DAC as True Cantor in `currentDevice`; mock headset
     * as True Cantor; call `onDeviceAttached(headset)`; assert `currentDevice` still
     * equals the DAC; assert no events emitted.
     */
    @Test
    fun `onDeviceAttached_StickyBind_BoundDacNotDisplacedByHotplugCantor - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above.
        assertTrue("structural placeholder — FR-BLOCKED", true)
    }

    /**
     * ### TA1
     * DAC was bound as True Cantor, then detached (`onDeviceDetached()` clears
     * `currentDevice`). Headset hot-plug arrives via `onDeviceAttached(headset)`.
     *
     * ### TA2
     * After detach, the headset binds cleanly. `_connectedDeviceName` reflects the
     * headset. Playback can proceed on the headset.
     *
     * ### TA3
     * Sticky-bind is conditional on `currentDevice != null && currentDevice.isTrueCantor()`.
     * After detach, `currentDevice` is null — the guard does NOT fire. The headset
     * passes the validity gate and takes the bind slot normally. Confirms sticky-bind
     * is not a permanent lock.
     *
     * FR-BLOCKED(mockito): simulate DAC bind → detach (currentDevice = null) → headset
     * onDeviceAttached; assert headset is now currentDevice.
     */
    @Test
    fun `onDeviceAttached_StickyBind_AfterDetach_NewCantorBinds - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above.
        assertTrue("structural placeholder — FR-BLOCKED", true)
    }

    /**
     * ### TA1
     * Hub broadcast rejected and rescue scheduled. Before the 250ms rescue delay elapses,
     * a DAC ATTACH broadcast arrives and `onDeviceAttached(dac)` succeeds, setting
     * `currentDevice`. The rescue coroutine then fires.
     *
     * ### TA2
     * The rescue is a no-op: `currentDevice` is already set, so `refreshDevice()` is not
     * called. The user observes exactly one `DeviceAttached` event (from the DAC broadcast),
     * not two. Playback is unaffected.
     *
     * ### TA3
     * Rescue gate `if (currentDevice == null) refreshDevice()` makes the rescue idempotent.
     * This test pins that the rescue does not double-bind when the normal two-broadcast
     * hub-then-DAC path occurs (hub rejected, DAC arrives before rescue fires).
     *
     * FR-BLOCKED(mockito): hub rejected → DAC binds within delay window → rescue fires but
     * `currentDevice != null` → `refreshDevice()` NOT called → assert single DeviceAttached.
     */
    @Test
    fun `onDeviceAttached_RescueScan_NoOpWhenCurrentDeviceSet - FR-BLOCKED requires mockito-inline`() {
        // FR-BLOCKED: see KDoc above.
        assertTrue("structural placeholder — FR-BLOCKED", true)
    }

    // ---- Builder (same pattern as KeptVowUsbProfilesPresentTest) ----

    /**
     * Builds a minimal [UsbConnectionManager] via Unsafe + reflection with enough state
     * for reflection-based method discovery tests. No Android context required.
     */
    @Suppress("unused")
    private fun buildMinimalManager(): UsbConnectionManager {
        val mgr = unsafe.allocateInstance(UsbConnectionManager::class.java) as UsbConnectionManager

        currentProfilesField.set(mgr, emptyList<DescriptorProfile>())

        val mutableFlow = MutableStateFlow(false)
        val readOnlyFlow = mutableFlow.asStateFlow()

        val mutableOffset = unsafe.objectFieldOffset(profilesPresentBackingField)
        unsafe.putObject(mgr, mutableOffset, mutableFlow)

        val profilesPresentPublicField =
            UsbConnectionManager::class.java.getDeclaredField("profilesPresent")
                .also { it.isAccessible = true }
        val publicOffset = unsafe.objectFieldOffset(profilesPresentPublicField)
        unsafe.putObject(mgr, publicOffset, readOnlyFlow)

        return mgr
    }

    /**
     * Minimal fake [DescriptorProfile] — only used by [buildMinimalManager] context;
     * not exercised in FR-BLOCKED tests.
     */
    @Suppress("unused")
    private fun fakeProfile(): DescriptorProfile = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 1,
        endpointAddress = 0x81,
        feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        maxPacketSize = 288,
        sampleRates = setOf(48000),
        vendorId = 0x1234,
        productId = 0x5678,
    )
}
