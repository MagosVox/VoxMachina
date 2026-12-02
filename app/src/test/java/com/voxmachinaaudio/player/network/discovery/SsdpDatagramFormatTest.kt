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

package com.voxmachinaaudio.player.network.discovery

import com.voxmachinaaudio.player.network.VoxNetworkModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies that [SsdpClient.buildMSearchBytes] produces a datagram that conforms
 * to UPnP Device Architecture 1.1 §1.3.2 / HTTPU draft-goland-http-udp-01 §3 line-ending
 * mandate (WL-1 / A1).
 *
 * **Invariant WL-1:** SSDP M-SEARCH datagram conforms to UPnP 1.1 §1.3.2 / HTTPU §3
 * CRLF mandate. All HTTP-style headers and the empty terminator line use `\r\n`.
 * No bare `\n` appears outside a CRLF pair.
 *
 * Uses [SsdpClient.buildMSearchBytes] which is package-private (internal). The test
 * resides in the same package so no reflection is needed.
 */
class SsdpDatagramFormatTest {

    private val client = SsdpClient()

    @Test
    fun `buildMSearchBytes contains no bare LF outside CRLF pairs`() {
        val bytes = client.buildMSearchBytes()
        val text = bytes.toString(Charsets.UTF_8)

        // Find every LF character; each must be immediately preceded by a CR.
        val lfPositions = text.indices.filter { text[it] == '\n' }
        assertTrue("Datagram must contain at least one LF", lfPositions.isNotEmpty())

        for (pos in lfPositions) {
            assertTrue(
                "LF at index $pos must be preceded by CR (bare LF found): '${text.substring(maxOf(0, pos - 3), minOf(text.length, pos + 3)).escape()}'",
                pos > 0 && text[pos - 1] == '\r',
            )
        }
    }

    @Test
    fun `buildMSearchBytes all header lines end with CRLF`() {
        val bytes = client.buildMSearchBytes()
        val text = bytes.toString(Charsets.UTF_8)

        // Split on CRLF; all non-empty lines must have been properly terminated.
        // The last split segment after the final \r\n terminator will be empty.
        val lines = text.split("\r\n")
        // The mandatory M-SEARCH header lines we expect to find.
        // USER-AGENT added at P2 #1 (Second Verse of the Honored Wire).
        val expectedHeaders = listOf(
            "M-SEARCH * HTTP/1.1",
            "HOST: ${SsdpClient.MULTICAST_GROUP}:${SsdpClient.SSDP_PORT}",
            "MAN: \"ssdp:discover\"",
            "MX: ${SsdpClient.MX_SECONDS}",
            "USER-AGENT: ${VoxNetworkModule.USER_AGENT}",
            "ST: ${SsdpClient.MEDIA_SERVER_ST}",
        )
        for (expected in expectedHeaders) {
            assertTrue(
                "Expected header line '$expected' not found in datagram. Lines: $lines",
                lines.contains(expected),
            )
        }
    }

    @Test
    fun `buildMSearchBytes ends with double CRLF blank-line terminator`() {
        val bytes = client.buildMSearchBytes()
        val text = bytes.toString(Charsets.UTF_8)

        // UPnP §1.3.2: the blank line terminator after headers must also be CRLF.
        // The message must end with \r\n\r\n (last header's CRLF + blank-line CRLF).
        assertTrue(
            "Datagram must end with \\r\\n\\r\\n but ends with: '${text.takeLast(6).escape()}'",
            text.endsWith("\r\n\r\n"),
        )
    }

    @Test
    fun `buildMSearchBytes byte array contains required CRLF sequences`() {
        val bytes = client.buildMSearchBytes()

        // Count CR+LF pairs (0x0D 0x0A) in the raw byte array.
        var crlfCount = 0
        for (i in 0 until bytes.size - 1) {
            if (bytes[i] == 0x0D.toByte() && bytes[i + 1] == 0x0A.toByte()) {
                crlfCount++
            }
        }
        // Minimum: one per header line (6 headers after P2 #1 USER-AGENT addition)
        // + one blank-line terminator = 7 CRLF pairs.
        assertTrue(
            "Expected at least 7 CRLF pairs (6 headers + 1 blank line), got $crlfCount",
            crlfCount >= 7,
        )
    }

    @Test
    fun `buildMSearchBytes does not use platform line separator`() {
        val bytes = client.buildMSearchBytes()
        val text = bytes.toString(Charsets.UTF_8)

        // On Windows, platform line separator is \r\n — already CRLF.
        // On Linux/macOS, it is \n — bare LF is the bug. Either way, verify explicitly
        // that there are NO lone \n (not preceded by \r) regardless of platform.
        var index = 0
        while (index < text.length) {
            if (text[index] == '\n') {
                assertFalse(
                    "Bare LF (not preceded by CR) found at index $index",
                    index == 0 || text[index - 1] != '\r',
                )
            }
            index++
        }
    }

    @Test
    fun `buildMSearchBytes line count matches expected header count plus blank line`() {
        val bytes = client.buildMSearchBytes()
        val text = bytes.toString(Charsets.UTF_8)

        // 6 header lines (M-SEARCH, HOST, MAN, MX, USER-AGENT, ST) + 1 empty terminator
        // line = 7 CRLF-terminated segments.
        // split on \r\n produces 7+1 segments (trailing empty after final \r\n).
        // P2 #1 added USER-AGENT header between MX and ST, increasing line count from 5 to 6.
        val segments = text.split("\r\n")
        assertEquals(
            "Expected 8 segments (6 headers + empty body + trailing empty after final CRLF)",
            8,
            segments.size,
        )
        // Last two segments must both be empty (blank line + trailing).
        assertEquals("Second-to-last segment (blank line) must be empty", "", segments[6])
        assertEquals("Trailing segment after final CRLF must be empty", "", segments[7])
    }

    // ---------------------------------------------------------------------------
    // Helper
    // ---------------------------------------------------------------------------

    private fun String.escape(): String =
        replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t")
}
