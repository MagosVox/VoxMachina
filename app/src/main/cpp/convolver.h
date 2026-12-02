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

/**
 * Partitioned overlap-save convolution engine, computed in float64.
 *
 * Applies a user-supplied finite impulse response (FIR) of arbitrary length
 * to a real-valued PCM stream by decomposing the IR into fixed-size partitions,
 * transforming each partition once at create (in double-double, rounded once to double), transforming each input block with the
 * resampler-owned double-precision real FFT (resampler_fft::RealFft, linked unedited, forward only), and accumulating the
 * frequency-domain products across a rotating delay line (FDL); the inverse transform is the convolver-private compensated one. Produces
 * canonical time-domain convolution output with no warm-up latency beyond
 * the intrinsic block_size delay inherent in block processing.
 *
 * Whole-unit float64: the IR spectra, the FDL, the overlap, the accumulator and the transforms are all double, and
 * the multiply-accumulate is the spelled complex multiply (deep_simd.h) summed over the partitions in plain double, in a
 * fixed order (four-partition balanced tree sweeps, then the remainder in order): the same bits on every IEEE-754 platform
 * (built with -ffp-contract=off -fno-fast-math). The float entries widen once at the door and cast once at the exit; the
 * double entries do neither. -DEQUAL_DEPTH_SCALAR compiles the vector multiply-accumulate out to a scalar loop that
 * computes identical bits.
 *
 * Error-reducing measures: the IR partition spectra are computed at create
 * in double-double (dd_math.h) and rounded once; the sum over partitions is a four-way tree; each forward transform is
 * averaged with the transform of the time-reversed window (one extra real transform per channel per block; the inverse is not
 * averaged), and the inverse transform is the convolver-private compensated one (convolver_cfft.h,
 * about 0.43 u rms against RealFft's 1.85 u, at roughly 10x RealFft's cost per transform). Create costs about 8 ms on the host at 65,536 taps, stereo, block 256;
 * the process path allocates nothing.
 *
 * Doctrine: an instance is audio-thread-only at runtime; it has no atomics and no mutexes. Its IR lives in a ConvKernel (the IR
 * spectra of one (block, channels, taps) geometry), which is SWAPPABLE (arch.DSP.1(c)): a kernel is prepared
 * off the audio path (convolver_prepare_kernel, thread-safe, touching no live state) and committed in O(1) (convolver_commit_kernel: a
 * pointer exchange under the caller's lock). The FDL, the overlap and the head are KEPT across a commit; the retired kernel is handed back to
 * the caller, who frees it off the audio thread. The legacy entries (convolver_create, _double) size the FDL to the 65,536-tap cap at the block so a kernel of any
 * length up to it fits; the room's own entries (convolver_create_room, _double) size it to the room's own kernel, up to 131,072 taps
 * (kConvolverMaxRoomTaps), since a room never commits into a live state. The multiply-accumulate loop and the four-way tree run over the LIVE KERNEL's own partition count P, so a fresh build and
 * a swap give bit-identical output for the same kernel. A kernel is, by construction, the same bits however it is reached.
 * convolver_commit_kernel does NOT compare sample rates (the rate is informational to the convolver): the caller keys kernel to state by rate.
 * Who commits: a commit switches the filter at one block boundary, which is a step, so NO live change
 * commits. The room's live IR change, and the EQ's live graphic edit, are WARM FLIPS to a second state (convolver_warm_from_history, then
 * the Kotlin stage crossfade); the only commit left is the EQ's graphic plan with no live session (eq_commit_graphic_plan).
 *
 * Doctrine anchor: arch.DSP.1 arch.DSP.2
 *
 * Block-size + fft-size contract:
 *   - block_size = frames per process() call (default: 1024)
 *   - fft_size   = max(2 * block_size, resampler_fft::RealFft::kMinSize = 1024)
 *                  (block 1024 -> FFT 2048; the EQ's block 256 -> FFT 1024; any block <= 512 -> FFT 1024)
 *   - partition_count = ceil(ir_taps / (fft_size - block_size))
 *                     = ceil(ir_taps / block_size) at block 1024 (the room convolver: 4096 taps -> 4);
 *                       ceil(ir_taps / 768) at block 256 (the EQ's graphic path below 705.6 kHz: 32768 taps -> 43, 16384 taps -> 22)
 *   - each partition is fft_size - block_size taps (the longest segment the overlap-save window holds exactly),
 *     zero-padded to fft_size; the time-domain overlap holds the (fft_size - block_size) past input samples; the last
 *     block_size outputs of each inverse transform are the valid ones. A partition spans
 *     hop = (fft_size - block_size) / block_size input blocks, so the FDL holds (partition_count - 1) * hop + 1 input
 *     spectra. Block size and latency are unchanged by the FFT floor.
 *
 * IR format:
 *   - Mono IR (ir_channels = 1): applied identically to all signal channels
 *   - Stereo IR (ir_channels = 2): interleaved [L, R, L, R, ...], each channel
 *     applied to the matching signal channel
 *   - Signal channel_count may be 1 or 2
 *   - Stereo signal + mono IR: supported, IR is duplicated internally
 *   - Mono signal + stereo IR: rejected (degenerate case, use create() error)
 *
 * Memory model:
 *   - IR spectra and FDL slots are allocated at construction, freed at destroy; nothing is allocated on the audio thread
 *   - Let H = fft_size / 2 + 1 (the half-spectrum bins), C = signal channel_count, P = partition_count,
 *     S = (P - 1) * hop + 1 (the FDL's input spectra). Two split re/im pairs: ir_re, ir_im of P * C * H doubles each, and
 *     fdl_re, fdl_im of S * C * H doubles each; plus (fft_size - block_size) * C overlap doubles, one fft_size scratch
 *     block, an accumulator of 2 * H doubles, the reversed-twin scratch (fft_size + 2 * H doubles), the
 *     block-sized per-channel deinterleave scratch, and the RealFft object (RealFft::bytesFor(fft_size)).
 *   - Total spectra bytes = 2 * (P + S) * C * H * 8, with P the live kernel's partition count and S the FDL's slot count, which is fixed at
 *     create by the FDL's capacity: S = (P_cap - 1) * hop + 1 with P_cap = ceil(cap_taps / (fft_size - block_size)), cap_taps the 65,536-tap cap
 *     (convolver_create), the room's own tap count (convolver_create_room, up to 131,072), or the EQ's own tap count. The figures below are
 *     cap-sized: P = P_cap = S's own P. Stereo, 65536 taps:
 *       room convolver, block 1024: fft 2048, H = 1025, P = 64,  S = 64:  4,198,400 B (~4.2 MB)
 *       EQ graphic path, block 1024 (the EQ's choice at >= 705.6 kHz, where 65536 taps occur): the same cell, 4,198,400 B
 *       room convolver at its 131,072-tap top (the ceiling at every rate up to 384 kHz), block 1024: P = 128, S = 128: 8,396,800 B (~8.4 MB),
 *                                   and a smaller room costs less, since its FDL is sized to its own kernel
 *       EQ graphic path, block 256 (below 705.6 kHz; shown at 65536 taps for comparison only, no tier pairs them):
 *                                   fft 1024, H = 513,  P = 86,  S = 256: 5,614,272 B (~5.6 MB)
 *     (Block 256 still runs the 1024-point transform; the partition spans three blocks, so the IR spectra shrink to a third
 *     while the FDL keeps one spectrum per block of the reach. The EQ's rings are separate: 16 KiB input, 192 KiB output at 768 kHz.)
 *   - The EQ's 32768-tap tier (352.8 / 384 kHz, block 256): P = 43, S = 127, H = 513: 2,790,720 B (~2.8 MB).
 *   - The compensated inverse (convolver_cfft.h) holds its tables and scratch, allocated at create: about 72 * fft_size bytes
 *     (147 KiB at fft 2048, 74 KiB at fft 1024).
 *   - Create-time only, freed before return: the double-double IR transform holds about 48 * fft_size bytes (96 KiB at fft 2048), and
 *     the double-double twiddle table, built ONCE per instance and read by both transforms, about 16 * fft_size bytes.
 *
 * Create refuses (returns nullptr, logs under tag "Convolver") an IR holding any non-finite tap (NaN or infinity) in addition to the
 * invalid-parameter and allocation-failure cases; the Kotlin callers treat a null handle as a construction failure.
 */

