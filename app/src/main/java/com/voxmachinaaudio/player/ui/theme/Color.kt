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

package com.voxmachinaaudio.player.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * Vox Machina luxury dark palette.
 *
 * Dark cockpit. Instrument cluster. In-car. Understated. Supremely elegant.
 */

val MatteBlack = Color(0xFF050505)
val DarkGraphite = Color(0xFF1A1A1A)
val CharcoalGray = Color(0xFF242424)
val SoftWhite = Color(0xFFF5F5F5)
val DimWhite = Color(0xFFC0C0C0)  // lightened for daylight legibility
/**
 * The shipped disabled dim: [DimWhite] at 30 % — a disabled Play / Shuffle icon, a disabled text
 * button's label. A suspended control wears this, never an alpha recede of its card. One value, so
 * the Playlists list and the shared selection header cannot drift apart.
 */
val DisabledDimWhite = DimWhite.copy(alpha = 0.3f)
val WarmWhiteAccent = Color(0xFFF2E8D8)
// Instrument-warning indicator: saturated orange-amber, hotter than BP amber, reads as caution/destructive/unavailable
val WarningAmber = Color(0xFFFF6D00)
// Codex XXXVII accent — a near-white, desaturated grey with NO warm/gold
// component. WarmWhiteAccent's warmth (0xF2E8D8) is the register for EVERY other
// unlocked Codex entry; XXXVII's visual register is explicitly cold and uncovered —
// no gold, no Auramite. AshDim replaces WarmWhiteAccent at XXXVII's
// title/underline/separator accent sites only.
val AshDim = Color(0xFFB8BCC0)

/**
 * `EnrichmentVerdictTier` marker-pill palette.
 * **Minted as their OWN semantic family, never a reuse of the
 * `registry.C1` "Fidelity state" tokens** (`BadgeBitPerfect`/
 * `BadgeLosslessProcessing`/`BadgeDspActive`) — those name a file's *source
 * fidelity at rest*; a verdict tier names how confidently the review
 * pipeline resolved a *metadata match*. The two axes must never visually
 * collide (a listener seeing an amber pill on a track row must not wonder
 * whether it means "hi-res" or "possible match").
 *
 * - [TierConfirmed] ("Confirmed" tier) reuses [WarmWhiteAccent] — the
 *   primary-affordance text token; a confident, ready-to-apply result reads
 *   as the calm, ordinary affirmative color, not an alarm.
 * - [TierNoMatch] ("No match" tier) reuses [DimWhite] — the secondary/
 *   disabled text token; nothing to review here, quietest treatment.
 * - [TierNeedsDecision] ("Needs a decision" tier, CONTESTED) reuses
 *   [WarningAmber] — deliberately the SAME hot instrument-warning amber
 *   already governing caution/destructive/unavailable state elsewhere; a
 *   file-witnessed conflict genuinely IS a caution state.
 * - [TierPossibleMatch] ("Possible match" tier, SURMISED) is a **genuinely
 *   NEW hex** — every existing warm/amber/gold token in this palette
 *   (`WarmWhiteAccent`, `WarningAmber`, `BadgeBitPerfect`, `Auramite`) is
 *   already claimed by a distinct semantic (primary text, warning, fidelity,
 *   ornament); SURMISED needed a fourth, visually distinct hue sitting
 *   between "confirmed calm" and "needs-decision hot" — a cool amber-gold
 *   avoids collision with all four. A proposed anchor, not yet a
 *   `registry.C1`-blessed category member.
 */
val TierConfirmed = WarmWhiteAccent
val TierNoMatch = DimWhite
val TierNeedsDecision = WarningAmber

/** New hex — see [TierConfirmed] family KDoc. Cool amber-gold, distinct
 *  from every existing warm/amber/gold token in this palette. Proposed
 *  anchor, not yet registry-ratified. */
val TierPossibleMatch = Color(0xFFD9A86C)

