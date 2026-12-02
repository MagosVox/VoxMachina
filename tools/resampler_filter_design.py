#!/usr/bin/env python3
# Vox Machina
# Copyright (C) 2026 MagosVox
#
# This file is part of Vox Machina. Vox Machina is free software: you can
# redistribute it and/or modify it under the terms of the GNU General
# Public License, version 3 only, as published by the Free Software
# Foundation, with the additional terms and the additional permission in
# ADDITIONAL-TERMS.md.
#
# Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
# warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# SPDX-License-Identifier: GPL-3.0-only

"""
The resampler's plan-row ORACLE (SCHEMA v7: the multistage cascade, A = 250, the poly placed by its own image rule and flat to the audio edge, all FOUR modes,
the post-dft x2^k stage, block-bounded dft attenuation in APODIZING, the polyphase at its own attenuation).

For every ordered pair (src, tgt) of S (tools/resampler_bench/pairs.py: 17 rates, 272 pairs) this tool derives the
stage cascade the native kernel runs and ONE compact parameter row per pair: the ordered stage list with, per stage,
kind / P / Q / rate in / rate out / lp / cut / beta / taps / block. It emits NO coefficient tables: the C++ core owns
the closed-form rule and the coefficient synthesis at runtime ("Design authority, one home per artefact"); this tool
is the oracle its rows are check-pinned to.

    python tools/resampler_filter_design.py --emit [HEADER] [--json JSON]   write the header and its JSON twin
    python tools/resampler_filter_design.py --check-tables [HEADER] [--json JSON]
                                                                            re-derive both in memory, byte-diff with the
                                                                            files on disk (CRLF checkouts normalised);
                                                                            exit 1 on any difference; writes nothing
    python tools/resampler_filter_design.py --report                        the rules, counts, sizes and MAC figures
    python tools/resampler_filter_design.py --verify [--pairs 32000:22050,...] [--mode N]
                                                                            the composite response of every pair's
                                                                            stage list against the floors header (numpy;
                                                                            analytic: ripple / F3 / CAR / RIPX / images
                                                                            / alias); a preview of L1, not the
                                                                            measurement
    python tools/resampler_filter_design.py --predict [--pairs ...] [--jobs N]
                                                                            the stage list run as a float64 numpy
                                                                            cascade through the bench's OWN analysis
                                                                            (metrics.run_pair): every quality letter
                                                                            against VHQ for the selected pairs (default:
                                                                            the fourteen default pairs)

    python tools/resampler_filter_design.py --check-twin [--twin-map JSON]
                                                                            The mirror-twin check against the DSD
                                                                            modulator (read-only): every cited file / line range /
                                                                            probe of tools/resampler_twin_map.json still
                                                                            agrees with the source, and the value-level
                                                                            check of the DSD modulator's documented prototypes
                                                                            (see check_twin); exit 1 on any failure

Defaults: HEADER = app/src/main/cpp/test/resampler_plan_rows.generated.h (TEST-ONLY: rows of every mode),
JSON = tools/resampler_bench/baseline/plan_rows.json, and --emit / --check-tables also own
app/src/main/cpp/resampler_design_constants.generated.h, the ONE source of every design constant the production TU uses.

The plan has ONE sharp FFT overlap-save lowpass stage (the "dft" stage; ~1300-3100 taps, nearly free per sample), takes the exact ratio with a SHORT
polyphase (18-34 taps per phase) at the oversampled rate, and steps octaves with h12-class halfbands. The rows carry the shape; the C++ rule must
reproduce every row.

Rows are emitted for ALL FOUR modes (MODE_PASS_EDGE: MATHEMATICAL and MINIMUM_PHASE 0.96, APODIZING 0.90, BRICKWALL 0.98). Modes 1 and 2 are the
cepstral twins of the same stages, so their halfbands run on the DENSE polyphase engine: the rows carry an `engine` column. kDftUpN (dft_upn) is the
post-dft x2^k interpolator that replaces the k halfbands of an up pair with k >= DFT_UPN_MIN_OCTAVES; that threshold is a set constant, not derived
(3 octaves: 10-45 ms of block latency traded for cost on the >= 8x family only). The poly prototype alone is designed at POLY_ATTEN_DB = 270. The
constants live in a generated header the production TU includes. --verify's up-pair composite is the TAIL-PRODUCT measure (composite_up): the
product-at-f model hid halfband images behind a rational poly.

The poly's stopband is placed by the transition-image rule (POLY_IMAGE_INTO_TRANSITION, derived at its definition): its first image may fall that
fraction of the way into the dft stage's transition band [edge nl, nl], where that stage has already attenuated the signal, so the poly's transition
is rateIn - 2 g nl wide, g = edge + t (1 - edge), instead of rateIn - 2 nl. The poly is flat to min(the mode's dft edge, AUDIO_EDGE) x nl and its design
transition runs from that edge to Fs = rateIn - g nl: no roll-off allowance (a Kaiser prototype at A_p = 270 is 2.7e-13 dB off unity at its own edge).

The minimum-phase transform takes ONE floor rule, "F_hi": it sets its floor from the stage's OWN stopband energy, read off the very FFT it takes, over
windows of the audio band's width and on top of the Engine's own output arithmetic noise. The plan rows carry the design inputs (stopEdge, aliasWidth,
outNoise): a floor that depends on the Engine's FFT cannot be twinned here. In APODIZING each dft stage is designed to the deepest A <=
DFT_ATTEN_CAP_APODIZING its power-of-two BLOCK admits, so no block (no latency) changes at any pair, asserted by dft_length_and_atten; `capped` is
exactly "the block binds". The polyphase cepstral soft max is 2^20 and the minimum-phase build-peak ceiling 48 MB. Every other constant carries its
derivation at its definition.

The design rule follows. The halfband margin is -10 (Ah 240), grounded in the strict-gate floors (see HALFBAND_MARGIN_DB):

  Carried band.  nl = min(src, tgt) / 2, the pair's lower Nyquist. Every stage boundary rate is >= min(src, tgt)
  (the act-1 placement rule: no intermediate Nyquist below the carried band).

  Stage kinds.
    dft_up2       the sharp stage with L = 2: the input zero-stuffed x2 and lowpassed by an FFT overlap-save FIR at the
                  2x rate (P/Q = 2/1). Passband flat to DFT_PASS_EDGE x nl, stopband from nl (the pair's lower
                  Nyquist), Kaiser at A; taps N odd; block = DFT_BLOCK_FACTOR x the next power of two >= N, at least
                  DFT_BLOCK_MIN (derived at their definitions); gain 2 (sum of taps) to undo the zero-stuffing loss.
    dft_lowpass   the same sharp stage with L = 1 (P/Q = 1/1): the FIR at the stage's own rate; gain 1.
    poly          the exact rational P/Q polyphase (the decided direct arithmetic). Prototype of Lp x P taps at the rate
                  P x rateIn, flat to min(mode's dft edge, AUDIO_EDGE) x nl, stopband from rateIn - g nl, g = poly_edge() = DFT_PASS_EDGE +
                  POLY_IMAGE_INTO_TRANSITION (1 - DFT_PASS_EDGE) (0.98 at the 0.96 edge). The stage's input is already clean above
                  nl, so the first image that matters is that of the dft stage's own transition band [edge nl, nl], at
                  [rateIn - nl, rateIn - edge nl]; the poly is asked for full attenuation only from the image of the point
                  POLY_IMAGE_INTO_TRANSITION through that band (where the dft stage has already attenuated the signal), so its design
                  transition is (rateIn - g nl - fp) wide, fp = its flat edge, its -6 dB point at the transition's centre; Kaiser at
                  A_p. P = 1 is a PURE DECIMATOR (the dft stage carries the whole filter, and
                  there is no filter to place): lp 1, taps 1, cut 0, beta 0.
    halfband_up / halfband_down   the fixed-class Kaiser halfband (odd offsets 1, 3, .., 2K+1; length 4K+3;
                  centre tap 1), ONLY where its low rate r >= 2 min(src, tgt), i.e. rho = nl / r <= HALFBAND_MAX_RHO
                  = 1/4: the h12 class (K 7..14 here, designed at A + HALFBAND_MARGIN_DB).

  Dyadic steps.  A dyadic step whose own lower Nyquist IS the carried band is never a halfband. That step is the
  dft stage itself: on an up pair the x2 at src is dft_up2; on a down pair the /2 at 2 min(src, tgt) is dft_lowpass
  followed by the pure decimator. No generic_up2 / generic_down2 kind is needed; none is emitted.

  Up pair (tgt > src).  dft_up2 at src -> 2 src. Then the remainder tgt / (2 src) is split as poly x 2^k: k is the
  largest k >= 1 with tgt / 2^k >= 2 min(src, tgt) (so that every post octave is an h12-class halfband) and integral,
  else 0; the poly runs 2 src -> tgt / 2^k (omitted when the ratio is 1/1); then k halfband_up stages. The poly's
  input rate is thus 2 min(src, tgt) on every up pair (Lp 34 at A = 250, mode 0).

  Down pair (tgt < src).  halfband_down stages while R / 2 >= 2 min(src, tgt) (h12 class only; three of them on
  768 -> 44.1). Then R / min(src, tgt) >= POLY_MIN_RATE_RATIO = 2 -> dft_lowpass at R, else dft_up2 at R -> 2 R: the
  poly's input rate is then in [2, 4) x min(src, tgt), its transition about one Nyquist of its input rate
  (Lp 24..34 over S at A = 250). Then the poly R' -> tgt (P = 1: the pure decimator).

  Attenuation.  One design figure for every stage of every pair: A = DESIGN_ATTEN_DB = 250 dB (the floors ask at most 196.7 dB of S, ALIT of
  705.6 -> 11.025: app/src/main/cpp/test/resampler_floors.generated.h, read at every run and asserted <= A; never copied). Kaiser beta = 0.1102
  (A - 8.7); length N - 1 = (A - 8) / (2.285 x transition width in rad/sample). Kaiser's rule is optimistic at this beta: A
  is the Kaiser INPUT, not a measured figure -- the built dft stopband measured 232-235 dB over S (not re-measured since). The halfbands
  are designed to Ah = A + HALFBAND_MARGIN_DB = 240 dB (the margin is -10, grounded in the strict floors; the built halfband
  stopband was measured at Ah - 12.4 ... Ah - 2.2 dB over S at Ah 220 by --verify, and is not re-stated at 240).

  The dft stage's passband edge.  DFT_PASS_EDGE = 0.96 x nl: a transition of 0.04 nl, 20 % narrower than a
  0.05 nl transition (977 taps at 174.6 dB), at 75 dB more attenuation -- quality, nearly free
  (in overlap-save the per-sample cost grows with log N, not N). Consequence at A = 250: the dft FIR is 1687..3099
  taps; the block is 8192 where N <= 2048 (the up pairs and most down pairs: one block of latency at 44.1 -> 48 is
  93 ms) and 16384 where N > 2048 (63 pairs: those whose lower rate is
  small against the dft stage's rate, whose 0.04 nl transition is narrow in rad; the longest block is 743 ms, the
  x -> 8 kHz pairs). Lever: DFT_BLOCK_FACTOR 2 would keep
  8192 for N <= 4096 at +16 % on the FFT stage's MACs.

  Cost model (MAC-equivalents per stage-output sample; the per-pair figure sums each stage x its output rate / tgt):
  dft: (B log2 B + 2 B) / (B - N + 1) (forward + inverse real FFT per block of B with N - 1 overlap, plus the spectrum
  product); poly: Lp (0 for the pure decimator); halfband_up: (K + 1) / 2 (odd outputs only, symmetric pre-add);
  halfband_down: K + 1. A first-design figure per pair is derived alongside (peel to 441,
  placement, the Lp law) for the ratio; it is NOT emitted into the header.

Pattern: tools/dsd_filter_design.py (the DSD modulator's --emit-tables / --check-tables pattern, halfband designer); its
generic functions are imported read-only; nothing in it is edited.
"""
import argparse
import json
import math
import os
import re
import sys
from fractions import Fraction

HERE = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.abspath(os.path.join(HERE, ".."))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "resampler_bench"))

import dsd_filter_design as _dsd  # noqa: E402  (read-only: the mirror-twin check compares against its own functions)
from dsd_filter_design import PASS_FRACTION, halfband_margins, halfband_response, halfband_taps  # noqa: E402
from pairs import AUDIO_EDGE, CARRIAGE, EXT_EDGE, PAIRS  # noqa: E402

SCHEMA = 7

