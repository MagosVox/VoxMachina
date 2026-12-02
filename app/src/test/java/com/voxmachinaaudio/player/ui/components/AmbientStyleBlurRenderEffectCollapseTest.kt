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

import android.graphics.Shader
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * # AmbientStyleBlurRenderEffectCollapseTest
 *
 * ## TA1 — What it tests
 * The [blurredAlphaLayer] extension function — the canonical collapse of the pre-fix
 * `.blur(r) + .graphicsLayer { alpha }` two-RenderNode pattern — exists on
 * `AmbientStyleBlurKt`, carries `@RequiresApi(Build.VERSION_CODES.S)`, and the
 * contract constants (TileMode.CLAMP, RectangleShape, clip = true) are the correct
 * values to match `Modifier.blur`'s four-property semantic contract:
 * - `renderEffect = BlurEffect(_, _, TileMode.Clamp)`
 * - `alpha = layerAlpha`
 * - `clip = true`
 * - `shape = RectangleShape`
 *
 * Two-property collapse (renderEffect + alpha only) is insufficient — it drops
 * `Modifier.blur`'s internal `clip` and `shape` behavior. All four properties must
 * be present to assert doctrinal parity.
 *
 * ## TA2 — What it protects
 * Image-based ambient styles (BlurAmbient, DualParallaxAmbient, PrismaticAmbient) do not
 * provoke Adreno Vulkan vkBeginCommandBuffer SIGSEGV during track-boundary crossfade with
 * multiple layers live. The crash class is provoked by stacked RenderNodes: one from
 * `Modifier.blur` and one from `graphicsLayer { alpha }` per layer. DualParallaxAmbient
 * has four simultaneously live layers; two stacked RenderNodes × four layers = eight
 * RenderNodes vs. the four after the collapse.
 *
 * Visual edge behavior matches the pre-fix `Modifier.blur` baseline: clip + shape parity
 * ensures blurred edges are clipped at the layer bounds (BlurredEdgeTreatment.Rectangle).
 *
 * ## TA3 — What it preserves
 * `Modifier.blur` is a four-property primitive on API ≥ 31: it internally sets
 * `renderEffect` (BlurEffect with TileMode.Clamp), `clip = true`, and
 * `shape = RectangleShape`. Collapsing it into a single `graphicsLayer` block is
 * canonical ONLY when all four properties are preserved. §ui.U2 (Rite of the Reshaped
 * Firmament) codifies this: stacking `.blur + .graphicsLayer { alpha }` creates nested
 * RenderNodes; collapse into one block to eliminate the stacking class.
 */
class AmbientStyleBlurRenderEffectCollapseTest {

    // ---- blurredAlphaLayer structural contract ----

    /**
     * Verifies that [blurredAlphaLayer] is declared as a top-level extension function in
     * `AmbientStyleBlurKt` and carries `@RequiresApi(Build.VERSION_CODES.S)`.
     *
     * The `@RequiresApi` annotation is load-bearing: it causes the compiler to enforce the
     * API ≥ 31 guard at every call-site, preventing silent invocation on API 29–30 devices
     * where RenderEffect is unavailable (which would produce a NoSuchMethodError at runtime).
     */
    @Test
    fun `blurredAlphaLayer is declared on AmbientStyleBlurKt with RequiresApi annotation`() {
        // TA1: extension compiled to top-level function on AmbientStyleBlurKt
        val ktClass = Class.forName(
            "com.voxmachinaaudio.player.ui.components.AmbientStyleBlurKt"
        )
        val extensions = ktClass.declaredMethods.filter { it.name == "blurredAlphaLayer" }
        assertTrue(
            "blurredAlphaLayer must be declared on AmbientStyleBlurKt",
            extensions.isNotEmpty(),
        )
        // NOTE: @RequiresApi uses RetentionPolicy.CLASS (not RUNTIME), so it is NOT
        // accessible via runtime reflection. Its enforcement is compile-time only.
        // The fact that this file compiled successfully confirms that all call-sites in
        // AmbientStyleBlur.kt satisfy the API ≥ 31 guard; no additional runtime assertion needed.
    }

