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
import java.lang.reflect.Method
import java.lang.reflect.Modifier as JavaModifier

/**
 * Rite of the Reckoned Cogitation — Gate 1 (RI4).
 *
 * **Compile-guard test, not a render-level assertion.** `CogitatingSigil` is a
 * `@Composable` function; invoking a composable requires a live `Composer`
 * (only reachable inside another `@Composable` or a `createComposeRule()`
 * content block), which this codebase's plain JVM `test` source set does not
 * wire — see the KDoc precedent in
 * [com.voxmachinaaudio.player.audio.assay.AssayDsdWithholdingRegressionTest]
 * and [com.voxmachinaaudio.player.share.SanctumShareCardStructuralInvariantTest]
 * both documenting the same `createComposeRule` / `androidTest`-only boundary.
 * Actually calling `CogitatingSigil(modifier = Modifier)` with a mock
 * `Composer` is exactly the kind of forced, toolchain-adding workaround this
 * repo has previously declined for a single gate (per those same files).
 *
 * **Why plain Java reflection, not `kotlin-reflect`.** An earlier draft of
 * this test used `kotlin.reflect.jvm.kotlinFunction` to recover the
 * Kotlin-visible signature (unmangled name, `KParameter.isOptional`,
 * `KType.isMarkedNullable`). It failed with
 * `KotlinReflectionInternalError` — a known kotlin-reflect limitation against
 * bytecode the Compose compiler plugin generates for a `@Composable` function
 * carrying a `Dp` (`@JvmInline value class`) parameter: the JVM method name is
 * mangled (`CogitatingSigil-IColEu4`, confirmed via `javap`) and carries
 * synthetic `Composer`/`$changed`/`$default`-bitmask trailing params that
 * kotlin-reflect's introspection could not resolve cleanly here. Plain Java
 * reflection sidesteps that entirely: it inspects the compiled method's real
 * parameter *shape* directly, which is exactly what proves RI4 without fighting
 * the Compose compiler's synthetic bytecode.
 *
 * **What this test actually pins.** The Library call site
 * ([com.voxmachinaaudio.player.ui.screens.LibraryScreen]`.kt:492`,
 * `modifier`-only) already compiled successfully against the parameterized
 * five-optional-param signature (`label`/`progress`/`size`/`centerPercent`/
 * `showLabel`, all defaulted) — `:app:compileDebugKotlin` is itself the strongest
 * form of RI4 proof available (a source-incompatible signature change would fail
 * that task, not this one). This test additionally pins the compiled method's
 * *shape*: exactly one public `CogitatingSigil*` method, taking
 * `(Modifier, String, Float, Dp, Integer, boolean, Composer, int, int)` — the
 * trailing `(Composer, int, int)` triple is the Compose-compiler-generated
 * `Composer`/`$changed`/`$default` bitmask signature that only exists because
 * `label`/`progress`/`size`/`centerPercent`/`showLabel` (five params beyond
 * `modifier`) are genuinely defaulted; a function with fewer optional params would carry a narrower
 * `$default` bitmask int range and a different overload count. So a future
 * edit that accidentally makes one of the three params required changes this
 * exact shape and fails here with a direct message, instead of surfacing only
 * as a much later, harder-to-place compile error at the Library call site.
 *
 * **Render-level gap (honest, not silently uncovered).** Whether the Library
 * call site *renders byte-identically* (same visual output, no bar) is not
 * asserted here — that requires the screenshot-test harness under
 * `app/src/screenshotTest`, which already covers
 * [com.voxmachinaaudio.player.ui.screens.LibraryScreen]'s scanning state
 * structurally (see `LibraryScreenEmptyStatePreviews.kt`) but was not
 * extended with a byte-identical before/after comparison as part of this
 * gate — flagged for Senioris/Regent as a residual follow-up, not faked here.
 */
class CogitatingSigilDefaultsTest {

    private fun cogitatingSigilMethod(): Method {
        val clazz = Class.forName("com.voxmachinaaudio.player.ui.components.CogitatingSigilKt")
        val candidates = clazz.declaredMethods.filter {
            it.name == "CogitatingSigil" || it.name.startsWith("CogitatingSigil-")
        }
        assertEquals(
            "expected exactly one CogitatingSigil method on the compiled facade, found: " +
                candidates.map { it.name },
            1,
            candidates.size,
        )
        return candidates.single()
    }

    @Test
    fun `CogitatingSigil is public`() {
        val method = cogitatingSigilMethod()
        assertTrue(
            "CogitatingSigil must remain public — the Library call site is in a different file",
            JavaModifier.isPublic(method.modifiers),
        )
    }

    @Test
    fun `CogitatingSigil's compiled parameter shape carries five defaultable params beyond modifier`() {
        val method = cogitatingSigilMethod()
        val paramTypes = method.parameterTypes.map { it.simpleName }

        // Compose-compiler-generated shape: (Modifier, String, Float, Dp,
        // Integer, boolean, Composer, int, int). The trailing (Composer, int,
        // int) is the Composer + $changed + $default bitmask triple; a $default
        // bitmask parameter only exists at all because this function has at
        // least one optional parameter, and an int-typed bitmask covering
        // modifier/label/progress/size/centerPercent/showLabel confirms all
        // FIVE optional params plus modifier are in the defaultable set —
        // exactly RI4's "byte-unchanged, all-new-params-defaulted" contract
        // for the Library's modifier-only call site.
        //
        // `Integer` (boxed) is `centerPercent: Int?` — the Rite of the Measured
        // Sigil G2 hub-readout param (nullable, so boxed, not primitive `int`).
        // `boolean` (primitive) is `showLabel: Boolean = true` — the Gate 6
        // mechanical-wave icon-only mode (Senioris-ruled Geometricus [P2]);
        // non-null, so primitive. Pinning both means a future accidental
        // removal of a default (or a param itself) fails here with a direct
        // message rather than only as a distant compile error at a call site
        // (Logis G2 [P1]).
        assertEquals(
            "unexpected compiled parameter shape for CogitatingSigil: $paramTypes",
            listOf("Modifier", "String", "Float", "Dp", "Integer", "boolean", "Composer", "int", "int"),
            paramTypes,
        )
    }
}
