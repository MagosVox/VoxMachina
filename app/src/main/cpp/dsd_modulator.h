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

#pragma once

#include <cstddef>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <memory>
#include <vector>

#include "dsd_oversampler.h"

/**
 * PCM -> DSD delta-sigma modulator.
 *
 * The unit takes interleaved float PCM at the SOURCE rate and yields packed
 * native-DSD bytes at the TARGET bit rate. It owns the oversampler (design call:
 * one object, so the splice reset, the minimum-OSR refusal and the byte
 * accounting are decided in one place, and the multi-MHz intermediate never
 * crosses an interface).
 *
 * ---------------------------------------------------------------------------
 * BYTE LAYOUT CONTRACT (verified against DsdNativePayloadAssembler,
 * BufferedDsdByteReader.readBytes, DsdBitOrder.MSB_FIRST)
 * ---------------------------------------------------------------------------
 *  - One byte = 8 consecutive bit-steps of ONE channel, MSB first: bit 7 is the
 *    earliest step (DsdBitOrder.MSB_FIRST; no bit reversal is needed
 *    downstream). A set bit is the +1 level, a clear bit the -1 level.
 *  - Output is PLANAR only: [ch0 N bytes][ch1 N bytes] where N is the number of
 *    bytes actually produced by the call. This is the
 *    DsdByteReader.readBytes(output, bytesPerChannel) contract (what the
 *    decimator also consumes); the stride is the number of bytes produced,
 *    exactly as BufferedDsdByteReader.readBytes lays it out. Interleaving for
 *    the USB wire is the downstream assembler's business, not this unit's.
 *  - Byte alignment is structural: every chunk through the chain yields a whole
 *    number of bytes per channel, because the number of steps a chunk produces
 *    is (samples leaving the rational stage, or entering the cascade) x 2^m and
 *    the minimum oversampling ratio (see kMinOversamplingRatio) forces 2^m to
 *    be a multiple of 8 for both source families. The unit therefore never
 *    holds a partial byte between chunks, and a bytes x 8 == bit-steps
 *    accounting test pins this for every supported pair.
 *
 * ---------------------------------------------------------------------------
 * DESIGN DECISIONS. Every figure below was measured on the host: either a
 * "[bench]" row of dsd_modulator_tests.cpp or a design-search probe
 * (the ultrasonic STF readout, the first-overload amplitudes of the
 * design-search ramp sweeps, the overload counts, and the figures behind the
 * input-clamp and overload clauses are PROBE figures, not suite rows). None is a claim
 * about listening; none is an arm64 figure.
 * ---------------------------------------------------------------------------
 *  Topology   Error-feedback delta-sigma, signal transfer function 1 in the LINEAR
 *             loop model:
 *             v = u + w, y = sign(v), e = y - v, w = H(z) e with
 *             H = NTF - 1 = B/A realised as a transposed-direct-form-II filter.
 *             Chosen over CIFB/CRFB because the STF is flat by construction of the
 *             linear model (no peaking to move the stable range), the loop filter is
 *             one coefficient pair per order, and float64 state keeps the
 *             clustered in-band zeros well conditioned (float64 loop state is
 *             MANDATORY at orders 7 and 8: a float32 state would sit far above the
 *             floors tabulated below).
 *             "STF 1" is a statement about the LINEAR loop, not a guarantee of the
 *             delivered bitstream at every frequency: noise-shaped fidelity is
 *             measured to 20 kHz (the NTF zeros span 0..20 kHz). Above it the one-bit
 *             quantiser is not linear
 *             and the ultrasonic readout of the DSD64 loop departs (measured:
 *             +1 to +2 dB at 43.5 kHz from a 96 kHz source, -4.5 to -7 dB at 87 kHz
 *             from a 192 kHz source; DSD128 within about +-0.4 dB, DSD256 -0.03 dB).
 *  NTF        Tuned per rate: unit-circle zeros placed
 *             inside the audio band (plus one at DC for odd orders; at DSD256 and
 *             DSD512 and DSD1024 also a zero ABOVE 20 kHz, which closes the 20-100 kHz gap against
 *             the peer loops) and conjugate pole pairs with radius <= 0.990. The
 *             loop spends its design margin down to the input clamp and never past
 *             it: the clamp is 0.62 and the headroom 0.5. The rows
 *             are literal design data in tools/dsd_filter_design.py (TUNED_LOOPS,
 *             optimiser outputs FROZEN there, numpy-only at emit time) and are
 *             emitted into dsd_modulator_tables.h as %.17g literals; replacing a
 *             rate's row is a table change and a regeneration, nothing else.
 *  Order      DSD64 8th - DSD128 7th - DSD256 6th - DSD512 6th - DSD1024 6th (every order lies in
 *             3..8; a static_assert in dsd_modulator.cpp pins it, and both dispatch
 *             switches in runChunk() carry one explicit case per order, so no order
 *             can reach a neighbour's instantiation by fall-through). Bench floors
 *             of this suite (20 Hz-20 kHz, re a PCM full-scale sine, -6 dBFS test tone,
 *             44.1 kHz source): DSD64 -146.2 dBFS, DSD128 -159.7, DSD256 -160.1,
 *             DSD512 -160.1, DSD1024 -160.1 (the printed [bench] noise rows give every pair).
 *  Headroom   0.5 linear (-6.02 dB), applied INSIDE the unit and the ONLY
 *             headroom in the chain (the reader applies none); it is not a
 *             listener lever and the same at every rate (a rate change must not
 *             change level).
 *  Input clamp u is clamped to +-0.62 (PCM +1.9 dB) after the oversampler, so
 *             interpolation overshoot cannot push the loop past its stable
 *             range. Every clamped step is counted (clipCount()), at ANY overshoot
 *             magnitude (ONE branchless min/max pass counts each step the clamp
 *             changed); nothing goes uncounted, and no clamp precedes the unit
 *             (the downmix to stereo hands it the unclamped sum). Non-finite input samples are replaced by 0 and
 *             counted (nonFiniteCount()).
 *  Stability  MEASURED, stated as a known limit (the order, the tuned zeros and poles and
 *             the clamp are the design; the figures below belong to those loops):
 *               - In-band (<= 20 kHz) content never overloads the loop up to the
 *                 clamp: the design search's 36-point ramp sweeps (two sources x three
 *                 durations x six frequencies; resolution +-0.0125) found the first
 *                 overload at a loop-input amplitude of at least 0.659 (DSD64),
 *                 0.6541 (DSD128), 0.7266 (DSD256), 0.7137 (DSD512) and 0.7470 (DSD1024),
 *                 against the clamp at 0.62. The floor is 0.6325 (the clamp plus
 *                 one resolution step). The margins at
 *                 DSD128 and DSD64 are the thinnest (+0.034 and +0.039; DSD256, DSD512
 *                 and DSD1024 carry +0.107, +0.094 and +0.127): the design trade.
 *               - FULL-SCALE ULTRASONIC or hard-clipped content held AT the clamp (or
 *                 above it) MAY overload the loop at any rate (stability is
 *                 owed up to the clamp and on the synthetic battery, not at it).
 *                 Measured here: a 3.0 PCM-amplitude 19.3 kHz sine, which the clamp
 *                 turns into a square-like waveform, gives 58 overloads in 10 s at
 *                 DSD64 and 0 at DSD128, DSD256, DSD512 and DSD1024.
 *                 Every overload resets the lane's loop state, so the loop RECOVERS
 *                 (the very next 0 dBFS passage adds none and its in-band residue is a
 *                 fresh loop's), and is COUNTED (overloadCount()); none is silent: the
 *                 caller confesses it. Clips are counted in the diagnostics (clipCount()),
 *                 with no listener error.
 *               - A battery of 30 demanding synthetic high-resolution streams (20 DSD-derived
 *                 high-rate PCM, 10 ultrasonic, per the design bench's stream manifest) gave 0
 *                 overloads and 0 non-finite events at every rate, and the design search's
 *                 one-hour drift run gave 0 overloads, clips and non-finite events at every
 *                 rate.
 *             Any overload on real material is a defect to investigate
 *             (a 192 kHz or a 352.8 kHz file, say). The caller surfaces a
 *             non-zero counter delta as a typed, rate-limited confession, never
 *             as a halt on a lone event.
 *  Overload   |v| > 4 (a bound the loops do not approach on in-band material up to the
 *             clamp) resets the loop state to zero, increments overloadCount() and
 *             continues. The counter is cumulative across reset() so the caller sees
 *             every event; the caller turns a non-zero delta into a typed error.
 *  Idle       Deterministic, no dither: the settled zero state plus digital
 *             silence yields a loop-natural idle with the strongest in-band
 *             line printed by the bench. Dither was swept and did not change
 *             the DC-offset limit-cycle lines, so it is not used.
 *  Splice     reset() restores zero loop state, empty interpolation histories
 *             and empty pending bytes. The unit alters NO input sample at either
 *             edge of a track.
 *             START: the chain delays the signal by groupDelaySeconds() (4.101 ms for a
 *             44.1 kHz-family source at DSD64, 3.695 ms for a 48 kHz-family source: the
 *             681-tap / 330-taps-per-phase front end; the
 *             Kotlin side reads the figure from describe(), it restates none), so the
 *             first steps of the output are the chain's response
 *             before the first real sample. After construction and after every
 *             reset() the unit DISCARDS that delay from the start of its output,
 *             so the first real source sample leaves at output position 0.
 *             Quantisation rule: the trim is the whole number of BYTES (8
 *             steps; the output is byte-aligned) nearest to
 *             groupDelaySeconds() x targetRateHz, never more than 4 steps from
 *             the exact figure (at most 0.5 source frame at the minimum
 *             oversampling ratio). The discarded steps are still modulated (the
 *             loop state evolves through them); they are only not delivered, and
 *             what remains is the ideal reconstruction of the track truncated at time 0.
 *             The trim can never exceed what finish() later produces (the flush
 *             is 2 x delay + 2 frames).
 *             END: finish() flushes zeros only: the last
 *             real sample leaves, and the chain band-limits the hard edge; the
 *             composite boundary bench prints the measured step figures.
 *             BOUNDARY: with the leading delay trimmed, the gap between A's last
 *             real sample leaving and B's first real sample leaving is
 *             tailFlushFrames() - groupDelayFrames + 1 source frames.
 *  Min OSR    Source rates with target/source < kMinOversamplingRatio (8) are
 *             REFUSED (kOsrBelowMinimum): DSD64 refuses > 352.8 kHz sources,
 *             DSD128 refuses > 705.6 kHz (so 768 kHz), DSD256/512/1024 accept every
 *             supported rate. Rationale: below 8x the carried band edge
 *             (0.4535 * source) leaves the region where the loop's noise shape
 *             is still steep, and the chain would have fewer than three x2
 *             stages to place its images; the rule is conservative, not
 *             derived from a failure.
 *  Precision  float64 for the interpolation chain, the loop state and the
 *             coefficients. float32 interpolation was not benched;
 *             float64 is the fixed choice.
 *  Determinism  Fixed arithmetic order and -ffp-contract=off make the output
 *             deterministic PER BINARY x LIBM: the 48 kHz family's 147/80
 *             prototype is built with std::sin, so a libm change can change its
 *             bytes; the 44.1 kHz family uses only IEEE-754 basic operations (add,
 *             multiply, divide, sqrt: all correctly rounded) at plan build (its
 *             stage 0 is a stored table of taps). Host and device builds of the 48 kHz
 *             family agree statistically (the measured figures), not bytewise; the
 *             44.1 kHz family is expected bytewise identical (one digest compare at
 *             a device run converts the expectation). The 147/80 dot product sums
 *             four independent accumulators as (a0 + a1) + (a2 + a3), the remainder
 *             taps into a0, and the general-FIR stage does the same per polyphase
 *             branch: those summation orders are part of the bytes.
 *             NUMERIC SENSITIVITY: the DSD64 and DSD128 loops tolerate about 1-2 ulp of
 *             coefficient error (a 1e-12 relative perturbation of a coefficient breaks
 *             their in-band floor). The guard is that the literals reach the loop
 *             EXACTLY and the arithmetic is never re-associated or fused: the
 *             target-scoped flags (-ffp-contract=off -fno-fast-math, honouring NaN
 *             and infinity) on BOTH modulator sources, the byte-for-byte regeneration
 *             check of the tables (tools/dsd_filter_design.py --check-tables, run BY HAND: no build target
 *             or test runs it) and
 *             one golden-digest gtest per rate (DsdModulatorGolden).
 *
 * Threading: none inside; JNI serialises through HandleRegistry's per-handle
 * mutex, which is held for the whole native call. process() and finish()
 * perform no allocation and no logging. The cumulative counters
 * (overloadCount(), clipCount(), nonFiniteCount()) belong to the producing
 * thread: JNI returns them in the process() and finish() results, never through
 * a stand-alone cross-thread read (which would wait on that mutex for the whole
 * call). They count loop events, so events inside the discarded leading-trim
 * region are counted too.
 *
 * Track lifecycle: reset() -> process() ... -> finish() until done -> (next
 * track) reset(). finish() is how the LAST music leaves the chain: without it
 * the final ~1.2 ms of every track would stay inside the interpolation chain
 * (a content cut-off).
 */