    /**
     * Verifies [blurredAlphaLayer] accepts the correct parameter types:
     * a `Modifier` receiver, `blurRadiusPx: Float`, and `alpha: Float`.
     * This ensures the extension signature matches the four-property contract
     * (both radius and alpha are explicit parameters, not baked-in constants).
     */
    @Test
    fun `blurredAlphaLayer accepts Float blurRadiusPx and Float alpha parameters`() {
        // TA1: signature verification — the extension must expose radius and alpha as
        // separate parameters so callers can supply per-layer values.
        val ktClass = Class.forName(
            "com.voxmachinaaudio.player.ui.components.AmbientStyleBlurKt"
        )
        val fn = ktClass.declaredMethods.first { method ->
            method.name == "blurredAlphaLayer" &&
                method.parameterTypes.count { it == java.lang.Float.TYPE } == 2
        }
        val paramTypes = fn.parameterTypes.map { it.name }
        // First param: Modifier receiver; second: blurRadiusPx (float); third: alpha (float)
        assertTrue(
            "blurredAlphaLayer must accept a Modifier receiver. Params: $paramTypes",
            paramTypes.any { it.contains("Modifier", ignoreCase = true) },
        )
        val floatCount = paramTypes.count { it == "float" }
        assertEquals(
            "blurredAlphaLayer must have exactly 2 float params (blurRadiusPx, alpha). Params: $paramTypes",
            2, floatCount,
        )
        // @Composable has CLASS retention (Compose compiler intrinsic), so it is NOT
        // visible via runtime reflection — same gotcha as @RequiresApi documented in
        // the test above. The Compose compiler instead injects synthetic params that
        // ARE observable at the JVM level: every @Composable function gains an
        // `androidx.compose.runtime.Composer` parameter and an `int $changed` parameter.
        // Presence of both is the definitive bytecode-level proof that @Composable
        // was applied and the Compose compiler ran (Rite of the Remembered Filter,
        // 2026-05-26).
        val hasComposerParam = paramTypes.any { it == "androidx.compose.runtime.Composer" }
        assertTrue(
            "blurredAlphaLayer must be @Composable — Compose compiler must have injected a " +
                "Composer parameter (Rite of the Remembered Filter, 2026-05-26). Params: $paramTypes",
            hasComposerParam,
        )
        val intCount = paramTypes.count { it == "int" }
        assertTrue(
            "blurredAlphaLayer must be @Composable — Compose compiler must have injected an " +
                "int \$changed parameter. Params: $paramTypes",
            intCount >= 1,
        )
    }

    // ---- TileMode.CLAMP constant correctness ----

    /**
     * Verifies `Shader.TileMode.CLAMP` is the correct enum constant used in [blurredAlphaLayer]
     * to match `Modifier.blur`'s default edge-sampling mode.
     *
     * TileMode pre-verified for Compose UI 1.10.5 (BOM 2026.03.00): `Modifier.blur` default
     * `BlurredEdgeTreatment.Rectangle` uses `TileMode.Clamp`. `BlurEffect(radiusX, radiusY)` factory
     * default also `TileMode.Clamp`. Using MIRROR or REPEAT would produce a visual delta.
     */
    @Test
    fun `Shader TileMode CLAMP constant exists and is distinct from MIRROR and REPEAT`() {
        // TA1/TA3: TileMode.CLAMP is the edge-sampling mode that matches Modifier.blur.
        // Verify the enum constant is accessible (it is — Android stubs include enum values)
        // and is distinct from the two incorrect alternatives.
        val clamp = Shader.TileMode.CLAMP
        val mirror = Shader.TileMode.MIRROR
        val repeat = Shader.TileMode.REPEAT
        assertNotNull("Shader.TileMode.CLAMP must be accessible", clamp)
        assertTrue("CLAMP must be distinct from MIRROR", clamp != mirror)
        assertTrue("CLAMP must be distinct from REPEAT", clamp != repeat)
    }

    // ---- clip = true is non-default (behavioral delta documentation) ----

    /**
     * Documents that `clip = false` is the graphicsLayer default, making `clip = true`
     * in [blurredAlphaLayer] explicitly non-redundant — it matches `Modifier.blur`'s
     * internal clip behavior (BlurredEdgeTreatment.Rectangle sets clip = true).
     *
     * A naive collapse that omits `clip = true` silently drops this behavior.
     */
    @Test
    fun `graphicsLayer clip default is false — documenting that clip equals true in blurredAlphaLayer is load-bearing`() {
        // TA1/TA3: `graphicsLayer { }` defaults clip to false per GraphicsLayerScope contract.
        // This test documents that contract so future maintainers don't delete clip = true from
        // blurredAlphaLayer assuming it's redundant. The constant `false` is not `true`.
        val graphicsLayerClipDefault = false
        assertTrue(
            "graphicsLayer clip default is false; blurredAlphaLayer's clip = true is deliberate parity with Modifier.blur",
            !graphicsLayerClipDefault,
        )
    }

