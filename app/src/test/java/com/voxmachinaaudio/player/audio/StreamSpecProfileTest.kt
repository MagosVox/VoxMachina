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

package com.voxmachinaaudio.player.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Rite of the Reported Rate, G3 (the Whole Key): the pure lookup that finds the profile a
 * session spec was built from by the spec's whole identity, and the bound-equals-selected check
 * the session makes after opening the sink.
 *
 * Campaign document: `memory/completed/campaign_rite_of_the_reported_rate.md` (the INV-RR ids in
 * the TA3 lines are its section 6 invariants).
 */
class StreamSpecProfileTest {

    private fun profile(
        interfaceNumber: Int,
        alternateSetting: Int,
        endpointAddress: Int,
        subslotSize: Int = 3,
        bitResolution: Int = 24,
        syncType: SyncType = SyncType.ASYNCHRONOUS,
    ) = DescriptorProfile(
        interfaceNumber = interfaceNumber,
        alternateSetting = alternateSetting,
        endpointAddress = endpointAddress,
        feedbackEndpointAddress = 0,
        syncType = syncType,
        channelCount = 2,
        subslotSize = subslotSize,
        bitResolution = bitResolution,
        maxPacketSize = 294,
        sampleRates = setOf(44_100),
    )

    private fun specOf(p: DescriptorProfile, alternateSetting: Int = p.alternateSetting) = StreamSpec(
        sampleRateHz = 44_100,
        channelCount = 2,
        subslotSize = p.subslotSize,
        bitResolution = p.bitResolution,
        payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = p.endpointAddress,
        feedbackEndpointAddress = 0,
        syncType = p.syncType,
        maxPacketSize = 294,
        alternateSetting = alternateSetting,
    )

    /**
     * TA1: two interfaces share alt 1 (interface 1 on endpoint 0x01 listed first, interface 2 on
     *   endpoint 0x02 listed second); builds the spec of each and asserts the lookup returns the
     *   profile of the interface the spec was built from, including the one listed second, which an
     *   alt-number-only lookup would never return.
     * TA2: on a DAC with two stream interfaces numbered alike, the stream the Engine opens, and the
     *   rate it asks for, is the stream it chose, not its same-numbered twin that happens to be listed first.
     * TA3: INV-RR-3.1 (`memory/completed/campaign_rite_of_the_reported_rate.md:152`: (endpoint, alt) is the whole key), the spec-compliance assumption the lookup's KDoc restates.
     */
    @Test
    fun `two interfaces sharing an alt are told apart by endpoint`() {
        val first = profile(1, 1, 0x01)
        val second = profile(2, 1, 0x02)
        val profiles = listOf(first, second)
        assertSame(first, profileFor(specOf(first), profiles))
        assertSame(second, profileFor(specOf(second), profiles))
    }

    /**
     * TA1: for a fixture whose alt numbers are all unique (interface 2 alt 1, interface 1 alt 2,
     *   interface 1 alt 3), asserts that for each profile the whole-key lookup returns exactly the
     *   profile the pre-change alt-number-only lookup returned.
     * TA2: a DAC whose streams are all distinctly numbered gets the same stream opened as before
     *   the lookup learned the endpoint.
     * TA3: INV-RR-3.1 (`memory/completed/campaign_rite_of_the_reported_rate.md:152`, off-predicate
     *   verbatim for unique alt numbers).
     */
    @Test
    fun `unique alt numbers - the lookup returns what the alt-number-only lookup returned`() {
        val profiles = listOf(profile(2, 1, 0x02), profile(1, 2, 0x01), profile(1, 3, 0x01))
        for (p in profiles) {
            val altOnly = profiles.firstOrNull { it.alternateSetting == p.alternateSetting }
            assertSame(altOnly, profileFor(specOf(p), profiles))
        }
    }

    /**
     * TA1: a spec names alt 1 on endpoint 0x03, but the only alt-1 profile uses endpoint 0x01 (and
     *   a profile on endpoint 0x03 has alt 2); asserts the lookup returns null, not the alt-1 profile.
     * TA2: if the Engine's choice and the device's streams ever disagree, the track is refused
     *   cleanly instead of being played through a different stream than the one chosen.
     * TA3: INV-RR-3.2 (`memory/completed/campaign_rite_of_the_reported_rate.md:153`, never a silent
     *   hybrid): there is no alt-number-only fallback.
     */
    @Test
    fun `an alt number that matches another endpoint is not a match`() {
        val profiles = listOf(profile(1, 1, 0x01), profile(2, 2, 0x03))
        val spec = specOf(profile(9, 1, 0x03))
        assertNull(profileFor(spec, profiles))
    }

    /**
     * TA1: a spec with no alt identity (alt -1, the test default) finds the profile whose endpoint
     *   address, sync type, subslot size and bit resolution all equal its own, and returns null when
     *   any one differs (four variants: endpoint, subslot, bit resolution, sync type).
     * TA2: a stream request built without a chosen alt is matched only to a stream that really has
     *   its format, and is refused otherwise.
     * TA3: the dispatcher's pre-change fallback, kept verbatim for a spec without an alt identity
     *   (`memory/completed/campaign_rite_of_the_reported_rate.md:152`, INV-RR-3.1).
     */
    @Test
    fun `a spec without an alt identity keeps the endpoint sync subslot and bit lookup`() {
        val target = profile(1, 4, 0x05, subslotSize = 3, bitResolution = 24, syncType = SyncType.ASYNCHRONOUS)
        val profiles = listOf(profile(1, 1, 0x01), target)
        val spec = specOf(target, alternateSetting = -1)
        assertSame(target, profileFor(spec, profiles))
        assertNull(profileFor(spec.copy(endpointAddress = 0x06), profiles))
        assertNull(profileFor(spec.copy(subslotSize = 4), profiles))
        assertNull(profileFor(spec.copy(bitResolution = 16), profiles))
        assertNull(profileFor(spec.copy(syncType = SyncType.ADAPTIVE), profiles))
    }

    /**
     * TA1: calls the bound-equals-selected check with a profile that agrees with its spec (null), a
     *   spec with no alt identity whose endpoint differs (null, not evaluated), a profile on the
     *   wrong endpoint, and a profile on the wrong alt; asserts the exact message for the last two,
     *   which names the reason and both identities.
     * TA2: if the Engine is ever about to play through a different stream than the one it chose, the
     *   track stops at once with an error that names the stream chosen and the stream found, rather
     *   than playing through the wrong one.
     * TA3: INV-RR-3.2 (`memory/completed/campaign_rite_of_the_reported_rate.md:153`, bound = selected;
     *   not evaluated for a spec without an alt identity).
     */
    @Test
    fun `the bound-equals-selected check names the reason and both identities`() {
        val bound = profile(2, 1, 0x01)
        assertNull(boundProfileDisagreement(bound, specOf(bound)))
        assertNull(boundProfileDisagreement(bound, specOf(bound, alternateSetting = -1).copy(endpointAddress = 0x7f)))
        assertEquals(
            "Bound profile is not the selected one: bound iface 2 alt 1 endpoint 0x01, selected alt 1 endpoint 0x02",
            boundProfileDisagreement(bound, specOf(profile(1, 1, 0x02))),
        )
        assertEquals(
            "Bound profile is not the selected one: bound iface 2 alt 1 endpoint 0x01, selected alt 2 endpoint 0x01",
            boundProfileDisagreement(bound, specOf(profile(2, 2, 0x01))),
        )
    }
}