# ---------------------------------------------------------------------------------------------------------------------
# Design constants
# ---------------------------------------------------------------------------------------------------------------------
#: Stopband attenuation every stage is designed to (dB). Asserted against the floors at every run.
DESIGN_ATTEN_DB = 250.0
#: Kaiser's constants: beta = 0.1102 (A - 8.7); length N - 1 = (A - 8) / (2.285 * transition width in rad/sample).
KAISER_BETA_SLOPE, KAISER_BETA_OFFSET = 0.1102, 8.7
KAISER_LEN_OFFSET, KAISER_LEN_SLOPE = 8.0, 2.285
#: Kaiser beta of the dft and poly stages.
BETA = KAISER_BETA_SLOPE * (DESIGN_ATTEN_DB - KAISER_BETA_OFFSET)
#: The halfbands are designed to A + this margin (dB) = Ah.
#: DERIVED: the rule is that the halfband stopband sits >= 3 dB under the deepest yardstick line and its ripple stays <= 1/5 of the strictest
#: yardstick RIP; Ah 240 is the cheapest value that meets both (worst margins against the deepest yardstick: LINE +3.42, STOP +8.72, RIP +14.4 dB).
#: The claim A = 250 on halfband chains yields to the measured floors, which are the law.
HALFBAND_MARGIN_DB = -10.0
HALFBAND_ATTEN_DB = DESIGN_ATTEN_DB + HALFBAND_MARGIN_DB
#: Kaiser beta of every halfband.
HALFBAND_BETA = KAISER_BETA_SLOPE * (HALFBAND_ATTEN_DB - KAISER_BETA_OFFSET)
#: The dft stage's passband edge as a fraction of the pair's lower Nyquist (stopband from 1.0).
DFT_PASS_EDGE = 0.96
#: The dft stage's passband edge per MODE. MATHEMATICAL and MINIMUM_PHASE share the default 0.96; BRICKWALL 0.98; APODIZING 0.90
#: (a relaxed band whose shorter FIR also costs less). The modes whose phase is minimum are the cepstral twins of the cascade's stages.
MODE_PASS_EDGE = {0: 0.96, 1: 0.96, 2: 0.90, 3: 0.98}
MODE_MIN_PHASE = {0: False, 1: True, 2: True, 3: False}
MODES = (0, 1, 2, 3)
#: The polyphase prototype's OWN design attenuation (dB): the poly alone is raised above A (the far-stopband image of the two Engine-own
#: carried cells sits at the A = 250 Kaiser sidelobe level); dft and halfbands keep A.
POLY_ATTEN_DB = 270.0
POLY_BETA = KAISER_BETA_SLOPE * (POLY_ATTEN_DB - KAISER_BETA_OFFSET)
#: kDftUpN: the post-dft x2^k stage of the up family. Flat to DFT_UPN_PASS_EDGE x nl, stopband from
#: rmid - nl (the first image of the carried band), at A; its input-side FFT is at least DFT_INPUT_FFT_MIN points (the production
#: constraint resampler_fft::kMinSize), so its block is at least DFT_INPUT_FFT_MIN x N.
DFT_UPN_PASS_EDGE = 1.0
DFT_INPUT_FFT_MIN = 1024
#: An up pair whose octave count k (the halfbands it would run) is at least this uses ONE kDftUpN x2^k instead. A SET constant, not a derived
#: one: the host cost model below would take kDftUpN from k = 1 (see derive_upn_min_octaves(), reported by --report); this constant takes it
#: from k = 3 only, trading the 10-45 ms of block latency the post stage adds against its cost saving on the >= 8x family and no further.
DFT_UPN_MIN_OCTAVES = 3
#: Host cost model (ns per MAC-equivalent), measured on the host: the halfband loop and an FFT stage.
COST_NS_PER_MAC_HALFBAND = 0.48
COST_NS_PER_MAC_FFT = 0.195
#: The direct polyphase's MAC is the same inner loop as the halfband's (two-lane multiply-add, four accumulators). It sits in front of
#: the post stage in both spellings, so it does not change which is cheaper, only how much of the chain the choice moves: measured, the
#: whole-chain ratio (kDftUpN over the halfbands) is 0.80-0.97 where the tail-only model said 0.71-0.81.
COST_NS_PER_MAC_POLY = 0.48
#: The wrapper's per-output cost (slicing, the queued-output ring, the float/double narrowing), host, measured as the mean gap between the
#: stage model and the whole-pair timing of five up pairs (2.6-5.3 ns): it does not depend on the stage spelling, so it only
#: dilutes the ratio the choice makes.
COST_NS_GLUE_PER_OUTPUT = 3.4
#: The dft stage's block: block = DFT_BLOCK_FACTOR x the next power of two >= taps, at least DFT_BLOCK_MIN. DERIVED: the
#: overlap-save cost per output sample, (B log2 B + 2 B) / (B - N + 1), is minimised near B = 8 N; the factor f in B = f x pow2(N) is
#: the smallest power of two whose MAC/out lies within 5 % of that minimum, f = 4. f = 8 would save a further 3.7 % but DOUBLE the
#: block latency, which SEAMLESSNESS BEFORE EFFICIENCY refuses. DFT_BLOCK_MIN = 1024 is resampler_fft's smallest transform
#: (kMinSize, the production constraint) and binds at no pair (the shortest dft FIR is 1687 taps).
DFT_BLOCK_FACTOR = 4
DFT_BLOCK_MIN = 1024
#: The poly stage's input rate is at least this multiple of min(src, tgt) (a transition >= one Nyquist of its input).
POLY_MIN_RATE_RATIO = 2
#: The poly's stopband placement: its first image is allowed to fall this fraction t of the way into the dft stage's transition band
#: [DFT_PASS_EDGE nl, nl], where the dft stage has already attenuated the signal. The poly's stopband therefore begins at
#: rateIn - nl (DFT_PASS_EDGE + this (1 - DFT_PASS_EDGE)) instead of rateIn - nl.
#: THE RULE:
#: t is the smallest t at which the composite image floor of the dft transition band, C(t) = min over f in [edge nl, nl] of A_dft(f) + A_poly(R - f)
#: (dB; A_dft the dft stage's designed attenuation at f, A_poly the poly's at the image R - f, R the poly's input rate, the poly designed with
#: its stopband edge at g nl, g = poly_edge()), reaches the dft stage's OWN designed stopband S_dft = -20 log10 max{|H_dft(f)| : f >= nl}. In words:
#: no image of a transition-band component may be louder than a stopband leak the cascade already has. A smaller t is a wider poly transition and a
#: shorter poly, so the smallest admissible t is the cheapest placement that makes no image louder than that leak. The constant the Engine takes is
#: ONE number: the maximum over every poly stage of every mode of that smallest t (the criterion holds at every stage), rounded UP to two decimals.
#: DERIVED (designed responses only, double precision, no bench cell or yardstick figure) on the AS-BUILT poly filter: t* = 0.49773 (bisection
#: tolerance 1e-5), E2, at the binding polys 80/147 (11025 -> 12000, 22050 -> 24000, 44100 -> 48000, ...: the dft stages at A = 270, S_dft = 249.07 dB),
#: where C(0.50) - S_dft = +0.163 dB; E0 and E1 0.42908 (12000 -> 16000), E3 0. Rounded up to two decimals: t = 0.50.
#: The generator models the AS-BUILT prototype: for an even lp * p (80/147: 34 x 80 = 2720) the Engine builds the Kaiser-sinc at lp * p - 1 taps about an
#: integral centre and drops the last tap (resampler_cascade.cpp protoLength), so stage_taps builds that filter (the dropped tap a zero pad, as designTaps
#: returns it), agreeing with the Engine's designTaps to 1.9e-14 relative over all 788 stages of E0 and E2. The kDftUpN room moves no poly-preceding dft
#: stage, so it does not move t. Cost: at most one tap per phase at a few pairs.
POLY_IMAGE_INTO_TRANSITION = 0.5
#: The poly's passband is flat to min(the mode's dft edge, AUDIO_EDGE) x nl and NOT lowered by any roll-off allowance: a Kaiser prototype
#: designed at A_p = 270 is 2.7e-13 dB off unity at its own edge, so it needs no allowance (the
#: flatness claim covers the audio band, AUDIO_EDGE = 20 kHz over the 22.05 kHz Nyquist, and no further).
#: A halfband is used only where nl / (its low rate) <= this. DERIVED (forced): the poly's output is placed at >= POLY_MIN_RATE_RATIO x
#: min(src, tgt), so a halfband runs at a low rate r = 2^j min(src, tgt); j = 0 (rho = 1/2) has no transition and is the dft stage itself;
#: the first octave that can be realised is r = 2 min(src, tgt), rho = 1/4 (width pi/2, K 7..14 at Ah). 1/4 <=> low rate >= 2 min.
HALFBAND_MAX_RHO = 0.25
#: In APODIZING each dft stage is designed to the deepest attenuation A <= this its
#: power-of-two BLOCK admits (see dft_length_and_atten): the block, and with it the latency, never change. The cap is the polyphase's own
#: figure (the deepest A the Engine designs anywhere); it is emitted (kDftAttenCapApodizing) and spelled nowhere else.
DFT_ATTEN_CAP_APODIZING = POLY_ATTEN_DB
MODE_CAPPED = {0: False, 1: False, 2: True, 3: False}
#: The minimum-phase transform's magnitude floor, ONE rule for every stage kind, "F_hi". The transform replaces |X_k| by max(|X_k|, F) before the
#: logarithm (a floor under the stopband's nulls removes the log singularities of the cepstral transform). Filling a null raises its band's ENERGY by
#: about F^2 / RMS^2, and a Kaiser stopband's RMS lies 37-50 dB under its PEAK (dft: peak -232 dB, RMS -269 .. -283 dB re the passband), so the first form
#: of this rule, F = S x 10^(-M/20) with S the stopband peak, filled the nulls above the band RMS (the dft stage of 32000 -> 24000: RMS over
#: 14-19 kHz -274.7 dB linear, -255.4 dB filled) and lifted the energy that aliases into the audio band by 11 dB. THE RULE: the stopband (bins from the
#: stage's stopEdge to Nyquist of the Engine's own FFT) is read in windows of width W = 2 fa / Rp (aliasWidth: the audio band's two-sided width, the
#: window a component must lie in to fold into [0, fa] under rational decimation; fa = kAudioEdge x nl, Rp the prototype's rate), slid in steps of W / 8
#: (numerics only), and the reference of a window is sqrt(mean |X|^2 + L_out^2), L_out the Engine's own double-precision arithmetic noise at the cascade output
#: relative to full scale (outNoise: L_out^2 = sum over the stages of u^2 m_k min(1, 2 fa / R_k), u = 2^-53, m_k a stage's accumulations per output, 2 log2 block
#: for a dft stage; a LOWER bound, libm-free), so a window counts on top of the noise a reading can never see under; F = 10^(-M/20) x the LOWEST window
#: reference. EDGE RULES: stopband bins k = ceil(stopEdge x nfft) .. nfft / 2 inclusive; block size g = max(1, ceil(W x nfft / 8));
#: nBlocks = floor(nb / g) blocks, the LAST ABSORBING THE REMAINDER (no bin dropped); a window = eight consecutive blocks, slid one block, mean = sum of block energies (ascending bin order within a
#: block, ascending block order across it) / the true bin count; a stopband narrower than one window (nb < 8 g) is one window of all its bins; reference = sqrt(mean + L^2). The 8 and the absorbed
#: remainder are conventions (numerical resolution; no bin unread), not derived. Rise of a window <= 10 log10(1 + 10^(-M/10)) dB; M from eps exactly as before: eps = one symmetric Kaiser tap pair of the strictest stage,
#: 2 (A - 8) / (N - 1) = 0.0234 dB (the 22,399-tap poly of 11025 -> 32000), M >= -10 log10(10^(eps/10) - 1) = 22.67 dB, so M = 23 dB (rise 0.0217 dB), one value for
#: every kind. Where F lies under the transform's own rounding noise (8 delta, delta = u sqrt(log2 nfft) ||h||2 / |sum h|: 328 of the 610 dft stages and all 328 poly
#: stages) the clamp is not inert: bins lie under F (3-13 % of the stopband; some are exactly zero) and it raises them to a deterministic level at about the
#: noise floor, while the log elsewhere still sees rounding-noise bins as before. The certificate (all 1450 stage designs, the Engine's transform, 2^22 grid) holds
#: for the dft and halfband kinds on the energy, peak and passband halves; the poly's peak and energy halves are RETIRED (their statistic is not grid-convergent
#: and no floor satisfies both on the ladder tried). The lower bound, M >= 22.7 against the clamp loss, and the upper bound, the
#: floor clearing q = 8 delta (the Engine's resampler_fft measures 0.37..0.65 x delta rms), are the derivation of M.
MINPHASE_FLOOR_BELOW_STOPBAND_DB = 23.0
#: u^2, u = 2^-53 (double precision): the arithmetic-noise unit of outNoise (floor_inputs).
ROUNDOFF_UNIT_SQUARED = 2.0 ** -106
#: ln(10) / 20 (Nepers per dB): 10^(-x/20) = exp(-x * this), through the Engine's deterministic exp (resampler_trig), never libm pow.
LN10 = 2.302585092994045684
NEPERS_PER_DB = LN10 / 20.0
#: The cepstral FFT is the next power of two >= multiple x the prototype length, at least MINPHASE_NFFT_MIN. 16x for the halfbands;
#: 32x for a polyphase prototype (designed 20 dB deeper) while that stays within MINPHASE_NFFT_POLY_SOFT_MAX (2^20:
#: its workspace, 44 MB, is the largest build transient the 48 MB build-peak ceiling (kBuildPeakCeilingBytes in
#: resampler_cascade.h) is spent on; at 2^19 / 32 MB the two 11025 -> 32000 polys ran at 23-24x and the E2 one lost 0.175 dB of stopband to
#: the transform against 0.024 dB for one tap pair, 0.019 dB at 2^20); 64x for the dft kinds: the finer cepstral grid resolves the
#: 250 dB stopband nulls that the per-kind floor fills. The dft multiple is its own constant: a SHARED 32x or 64x breaks the
#: poly fallback at 11.025 -> 32 kHz. All 544 E1/E2 creates succeed at 64x.
MINPHASE_NFFT_MULTIPLE = 16
MINPHASE_NFFT_MULTIPLE_DFT = 64
MINPHASE_NFFT_MULTIPLE_POLY = 32
MINPHASE_NFFT_MIN = 16384
MINPHASE_NFFT_POLY_SOFT_MAX = 1 << 20

DEFAULT_HEADER = os.path.join(REPO_ROOT, "app", "src", "main", "cpp", "test", "resampler_plan_rows.generated.h")
DEFAULT_CONSTANTS = os.path.join(REPO_ROOT, "app", "src", "main", "cpp", "resampler_design_constants.generated.h")
DEFAULT_JSON = os.path.join(HERE, "resampler_bench", "baseline", "plan_rows.json")
DECLARED_FIGURES_NAME = "resampler_declared_figures.generated.h"   # beside the constants header
TWIN_MAP = os.path.join(HERE, "resampler_twin_map.json")
SHAPED_BIT_TABLES = os.path.join(REPO_ROOT, "app", "src", "main", "cpp", "dsd_modulator_tables.h")
FLOORS_HEADER = os.path.join(REPO_ROOT, "app", "src", "main", "cpp", "test", "resampler_floors.generated.h")
QUALITY_JSON = os.path.join(HERE, "resampler_bench", "baseline", "quality.json")      # the pinned quality snapshot (the frozen-floor source): never rewritten
DECLARED_JSON = os.path.join(HERE, "resampler_bench", "baseline", "declared_figures.json")   # the FINAL Engine's declared figures, stamped with the Engine hash (strict_floors.py)


class DeclaredStale(RuntimeError):
    """baseline/declared_figures.json is stamped with another Engine hash than the current Engine's (or is absent): re-strike it (run_strict.py floorfreeze, then strict_floors.py freeze)"""

HALFBAND_UP, HALFBAND_DOWN, POLY, DFT_LOWPASS, DFT_UP2 = "halfband_up", "halfband_down", "poly", "dft_lowpass", "dft_up2"
KIND_ENUM = {HALFBAND_UP: "kHalfbandUp", HALFBAND_DOWN: "kHalfbandDown", POLY: "kPoly", DFT_LOWPASS: "kDftLowpass",
             DFT_UP2: "kDftUp2"}
DFT_UPN = "dft_upn"
KIND_ENUM[DFT_UPN] = "kDftUpN"
DFT_KINDS = (DFT_LOWPASS, DFT_UP2, DFT_UPN)
#: engine ids (resampler_cascade.h EngineKind)
ENGINE_SYM_HALFBAND, ENGINE_DENSE_POLY, ENGINE_OVERLAP_SAVE, ENGINE_PURE_DECIMATOR = 0, 1, 2, 3
HALFBAND_KINDS = (HALFBAND_UP, HALFBAND_DOWN)

#: The eight bench pairs and six more: --predict's default selection.
ACT1_PAIRS = [(44100, 48000), (48000, 44100), (96000, 44100), (44100, 96000), (11025, 768000), (768000, 44100),
              (8000, 44100), (32000, 22050)]
FRST_PAIRS = [(11025, 16000), (16000, 11025), (11025, 32000), (32000, 11025), (22050, 32000), (32000, 22050)]
FOURTEEN = ACT1_PAIRS + [p for p in FRST_PAIRS if p not in ACT1_PAIRS]

assert math.isclose(PASS_FRACTION * 2.0, AUDIO_EDGE), "the Shaped Bit's PASS_FRACTION and the bench's AUDIO_EDGE differ"