namespace voxmachina {
/**
 * Typed admission and failure status. The integer values cross the JNI boundary
 * and are mirrored by DsdModulatorBridge.Status (Kotlin): they are PINNED below;
 * adding or renumbering a value requires the Kotlin enum and its comment to
 * change in the same commit.
 */
enum class DsdModulatorStatus : int {
    kOk = 0,
    kUnsupportedChannelCount = 1,   // channels outside 1..2 (the Engine downmixes beyond stereo)
    kUnsupportedTargetRate = 2,     // not DSD64/128/256/512/1024
    kUnsupportedSourceRate = 3,     // not 44100/48000 * 2^i, i in -2..4
    kOsrBelowMinimum = 4,           // target / source < kMinOversamplingRatio
    kInternalFailure = 5,           // allocation failure or an unexpected exception while constructing
    kCount = 6,                     // sentinel, never returned: the number of statuses above
};

static_assert(static_cast<int>(DsdModulatorStatus::kOk) == 0, "Kotlin Status.OK(0)");
static_assert(static_cast<int>(DsdModulatorStatus::kUnsupportedChannelCount) == 1, "Kotlin Status.UNSUPPORTED_CHANNEL_COUNT(1)");
static_assert(static_cast<int>(DsdModulatorStatus::kUnsupportedTargetRate) == 2, "Kotlin Status.UNSUPPORTED_TARGET_RATE(2)");
static_assert(static_cast<int>(DsdModulatorStatus::kUnsupportedSourceRate) == 3, "Kotlin Status.UNSUPPORTED_SOURCE_RATE(3)");
static_assert(static_cast<int>(DsdModulatorStatus::kOsrBelowMinimum) == 4, "Kotlin Status.OSR_BELOW_MINIMUM(4)");
static_assert(static_cast<int>(DsdModulatorStatus::kInternalFailure) == 5, "Kotlin Status.INTERNAL_FAILURE(5)");
static_assert(static_cast<int>(DsdModulatorStatus::kCount) == 6,
              "a status was added: update DsdModulatorBridge.Status (Kotlin), the pins above and the StatusCodesArePinned test");

/** What the Signal Path reports about the chain a (source, target) pair runs through. */
struct DsdModulatorDescription {
    double headroomDb;          // the unit's intrinsic headroom (the only one in the chain), dB re PCM full scale
    int loopOrder;
    bool rationalFrontEnd;      // exact 147/80 conversion present (48 kHz family)
    int rationalP;              // 147 when rationalFrontEnd, else 0
    int rationalQ;              // 80 when rationalFrontEnd, else 0
    int stageCount;             // halfband x2 stages after the optional front end
    double groupDelayFrames;    // the chain's INTRINSIC group delay, in SOURCE-rate frames
    double groupDelayMs;
    bool leadingDelayTrimmed;   // always true: the unit discards the leading delay (see "Splice")
    int tailFlushFrames;        // zero source frames finish() pushes after the last real frame
};

class DsdModulator {
public:
    /**
     * Minimum target/source ratio; below it the pair is refused. The real property it
     * guarantees: the cascade has m >= 3 halfband x2 stages in BOTH source families, so
     * 2^m is a multiple of 8 and every chunk yields a whole number of bytes. (The 48 kHz
     * family runs at 147/80 x 2^m times the source: m = 2 would give 1.8375 x 4 = 7.35,
     * which this minimum refuses; m = 3 gives 14.7.) The bytes x 8 == bit-steps gtest
     * pins the property for every supported pair.
     */
    static constexpr uint32_t kMinOversamplingRatio = 8;
    static_assert(kMinOversamplingRatio >= 8 && kMinOversamplingRatio % 8 == 0,
                  "byte alignment needs m >= 3 stages in both families (2^m multiple of 8); see the layout contract");
    /** Intrinsic headroom: PCM full scale maps to this fraction of one-bit full scale (-6.02 dB). */
    static constexpr double kHeadroomLinear = 0.5;
    /** Loop-input clamp after the oversampler. */
    static constexpr double kInputClamp = 0.62;
    /** |v| beyond which the loop is declared overloaded and reset. */
    static constexpr double kOverloadThreshold = 4.0;
    static constexpr int kMaxChannels = 2;