/**
 * **Third confidence-tier token.** Separates "Weak match" from "Possible
 * match" so a real confidence distinction is not collapsed into a label-only
 * difference a listener could miss at a glance. A genuinely NEW, desaturated
 * grayish-taupe hex, deliberately MUTED relative to [TierPossibleMatch]'s
 * own warm amber-gold (a weaker signal should read visually quieter, not
 * just differently labeled) while staying distinguishable from [DimWhite]
 * (the "not checked"/disabled tone — a weak match WAS checked, unlike a
 * disabled field) and from [TierNoMatch] (same hex as [DimWhite], the
 * "nothing to review" tone — a weak match still has fields to review).
 * A proposed anchor, not yet registry-ratified, same posture as
 * [TierPossibleMatch].
 */
val TierWeakMatch = Color(0xFF9C9284)

/**
 * **Field-level MATCH outcome token.**
 *
 * A DIFFERENT axis from the `Tier*` family above — a tier names how
 * confidently the WHOLE track resolved; this names one FIELD's own
 * comparison outcome ("the file already carries the fetched value" —
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldOutcome.MATCH]).
 * Reusing [WarmWhiteAccent] (the ordinary proposed-value/primary-affordance
 * tone) would read as "there is a change to accept here," which is false —
 * a MATCH field has nothing to accept. Reusing [DimWhite] (the "not
 * checked"/disabled tone) would read as the exact bug this token exists to
 * fix — a MATCH field WAS checked, and confirmed correct. A calm, muted
 * sage-green — the app's one "confirmed good, nothing to do" hue, distinct
 * from every warm/amber/gold/rust token already claimed elsewhere in this
 * palette.
 */
val FieldOutcomeMatch = Color(0xFF7FA87F)

/**
 * **Mismatch-marker token.** Names the pressing/recording-year mismatch marker
 * ([com.voxmachinaaudio.player.ui.components.MarkerPill], registry.M2)
 * on the Discogs verdict detail screen — deliberately a genuinely NEW hue,
 * distinct from the confidence pill's own three-way [TierConfirmed]/
 * [TierPossibleMatch]/[TierWeakMatch] range and from
 * [WarningAmber]/[FieldOutcomeMatch] (this is neither a
 * hot instrument-warning nor a confirmed-good state — a mismatch marker is
 * informational: "this may be a different pressing," not "fix this" or
 * "all clear"). A cool slate-blue, distinct from every existing
 * warm/amber/gold/rose/sage token in this palette.
 */
val MismatchMarker = Color(0xFF6E8FB0)

// Bronze-gold tones used for dialog borders and the sleeve placeholder, shared
// with VinylGroovePlaceholder so it consumes the same canonical tones rather than
// a parallel palette.
val Auramite = Color(0xFFD4A544)
val AuramiteDim = Color(0xFFB8860B)
val GraphiteMetal = Color(0xFF5C5752)

/**
 * Reward/achievement gold — apex of the Kindled Cog and Magister-rank Listener Laurel titles.
 * Distinct from [BadgeBitPerfect] (fidelity-state) to avoid semantic collision per registry.C1.
 * Slightly warmer and darker offset from BadgeBitPerfect so a listener does not subconsciously
 * read the cog apex or a Magister laurel as "BP transport active."
 */
val KindledApex = Color(0xFFE8A000)

val BadgeBitPerfect = Color(0xFFFFA000)       // amber — fidelity-state badge; retains user-known BP amber
/**
 * Heretical pipeline fidelity badge color — a deep rust-red.
 *
 * Distinct from all bit-perfect badge tones (amber / cream / blue) to signal the boundary
 * unambiguously: heretical output runs through the Android mixer, outside the Engine's
 * witness reach. Rust-red names the path for what the Engine already calls it — heresy:
 * the unclean route off the bit-perfect truth path. Warm and grave, but deliberately a
 * deeper, browner red than [DarkError] (`0xFFCF6679`, the rejection/failure rose) so an
 * INTENTIONAL mode never reads as a crash — gravity without alarm.
 *
 * This token is the single heretical signature: it paints the fidelity badge, the Pipeline
 * Card verdict box, AND the Output route-picker selection — recolor here, all three follow.
 *
 * A fourth, narrower call-site is the Codex Machina XXXIII unauthored-record stamp
 * (`UnauthoredRecordFrame` in `CodexScreen.kt`, applied at `alpha = 0.6f`) — a doctrinal
 * ornament that marks the entry as belonging to the heretical path's own provenance.
 * Subdued by the alpha so it doesn't read as a fidelity badge; sanctioned use because
 * the stamp's semantic IS "this record concerns the heretical path." Recorded here so
 * future maintainers don't audit it as a stray badge token.
 *
 * Part of the Fidelity badge family.
 * NEVER reuses [BadgeBitPerfect] styling, and stays clear of [DarkError]'s rose.
 */