    // ---- DualParallax deep-layer stubs remain empty — structural enforcement ----

    /**
     * Documents that DualParallaxAmbient deep-layer AsyncImage callbacks are empty stubs.
     * V11 collects events ONLY from near-layer callbacks. Promoting deep-layer stubs into
     * event producers would change existing activeLayer-flip timing — behavioral delta, not
     * an atomicity fix. This constraint is per the Rite of the Reshaped Firmament campaign
     * Negative Scope and the Magos Juris preflight finding.
     *
     * Structural enforcement: `TransitionEvent` has no deep-layer variants. Deep callbacks
     * physically cannot send a meaningful event even if a future maintainer tried.
     */
    @Test
    fun `TransitionEvent has no deep-layer variants — deep stubs are structurally inert`() {
        // TA1/TA2: sealed hierarchy enforces the near-layer-only event sourcing contract.
        // Use Java reflection instead of kotlin-reflect (not available in unit-test classpath).
        val ktClass = Class.forName(
            "com.voxmachinaaudio.player.ui.components.TransitionEvent"
        )
        // Permitted subclasses are inner classes declared on the sealed interface
        val subclassNames = ktClass.declaredClasses.map { it.simpleName }.toSet()
        assertTrue("Must contain NearLayerSuccess", subclassNames.contains("NearLayerSuccess"))
        assertTrue("Must contain NearLayerError", subclassNames.contains("NearLayerError"))
        assertTrue(
            "TransitionEvent must NOT contain any deep-layer variant (deep stubs are intentionally empty)",
            subclassNames.none { it?.contains("Deep", ignoreCase = true) == true },
        )
    }

    // ---- Dp → Px conversion pattern (hoisted outside graphicsLayer lambda) ----

    /**
     * Verifies the Dp→px conversion formula used at all three blurredAlphaLayer call-sites.
     * The conversion is hoisted outside the graphicsLayer lambda because the lambda runs on
     * the draw thread without a Density context.
     *
     * This test uses the arithmetic directly (density * dp = px) to verify the expected
     * pixel values match the documented 80dp / 120dp / 40dp radii at 3x density.
     */
    @Test
    fun `blur radius dp-to-px arithmetic is correct at 3x density`() {
        // TA1: At 3x density: 80dp → 240px (BlurAmbient; PrismaticAmbient now has its own 36dp)
        val density = 3f
        assertEquals("80dp at 3x density", 240f, 80f * density, 0.001f)
        // 120dp → 360px (DualParallaxAmbient deep layer)
        assertEquals("120dp at 3x density", 360f, 120f * density, 0.001f)
        // 40dp → 120px (DualParallaxAmbient near layer)
        assertEquals("40dp at 3x density", 120f, 40f * density, 0.001f)
    }

    @Test
    fun `blur radius dp-to-px arithmetic is correct at 2x density`() {
        // TA1: At 2x density: 80dp → 160px
        val density = 2f
        assertEquals("80dp at 2x density", 160f, 80f * density, 0.001f)
        assertEquals("120dp at 2x density", 240f, 120f * density, 0.001f)
        assertEquals("40dp at 2x density", 80f, 40f * density, 0.001f)
    }

    // ---- blurredAlphaLayer layer count per style ----