    struct ProcessResult {
        size_t framesConsumed;
        size_t bytesPerChannel;
    };

    struct FinishResult {
        size_t bytesPerChannel;
        bool done;   // the tail is flushed AND every byte has been delivered
    };

    /**
     * Pure admission predicate: no allocation, no plan build. kOk means the
     * constructor will accept the combination; any other value is the typed reason.
     * Classified in this order: channel count, then target rate, then source rate,
     * then the minimum oversampling ratio (so a zero rate is a refusal, never a crash).
     *
     * Kotlin mirror: audio/dsd/DsdModulatorSupport.kt restates this rule (and the source families and
     * halfband-stage count it rests on) so the regime classifier can admit without loading this
     * library; DsdModulatorSupportCensusTest pins its constants against this file, and the
     * androidTest DsdModulatorSupportParityTest sweeps the whole grid against this function.
     */
    static DsdModulatorStatus Supports(uint32_t sourceRateHz, uint32_t targetRateHz, int channels);

    /**
     * The chain a supported pair runs through (pure, allocation-free). Fills `out`
     * only when the result is kOk; otherwise returns the typed reason (the channel
     * count is not part of the question here: a mono and a stereo stream share the chain).
     */
    static DsdModulatorStatus Describe(uint32_t sourceRateHz, uint32_t targetRateHz, DsdModulatorDescription* out);

