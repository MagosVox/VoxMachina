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
package com.voxmachinaaudio.player.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Pins `res/raw/keep.xml` against the resource names the app looks up at runtime by string.
 *
 * Resource shrinking removes any resource that no code or XML references directly. A resource fetched with
 * `Resources.getIdentifier(name, ...)` is referenced only by its name, so it survives shrinking only when
 * `keep.xml` lists it, and a lookup that finds nothing degrades silently. This test reads every
 * `getIdentifier(` call under `app/src/main/java` (the name literal may sit on a later line than the call)
 * and requires the set of looked-up names to equal the set of `tools:keep` entries.
 */
class ResourceKeepFilePinTest {

    private val moduleRoot: File by lazy {
        listOf(File("app"), File("."), File(".."))
            .firstOrNull { File(it, "src/main/res").isDirectory }
            ?: error("app module root not found from ${File(".").absolutePath}")
    }

    /** Names listed in `tools:keep`, as `@type/name` entries reduced to `name`. */
    private fun keptNames(): Set<String> {
        val file = File(moduleRoot, "src/main/res/raw/keep.xml")
        assertTrue("keep.xml must exist at ${file.path}", file.exists())
        val root: Element = DocumentBuilderFactory.newInstance().also { it.isNamespaceAware = false }
            .newDocumentBuilder().parse(file).documentElement
        assertEquals("resources", root.tagName)
        val keep = root.getAttribute("tools:keep")
        assertTrue("keep.xml must carry a tools:keep attribute", keep.isNotBlank())
        return keep.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map {
            assertTrue("keep entry '$it' must be a direct @type/name entry, not a wildcard", Regex("@[a-z]+/[A-Za-z0-9_]+").matches(it))
            it.substringAfter('/')
        }.toSet()
    }

    /** First string-literal argument of every `getIdentifier(` call, across line breaks. */
    private fun lookedUpNames(): Set<String> {
        val anyCall = Regex("""getIdentifier\(""")
        val literalCall = Regex("""getIdentifier\(\s*"([^"]+)"""")
        val names = mutableSetOf<String>()
        var calls = 0
        var literalCalls = 0
        File(moduleRoot, "src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
            val text = f.readText()
            calls += anyCall.findAll(text).count()
            literalCall.findAll(text).forEach { names += it.groupValues[1]; literalCalls++ }
        }
        // A computed name would escape this pin, so every call must pass a literal.
        assertEquals("every getIdentifier( call must pass a string literal as its first argument", calls, literalCalls)
        return names
    }

    @Test
    fun `every resource looked up by name has a keep entry`() {
        val missing = lookedUpNames() - keptNames()
        assertTrue("looked up by name but absent from keep.xml: $missing", missing.isEmpty())
    }

    @Test
    fun `every keep entry is still looked up by name`() {
        val stale = keptNames() - lookedUpNames()
        assertTrue("listed in keep.xml but no longer looked up: $stale", stale.isEmpty())
    }
}