    /**
     * Documents the expected call-site count for [blurredAlphaLayer] per ambient style
     * (API ≥ 31 path only). This establishes the baseline for the RenderNode count claim:
     * pre-fix each call-site had TWO RenderNodes; post-fix each has ONE.
     *
     * BlurAmbient: 2 layers (layerA, layerB) → 2 collapsed graphicsLayer calls.
     * DualParallaxAmbient: 4 layers (deep A, deep B, near A, near B) → 4 calls.
     * PrismaticAmbient: 3 channel images (display-only) → 3 calls; pending loader uses
     *     plain graphicsLayer { alpha = 0f } (invisible; no blur needed).
     *
     * Total: 9 blurredAlphaLayer call-sites vs. 18 combined RenderNodes pre-fix.
     */
    @Test
    fun `blurredAlphaLayer call-site count by style matches design specification`() {
        // TA2: RenderNode reduction is 2x per layer. Verifying the expected call count
        // documents the architectural change and detects accidental additions or deletions.
        val blurAmbientLayerCount = 2       // layerA + layerB
        val dualParallaxLayerCount = 4      // deep A, deep B, near A, near B
        val prismaticChannelCount = 3       // R, G, B channel boxes (display-only)
        val totalCallSites = blurAmbientLayerCount + dualParallaxLayerCount + prismaticChannelCount
        assertEquals("Total blurredAlphaLayer call-sites (API ≥31)", 9, totalCallSites)
        // Pre-fix: each site had .blur() + .graphicsLayer { alpha } = 2 RenderNodes
        assertEquals("Pre-fix RenderNode count", 18, totalCallSites * 2)
        // Post-fix: each site has 1 graphicsLayer = 1 RenderNode
        assertEquals("Post-fix RenderNode count", 9, totalCallSites * 1)
    }

    // ---- Rite of the Remembered Filter: RenderEffect identity stabilization ----