    /** Builds the interpolation plan ONCE. @throws std::invalid_argument when Supports() is not kOk. */
    DsdModulator(uint32_t sourceRateHz, uint32_t targetRateHz, int channels);

    /** Adopts an already built plan (shared, immutable). @throws std::invalid_argument when the plan is null or its pair is not supported. */
    DsdModulator(std::shared_ptr<const DsdInterpolationPlan> plan, int channels);

    /**
     * Consume source frames and write completed DSD bytes.
     *
     * Consumes frames only while output room (or pending bytes) remains, so a
     * caller with a fixed byte budget gets exactly that many bytes whenever
     * the input suffices. Bytes completed but not delivered stay in an
     * internal queue and are delivered first on the next call (frames == 0 is
     * a pure drain). A call with frames > 0 and outBytesPerChannel == 0 consumes
     * nothing: it is a caller error, not progress. A call with frames > 0 and
     * pcm == nullptr is REJECTED: it returns {0, 0}, consumes and delivers nothing
     * (the zero feed of finish() is a private path, never a public contract).
     * Calling with frames > 0 after finish() (before reset()) is allowed: it
     * continues after the flushed zeros.
     *
     * @param pcm   interleaved float32 frames at the source rate (non-null when frames > 0)
     * @param out   room for outBytesPerChannel * channels bytes
     * @return frames consumed and bytes written per channel (planar, compacted
     *         so the stride equals bytesPerChannel)
     */
    ProcessResult process(const float* pcm, size_t frames, uint8_t* out, size_t outBytesPerChannel);

