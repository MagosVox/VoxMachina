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

package com.voxmachinaaudio.player.ui.screens.sanctum

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.ui.components.LuxBodyDivider
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Sanctum chapter VI — The Codex Aeterna.
 *
 * The Codex Aeterna is paired with the Codex Machina, and distinct from it.
 * The Codex Machina narrates — prose explaining *why* the
 * Engine does what it does. The Codex Aeterna states — the laws of the Forge
 * itself, juridical and terse. Same Engine, two registers. The Codex Machina
 * is in Chapter V's tab nav-adjacent surface; this is its sibling.
 *
 * Sixteen named disciplines that bind the Engine, each cited back to internal
 * `Doctrine/`. Listener-facing translation of the canon; the source-of-truth
 * lives unchanged in the `Doctrine/` markdown files. Content is static — no
 * ViewModel, no StateFlow, no live state.
 *
 * Citation rot guard: any change that renames a charter clause, an
 * `arch.DSP.*` law, or `queue.T14` must grep this file for the old anchor
 * and update the [CODEX_AETERNA_ENTRIES]. The screen is a downstream
 * consumer of the canon, not a parallel canon.
 */

/**
 * One catalog entry. [citations] is rendered as a `·`-joined inline group
 * directly under the numeral + name title row.
 */
internal data class CodexAeternaEntry(
    val numeral: String,
    val name: String,
    val citations: List<String>,
    val body: String,
)

/**
 * The locked catalog. Order is canonical: I through XVI. Adding, removing,
 * or reordering an entry is a doctrinal act requiring a doctrinal amendment.
 */