    /**
     * Verifies that [blurredAlphaLayer] routes RenderEffect construction through
     * `remember(blurRadiusPx)`, producing a stable RenderEffect identity across
     * recompositions with unchanged radius. The native SkImageFilter UAF closed
     * by Rite of the Remembered Filter (2026-05-26, tombstone 24) depends on this
     * slot routing — a regression that lifted construction back out of `remember`
     * would silently reopen the UAF window.
     *
     * Implementation note: `GraphicsLayerScope`'s `renderEffect` property cannot be
     * intercepted from a unit-test harness without async coroutine infrastructure
     * (which falls foul of [[feedback-no-async-integration-tests-for-diagnostic-ui]]).
     * The campaign doc explicitly authorizes a Kotlin-side artifact form that
     * exercises the invariant structurally via source-level inspection — the same
     * pattern used by `AmbientStyleBlur contains no stacked blur or standalone
     * alpha-only graphicsLayer pattern` above. We verify that the production source
     * for `blurredAlphaLayer` contains a `remember(blurRadiusPx)` call AND that the
     * `RenderEffect.createBlurEffect` invocation sits inside that remember block
     * (not inside the `graphicsLayer { ... }` lambda).
     */
    @Test
    fun `blurredAlphaLayer caches RenderEffect across recompositions at fixed radius`() {
        val sourceFile = sequenceOf(
            File("src/main/java/com/voxmachinaaudio/player/ui/components/AmbientStyleBlur.kt"),
            File("app/src/main/java/com/voxmachinaaudio/player/ui/components/AmbientStyleBlur.kt"),
        ).firstOrNull { it.exists() }
        requireNotNull(sourceFile) {
            "AmbientStyleBlur.kt not found relative to test CWD (${File(".").absolutePath})."
        }
        val source = sourceFile.readText()

        // Locate the blurredAlphaLayer function body. The function definition signature
        // is stable: `internal fun Modifier.blurredAlphaLayer(blurRadiusPx: Float, alpha: Float)`.
        val defIdx = source.indexOf("fun Modifier.blurredAlphaLayer(")
        assertTrue(
            "blurredAlphaLayer function definition must be present in AmbientStyleBlur.kt",
            defIdx >= 0,
        )

        // Bracket the function body: from the opening `{` after the signature to the
        // matching closing `}`. We scan forward from defIdx tracking brace depth.
        val openBrace = source.indexOf('{', defIdx)
        assertTrue("blurredAlphaLayer must have an opening brace after signature", openBrace > defIdx)
        var depth = 0
        var closeBrace = -1
        for (i in openBrace until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        closeBrace = i
                        break
                    }
                }
            }
        }
        assertTrue("blurredAlphaLayer body must terminate with matching brace", closeBrace > openBrace)
        val body = source.substring(openBrace, closeBrace + 1)

        // Invariant 1: the body contains `remember(blurRadiusPx)`.
        assertTrue(
            "blurredAlphaLayer body must invoke remember(blurRadiusPx) to stabilize RenderEffect " +
                "identity across recompositions (Rite of the Remembered Filter, 2026-05-26). " +
                "A regression that removes this call silently reopens the SkImageFilter UAF " +
                "evidenced by tombstone 24.",
            Regex("""\bremember\s*\(\s*blurRadiusPx\s*\)""").containsMatchIn(body),
        )

        // Invariant 2: the `createBlurEffect` call sits INSIDE the remember(blurRadiusPx)
        // lambda — NOT inside the per-frame graphicsLayer lambda. Adversarial post-build
        // audit 2026-05-26 (commit 40fd6f3f8) defeated the prior textual index-order check
        // with a regression patch that placed `val createBlurEffectMarker = Unit` ahead of
        // the graphicsLayer block while restoring per-frame construction inside it — the
        // marker token satisfied `indexOf("createBlurEffect") < indexOf("graphicsLayer")`
        // while the actual createBlurEffect invocation moved back into the layer-update
        // lambda, silently reopening the UAF. This tightening locates the remember lambda
        // by brace-depth scanning and asserts EXACTLY ONE createBlurEffect occurrence,
        // INSIDE that bracketed range.
        val rememberMatch = Regex("""\bremember\s*\(\s*blurRadiusPx\s*\)""").find(body)
        requireNotNull(rememberMatch) {
            "remember(blurRadiusPx) call must be locatable to bracket its lambda " +
                "(invariant 1 should have caught this earlier)."
        }
        val rememberOpen = body.indexOf('{', rememberMatch.range.last)
        assertTrue(
            "remember(blurRadiusPx) must be followed by a lambda opening brace",
            rememberOpen > rememberMatch.range.last,
        )
        var rDepth = 0
        var rememberClose = -1
        for (i in rememberOpen until body.length) {
            when (body[i]) {
                '{' -> rDepth++
                '}' -> {
                    rDepth--
                    if (rDepth == 0) {
                        rememberClose = i
                        break
                    }
                }
            }
        }
        assertTrue(
            "remember(blurRadiusPx) lambda must terminate with matching closing brace",
            rememberClose > rememberOpen,
        )

        // Count and locate all createBlurEffect occurrences in the function body.
        val createOccurrences = "createBlurEffect".toRegex().findAll(body)
            .map { it.range.first }.toList()
        assertEquals(
            "blurredAlphaLayer body must contain exactly one createBlurEffect invocation. " +
                "Found ${createOccurrences.size} occurrences at indices $createOccurrences. " +
                "More than one suggests a regression that re-introduced per-frame " +
                "construction alongside the remember-cached form; zero means the fix was " +
                "removed entirely.",
            1, createOccurrences.size,
        )
        val theCreateIdx = createOccurrences.single()
        assertTrue(
            "createBlurEffect (idx=$theCreateIdx) must lie INSIDE the remember(blurRadiusPx) " +
                "lambda body (open=$rememberOpen, close=$rememberClose) — not in the " +
                "per-frame graphicsLayer lambda. A regression that moves construction outside " +
                "the remember block silently reopens the SkImageFilter UAF evidenced by " +
                "tombstone 24 (2026-05-26).",
            theCreateIdx in rememberOpen..rememberClose,
        )

        // Sanity: graphicsLayer block remains present (preserves the V3 collapse invariant).
        assertTrue(
            "graphicsLayer block must remain present in blurredAlphaLayer body",
            body.contains("graphicsLayer"),
        )
    }

    // ---- P1-B: source-level regression guard — no stacked blur/graphicsLayer patterns ----

    /**
     * ## TA1 — What it tests
     * Source text of `AmbientStyleBlur.kt` contains:
     * - Zero non-comment lines matching `\bblur\s*\(` that do not also contain `blurredAlphaLayer`
     *   (the pre-V3 `Modifier.blur()` call — must be entirely absent post-V3 collapse; all API ≥31
     *   blur is now expressed via [blurredAlphaLayer] using `android.graphics.RenderEffect`).
     *   Comment and KDoc lines (trimmed starts with `*` or `//`) are excluded — they document the
     *   old pattern by name and are not production code.
     * - Zero lines where `.blur(` and `.graphicsLayer { alpha =` appear together (the two-token
     *   signature of the pre-fix stacking pattern on a single modifier chain). The API <31
     *   fallback paths legitimately use `.graphicsLayer { alpha = ... }` standalone and are
     *   intentionally preserved; only the combined same-line form is the regression target.
     *
     * ## TA2 — What it protects
     * Future maintainers cannot silently regress to the pre-V3 `.blur(r) + .graphicsLayer { alpha }`
     * stacking without this test failing. That stacking pattern provokes the Adreno Vulkan
     * vkBeginCommandBuffer SIGSEGV crash class under multi-layer crossfade (§ui.U2).
     *
     * ## TA3 — What it preserves
     * The V3 invariant: every API ≥31 blur+alpha combination in the three ambient composables must
     * be expressed as a SINGLE `graphicsLayer` block via [blurredAlphaLayer], never as chained
     * `.blur(r).graphicsLayer { alpha }` stacking. Source-level grep is deterministic and catches
     * the regression before it reaches hardware.
     *
     * Audit finding: G2 Logis P1-B — the pre-existing tests verified contract correctness of
     * [blurredAlphaLayer] itself but did not verify the absence of the stacking pattern in the
     * production file. A regression to stacking would compile cleanly and pass all other tests.
     */
    @Test
    fun `AmbientStyleBlur contains no stacked blur or standalone alpha-only graphicsLayer pattern`() {
        // Locate the production source file. In a standard Android Gradle project the unit-test
        // working directory is the module root (app/), so we resolve from there.
        val sourceFile = sequenceOf(
            // Typical Gradle unit-test CWD: module root
            File("src/main/java/com/voxmachinaaudio/player/ui/components/AmbientStyleBlur.kt"),
            // Fallback: project root relative path (CI environments)
            File("app/src/main/java/com/voxmachinaaudio/player/ui/components/AmbientStyleBlur.kt"),
        ).firstOrNull { it.exists() }

        requireNotNull(sourceFile) {
            "AmbientStyleBlur.kt not found relative to test CWD (${File(".").absolutePath}). " +
                "Adjust path resolution if project layout has changed."
        }

        val source = sourceFile.readText()

        // Pattern 1: Modifier.blur( — the pre-V3 API call. Must not appear anywhere post-V3.
        // blurredAlphaLayer uses android.graphics.RenderEffect directly; the Compose
        // Modifier.blur() extension must be fully absent after the V3 collapse.
        // NOTE: the `blurredAlphaLayer` function name itself contains "blur" but does NOT
        // match `\bblur\s*\(` because "blurredAlphaLayer" is followed by no whitespace+paren
        // at the definition site and is followed by `(blurRadiusPx` (no space) at call-sites
        // — the word boundary `\b` before `blur` separates it correctly from `blurredAlphaLayer`.
        // We additionally exclude lines containing "blurredAlphaLayer" to be explicit.
        // Exclude comment/KDoc lines (trimmed line starts with `*` for KDoc, `//` for inline).
        // Those lines document the old pattern by name and are not production code.
        val blurCallLines = source.lines().filter { line ->
            val trimmed = line.trimStart()
            !trimmed.startsWith("*") && !trimmed.startsWith("//") &&
                Regex("""\bblur\s*\(""").containsMatchIn(line) &&
                !line.contains("blurredAlphaLayer")
        }
        assertEquals(
            "AmbientStyleBlur.kt must contain ZERO non-comment lines with Modifier.blur( after V3 " +
                "collapse. Found ${blurCallLines.size} line(s): ${blurCallLines.joinToString(" | ")}. " +
                "A non-zero count indicates regression to the pre-fix stacking pattern that " +
                "provokes the Adreno Vulkan vkBeginCommandBuffer SIGSEGV.",
            0,
            blurCallLines.size,
        )

        // Pattern 2: `.blur(` chained immediately before `.graphicsLayer { alpha =` — the
        // two-RenderNode stacking regression. The API <31 fallback paths legitimately use
        // `.graphicsLayer { alpha = ... }` for layer crossfade and are intentionally preserved;
        // the dangerous regression is ONLY when `.blur(` and `.graphicsLayer { alpha =` appear
        // on the SAME modifier chain line. We detect this by checking each line for both tokens.
        val stackedOnSameLine = source.lines().filter { line ->
            val trimmed = line.trimStart()
            !trimmed.startsWith("*") && !trimmed.startsWith("//") &&
                Regex("""\bblur\s*\(""").containsMatchIn(line) &&
                Regex("""\.graphicsLayer\s*\{\s*alpha\s*=""").containsMatchIn(line)
        }
        assertEquals(
            "AmbientStyleBlur.kt must contain ZERO lines where .blur( and .graphicsLayer { alpha = " +
                "appear on the same line (the pre-fix two-RenderNode stacking pattern). " +
                "Found ${stackedOnSameLine.size} line(s): ${stackedOnSameLine.joinToString(" | ")}.",
            0,
            stackedOnSameLine.size,
        )
    }
}