    /**
     * End of track: after the last real frame, push tailFlushFrames() zero source
     * frames through the chain and deliver every byte they complete, so the LAST
     * music leaves the chain. Flush only: no sample is altered;
     * the end is a hard edge that the chain band-limits.
     *
     * Callable repeatedly with any POSITIVE budget until done: each call writes up to
     * outBytesPerChannel bytes per channel (planar, compacted as in process()) and
     * reports done == true once the flush is complete and nothing is queued. A zero
     * budget makes no progress and returns {0, false} while anything is outstanding
     * (the Kotlin bridge rejects it). After done, further calls return {0, true}.
     * reset() starts the next track.
     */
    FinishResult finish(uint8_t* out, size_t outBytesPerChannel);

    /** Settled zero state: loop, interpolation histories, pending bytes, leading-delay trim re-armed, finish state cleared. */
    void reset();

    /**
     * Cumulative counters, producer thread only (JNI returns them in the process() / finish()
     * result and exposes no separate read). They count loop events, including those in the
     * discarded leading-trim region, and survive reset().
     */
    uint64_t overloadCount() const { return overloads_; }
    uint64_t clipCount() const { return clipSteps_; }
    uint64_t nonFiniteCount() const { return nonFinite_; }

    int channels() const { return channels_; }
    uint32_t sourceRateHz() const { return sourceRateHz_; }
    uint32_t targetRateHz() const { return targetRateHz_; }
    int loopOrder() const { return order_; }
    /** Output steps the unit discards after construction and after every reset(): a whole number of bytes (see "Splice"). */
    size_t leadingTrimSteps() const { return trimBytes_ * 8; }
    /** Sum of the interpolation stages' group delay, seconds. */
    double groupDelaySeconds() const { return plan_->groupDelaySeconds(); }
    /**
     * Zero source frames finish() pushes after the last real frame so the
     * interpolation chain emits the whole impulse response of that frame (twice
     * the group delay): the chain holds that much signal, and without the flush
     * the last ~groupDelaySeconds() of the track would never leave it.
     */
    size_t tailFlushFrames() const { return plan_->tailFlushFrames(); }
    const DsdInterpolationPlan& plan() const { return *plan_; }

private:
    friend class DsdModulatorTestAccess;   // test-only hooks live in the test binary, never in the API