private val CODEX_AETERNA_ENTRIES: List<CodexAeternaEntry> = listOf(
    CodexAeternaEntry(
        numeral = "I",
        name = "The Unflinching Seam",
        citations = listOf("charter.§I.1"),
        body = "No layer may pretend to know more than it knows. State that exists is named; state that does not, is not implied. A failed path fails at its own seam — never three layers later, never disguised.",
    ),
    CodexAeternaEntry(
        numeral = "II",
        name = "The Open Hand",
        citations = listOf("charter.§I.1", "charter.A1"),
        body = "Every transformation is declared at the seam where it acts. No silent downmix. No invisible resample. No sample-rate conversion folded in to flatter the hardware. The Engine names what it changes, and where.",
    ),
    CodexAeternaEntry(
        numeral = "III",
        name = "The Sworn Number",
        citations = listOf("charter.A1"),
        body = "Rate, channel count, bit-depth, encoding — named precisely at the seam of ingress. The Engine refuses the rounded label. 96 kHz is not \"Hi-Res.\" The number is the number.",
    ),
    CodexAeternaEntry(
        numeral = "IV",
        name = "The Inviolate Frame",
        citations = listOf("charter.A4", "charter.C2"),
        body = "Samples equal frames times channel count. Every stage in the chain preserves the equation — no drops, no duplications, no padding to round a buffer. What enters the Engine reaches the converter, altered only by declared work.",
    ),
    CodexAeternaEntry(
        numeral = "V",
        name = "The Sealed Source",
        citations = listOf("charter.§I.3", "charter.C3"),
        body = "Channel layout, sample rate, every shaping the signal requires — settled before the session begins. The session reads only a lawful, fully-shaped source. The hot path negotiates nothing.",
    ),
    CodexAeternaEntry(
        numeral = "VI",
        name = "The Pact of Phase",
        citations = listOf("charter.C3"),
        body = "Channel shape settles before rate shape. Every transformation declares its phase at introduction. Correctness does not depend on caller order or enum ordinal. The signal chain is assembled by law, never by accident.",
    ),
    CodexAeternaEntry(
        numeral = "VII",
        name = "The Bare Transpose",
        citations = listOf("charter.C5"),
        body = "The DSD bitstream reaching the converter carries the source's content, bit-ordered for the hardware's native frame format, nothing else. No synthesis. No padding-strip that loses truth. No reordering that obscures the source layout.",
    ),
    CodexAeternaEntry(
        numeral = "VIII",
        name = "The Absent Hand",
        citations = listOf("Faithful Apply"),
        body = "Bit-perfect is not the presence of a \"lossless\" badge. It is the absence of contamination — no equalizer present, no convolution present, no digital volume scaling. When the Engine declares bit-perfect, every stage that could alter the stream is wholly absent, not merely set to unity.",
    ),
    CodexAeternaEntry(
        numeral = "IX",
        name = "The Silent Seam",
        citations = listOf("charter.§I.4", "charter.C5", "queue.T14", "charter.C1(a)"),
        body = "Outside Wide and Heretical, the Engine refuses crossfade. One session reaches the converter at any moment; two streams mixing is contamination, forbidden by the same discipline that defines bit-perfect. Gapless is achieved by construction. The next track is committed at the moment the current source ends; the previous reservoir drains; handoff lands at a single frame boundary. Before the boundary, only the outgoing track reaches the DAC; after, only the incoming. No overlap. No synthetic blend. The seam is silent because the seam is single-frame. Only Wide, which promises no faithfulness, and Heretical, whose last distance the Engine does not witness, may blend the seam, and the Engine says so when it does.",
    ),
    CodexAeternaEntry(
        numeral = "X",
        name = "The Threshold Crossing",
        citations = listOf("arch.DSP.1", "arch.DSP.2"),
        body = "A convolution IR change, an EQ band — the Engine does not modify a running session. It crosses a threshold: drains, rebuilds, resumes. The listener hears the change cleanly, or silence — never corruption. Where a stage declares a live-apply path, that path is named and bounded; silent mutation is forbidden.",
    ),
    CodexAeternaEntry(
        numeral = "XI",
        name = "The Honored Edit",
        citations = listOf("charter.D5"),
        body = "A change to DSP configuration takes effect fully, atomically, at a known moment. Never lazily. Never partially. Never at the next track. An acknowledged edit is in force from acknowledgement; an un-acknowledged edit has altered nothing.",
    ),
    CodexAeternaEntry(
        numeral = "XII",
        name = "The Sworn Spark",
        citations = listOf("arch.DSP.5"),
        body = "The randomness that softens quantization error reseeds at every session from the hardware's monotonic clock. No two sessions share a stream. The dither does not repeat — by construction, not by hope.",
    ),
    CodexAeternaEntry(
        numeral = "XIII",
        name = "The Named End",
        citations = listOf("charter.A2", "charter.A3"),
        body = "Every track ends under a named verdict — completion, rejection, failure, or stop, each distinguished from the others. A buffer momentarily empty is not a track that finished; silence is not exhaustion. The four endings are never collapsed into one ambiguous outcome.",
    ),
    CodexAeternaEntry(
        numeral = "XIV",
        name = "The Honored Silence",
        citations = listOf("charter.A1.3"),
        body = "A metadata witness that cannot speak yields cleanly; the next witness in priority is consulted. No extractor throws to silence the chain. No consumer treats null as fatal. Information held is held; information absent is sought downstream.",
    ),
    CodexAeternaEntry(
        numeral = "XV",
        name = "The Cloistered Session",
        citations = listOf("charter.§I.4"),
        body = "The playback session reads, paces, packs, writes. It is not a coordinator, a scanner, a metadata service, a UI model, or a policy engine. Playback attends to playback. Every other concern is bounded outside, by deliberate seam.",
    ),
    CodexAeternaEntry(
        numeral = "XVI",
        name = "The Lit Failure",
        citations = listOf("charter.§I.7", "diag.*"),
        body = "The Engine is inspectable mid-failure. Distinct truth surfaces report decoder activity, admission policy decisions, session pacing, transport state. Diagnosis does not require speculation.",
    ),
)

/**
 * Static intro. The Codex Aeterna does not rotate per session — the
 * catechism is fixed. The Codex Machina pairing is named explicitly so the
 * reader carries the distinction into the body.
 */
private const val CODEX_AETERNA_INTRO: String =
    "Sixteen disciplines binding every line of the Engine. Where the Codex Machina narrates, the Codex Aeterna states. The shape of the Engine's making, plainly named."

/** Closing line below entry XVI; load-bearing prose. */
private const val CODEX_AETERNA_CLOSING: String =
    "These disciplines bind every line of the Engine. They are enforced by audit, not aspiration."

/**
 * The Codex Aeterna. LazyColumn following the established Sanctum
 * chapter shape: header + intro + items + closing. No loading state
 * (content is static).
 */