/** Maximum per-channel IR length (in samples) accepted by convolver_create, convolver_create_double and convolver_prepare_kernel*.
 *  Sized for the 705.6/768 kHz tier (65536 taps). Callers that
 *  enforce their own tap-count ceiling (e.g. EQ_FIR_MAX_TAPS in eq_processor.h)
 *  must equal this value — use a static_assert to keep them in sync. The EQ's limit; the room's own is kConvolverMaxRoomTaps. */
static constexpr int kConvolverMaxIrTaps = 65536;

/** Maximum per-channel IR length (in samples) the ROOM's entries (convolver_create_room, _double) accept: 131,072 = 2^17, the top of the
 *  room's rate-aware ceiling (Kotlin `ceiling(rate)` = min(131072, 65536 * 768000 / rate)), and the most the peak measurer admits
 *  (131,072 * 8 = 2^20 = RealFft::kMaxSize). The EQ does not read it: its constants and static asserts stay on kConvolverMaxIrTaps. */
static constexpr int kConvolverMaxRoomTaps = 131072;

struct ConvolverState;  // opaque, defined in convolver.cpp
struct ConvKernel;      // opaque, defined in convolver.cpp: the IR spectra of one geometry, the swappable part of a convolver

/**
 * Create and fully initialize a convolver with the IR pre-loaded.
 *
 * Validates parameters, allocates all buffers, precomputes per-partition IR
 * spectra via the double real FFT, and zeros the FDL + overlap buffers. On
 * success the returned state is ready for immediate convolver_process calls.
 *
 * @param sample_rate_hz  Sample rate of the signal path (informational; the
 *                        convolver itself does not resample. The caller is
 *                        responsible for ensuring IR and signal rates match).
 * @param channel_count   Signal channel count (1 = mono, 2 = stereo)
 * @param block_size      Frames per process call. Must be a power of 2, >= 16.
 *                        Default: 1024.
 * @param ir_data         IR sample data. Interleaved if ir_channels == 2
 *                        (L, R, L, R, ...). Length ir_taps * ir_channels.
 * @param ir_taps         Per-channel IR length in samples. Must be >= 1 and
 *                        <= kConvolverMaxIrTaps.
 * @param ir_channels     IR channel count. Must be 1 or 2, and either equal
 *                        to channel_count or (for mono IR + stereo signal) 1.
 * @return                Opaque state handle on success, nullptr on invalid
 *                        parameters, a non-finite IR tap, or allocation failure.
 *
 * The float entry widens the IR to double once, here (cold path), and holds no float copy afterwards.
 */
