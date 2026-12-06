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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.ui.viewmodel.serializeProfiles
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Cross-language parity tests for [serializeProfiles].
 *
 * Every vector here must produce byte-identical output to the TypeScript
 * `canonicalizeProfiles()` in `functions/witness.ts` when given equivalent
 * input. When S6-spike TypeScript vectors are updated, the Kotlin vectors
 * here must be updated to match.
 *
 * **Canonicalization Contract (§Canonicalization Contract in campaign doc):**
 * - Profiles sorted ascending by (interfaceNumber, alternateSetting).
 * - Per profile: keys in ASCII order: alt, bits, channels, fmt, if, range,
 *   rates, speed, subslot, sync, uac.
 * - rates sorted ascending.
 * - range=null emitted as literal `null` token, NEVER omitted.
 * - No whitespace between tokens.
 *
 * Rite of the Witnessing — G2 ProfileCanonicalParityTest.
 */
@RunWith(Parameterized::class)
class ProfileCanonicalParityTest(
    private val description: String,
    private val profiles: List<ProfileMapper.PublicProfile>,
    private val expected: String,
) {

    @Test
    fun `serializeProfiles — canonical parity`() {
        assertEquals("[$description]", expected, serializeProfiles(profiles))
    }

    companion object {

        /** Helper to build a [ProfileMapper.PublicProfile] with common defaults. */
        private fun pub(
            interfaceNumber: Int = 1,
            alternateSetting: Int = 1,
            syncType: String = "async",
            channelCount: Int = 2,
            subslotSize: Int = 4,
            bitResolution: Int = 32,
            sampleRates: List<Int> = listOf(44_100, 96_000),
            continuousRange: IntRange? = null,
            formatType: String = "pcm",
            usbSpeedClass: String = "high",
            uac: Int = 2,
        ) = ProfileMapper.PublicProfile(
            interfaceNumber = interfaceNumber,
            alternateSetting = alternateSetting,
            syncType = syncType,
            channelCount = channelCount,
            subslotSize = subslotSize,
            bitResolution = bitResolution,
            sampleRates = sampleRates,
            continuousRange = continuousRange,
            formatType = formatType,
            usbSpeedClass = usbSpeedClass,
            uac = uac,
        )

        private const val V11_EXPECTED =
            """[{"alt":1,"bits":24,"channels":2,"fmt":"pcm","if":4,"range":null,"rates":[44100,48000,96000],"speed":"full","subslot":3,"sync":"none","uac":1},{"alt":2,"bits":16,"channels":2,"fmt":"pcm","if":4,"range":null,"rates":[44100,48000,96000],"speed":"full","subslot":2,"sync":"none","uac":1}]"""

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun data(): List<Array<Any>> = listOf(
            // V1: Empty list → "[]"
            arrayOf(
                "empty list",
                emptyList<ProfileMapper.PublicProfile>(),
                "[]",
            ),
            // V2: Single PCM async profile, null range, 2 rates
            arrayOf(
                "single PCM async profile null range",
                listOf(pub()),
                """[{"alt":1,"bits":32,"channels":2,"fmt":"pcm","if":1,"range":null,"rates":[44100,96000],"speed":"high","subslot":4,"sync":"async","uac":2}]""",
            ),
            // V3: Single DSD profile, isUac1, null range
            arrayOf(
                "single DSD adaptive uac1 profile",
                listOf(
                    pub(
                        syncType = "adaptive",
                        formatType = "dsd_raw",
                        uac = 1,
                        bitResolution = 1,
                        subslotSize = 4,
                        sampleRates = listOf(2_822_400, 5_644_800),
                        usbSpeedClass = "high",
                    ),
                ),
                """[{"alt":1,"bits":1,"channels":2,"fmt":"dsd_raw","if":1,"range":null,"rates":[2822400,5644800],"speed":"high","subslot":4,"sync":"adaptive","uac":1}]""",
            ),
            // V4: Single profile with non-null continuous range
            arrayOf(
                "single profile with continuousRange 44100..192000",
                listOf(pub(continuousRange = 44_100..192_000)),
                """[{"alt":1,"bits":32,"channels":2,"fmt":"pcm","if":1,"range":[44100,192000],"rates":[44100,96000],"speed":"high","subslot":4,"sync":"async","uac":2}]""",
            ),
            // V5: Two profiles — sorted ascending by (if, alt)
            arrayOf(
                "two profiles if=1/alt=2 and if=1/alt=1 — sorted by alt",
                listOf(
                    pub(interfaceNumber = 1, alternateSetting = 2, sampleRates = listOf(96_000)),
                    pub(interfaceNumber = 1, alternateSetting = 1, sampleRates = listOf(44_100)),
                ),
                """[{"alt":1,"bits":32,"channels":2,"fmt":"pcm","if":1,"range":null,"rates":[44100],"speed":"high","subslot":4,"sync":"async","uac":2},{"alt":2,"bits":32,"channels":2,"fmt":"pcm","if":1,"range":null,"rates":[96000],"speed":"high","subslot":4,"sync":"async","uac":2}]""",
            ),
            // V6: Two profiles sorted by interfaceNumber
            arrayOf(
                "two profiles if=2/alt=1 and if=1/alt=1 — sorted by interfaceNumber",
                listOf(
                    pub(interfaceNumber = 2, alternateSetting = 1, sampleRates = listOf(48_000)),
                    pub(interfaceNumber = 1, alternateSetting = 1, sampleRates = listOf(44_100)),
                ),
                """[{"alt":1,"bits":32,"channels":2,"fmt":"pcm","if":1,"range":null,"rates":[44100],"speed":"high","subslot":4,"sync":"async","uac":2},{"alt":1,"bits":32,"channels":2,"fmt":"pcm","if":2,"range":null,"rates":[48000],"speed":"high","subslot":4,"sync":"async","uac":2}]""",
            ),
            // V7: Rates in ascending order — serializeProfiles preserves the order received.
            // ProfileMapper.toPublicSlice is responsible for pre-sorting; serializeProfiles
            // emits rates in the order present in PublicProfile.sampleRates (as-is).
            arrayOf(
                "rates pre-sorted ascending — serializeProfiles preserves order",
                listOf(pub(sampleRates = listOf(44_100, 96_000, 192_000))),
                """[{"alt":1,"bits":32,"channels":2,"fmt":"pcm","if":1,"range":null,"rates":[44100,96000,192000],"speed":"high","subslot":4,"sync":"async","uac":2}]""",
            ),
            // V8: Full USB speed class
            arrayOf(
                "UsbSpeedClass FULL → speed=full",
                listOf(pub(usbSpeedClass = "full")),
                """[{"alt":1,"bits":32,"channels":2,"fmt":"pcm","if":1,"range":null,"rates":[44100,96000],"speed":"full","subslot":4,"sync":"async","uac":2}]""",
            ),
            // V9: sync string variants in key order
            arrayOf(
                "sync=sync (synchronous) maps correctly",
                listOf(pub(syncType = "sync")),
                """[{"alt":1,"bits":32,"channels":2,"fmt":"pcm","if":1,"range":null,"rates":[44100,96000],"speed":"high","subslot":4,"sync":"sync","uac":2}]""",
            ),
            // V10: Single-rate profile, channels=1 (mono), subslot=2, bits=16, uac=1, full speed
            arrayOf(
                "mono 16-bit uac1 full-speed profile",
                listOf(
                    pub(
                        channelCount = 1,
                        subslotSize = 2,
                        bitResolution = 16,
                        sampleRates = listOf(44_100),
                        usbSpeedClass = "full",
                        uac = 1,
                        syncType = "sync",
                    ),
                ),
                """[{"alt":1,"bits":16,"channels":1,"fmt":"pcm","if":1,"range":null,"rates":[44100],"speed":"full","subslot":2,"sync":"sync","uac":1}]""",
            ),
            // V11: sync=none BT-W5 UAC1 full-speed two-alt interface (input order alt 2, alt 1).
            // Must be identical to the site repository's copy of this vector.
            arrayOf(
                "sync=none BT-W5 UAC1 full-speed two-alt interface",
                listOf(
                    pub(
                        interfaceNumber = 4,
                        alternateSetting = 2,
                        syncType = "none",
                        channelCount = 2,
                        subslotSize = 2,
                        bitResolution = 16,
                        sampleRates = listOf(44_100, 48_000, 96_000),
                        usbSpeedClass = "full",
                        uac = 1,
                    ),
                    pub(
                        interfaceNumber = 4,
                        alternateSetting = 1,
                        syncType = "none",
                        channelCount = 2,
                        subslotSize = 3,
                        bitResolution = 24,
                        sampleRates = listOf(44_100, 48_000, 96_000),
                        usbSpeedClass = "full",
                        uac = 1,
                    ),
                ),
                V11_EXPECTED,
            ),
        )
    }
}
