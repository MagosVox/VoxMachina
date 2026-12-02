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

package com.voxmachinaaudio.player.network.xml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Unit tests for [app/src/main/res/xml/network_security_config.xml] — Gate 4 deliverable 36.
 *
 * Invariant I39 (double-gate design):
 * - The OS-level gate: [network_security_config.xml] must set `cleartextTrafficPermitted="true"`
 *   under `<base-config>` so OkHttp 5.x can reach plaintext UPnP device description URLs.
 * - Trust anchors: system certs only — no user-installed CAs (API 24+ hardening).
 *
 * These tests parse the raw XML file and assert the structural invariants without
 * requiring an Android device or emulator.
 *
 * SNC Campaign II Gate 4 — I39.
 */
class NetworkSecurityConfigTest {

    private val configFile: File by lazy {
        // Resolve from the module root — works in both local and CI builds.
        val candidates = listOf(
            File("app/src/main/res/xml/network_security_config.xml"),
            File("../app/src/main/res/xml/network_security_config.xml"),
            File("src/main/res/xml/network_security_config.xml"),
        )
        candidates.firstOrNull { it.exists() }
            ?: error("network_security_config.xml not found. Checked: ${candidates.map { it.absolutePath }}")
    }

    private fun parseConfig(): Element {
        val factory = DocumentBuilderFactory.newInstance().also {
            it.isNamespaceAware = false
        }
        val doc = factory.newDocumentBuilder().parse(configFile)
        doc.documentElement.normalize()
        return doc.documentElement
    }

    @Test
    fun `config file exists at expected resource path`() {
        assertTrue(
            "network_security_config.xml must exist at app/src/main/res/xml/",
            configFile.exists(),
        )
    }

    @Test
    fun `root element is network-security-config`() {
        val root = parseConfig()
        assertEquals("network-security-config", root.tagName)
    }

    @Test
    fun `base-config element is present`() {
        val root = parseConfig()
        val baseConfig = root.getElementsByTagName("base-config")
        assertTrue(
            "network-security-config must contain a <base-config> element",
            baseConfig.length > 0,
        )
    }

    @Test
    fun `cleartextTrafficPermitted is true on base-config — I39 OS gate`() {
        val root = parseConfig()
        val baseConfig = root.getElementsByTagName("base-config").item(0) as Element
        val attrValue = baseConfig.getAttribute("cleartextTrafficPermitted")
        assertEquals(
            "cleartextTrafficPermitted must be 'true' to allow UPnP HTTP on API 28+",
            "true",
            attrValue,
        )
    }

    @Test
    fun `trust-anchors element is present under base-config`() {
        val root = parseConfig()
        val trustAnchors = root.getElementsByTagName("trust-anchors")
        assertTrue(
            "A <trust-anchors> element must be present under <base-config>",
            trustAnchors.length > 0,
        )
    }

    @Test
    fun `certificates source is system only — no user trust anchors`() {
        val root = parseConfig()
        val certs = root.getElementsByTagName("certificates")

        assertTrue("At least one <certificates> element must be present", certs.length > 0)

        // Assert: no <certificates src="user"> present — user CAs are excluded.
        val srcs = (0 until certs.length).map { i ->
            (certs.item(i) as Element).getAttribute("src")
        }
        assertTrue(
            "At least one 'system' trust anchor must be declared",
            srcs.contains("system"),
        )
        assertTrue(
            "User trust anchors must NOT be declared (API 24+ hardening)",
            srcs.none { it == "user" },
        )
    }
}
