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
#include <cstdint>
#include <vector>

/**
 * Sovereign DSD to PCM decimator.
 *
 * Converts 1-bit DSD (delta-sigma modulation) to multibit PCM with a decimation CASCADE designed from first principles
 * (tools/dsd_filter_design.py, the decimator-plans section) and read here from the generated header dsd_decimator_plans.generated.h:
 *
 *   stage 1   a byte-LUT FIR on the 1-bit stream, decimating by r1 into MULTIBIT samples (int64 tables built once, at construction, from Q58
 *             integer coefficients; the sums are exact integers);
 *   stage k   multibit FIRs in double, direct form, decimating by r_k (only the kept outputs are computed); the last is the one sharp stage,
 *             a 2:1 stage at twice the output rate.
 *
 * Nothing is ever re-quantised to one bit between stages (stage 1's output is multibit and every later stage runs in double).
 * No coefficient is designed at runtime. The plans are keyed by the DSD bits per output frame:
 * 8 (DSD64 and DSD128), 16, 32, 64, 128 (DSD256 ... DSD2048).
 *
 * ONE HOT LOOP. The double face (processDouble) is the loop; the float32 face (process) is the float cast of the same loop's double result.
 *
 * TIME ORIGIN. Source bit 0 is the first bit of the stream after construction or reset(). Output frame m (0-based from there) is the filter
 * output whose window ends at source bit (m + 1) * ratio - 1; the filter is linear phase with every stage odd-length, so the group delay is an
 * integer number of source bits, groupDelayBits(), and no half-sample offset exists (an even-length stage would add half a stage-input sample of
 * delay; the generator refuses one). Frame m is therefore centred on source bit (m + 1) * ratio - 1 - groupDelayBits(): an impulse at source bit n0
 * peaks at output frame n0 / ratio + (groupDelayBits() + 1 - ratio) / ratio. leadingTrimFrames() is that lag rounded to the nearest whole frame:
 * discarding that many leading frames lines the peak up with n0 / ratio to within alignResidual (|.| <= 0.5 frame, declared per plan in the
 * generated header). The core itself discards nothing: trimming is the caller's, and flush() produces exactly the frames that trimming leaves
 * owed.
 *
 * STREAMING. Input arrives in calls of any size. Bytes of a trailing partial frame (fewer than bytesPerFrame per channel) are CARRIED to the next call,
 * so feeding a stream in chunks yields the same frames as feeding it in one call. flush() drains the tail: it pads the stream with the 0x55 seed
 * (completing a carried partial frame with the seed) and emits leadingTrimFrames() frames, plus 1 if it completed a partial frame, across as many calls as
 * the caller's buffer needs, then returns 0. FLUSH IS TERMINAL UNTIL reset(): once flush() has begun (even a flush that owed nothing),
 * process / processDouble return -1, because new input after the pad would splice seed bytes into the stream.
 *
 * REAL TIME. process / processDouble / flush allocate nothing; they never write more than maxOutputFrames frames.
 *
 * ROOM CONTRACT. maxOutputFrames must be at least framesFor(dsdBytes) = floor((carried + dsdBytes / numChannels) / bytesPerFrame). A call with less room
 * is REFUSED: it returns -2 (kRefusedRoom, "retry with framesFor()"), consumes nothing and leaves every bit of state (carry, histories, started and flush
 * state) untouched; it is never a partial, and the core never leaves a whole frame behind. dsdBytes must be a multiple of numChannels (else -1).
 * Production: a full 4096-byte-per-channel refill is a multiple of every bytesPerFrame in the plan set (1, 2, 4, 8, 16), so while no short read has left a
 * carry, DsdToPcmSource's room (bytesPerChannel * 8 / ratio) equals framesFor; after a short read the carry can add a frame, so DsdToPcmSource sizes each call's room with
 * framesFor() of that call's own byte count.
 *
 * Each handle's tables, state and scratch total at most kMemoryCeilingBytes (1 MiB); a handle that would exceed it is refused at construction.
 * The table build is the construction's transient peak: the finished tables plus one temporary byte-group table and the coefficient copy (the plan's
 * tableBuildTransientBytes). The ceiling is checked against max(that peak, the resident total); the generated header declares both.
 *
 * LEVEL. The core does not clamp. The filter is linear and not normalised to the sample peak, so a full-scale step or a long run of one bit overshoots
 * +-1.0 (to about 1.09, the Gibbs overshoot of a sharp lowpass) in both the double and the float face; what a sink does with a sample beyond +-1.0 is the caller's.
 *
 * RETURN CODES of process / processDouble: >= 0 frames produced; kRefusedRoom (-2) a room below framesFor(dsdBytes) (retry with
 * framesFor()); kRefused (-1) every other refusal (unusable handle, null argument, negative count, dsdBytes not whole channels, flush begun).
 */