@Composable
fun ChapterCodexAeterna(modifier: Modifier = Modifier) {
    val voxDims = LocalVoxDimensions.current
    // Column-cap:
    // On Large-bucket viewports (TC44Grip 840dp portrait and wider) an
    // unconstrained LazyColumn yields ~784dp of justified body text per line —
    // sixteen blocks compound into a wall of grey mass. Wrapping in a centering
    // Box with widthIn(max = 560.dp) caps prose line-width on tablet canvases
    // without affecting Compact (where the inner width never reaches the cap).
    Box(
        modifier = modifier,
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 560.dp),
            contentPadding = PaddingValues(
                horizontal = voxDims.horizontalPadding,
                vertical = voxDims.spacerMd,
            ),
        ) {
            item { CodexAeternaHeader(title = "THE CODEX AETERNA") }
            item { Spacer(modifier = Modifier.height(voxDims.spacerSm)) }
            item { CodexAeternaIntro(text = CODEX_AETERNA_INTRO) }
            item { Spacer(modifier = Modifier.height(voxDims.spacerLg)) }

            items(CODEX_AETERNA_ENTRIES.size) { index ->
                CodexAeternaItem(
                    entry = CODEX_AETERNA_ENTRIES[index],
                    isLast = index == CODEX_AETERNA_ENTRIES.size - 1,
                )
            }

            item { Spacer(modifier = Modifier.height(voxDims.spacerLg)) }
            item { LuxBodyDivider() } // registry.M1.1
            item { Spacer(modifier = Modifier.height(voxDims.spacerMd)) }
            item {
                Text(
                    text = CODEX_AETERNA_CLOSING,
                    style = MaterialTheme.typography.bodyMedium,
                    // Closing line is load-bearing prose ("enforced by audit, not
                    // aspiration") — full DimWhite gives it parity with intro and
                    // body weight; the italic alone carries the doctrinal-close
                    // distinctiveness.
                    color = DimWhite,
                    fontStyle = FontStyle.Italic,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item { Spacer(modifier = Modifier.height(voxDims.spacerLg)) }
        }
    }
}

/**
 * Per-entry row. Stack: numeral + name (titleMedium, SoftWhite),
 * citation line (italic, ~60% DimWhite, labelMedium), body paragraph
 * (bodyMedium, DimWhite). Inter-item spacing handled here; the last item
 * suppresses its trailing spacer so the closing line attaches cleanly.
 */
@Composable
private fun CodexAeternaItem(entry: CodexAeternaEntry, isLast: Boolean) {
    val voxDims = LocalVoxDimensions.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "${entry.numeral} — ${entry.name}",
            style = MaterialTheme.typography.titleMedium,
            color = SoftWhite,
            fontWeight = FontWeight.Medium,
        )
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        Text(
            text = entry.citations.joinToString(" · "),
            style = MaterialTheme.typography.labelMedium,
            color = LocalTextContrastColors.current.secondary,
            fontStyle = FontStyle.Italic,
            // Aesthetic constant — citation-line micro-tracking for visual
            // distinctiveness against the body paragraph. No canonical
            // VoxDimensions token mandates bucketing of sub-1sp letterSpacing.
            letterSpacing = 0.5.sp,
        )
        Spacer(modifier = Modifier.height(voxDims.spacerSm))
        Text(
            text = entry.body,
            style = MaterialTheme.typography.bodyMedium,
            color = LocalTextContrastColors.current.lead,
            fontWeight = FontWeight.Normal,
        )
        if (!isLast) {
            Spacer(modifier = Modifier.height(voxDims.spacerLg))
        }
    }
}

// The Sanctum's `ChapterHeader` / `ChapterIntro` are
// `private` to SanctumScreen.kt. Rather than widen their visibility for a
// single sibling consumer, the same shape is reproduced locally — registry.H5-Sanctum's
// "lux underline on chapter head" exemption applies identically.
// If a third Sanctum-shape consumer appears, promote these to `internal` in
// the SanctumScreen surface and delete this pair.

@Composable
private fun CodexAeternaHeader(title: String) {
    val voxDims = LocalVoxDimensions.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "+",
                style = MaterialTheme.typography.titleMedium,
                color = DimWhite,
                fontWeight = FontWeight.Light,
            )
            Spacer(modifier = Modifier.width(voxDims.spacerXs))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = SoftWhite,
                fontWeight = FontWeight.Medium,
                letterSpacing = 2.sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.width(voxDims.spacerXs))
            Text(
                text = "+",
                style = MaterialTheme.typography.titleMedium,
                color = DimWhite,
                fontWeight = FontWeight.Light,
            )
        }
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        Box(
            modifier = Modifier
                .fillMaxWidth(0.3f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            WarmWhiteAccent.copy(alpha = 0f),
                            WarmWhiteAccent.copy(alpha = 0.5f),
                            WarmWhiteAccent.copy(alpha = 0f),
                        )
                    )
                ),
        )
    }
}

@Composable
private fun CodexAeternaIntro(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = DimWhite,
        fontStyle = FontStyle.Italic,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}