# ---------------------------------------------------------------------------------------------------------------------
# The floors (read, never copied)
# ---------------------------------------------------------------------------------------------------------------------
def read_required_attenuation(path=FLOORS_HEADER):
    """Per pair of the floors header, the attenuation (dB, positive) its stop-class floors ask of the cascade: the
    largest of -floor over IMG and STOP (upward) or ALI and ALIT (downward). Returns {(src, tgt): dB}."""
    with open(path, "r", encoding="utf-8") as f:
        lines = f.read().replace("\r\n", "\n").split("\n")
    m = re.search(r"enum Metric : int \{ (.*?) \}", "\n".join(lines))
    if not m:
        raise RuntimeError("floors header: Metric enum not found")
    names = [n.strip() for n in m.group(1).split(",")]
    idx = {n: i for i, n in enumerate(names)}
    want = [idx["kImg"], idx["kStop"], idx["kAli"], idx["kAlit"]]
    out = {}
    start = re.compile(r"^\s*\{(\d+), (\d+), ")
    i = 0
    while i < len(lines):
        m = start.match(lines[i])
        if m and i + 3 < len(lines):
            src, tgt = int(m.group(1)), int(m.group(2))
            floor_line = lines[i + 3].strip().rstrip(",")
            vals = [v.strip() for v in floor_line.strip("{}").split(",")]
            req = 0.0
            for k in want:
                if vals[k] != "kNA":
                    req = max(req, -float(vals[k]))
            out[(src, tgt)] = req
            i += 4
            continue
        i += 1
    if len(out) != len(PAIRS):
        raise RuntimeError("floors header: %d pairs parsed, %d expected" % (len(out), len(PAIRS)))
    return out


# ---------------------------------------------------------------------------------------------------------------------
# The rules
# ---------------------------------------------------------------------------------------------------------------------
def kaiser_length(transition_rad, atten_db):
    """Kaiser's tap count for a transition width in rad/sample at the given attenuation."""
    return int(math.ceil((atten_db - KAISER_LEN_OFFSET) / (KAISER_LEN_SLOPE * transition_rad))) + 1


def pow2_ceil(n):
    p = 1
    while p < n:
        p <<= 1
    return p


def odd_kaiser_length(width, atten_db):
    n = kaiser_length(width, atten_db)
    return n + 1 if n % 2 == 0 else n                     # odd: a symmetric centre tap, zero time offset


def beta_of(atten_db):
    return KAISER_BETA_SLOPE * (atten_db - KAISER_BETA_OFFSET)