val BadgeHeretical = Color(0xFFC0473A)         // rust-red — heretical pipeline signature
// Aged-linen cream: independently tunable fidelity badge tone, sibling to WarmWhiteAccent but distinct
val BadgeLosslessProcessing = Color(0xFFE8D8C0)
val BadgeDspActive = Color(0xFF42A5F5)       // blue
// The "DSD MODULATED" tier's token. The violet is distinct from the sacred amber, the
// lossless parchment, the DSP blue and the heretical rust by design.
val BadgeDsdModulated = Color(0xFF9575CD)
// Cautionary blue. Superseded by [LaurelCautionary] in the Laurel* token family
// (registry.C1 — laurel rendering reads from achievement-space tokens, not
// fidelity-state tokens). Hex-identical to [LaurelCautionary]; retained here for
// symmetry with the rest of the Badge* fidelity family in case a future
// fidelity-state surface needs a cool-blue cautionary tone. No current production
// call-sites; new cautionary-laurel work uses [LaurelCautionary].
val BadgeCautionary = Color(0xFF5C9BD4)

// Sibling tokens to [KindledApex]: the Sanctum's laurel rendering reads from
// achievement-space color names, not fidelity-state badge tokens. Hex values
// intentionally match the corresponding Badge* tokens (the listener learned these
// tones for ranks and we preserve that recognition), but the semantic contract is
// separate — a Sanctum laurel painted with [LaurelWarmWhite] does NOT mean "this
// stream is lossless-processed."
val LaurelWarmWhite = Color(0xFFE8D8C0)
val LaurelBlue = Color(0xFF42A5F5)
val LaurelCautionary = Color(0xFF5C9BD4)
// LaurelHeretical reuses BadgeHeretical (rust-red): a listener who knows the
// heretical fidelity badge reads this tone as "this record concerns the heretical
// path." Part of the Fidelity badge family.
// LaurelHereticalSulfur: sulfur-yellow — distinguishes H-L1/L2 entry ladders from
// the rust-red capstone cluster; warm but unmistakably wayward.
// LaurelHereticalAubergine: ecclesiastical purple — penitent petition arc; gravity
// without alarm; deeper than the rust-red, softer than sulfur.
// LaurelPenitentProstrate: muted-aubergine (lower chroma) — P-L4 Prostrate Hours;
// reads quieter than the granted ladders; never alarm/error territory.
val LaurelHeretical = BadgeHeretical                 // 0xFFC0473A rust-red; reuses heretical signature
val LaurelHereticalSulfur = Color(0xFF8A8A2E)        // sulfur-yellow; H-L1 hours / H-L2 tracks
val LaurelHereticalAubergine = Color(0xFF6B3B5C)     // ecclesiastical purple; Penitent granted arcs
val LaurelPenitentProstrate = Color(0xFF5A4A57)      // muted-aubergine; P-L4 Prostrate Hours only

val DarkPrimary = WarmWhiteAccent
val DarkOnPrimary = MatteBlack
val DarkPrimaryContainer = CharcoalGray
val DarkOnPrimaryContainer = SoftWhite
val DarkSecondary = DimWhite
val DarkOnSecondary = MatteBlack
val DarkSecondaryContainer = DarkGraphite
val DarkOnSecondaryContainer = DimWhite
val DarkTertiary = WarningAmber
val DarkOnTertiary = MatteBlack
val DarkBackground = MatteBlack
val DarkOnBackground = SoftWhite
val DarkSurface = DarkGraphite
val DarkOnSurface = SoftWhite
val DarkSurfaceVariant = CharcoalGray
val DarkOnSurfaceVariant = DimWhite
val DarkError = Color(0xFFCF6679)
val DarkOnError = MatteBlack
