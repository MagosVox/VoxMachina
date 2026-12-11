# Now Playing AGSL Conventions

**Law tier:** Open to amendment

> Living catalogue of conventions binding ambient render code in `ui/components/AmbientStyle*.kt`
> and `app/src/main/assets/shaders/*.agsl`. Conventions are numbered non-consecutively;
> gaps (#5, #6, #10) are intentional reservations, not omissions.
>
> Per-site `// Convention #N` comments remain as canonical
> pointers; the catalogue lives here.

## Scope

These conventions bind every ambient that renders via AGSL `RuntimeShader` — at present the
five `AmbientCategory.MATERIAL` AGSL entries: `AURAMITE_SHIMMER`, `LANTERN_OBSIDIAN`,
`ETCHED_COGITATOR`, `STAINED_GLASS`, and `TARNISHED_BRONZE`. Non-AGSL ambients (Blur,
Procedural, Singularity video-bake) are exempt from #1–#11 by construction; Convention #12
binds every AGSL-rendered `AmbientCategory.MATERIAL` entry (each is API-gated, none has a legacy
fallback); the CINEMATIC entries are outside it.

---

## Convention #1 — Single-pass fragment shader

Every AGSL ambient renders through one fragment shader invoked once per frame; no
multi-pass offscreen ping-pong, no compute prelude, no intermediate render targets owned
by the ambient code. Multi-shader entries (Stained Glass: `stained_glass_cell.agsl` +
`stained_glass_lead.agsl`) are exempt from the *count* but each shader remains single-pass
in isolation.

*Rationale:* RenderEffect-style offscreen passes are the precise pattern Convention #11
forbids — Adreno drivers race on the offscreen target lifecycle. Holding the work to a
single Paint-bound `drawRect`/`drawPath` keeps every frame on the foreground render queue
where lifecycle is deterministic.

*Reference:* `AmbientStyleAuramiteShimmer.kt:403`.

---

## Convention #2 — Shader source as an asset, one file per shader

AGSL/SKSL source lives in `app/src/main/assets/shaders/<shader>.agsl` (or
`<shader>_<role>.agsl` for multi-shader entries). It is loaded as plain text and compiled
once via `android.graphics.RuntimeShader(source)` inside a `remember { ... }` block at
composable entry. Source is **not** embedded as a Kotlin string literal.

*Rationale:* Keeps shaders diffable, syntax-highlightable in IDE shader plugins, and
inspectable by Skia tooling. Compile-cost is paid once per composable lifecycle, not per
recomposition.

*Reference:* `app/src/main/assets/shaders/auramite_shimmer.agsl` (the originating asset);
`AmbientStyleAuramiteShimmer.kt` shader-load `remember` block.

---

## Convention #3 — `float4` array uniforms, never flat `float[]`

Per-light (and analogous per-instance) data is packed into `uniform float4 name[N];` —
each entry carrying four meaningful channels (e.g. for lights: `xPx, yPx, intensity,
radiusPx`). A flat `float[4*N]` declaration is forbidden even when the channel count
happens to fit, because it silently masks under-init bugs (see Convention #9) and breaks
the per-vector alignment that `setFloatUniform("name", floatArray)` upload assumes.

*Rationale:* AGSL's `setFloatUniform` for array uniforms uploads contiguously assuming the
declared per-element stride. Mismatch between the shader-side `float4` count and the
Kotlin-side `FloatArray` length is the canonical SG-5 crash class.

*Reference:* `etched_cogitator.agsl` `uniform float4 lights[4];` paired with
`AmbientStyleEtchedCogitator.kt:242` `FloatArray(16)`. Established in Beheld Auramite;
reaffirmed in every downstream entry.

---

## Convention #4 — No const array literal initializers; unroll taps manually

AGSL does not reliably accept const array literal initializers across all driver vintages
in scope (API 33+). Where a fixed sample-tap pattern is needed (e.g. Poisson-disk offsets
for a blur), unroll the taps manually as named locals or repeated expressions; do not
declare `const float2 taps[K] = float2[](...)`.

*Rationale:* Driver compile failures with const array literals are silent in some Adreno
revisions (fall back to zero-fill) and hard-fail in others. Manual unrolling is
deterministic across the vendor matrix.

---

## Convention #5 — *Reserved — no assignment*

The catalogue intentionally skips #5. Future authors must not back-fill this slot with an
unrelated rule. If a new convention is established, advance to the next unused slot
(currently #13).

---

## Convention #6 — *Reserved — no assignment*

The catalogue intentionally skips #6. See #5.

---

## Convention #7 — `@VisibleForTesting forceAgsl: Boolean? = null` dispatch seam

Every AGSL ambient's top-level composable exposes a `@VisibleForTesting` `forceAgsl:
Boolean? = null` parameter. Default null delegates to the live SDK check
(`Build.VERSION.SDK_INT >= TIRAMISU`). Tests override with `true` or `false` to exercise
both branches on a single emulator.

Semantics adapt to the entry shape:
- **Dual-path entries** (e.g. legacy Canvas-5 fallback alongside AGSL): the alternative
  branch is the legacy renderer.
- **Single-path entries** (all current MATERIAL AGSL entries, gated-visual): the
  alternative branch is the entry's `*StaticSubstrate` composable — a BitmapShader-only
  draw of the substrate with no `RuntimeShader`. If even the substrate bitmap is null,
  falls through to a solid dim-color fill. **No animated Canvas fallback may live in any
  AGSL MATERIAL entry** (gated-visual doctrine, 2026-05-19).

*Rationale:* Sub-Tiramisu emulators are common in CI; without the seam the AGSL path is
untestable from JVM/instrumented harnesses. Single-path semantics formalised with the
gated-visual doctrine to discharge Canvas-5 fallback deprecation.

*Reference:* `AmbientStyleEtchedCogitator.kt` (`EtchedCogitatorStaticSubstrate`
composable as the `forceAgsl=false` landing).

---

## Convention #8 — `TileMode.CLAMP` explicit on every `BitmapShader`

Both axes of every `BitmapShader` constructed by an AGSL ambient must declare
`TileMode.CLAMP` explicitly. Reliance on Kotlin parameter defaults is forbidden because
the default has shifted across `androidx.compose` / `android.graphics` minor versions and
out-of-bounds Poisson-disk taps at substrate edges produce wrap artifacts if a non-CLAMP
mode is silently inherited.

*Rationale:* Defensive against future default-value drift; also documents reader-intent
at the call site.

*Reference:* SG-4 safety gate uniform across all entries.

---

## Convention #9 — Pad uniform arrays; never shrink below the declared length

`uniform float4 name[N]` on the shader side requires the Kotlin-side `FloatArray` to be
exactly `4 * N` floats — no shorter. If the runtime only populates `K < N` slots, the
remaining `N - K` slots are zero-filled (`float4(0,0,0,0)`); for lights this gives
zero-intensity = zero-contribution by construction. The shader iterates the full `N`
unconditionally.

*Rationale:* Per-frame uniform upload is a single `setFloatUniform("name", floatArray)`
JNI call — under-sized arrays trigger SG-5 (undefined behaviour reads beyond the upload
buffer). Zero-padding is cheap (one `setFloatUniform`, no per-light loop) and removes
the entire class of "I added a fourth light and forgot to grow the array" regression.

*Reference:* Etched Cogitator declares `uniform float4 lights[4]` with three orbits used
+ one pad slot, paired with `FloatArray(16)`
(`AmbientStyleEtchedCogitator.kt:153, :240, :269`). Established in Beheld Auramite
(five-light pad pattern).

---

## Convention #10 — *Reserved — no assignment*

The catalogue intentionally skips #10. See #5.

---

## Convention #11 — `Paint.shader` + `nativeCanvas.drawRect`, no `graphicsLayer { renderEffect = ... }`

The `RuntimeShader` is bound via `android.graphics.Paint.shader = runtimeShader` and
drawn via `drawContext.canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height,
paint)` inside a Compose `Canvas { ... }` scope. The drawing primitive may be `drawRect`,
`drawPath`, or `drawOval` per the entry's geometry (Stained Glass uses
`drawPath(cellPath, cellPaint)` with `Paint.isAntiAlias = true` for polygon-edge AA;
`drawRect` remains the default for full-viewport ambients) — but the binding mechanism
is always `Paint.shader`.

**Absolutely forbidden:** `Modifier.graphicsLayer { renderEffect =
RenderEffect.createRuntimeShaderEffect(...).asComposeRenderEffect() }`. Any outer
`graphicsLayer` invoked on an AGSL ambient must carry `renderEffect = null` (plain
transforms — `scaleX/Y`, `translationY`, `transformOrigin` — are doctrinally fine; the
prohibition is specifically against attaching a `renderEffect`).

*Rationale:* `RenderEffect`-style binding routes the shader through an offscreen render
target whose lifecycle the Adreno driver races on. Field-witnessed hard crashes
(`vulkan.adreno.so` SIGSEGV;
a residual one-off remains that the Convention does *not* protect against). `Paint.shader`
binding keeps work on the foreground render queue. The Auramite Shimmer outer
`graphicsLayer` at scale 1.10× / 1.1× (`renderEffect = null`) is the canonical exemplar
for the permitted transform-only case.

**Comment-site discipline:** every site that takes the permitted pattern carries a
`// Convention #11: Paint.shader + nativeCanvas.drawRect. NO graphicsLayer{renderEffect}.`
inline comment. Multi-shader entries enumerate all sites in their composable KDoc
(Stained Glass: 5 sites — 2 AGSL header blocks + composable KDoc + 2 inline draw site
comments).

*Enforcing guard:* `EtchedCogitatorAmbientTest` G3 test #4 asserts the static substrate
branch contains no `graphicsLayer { renderEffect = ... }` invocation; pre-existing guard
pattern across all AGSL siblings.

*Per-site comments:* `AmbientStyleAuramiteShimmer.kt:400`,
`AmbientStyleLanternObsidian.kt:286`, `AmbientStyleEtchedCogitator.kt:327`,
`AmbientStyleStainedGlass.kt:882, :974`, `AmbientStyleTarnishedBronze.kt:358`.

---

## Convention #12 — Gated-visual grey-out for API-gated AGSL entries without legacy fallback

AGSL ambients that require API 33+ (Tiramisu) and ship no legacy/animated fallback path
declare `minSdk: Int = 33` on their `AmbientStyle` enum entry. The picker
(`NowPlayingScreen.kt` `AmbientStyleMenuItem`, around line 7285) reads
`style.minSdk > Build.VERSION.SDK_INT` to render sub-tier devices with
disabled-content alpha (M3 0.38f). The disabled entry remains tap-detectable (≥48dp
touch target — Canon II.5) and displays an in-line hint on tap that the entry requires Android 13 or later
(working default wording; editable).

**Gated-visual expansion (2026-05-19):** the no-animated-fallback rule binds *all*
`AmbientCategory.MATERIAL` AGSL entries — present and future. Sub-Tiramisu devices see
only the greyed picker entry; if dispatch is ever reached on such a device
(SG-1 / SG-3 runtime failure on API 33+ permitted), the rendered output is a static
dim-color empty-state rect, never an animated Kotlin DrawScope fallback. This binds
`AURAMITE_SHIMMER`, `LANTERN_OBSIDIAN`, `ETCHED_COGITATOR`, `STAINED_GLASS`, and
`TARNISHED_BRONZE`; all carry `minSdk = 33`. A defensive dispatch-site SDK guard in
`AmbientBackground` and a write-through `LaunchedEffect` in `NowPlayingScreen` (BLUR
reconciler keeps picker + render in sync) close the gap.

**Scope clarification (2026-05-19; reinforced 2026-05-20):** the no-animated-fallback / `minSdk=33` / gated-visual grey rules apply
to **AGSL-rendered** MATERIAL entries specifically. The **CINEMATIC** entries
(`SINGULARITY`, `GLASS_VIGIL`, `VESPER_SMOKE`, `NOOSPHERICA`, `AETHERIC_MOTES`, `LIGHTFALL` — pre-rendered HEVC via MediaPlayer + TextureView) do not
synthesise 3D at runtime, have no AGSL path to fall back from, and run on the project
`minSdk = 29`. They appear under the *Cinematic* accordion (sibling to *Material*) without
the gated-visual grey-out. Future CINEMATIC entries follow the same pattern; future AGSL-rendered
MATERIAL entries inherit the gated-visual doctrine in full.

*Rationale:* Capability-gated entries that simply disappear from the picker on sub-tier
devices leave users unable to discover why an advertised feature is absent. Visible-but-
disabled with an explanatory tooltip is the discoverable form. The no-fallback
expansion discharges a long-running maintenance burden: animated Canvas-5 surrogates
for 3D ambients never reach the visual fidelity that justifies the MATERIAL
categorisation, and the cross-render-path test surface is disproportionate.

*Inline KDoc:*
`NowPlayingScreen.kt:7290-7316` (the `AmbientStyleMenuItem` Convention #12 KDoc, the
canonical living statement) and `categoryOf` MATERIAL branch comment.

*Per-site comments:* `AmbientBackground.kt:90, :396`,
`NowPlayingScreen.kt:598, :7165, :7290, :7374`,
`AmbientStyleAuramiteShimmer.kt:57`, `AmbientStyleLanternObsidian.kt:55`,
`AmbientStyleEtchedCogitator.kt:56`, `AmbientStyleStainedGlass.kt:84, :98`,
`AmbientStyleTarnishedBronze.kt:57`.