ConvolverState* convolver_create(int sample_rate_hz,
                                 int channel_count,
                                 int block_size,
                                 const float* ir_data,
                                 int ir_taps,
                                 int ir_channels);

/** The double face of convolver_create: identical contract, the IR taken as float64 (the EQ's graphic path builds its kernel through convolver_prepare_kernel_double_gain and convolver_create_from_kernel; this face has no production caller: the native tests use it). The legacy entries, convolver_create and _double, are kept as the frozen reference geometry; rooms go through convolver_create_room / _double. */
ConvolverState* convolver_create_double(int sample_rate_hz,
                                        int channel_count,
                                        int block_size,
                                        const double* ir_data,
                                        int ir_taps,
                                        int ir_channels);

/**
 * The room's entries: the same contract as convolver_create / convolver_create_double, through the room's own door. The kernel is prepared
 * (convolver_prepare_kernel's validation, with the longest IR kConvolverMaxRoomTaps), its peak gain is measured exactly as in convolver_create,
 * and the state is built with convolver_create_from_kernel's construction at fdl_taps = ir_taps: the FDL is sized to the room's own kernel.
 * ir_taps in [1, kConvolverMaxRoomTaps]. The Kotlin room convolver (both lanes' nativeCreate) is routed here.
 */
ConvolverState* convolver_create_room(int sample_rate_hz,
                                      int channel_count,
                                      int block_size,
                                      const float* ir_data,
                                      int ir_taps,
                                      int ir_channels);