namespace voxmachina {

namespace dsd_decimator_plans {
struct DecimatorPlan;
}

class MultiStageDsdDecimator {
public:
    /** Return codes of the refusals of process / processDouble / flush (frames produced are >= 0). */
    static constexpr int kRefused = -1;       // every refusal but the room
    static constexpr int kRefusedRoom = -2;   // room below framesFor(dsdBytes): nothing consumed, retry with framesFor()

    /** Why a handle is not usable (valid() is false). */
    enum class Refusal {
        kNone = 0,
        kFilterTaps = 1,   // filterTaps != 0: the tap-count override is not supported (see the constructor)
        kChannels = 2,     // numChannels outside [1, 1024]
        kRatio = 3,        // no generated plan for this ratio (outside D: refused, never designed at runtime)
        kMemory = 4,       // tables + state + scratch (or the table-build peak) would exceed the 1 MiB per-handle ceiling
        kRatePair = 5      // (dsdRateHz, outputRateHz) is not a pairing a plan was designed for (the generated kRates rows decide)
        // 6 is RESERVED: a generated plan that disagrees with the core is a compile-time static_assert in the .cpp
        // (and the allocation-versus-declared checks are debug asserts), never a runtime condition.
    };

    /** Tag for the rate-pair constructor (a plain (int, int, int) overload would be ambiguous with the legacy one). */
    struct ForRates {};

    /**
     * The constructor to use: refuses (Refusal::kRatePair) any (dsdRateHz, outputRateHz) the generated plans were not designed for, i.e. any pairing
     * that is not one of the kRates rows of dsd_decimator_plans.generated.h (DSD64 -> 352.8 kHz; DSD128 .. DSD2048 -> 705.6 kHz). The ratio alone is
     * ambiguous (8 is DSD64 -> 352.8 kHz and DSD128 -> 705.6 kHz); the pair is not.
     */
    MultiStageDsdDecimator(ForRates, int dsdRateHz, int outputRateHz, int numChannels);

    /**
     * LEGACY: no JNI entry creates by ratio alone; the host tests and the bench probes still build by ratio. It serves any ratio that has a plan, whatever
     * output rate the caller has in mind; a pairing outside D whose ratio happens to be 8, 16, 32, 64 or 128 is NOT refused here.
     *
     * @param totalRatio    DSD bits per output frame: 8 (DSD64 to 352.8 kHz, DSD128 to 705.6 kHz), 16, 32, 64 or 128. Any other ratio is refused.
     * @param numChannels   channels, planar input.
     * @param filterTaps    MUST be 0. A tap-count override would design a filter at runtime; designing at runtime is forbidden and
     *                      every plan is generated, so there is no knob to turn. A non-zero value refuses the handle (Refusal::kFilterTaps)
     *                      rather than being ignored: a caller that asked for a filter it will not get must be told.
     */
    MultiStageDsdDecimator(int totalRatio, int numChannels, int filterTaps = 0);
    ~MultiStageDsdDecimator();
    MultiStageDsdDecimator(const MultiStageDsdDecimator&) = delete;
    MultiStageDsdDecimator& operator=(const MultiStageDsdDecimator&) = delete;

    bool valid() const { return refusal_ == Refusal::kNone; }
    bool flushed() const { return flushing_; }
    Refusal refusal() const { return refusal_; }

    /**
     * Decimate DSD bytes to interleaved float32 PCM (the float cast of processDouble's result).
     *
     * @param dsdData         planar bytes, [ch0 bytes][ch1 bytes]..., MSB-first, dsdBytes / numChannels per channel.
     * @param dsdBytes        total bytes over all channels.
     * @param pcmOut          room for maxOutputFrames x numChannels floats.
     * @param maxOutputFrames the most frames to produce.
     * @return frames produced (whole frames of carry + input, up to the room), 0 for none; with nothing consumed and no state touched: -2
     *         (kRefusedRoom) for maxOutputFrames below framesFor(dsdBytes), -1 (kRefused) for an unusable handle, a null
     *         argument, a negative count, dsdBytes not a multiple of numChannels, or a flush already begun.
     */
    int process(const uint8_t* dsdData, size_t dsdBytes, float* pcmOut, int maxOutputFrames);

    /** The double face: the same loop, the unrounded result. */
    int processDouble(const uint8_t* dsdData, size_t dsdBytes, double* pcmOut, int maxOutputFrames);

