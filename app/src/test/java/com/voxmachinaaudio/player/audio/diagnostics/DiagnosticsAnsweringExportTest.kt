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

import com.voxmachinaaudio.player.audio.AnsweringCause
import com.voxmachinaaudio.player.audio.AnsweringCondition
import com.voxmachinaaudio.player.audio.AnsweringWitness
import com.voxmachinaaudio.player.audio.AnsweringWitness.CaptureAlt
import com.voxmachinaaudio.player.audio.AnsweringWitness.Source
import com.voxmachinaaudio.player.audio.AnsweringWitness.Unmet
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * The diagnostics export's "Answering source" line.
 *
 * TA1 (what tested): a profile that carries a [Source] exports `Answering source: iface N, EP 0xNN, bInterval N,
 *   alts [a:bytes/bpf, ...]`; one that carries [Unmet] exports `Answering source: none (FUNCTION|PARTNER|INTERVAL)`;
 *   one that carries null exports no such line (every pre-existing export is unchanged).
 * TA2 (user-observable): a report a listener sends states which capture stream answers the DAC's playback, or why
 *   none does, and says nothing at all for a device the rule never applied to.
 * TA3 (semantics): the line rides under its alt's profile line.
 */
class DiagnosticsAnsweringExportTest {

    private val exporter = DiagnosticsTextExporter(
        ExportEnvironment(versionName = "9.9.9", versionCode = 999, buildType = "test", androidRelease = "TestOS", androidSdkInt = 99, brand = "Forge", model = "TestModel"),
        Clock.fixed(Instant.parse("2026-04-30T12:00:00Z"), ZoneOffset.UTC),
    )