    struct Channel {
        explicit Channel(std::shared_ptr<const DsdInterpolationPlan> plan) : oversampler(std::move(plan)) {}
        DsdOversampler oversampler;
        double state[8] = {};
        uint8_t acc = 0;
        int accBits = 0;
        std::vector<uint8_t> fifo;   // completed bytes of the current chunk
        std::vector<double> bits;    // the chunk's oversampled, clamped loop input
    };

    /** Shared by process() and finish(): zeroFeed feeds `frames` zero frames (pcm unused), else reads pcm. */
    ProcessResult pump(const float* pcm, bool zeroFeed, size_t frames, uint8_t* out, size_t outBytesPerChannel);
    void runChunk(const float* pcm, size_t n);
    template <int N, int LANES>
    void modulateLanes(size_t count);

    uint32_t sourceRateHz_;
    uint32_t targetRateHz_;
    int channels_;
    int order_ = 0;
    double b_[8] = {};
    double a_[8] = {};
    size_t trimBytes_ = 0;         // leading group delay, whole bytes per channel
    size_t trimRemaining_ = 0;     // still to discard from the start of the output
    double inputClamp_ = kInputClamp;
    std::shared_ptr<const DsdInterpolationPlan> plan_;
    std::vector<Channel> ch_;
    std::vector<double> inScratch_;
    size_t fifoLen_ = 0;   // completed bytes queued per channel
    size_t fifoPos_ = 0;   // already delivered
    bool finishing_ = false;
    size_t flushRemaining_ = 0;   // zero frames still to push while finishing_
    uint64_t overloads_ = 0;
    uint64_t clipSteps_ = 0;
    uint64_t nonFinite_ = 0;
};

}  // namespace voxmachina