ConvolverState* convolver_create_room_double(int sample_rate_hz,
                                             int channel_count,
                                             int block_size,
                                             const double* ir_data,
                                             int ir_taps,
                                             int ir_channels);

/**
 * Prepare a kernel: validate, then transform the IR into its partition spectra (double-double, rounded once), for the geometry
 * (sample_rate_hz, channel_count, block_size, ir_taps, ir_channels). THREAD-SAFE and it touches no live state: call it on any thread.
 * Returns nullptr on invalid parameters, a non-finite tap or an allocation failure (the same refusals as convolver_create).
 * The float overload widens the IR once; the double overload takes it as is. The caller owns the result until it is committed
 * (convolver_commit_kernel, success) or freed (convolver_kernel_free).
 */
ConvKernel* convolver_prepare_kernel(int sample_rate_hz, int channel_count, int block_size,
                                     const float* ir_data, int ir_taps, int ir_channels);
ConvKernel* convolver_prepare_kernel_double(int sample_rate_hz, int channel_count, int block_size,
                                            const double* ir_data, int ir_taps, int ir_channels);

/**
 * The double overload with a GAIN FOLDED INTO THE KERNEL: each tap is multiplied by `gain` in double-double before the transform, and the
 * product is rounded once, with the spectrum (the graphic EQ's pre-gain fold). gain == 1.0 is exactly convolver_prepare_kernel_double.
 * A non-finite gain is refused (nullptr).
 */
ConvKernel* convolver_prepare_kernel_double_gain(int sample_rate_hz, int channel_count, int block_size,
                                                 const double* ir_data, int ir_taps, int ir_channels, double gain);

/** Free a kernel that is not owned by a convolver (a refused or retired one). nullptr is a no-op. Any thread, off the audio thread. */
void convolver_kernel_free(ConvKernel* kernel);

/** Taps and block a kernel was prepared for (0 for nullptr). */
int convolver_kernel_taps(const ConvKernel* kernel);
int convolver_kernel_block(const ConvKernel* kernel);

/**
 * Create a convolver around a prepared kernel, with the FDL sized for an IR of up to `fdl_taps` taps at the kernel's block
 * (fdl_taps in [kernel taps, kConvolverMaxIrTaps]). On success the convolver OWNS the kernel and returns non-null; on failure it returns
 * nullptr and the kernel stays with the caller. convolver_create / convolver_create_double use fdl_taps = kConvolverMaxIrTaps (any kernel up to it
 * at the block can be committed); the room's entries (convolver_create_room) use fdl_taps = their own kernel's taps, up to kConvolverMaxRoomTaps; the
 * EQ's graphic path uses its own fixed tap count. This door admits fdl_taps up to kConvolverMaxIrTaps only; the room's higher reach is its own entries'.
 */
ConvolverState* convolver_create_from_kernel(ConvKernel* kernel, int fdl_taps);

/**
 * Hot swap: make `kernel` the live kernel, in O(1) and without allocating. The FDL, the overlap and the head are kept, so the next block
 * is convolved with the new kernel against the same input history. Returns 0 on success: the convolver now owns `kernel`, and *out_old
 * receives the retired kernel, which the caller frees off the audio thread. Returns nonzero (the caller still owns `kernel`, *out_old is
 * untouched) when: the arguments are null or the kernel is already live (-1); the block or the channel count differ (1); the kernel's
 * partition count exceeds the FDL's capacity (2). The caller serialises this against convolver_process (the Kotlin nativeCallLock).
 */
int convolver_commit_kernel(ConvolverState* state, ConvKernel* kernel, ConvKernel** out_old);