    private fun profile(alt: Int, answering: AnsweringWitness?) = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = alt,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 24,
        maxPacketSize = 400,
        sampleRates = setOf(48_000),
        formatType = DescriptorProfile.FORMAT_TYPE_PCM,
        answering = answering,
    )

    private fun export(vararg profiles: DescriptorProfile): String {
        val device = DeviceDiagnostics(
            vendorId = 0x1234, productId = 0x5678, deviceName = "Test DAC", audioSpecVersion = 0x0200,
            altSettingCount = profiles.size, chosenAltSetting = 1, endpointAddress = 0x01, feedbackEndpointAddress = 0,
            syncType = SyncType.ASYNCHRONOUS, clockRangeQuerySucceeded = false, setCurSucceeded = false,
            discoveredSampleRates = setOf(48_000), scanLog = emptyList(),
            dacCapabilities = DacCapabilities(
                dsdProfile = DsdCapabilityScanner.DacDsdProfile(),
                descriptorProfiles = profiles.toList(),
            ),
        )
        return exporter.build(PlaybackDiagnostics(device = device))
    }

    private fun lines(out: String) = out.lines().map { it.trim() }.filter { it.contains("Answering source") }

    @Test
    fun `a Source exports its capture interface, endpoint, interval and alts`() {
        val out = export(profile(1, Source(2, 0x81, 1, listOf(CaptureAlt(1, 400, 16)))))
        assertTrue(out, out.contains("Answering source: iface 2, EP 0x81, bInterval 1, alts [1:400/16]"))
        assertEquals(1, lines(out).size)
    }

    @Test
    fun `several alts are listed in order and a single digit endpoint is padded to two hex digits`() {
        val out = export(profile(1, Source(3, 0x0A or 0x80, 4, listOf(CaptureAlt(1, 400, 16), CaptureAlt(2, 1024, 8)))))
        assertTrue(out, out.contains("Answering source: iface 3, EP 0x8a, bInterval 4, alts [1:400/16, 2:1024/8]"))
        val low = export(profile(1, Source(2, 0x01, 1, listOf(CaptureAlt(1, 400, 16)))))
        assertTrue(low, low.contains("Answering source: iface 2, EP 0x01, bInterval 1, alts [1:400/16]"))
    }

    @Test
    fun `each unmet condition exports its name`() {
        for (condition in AnsweringCondition.values()) {
            val out = export(profile(1, Unmet(condition)))
            assertTrue(out, out.contains("Answering source: none (${condition.name})"))
            assertFalse(out, out.contains("Answering source: iface"))
        }
    }

    @Test
    fun `a null witness exports no Answering source line and the rest of the export is unchanged`() {
        val withNull = export(profile(1, null))
        assertFalse(withNull, withNull.contains("Answering source"))
        // Nothing but the added line differs between a witnessed and an unwitnessed export of the same alt.
        val witnessed = export(profile(1, Unmet(AnsweringCondition.PARTNER)))
        val withoutWitnessLine = witnessed.lines().filterNot { it.contains("Answering source") }
        assertEquals(withNull.lines(), withoutWitnessLine)
    }

    @Test
    fun `the line sits directly under its own alt's continuousRange line and only there`() {
        val out = export(
            profile(1, Unmet(AnsweringCondition.INTERVAL)),
            profile(2, null),
            profile(3, Source(2, 0x81, 1, listOf(CaptureAlt(1, 400, 16)))),
        )
        val all = out.lines()
        fun profileLine(alt: Int) = all.indexOfFirst { it.contains("alt=$alt formatType=") }.also { assertTrue("no profile line for alt $alt", it >= 0) }
        for (alt in 1..3) {
            assertTrue(all[profileLine(alt) + 1], all[profileLine(alt) + 1].contains("continuousRange"))
        }
        assertTrue(all[profileLine(1) + 2], all[profileLine(1) + 2].contains("Answering source: none (INTERVAL)"))
        assertFalse("alt 2 carries no witness: ${all[profileLine(2) + 2]}", all[profileLine(2) + 2].contains("Answering source"))
        assertTrue(all[profileLine(3) + 2], all[profileLine(3) + 2].contains("Answering source: iface 2, EP 0x81, bInterval 1, alts [1:400/16]"))
        assertEquals(2, all.count { it.contains("Answering source") })
    }

    private fun deviceWith(capture: Int) = DeviceDiagnostics(
        vendorId = 0x1234, productId = 0x5678, deviceName = "Test DAC", audioSpecVersion = 0x0200,
        altSettingCount = 1, chosenAltSetting = 1, endpointAddress = 0x01, feedbackEndpointAddress = 0,
        captureEndpointAddress = capture,
        syncType = SyncType.ASYNCHRONOUS, clockRangeQuerySucceeded = false, setCurSucceeded = false,
        discoveredSampleRates = setOf(48_000), scanLog = emptyList(),
    )

    // TA1 (what tested): the [DEVICE] section exports `captureEndpointAddress` in both of its branches: with a device
    //   it prints the address in hex (0x82; 0x0 when the profile names no capture stream), without one it prints the
    //   null token, so the key is never absent.
    // TA2 (user-observable): a report names the capture endpoint a session was paced from.
    // Fails if: either branch drops the key.
    @Test
    fun `the device section exports the capture endpoint address with and without a device`() {
        val withDevice = exporter.build(PlaybackDiagnostics(device = deviceWith(0x82)))
        assertTrue(withDevice, withDevice.contains("captureEndpointAddress: 0x82"))
        val none = exporter.build(PlaybackDiagnostics(device = deviceWith(0)))
        assertTrue(none, none.contains("captureEndpointAddress: 0x0"))
        val noDevice = exporter.build(PlaybackDiagnostics())
        assertTrue(noDevice, noDevice.contains("captureEndpointAddress: $NULL_TOKEN"))
        for (out in listOf(withDevice, none, noDevice)) {
            assertEquals(1, out.lines().count { it.trim().startsWith("captureEndpointAddress:") })
        }
    }

    // TA1 (what tested): the [TRANSPORT] section exports `answeringCause` as the enum's name for every cause, and the
    //   null token without a transport.
    // TA2 (user-observable): a report says why a capture stream is, or is not, being followed.
    // Fails if: a cause is dropped from the export or the key is absent without a transport.
    @Test
    fun `the transport section exports the answering cause by name`() {
        for (cause in AnsweringCause.values()) {
            val out = exporter.build(PlaybackDiagnostics(transport = TransportDiagnostics(answeringCause = cause)))
            assertTrue(out, out.contains("answeringCause: ${cause.name}"))
            assertEquals(cause.name, 1, out.lines().count { it.trim().startsWith("answeringCause:") })
        }
        val noTransport = exporter.build(PlaybackDiagnostics())
        assertTrue(noTransport, noTransport.contains("answeringCause: $NULL_TOKEN"))
    }
}