def dft_length_and_atten(width, capped, block_min):
    """The dft stage's odd FIR length and design attenuation for a transition `width` (rad/sample). Uncapped: Kaiser at A =
    DESIGN_ATTEN_DB. Capped (APODIZING; the block-bounded attenuation): the stage's block is max(block_min, DFT_BLOCK_FACTOR x
    pow2_ceil(taps)), block_min being the stage's OWN block floor (DFT_BLOCK_MIN for the lowpass / up2 stages, DFT_INPUT_FFT_MIN x nn for
    kDftUpN). B = the room that block leaves the FIR = max(pow2_ceil(N(A)), block_min // DFT_BLOCK_FACTOR): the power of two A asks, or
    the floor's own room where the floor binds (the kDftUpN floor, 1024 nn, leaves room for 256 nn taps, far above
    N(A)). The stage is designed to DFT_ATTEN_CAP_APODIZING if Kaiser's odd length for it fits under B (N <= B - 1), else to the attenuation
    Kaiser's rule grants the length B - 1: A' = 8 + 2.285 w (B - 2); `capped` is True exactly when the BLOCK (this room) binds. No block
    moves, ASSERTED here: max(block_min, F pow2_ceil(N)) == max(block_min, F pow2_ceil(N(A))); N <= B - 1 and N >= N(A)."""
    n0 = odd_kaiser_length(width, DESIGN_ATTEN_DB)
    if not capped:
        return n0, DESIGN_ATTEN_DB, False
    b = max(pow2_ceil(n0), block_min // DFT_BLOCK_FACTOR)
    n = odd_kaiser_length(width, DFT_ATTEN_CAP_APODIZING)
    by_block = n > b - 1                                  # the BLOCK, not the cap, limits the attenuation (StageInfo::capped)
    if not by_block:
        a = DFT_ATTEN_CAP_APODIZING
    else:
        n = b - 1
        a = KAISER_LEN_OFFSET + KAISER_LEN_SLOPE * width * (b - 2)
    assert n >= n0 and max(block_min, DFT_BLOCK_FACTOR * pow2_ceil(n)) == max(block_min, DFT_BLOCK_FACTOR * pow2_ceil(n0)),         "R3 moved a block: N %d, N(A) %d, B %d" % (n, n0, b)
    return n, a, by_block


def dft_stage(kind, rate_in, nl, edge, capped=False):
    """The sharp FFT overlap-save lowpass: passband `edge` x nl (the mode's), stopband from nl, at the stage's output rate."""
    L = 2 if kind == DFT_UP2 else 1
    rate_f = L * rate_in
    width = 2.0 * math.pi * (1.0 - edge) * nl / rate_f
    n, a, by_block = dft_length_and_atten(width, capped, DFT_BLOCK_MIN)
    block = max(DFT_BLOCK_MIN, DFT_BLOCK_FACTOR * pow2_ceil(n))
    assert block == max(DFT_BLOCK_MIN, DFT_BLOCK_FACTOR * pow2_ceil(odd_kaiser_length(width, DESIGN_ATTEN_DB))), "dft block changed"
    return {"kind": kind, "P": L, "Q": 1, "rate_in": rate_in, "rate_out": rate_f, "Lp": 0,
            "cut": (1.0 + edge) * nl / rate_in,  # the -6 dB point (1 + edge)/2 x nl over the stage's lower Nyquist
            "beta": beta_of(a), "atten": a, "capped": by_block, "stop_edge": nl / rate_f, "taps": n, "block": block}


def dft_upn_stage(rate_in, nn, nl, capped=False):
    """kDftUpN: the post-dft x nn interpolator (nn = 2^k) at rate_in -> nn x rate_in = tgt. Flat to DFT_UPN_PASS_EDGE x nl, stopband
    from rate_in - nl (the first image of the carried band), at A. The sinc argument is pi * cut * x / nn with cut = (pass + stop) /
    rate_in = 1 at the default edge: the -6 dB point is the stage's input Nyquist. Block: at least DFT_INPUT_FFT_MIN input-side points."""
    rate_f = rate_in * nn
    f_stop = rate_in - nl
    width = 2.0 * math.pi * (f_stop - DFT_UPN_PASS_EDGE * nl) / rate_f
    n, a, by_block = dft_length_and_atten(width, capped, DFT_INPUT_FFT_MIN * nn)
    block = max(DFT_INPUT_FFT_MIN * nn, DFT_BLOCK_FACTOR * pow2_ceil(n))
    assert block == max(DFT_INPUT_FFT_MIN * nn, DFT_BLOCK_FACTOR * pow2_ceil(odd_kaiser_length(width, DESIGN_ATTEN_DB))), "dft block changed"
    return {"kind": DFT_UPN, "P": nn, "Q": 1, "rate_in": rate_in, "rate_out": rate_f, "Lp": 0,
            "cut": (DFT_UPN_PASS_EDGE * nl + f_stop) / rate_in, "beta": beta_of(a), "atten": a, "capped": by_block,
            "stop_edge": f_stop / rate_f, "taps": n, "block": block}


def poly_edge(edge=DFT_PASS_EDGE):
    """The poly's edge as a fraction of nl (POLY_IMAGE_INTO_TRANSITION): the point that fraction of the way
    through the dft stage's transition [DFT_PASS_EDGE nl, nl]. The poly's passband ends there and its stopband begins at
    its image, rateIn - edge x nl."""
    return edge + POLY_IMAGE_INTO_TRANSITION * (1.0 - edge)


def poly_stage(p, q, rate_in, rate_out, low, edge):
    """The exact P/Q polyphase at the oversampled rate: flat to min(edge, AUDIO_EDGE) x nl, stopband from rateIn - g nl (g =
    poly_edge()), -6 dB at the design transition's centre. No roll-off allowance (see POLY_IMAGE_INTO_TRANSITION's note)."""
    if p == 1:                                            # a pure decimator: the dft stage carries the whole filter
        return {"kind": POLY, "P": 1, "Q": q, "rate_in": rate_in, "rate_out": rate_out, "Lp": 1, "cut": 0.0,
                "beta": 0.0, "atten": 0.0, "capped": False, "stop_edge": 0.0, "taps": 1, "block": 0}
    nl = low / 2.0
    fs = rate_in - poly_edge(edge) * nl                       # the stopband edge (Hz): the image of the point t of the way through the dft band
    fp = min(edge, AUDIO_EDGE) * nl                       # the poly's flat edge: the audio band, or the mode's dft edge if lower
    w_hz = fs - fp                                        # the design transition (Hz)
    centre = fs - w_hz / 2.0
    width = 2.0 * math.pi * (w_hz / rate_in) / p          # cycles per prototype sample
    n = kaiser_length(width, POLY_ATTEN_DB)
    lp = int(math.ceil(n / p))
    return {"kind": POLY, "P": p, "Q": q, "rate_in": rate_in, "rate_out": rate_out, "Lp": lp,
            "cut": 2.0 * centre / min(rate_in, rate_out),  # -6 dB at the transition's centre over the stage's lower Nyquist
            "beta": POLY_BETA, "atten": 0.0, "capped": False, "stop_edge": fs / (float(p) * float(rate_in)), "taps": lp * p, "block": 0}


def halfband_k(rho):
    """Kaiser's length for a halfband whose passband ends at rho x its low rate (stopband from (1 - rho) x it): the
    odd-offset tap count K of a length 4K + 3 halfband, at A + the margin."""
    width = math.pi * (1.0 - 2.0 * rho)
    if width <= 0.0:
        raise ValueError("halfband: no transition width at rho = %g" % rho)
    n_minus_1 = (HALFBAND_ATTEN_DB - KAISER_LEN_OFFSET) / (KAISER_LEN_SLOPE * width)
    return int(math.ceil((n_minus_1 - 2.0) / 4.0))


def halfband_stage(kind, rate_in, nl):
    rate_out = rate_in * 2 if kind == HALFBAND_UP else rate_in // 2
    r = min(rate_in, rate_out)
    rho = nl / r
    if rho > HALFBAND_MAX_RHO + 1e-12:
        raise ValueError("halfband at %d: rho %.4f exceeds the h12 class" % (r, rho))
    k = halfband_k(rho)
    hi = float(max(rate_in, rate_out))                    # the prototype's rate
    return {"kind": kind, "P": 2 if kind == HALFBAND_UP else 1, "Q": 1 if kind == HALFBAND_UP else 2,
            "rate_in": rate_in, "rate_out": rate_out, "Lp": k, "cut": 2.0 * rho, "beta": HALFBAND_BETA,
            "atten": 0.0, "capped": False, "stop_edge": (hi / 2.0 - nl) / hi, "taps": 4 * k + 3, "block": 0}


def octaves_of(src, tgt):
    """k: the octave count of an up pair (the halfbands it would run): the largest k with tgt / 2^k integral and >= 2 min(src, tgt)."""
    low = min(src, tgt)
    k = 0
    while tgt % (2 ** (k + 1)) == 0 and tgt // (2 ** (k + 1)) >= POLY_MIN_RATE_RATIO * low:
        k += 1
    return k


def plan(src, tgt, mode=0, upn=None):
    """The ordered stage list of the pair under the rules at the mode's pass edge. `upn` (None: the rule) forces the post stage
    (True: kDftUpN for k >= 1, False: halfbands) -- the cost model's own comparison."""
    edge = MODE_PASS_EDGE[mode]
    capped = MODE_CAPPED[mode]
    low = min(src, tgt)
    nl = low / 2.0
    stages = []
    if tgt > src:
        stages.append(dft_stage(DFT_UP2, src, nl, edge, capped))
        R = 2 * src
        k = octaves_of(src, tgt)
        r_p = tgt // (2 ** k)
        ratio = Fraction(r_p, R)
        if ratio != 1:
            stages.append(poly_stage(ratio.numerator, ratio.denominator, R, r_p, low, edge))
        use_upn = (k >= DFT_UPN_MIN_OCTAVES) if upn is None else (upn and k >= 1)
        if use_upn:
            stages.append(dft_upn_stage(r_p, 2 ** k, nl, capped))
        else:
            rate = r_p
            for _ in range(k):
                stages.append(halfband_stage(HALFBAND_UP, rate, nl))
                rate *= 2
            assert rate == tgt
    else:
        R = src
        while R % 2 == 0 and R // 2 >= POLY_MIN_RATE_RATIO * low:
            stages.append(halfband_stage(HALFBAND_DOWN, R, nl))
            R //= 2
        if R >= POLY_MIN_RATE_RATIO * low:
            stages.append(dft_stage(DFT_LOWPASS, R, nl, edge, capped))
        else:
            stages.append(dft_stage(DFT_UP2, R, nl, edge, capped))
            R *= 2
        ratio = Fraction(tgt, R)
        stages.append(poly_stage(ratio.numerator, ratio.denominator, R, tgt, low, edge))
    for st in stages:
        if min(st["rate_in"], st["rate_out"]) < low:
            raise AssertionError("%d -> %d: an intermediate rate below the pair's lower rate" % (src, tgt))
        st["engine"] = engine_of(st, MODE_MIN_PHASE[mode])
        st["mp_nfft"] = minphase_nfft(st) if MODE_MIN_PHASE[mode] else 0
    floor_inputs(stages, src, tgt)
    return stages


def floor_inputs(stages, src, tgt):
    """The minimum-phase floor's design inputs (resampler_cascade.cpp assignFloorInputs: the twin, operation for operation, so every value is the Engine's bits): per stage
    alias_width = 2 fa / Rp (fa = AUDIO_EDGE x nl; Rp = P x rate_in for a poly, else the higher of the stage's two rates; 0.0 for a pure decimator), and on every stage
    out_noise = sqrt(sum_k u^2 m_k min(1, 2 fa / R_k)) (m_k: poly Lp, halfband Lp + 1, dft 2 log2 block). See the MINPHASE floor rule above."""
    low = float(min(src, tgt))
    nl = low / 2.0
    fa = AUDIO_EDGE * low / 2.0
    l2 = 0.0
    for st in stages:
        rp = float(st["P"]) * float(st["rate_in"]) if st["kind"] == POLY else float(max(st["rate_in"], st["rate_out"]))
        pure = st["kind"] == POLY and st["P"] == 1 and st["Lp"] == 1
        st["alias_width"] = 0.0 if pure else 2.0 * AUDIO_EDGE * nl / rp
        if st["kind"] in DFT_KINDS:
            lg = 0
            b = st["block"]
            while b > 1:
                b >>= 1
                lg += 1
            m = 2.0 * float(lg)
        elif st["kind"] == POLY:
            m = float(st["Lp"])
        else:
            m = float(st["Lp"]) + 1.0
        l2 += ROUNDOFF_UNIT_SQUARED * m * min(1.0, 2.0 * fa / float(st["rate_out"]))
    out = math.sqrt(l2)
    for st in stages:
        st["out_noise"] = out


# The Python TWIN of resampler_trig.cpp exp (the Engine's deterministic exp): the same IEEE-754 double operations in the same order, the
# same hex-float constants, so a floor computed here is the Engine's floor BIT FOR BIT (Python floats never fuse a multiply-add). Domain |x| < 700.
_EXP_LN2_HI, _EXP_LN2_LO, _EXP_INV_LN2 = float.fromhex("0x1.62e42fef00000p-1"), float.fromhex("0x1.473de6af278edp-34"), float.fromhex("0x1.71547652b82fep+0")
_EXP_E = [float.fromhex(h) for h in ("0x1.0000000000002p-1", "0x1.5555555555634p-3", "0x1.55555555535ccp-5", "0x1.11111110c8d6cp-7",
                                     "0x1.6c16c17a71956p-10", "0x1.a01a036f9ea4dp-13", "0x1.a019b2ae22b5cp-16", "0x1.71d9b0ed25ebcp-19",
                                     "0x1.2898a23b188a6p-22", "0x1.b67ffe8a04152p-26")]


def trig_exp(x):
    assert -700.0 < x < 700.0
    t = x * _EXP_INV_LN2
    k = int(t - 0.5 if t < 0.0 else t + 0.5)
    fk = float(k)
    hi = x - fk * _EXP_LN2_HI
    lo = fk * _EXP_LN2_LO
    r = hi - lo
    bb = r - hi
    err = (hi - (r - bb)) + (-lo - bb)
    q = _EXP_E[9]
    for j in range(8, -1, -1):
        q = q * r + _EXP_E[j]
    c = (r * r) * q + err
    s1 = 1.0 + r
    e1 = r - (s1 - 1.0)
    return (s1 + (c + e1)) * math.ldexp(1.0, k)


#: The floor's factor 10^(-M/20) = exp(-(M x NEPERS_PER_DB)) through trig_exp, the bit-exact twin of resampler_trig::exp: the emitted constant
#: kMinPhaseFloorBelowStopband is the number the Engine's own exp yields for the same product (a test pins it; never libm pow).
MINPHASE_FLOOR_BELOW_STOPBAND = trig_exp(-(MINPHASE_FLOOR_BELOW_STOPBAND_DB * NEPERS_PER_DB))


def minphase_nfft(st):
    """The cepstral FFT size the Engine's minimum-phase transform uses for the stage (resampler_cascade.cpp minPhaseNfftOf): the Python TWIN,
    row-pinned by ResamplerPlanRows. 0 for a pure decimator (no filter, untouched). (The transform's FLOOR is no longer a design figure: F_hi
    reads it off the Engine's own FFT of the stage, so it has no twin here; the plan rows pin its INPUTS: st["stop_edge"], st["alias_width"], st["out_noise"].)"""
    if st["engine"] == ENGINE_PURE_DECIMATOR:
        return 0
    if st["kind"] in DFT_KINDS:
        kind, mult, n = "dft", MINPHASE_NFFT_MULTIPLE_DFT, st["taps"]
    elif st["kind"] == POLY:
        kind, mult, n = "poly", MINPHASE_NFFT_MULTIPLE, (st["taps"] if st["taps"] & 1 else st["taps"] - 1)
    else:
        kind, mult, n = "halfband", MINPHASE_NFFT_MULTIPLE, st["taps"]
    nfft = pow2_ceil(mult * n)
    if kind == "poly":
        deep = pow2_ceil(MINPHASE_NFFT_MULTIPLE_POLY * n)
        if deep <= MINPHASE_NFFT_POLY_SOFT_MAX:
            nfft = deep
    return max(nfft, MINPHASE_NFFT_MIN)


def engine_of(st, min_phase):
    """The engine that runs the stage (resampler_cascade.cpp engineOf): halfbands are symmetric in linear phase and DENSE
    polyphase in minimum phase (a minimum-phase halfband has no symmetry); a pure decimator has no filter; the dft kinds run
    on the overlap-save engine."""
    if st["kind"] in DFT_KINDS:
        return ENGINE_OVERLAP_SAVE
    if st["kind"] == POLY:
        return ENGINE_PURE_DECIMATOR if st["P"] == 1 and st["Lp"] == 1 else ENGINE_DENSE_POLY
    return ENGINE_DENSE_POLY if min_phase else ENGINE_SYM_HALFBAND


# ---------------------------------------------------------------------------------------------------------------------
# Cost model
# ---------------------------------------------------------------------------------------------------------------------
def stage_mac(st):
    """MAC-equivalents per stage-output sample (see the module docstring)."""
    if st["kind"] in DFT_KINDS:
        b, n = st["block"], st["taps"]
        return (b * math.log2(b) + 2.0 * b) / (b - n + 1)
    if st["kind"] == POLY:
        return 0.0 if st["P"] == 1 else float(st["Lp"])
    if st["kind"] == HALFBAND_UP:
        return (st["Lp"] + 1) / 2.0
    return float(st["Lp"] + 1)


def mac_per_output(stages, tgt):
    return sum(stage_mac(st) * st["rate_out"] / tgt for st in stages)


def ns_per_output(stages, tgt):
    """Host ns per output sample of a stage list: each stage's modelled MAC-equivalents x its kind's ns per MAC (the FFT stages, the
    direct polyphase, the halfband loop) x its output rate over tgt."""
    total = COST_NS_GLUE_PER_OUTPUT
    for st in stages:
        w = COST_NS_PER_MAC_FFT if st["kind"] in DFT_KINDS else (COST_NS_PER_MAC_POLY if st["kind"] == POLY else COST_NS_PER_MAC_HALFBAND)
        total += w * stage_mac(st) * st["rate_out"] / tgt
    return total


def derive_upn_min_octaves():
    """The smallest k such that kDftUpN is modelled cheaper than the k halfbands on EVERY up pair of S with octave count >= k. An
    INFORMATION figure (--report): the rule's DFT_UPN_MIN_OCTAVES is a set constant, not derived from it, and is never compared with it."""
    wins = {}
    for (s, r) in PAIRS:
        if r > s:
            k = octaves_of(s, r)
            if k >= 1:
                wins.setdefault(k, []).append(ns_per_output(plan(s, r, 0, True), r) < ns_per_output(plan(s, r, 0, False), r))
    kmax = max(wins)
    kmin = kmax + 1
    for k in range(kmax, 0, -1):
        if all(wins[k]):
            kmin = k
        else:
            break
    return kmin, {k: (sum(v), len(v)) for k, v in sorted(wins.items())}


# ------------------------------------------------------------------------------------- the first design's reference, cost only
V1_PQ_CEILING, V1_LP_BASE = 441, 330
V1_DELTA_BASE = (DESIGN_ATTEN_DB - KAISER_LEN_OFFSET) / (KAISER_LEN_SLOPE * math.pi * V1_LP_BASE)


def v1_mac_per_output(src, tgt):
    """The first design's shape (peel to 441, lowest-rational-input placement, Lp = ceil(330 (min(rIn, rOut)/min(src,tgt)) /
    min(1, P/Q)), halfbands at nl or at the pass edge where the low rate is the pair's): its MAC count per output
    sample under the same cost model. Kept only for the cost ratio; never emitted into the header."""
    r = Fraction(tgt, src)
    p, q = r.numerator, r.denominator
    ups = downs = 0
    while max(p, q) > V1_PQ_CEILING:
        if p > q:
            p //= 2
            ups += 1
        else:
            q //= 2
            downs += 1
    n = ups + downs
    hb = Fraction(2) if ups else Fraction(1, 2)
    low = min(src, tgt)
    best = None
    for pos in range(n + 1):
        order = [hb] * pos + [Fraction(p, q)] + [hb] * (n - pos)
        rates = [Fraction(src)]
        for ratio in order:
            rates.append(rates[-1] * ratio)
        if any(x < low for x in rates):
            continue
        if best is None or rates[pos] < best[0]:
            best = (rates[pos], order, rates)
    _, order, rates = best
    total = 0.0
    nl = low / 2.0
    for i, ratio in enumerate(order):
        rin, rout = int(rates[i]), int(rates[i + 1])
        if ratio == Fraction(p, q):
            lp = math.ceil(Fraction(V1_LP_BASE) * Fraction(min(rin, rout), low) / min(Fraction(1), Fraction(p, q)))
            total += lp * rout / tgt
        else:
            rr = min(rin, rout)
            edge = nl if rr > low else (1.0 - V1_DELTA_BASE) * nl
            k = halfband_k(edge / rr)
            total += ((k + 1) / 2.0 if ratio > 1 else float(k + 1)) * rout / tgt
    return total


# ---------------------------------------------------------------------------------------------------------------------
# Rows
# ---------------------------------------------------------------------------------------------------------------------
def design(src, tgt, mode=0):
    """One plan row: the stage list with every parameter, plus the pair's bookkeeping and cost figures."""
    stages = plan(src, tgt, mode)
    for st in stages:
        st["mac_per_output"] = stage_mac(st)
    dfts = [st for st in stages if st["kind"] in DFT_KINDS]
    polys = [st for st in stages if st["kind"] == POLY]
    v2 = mac_per_output(stages, tgt)
    v1 = v1_mac_per_output(src, tgt)
    r = Fraction(tgt, src)
    return {"src": src, "tgt": tgt, "reduced": "%d/%d" % (r.numerator, r.denominator), "up": tgt > src,
            "stages": stages,
            "dft_taps": dfts[0]["taps"], "dft_block": dfts[0]["block"],
            "dft_block_ms": 1e3 * dfts[0]["block"] / dfts[0]["rate_out"],
            "poly_table_coeffs": polys[0]["taps"] if polys else 0,
            "mac_per_output": v2, "mac_per_output_v1": v1, "cost_ratio_v2_over_v1": v2 / v1}


def all_rows(mode=0):
    return [design(s, t, mode) for (s, t) in PAIRS]


def all_mode_rows():
    return {m: all_rows(m) for m in MODES}


def summary(rows):
    kinds = {}
    for r in rows:
        for st in r["stages"]:
            kinds[st["kind"]] = kinds.get(st["kind"], 0) + 1
    polys = [st for r in rows for st in r["stages"] if st["kind"] == POLY and st["P"] > 1]
    hbs = [st for r in rows for st in r["stages"] if st["kind"] in HALFBAND_KINDS] or [{"Lp": 0}]
    largest = max(rows, key=lambda r: r["poly_table_coeffs"])
    ratios = [r["cost_ratio_v2_over_v1"] for r in rows]
    return {
        "schema": SCHEMA,
        "pairs": len(rows),
        "stage_kinds": {k: kinds.get(k, 0) for k in (DFT_UP2, DFT_LOWPASS, DFT_UPN, POLY, HALFBAND_UP, HALFBAND_DOWN)},
        "pure_decimators": sum(1 for r in rows for st in r["stages"] if st["kind"] == POLY and st["P"] == 1),
        "max_stages": max(len(r["stages"]) for r in rows),
        "dft_taps_range": [min(r["dft_taps"] for r in rows), max(r["dft_taps"] for r in rows)],
        "dft_block_range": [min(r["dft_block"] for r in rows), max(r["dft_block"] for r in rows)],
        "dft_block_ms_range": [min(r["dft_block_ms"] for r in rows), max(r["dft_block_ms"] for r in rows)],
        "poly_lp_range": [min(st["Lp"] for st in polys), max(st["Lp"] for st in polys)],
        "poly_max_p": max(st["P"] for st in polys),
        "halfband_k_range": [min(st["Lp"] for st in hbs), max(st["Lp"] for st in hbs)],
        "largest_poly_table_coeffs": largest["poly_table_coeffs"],
        "largest_poly_table_pair": "%d:%d" % (largest["src"], largest["tgt"]),
        "mac_per_output_range": [min(r["mac_per_output"] for r in rows), max(r["mac_per_output"] for r in rows)],
        "mac_per_output_v1_range": [min(r["mac_per_output_v1"] for r in rows), max(r["mac_per_output_v1"] for r in rows)],
        "cost_ratio_v2_over_v1_range": [min(ratios), max(ratios)],
        "cost_ratio_v2_over_v1_median": sorted(ratios)[len(ratios) // 2],
    }


# ---------------------------------------------------------------------------------------------------------------------
# Emission
# ---------------------------------------------------------------------------------------------------------------------
def render_constants_header():
    """resampler_design_constants.generated.h: the ONE source of every design constant the production TU uses (A, the edges, the
    placement constants, POLY_MIN_RATE_RATIO, the halfband Ah, the kDftUpN rule constants). The C++ rule stays mirrored and
    row-pinned (the rows header, test-only); the constants are written here and nowhere else. The header carries NO harness-derived
    text: nothing measured (the floors, the bench) is quoted in it -- those figures live in the declared-figures header."""
    L = []
    w = L.append
    w("// GENERATED by tools/resampler_filter_design.py --emit -- do not edit by hand.")
    w("// SCHEMA %d: the design constants of the resampler cascade. resampler_cascade.cpp #includes this" % SCHEMA)
    w("// header and writes none of them again; the generator's plan() and the C++ buildStages() are the two spellings of ONE rule, pinned")
    w("// row by row (test/resampler_plan_rows.generated.h, ResamplerPlanRows). Regenerate: python tools/resampler_filter_design.py --emit;")
    w("// check: --check-tables. Doubles are emitted with 17 significant digits (round-trip exact).")
    w("//")
    w("//   kDesignAttenDb         stopband attenuation of the dft stages (dB), A = 250.")
    w("//   kPolyAttenDb           the polyphase prototype's OWN design attenuation (dB): raised above kDesignAttenDb so the poly's far-stopband")
    w("//                          sidelobes lie under the floors the two Engine-own carried cells read.")
    w("//   kHalfbandMarginDb      the halfbands are designed to kDesignAttenDb + this (Kaiser's rule is optimistic for a windowed halfband;")
    w("//                          the margin is -10 (Ah = 240), grounded in the strict floors; see the generator's HALFBAND_MARGIN_DB for the evidence).")
    w("//   kDftPassEdge*          the dft stage's passband edge as a fraction of the pair's lower Nyquist, per mode (APODIZING's 0.90 is a relaxed band).")
    w("//   kDftAttenCapApodizing  the ceiling of the dft stages' attenuation in APODIZING, inside the block kDesignAttenDb asks.")
    w("//   kMinPhase*             the minimum-phase transform's cepstral FFT sizes and its floor (F_hi: M = kMinPhaseFloorBelowStopbandDb under the lowest")
    w("//                          stopband-energy window of the stage's own FFT, on top of the output arithmetic noise, as the factor kMinPhaseFloorBelowStopband = 10^(-M/20);")
    w("//                          kRoundoffUnitSquared is the noise unit; derivations: the generator).")
    w("//   kDftUpN*               the post-dft x2^k stage: used by an up pair of at least kDftUpNMinOctaves octaves,")
    w("//                          a set threshold (3 octaves, trading 10-45 ms of block latency for cost).")
    w("#pragma once")
    w("")
    w("namespace voxmachina::resampler_design {")
    w("")
    w("constexpr int    kDesignSchema = %d;" % SCHEMA)
    w("constexpr double kDesignAttenDb = %.17g;" % DESIGN_ATTEN_DB)
    w("constexpr double kPolyAttenDb = %.17g;" % POLY_ATTEN_DB)
    w("constexpr double kKaiserBetaSlope = %.17g;" % KAISER_BETA_SLOPE)
    w("constexpr double kKaiserBetaOffset = %.17g;" % KAISER_BETA_OFFSET)
    w("constexpr double kKaiserLenOffset = %.17g;" % KAISER_LEN_OFFSET)
    w("constexpr double kKaiserLenSlope = %.17g;" % KAISER_LEN_SLOPE)
    w("constexpr double kHalfbandMarginDb = %.17g;" % HALFBAND_MARGIN_DB)
    w("constexpr double kDftPassEdgeMathematical = %.17g;" % MODE_PASS_EDGE[0])
    w("constexpr double kDftPassEdgeMinimumPhase = %.17g;" % MODE_PASS_EDGE[1])
    w("constexpr double kDftPassEdgeApodizing = %.17g;" % MODE_PASS_EDGE[2])
    w("constexpr double kDftPassEdgeBrickwall = %.17g;" % MODE_PASS_EDGE[3])
    w("constexpr int    kDftBlockFactor = %d;" % DFT_BLOCK_FACTOR)
    w("constexpr int    kDftBlockMin = %d;" % DFT_BLOCK_MIN)
    w("constexpr int    kPolyMinRateRatio = %d;" % POLY_MIN_RATE_RATIO)
    w("constexpr double kPolyImageIntoTransition = %.17g;" % POLY_IMAGE_INTO_TRANSITION)
    w("constexpr double kHalfbandMaxRho = %.17g;" % HALFBAND_MAX_RHO)
    w("constexpr double kDftAttenCapApodizing = %.17g;" % DFT_ATTEN_CAP_APODIZING)
    w("constexpr int    kMinPhaseNfftMultiple = %d;" % MINPHASE_NFFT_MULTIPLE)
    w("constexpr int    kMinPhaseNfftMultipleDft = %d;" % MINPHASE_NFFT_MULTIPLE_DFT)
    w("constexpr int    kMinPhaseNfftMultiplePoly = %d;" % MINPHASE_NFFT_MULTIPLE_POLY)
    w("constexpr int    kMinPhaseNfftMin = %d;" % MINPHASE_NFFT_MIN)
    w("constexpr int    kMinPhaseNfftPolySoftMax = %d;" % MINPHASE_NFFT_POLY_SOFT_MAX)
    w("constexpr double kMinPhaseFloorBelowStopbandDb = %.17g;" % MINPHASE_FLOOR_BELOW_STOPBAND_DB)
    w("constexpr double kMinPhaseFloorBelowStopband = %.17g;  // 10^(-kMinPhaseFloorBelowStopbandDb / 20), resampler_trig::exp's bits" % MINPHASE_FLOOR_BELOW_STOPBAND)
    w("constexpr double kRoundoffUnitSquared = %.17g;  // u^2, u = 2^-53: the arithmetic-noise unit of the floor's outNoise" % ROUNDOFF_UNIT_SQUARED)
    w("constexpr double kNepersPerDb = %.17g;  // ln(10) / 20" % NEPERS_PER_DB)
    w("constexpr int    kDftUpNMinOctaves = %d;" % DFT_UPN_MIN_OCTAVES)
    w("constexpr double kDftUpNPassEdge = %.17g;" % DFT_UPN_PASS_EDGE)
    w("constexpr int    kDftInputFftMin = %d;" % DFT_INPUT_FFT_MIN)
    w("constexpr double kAudioEdge = %.17g;  // 20000 / 22050 (pairs.py)" % AUDIO_EDGE)
    w("")
    w("}  // namespace voxmachina::resampler_design")
    return "\n".join(L) + "\n"


def declared_figures():
    """{(src, tgt): [(rip_db, f3_hz, ph_deg) for mode 0..3]} from the FINAL Engine's record (baseline/declared_figures.json, struck by the C++ readers that judge the Engine: run_strict.py floorfreeze, folded by
    strict_floors.py), the figures as tools/resampler_bench/metrics.py defines them: RIP = the largest |gain| (dB) of the passband tones up to the audio edge, F3 = the interpolated -3 dB point (Hz) of the
    dense top-octave grid, PH = the largest phase non-linearity deviation (degrees) over the impulse-response offsets. Modes 0..3 are E0..E3. Raises DeclaredStale when the record's engine stamp is not the current
    Engine's hash (strict_iplusp.engine_fnv, which excludes the declared-figures header itself): a figure served to the user must be the one the shipped Engine measures."""
    if not os.path.exists(DECLARED_JSON):
        raise DeclaredStale("baseline/declared_figures.json is absent")
    with open(DECLARED_JSON, "r", encoding="utf-8") as f:
        doc = json.load(f)
    import strict_iplusp
    from config import Paths
    cur = strict_iplusp.engine_fnv(Paths())
    if doc.get("engine_fnv1a64") != cur:
        raise DeclaredStale("baseline/declared_figures.json is stamped with engine hash %r, the current Engine's is %r" % (doc.get("engine_fnv1a64"), cur))
    out = {}
    for row in doc["pairs"]:
        figs = []
        for m in MODES:
            e = row["E%d" % m]
            figs.append(tuple(None if e.get(k) is None else float(e[k]) for k in ("RIP", "F3", "PH")))
        out[(row["src"], row["tgt"])] = figs
    keys = set(PAIRS)
    missing = [p for p in PAIRS if p not in out]
    extra = [p for p in out if p not in keys]
    if missing or extra:
        raise RuntimeError("declared_figures.json pairs differ from S: %d missing, %d extra" % (len(missing), len(extra)))
    return out


def render_declared_figures_header():
    """resampler_declared_figures.generated.h: the per-(pair of S, mode) DECLARED figures -- the measured passband ripple, -3 dB point and
    phase deviation that the amended L1 says MINIMUM_PHASE and APODIZING DECLARE (and that the other two modes publish beside their
    held bands). Static data (272 pairs x 4 modes x 3 doubles + the pair keys), outside every working-set and build-peak sum.
    resampler_cascade.cpp #includes it; describe() reports a pair's figures; a pair outside S has none (NaN)."""
    fig = declared_figures()
    L = []
    w = L.append
    w("// GENERATED by tools/resampler_filter_design.py --emit -- do not edit by hand.")
    w("// SCHEMA %d: the DECLARED figures of the resampler cascade, per (pair of S, mode), from the harness" % SCHEMA)
    w("// record (tools/resampler_bench/baseline/declared_figures.json, struck from the final Engine and stamped with its hash), as tools/resampler_bench/metrics.py defines them, measured on the")
    w("// resampler's double output:")
    w("//   rippleDb   RIP: the largest |gain| (dB) of the passband tones up to the audio edge (20 kHz at a 44.1 kHz lower rate, scaled to")
    w("//              the pair's lower Nyquist); 0 is flat;")
    w("//   minus3dBHz F3: the -3 dB point (Hz), interpolated on the dense grid of the top octave;")
    w("//   phaseDeg   PH: the largest deviation (degrees) of the phase from its least-squares straight line over 20 Hz .. 0.9 of the lower")
    w("//              Nyquist, the largest over the impulse-response offsets (~0 in the linear-phase modes; the minimum-phase modes' declared figure).")
    w("// Mode index 0..3 = MATHEMATICAL, MINIMUM_PHASE, APODIZING, BRICKWALL (the baseline's E0..E3). A figure the baseline lacks is")
    w("// kUnmeasured (NaN). Rows are in the order of tools/resampler_bench/pairs.py PAIRS (src-major). Regenerate: python")
    w("// tools/resampler_filter_design.py --emit; check: --check-tables (byte-exact). Static data: %d bytes of figures + keys, NOT part of" % (len(PAIRS) * (8 + 4 * 3 * 8)))
    w("// any working-set or build-peak figure. Doubles are emitted with 17 significant digits (round-trip exact).")
    w("#pragma once")
    w("")
    w("namespace voxmachina::resampler_declared {")
    w("")
    w('constexpr double kUnmeasured = __builtin_nan("");')
    w("constexpr int    kModeCount = %d;" % len(MODES))
    w("constexpr int    kPairCount = %d;" % len(PAIRS))
    w("")
    w("struct Figures {")
    w("    double rippleDb;     // RIP")
    w("    double minus3dBHz;   // F3")
    w("    double phaseDeg;     // PH")
    w("};")
    w("")
    w("struct PairFigures {")
    w("    int src;")
    w("    int tgt;")
    w("    Figures mode[kModeCount];")
    w("};")
    w("")

    def num(v):
        return "kUnmeasured" if v is None else "%.17g" % v

    w("constexpr PairFigures kDeclared[kPairCount] = {")
    for (sr, tg) in PAIRS:
        w("    {%d, %d, {" % (sr, tg))
        for m, (rip, f3, ph) in enumerate(fig[(sr, tg)]):
            w("        {%s, %s, %s}%s" % (num(rip), num(f3), num(ph), "," if m + 1 < len(MODES) else "}},"))
    w("};")
    w("")
    w("}  // namespace voxmachina::resampler_declared")
    return "\n".join(L) + "\n"


def render_header(mode_rows, required_db):
    """test/resampler_plan_rows.generated.h: the oracle's rows of EVERY mode (test-only; the production TU includes none of it)."""
    rows0 = mode_rows[0]
    s = summary(rows0)
    req_max = max(required_db.items(), key=lambda kv: kv[1])
    lines = []
    w = lines.append
    w("// GENERATED by tools/resampler_filter_design.py --emit -- do not edit by hand.")
    w("// SCHEMA v%d: the plan row of every ordered pair of S (%d pairs) in EVERY mode, derived by the" % (SCHEMA, s["pairs"]))
    w("// oracle. The C++ closed-form rule must reproduce every row (ResamplerPlanRows). TEST-ONLY: the production translation units read")
    w("// resampler_design_constants.generated.h (the constants' one source), never this file. Regenerate: python")
    w("// tools/resampler_filter_design.py --emit; check: --check-tables. No coefficient table lives here.")
    w("//")
    w("// The minimum-phase transform sets its floor F_hi from the stage's own stopband energy read off the Engine's FFT, which has no twin here, so the rows pin its INPUTS:")
    w("// `stopEdge` (the stage design's stopband edge in cycles per sample of the prototype's rate), `aliasWidth` (the audio band's two-sided width 2 fa / Rp, the stopband")
    w("// window of the floor; 0 for a pure decimator) and `outNoise` (the pair's and mode's arithmetic noise at the cascade output, relative to full scale, the same on every stage).")
    w("// The poly image placement is 0.50 by the written rule; the six E2 kDftUpN stages sit at the cap.")
    w("//")
    w("// Columns attenDb / capped / minPhaseNfft: the block-bounded attenuation, and the Python twin of resampler_cascade.cpp minPhaseNfftOf; the poly is flat to")
    w("// min(edge, kAudioEdge) with no roll-off; Ah 240.")
    w("//")
    w("// MODES. Rows for ALL FOUR modes (kPlanRowsByMode[mode][pair]; kPlanRows is mode 0's, kept for the callers that read one mode); MATHEMATICAL and MINIMUM_PHASE")
    w("// share the 0.96 pass edge, APODIZING is 0.90, BRICKWALL 0.98. The kDftUpN stage (5) is the post-dft x2^k interpolator that replaces the k halfbands of an up")
    w("// pair of at least kDftUpNMinOctaves octaves. PlanStage.engine says which engine runs the stage (the minimum-phase modes run the halfbands on the DENSE")
    w("// polyphase engine: a minimum-phase halfband has no symmetry). The poly prototype is designed at kPolyAttenDb, the dft stages at kDesignAttenDb.")
    w("//")
    w("// ROW FORMAT. PlanRow{src, tgt, stageCount, stage[]}: the stages run in array order, stage[0].rateIn == src,")
    w("// stage[stageCount-1].rateOut == tgt, each rateOut == rateIn * p / q exactly. PlanStage{kind, p, q, rateIn, rateOut, lp, cut,")
    w("// beta, taps, block, engine, attenDb, capped, stopEdge, aliasWidth, outNoise, minPhaseNfft}:")
    w("//   kDftUp2 / kDftLowpass  the sharp stage (L = 2 or 1), passband flat to the mode's edge x nl, stopband from nl; Kaiser at A; taps odd;")
    w("//                  block = kDftBlockFactor x the next power of two >= taps, at least kDftBlockMin; cut = (1 + edge) nl / rateIn")
    w("//                  (the sinc argument is pi * cut * x / p); the taps sum to p. lp = 0.")
    w("//   kDftUpN        the post stage (p = 2^k, q = 1, rateOut == tgt): flat to kDftUpNPassEdge x nl, stopband from rateIn - nl, Kaiser")
    w("//                  at A; cut = (kDftUpNPassEdge nl + rateIn - nl) / rateIn (= 1: the stage's input Nyquist is its -6 dB point); the")
    w("//                  taps sum to p; block = max(kDftInputFftMin x p, kDftBlockFactor x the next power of two >= taps). lp = 0.")
    w("//   kPoly          the exact p/q polyphase; lp = taps per phase, taps = lp * p; Kaiser at kPolyAttenDb, flat to min(the mode's edge,")
    w("//                  kAudioEdge) x nl, stopband by the image rule; p == 1 is a PURE DECIMATOR (lp 1, taps 1, cut 0, beta 0).")
    w("//   kHalfbandUp / kHalfbandDown  the Kaiser halfband (odd offsets 1 .. 2K+1, length 4K+3), lp = K, at kDesignAttenDb + kHalfbandMarginDb.")
    w("//   engine         0 symmetric halfband, 1 dense polyphase, 2 overlap-save FFT, 3 pure decimator (resampler_cascade.h EngineKind).")
    w("// PLACEMENT. Up (tgt > src): kDftUp2 at src; tgt / (2 src) split as poly x 2^k (k the largest with tgt / 2^k integral and >= 2")
    w("// min(src, tgt)); then k halfbands, or ONE kDftUpN of p = 2^k when k >= kDftUpNMinOctaves. Down: halfbands while rateIn / 2 >= 2")
    w("// min(src, tgt); kDftLowpass if rateIn >= kPolyMinRateRatio min(src, tgt) else kDftUp2; the poly to tgt.")
    w("// The floors ask at most %.1f dB of S (%d -> %d)." % (req_max[1], req_max[0][0], req_max[0][1]))
    w("#pragma once")
    w("")
    w("#include <cstddef>")
    w("")
    w('#include "../resampler_design_constants.generated.h"')
    w("")
    w("namespace voxmachina::resampler_plan {")
    w("")
    w("enum StageKind : int { kHalfbandUp = 0, kHalfbandDown = 1, kPoly = 2, kDftLowpass = 3, kDftUp2 = 4, kDftUpN = 5 };")
    w("")
    w("constexpr int    kPlanSchema = %d;" % SCHEMA)
    w("constexpr int    kPairCount = %d;" % s["pairs"])
    w("constexpr int    kModeCount = %d;" % len(MODES))
    w("constexpr int    kMaxStages = %d;" % max(s_["max_stages"] for s_ in (summary(mode_rows[m]) for m in MODES)))
    w("// the design constants, from their one source")
    for nm in ("kDesignAttenDb", "kPolyAttenDb", "kDftPassEdgeMathematical", "kDftPassEdgeMinimumPhase", "kDftPassEdgeApodizing",
               "kDftPassEdgeBrickwall", "kPolyImageIntoTransition", "kDftAttenCapApodizing", "kDftBlockFactor",
               "kDftBlockMin", "kPolyMinRateRatio", "kHalfbandMaxRho", "kHalfbandMarginDb", "kDftUpNMinOctaves", "kDftUpNPassEdge",
               "kDftInputFftMin", "kAudioEdge"):
        w("using resampler_design::%s;" % nm)
    w("constexpr double kDftPassEdge = kDftPassEdgeMathematical;  // mode 0's edge (the name SCHEMA 4's tests read)")
    w("")
    w("struct PlanStage {")
    w("    StageKind kind;")
    w("    int p;")
    w("    int q;")
    w("    int rateIn;")
    w("    int rateOut;")
    w("    int lp;        // kPoly: taps per phase; halfbands: K; dft stages: 0")
    w("    double cut;    // fraction of the stage's lower Nyquist (see ROW FORMAT)")
    w("    double beta;")
    w("    int taps;      // kPoly: lp * p (the table); halfbands: 4K + 3; dft stages: the FIR length (odd)")
    w("    int block;     // dft stages: the FFT length; 0 elsewhere")
    w("    int engine;    // 0 symmetric halfband, 1 dense polyphase, 2 overlap-save, 3 pure decimator")
    w("    double attenDb;   // dft stages: the Kaiser design attenuation (continuous in APODIZING); 0 elsewhere")
    w("    bool capped;      // dft stages: the BLOCK limits the attenuation (attenDb < kDftAttenCapApodizing)")
    w("    double stopEdge;        // where the stage design's stopband starts, cycles per sample of the prototype's rate (every mode; 0 for a pure decimator)")
    w("    double aliasWidth;      // the floor's stopband window 2 fa / Rp, cycles per sample of the prototype's rate (every mode; 0 for a pure decimator)")
    w("    double outNoise;        // the arithmetic noise L_out at the cascade output, relative to full scale (every mode; the same on every stage of the row)")
    w("    int minPhaseNfft;       // the minimum-phase transform's FFT size (modes 1 and 2; 0 elsewhere and for a pure decimator)")
    w("};")
    w("")
    w("struct PlanRow {")
    w("    int src;")
    w("    int tgt;")
    w("    int stageCount;")
    w("    PlanStage stage[kMaxStages];")
    w("};")
    w("")
    w("// Rows in the order of tools/resampler_bench/pairs.py PAIRS (src-major). Comment: the reduced ratio, the dft stage's taps and")
    w("// block, the poly stage (or 'pure' for the decimator), and the modelled MAC-equivalents per output sample (against the first design's figure).")
    for mode in MODES:
        w("constexpr PlanRow kPlanRowsMode%d[kPairCount] = {  // mode %d: pass edge %g%s" % (mode, mode, MODE_PASS_EDGE[mode], ", minimum phase" if MODE_MIN_PHASE[mode] else ""))
        for r in mode_rows[mode]:
            polys = [st for st in r["stages"] if st["kind"] == POLY]
            if not polys:
                ptxt = "no poly"
            elif polys[0]["P"] == 1:
                ptxt = "pure 1/%d" % polys[0]["Q"]
            else:
                ptxt = "poly %d/%d Lp %d" % (polys[0]["P"], polys[0]["Q"], polys[0]["Lp"])
            w("    {%d, %d, %d, {  // %s; dft %d @ %d; %s; %.1f MAC/out" % (
                r["src"], r["tgt"], len(r["stages"]), r["reduced"], r["dft_taps"], r["dft_block"], ptxt, r["mac_per_output"]))
            for i, st in enumerate(r["stages"]):
                w("        {%s, %d, %d, %d, %d, %d, %.17g, %.17g, %d, %d, %d, %.17g, %s, %.17g, %.17g, %.17g, %d}%s" % (
                    KIND_ENUM[st["kind"]], st["P"], st["Q"], st["rate_in"], st["rate_out"], st["Lp"], st["cut"], st["beta"],
                    st["taps"], st["block"], st["engine"], st["atten"], "true" if st["capped"] else "false", st["stop_edge"], st["alias_width"], st["out_noise"], st["mp_nfft"],
                    "," if i + 1 < len(r["stages"]) else "}},"))
        w("};")
        w("")
    w("constexpr const PlanRow* kPlanRowsByMode[kModeCount] = {kPlanRowsMode0, kPlanRowsMode1, kPlanRowsMode2, kPlanRowsMode3};")
    w("constexpr const PlanRow (&kPlanRows)[kPairCount] = kPlanRowsMode0;  // mode 0's rows (the SCHEMA 4 name)")
    w("")
    for mode in MODES:
        sm = summary(mode_rows[mode])
        w("// mode %d summary: stages %s; %d pure decimators; dft taps %d..%d, block %d..%d; poly Lp %d..%d, largest table %d (%s); halfband K %d..%d;" % (
            mode, ", ".join("%s %d" % kv for kv in sm["stage_kinds"].items()), sm["pure_decimators"], sm["dft_taps_range"][0],
            sm["dft_taps_range"][1], sm["dft_block_range"][0], sm["dft_block_range"][1], sm["poly_lp_range"][0], sm["poly_lp_range"][1],
            sm["largest_poly_table_coeffs"], sm["largest_poly_table_pair"], sm["halfband_k_range"][0], sm["halfband_k_range"][1]))
    w("")
    w("}  // namespace voxmachina::resampler_plan")
    return "\n".join(lines) + "\n"


def render_json(mode_rows, required_db):
    rows = mode_rows[0]
    req_max = max(required_db.items(), key=lambda kv: kv[1])
    doc = {
        "generator": "tools/resampler_filter_design.py --emit",
        "schema": SCHEMA,
        "design": {
            "design_atten_db": DESIGN_ATTEN_DB, "beta": BETA, "poly_atten_db": POLY_ATTEN_DB, "poly_beta": POLY_BETA,
            "dft_pass_edge": DFT_PASS_EDGE, "mode_pass_edge": {str(m): MODE_PASS_EDGE[m] for m in MODES},
            "mode_min_phase": {str(m): MODE_MIN_PHASE[m] for m in MODES},
            "dft_upn_min_octaves": DFT_UPN_MIN_OCTAVES, "dft_upn_pass_edge": DFT_UPN_PASS_EDGE, "dft_input_fft_min": DFT_INPUT_FFT_MIN, "poly_image_into_transition": POLY_IMAGE_INTO_TRANSITION,
            "dft_atten_cap_apodizing": DFT_ATTEN_CAP_APODIZING, "mode_capped": {str(m): MODE_CAPPED[m] for m in MODES},
            "minphase_floor_below_stopband_db": MINPHASE_FLOOR_BELOW_STOPBAND_DB, "minphase_floor_below_stopband": MINPHASE_FLOOR_BELOW_STOPBAND, "roundoff_unit_squared": ROUNDOFF_UNIT_SQUARED,
            "minphase_nfft": {"multiple": MINPHASE_NFFT_MULTIPLE, "multiple_dft": MINPHASE_NFFT_MULTIPLE_DFT,
                              "multiple_poly": MINPHASE_NFFT_MULTIPLE_POLY, "min": MINPHASE_NFFT_MIN, "poly_soft_max": MINPHASE_NFFT_POLY_SOFT_MAX},
            "nepers_per_db": NEPERS_PER_DB,
            "dft_block_factor": DFT_BLOCK_FACTOR, "dft_block_min": DFT_BLOCK_MIN,
            "poly_min_rate_ratio": POLY_MIN_RATE_RATIO, "halfband_max_rho": HALFBAND_MAX_RHO,
            "halfband_margin_db": HALFBAND_MARGIN_DB, "halfband_atten_db": HALFBAND_ATTEN_DB, "halfband_beta": HALFBAND_BETA,
            "audio_edge": AUDIO_EDGE,
            "floors_required_db_max": req_max[1], "floors_required_db_max_pair": "%d:%d" % req_max[0],
            "rules": {
                "shape": "v2: one FFT overlap-save sharp lowpass stage (dft_up2 at the low rate upward; "
                         "dft_lowpass or dft_up2 after the h12 halfbands downward), then the exact P/Q polyphase with a "
                         "short prototype at the oversampled rate, octave steps as h12-class halfbands",
                "dft_stage": "Kaiser at A: passband flat to dft_pass_edge x nl, stopband from nl (the pair's lower Nyquist); "
                             "taps odd; block = dft_block_factor x next power of two >= taps, min dft_block_min; R3 (APODIZING): "
                             "A up to dft_atten_cap_apodizing inside the block A asks, else the attenuation Kaiser grants length B - 1",
                "poly_stage": "Lp = ceil(N / P), N = Kaiser's length at A_p for the design transition W / (P rateIn) cycles "
                              "per prototype sample, W = Fs - Pe Hz, Fs = rateIn - g nl, g = "
                              "dft_pass_edge + poly_image_into_transition (1 - dft_pass_edge) (the poly's first image may fall "
                              "poly_image_into_transition of the way into the dft stage's transition band), Pe = "
                              "min(dft_pass_edge, audio_edge) x nl (flat; no roll-off allowance); -6 dB at the "
                              "transition's centre Fs - W / 2; P = 1 is a pure decimator with no filter",
                "halfband": "Kaiser halfband at A + halfband_margin_db, K from rho = nl / (its low rate); used only where "
                            "rho <= halfband_max_rho (the h12 class: its low rate >= 2 min(src, tgt))",
                "f_rs_t": "the dyadic step at the carried band's rate is the dft stage (x2 at src upward; L = 1 then the "
                          "pure decimator downward), never a halfband; no generic 2/1 kind is emitted",
                "placement_up": "dft_up2 at src; then poly x 2^k with k the largest k >= 1 such that tgt / 2^k is integral "
                                "and >= 2 min(src, tgt) (every post octave h12-class), else 0; the poly omitted at 1/1",
                "placement_down": "halfband_down while rateIn / 2 >= 2 min(src, tgt); then dft_lowpass where rateIn >= "
                                  "poly_min_rate_ratio x min(src, tgt), else dft_up2; then the poly to tgt",
                "ordering": "no stage boundary rate below min(src, tgt); the poly runs at the lowest lawful rates "
                            "(the lowest-rational-input-rate ordering)",
                "img_ali_geometry": "where the pair's lower Nyquist <= 12 kHz the bench reads the IMG mirror and the ALI / "
                                    "ALIT sweep tones on a 4x longer analysis segment (metrics.py LONG_SEGMENT_*): at the "
                                    "standard segment the +-16-bin mirror window overlaps the top tone itself and reads "
                                    "its leakage, not the image; every other cell keeps its geometry; the dft stopband "
                                    "begins AT nl (a measurement defect is cured in the measurement)",
                "cost_model": "per stage-output sample: dft (B log2 B + 2B) / (B - N + 1); poly Lp (0 for the pure "
                              "decimator); halfband_up (K + 1) / 2; halfband_down K + 1; per pair the sum weighted by "
                              "each stage's output rate over tgt; v1 derived alongside for the ratio",
            },
            "posed_under_F_RS_B": {
                "status": "chosen",
                "design_atten_db": "A = 250 (v2 had 200 = the floors' largest requirement, "
                                   "%.2f dB at %d:%d, rounded up to 10 dB); one figure for pairs in S or out"
                                   % (req_max[1], req_max[0][0], req_max[0][1]),
                "dft_pass_edge": "0.96 nl (transition 0.04 nl: 20 %% narrower than a 0.05 nl transition, at 75 dB more attenuation). "
                                 "At A = 250 the dft FIR is 1687..3099 taps: the block is 8192 where N <= 2048 (93 ms at "
                                 "44.1 -> 48) and 16384 where N > 2048 (63 pairs, 42 new at A = 250). Lever: dft_block_factor 2 keeps "
                                 "8192 up to N = 4096 for +16 %% on the dft stage's MACs",
                "poly_min_rate_ratio": "2 (the poly's transition about one Nyquist of its input rate; Lp <= 34 at A = 250). A "
                                       "threshold of 1.5 would drop the dft_up2 on the nine down pairs with src/tgt in [1.5, 2) "
                                       "for 10..25 %% fewer MACs and half their dft block (measured at A = 200, not "
                                       "re-measured); not taken",
                "post_octaves": "an up pair of at least dft_upn_min_octaves octaves runs ONE post-dft x2^k stage (kDftUpN) in "
                                "place of its halfbands (the >= 16x family, 33 pairs of S); the host cost model "
                                "(ns per MAC: halfband loop %.3f, FFT %.3f, measured) prefers it from k = 1; the threshold k >= 3 is "
                                "chosen (10-45 ms of block latency traded for cost on the >= 8x family only), not derived" % (
                                    COST_NS_PER_MAC_HALFBAND, COST_NS_PER_MAC_FFT),
                "halfband_margin_db": "halfbands designed at A + halfband_margin_db = 240 dB (the margin is -10; --verify measures each K at its rho)",
                "halfband_max_rho": "1/4: the h12 class (K 7..14); a halfband with rho in (1/4, 1/2) is lawful but costs K "
                                    "up to 87 at the knife-edge, so the poly's output is placed at >= 2 min(src, tgt) instead",
            },
        },
        "pairs": rows,
        "modes": {str(m): mode_rows[m] for m in MODES if m != 0},
        "summary": summary(rows),
    }
    return json.dumps(doc, indent=1) + "\n"


def write_text(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)


def check_text(path, text):
    """True when the file at `path` equals `text` byte for byte after CRLF -> LF normalisation (the dsd_filter_design
    precedent: git autocrlf checkouts). On a mismatch the first differing line is printed."""
    if not os.path.exists(path):
        print("tables check FAILED: %s is absent" % path)
        return False
    with open(path, "rb") as f:
        have = f.read().replace(b"\r\n", b"\n")
    want = text.encode("utf-8")
    if have == want:
        return True
    hl, wl = have.split(b"\n"), want.split(b"\n")
    for i in range(max(len(hl), len(wl))):
        a = hl[i] if i < len(hl) else b"<end of file>"
        b = wl[i] if i < len(wl) else b"<end of file>"
        if a != b:
            print("tables check FAILED at %s line %d:\n  file:      %s\n  generated: %s"
                  % (path, i + 1, a.decode("utf-8", "replace")[:200], b.decode("utf-8", "replace")[:200]))
            break
    return False


def worked_check(rows):
    """The worked decompositions of the eight bench pairs (the planner's transcription, with the rules' own placement),
    asserted exactly, plus the structural invariants of every row."""
    by = {(r["src"], r["tgt"]): [(st["kind"], st["P"], st["Q"]) for st in r["stages"]] for r in rows}
    up, down = (HALFBAND_UP, 2, 1), (HALFBAND_DOWN, 1, 2)
    post = lambda k: [(DFT_UPN, 2 ** k, 1)] if k >= DFT_UPN_MIN_OCTAVES else [up] * k
    worked = {
        (44100, 48000): [(DFT_UP2, 2, 1), (POLY, 80, 147)],
        (48000, 44100): [(DFT_UP2, 2, 1), (POLY, 147, 320)],
        (96000, 44100): [(DFT_LOWPASS, 1, 1), (POLY, 147, 320)],
        (768000, 44100): [down, down, down, (DFT_LOWPASS, 1, 1), (POLY, 147, 320)],
        (11025, 768000): [(DFT_UP2, 2, 1), (POLY, 160, 147)] + post(5),
        (8000, 705600): [(DFT_UP2, 2, 1), (POLY, 441, 320)] + post(5),
        (44100, 705600): [(DFT_UP2, 2, 1)] + post(3),
        (8000, 44100): [(DFT_UP2, 2, 1), (POLY, 441, 320), up],
        (44100, 176400): [(DFT_UP2, 2, 1), up],
        (32000, 22050): [(DFT_UP2, 2, 1), (POLY, 441, 1280)],
        (11025, 16000): [(DFT_UP2, 2, 1), (POLY, 320, 441)],
        (88200, 44100): [(DFT_LOWPASS, 1, 1), (POLY, 1, 2)],
        (44100, 88200): [(DFT_UP2, 2, 1)],
    }
    for pair, want in worked.items():
        if by[pair] != want:
            raise AssertionError("worked decomposition %s: got %s, want %s" % (pair, by[pair], want))
    for r in rows:
        low = min(r["src"], r["tgt"])
        rate = Fraction(r["src"])
        dfts = 0
        for st in r["stages"]:
            assert st["rate_in"] == rate, (r["src"], r["tgt"])
            rate = rate * Fraction(st["P"], st["Q"])
            assert rate == st["rate_out"] and rate.denominator == 1, (r["src"], r["tgt"])
            if min(st["rate_in"], st["rate_out"]) < low:
                raise AssertionError("%d -> %d: an intermediate rate below the pair's lower rate" % (r["src"], r["tgt"]))
            if st["kind"] in DFT_KINDS:
                dfts += 1
            if st["kind"] in HALFBAND_KINDS and st["cut"] / 2.0 > HALFBAND_MAX_RHO + 1e-12:
                raise AssertionError("%d -> %d: a halfband outside the h12 class" % (r["src"], r["tgt"]))
        assert rate == r["tgt"] and dfts in (1, 2), (r["src"], r["tgt"])
        if sum(1 for st in r["stages"] if st["kind"] == POLY) > 1:
            raise AssertionError("%d -> %d: more than one poly stage" % (r["src"], r["tgt"]))


def chain_text(r):
    parts = []
    for st in r["stages"]:
        if st["kind"] in DFT_KINDS:
            parts.append("%s %d@%d" % (st["kind"], st["taps"], st["block"]))
        elif st["kind"] == POLY:
            parts.append("pure 1/%d" % st["Q"] if st["P"] == 1 else "poly %d/%d Lp%d" % (st["P"], st["Q"], st["Lp"]))
        else:
            parts.append("%s K%d" % ("hb_up" if st["kind"] == HALFBAND_UP else "hb_dn", st["Lp"]))
    return " -> ".join(parts)


def report(rows, required_db):
    s = summary(rows)
    req_max = max(required_db.items(), key=lambda kv: kv[1])
    print("Design (schema %d): A = %.0f dB (floors ask %.2f dB at %d -> %d), beta = %.5f, dft pass edge %.3f nl, block %dx pow2 (min %d),"
          % (SCHEMA, DESIGN_ATTEN_DB, req_max[1], req_max[0][0], req_max[0][1], BETA, DFT_PASS_EDGE, DFT_BLOCK_FACTOR, DFT_BLOCK_MIN))
    print("        poly input >= %d x min(src, tgt); halfbands at rho <= %.2f, A + %.0f dB." % (POLY_MIN_RATE_RATIO, HALFBAND_MAX_RHO, HALFBAND_MARGIN_DB))
    print(json.dumps(s, indent=1))
    kmin, wins = derive_upn_min_octaves()
    print("kDftUpN: the host cost model prefers it from k = %d (wins per k: %s); the rule's threshold k >= %d is RULED, not derived."
          % (kmin, wins, DFT_UPN_MIN_OCTAVES))
    by = {(r["src"], r["tgt"]): r for r in rows}
    print("The fourteen pairs:")
    print("  pair               chain                                                              dft ms   MAC/out v2    v1    v2/v1")
    for pair in FOURTEEN:
        r = by[pair]
        print("  %6d -> %6d  %-70s %6.1f  %8.1f  %6.1f  %.3f" % (r["src"], r["tgt"], chain_text(r), r["dft_block_ms"],
                                                                  r["mac_per_output"], r["mac_per_output_v1"],
                                                                  r["cost_ratio_v2_over_v1"]))
    print("Costliest v2 pairs (MAC/out), top 5:")
    for r in sorted(rows, key=lambda r: -r["mac_per_output"])[:5]:
        print("  %6d -> %6d  %-70s %8.1f (v1 %.1f)" % (r["src"], r["tgt"], chain_text(r), r["mac_per_output"], r["mac_per_output_v1"]))
    print("Largest dft block latency, top 5:")
    for r in sorted(rows, key=lambda r: -r["dft_block_ms"])[:5]:
        print("  %6d -> %6d  %-70s %6.1f ms" % (r["src"], r["tgt"], chain_text(r), r["dft_block_ms"]))


# ---------------------------------------------------------------------------------------------------------------------
# Prototypes (numpy) -- shared by --verify and --predict
# ---------------------------------------------------------------------------------------------------------------------
def kaiser_sinc(n, cut, over, beta, gain):
    """A Kaiser-windowed sinc of n taps: the sinc argument pi * cut * x / over (the act-1 row convention), normalised to
    sum `gain`."""
    import numpy as np
    c = (n - 1) / 2.0
    x = np.arange(n, dtype=float) - c
    arg = math.pi * cut * x / over
    sinc = np.where(np.abs(arg) < 1e-300, 1.0, np.sin(arg) / np.where(np.abs(arg) < 1e-300, 1.0, arg))
    win = np.i0(beta * np.sqrt(np.maximum(0.0, 1.0 - (x / c) ** 2))) / np.i0(beta) if n > 1 else np.ones(1)
    h = sinc * win
    return h * (gain / h.sum())


def stage_taps(st):
    """(h, rate_of_h): the stage's full FIR at the rate it runs at, with the gain the stage applies."""
    import numpy as np
    if st["kind"] in DFT_KINDS:
        return kaiser_sinc(st["taps"], st["cut"], st["P"], st["beta"], float(st["P"])), st["rate_out"]
    if st["kind"] == POLY:
        if st["P"] == 1:
            return np.ones(1), st["rate_in"]
        # the AS-BUILT prototype is ODD (resampler_cascade.cpp protoLength): an even lp * p loses its last tap, so the Kaiser-sinc is built
        # at lp * p - 1 taps about an INTEGRAL centre and the dropped tap is a zero pad (designTaps restores it to length `taps`). Modelling the
        # even length (a half-sample centre) would design a different filter.
        n = st["taps"] if st["taps"] & 1 else st["taps"] - 1
        h = kaiser_sinc(n, st["cut"], max(st["P"], st["Q"]), st["beta"], float(st["P"]))
        if n != st["taps"]:
            h = np.append(h, 0.0)
        return h, st["P"] * st["rate_in"]
    c = halfband_taps(st["Lp"], st["beta"])
    k = st["Lp"]
    h = np.zeros(4 * k + 3)
    h[2 * k + 1] = 1.0
    for j, cj in enumerate(c):
        h[2 * k + 1 + (2 * j + 1)] = cj
        h[2 * k + 1 - (2 * j + 1)] = cj
    hi = max(st["rate_in"], st["rate_out"])
    return (h if st["kind"] == HALFBAND_UP else h * 0.5), hi


def stage_magnitude(st):
    """A callable |H(f Hz)| of the stage (unity in its passband), periodic in the rate the filter runs at."""
    import numpy as np
    h, rate = stage_taps(st)
    if st["kind"] in HALFBAND_KINDS:
        c = halfband_taps(st["Lp"], st["beta"])

        def mag(f):
            ff = np.abs(f - rate * np.round(f / rate))
            return halfband_response(c, ff / rate)
        return mag
    if st["kind"] == POLY and st["P"] == 1:
        return lambda f: np.ones_like(np.asarray(f, dtype=float))
    nfft = 1 << 20
    while nfft < 8 * h.size:
        nfft <<= 1
    spec = np.abs(np.fft.rfft(h, nfft)) / h.sum()
    bins = np.arange(spec.size) * (rate / nfft)

    def mag(f):
        ff = np.abs(f - rate * np.round(f / rate))
        return np.interp(ff, bins, spec)
    return mag


def fold_to(f, rate):
    """f folded into [0, rate / 2] (the frequency a component at f appears at when sampled at `rate`)."""
    import numpy as np
    return np.abs(f - rate * np.round(f / rate))


def composite_up(stages, fns, f):
    """The CORRECT composite magnitude of an UP cascade at output frequencies f (the product-at-f model HID halfband images on
    pairs with a rational poly in front, because it multiplied the poly's response at f although the image at f is created by the
    LATER stage's zero-stuffing: upstream of that stage the component sits at f folded to the stage's INPUT rate, where the poly
    and the dft stage see the baseband tone, not the image). The tail-product measure: walk the stages BACKWARD; the last stage sees
    f; the stage before it sees f folded to the last stage's input rate; and so on. For an all-integer chain this is exactly the
    noble-identity product; with a rational stage it is the main-path product, each stage at the frequency its own output carries."""
    import numpy as np
    g = np.ones_like(f)
    fi = f.copy()
    for st, fn in zip(reversed(stages), reversed(fns)):
        g = g * fn(fi)
        fi = fold_to(fi, st["rate_in"])
    return g


def verify(rows, pairs=None):
    """Analytic composite response of every pair's stage list against the VHQ figures of the baseline: passband
    ripple to the audio edge, gain at CAR / RIPX, F3, images (upward, by the tail-product measure composite_up) or alias
    (downward, forward folding) along the main path, and each halfband's measured margins. Letters by the bench's own verdict
    rule. A preview of L1, not the measurement. `rows` are one mode's (all_rows(mode))."""
    import numpy as np
    from metrics import verdict
    q = json.load(open(QUALITY_JSON, encoding="utf-8"))
    vhq = {(x["src"], x["tgt"]): x["figs"]["VHQ"] for x in q["pairs"]}
    sel = [r for r in rows if pairs is None or (r["src"], r["tgt"]) in pairs]
    hb_cache, mags = {}, {}
    inferior = []
    worst = {"ripple": 0.0, "stop": 1e9}
    print("pair             ripple<=0.907nl  CAR@0.975  RIPX@0.987  F3/nl   stop/alias dB | VHQ CAR/RIPX/F3/floor | letters RIP RIPX F3 CAR IMG|ALI STOP|ALIT | halfbands")
    for r in sel:
        src, tgt = r["src"], r["tgt"]
        nl = min(src, tgt) / 2.0
        up = tgt > src
        v = vhq[(src, tgt)]
        fns = []
        for st in r["stages"]:
            key = json.dumps({k: st[k] for k in ("kind", "P", "Q", "rate_in", "rate_out", "Lp", "cut", "beta", "taps")}, sort_keys=True)
            if key not in mags:
                mags[key] = stage_magnitude(st)
            fns.append(mags[key])
        f = np.linspace(0.0, nl, 20001)
        g = np.ones_like(f)
        for fn in fns:
            g = g * fn(f)
        db = 20.0 * np.log10(np.maximum(g, 1e-300))
        ripple = float(np.max(np.abs(db[f <= AUDIO_EDGE * nl])))
        ripx = float(np.max(np.abs(db[f <= EXT_EDGE * nl])))
        car = float(np.interp(CARRIAGE * nl, f, db))
        idx = np.where(db <= -3.0)[0]
        f3 = float(f[idx[0]]) / nl if idx.size else 1.0
        if up:
            fi = np.linspace(nl * (1.0 + 40.0 / 22050.0), tgt / 2.0, 200001)
            gi = composite_up(r["stages"], fns, fi)
            stop = float(20.0 * np.log10(np.maximum(gi.max(), 1e-300)))
            figs = {"RIP": ripple, "RIPX": ripx, "F3": f3 * nl, "CAR": car, "IMG": stop, "STOP": stop}
            keys = ["RIP", "RIPX", "F3", "CAR", "IMG", "STOP"]
        else:
            fi = np.linspace(nl * (1.0 + 20.0 / 22050.0), src / 2.0 - 1.0, 200001)
            gi = np.ones_like(fi)
            fc = fi.copy()
            for st, fn in zip(r["stages"], fns):
                gi = gi * fn(fc)
                ro = st["rate_out"]
                fc = np.abs(fc - ro * np.round(fc / ro))
            gdb = 20.0 * np.log10(np.maximum(gi, 1e-300))
            m20 = fc <= AUDIO_EDGE * nl
            mt = (fc > AUDIO_EDGE * nl) & (fc <= nl)
            ali = float(gdb[m20].max()) if m20.any() else None
            alit = float(gdb[mt].max()) if mt.any() else None
            stop = max(x for x in (ali, alit) if x is not None)
            figs = {"RIP": ripple, "RIPX": ripx, "F3": f3 * nl, "CAR": car, "ALI": ali, "ALIT": alit}
            keys = ["RIP", "RIPX", "F3", "CAR", "ALI", "ALIT"]
        letters = "".join(verdict(k, figs[k], v.get(k), nl) for k in keys)
        hbs = []
        for st in r["stages"]:
            if st["kind"] not in HALFBAND_KINDS:
                continue
            key = (st["Lp"], st["cut"])
            if key not in hb_cache:
                hb_cache[key] = halfband_margins(halfband_taps(st["Lp"], st["beta"]), st["cut"] / 2.0)
            hbs.append("K%d: %.1f dB, %.1e dB" % (st["Lp"], hb_cache[key][0], hb_cache[key][1]))
            # (the halfband's own attenuation is not held to A - 2: the claim A = 250 on halfband chains yields to the MEASURED floors, which are
            # the law; the composite letters above ARE that comparison, so no separate flag is raised)
        if "I" in letters.split(" ")[0] or "!" in letters:
            inferior.append(((src, tgt), letters))
        worst["ripple"] = max(worst["ripple"], ripple)
        worst["stop"] = min(worst["stop"], -stop)
        print("%6d->%6d   %.2e        %+7.3f   %+8.2f   %.4f   %8.2f      | %+.2f/%.2f/%.4f/%.1f | %s | %s" % (
            src, tgt, ripple, car, ripx, f3, stop, v["CAR"], v["RIPX"], v["F3"] / nl,
            max(-v[k] for k in (("IMG", "STOP") if up else ("ALI", "ALIT")) if v.get(k) is not None), letters, "; ".join(hbs)))
    print("worst over the selection: passband ripple to the audio edge %.2e dB; stop / alias %.2f dB" % (worst["ripple"], worst["stop"]))
    print("pairs with an INFERIOR letter on the analytic preview: %d%s" % (
        len(inferior), (": " + "; ".join("%d->%d %s" % (p[0], p[1], l) for p, l in inferior)) if inferior else ""))
    return not inferior


# ---------------------------------------------------------------------------------------------------------------------
# --predict: the stage list as a float64 numpy cascade through the bench's own analysis
# ---------------------------------------------------------------------------------------------------------------------
def fft_convolve(x, h):
    import numpy as np
    n = x.size + h.size - 1
    nfft = pow2_ceil(n)
    y = np.fft.irfft(np.fft.rfft(x, nfft) * np.fft.rfft(h, nfft), nfft)[:n]
    return y


def run_cascade(stages, x):
    """The cascade on a float64 stream: each stage zero-stuffs by P, convolves with its FIR, drops the FIR's centre
    delay and decimates by Q. Linear convolution stands in for the kernel's overlap-save (the same arithmetic)."""
    import numpy as np
    y = np.asarray(x, dtype=np.float64)
    for st in stages:
        p, q = st["P"], st["Q"]
        h, _ = stage_taps(st)
        if p > 1:
            z = np.zeros(y.size * p)
            z[::p] = y
            y = z
        if h.size > 1:
            d = (h.size - 1) // 2
            y = fft_convolve(y, h)[d:d + y.size]
        if q > 1:
            y = y[::q]
    return y


class CascadeChain:
    """A metrics.run_pair contestant: every name runs the stage list of the pair."""
    def __init__(self, rows):
        self.by = {(r["src"], r["tgt"]): r["stages"] for r in rows}

    def run(self, name, x, src, tgt):
        return run_cascade(self.by[(src, tgt)], x)


def _predict_one(args):
    src, tgt, rows = args
    from metrics import figs, run_pair, verdict, verdict_keys
    from pairs import cell
    import io
    import contextlib
    q = json.load(open(QUALITY_JSON, encoding="utf-8"))
    vhq = [x["figs"]["VHQ"] for x in q["pairs"] if x["src"] == src and x["tgt"] == tgt][0]
    c = cell(src, tgt)
    chain = CascadeChain(rows)
    with contextlib.redirect_stdout(io.StringIO()):
        raw = run_pair(chain, c, ["V2"])
    fv = figs(raw["contestants"]["V2"], c)
    nl, up = c["nyquist_low_hz"], tgt > src
    keys = verdict_keys(up)
    letters = "".join(verdict(k, fv.get(k), vhq.get(k), nl) for k in keys)
    return {"src": src, "tgt": tgt, "letters": letters, "keys": keys, "v2": {k: fv.get(k) for k in keys},
            "vhq": {k: vhq.get(k) for k in keys}}


def predict(rows, pairs, jobs):
    sel = [(s, t, [r for r in rows if (r["src"], r["tgt"]) == (s, t)]) for (s, t) in pairs]
    if jobs > 1:
        from multiprocessing import Pool
        with Pool(jobs) as pool:
            res = pool.map(_predict_one, sel)
    else:
        res = [_predict_one(a) for a in sel]
    print("bench-scored prediction (float64 cascade through metrics.run_pair; letters S/P/I vs VHQ per metrics.verdict):")
    for r in res:
        print("%6d -> %6d  %s   (%s)" % (r["src"], r["tgt"], r["letters"], " ".join(r["keys"])))
        print("        v2 : " + "  ".join("%s %s" % (k, "-" if r["v2"][k] is None else "%.2f" % r["v2"][k]) for k in r["keys"]))
        print("        vhq: " + "  ".join("%s %s" % (k, "-" if r["vhq"][k] is None else "%.2f" % r["vhq"][k]) for k in r["keys"]))
    return res


# ---------------------------------------------------------------------------------------------------------------------
# ---------------------------------------------------------------------------------------------------------------------
# The mirror-twin check: the cascade against the DSD modulator, read-only
# ---------------------------------------------------------------------------------------------------------------------
def cpp_bessel_i0(x):
    """resampler_cascade.cpp besselI0, transcribed: the power series stopped at term < 1e-17 * total (at most 499 terms)."""
    total, term = 1.0, 1.0
    qx = x * x / 4.0
    for k in range(1, 500):
        term *= qx / (float(k) * float(k))
        total += term
        if term < 1e-17 * total:
            break
    return total


def cpp_halfband_coefficients(k, beta):
    """resampler_cascade.cpp halfbandCoefficients, transcribed (operation order of the C++): odd-offset taps c[0..K], sum 0.5."""
    mid = 2 * k + 1
    i0b = cpp_bessel_i0(beta)
    c = []
    total = 0.0
    for j in range(k + 1):
        i = 2 * j + 1
        sinc = (-1.0 if (j & 1) else 1.0) / (math.pi * float(i) / 2.0)
        arg = float(i) / float(mid)
        win = cpp_bessel_i0(beta * math.sqrt(max(0.0, 1.0 - arg * arg))) / i0b
        c.append(sinc * win)
        total += sinc * win
    scale = 0.5 / total
    return [v * scale for v in c]


def read_shaped_bit_parameters(path=SHAPED_BIT_TABLES):
    """The DSD modulator's documented prototype parameters, read from its generated tables header: (P, Lp, beta, cut, rows44, rows48)."""
    text = open(path, "r", encoding="utf-8").read().replace("\r\n", "\n")

    def const(name):
        m = re.search(r"\b" + name + r"\s*=\s*([-+0-9.eE]+)\s*;", text)
        if not m:
            raise RuntimeError("%s not found in %s" % (name, path))
        return float(m.group(1))

    def rows(name):
        m = re.search(name + r"\[\]\s*=\s*\{(.*?)\n\};", text, re.S)
        if not m:
            raise RuntimeError("%s not found in %s" % (name, path))
        return [(int(a), float(b)) for a, b in re.findall(r"\{\s*(\d+)\s*,\s*([-+0-9.eE]+)\s*\}", m.group(1))]

    return (int(const("kRationalP")), int(const("kRationalTapsPerPhase")), const("kRationalBeta"), const("kRationalCut"),
            rows("kHalfband44"), rows("kHalfband48"))


def check_twin_map(path=TWIN_MAP):
    """Every cited file / line range / probe string of the twin map still agrees with the source. Returns (ok, map)."""
    with open(path, "r", encoding="utf-8") as f:
        tmap = json.load(f)
    ok = True
    cache = {}

    def lines_of(rel):
        if rel not in cache:
            with open(os.path.join(REPO_ROOT, rel.replace("/", os.sep)), "r", encoding="utf-8") as fh:
                cache[rel] = fh.read().replace("\r\n", "\n").split("\n")
        return cache[rel]

    count = 0
    for kind in ("mirrored", "divergences"):
        for row in tmap[kind]:
            for side in ("cascade", "shaped_bit", "eq_synthesis"):
                if side not in row:
                    continue   # a row cites the sides it has (D15 cites the EQ's transform, not the DSD modulator)
                ref = row[side]
                count += 1
                try:
                    src = lines_of(ref["file"])
                except OSError as e:
                    print("TWIN FAIL %s %s: cannot read %s (%s)" % (row["id"], side, ref["file"], e))
                    ok = False
                    continue
                lo, hi = ref["lines"]
                if not (1 <= lo <= hi <= len(src)):
                    print("TWIN FAIL %s %s: lines %d-%d outside %s (%d lines)" % (row["id"], side, lo, hi, ref["file"], len(src)))
                    ok = False
                elif ref["probe"] not in "\n".join(src[lo - 1:hi]):
                    print("TWIN FAIL %s %s: probe %r not in %s lines %d-%d (the range drifted: re-cite or port)" %
                          (row["id"], side, ref["probe"], ref["file"], lo, hi))
                    ok = False
    print("twin map: %d mirrored, %d divergences, %d cited ranges %s" %
          (len(tmap["mirrored"]), len(tmap["divergences"]), count, "AGREE" if ok else "DRIFTED"))
    return ok, tmap


def check_twin(path=TWIN_MAP):
    """The decidable checks. (1) the twin map's citations hold; (2) the DSD modulator's documented rational prototype, designed
    through THIS generator's kaiser_sinc, against tools/dsd_filter_design.rational_prototype for the same parameters;
    (3) for every halfband (K, beta) of the DSD modulator's tables: this generator's halfband_taps IS dsd_filter_design's
    (identity), and the C++ synthesis (transcribed) agrees with it. The tolerances are the map's value_check, and why they
    are not zero is the map's divergences D1 (I0 evaluation) and D3 (sin). No C++ is linked."""
    import numpy as np
    ok, tmap = check_twin_map(path)
    vc = tmap["value_check"]
    p_rat, lp, beta, cut, rows44, rows48 = read_shaped_bit_parameters()
    if p_rat != _dsd.RATIONAL_P:
        print("TWIN FAIL: the tables header's kRationalP %d != dsd_filter_design.RATIONAL_P %d" % (p_rat, _dsd.RATIONAL_P))
        return False
    # (2) the prototype
    n = lp * p_rat
    mine = kaiser_sinc(n, cut, float(p_rat), beta, float(p_rat))
    theirs = np.asarray(_dsd.rational_prototype(lp, beta, cut))
    peak = float(np.max(np.abs(theirs)))
    diff = np.abs(mine - theirs)
    rel = float(np.max(diff)) / peak
    identical = int(np.count_nonzero(mine == theirs))
    tol = vc["prototype"]["max_relative_difference"]
    good = rel <= tol
    print("prototype Lp=%d P=%d beta=%g cut=%g (n=%d): max |difference| / max|h| = %.3e (declared <= %.0e), %d of %d taps bit-identical %s" %
          (lp, p_rat, beta, cut, n, rel, tol, identical, n, "OK" if good else "FAIL"))
    ok = ok and good
    # (3) the halfbands
    same = halfband_taps is _dsd.halfband_taps
    print("halfband_taps is dsd_filter_design.halfband_taps: %s" % ("yes (one function, bit-identical by construction)" if same else "NO"))
    ok = ok and same
    tol = vc["halfband"]["max_relative_difference"]
    worst, wrow, rows_done = 0.0, None, 0
    for family, rows in (("44", rows44), ("48", rows48)):
        for idx, (k, b) in enumerate(rows):
            a = _dsd.halfband_taps(k, b)
            c = cpp_halfband_coefficients(k, b)
            assert len(a) == len(c) == k + 1
            for ta, tc in zip(a, c):
                r = abs(ta - tc) / abs(ta)
                if r > worst:
                    worst, wrow = r, (family, idx, k, b)
            rows_done += 1
    good = worst <= tol
    print("halfband rows %d (kHalfband44 + kHalfband48): worst per-tap relative difference, dsd halfband_taps vs the C++ synthesis = %.3e (declared <= %.0e) at %s %s" %
          (rows_done, worst, tol, wrow, "OK" if good else "FAIL"))
    ok = ok and good
    print("Twin check %s" % ("PASSED" if ok else "FAILED"))
    return ok


def main(argv=None):
    ap = argparse.ArgumentParser(description="Even Interval plan-row oracle, schema v2 (see the module docstring)")
    ap.add_argument("--emit", nargs="?", const=DEFAULT_HEADER, metavar="HEADER", help="write the header (default path) and the JSON twin")
    ap.add_argument("--check-tables", nargs="?", const=DEFAULT_HEADER, metavar="HEADER",
                    help="re-derive and byte-diff the header and the JSON twin; exit 1 on a difference; writes nothing")
    ap.add_argument("--json", default=DEFAULT_JSON, metavar="JSON", help="the JSON twin's path")
    ap.add_argument("--constants", default=DEFAULT_CONSTANTS, metavar="HEADER",
                    help="the design-constants header's path (default app/src/main/cpp/resampler_design_constants.generated.h); --emit and "
                         "--check-tables use the SAME path, and the declared-figures header sits beside it")
    ap.add_argument("--check-twin", action="store_true",
                    help="I12: the twin map's citations hold and the Shaped Bit's documented prototypes agree by value within the stated tolerance; exit 1 on a failure")
    ap.add_argument("--twin-map", default=TWIN_MAP, metavar="JSON", help="the twin map's path (default tools/resampler_twin_map.json)")
    ap.add_argument("--report", action="store_true", help="print the rules' counts, sizes and MAC figures")
    ap.add_argument("--verify", action="store_true", help="analytic composite response of every pair against the floors (numpy)")
    ap.add_argument("--predict", action="store_true", help="the cascade through the bench's analysis (numpy, slow); default: the fourteen pairs")
    ap.add_argument("--pairs", default=None, help='with --verify / --predict: a subset, e.g. "32000:22050,11025:16000"')
    ap.add_argument("--mode", type=int, default=0, choices=MODES, help="with --verify: the mode whose rows are verified (default 0)")
    ap.add_argument("--jobs", type=int, default=1, help="with --predict: worker processes")
    a = ap.parse_args(argv)

    declared_path = os.path.join(os.path.dirname(os.path.abspath(a.constants)), DECLARED_FIGURES_NAME)
    twin_ok = True
    if a.check_twin:
        twin_ok = check_twin(a.twin_map)
        if not (a.emit or a.check_tables or a.report or a.verify or a.predict):
            return 0 if twin_ok else 1

    required = read_required_attenuation()
    req_max = max(required.values())
    if req_max > DESIGN_ATTEN_DB:
        print("the floors ask %.2f dB of S; the design attenuation %.0f dB is below it" % (req_max, DESIGN_ATTEN_DB), file=sys.stderr)
        return 1
    mode_rows = all_mode_rows()
    rows = mode_rows[0]
    worked_check(rows)

    ok = True
    if a.emit:
        write_text(a.emit, render_header(mode_rows, required))
        write_text(a.json, render_json(mode_rows, required))
        write_text(a.constants, render_constants_header())
        try:
            write_text(declared_path, render_declared_figures_header())
            print("Plan rows written to %s and %s; constants to %s; declared figures to %s" % (a.emit, a.json, a.constants, declared_path))
        except DeclaredStale as e:
            print("Plan rows written to %s and %s; constants to %s; the declared-figures header NOT written: %s (re-strike: run_strict.py floorfreeze, strict_floors.py freeze)" % (a.emit, a.json, a.constants, e))
    if a.check_tables:
        ok = check_text(a.check_tables, render_header(mode_rows, required))
        ok = check_text(a.json, render_json(mode_rows, required)) and ok
        ok = check_text(a.constants, render_constants_header()) and ok
        try:
            ok = check_text(declared_path, render_declared_figures_header()) and ok
        except DeclaredStale as e:
            print("tables check FAILED: %s" % e)
            ok = False
        print("Plan rows check %s: %s, %s, %s, %s" % ("PASSED" if ok else "FAILED", a.check_tables, a.json, a.constants, declared_path))
    if a.report or not (a.emit or a.check_tables or a.verify or a.predict or a.check_twin):
        report(rows, required)
    pairs = None
    if a.pairs:
        pairs = set(tuple(int(x) for x in item.split(":")) for item in a.pairs.split(","))
    if a.verify:
        verify(mode_rows[a.mode], pairs)
    if a.predict:
        predict(rows, sorted(pairs) if pairs else FOURTEEN, a.jobs)
    return 0 if (ok and twin_ok) else 1


if __name__ == "__main__":
    sys.exit(main())