/**
 * Fill the FDL and the overlap from INPUT HISTORY by forward transforms only, so a freshly built convolver continues as if it had run over
 * that history. `interleaved` holds `frames` frames of the signal (state channel count), the most recent last; the next process call
 * receives the frames that follow the last history frame. Frames before the start of the history count as silence. The fill is bounded:
 * each call does at most `max_units` units (one unit = one history block's spectrum, all channels) and returns the units REMAINING
 * (0 = the fill is complete). The caller passes the same history on every call of one fill. The first call after create, reset or
 * a completed fill begins a new fill (it clears the FDL and the overlap). Reads the LIVE kernel's reach: (P - 1) R history blocks.
 * Pacing thread only, like process. A reset during a fill abandons it. The warm reaches only the kernel that is live when it runs: a commit
 * to a LONGER kernel afterwards finds the history beyond that reach cold (silence), so its tail fills in over the following blocks.
 */
int convolver_warm_from_history(ConvolverState* state, const float* interleaved, int frames, int max_units);

/**
 * Release the convolver and all associated buffers (the live kernel included).
 */
void convolver_destroy(ConvolverState* state);

/**
 * Process exactly block_size frames of audio in place.
 *
 * The caller provides an interleaved float32 buffer of length
 * (frames * channel_count). The convolution is applied in place: on return
 * the buffer holds the filtered output. No warm-up latency beyond the
 * intrinsic block_size; the output for block i depends only on input
 * blocks [0..i]. The block is widened to double on the way in, convolved in
 * double, and cast to float once on the way out (preallocated scratch).
 *
 * Preconditions: state != nullptr, state was returned by convolver_create,
 * frames == state->block_size (enforced in debug builds).
 *
 * Audio-thread-only. Not thread-safe with respect to convolver_destroy.
 */
void convolver_process(ConvolverState* state, float* buffer, int frames);

/** The double face of convolver_process: the same block, interleaved float64 in and out, no widening and no cast. */
void convolver_process_double(ConvolverState* state, double* buffer, int frames);

/**
 * Clear the filter state — zero the FDL slots and the time-domain overlap
 * buffer. The IR spectra are NOT modified. Called on seek so the filter
 * does not carry audio from before the seek into the new position.
 *
 * Audio-thread-only.
 */
void convolver_reset(ConvolverState* state);

// ---- Diagnostics (read-only; under the commit lock: see below) --------------

/** Diagnostics read the LIVE kernel, which a commit exchanges: they are NOT safe against a concurrent convolver_commit_kernel. Call them under
 *  the lock that serialises commit (the Kotlin nativeCallLock), like process.
 *
 *  Number of IR partitions of the LIVE kernel (= ceil(ir_taps / (fft_size - block_size)); at block 1024 this is ceil(ir_taps / block_size)). */
int convolver_get_partition_count(const ConvolverState* state);

/** Per-channel IR length in samples, as passed to convolver_create. */
int convolver_get_ir_taps(const ConvolverState* state);

/** Signal channel count the convolver was built for (0 for nullptr). */
int convolver_get_channel_count(const ConvolverState* state);

/**
 * The room kernel's peak gain: 20 * log10(max|H(f)|) over the kernel's frequency response (the maximum over channels), measured in
 * double by compute_kernel_peak_gain_db at convolver_create / convolver_create_double and cast to float. It is a readout and drives
 * nothing. Returns -INFINITY if the IR is all-zero. (A kernel prepared for the graphic EQ is not measured; the EQ does not read this.)
 */
float convolver_get_peak_ir_gain_db(const ConvolverState* state);

/**
 * The frequency of that peak as a fraction of the sample rate (k/n of the measurement's padded transform; DC 0, Nyquist 0.5), measured
 * with the dB. NaN if the IR is all-zero, or the kernel was not measured as a room's (the graphic EQ's), or the state is null.
 * The caller multiplies by the convolver's own sample rate.
 */
float convolver_get_peak_ir_frequency_fraction(const ConvolverState* state);
