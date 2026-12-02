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

/**
 * Value of [StreamSpec.alternateSetting] when the spec was not built from a scanned profile
 * (test code; the default of that field).
 */
private const val NO_ALTERNATE_SETTING = -1

/**
 * The scanned profile a [StreamSpec] was built from, found by the spec's whole identity.
 *
 * A DAC may expose more than one audio-streaming interface, and an alternate-setting number is
 * unique only within one interface, so two profiles can carry the same alt number. A lookup by
 * alt number alone then answers with whichever profile is listed first, which may be the wrong
 * interface. The whole key is `(endpointAddress, alternateSetting)`: alts of one interface are
 * separated by alt number, and alts of different interfaces use different endpoint addresses.
 * That uniqueness is an assumption of USB specification compliance: the scanner does not
 * enforce it.
 *
 * Semantics, exactly:
 *  - [StreamSpec.alternateSetting] is [NO_ALTERNATE_SETTING] (a spec not built from a profile):
 *    the profile whose endpoint address, sync type, subslot size and bit resolution all equal the
 *    spec's, or null. This is the lookup the session dispatcher always made after its alt-number
 *    lookup missed.
 *  - Otherwise: the profile whose endpoint address AND alt number both equal the spec's, or
 *    null. There is no alt-number-only fallback; that fallback is the defect this function
 *    removes: a spec built from a profile carries
 *    that profile's endpoint address and alt number, so on a DAC whose alt numbers are unique
 *    the answer is the same profile the alt-number lookup gave.
 *
 * `quirkProfile.blacklistedAlternateSettings` and the Alt Manifest highlight remain alt-number
 * only: registry-keyed and outside this identity.
 */
internal fun profileFor(spec: StreamSpec, profiles: List<DescriptorProfile>): DescriptorProfile? =
    if (spec.alternateSetting == NO_ALTERNATE_SETTING) {
        profiles.firstOrNull {
            it.endpointAddress == spec.endpointAddress &&
                it.syncType == spec.syncType &&
                it.subslotSize == spec.subslotSize &&
                it.bitResolution == spec.bitResolution
        }
    } else {
        profiles.firstOrNull {
            it.endpointAddress == spec.endpointAddress && it.alternateSetting == spec.alternateSetting
        }
    }

/**
 * Why the profile a session is about to open [profile] is not the one [spec] was built from, or
 * null when they agree or the spec carries no alt identity (bound = selected).
 *
 * Agreement is `profile.endpointAddress == spec.endpointAddress && profile.alternateSetting ==
 * spec.alternateSetting`, the same key as [profileFor]. Not evaluated (null) when
 * [StreamSpec.alternateSetting] is [NO_ALTERNATE_SETTING]. The message names the reason and both
 * identities in plain words; it is the raw text of an `IllegalStateException`, which the live
 * playback-error route shows as the existing generic "Playback error" with this text as its
 * detail (no new user-visible string).
 */
internal fun boundProfileDisagreement(profile: DescriptorProfile, spec: StreamSpec): String? {
    if (spec.alternateSetting == NO_ALTERNATE_SETTING) return null
    if (profile.endpointAddress == spec.endpointAddress &&
        profile.alternateSetting == spec.alternateSetting
    ) {
        return null
    }
    return "Bound profile is not the selected one: bound iface ${profile.interfaceNumber} " +
        "alt ${profile.alternateSetting} endpoint ${endpointText(profile.endpointAddress)}, " +
        "selected alt ${spec.alternateSetting} endpoint ${endpointText(spec.endpointAddress)}"
}

private fun endpointText(address: Int): String = "0x" + address.toString(16).padStart(2, '0')