    /** Drain the tail (see STREAMING). Returns the frames written (0 when nothing is owed: finite, then 0); -1 for an unusable handle, a null buffer, or a
     *  maxOutputFrames <= 0 (a caller that offers no room must not read 0 as "finished" while frames are owed). */
    int flush(float* pcmOut, int maxOutputFrames);
    int flush(double* pcmOut, int maxOutputFrames);

    /** Reseed every stage with the 0x55 background, clear the carried remainder and the flush state. */
    void reset();

    int dsdBytesPerOutputFrame() const { return totalRatio_ / 8; }
    int totalRatio() const { return totalRatio_; }
    int numChannels() const { return numChannels_; }
    int stageCount() const;
    /** Length of the equivalent input-rate response, in source bits (the support of the cascade seen as one filter at the bit rate). */
    int filterTaps() const;

    /** The room a call of `dsdBytes` total bytes needs: floor((carried + dsdBytes / numChannels) / bytesPerFrame); a smaller maxOutputFrames is refused (-2). */
    int framesFor(size_t dsdBytes) const;
    /** The group delay in source bits (exact). */
    int groupDelayBits() const;
    /** The leading frames to discard (and the frames flush() owes), see TIME ORIGIN; and what that rounding leaves. */
    int leadingTrimFrames() const;
    double alignResidualFrames() const;

    /** The refusal a (dsdRateHz, outputRateHz, numChannels) construction WOULD get, without allocating anything (kNone: it would be built). */
    static Refusal refusalForRates(int dsdRateHz, int outputRateHz, int numChannels);

    /** Memory owned by this handle, bytes: tables + channels x state + scratch (what the 1 MiB ceiling is checked against). */
    size_t memoryBytes() const;
    size_t tableBytes() const;
    size_t stateBytesPerChannel() const;
    size_t scratchBytes() const;

private:
    struct Lut {
        int r = 0, n = 0, p = 1, groups = 0, rows = 0;   // p: outputs per byte (r = 4 -> 2) or 1 (r a multiple of 8, vec4 rows)
        bool vec4 = false;
        size_t stride = 0;                               // words per table row: 256 * lanes + 8 (a row is padded by 64 bytes: see build())
        std::vector<int64_t> tab;                        // [group][stride] (p = 2), or [row][stride] (vec4); Q kStage1FracBits
        const int64_t* tabAligned = nullptr;             // tab's first entry rounded up to a cache line
    };
    struct Fir {
        int r = 0, n = 0, np = 0;
        std::vector<double> h;                           // padded with zeros to np (a multiple of 8)
    };

    template <typename T>
    int run(const uint8_t* planar, size_t perCh, int cap, T* out, bool real);
    template <typename T>
    int flushImpl(T* out, int maxOutputFrames);
    void gather(int ch, const uint8_t* planar, size_t perCh, size_t pos, size_t len, uint8_t* dst) const;
    void runChannel(int ch, size_t nbytes, double* y);
    void init(int totalRatio, int numChannels, int filterTaps);
    void build(const dsd_decimator_plans::DecimatorPlan& plan);
    int admit(const uint8_t* dsdData, size_t dsdBytes, bool haveOut, int maxOutputFrames) const;   // 0 = admitted, else the refusal code

    const dsd_decimator_plans::DecimatorPlan* plan_ = nullptr;
    int totalRatio_ = 0;
    int numChannels_ = 0;
    Refusal refusal_ = Refusal::kNone;

    int bytesPerFrame_ = 1;
    int sliceFrames_ = 0;
    Lut lut_;
    std::vector<Fir> fir_;                               // stages 2..

    std::vector<uint8_t> hist_;                          // [ch][lut_.groups]: stage 1's last bytes
    std::vector<double> firHist_;                        // [ch][sum over fir stages of (n - 1)]
    std::vector<size_t> firHistOff_;                     // each fir stage's offset inside one channel's block
    size_t firHistPerCh_ = 0;
    std::vector<uint8_t> carry_;                         // [ch][bytesPerFrame_]: the carried partial frame
    size_t carryLen_ = 0;                                // bytes per channel carried (< bytesPerFrame_; exactly bytesPerFrame_ once flush has completed a partial frame)
    bool started_ = false;                               // any real byte accepted since reset()
    bool flushing_ = false;
    int flushOwed_ = 0;

    std::vector<uint8_t> work_;                          // shared scratch (all channels, one slice at a time)
    std::vector<std::vector<double>> stageBuf_;          // [fir stage]: [n - 1 history][incoming][pad]
    std::vector<double> y_;                              // one slice of final output, one channel
};

}  // namespace voxmachina
