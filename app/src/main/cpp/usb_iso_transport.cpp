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

/**
 * Native USB isochronous transport for Vox Machina Secundus.
 *
 * A dumb byte mover with packetization. It receives StreamSpec-derived
 * parameters and packed bytes from Kotlin. It does not parse descriptors,
 * choose formats, or reinterpret payloads.
 *
 * Core patterns:
 *   - Packet-remainder accumulator for smooth frame distribution
 *   - URB allocate/submit/reap cycle
 *   - EBUSY retry on submit
 *   - Disciplined teardown: halt → discard → reap → alt0 → settle → close
 */

#include <jni.h>
#include <android/log.h>
#include "set_interface_retry.h"
#include "luminous_ring.h"   // the USB worker's display tap
namespace luminous = voxmachina::luminous;
#include <algorithm>
#include <cassert>
#include <cstring>
#include <cfloat>
#include <cstdlib>
#include <climits>
#include <cstdio>
#include <cmath>
#include <cerrno>
#include <string>
#include <deque>
#include <vector>
#include <mutex>
#include <atomic>
#include <thread>
#include <condition_variable>
#include <chrono>
#include <ctime>
#include <unistd.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/ioctl.h>
#include <linux/usb/ch9.h>
#include <linux/usbdevice_fs.h>

// Guard the layout assumption behind
// reinterpret_cast<unsigned int*>(&si)[0] for usbdevfs_setinterface.
// The first field is `unsigned int interface` — a C++ keyword, so direct
// field access is impossible. This static_assert ensures the cast is safe.
static_assert(offsetof(usbdevfs_setinterface, altsetting) == sizeof(unsigned int),
    "usbdevfs_setinterface layout changed — reinterpret_cast assumes interface is first field");

#define LOG_TAG "VoxTransport"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// =====================================================================
// Constants
// =====================================================================

/**
 * Maximum number of isochronous OUT URBs in flight simultaneously.
 * Each URB carries up to kMaxIsoPacketsPerUrb packets. At 48kHz/24-bit
 * stereo (6 frames/pkt, 36 bytes/pkt), one full URB = 64 × 36 = 2304 bytes
 * = 384 frames = 8ms. 40 URBs = 320ms capacity (byte cap binds first).
 *
 * Sized to ensure the URB count never becomes the binding constraint
 * before kMaxInflightMs (100 ms, every sync type). Must satisfy:
 * g_active_queue_depth × bytesPerUrb >= sampleRate × bytesPerFrame × kMaxInflightMs / 1000.
 */
static constexpr int kIsoQueueDepthDefault = 40;
// Active queue depth — set at open time from the budget-derived in-flight cap (default until then).
static int g_active_queue_depth = kIsoQueueDepthDefault;

/**
 * Maximum wall-clock milliseconds of audio data permitted in the kernel
 * URB queue, for every sync type. This is the primary cap on kernel-side
 * buffering depth, and the ceiling nativeOpenIsoOutput clamps the budget's
 * figure to. It equals Kotlin's TransportBudget.MAX_INFLIGHT_MS (a source pin
 * keeps the two equal).
 *
 * 100 ms: in-flight depth and reservoir depth should not stack. The reservoir
 * absorbs userspace stalls (GC pauses, CPU frequency transitions, background
 * app transitions) because every sync type runs the native worker over it;
 * once submitted to the kernel, URBs are sent on the USB bus schedule
 * regardless of userspace thread state.
 *
 * Backpressure self-regulates: the pacing loop delivers at real-time rate,
 * the device consumes at real-time rate, so the inflight level oscillates
 * around a steady baseline. This cap is a safety ceiling, not the
 * rate-control mechanism.
 */
static constexpr int kMaxInflightMs = 100;
// Budget-derived in-flight cap. Set at open time from Kotlin, clamped to [1, kMaxInflightMs].
static int g_max_inflight_ms = kMaxInflightMs;  // Default until the budget arrives
/**
 * Packets per URB. Latency granularity varies by bInterval:
 *   bInterval=1: 64 × 125µs = 8ms per URB
 *   bInterval=2: 64 × 250µs = 16ms per URB
 *   bInterval=4: 64 × 1ms   = 64ms per URB
 */
static constexpr int kMaxIsoPacketsPerUrb = 64;
static constexpr int kSubmitRetryMax = 5;
static constexpr int kSubmitRetryDelayUs = 2000;  // 2ms

// Settle delay after every SET_INTERFACE, alt 0 included — names the Linux
// QUIRK_FLAG_IFACE_DELAY precedent (msleep(50) after every usb_set_interface,
// TEAC UD-501/503, Playback Designs, GHW-123P, SPACETOUCH) for devices that
// need time to unwind a streaming path after alt 0. Field evidence: a UAC2
// dongle that latches the wrong word width when the next alt select follows
// alt 0 too quickly.
static constexpr int kAltIdleSettleMs = 50;

// Reset-path only. Overwritten at open by Kotlin-resolved packet rate.
// Never used for active transport. Safe to be wrong — it's a placeholder.
static constexpr int kDefaultPacketRateHz = 1000;

// =====================================================================
// URB slot
// =====================================================================

struct IsoUrbSlot {
    usbdevfs_urb* urb;
    unsigned char* buffer;
    int expected_length;
    bool submitted;
    int source_bytes;  // bytes of source audio (0 for silence URBs)
};

// =====================================================================
// Global transport state (mutex-protected)
// =====================================================================

static std::mutex g_transport_mutex;

// Atomics for pre-lock reads in write paths (lines 4101, 4208).
// Write paths intentionally skip g_transport_mutex to avoid deadlock with
// the reservoir — these atomics make the unlocked reads safe.
static std::atomic<bool> g_transport_open{false};
static std::atomic<int>  g_device_fd{-1};

// Stream geometry (from Kotlin, via StreamSpec + DescriptorProfile)
static int g_interface_number = -1;
static int g_alternate_setting = -1;
static int g_endpoint_address = -1;
static int g_feedback_endpoint_address = -1;
static int g_feedback_max_packet_size = 0;  // Descriptor wMaxPacketSize (0 = not available)
static int g_endpoint_sync_type = -1;
static int g_max_packet_size = 0;
static int g_sample_rate_hz = 0;
static int g_channel_count = 0;
static int g_subslot_size = 0;
static int g_bytes_per_frame = 0;
static int g_endpoint_interval = 1;

// UAC2 clock source (for SET_CUR sample rate)
static int g_clock_source_id = -1;
static int g_ac_interface_number = -1;
static bool g_set_cur_succeeded = false;

static int g_packet_period_hz = kDefaultPacketRateHz;
static int g_stream_frame_remainder = 0;

static std::vector<IsoUrbSlot*> g_iso_in_flight_urbs;

static std::atomic<bool> g_teardown_pending{false};

static long long g_diag_bytes_written = 0;
static long long g_diag_frames_written = 0;
static long long g_diag_write_count = 0;
static int g_diag_last_packet_length = 0;
static int g_diag_urbs_submitted = 0;
static int g_diag_urbs_completed = 0;
static int g_diag_submit_failures = 0;
static int g_diag_reap_failures = 0;
// Atomic: read by nativeGetPipelineDepthBytes() from JNI thread without transport mutex.
// Written under g_transport_mutex on submit/reap. Atomic prevents torn reads.
static std::atomic<int> g_diag_inflight_bytes{0};
// Source-only in-flight bytes (silence excluded). Read by
// nativeGetSourceDepthBytes() from JNI thread without transport mutex.
// Written under g_transport_mutex at submit/reap. Atomic prevents torn reads.
//
// Maintenance contract:
//   Adjusted at TWO sites + ONE reset:
//     (a) SubmitIsoUrb success: += slot->source_bytes
//     (b) ProcessReapedOutUrb:  -= (*it)->source_bytes
//     (c) ResetDiagnosticsLocked: = 0
//   Cancel/drain paths (CancelInFlightUrbs, DrainInFlightUrbsLocked) inherit
//   symmetric decrement through ProcessReapedOutUrb dispatch where reap
//   succeeds. Wedge-retain (CancelInFlightUrbs retain-without-reap) and
//   drain-wedge (DrainInFlightUrbsLocked retain-stale-slots) paths are
//   covered by ResetDiagnosticsLocked (end of this ResetTransportLocked, and again
//   at next open) — they zero before the next session counts —
//   they are NOT per-slot decrement sites. This matches the existing
//   g_diag_inflight_bytes posture exactly; the symmetry holds by inheritance.
//
//   New URB-discard paths added in future MUST decrement both counters
//   symmetrically. Failure to update g_inflight_source_bytes on such a path
//   silently restores the FS-UAC1 regime-break EOS wedge.
static std::atomic<int> g_inflight_source_bytes{0};
// In-flight URB count, atomic sibling of g_diag_inflight_bytes / g_inflight_source_bytes.
// Read by nativeGetInflightUrbCount() from JNI thread without transport mutex.
// Written under g_transport_mutex at submit/reap. Atomic prevents the formal
// data race that bare g_iso_in_flight_urbs.size() would carry (concurrent
// push_back/erase under the mutex while the JNI thread reads size() without
// it = UB per C++ memory model on the std::vector container). Same maintenance
// contract as the two byte counters above — TWO sites + ONE reset.
static std::atomic<int> g_diag_inflight_urb_count{0};
static bool g_diag_first_urb_logged = false;

static std::string g_last_error;

// =====================================================================
// Feedback endpoint — active rate following
// =====================================================================
// Active rate correction is implemented. The DAC's async feedback endpoint
// is reaped continuously, its reported oscillator rate (16.16 high-speed /
// 10.14 full-speed fixed-point) is decoded to Hz, and the trust state machine
// below steers iso packet cadence (ComputeNextIsoPacketLengthLocked) to track
// the DAC's true crystal. Nominal integer pacing is the always-ready fallback
// whenever feedback is untrusted. The submit / reap / resubmit infrastructure
// here is the transport that carries it.

static constexpr int kFeedbackQueueDepth = 4;
// Maximum feedback buffer (4 bytes covers both USB speed classes).
// Actual URB packet length set at init from Kotlin-resolved feedbackPacketSize.
static constexpr int kFeedbackBufferSize = 4;

struct FeedbackUrbSlot {
    usbdevfs_urb* urb;
    unsigned char buffer[kFeedbackBufferSize];
    bool submitted;
    // Capture-stream reading only: the heap buffer that urb->buffer points at, and the packet count of the
    // URB. nullptr / 1 for an explicit-feedback slot, whose URB reads `buffer` above.
    unsigned char* heap_buffer;
    int packet_count;
};


static FeedbackUrbSlot g_feedback_slots[kFeedbackQueueDepth];
static bool            g_feedback_drain_active   = false;
static long long       g_diag_feedback_submitted = 0;
static long long       g_diag_feedback_reaped    = 0;
static long long       g_diag_feedback_anomalies = 0;
static long long       g_diag_feedback_empty_reaps = 0;
static int             g_diag_feedback_last_errno = 0;
// Last arrived feedback payload length in
// bytes. 0 until the first non-empty reap; then the last arrived length (may
// differ from the declared/requested width on a width-lying device).
static int             g_diag_feedback_width_arrived = 0;
static int             g_feedback_packet_size_actual = 0;
static int             g_feedback_packet_size_from_kotlin = 4;  // Resolved by Kotlin from speed class
static int             g_feedback_endpoint_interval = 1;

// Feedback-driven adaptive pacing.
// Smoothed DAC oscillator rate in Hz × 65536 fixed-point.
// Written by feedback reap path (under transport mutex), read by JNI diagnostics.
static std::atomic<int64_t> g_feedback_rate_q16{0};
static double               g_feedback_smoothed = 0.0;

// Feedback trust state — runtime-earned, held for the life of the transport
// open (a one-way latch — once set
// true, never set false again until the next transport open's reset).
// Trust gates the adaptive accumulator in ComputeNextIsoPacketLengthLocked().
static bool   g_feedback_trusted = false;
static int    g_feedback_anomaly_streak = 0;   // Consecutive out-of-band samples
// In-band samples toward convergence. Zeroed only by (1) a kTrustLossThreshold-run of
// pre-trust anomalies (band-rejection branch below — a sparse anomaly
// streak below the threshold leaves it untouched), (2) a re-lock on a
// DIFFERENT shift than the one this credit accrued under (the lock
// site below — a re-lock on the SAME shift keeps it), or (3) a fresh
// transport open (ResetFeedbackTrustStateLocked). Trust is
// a one-way latch, so there is NO trust-loss zeroer — clauses (1) and (2)
// both fire pre-trust only.
static int    g_convergence_count = 0;
// The shift under which g_convergence_count's current credit accrued
// (0 at open). Compared at every lock-establishing sample; see the lock
// site in ProcessFeedbackSampleLocked.
static int    g_convergence_shift = 0;
static double g_adaptive_accumulator = 0.0;    // Feedback-driven packet accumulator

// =====================================================================
// Answering mode — the feedback drain read a second way
// =====================================================================
// A UAC2 playback alt with an asynchronous OUT endpoint and no feedback endpoint can be answered by the
// device's own capture stream (implicit feedback, USB 2.0 §5.12.4.3). In this mode the existing drain slots
// point at the capture IN endpoint instead of a feedback endpoint; each reaped capture URB yields ONE rate
// sample (frames per packet x packet rate over its good packets) that enters the band, smoothing,
// convergence and trust body (ApplyFeedbackRateLocked) exactly as an explicit sample does. The sizer is
// untouched. The capture payload is never read: only each packet's length is used.
//
// Every one of these is inert unless g_answering_mode is true. g_answering_mode is true only when
// nativeOpenIsoOutput was called with answering_permitted == 1 and complete capture geometry, the capture slots
// were allocated, and the capture alt select succeeded: the mode is armed exactly when the alt is selected.
static constexpr int kAnsweringWindowMs = 16;            // length of one capture URB
static constexpr int kAnsweringMaxPacketsPerUrb = 128;   // usbfs ceiling per isochronous URB
// Largest fractional clock error a capture window can lawfully show: +-500 ppm for the host (USB 2.0 7.1.11)
// plus +-500 ppm for the device crystal.
static constexpr double kCaptureWindowClockErrorFraction = 0.001;
static constexpr int kCaptureMaxPacketLimit = 3072;      // 3 x 1024: the most a high-speed isochronous endpoint carries per interval
// Cause code reported at diagnostics index 37.
static constexpr int kAnsweringOff = 0;                  // no source, or not armed by Kotlin
static constexpr int kAnsweringArmed = 1;                // following the capture stream
static constexpr int kAnsweringAltRefused = 2;           // capture geometry incomplete, or the alt select was refused
static constexpr int kAnsweringAllocFailed = 3;          // the capture slots could not be allocated
static constexpr int kAnsweringSubmitRefused = 4;        // a capture SUBMITURB was refused: disarmed for this open
static int  g_answering_cause = kAnsweringOff;
static bool g_answering_mode = false;                    // armed and following the capture stream
static int  g_capture_interface = -1;                    // >= 0 while the capture alt is held (alt 0 is owed at close)
static int  g_capture_endpoint_address = -1;
static int  g_capture_max_packet_size = 0;               // wMaxPacketSize of the chosen capture alt, bytes per interval
static int  g_capture_bytes_per_frame = 0;
static bool g_answering_started = false;                 // first full window seen; samples are taken from then on
static bool g_answering_first_reap_logged = false;       // one-shot step log, per open

// The capture slots, allocated before the capture alt is selected and committed to the drain slots only once the
// select succeeded (a refused select frees them, never submitted).
struct AnsweringStage {
    usbdevfs_urb* urbs[kFeedbackQueueDepth];
    unsigned char* buffers[kFeedbackQueueDepth];
    int packets;
    int buffer_size;
    bool staged;
};
static AnsweringStage g_answering_stage = {};

static void FreeAnsweringStageLocked() {
    if (!g_answering_stage.staged) return;
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        free(g_answering_stage.urbs[i]);
        free(g_answering_stage.buffers[i]);
        g_answering_stage.urbs[i] = nullptr;
        g_answering_stage.buffers[i] = nullptr;
    }
    g_answering_stage.staged = false;
}

// Per-open reset of the whole answering state; called by the transport reset and by the partial-open cleanup.
// Slots already committed to the drain are owned by TeardownFeedbackDrainLocked, never freed here.
static void ResetAnsweringStateLocked() {
    FreeAnsweringStageLocked();
    g_answering_cause = kAnsweringOff;
    g_answering_mode = false;
    g_capture_interface = -1;
    g_capture_endpoint_address = -1;
    g_capture_max_packet_size = 0;
    g_capture_bytes_per_frame = 0;
    g_answering_started = false;
    g_answering_first_reap_logged = false;
}

static constexpr int    kConvergenceThreshold = 64;     // Valid samples before trust
// Trust, once granted, is a one-way latch for the life of the transport open — there is no
// anomaly-driven trust-LOSS site for this constant to gate (the one mid-open trust reset is
// DisarmAnsweringLocked, capture source only), only the pre-trust
// convergence-break reset below (a ≥16-run of consecutive pre-trust
// anomalies zeroes convergence progress). This constant has exactly one job.
static constexpr int    kTrustLossThreshold = 16;       // Consecutive pre-trust anomalies
                                                          // that reset convergence progress.
static constexpr double kFeedbackBandPercent = 0.02;    // ±2% of nominal

// =====================================================================
// Interpretation discovery + lock,
// bounded re-arm with a per-session latch.
// =====================================================================
// Per-session state machine that resolves the two silent failure modes the
// declared-width/declared-units decode (below) cannot see: a device whose
// feedback packet arrives at a different length than declared (this needs no
// discovery), or arrives at the declared length but in different
// units (discovery cures this — only when permitted). Permitted
// only for a session whose clock readback matched
// (computeFeedbackDiscoveryPermitted, PacedStreamingSession.kt) — so a
// discovered shift is never the sole rate witness for a readback-null
// session.
static constexpr int kFeedbackDiscoveryNotPermitted = 0;
static constexpr int kFeedbackDiscoveryUndiscovered = 1;
static constexpr int kFeedbackDiscoveryLocked       = 2;
// Discovery cycles only between NOT_PERMITTED/UNDISCOVERED/LOCKED for the life of an open.
static int  g_feedback_discovery = kFeedbackDiscoveryNotPermitted;
static int  g_feedback_shift = 0;                    // Locked octave shift; 0 = declared interpretation
// 2^g_feedback_shift, cached once at lock instead of
// recomputed with std::exp2 on every sample — the shift is constant between
// a lock and a re-arm, so the per-sample multiply needs no transcendental
// call. Kept in lockstep with g_feedback_shift: set together at lock (below),
// reset together to (0, 1.0) wherever the shift returns to declared
// interpretation (ResetFeedbackTrustStateLocked, the bare re-arm).
static double g_feedback_shift_factor = 1.0;
static bool g_feedback_discovery_permitted = false;  // From JNI (Kotlin-decided)
static constexpr int kMaxShift = 5;                  // 2^-5..2^+5 candidate search (×32 total span)
static constexpr int kNoShiftFound = -1000000;       // DiscoverFeedbackShift sentinel — outside [-5,5]

// Trust is a one-way latch: once `g_feedback_trusted` is set true it is never set
// false again for the life of the transport open, with one exception: DisarmAnsweringLocked
// (a refused capture submit, capture source only) resets it and the sizer returns to the nominal
// rate. An explicit feedback source never loses trust. A trusted rejection
// updates diagnostics only (`g_diag_feedback_anomalies`) and holds the last
// accepted `g_feedback_smoothed` value — the sizer keeps pacing on it. The
// pre-trust bare re-arm (in the band-rejection branch below) still fires while
// `!g_feedback_trusted`.

// =====================================================================
// Transport strategy + native reservoir
// =====================================================================

// Transport strategy — selected at open, static for session lifetime.
// All sync types run STRATEGY_RESERVOIR today (see the unconditional
// assignment in nativeOpenIsoOutput); STRATEGY_INLINE is retained dormant
// infrastructure, not a live per-sync-type routing distinction.
static constexpr int STRATEGY_INLINE    = 0;  // Dormant — direct submit/reap from JNI thread
static constexpr int STRATEGY_RESERVOIR = 1;  // Live for every sync type: native reservoir + worker thread
static int g_transport_strategy = STRATEGY_INLINE;

// Post-reservoir gain multiplication.
// Gain applied per-sample after ReadFromReservoir(), before URB submit.
// g_gain_applicable gated by pipeline domain at open time (defense-in-depth).
// Integer bypass + DVC sessions also reach this stage —
// the same gain math serves both float-derived integer and pure integer bypass.
//
// Channel balance: g_gain is a per-channel pair. Each channel carries its own atomic gain factor. The
// Kotlin side composes (dvc × ducking × balance_left) into g_gain_left and
// (dvc × ducking × balance_right) into g_gain_right. Scalar DVC (no balance)
// continues to behave as a uniform attenuation by setting both halves to the
// same value. For mono playback (channels == 1), only g_gain_left is consulted;
// the Kotlin side ensures balance_right is never composed into a mono session.
static std::atomic<float> g_gain_left{1.0f};
static std::atomic<float> g_gain_right{1.0f};
// The normalization factor
// (ReplayGain / measured loudness, one scalar, identical across channels) is
// split OUT of the composed lever pair above. The Kotlin side does not fold
// it into g_gain_left/right; it is written here, either live
// (nativeSetNormalization) or staged behind the reservoir on a byte threshold
// (nativeStageNormalizationAtBoundary → g_pending_norm, promoted by the worker
// at assembly when the drain cursor reaches the threshold). ApplyGain reads
// the EFFECTIVE gain = lever × g_norm_live per channel. Float product order
// is lever × norm so that when the factor is exactly 1.0f the effective gain
// is bit-identical to the lever (IEEE-754: x * 1.0f == x exactly) and the
// unity bypass / dither / clamp arms behave exactly as without it.
// The factor travels with its CEILING as one unit. g_norm_live packs the
// pair into ONE 64-bit atomic (low 32 bits = factor, high 32 = ceiling, each a float's bits), so ApplyGain's
// single load can never see a new factor with an old ceiling. The ceiling bounds the factor against the
// lever pair at the combination point: norm_eff = min(factor, ceiling / max(gL, gR)). kNormCeilingNone
// (FLT_MAX) is the sentinel for "no ceiling": it passes bit-exactly, so cuts, SafeDuck, REPLAYGAIN and
// NONE stay unbounded and the unity bypass is untouched.
static constexpr float kNormCeilingNone = FLT_MAX;
static inline uint64_t PackNorm(float factor, float ceiling) {
    uint32_t f, c;
    std::memcpy(&f, &factor, sizeof f);
    std::memcpy(&c, &ceiling, sizeof c);
    return (static_cast<uint64_t>(c) << 32) | f;
}
static inline void UnpackNorm(uint64_t packed, float* factor, float* ceiling) {
    const uint32_t f = static_cast<uint32_t>(packed & 0xFFFFFFFFu);
    const uint32_t c = static_cast<uint32_t>(packed >> 32);
    std::memcpy(factor, &f, sizeof *factor);
    std::memcpy(ceiling, &c, sizeof *ceiling);
}
static std::atomic<uint64_t> g_norm_live{PackNorm(1.0f, kNormCeilingNone)};
static_assert(std::atomic<uint64_t>::is_always_lock_free, "the packed (factor, ceiling) pair must be a lock-free atomic");
// The audio-focus duck's linear scale (GainController.duck(), nativeSetDuckScale), default 1.0. The lever pair
// (g_gain_left / g_gain_right) INCLUDES the duck; this scale lets the ceiling bound be formed against the lever
// WITHOUT it, so the duck is applied in full AFTER the bound: product = duck x min(user x F, C), never refunded.
static std::atomic<float> g_duck_scale{1.0f};

// THE ONE FORMATION of the effective per-channel gain (ApplyGain, the diagnostics and the harness probe all call it).
//   engaged:     the louder channel gets EXACTLY ceiling x duck, the other that x (lever_other / lever_max):
//                the shared factor is bounded, the L/R ratio is kept to float precision, and a 1.0 ceiling
//                at duck 1.0 lands exactly 1.0 (a deterministic unity bypass), never an ulp over the ceiling.
//   not engaged: lever x norm, bit-for-bit as without a ceiling (the sentinel FLT_MAX never engages).
// Engaged exactly when limit = ceiling x duck / max(gL, gR) < norm, i.e. user x norm > ceiling. A muted or NaN
// pair (max <= 0, or NaN: one NaN lever makes max fall to the other channel) skips the bound.
// Tear safety: the duck scale d and the lever (u x d) are two stores. A scale older than the lever, or newer, gives
// product <= lever x limit = ceiling x d_stored <= ceiling because d <= 1 (sanitized): a transient tear can only
// under-duck (the new duck not yet in the bound) or over-attenuate, never exceed the ceiling.
static inline void FormEffectiveGains(float norm, float ceiling, float duck_scale,
                                      float lever_left, float lever_right,
                                      float* gain_left, float* gain_right) {
    if (ceiling < kNormCeilingNone) {
        const bool left_louder = lever_left > lever_right;
        const float lever_max = left_louder ? lever_left : lever_right;
        if (lever_max > 0.0f && ceiling * duck_scale / lever_max < norm) {
            const float bound = ceiling * duck_scale;                 // the louder channel's exact gain
            if (left_louder) {
                *gain_left = bound;
                *gain_right = bound * (lever_right / lever_left);
            } else {
                *gain_right = bound;
                *gain_left = bound * (lever_left / lever_right);
            }
            return;
        }
    }
    *gain_left = lever_left * norm;
    *gain_right = lever_right * norm;
}
static bool g_gain_applicable = false;  // true only for PCM domains (FLOAT32/INTEGER)
static int g_gain_shift_bits = 0;       // All formats with g_gain_shift_bits > 0; see NativeUsbByteSink.gainShiftBits() for the full table (S24_IN_32→8, S16_IN_S24_3LE→8, S16_IN_4BYTE_SUBSLOT→16). All others: 0.
// Effective bit depth of an LSB-JUSTIFIED sample in the 4-byte container (S24_IN_32_LSB: 24), 0 = the sample fills the container
// (true S32_LE). The shift-0 arm of ApplyGain clamps and counts at +-2^(bits-1) when this is set: the DAC reads the low `bits` bits and no
// more, so a product past that range would otherwise WRAP silently in the container and sound as the opposite polarity, uncounted.
// Set by SetGainShiftEncoded from the open's gain_shift_bits: a NEGATIVE value -N means "LSB-justified, N effective bits"
// (the shift is then 0). Non-negative values are the MSB-justified shifts, unchanged.
static int g_gain_lsb_bits = 0;
static void SetGainShiftEncoded(int encoded) {
    if (encoded >= 0) {
        g_gain_shift_bits = encoded;
        g_gain_lsb_bits = 0;
    } else {
        g_gain_shift_bits = 0;
        g_gain_lsb_bits = (-encoded >= 2 && -encoded <= 31) ? -encoded : 0;   // an out-of-range depth reads as the full container
    }
}

// Pipeline integrity CRC32, bracketing ApplyGain.
// Source CRC = pre-gain (reservoir output). Transport CRC = post-gain, over the URB
// buffer (slot->buffer) immediately before it is handed to the kernel at submit.
// Only active for integrity-eligible sessions (INTEGER_PASSTHROUGH, DSD_NATIVE).
// INTEGER_PASSTHROUGH: buildIntegrity() consumes the seqlocked checkpoint snapshot
// (transport CRC, bytes, L/R, generation) against the Kotlin ledger entry; this running
// source CRC (pre-gain) and the running counters are display-only.
// DSD_NATIVE: Kotlin assembler CRC is the authoritative source (pre-reversal);
// native transport CRC is the comparison target.
#include <zlib.h>
// Atomic: written by worker thread (CRC accumulation) AND FlushReservoir
// (seek reset under g_reservoir.mutex). Read lock-free by nativeGetIntegrityCrcs
// on the Kotlin pacing thread. Relaxed ordering — diagnostic consumers tolerate
// stale reads. Same benign-race pattern as g_diag_bytes_written et al.
static std::atomic<uLong> g_integrity_source_crc{crc32(0L, Z_NULL, 0)};
static std::atomic<uLong> g_integrity_transport_crc{crc32(0L, Z_NULL, 0)};
static std::atomic<long long> g_integrity_bytes_hashed{0};
static std::atomic<long long> g_integrity_chunks_hashed{0};
static bool g_integrity_eligible = false;
// Watermark: the drain position (in g_cumulative_drained_bytes units) at which CRC
// accumulation begins. The arm, the flush and the bump each store the value of
// g_cumulative_written_bytes at that instant; the bytes in the reservoir at that
// instant therefore lie below it and the bytes appended afterwards lie at or above it.
// Pre-roll silence bytes sit below the arm's watermark and are skipped.
// -1 = not armed (hash nothing). >= 0 = hash only bytes drained at or above this position.
// The worker classifies each chunk by the drain position ReadFromReservoir captured;
// there is no second drain cursor for the integrity gate.
// Relaxed ordering — same benign-race pattern as the CRC accumulators.
static std::atomic<long long> g_integrity_arm_watermark{-1};

// Checkpoint plumbing for source-to-transport correlation.
// The native worker splits its transport CRC hash at Kotlin chunk boundaries and
// snapshots the checkpoint state. buildIntegrity() correlates the Kotlin ledger
// entry at the matching (generation, bytePosition) against this checkpoint.
static int g_integrity_checkpoint_interval = 0;  // Kotlin chunk bytes, session-static
static std::atomic<uLong> g_integrity_checkpoint_crc{crc32(0L, Z_NULL, 0)};
static std::atomic<long long> g_integrity_checkpoint_bytes{0};
// Two DISTINCT generation counters, named apart to prevent
// confusion at any call site. `g_integrity_live_generation` (buf index 6) is bumped
// by the pacing-thread reset sites (FlushReservoir / BumpIntegrityGenerationOnly)
// the instant a seek/drain-swap commits — it is the "what generation is
// pacing on NOW" signal, read RAW (acquire) by AssembleIntegrityBuf and by
// the Kotlin T14 gen-sync sites ONLY. `g_integrity_snapshot_generation`
// (buf index 9) is the generation the WORKER stamped INTO its checkpoint
// snapshot at the same seqlock-protected instant as the snapshot's own
// bytes/crc/l/r — it is the ONLY generation any `ledger.lookup(...)` call
// may use (Kotlin `NativeIntegritySnapshot.generationForLedgerLookup`).
// The two legitimately DIVERGE during the reset transient between a pacing
// reset bumping the live generation and the worker's next
// ResetIntegrityWorkerSide call re-stamping the snapshot — that divergence
// is exactly what makes `ledger.lookup(generationForLedgerLookup, bytes)`
// always a coherent same-checkpoint pair, closing the false-MISMATCH-on-seek
// tear (see g_integrity_checkpoint_seq's declaration comment below).
static std::atomic<int> g_integrity_live_generation{0};
static std::atomic<int> g_integrity_snapshot_generation{0};
// Worker-local: generation at last successful hash. Used by the post-hash
// stale-chunk guard to detect FlushReservoir during the hash window.
static int g_worker_last_gen = 0;

// Per-channel (L/R) CRC accumulators for mono-dupe session attestation.
// Stride-picked from interleaved stereo over the URB buffer (post-gain, in the same block
// and over the same hash_buf as the transport CRC). Only accumulated when g_integrity_mono_dupe_session == true.
// Checkpoint snapshots mirror the transport-CRC boundary-split discipline.
// Reset via TWO entry-points by writer context: running L/R
// (g_integrity_l/r_channel_crc) zeroed by ZeroRunningIntegrityCrcs (all reset contexts);
// checkpoint L/R snapshots zeroed only by ResetIntegrityWorkerSide → the seqlocked writer
// (worker-context: gen_changed re-reset + post-join nativeOpenIsoOutput — sole snapshot writer).
static std::atomic<uLong> g_integrity_l_channel_crc{crc32(0L, Z_NULL, 0)};
static std::atomic<uLong> g_integrity_r_channel_crc{crc32(0L, Z_NULL, 0)};
static std::atomic<uLong> g_integrity_checkpoint_l_channel_crc{crc32(0L, Z_NULL, 0)};
static std::atomic<uLong> g_integrity_checkpoint_r_channel_crc{crc32(0L, Z_NULL, 0)};

// Generation-coherent single-writer snapshot:
// single-writer seqlock over the checkpoint SNAPSHOT — the 5-tuple
// {checkpoint_crc, checkpoint_bytes, checkpoint_l_channel_crc,
// checkpoint_r_channel_crc, snapshot_generation}. The worker thread is the
// SOLE writer of all five fields (checkpoint_hit block AND the gen_changed
// re-reset, both worker-thread-sequential — see ResetIntegrityWorkerSide),
// storing them as one seqlock-protected group at a checkpoint/reset boundary.
// The seqlock closes the tear WITHIN the quartet (a reader could otherwise see new crc/bytes
// paired with stale L/R) and the SECOND, higher-consequence tear:
// the checkpoint generation is stamped INTO this same seqlock-protected
// group, so a reader can never observe a fresh generation paired with stale
// bytes/crc (the false-MISMATCH-on-seek mechanism) — gen
// and bytes travel together from one checkpoint instant, always. Odd
// sequence = write in progress; even = stable. Covers ONLY the worker's
// single-writer snapshot store — the two pacing-thread reset sites
// (FlushReservoir / BumpIntegrityGenerationOnly) do not touch the
// snapshot AT ALL: they only zero the running CRCs
// (ZeroRunningIntegrityCrcs) and bump the LIVE generation
// (g_integrity_live_generation) — the snapshot is re-zeroed, seqlocked, by
// the worker's own ResetIntegrityWorkerSide on its next iteration. See
// AssembleIntegrityBuf's comment for the full correctness argument.
static std::atomic<uint32_t> g_integrity_checkpoint_seq{0};

// Session-class discriminator: true only for mono-dupe integer sessions.
// Set on the JNI thread at session arm (nativeSetIntegrityMonoDupeSession) before
// the worker thread starts accumulating. Read on the worker thread per chunk.
// Same publish-before-spin benign-race regime as g_integrity_eligible itself:
// a plain bool written on the JNI thread at nativeOpenIsoOutput before the
// worker thread starts, read on the worker thread per chunk.
// If g_integrity_eligible ever migrates to atomic, this flag migrates with it.
// Reset to false at nativeOpenIsoOutput to prevent prior-session bleed.
static bool g_integrity_mono_dupe_session = false;

// TPDF dither at the integer-domain gain truncation
// step. Mirrors audio/dither/DitherSource.kt RandomDitherSource exactly —
// 48-bit LCG, Knuth TAOCP Vol 2 §3.2.1 constants, triangular distribution via
// difference of two uniform floats. Same statistical properties as the Kotlin
// PcmPacker dither; doctrinally identical, ported to C to avoid JNI per-sample.
// Not thread-safe — transport worker is sole caller, matching the Kotlin
// doctrine of "unsynchronized LCG to avoid AtomicLong CAS contention."
// Seeded per session in nativeOpenIsoOutput.
static uint64_t g_dither_lcg_seed = 0;

// 48-bit LCG: seed = (seed * A + C) & 0xFFFFFFFFFFFF
// Returns uniform float in [0.0, 1.0). Same math as Kotlin nextFloat().
static inline float NextDitherFloat() {
    g_dither_lcg_seed = (g_dither_lcg_seed * 0x5DEECE66DULL + 0xBULL) & 0xFFFFFFFFFFFFULL;
    return static_cast<float>((g_dither_lcg_seed >> 24) & 0xFFFFFF) / static_cast<float>(1 << 24);
}

// TPDF: two independent uniform rectangular samples subtracted.
// Mean 0, variance 1/6, range (-1.0, +1.0). Same as Kotlin nextTpdf().
static inline float NextTpdf() {
    return NextDitherFloat() - NextDitherFloat();
}

// Native reservoir — ring buffer for ADAPTIVE transport decoupling.
// Kotlin appends formatted bytes. Native worker drains into URBs.
struct NativeReservoir {
    uint8_t* buffer = nullptr;
    int capacity_bytes = 0;
    int write_pos = 0;
    int read_pos = 0;
    std::atomic<int> fill{0};           // current fill in bytes (lock-free read)
    std::mutex mutex;                   // guards write_pos/read_pos mutation
    std::condition_variable cv;         // wake worker when data appended
    int capacity_ms = 0;               // for diagnostics
    int target_fill_ms = 0;
    int low_water_ms = 0;
    int low_water_bytes = 0;
    int bytes_per_ms = 0;              // sample_rate * bytes_per_frame / 1000
};

static NativeReservoir g_reservoir;

// The reservoir capacity is a whole number of frames at its one
// sizing site (nativeOpenIsoOutput, through ReservoirCapacityFor). A
// bytes-per-ms figure is rounded up, a capacityMs product need not divide by
// the frame, and the 50 MB cap is not a multiple of every frame size (e.g.
// 6-byte frames), so without this a nearly-full reservoir could accept a
// partial append of capacity − fill that is not frame-aligned — the one way the
// written cursor, and with it a staged normalization threshold, could ever land
// mid-frame (see ApplyGainAcrossPendingNorm's alignment note).
static int AlignReservoirCapacityToFrame(int capacity_bytes, int bytes_per_frame) {
    if (bytes_per_frame > 0) capacity_bytes -= capacity_bytes % bytes_per_frame;
    return capacity_bytes;
}

// The reservoir's hard ceiling (50 MB). The store's MAX_RESERVOIR_SIZE_MB holds the same bound
// (a source pin keeps them equal).
static constexpr int kMaxReservoirBytes = 50 * 1024 * 1024;

// Bytes per millisecond, rounded up: the one derivation the open site and the pure sizing export
// share. 64-bit intermediate: sample_rate * bytes_per_frame can pass INT_MAX at extreme geometries.
static int ReservoirBytesPerMs(int sample_rate, int bytes_per_frame) {
    return (int)(((long long)sample_rate * bytes_per_frame + 999) / 1000);
}

// The ONE function that sizes the reservoir, called by the open
// site and (through nativeReservoirCapacityFor) by the diagnostics readout, so the readout
// and the ring cannot differ. The default is 60 s of audio capped at kMaxReservoirBytes and
// frame-aligned; it is the floor. An override above the default sets the ring (capped at
// kMaxReservoirBytes, frame-aligned); an override at or below the default, or 0, gives the
// default. 64-bit intermediates: bytes_per_ms * 60000 overflows int above ~35 kB/ms.
static int ReservoirCapacityFor(int bytes_per_ms, int bytes_per_frame, int override_bytes) {
    const long long uncapped = (long long)bytes_per_ms * 60000LL;
    const int default_capacity = AlignReservoirCapacityToFrame(
        (int)std::min(uncapped, (long long)kMaxReservoirBytes), bytes_per_frame);
    if ((long long)override_bytes > (long long)default_capacity) {
        return AlignReservoirCapacityToFrame(
            (int)std::min((long long)override_bytes, (long long)kMaxReservoirBytes), bytes_per_frame);
    }
    return default_capacity;
}

static void InitReservoir(int capacity_bytes, int target_fill_ms, int low_water_ms,
                          int bytes_per_ms) {
    // Hold reservoir mutex during allocation to serialize with any stale
    // AppendToReservoir call still spinning from a prior session teardown.
    std::lock_guard<std::mutex> lock(g_reservoir.mutex);
    g_reservoir.buffer = new uint8_t[capacity_bytes];
    g_reservoir.capacity_bytes = capacity_bytes;
    g_reservoir.write_pos = 0;
    g_reservoir.read_pos = 0;
    g_reservoir.fill.store(0);
    g_reservoir.capacity_ms = capacity_bytes / std::max(bytes_per_ms, 1);
    g_reservoir.target_fill_ms = target_fill_ms;
    g_reservoir.low_water_ms = low_water_ms;
    g_reservoir.low_water_bytes = low_water_ms * bytes_per_ms;
    g_reservoir.bytes_per_ms = bytes_per_ms;
    memset(g_reservoir.buffer, 0, capacity_bytes);
}

// Boundary marker tracking — cumulative counters + marker FIFO.
// Defined here (before AppendToReservoir/FlushReservoir which use them).
static long long g_cumulative_written_bytes = 0;
static long long g_cumulative_deployed_source_bytes = 0;
struct BoundaryMarker { long long threshold; int epoch; };
static std::deque<BoundaryMarker> g_boundary_markers;
// Fired-event FIFO has its own mutex to avoid contending with g_transport_mutex
// on the 100ms polling hot path. Worker pushes under this mutex (brief),
// JNI poll drains under this mutex (brief). Neither blocks URB submission.
static std::mutex g_boundary_event_mutex;
static std::deque<int> g_fired_event_epochs;

// Drain-side pending normalization FIFO.
//
// Why a PARALLEL FIFO beside g_boundary_markers: ONE FIFO COULD serve both consumers — every byte is drained
// (assembly, ApplyGain) before it is reaped (URB completion, the marker pop),
// so a single entry {threshold, epoch, factor} could be consulted at assembly
// and popped at reap. It is not shared because (1) the two consumers have
// separate LIFETIMES — an entry is finished for the gain stage at the drain
// cursor and for the §TR6(b) event at the wire cursor, ~100 ms later, and the
// Kotlin §TR6(b) poll depends on the reap-time pop; (2) a CLEAR means the
// opposite thing to each — a cleared marker is DISCARDED (its event never
// fires), a cleared pending factor is PROMOTED (the newest goes live);
// and (3) the marker FIFO is settled, so widening its entry would reopen a
// settled mechanism for a field that half of its readers must ignore. Each entry
// here is {threshold, factor, ceiling, moved}; threshold is in the SAME units as
// g_cumulative_written_bytes (the reservoir append cursor — AppendToReservoir
// adds exactly the bytes it copies, and every chunk is frame-aligned by the
// Frame law at nativeWrite*), captured at the same instant, on the same pacing
// thread and under the same mutex (g_transport_mutex) as the boundary marker,
// so the two thresholds are equal.
//
// g_cumulative_drained_bytes is the plain cumulative DRAIN cursor:
// ReadFromReservoir adds the bytes it hands out, FlushReservoir re-bases it to
// the (re-based) write cursor so written − drained == fill always holds. It is the
// only drain cursor: the Sealed Witness's hash gate classifies each chunk by the
// value ReadFromReservoir captures from it, against g_integrity_arm_watermark,
// which the arm, the flush and the bump store in the same units (written).
//
// Accessed under g_transport_mutex (worker holds it across assembly; JNI stage /
// update / clear take it), matching g_boundary_markers' discipline; the drain
// cursor itself is written only under g_reservoir.mutex (ReadFromReservoir,
// FlushReservoir) and read for this FIFO through ReadFromReservoir's out-param.
// moved: set when an entry's threshold is relocated after it was staged: by the threshold move (MoveNewestPendingNormByLocked)
// and by a stage behind an entry still ahead of the written cursor (StageNormalizationAtWrittenLocked). A staged, unrelocated
// entry and the withdrawal's unplaced entry carry it clear. The withdrawal clamps its copy at the earliest popped moved entry.
// An entry with threshold LLONG_MAX is the skip's unplaced entry: ahead of every cursor, so the split loop never promotes it.
struct PendingNorm { long long threshold; float factor; float ceiling; bool moved; };   // factor and ceiling are one unit
static std::deque<PendingNorm> g_pending_norm;
static long long g_cumulative_drained_bytes = 0;

static int AppendToReservoir(const uint8_t* data, int length) {
    std::lock_guard<std::mutex> lock(g_reservoir.mutex);
    // Null guard: buffer may have been freed by DestroyReservoir between
    // the caller's g_transport_open check and this lock acquisition.
    if (!g_reservoir.buffer || g_reservoir.capacity_bytes <= 0) return 0;
    int available = g_reservoir.capacity_bytes - g_reservoir.fill.load();
    int to_write = std::min(length, available);
    if (to_write <= 0) return 0;

    int wp = g_reservoir.write_pos;
    int cap = g_reservoir.capacity_bytes;
    int first = std::min(to_write, cap - wp);
    memcpy(g_reservoir.buffer + wp, data, first);
    if (to_write > first) {
        memcpy(g_reservoir.buffer, data + first, to_write - first);
    }
    g_reservoir.write_pos = (wp + to_write) % cap;
    g_reservoir.fill.fetch_add(to_write);
    g_cumulative_written_bytes += to_write;  // source bytes entering reservoir
    g_reservoir.cv.notify_one();
    return to_write;
}

// drained_before_out: when non-null, receives the drain
// cursor as it stood BEFORE this read, captured under g_reservoir.mutex so it
// is exact with respect to a concurrent FlushReservoir re-base (the worker is
// the only incrementer; the pacing thread's flush is the only other writer).
static int ReadFromReservoir(uint8_t* dest, int length, long long* drained_before_out = nullptr) {
    // Take reservoir mutex to prevent race with FlushReservoir.
    // FlushReservoir resets read_pos and fill under the same lock.
    // Without this, a concurrent flush could reset read_pos to 0 while
    // this function is mid-read, or fetch_sub could make fill negative
    // if it interleaves with flush's store(0).
    std::lock_guard<std::mutex> lock(g_reservoir.mutex);
    if (drained_before_out) *drained_before_out = g_cumulative_drained_bytes;
    // Null guard: buffer may have been freed by DestroyReservoir.
    if (!g_reservoir.buffer || g_reservoir.capacity_bytes <= 0) return 0;
    int available = g_reservoir.fill.load();
    int to_read = std::min(length, available);
    if (to_read <= 0) return 0;
    g_cumulative_drained_bytes += to_read;  // Source bytes leaving the reservoir

    int rp = g_reservoir.read_pos;
    int cap = g_reservoir.capacity_bytes;
    int first = std::min(to_read, cap - rp);
    memcpy(dest, g_reservoir.buffer + rp, first);
    if (to_read > first) {
        memcpy(dest + first, g_reservoir.buffer, to_read - first);
    }
    g_reservoir.read_pos = (rp + to_read) % cap;
    // Use direct store instead of fetch_sub to prevent negative fill.
    // Under the lock, no concurrent modifier can interleave.
    g_reservoir.fill.store(available - to_read);
    return to_read;
}

// Reset is TWO entry-points partitioned by writer context.
//
// ZeroRunningIntegrityCrcs() zeroes ONLY the running/accumulator fields
// (source_crc, transport_crc, bytes_hashed, chunks_hashed, running L/R CRC) —
// indices 0-3 + running L/R. These are monotonic counters, NOT part of the
// checkpoint-snapshot coherence invariant, and are NOT used for the verdict
// (index 3 is display-only) — relaxed stores, no seqlock needed. Called by
// the TWO pacing-thread sites (FlushReservoir, BumpIntegrityGenerationOnly).
// It deliberately does NOT touch the checkpoint snapshot (checkpoint_crc/
// bytes/l/r/generation) — pacing physically cannot write the snapshot,
// closing the multiple-snapshot-writers tear by
// construction. See ResetIntegrityWorkerSide (below WriteCheckpointSnapshot-
// Seqlocked) for the snapshot-zeroing entry-point.
static void ZeroRunningIntegrityCrcs() {
    g_integrity_source_crc.store(crc32(0L, Z_NULL, 0), std::memory_order_relaxed);
    g_integrity_transport_crc.store(crc32(0L, Z_NULL, 0), std::memory_order_relaxed);
    g_integrity_bytes_hashed.store(0, std::memory_order_relaxed);
    g_integrity_chunks_hashed.store(0, std::memory_order_relaxed);
    // Reset the RUNNING per-channel L/R CRCs. (The checkpoint
    // L/R snapshots are zeroed only via WriteCheckpointSnapshotSeqlocked, see
    // ResetIntegrityWorkerSide.)
    g_integrity_l_channel_crc.store(crc32(0L, Z_NULL, 0), std::memory_order_relaxed);
    g_integrity_r_channel_crc.store(crc32(0L, Z_NULL, 0), std::memory_order_relaxed);
}

// FlushReservoir: flushes ring buffer, rebases written counter, resets
// Sealed Witness CRC state.
// Marker clearing is the caller's responsibility (requires g_transport_mutex).
static void FlushReservoir() {
    std::lock_guard<std::mutex> lock(g_reservoir.mutex);
    int flushed_bytes = g_reservoir.fill.load();
    g_reservoir.write_pos = 0;
    g_reservoir.read_pos = 0;
    g_reservoir.fill.store(0);
    // Rebase written counter — flushed bytes will never be deployed
    g_cumulative_written_bytes -= flushed_bytes;
    // The drain cursor follows the re-based write cursor
    // (fill is now 0, so written == drained). The pending-normalization FIFO
    // is promoted/cleared by the caller under g_transport_mutex.
    g_cumulative_drained_bytes = g_cumulative_written_bytes;

    // Reset CRC state on seek.
    // Kotlin-side source CRCs are reset in parallel by the pacing thread.
    // Post-seek evidence covers the new playback segment only.
    // All writes are atomic relaxed stores — FlushReservoir runs on pacing thread
    // under g_reservoir.mutex, while worker thread may still be accumulating under
    // g_transport_mutex. Race window bounded to one worker iteration (~1ms).
    if (g_integrity_eligible) {
        // Pacing-thread reset zeroes ONLY the running CRCs.
        // The checkpoint snapshot (bytes/crc/l/r/generation) is NEVER touched
        // here — the worker's ResetIntegrityWorkerSide is the sole snapshot
        // writer (single-writer invariant). The
        // transient where the snapshot still holds the OLD generation's last
        // checkpoint is SAFE: lookup(oldGen, oldBytes) against the now-reset
        // (new-gen) ledger misses → null, never a torn cross-gen compare.
        ZeroRunningIntegrityCrcs();
        // Ledger: increment the LIVE generation. Generation increment uses
        // release ordering so the worker's acquire load sees all prior stores
        // (CRC resets, watermark re-arm). This is g_integrity_live_generation
        // (buf index 6) — NOT the snapshot generation (buf index 9); the
        // worker's next ResetIntegrityWorkerSide call stamps the snapshot
        // generation to match, seqlocked, on its own thread.
        g_integrity_live_generation.fetch_add(1, std::memory_order_release);
        // Re-arm watermark to current position — content starts immediately
        // at the rebased cumulative offset after seek.
        // Stale-chunk contamination has two defenses in the worker thread:
        // (A) Fill-race guard: if FlushReservoir empties the reservoir between
        //     the packet-building loop and ReadFromReservoir, actual_read returns
        //     0 and the worker skips the iteration (no hash, no URB submission).
        // (B) Generation re-reset: if the worker successfully reads stale data
        //     before FlushReservoir runs, the stale hash contaminates the CRC.
        //     On the NEXT iteration, the pre-read gen check detects gen_changed,
        //     re-resets all CRC state, and subsequent fresh chunks hash cleanly.
        //     g_worker_last_gen is updated eagerly so fresh chunks are never skipped.
        g_integrity_arm_watermark.store(g_cumulative_written_bytes, std::memory_order_relaxed);
    }
}

// BumpIntegrityGenerationOnly: rotate the Sealed Witness generation at a
// drain-swap boundary without flushing the reservoir.
//
// Doctrine: §TR6(c).
// Reference model: FlushReservoir (above) — same mutex scope, same memory
// ordering discipline (release on generation increment, relaxed on all other
// stores).
//
// The watermark is set to cumulative_written, the drain position of the first byte
// appended after this call. The bytes already in the reservoir occupy drain
// positions [cumulative_written - fill, cumulative_written), below the watermark,
// so they are attributed to the *previous* generation and only bytes written after
// this call belong to the new generation. The drain cursor is not touched: the
// worker positions each chunk by g_cumulative_drained_bytes as ReadFromReservoir
// captured it, and the byte-granular straddle split in the worker hash loop
// (hash_offset / hash_bytes, §TR6(c)) handles the byte-exact boundary within any
// URB that spans the watermark. The mutex makes the read of cumulative_written
// coherent: AppendToReservoir holds g_reservoir.mutex while updating it.
//
// The generation fetch_add uses release ordering so that the worker's acquire-load
// at the top of each iteration sees all prior relaxed stores (CRC resets,
// watermark) before observing the new generation value and triggering its own
// gen_changed re-reset.
//
// Returns the new generation value atomically — eliminates the two-call race of
// bump-then-getIntegrityCrcs()[6].
//
// Eligibility short-circuit: if !g_integrity_eligible, releases the mutex and
// returns the current generation immediately (no-op, matches FlushReservoir gate).
static int32_t BumpIntegrityGenerationOnly() {
    std::lock_guard<std::mutex> lock(g_reservoir.mutex);

    if (!g_integrity_eligible) {
        return static_cast<int32_t>(
            g_integrity_live_generation.load(std::memory_order_relaxed));
    }

    // We hold g_reservoir.mutex, and AppendToReservoir holds it when it advances
    // cumulative_written, so this read is coherent.
    long long cumulative = g_cumulative_written_bytes;

    // §TR6(c) step 2: bytes in the reservoir (drain positions below cumulative)
    // belong to the previous generation; content written AFTER this watermark
    // belongs to the new generation.
    g_integrity_arm_watermark.store(cumulative, std::memory_order_relaxed);

    // §TR6(c) step 4: reset the running per-generation CRC/counter state.
    // ZeroRunningIntegrityCrcs only — the checkpoint
    // snapshot is NOT touched here (see ZeroRunningIntegrityCrcs's comment).
    ZeroRunningIntegrityCrcs();

    // §TR6(c) step 5: release-ordered increment pairs with worker acquire-load.
    // Worker detects gen_changed, re-resets its own CRC state, and begins hashing
    // only bytes at/above the watermark — straddle split handles the boundary chunk.
    // This bumps g_integrity_live_generation (buf index 6) ONLY — the worker's
    // own ResetIntegrityWorkerSide stamps the snapshot generation (buf index 9)
    // to match, seqlocked, when it observes gen_changed.
    int32_t new_gen = static_cast<int32_t>(
        g_integrity_live_generation.fetch_add(1, std::memory_order_release)) + 1;

    // §TR6(c) step 6: return new gen atomically — caller gets the authoritative
    // value with no separate read race (the return is from the same fetch_add +1).
    return new_gen;
}

static void DestroyReservoir() {
    // Must hold reservoir mutex to serialize with any in-progress
    // AppendToReservoir / ReadFromReservoir on the pacing or worker thread.
    // Without this lock, a concurrent memcpy can hit a freed buffer.
    std::lock_guard<std::mutex> lock(g_reservoir.mutex);
    delete[] g_reservoir.buffer;
    g_reservoir.buffer = nullptr;
    g_reservoir.capacity_bytes = 0;
    g_reservoir.write_pos = 0;
    g_reservoir.read_pos = 0;
    g_reservoir.fill.store(0);
}

static void TeardownFeedbackDrainLocked(int fd);
static void QuiesceAnsweringLocked(int fd);

/**
 * Clean up a partially opened transport.
 *
 * Called when nativeOpenIsoOutput fails AFTER USBDEVFS_SETINTERFACE succeeds
 * (e.g., reservoir OOM, worker thread creation failure). When the capture alt is
 * held it is quiesced first (its URBs discarded, its interface set to alt 0); then
 * tears down feedback drain, resets alt to 0, closes the fd and resets the
 * answering state. A capture URB not yet completed here is retained, as an
 * explicit feedback URB is.
 *
 * Precondition: g_transport_mutex is held by the caller.
 * Precondition: No OUT URBs are in flight (worker hasn't started / no INLINE writes).
 * Capture URBs may be in flight (the drain is submitted before the worker starts).
 */
static void CleanupPartialOpenLocked(int fd, int iface_num) {
    if (g_capture_interface >= 0) QuiesceAnsweringLocked(fd);
    TeardownFeedbackDrainLocked(fd);
    usbdevfs_setinterface si = {};
    reinterpret_cast<unsigned int*>(&si)[0] = iface_num;
    si.altsetting = 0;
    ioctl(fd, USBDEVFS_SETINTERFACE, &si);
    close(fd);
    ResetAnsweringStateLocked();
}

static std::thread g_worker_thread;
static std::atomic<bool> g_worker_stop_requested{false};

// Native readiness handshake.
// Exposes worker TID to the Kotlin pacing thread for cross-thread priority elevation
// via Process.setThreadPriority(workerTid, THREAD_PRIORITY_URGENT_AUDIO).
// Memory ordering: release on writer stores, acquire on reader loads.
// Pre-spawn reset under g_worker_ready_mutex prevents stale state from prior
// abnormal teardowns satisfying the CV wait predicate.
static std::atomic<pid_t>      g_worker_tid{-1};
static std::mutex              g_worker_ready_mutex;
static std::condition_variable g_worker_ready_cv;
static std::atomic<bool>       g_worker_ready{false};
static std::atomic<int64_t>    g_last_handshake_wait_ms{0};
static std::atomic<bool> g_pause_active{false};    // silence classification
static std::atomic<bool> g_seek_active{false};     // seek silence classification

// ---------------------------------------------------------------------------------------------------------
// The USB producer of the Luminous ring (luminous_ring.h).
//
// ONE producer per transport session, owned by the ISO worker: Open before the worker thread starts, Close
// after it is joined (ResetTransportLocked), so the reducer state is single-threaded by construction. A
// leaked heap object (never destroyed), like the ring itself.
//
// STAMP DOMAIN: content FRAMES = cumulative drained bytes / bytes-per-frame (for DSD the frame is the channel
// WORD). It is the g_cumulative_drained_bytes cursor that the gain boundary already trusts. That
// cursor is written only by ReadFromReservoir (+=), by FlushReservoir (re-based to the write cursor, which
// equals the old drained value: written - flushed == drained), and zeroed at open/close -- so it is continuous
// across the gapless drain swap (nativeBumpIntegrityGeneration -> BumpIntegrityGenerationOnly touches neither
// cursor) and across a withdrawal (WithdrawReservoirLocked: "the drain cursor does not move").
// Silence URBs drain nothing, so silence advances no stamp: the domain is CONTENT, not wire time.
//
// PLACEMENT: the wire cursor that already exists, g_cumulative_deployed_source_bytes (source bytes of URBs that
// have COMPLETED, in the same written/drained domain: the boundary-marker machinery compares it to written
// thresholds; URBs discarded at a seek are reaped through ProcessReapedOutUrb too, so it re-meets drained).
// Published from the worker thread, <= 50 Hz, lease-gated, DIRECTLY through Producer::PublishPresentation with
// kind kPresentationWire (no latch: WIRE has no timestamp/head fallback to arbitrate, and the worker is a
// real-time thread that must not take the latch's mutex). The deployed cursor is monotone within a session. WIRE
// leads the heard sound by the DAC's internal latency, which no descriptor declares.
// "Flowing" (the playing flag) is: not paused, not seeking, and source bytes in flight (g_inflight_source_bytes).
// ---------------------------------------------------------------------------------------------------------
static luminous::Producer* g_lum_usb = nullptr;
static long long g_lum_last_pub_ns = 0;

// Open: derive the TapFormat from the open's payload format. PCM: the container is the subslot, the effective
// depth and justification come from the SAME encoded shift the gain stage uses (MSB shift s -> n = C - s;
// -N -> LSB-justified, n = N; 0 -> the sample fills the container). DoP and native DSD are named by the
// pipeline domain (1 / 2). Never touches the wire; fails soft (no tap).
static void LumUsbOpen(int pipeline_domain, int sample_rate_hz, int channel_count, int subslot_size,
                       int gain_shift_encoded) {
    if (g_lum_usb == nullptr) {
        g_lum_usb = new (std::nothrow) luminous::Producer(luminous::Ring::Global());
        if (g_lum_usb == nullptr) return;
    }
    luminous::TapFormat fmt;
    fmt.route = luminous::kRouteUsb;
    fmt.channels = static_cast<uint8_t>(channel_count < 1 ? 1 : (channel_count > 255 ? 255 : channel_count));
    fmt.sampleRate = sample_rate_hz > 0 ? static_cast<uint32_t>(sample_rate_hz) : 0u;
    if (pipeline_domain == 1) {
        fmt.kind = luminous::kDsdDop;
    } else if (pipeline_domain == 2) {
        fmt.kind = luminous::kDsdNative;
    } else {
        const int container_bits = subslot_size * 8;
        fmt.kind = subslot_size == 2 ? luminous::kS16
                 : subslot_size == 3 ? luminous::kS24Packed
                 : subslot_size == 4 ? luminous::kS32 : luminous::kSampleInvalid;
        int depth = container_bits;
        bool msb = false;
        if (gain_shift_encoded > 0) {
            depth = container_bits - gain_shift_encoded;
            msb = true;
        } else if (gain_shift_encoded < 0) {
            const int n = -gain_shift_encoded;
            depth = (n >= 2 && n <= 31) ? n : container_bits;
        }
        fmt.depthBits = static_cast<uint8_t>(depth < 1 ? container_bits : depth);
        fmt.msbJustified = msb;
    }
    g_lum_last_pub_ns = 0;
    // Guard (fail soft, no tap): the wire frame must be exactly container x channels, DoP must ride a 3-byte subslot
    // and native DSD a 4-byte one. Anything else is a payload this reducer cannot read honestly.
    const bool geometry_ok = fmt.kind != luminous::kSampleInvalid
        && g_bytes_per_frame == fmt.containerBytes() * static_cast<int>(fmt.channels)
        && (pipeline_domain != 1 || subslot_size == 3)
        && (pipeline_domain != 2 || subslot_size == 4);
    if (!geometry_ok || !g_lum_usb->Open(fmt)) {
        g_lum_usb->Close();
        LOGW("Luminous USB tap: unsupported payload (domain=%d subslot=%d bpf=%d ch=%d rate=%d) -- tap disabled",
             pipeline_domain, subslot_size, g_bytes_per_frame, channel_count, sample_rate_hz);
    }
}

// Close: release the ring. Called with the worker joined (or never started). Idempotent.
static void LumUsbClose() {
    if (g_lum_usb != nullptr) g_lum_usb->Close();
}

// The wire position, from the worker's reap step (g_transport_mutex held). At most every 20 ms, lease-gated.
static void LumUsbPublishWire(long long now_ns) {
    if (g_lum_usb == nullptr || !g_lum_usb->WantsTap()) return;
    if (now_ns - g_lum_last_pub_ns < 20000000LL) return;
    g_lum_last_pub_ns = now_ns;
    const int bpf = g_bytes_per_frame;
    if (bpf <= 0) return;
    // Content is flowing while source bytes are in flight; a pause, a seek or a starved silence leaves the reader
    // to hold its clock rather than run on.
    const bool flowing = !g_pause_active.load(std::memory_order_relaxed)
                      && !g_seek_active.load(std::memory_order_relaxed)
                      && g_inflight_source_bytes.load(std::memory_order_relaxed) > 0;
    g_lum_usb->PublishPresentation(luminous::kPresentationWire, flowing,
                                   static_cast<uint64_t>(g_cumulative_deployed_source_bytes / bpf),
                                   static_cast<uint64_t>(now_ns));
}
static uint8_t g_silence_byte = 0;                 // domain-aware silence (0=PCM, 0x69=DSD MSB, 0x96=DSD LSB)
static bool g_dop_marker_even = true;              // DoP native packing: marker alternation state
static std::atomic<bool> g_drain_paused{false};    // drain-pause freezes reservoir
// Graceful drain — silence tail before transport teardown
static std::atomic<bool> g_graceful_drain{false};
static std::atomic<bool> g_graceful_drain_complete{false};
static constexpr int kGracefulDrainMs = 10;        // 10ms silence tail
static int g_graceful_drain_submitted_frames = 0;
static std::atomic<int> g_graceful_drain_reaped_frames{0};
static uint8_t* g_silence_pattern = nullptr;       // 2-frame silence cycle
static int g_silence_pattern_len = 0;
static int g_silence_pattern_offset = 0;           // persistent across URBs for marker continuity


// Reservoir diagnostics (all zero for STRATEGY_INLINE)
static long long g_diag_reservoir_low_water_events = 0;
static long long g_diag_reservoir_starvation_count = 0;
static long long g_diag_starvation_silence_frames = 0;
static long long g_diag_pause_silence_frames = 0;
static long long g_diag_seek_silence_frames = 0;
static long long g_diag_graceful_drain_silence_frames = 0;
static long long g_diag_max_append_stall_ns = 0;

static long long g_diag_max_worker_reap_wait_ns = 0;
static long long g_diag_max_worker_submit_ns = 0;
static long long g_diag_total_worker_reap_wait_ns = 0;
static long long g_diag_worker_backpressure_count = 0;

static long long g_diag_drain_timeout_count = 0;
static long long g_diag_iso_frame_errors = 0;

// Permanent failure-arm witness: per-open
// one-shot flag for the ISO frame-error burst log (>= 64 cumulative errors).
// Reset in ResetDiagnosticsLocked at each transport open.
static bool g_diag_iso_frame_error_burst_logged = false;

// Packets the sizer had to cut down to
// g_max_packet_size. Admission gates the geometry before the open. A clamped packet carries FEWER frames than
// the rate needs, so a stream that clamps plays short of its rate; the counter makes that visible (the clamp is
// never silent). An adaptive feedback value can lawfully request the ceiling plus one frame on a tight
// endpoint, so a count of a few is a feedback artifact; a count that GROWS with the stream is a geometry the
// gates missed.
// Per-open counter plus a per-open one-shot warning; both reset in ResetDiagnosticsLocked.
static long long g_diag_packet_clamp_count = 0;
static bool g_diag_packet_clamp_logged = false;

// Samples the digital-volume-control gain (ApplyGain) saturated at its
// integer clamp -- the sample's float value before the clamp lay outside the clamp's target range, after
// the TPDF dither where one precedes the clamp. COUNT-ONLY, a DETECTOR: no output expression reads it, so
// the clamp (the FORCER) is bit-identical with or without it. ApplyGain runs inside the worker's
// g_transport_mutex section (as the packet-clamp counter above is incremented), so a plain counter is
// lawful; per-open, reset in ResetDiagnosticsLocked, exported at kDiagDvcClampCount. A sample is counted at
// most once: ApplyGainAcrossPendingNorm splits one chunk into two DISJOINT byte ranges.
static long long g_diag_dvc_clamp_count = 0;
#ifdef INTEGRITY_TEST_HARNESS_ENABLED
static long long g_harness_last_dvc_clamped = 0;   // TEST HOOK STATE (TestHarness_GetLastGainDvcClamped): never read by production
#endif

static int g_adaptive_packets_per_urb = 8;  // ~1ms at HS bInterval=1

static long long MonotonicNanos();
static int ComputeNextIsoPacketLengthLocked();
static void ReapAllCompletedUrbsLocked(int fd);
static void SubmitPendingFeedbackUrbs(int fd);
struct IsoUrbSlot;
static IsoUrbSlot* AllocateIsoUrbSlot(int num_packets, const int* packet_lengths, int total_bytes);
static bool SubmitIsoUrb(int fd, IsoUrbSlot* slot);
static void FreeIsoUrbSlot(IsoUrbSlot* slot);

// Format-aware per-sample gain multiplication.
// Applied post-reservoir, pre-URB-submit. Unity bypass when BOTH gains are
// EXACTLY 1.0f (no work to do). Any non-unity — attenuation (< 1.0) or boost
// (> 1.0) — enters the multiply loop.
// Uses g_subslot_size to dispatch: 2 = S16_LE, 3 = S24_3LE, 4 = S32_LE.
//
// TPDF dither applied at the gain-truncate step for
// S16, S24_3LE, and S24_IN_32 formats. S32_LE is exempt — full int32 range
// provides precision headroom beyond what the multiply can disturb (same
// rule as PcmPacker's `ditherActive = !bitPerfect && bitResolution < 32`).
// Mirrors audio/dither/DitherSource.kt RandomDitherSource exactly — Knuth
// TAOCP Vol 2 §3.2.1 48-bit LCG, triangular via difference of two uniforms.
//
// Per-sample unity-bypass: a sample whose channel gain is exactly 1.0f is
// left untouched (no multiply, no dither, no clamp, no RNG consumption).
// Preserves the scalar-DVC contract and extends cleanly to the asymmetric
// per-channel case (e.g., gain_left = 0.5, gain_right = 1.0 dithers only
// the left samples). The guard is exact equality (`g == 1.0f`) — both
// attenuation (`g < 1.0f`) and boost (`g > 1.0f`) take the multiply path.
//
// The unity guards are `== 1.0f` (both function-level and per-sample), not `>= 1.0f`. Boost is a valid RG gain scenario
// for quiet classic-RG tracks; the existing saturating clamp in every
// branch is the native safety net against integer overflow when boost
// would push a sample past the format's numeric range. First line of
// defence for a LOUDNESS boost is the per-track normalization CEILING that
// travels with the factor: FormEffectiveGains
// bounds the louder channel at ceiling x duck, so the user lever x factor never
// lifts the file's own true peak past full scale (the duck is applied in full
// after the bound). For REPLAYGAIN (and cuts, SafeDuck, NONE) the ceiling is the
// sentinel, and ReplayGainScalar's peak limit stays the first line. Native
// saturation catches dishonestly-tagged files and the EQ / convolver excursions
// that slip past it.
//
// Channel balance: per-sample channel gain selected by
// `i & 1` for stereo (even index = left, odd = right), or scalar gain_left
// for any non-stereo channel count (mono). The Kotlin side guarantees mono
// sessions never compose balance into gain_right, so the mono fast path
// using only gain_left is always honest.
static void ApplyGain(uint8_t* buffer, int length) {
    if (!g_gain_applicable) return;
    // Effective gain = lever × normalization, per channel, formed by FormEffectiveGains
    // (above) with the ceiling: at norm == 1.0f and no ceiling the product IS the lever
    // bit-for-bit, so the bypass below and every dither/clamp arm see exactly the lever's values.
    float norm, ceiling;
    UnpackNorm(g_norm_live.load(std::memory_order_relaxed), &norm, &ceiling);
    float gain_left, gain_right;
    FormEffectiveGains(norm, ceiling, g_duck_scale.load(std::memory_order_relaxed),
                       g_gain_left.load(std::memory_order_relaxed), g_gain_right.load(std::memory_order_relaxed),
                       &gain_left, &gain_right);
    if (gain_left == 1.0f && gain_right == 1.0f) return;  // unity bypass — tests the EFFECTIVE product, both channels untouched

    long long dvc_clamped = 0;  // DETECTOR: this call's saturated samples (see g_diag_dvc_clamp_count)

    int frames = length / g_bytes_per_frame;
    int channels = g_channel_count;
    bool is_stereo = (channels == 2);

    switch (g_subslot_size) {
        case 2: { // S16_LE
            auto* samples = reinterpret_cast<int16_t*>(buffer);
            int count = frames * channels;
            for (int i = 0; i < count; i++) {
                float g = is_stereo ? ((i & 1) ? gain_right : gain_left) : gain_left;
                if (g == 1.0f) continue;  // per-sample unity bypass: skip dither + clamp
                // TPDF dither added pre-round to decorrelate
                // the multiply-truncate quantization error at ±1 LSB of int16.
                // v can exceed ±32767 under boost; existing
                // saturating ternary clamps it to the int16 range.
                float v = samples[i] * g + NextTpdf();
                dvc_clamped += (v > 32767.0f) | (v < -32768.0f);
                samples[i] = static_cast<int16_t>(
                    v > 32767.0f ? 32767 : (v < -32768.0f ? -32768 : static_cast<int16_t>(v)));
            }
            break;
        }
        case 3: { // S24_3LE, S16_IN_S24_3LE (WL-FC2 Case C — MSB-justified 16-bit in 3-byte container; gain is transparent to wire layout)
            int count = frames * channels;
            if (g_gain_shift_bits > 0) {
                // WL-FC2 Case C: S16_IN_S24_3LE — 16 effective bits MSB-justified into 3-byte subslot.
                // Wire layout: [byte0=0x00, byte1=lo, byte2=hi]. byte0 is zero-pad (lower 8 bits of
                // the int24) and MUST remain exactly 0x00 after DVC. Multiplying the raw int24 value
                // (which includes the zero-pad in its low byte) propagates gain into the pad bits,
                // producing non-zero byte0 — a bit-perfectness violation for Case C.
                //
                // Correct approach (mirrors the subslot-4 branch):
                //   1. Assemble the 3-byte signed int24 from wire bytes.
                //   2. Arithmetic right-shift by g_gain_shift_bits (=8) to extract the 16-bit
                //      effective sample. Sign is preserved by the arithmetic shift.
                //   3. Multiply in the effective domain (16-bit range).
                //   4. Apply TPDF dither at ±1 LSB of the effective int16 range.
                //   5. Saturate to int16 bounds (not int24 — effective range is 16-bit).
                //   6. Left-shift by g_gain_shift_bits to restore MSB-justified layout;
                //      this repacks byte0 to exactly 0x00 because (int16_clamped << 8)
                //      never sets the lower 8 bits when clamped to [-32768, 32767].
                int shift = g_gain_shift_bits;
                for (int i = 0; i < count; i++) {
                    float g = is_stereo ? ((i & 1) ? gain_right : gain_left) : gain_left;
                    if (g == 1.0f) continue;
                    int idx = i * 3;
                    const uint32_t u = static_cast<uint32_t>(buffer[idx])
                                     | (static_cast<uint32_t>(buffer[idx + 1]) << 8)
                                     | (static_cast<uint32_t>(buffer[idx + 2]) << 16);
                    int32_t s24 = static_cast<int32_t>(u << 8) >> 8;  // sign-extend from 24-bit; defined under C++20
                    int32_t extracted = s24 >> shift;  // arithmetic right-shift: sign-preserving extraction
                    // TPDF dither on the effective int16 value.
                    // ±1 LSB of int16 — inaudible, decorrelates quantization error.
                    // Saturating clamp to int16 range catches boost-induced overflow.
                    float v = static_cast<float>(extracted) * g + NextTpdf();
                    dvc_clamped += (v > 32767.0f) | (v < -32768.0f);
                    int32_t clamped = v > 32767.0f ? 32767 :
                                     (v < -32768.0f ? -32768 : static_cast<int32_t>(v));
                    int32_t repacked = static_cast<int32_t>(
                        static_cast<uint32_t>(clamped) << shift);  // restore MSB-justified; byte0 = 0x00
                    const uint32_t repacked_u = static_cast<uint32_t>(repacked);
                    buffer[idx]     = repacked_u & 0xFF;        // 0x00 (zero-pad, guaranteed)
                    buffer[idx + 1] = (repacked_u >> 8) & 0xFF;
                    buffer[idx + 2] = (repacked_u >> 16) & 0xFF;
                }
            } else {
                // Native S24_3LE: full int24 effective range — multiply directly.
                // TPDF dither added pre-round. ±1 LSB of
                // int24 is ~−141 dBFS, inaudible even on the finest equipment.
                // Saturating clamp catches boost-induced overflow.
                for (int i = 0; i < count; i++) {
                    float g = is_stereo ? ((i & 1) ? gain_right : gain_left) : gain_left;
                    if (g == 1.0f) continue;
                    int idx = i * 3;
                    const uint32_t u = static_cast<uint32_t>(buffer[idx])
                                     | (static_cast<uint32_t>(buffer[idx + 1]) << 8)
                                     | (static_cast<uint32_t>(buffer[idx + 2]) << 16);
                    int32_t s = static_cast<int32_t>(u << 8) >> 8;  // sign-extend from 24-bit; defined under C++20
                    float v = s * g + NextTpdf();
                    dvc_clamped += (v > 8388607.0f) | (v < -8388608.0f);
                    int32_t out = v > 8388607.0f ? 8388607 :
                                  (v < -8388608.0f ? -8388608 : static_cast<int32_t>(v));
                    const uint32_t out_u = static_cast<uint32_t>(out);
                    buffer[idx]     = out_u & 0xFF;
                    buffer[idx + 1] = (out_u >> 8) & 0xFF;
                    buffer[idx + 2] = (out_u >> 16) & 0xFF;
                }
            }
            break;
        }
        case 4: { // S32_LE, S24_IN_32, S24_IN_32_LSB, S16_IN_4BYTE_SUBSLOT (WL-FC2 Case D, gainShiftBits=16)
            auto* samples = reinterpret_cast<int32_t*>(buffer);
            int count = frames * channels;
            if (g_gain_shift_bits > 0) {
                // MSB-justified paths: extract sample, multiply in sample domain, repack.
                // S24_IN_32 (gainShiftBits=8): extract 24-bit sample from bits[31:8].
                // S16_IN_4BYTE_SUBSLOT (gainShiftBits=16, WL-FC2 Case D): extract 16-bit sample from bits[31:16].
                // Avoids mask-based rounding which biases negative values toward -∞.
                // Arithmetic right-shift extracts the sample; left-shift repacks with
                // canonical zero padding in lower bits.
                // Clamp range is derived from the effective bit-depth of the packed sample,
                // which equals (32 - shift). For S24_IN_32 (shift=8): effective_bits=24,
                // clamp to int24 [-8388608, 8388607]. For S16_IN_4BYTE_SUBSLOT (shift=16):
                // effective_bits=16, clamp to int16 [-32768, 32767]. This prevents
                // boost-induced values that exceed int16 range from overflowing int32 on
                // the subsequent left-shift repack (UB) and violating the zero-padding
                // contract on bits[shift-1:0].
                int shift = g_gain_shift_bits;
                const int32_t effective_bits = 32 - shift;
                const int32_t max_effective = static_cast<int32_t>((1u << (effective_bits - 1)) - 1u);
                const int32_t min_effective = -static_cast<int32_t>(1u << (effective_bits - 1));
                for (int i = 0; i < count; i++) {
                    float g = is_stereo ? ((i & 1) ? gain_right : gain_left) : gain_left;
                    if (g == 1.0f) continue;
                    int32_t extracted = samples[i] >> shift;  // arithmetic: preserves sign
                    // TPDF dither on the extracted effective-depth
                    // value before truncation. Same doctrine as the S24_3LE branch above.
                    // Saturating clamp to effective range catches
                    // boost-induced overflow; range derived from shift, not hardcoded.
                    float v = static_cast<float>(extracted) * g + NextTpdf();
                    dvc_clamped += (v > static_cast<float>(max_effective)) | (v < static_cast<float>(min_effective));
                    int32_t clamped = v > static_cast<float>(max_effective) ? max_effective :
                                     (v < static_cast<float>(min_effective) ? min_effective :
                                      static_cast<int32_t>(v));
                    samples[i] = static_cast<int32_t>(
                        static_cast<uint32_t>(clamped) << shift);
                }
            } else {
                // S32_LE / S24_IN_32_LSB: full int32 multiply, symmetric truncation.
                // S32_LE is EXEMPT from dither — the full
                // int32 range provides precision headroom beyond what the gain
                // multiply can disturb. Same rule as PcmPacker's ditherActive gate
                // which excludes S32_LE for the same reason.
                // Double-width intermediate keeps boost-induced
                // overflow representable; saturating clamp catches it.
                // The clamp is the sample's EFFECTIVE depth: true S32 keeps +-2^31; S24_IN_32_LSB (g_gain_lsb_bits = 24) clamps and counts at
                // +-2^23, because its sample lives in the low 24 bits and a product past them would wrap there (6,000,000 x 1.5 = 9,000,000
                // would be written 0x895440 and read as -7,777,216). For S32 the bounds are the int32 limits exactly.
                const double clamp_hi = g_gain_lsb_bits > 0 ? static_cast<double>((int64_t{1} << (g_gain_lsb_bits - 1)) - 1) : 2147483647.0;
                const double clamp_lo = g_gain_lsb_bits > 0 ? -static_cast<double>(int64_t{1} << (g_gain_lsb_bits - 1)) : -2147483648.0;
                for (int i = 0; i < count; i++) {
                    float g = is_stereo ? ((i & 1) ? gain_right : gain_left) : gain_left;
                    if (g == 1.0f) continue;
                    double v = static_cast<double>(samples[i]) * g;
                    dvc_clamped += (v > clamp_hi) | (v < clamp_lo);
                    samples[i] = v > clamp_hi ? static_cast<int32_t>(clamp_hi) :
                                 (v < clamp_lo ? static_cast<int32_t>(clamp_lo) : static_cast<int32_t>(v));
                }
            }
            break;
        }
        default:
            break;  // Unknown subslot size — skip gain (defense-in-depth)
    }
    g_diag_dvc_clamp_count += dvc_clamped;  // one add per call; plain counter under g_transport_mutex
}

// ---- Pending-normalization promotion ----
//
// All four helpers below require g_transport_mutex to be held by the caller
// (the worker holds it across assembly; the JNI entries take it), matching
// g_boundary_markers' discipline. g_norm_live itself is atomic (the packed factor + ceiling pair)
// so ApplyGain's read needs no lock.

// Guard at the JNI seam, once per call (never in the worker loop). Two classes,
// two cures, both logged once per call:
//   - NaN / infinity → UNITY. The value carries no level at all (NaN propagates
//     through the multiply; an infinity saturates every sample), so the wire
//     carries the lever pair alone rather than garbage.
//   - finite and ≤ 0 → the FLOOR kNormalizationFactorFloor (1e-5, −100 dB). A
//     negative factor would invert the signal and a zero would mute it; both
//     come from a corrupt tag or a Kotlin-side arithmetic slip whose intent was
//     "very quiet", so the cure mutes (to the floor) rather than blasts at unity.
// Either way a Kotlin-side defect, not a listener state.
static constexpr float kNormalizationFactorFloor = 1e-5f;
static float SanitizeNormalizationFactor(float factor, const char* site) {
    if (!std::isfinite(factor)) {
        LOGE("%s: non-finite normalization factor %f — clamped to unity",
             site, (double)factor);
        return 1.0f;
    }
    if (factor <= 0.0f) {
        LOGE("%s: non-positive normalization factor %f — clamped to the floor %g",
             site, (double)factor, (double)kNormalizationFactorFloor);
        return kNormalizationFactorFloor;
    }
    return factor;
}

// The ceiling's own guard: NaN / infinity / a non-positive value carries no
// bound, so it is clamped to 1.0 (full scale of the file's own true peak), never to the sentinel: a
// corrupt ceiling must not silently become "no ceiling". The sentinel FLT_MAX is finite and passes.
static float SanitizeNormalizationCeiling(float ceiling, const char* site) {
    if (!std::isfinite(ceiling) || ceiling <= 0.0f) {
        LOGE("%s: invalid normalization ceiling %f — clamped to 1.0", site, (double)ceiling);
        return 1.0f;
    }
    return ceiling;
}

// Live write — used by non-boundary writers and the T14 path (which flushed
// the reservoir first, so an at-once write is exact there). One packed store: the pair is one unit.
static void SetNormalizationLive(float factor, float ceiling) {
    g_norm_live.store(PackNorm(factor, ceiling), std::memory_order_relaxed);
}

// Stage behind the bytes already in the reservoir: the factor takes effect on
// the first byte appended AFTER this call — the same instant and the same
// cursor nativeSetBoundaryMarker records for the §TR6(b) marker.
//
// Pacing-thread contract (the same one the bridge's commit-time normalization reads run under):
// the stage runs on the pacing thread inside the §TR6(a) commitCallback, BEFORE
// setBoundaryMarker, under the same written-cursor value — the pacing thread is
// the only appender and it is inside the callback, so no append can interleave
// and the staged threshold equals the marker's. g_cumulative_written_bytes is
// written only under g_reservoir.mutex (AppendToReservoir, FlushReservoir), so
// it is read here under that mutex, nested inside the caller's
// g_transport_mutex — the order the worker already establishes every iteration
// (g_transport_mutex at the top of its loop → g_reservoir.mutex inside
// ReadFromReservoir), never the reverse anywhere in this file.
//
// When the newest entry still sits ahead of the written cursor (the unplaced entry, or a moved natural
// entry), the stage first relocates that entry to this stage's threshold and sets its moved bit, then pushes its own entry
// there. Nothing is refused, and the FIFO keeps one entry per commit. With no entry ahead of the cursor the stage only pushes.
static void StageNormalizationAtWrittenLocked(float factor, float ceiling) {
    long long written;
    {
        std::lock_guard<std::mutex> reservoir_lock(g_reservoir.mutex);
        written = g_cumulative_written_bytes;
    }
    if (!g_pending_norm.empty() && g_pending_norm.back().threshold > written) {
        g_pending_norm.back().threshold = written;
        g_pending_norm.back().moved = true;
    }
    g_pending_norm.push_back({written, factor, ceiling, false});
}

// The threshold move. Moves the NEWEST pending entry, which must be the unplaced
// entry (LLONG_MAX) or sit exactly at the written cursor, to written + delta_frames * bytes-per-frame, and sets its
// moved bit. Returns delta_frames, or -1 (nothing changed) when the FIFO is empty, the newest entry is neither,
// delta_frames < 0, the frame size is not set, or the new threshold would overflow. The caller's float law follows
// this return, never its request. Both callers run on the pacing thread while the written cursor is the mix's first
// byte (W), so delta_frames 0 places the entry at W and the crossfade's length places it at W + R.
static long long MoveNewestPendingNormByLocked(long long delta_frames) {
    const int bpf = g_bytes_per_frame;
    long long written;
    {
        std::lock_guard<std::mutex> reservoir_lock(g_reservoir.mutex);
        written = g_cumulative_written_bytes;
    }
    if (g_pending_norm.empty() || delta_frames < 0 || bpf <= 0 || delta_frames > (LLONG_MAX - written) / bpf) return -1;
    PendingNorm& newest = g_pending_norm.back();
    if (newest.threshold != LLONG_MAX && newest.threshold != written) return -1;
    newest.threshold = written + delta_frames * bpf;
    newest.moved = true;
    return delta_frames;
}

// Overwrite the NEWEST pending entry's factor (a mode toggle / backstop landing
// while a boundary is STAGED re-levels the incoming track, never the outgoing one);
// with nothing pending it is a live write. The newest entry may be the skip's unplaced
// entry or a moved natural entry ahead of the written cursor: the write reaches it
// there, and its threshold and moved bit are untouched. The Kotlin
// bridge counts a boundary as pending from the commit but stages it only at the
// audible boundary (after the resampler's look-ahead), so a toggle landing in that
// window finds the FIFO empty and re-levels the OUTGOING track's last look-ahead
// live; the incoming track is staged correctly afterwards from the toggled state.
static void UpdatePendingNormalizationLocked(float factor, float ceiling) {
    if (g_pending_norm.empty()) {
        SetNormalizationLive(factor, ceiling);
    } else {
        g_pending_norm.back().factor = factor;
        g_pending_norm.back().ceiling = ceiling;
    }
}

// Marker-loss rule: a pending factor is promoted ONLY when the bytes
// it was waiting behind cease to exist — the reservoir FLUSH (nativeFlushReservoir:
// seek, T14) and the transport reset/open (unity + an emptied FIFO there, not
// this call). The NEWEST entry wins — the source already IS the newest track —
// and the FIFO empties. nativeClearBoundaryMarkers does NOT call this:
// the clear runs on Main ahead of the pacing thread's flush, and the
// outgoing tail is still being played across that dispatch latency.
static void PromoteNewestPendingNormLocked() {
    if (g_pending_norm.empty()) return;
    g_norm_live.store(PackNorm(g_pending_norm.back().factor, g_pending_norm.back().ceiling), std::memory_order_relaxed);
    g_pending_norm.clear();
}

// The withdrawal for the skip fade, a sibling of FlushReservoir for the T14 rite step 1. Instead of purging the outgoing track's unplayed ring bytes it keeps a GUARD of them,
// copies out the bytes beyond the guard (up to max_bytes) for the session to mix, and truncates the ring
// at the cut. Only the Wide float RESERVOIR skip reaches it; every other T14 flushes.
//
// Results: > 0 the bytes copied out (frame-aligned, at least min_bytes: the caller's floor, enforced here under the
// locks so a positive result is always one the host admits); kWithdrawNothing (0) fewer than min_bytes lay beyond the guard;
// kWithdrawFailed (-1) refused before any change (bad arguments, no ring, a seek in flight, a non-PCM wire). Nothing is
// modified on 0 or -1, so the caller's flush then runs on an untouched ring.
//
// The cut is g_cumulative_drained_bytes + the guard, frame-aligned UP (the guard is a floor). The URBs in
// flight are untouched: no g_seek_active is set and no URB is drained. The pending-normalization entries at
// or before the cut are kept and those beyond it are dropped, none promoted (the bytes they waited behind
// are never deployed). The pair in force at the cut is the newest kept entry's, else the live pair.
// Without hold, one entry is then staged AT the cut carrying that pair, so the guard plays under the outgoing
// track's factor and the T14 seed's UPDATE_PENDING write re-levels that entry, and with it every byte written
// after the cut. With hold set, the entry pushed is instead ONE unplaced entry (threshold LLONG_MAX, moved
// clear) carrying that same pair: nothing promotes at the cut, the guard and the host's prefix play under the
// live pair (the outgoing track's), the seed's UPDATE_PENDING write re-levels only the unplaced entry, and the threshold move places
// it later. The pair in force at the cut is written to *factor_out and *ceiling_out (when non-null) on
// success only. The copy is clamped before any change at the earliest popped entry that carries moved: it
// ends at that threshold (the bytes past it were written for the next track's level), and a clamped length
// under min_bytes is kWithdrawNothing, the ring, fill and FIFO untouched. Unmoved popped entries clamp
// nothing. The integrity generation is bumped, a no-op unless the session is integrity-eligible (never
// under Wide).
//
// Caller holds g_transport_mutex (the worker assembles under it, so no drain interleaves). Lock order:
// g_transport_mutex, then g_reservoir.mutex (StageNormalizationAtWrittenLocked takes the latter itself, so
// it runs after this function's reservoir scope closes; the pacing thread, the only appender, is here).
static constexpr int kWithdrawNothing = 0;
static constexpr int kWithdrawFailed = -1;

static int WithdrawReservoirLocked(int guard_bytes, int max_bytes, int min_bytes, uint8_t* out, int out_capacity,
                                   bool hold = false, float* factor_out = nullptr, float* ceiling_out = nullptr) {
    const int bpf = g_bytes_per_frame;
    if (bpf <= 0 || guard_bytes < 0 || max_bytes <= 0 || out == nullptr || out_capacity < bpf) {
        return kWithdrawFailed;
    }
    if (g_seek_active.load()) return kWithdrawFailed;
    // The skip fade is a PCM act: a DoP or native-DSD wire is refused (the flush then runs).
    if (!g_gain_applicable) return kWithdrawFailed;

    int copied = 0;
    {
        std::lock_guard<std::mutex> lock(g_reservoir.mutex);
        if (!g_reservoir.buffer || g_reservoir.capacity_bytes <= 0) return kWithdrawFailed;
        const int cap = g_reservoir.capacity_bytes;
        const int fill = g_reservoir.fill.load();
        const long long cut_ll = ((static_cast<long long>(guard_bytes) + bpf - 1) / bpf) * bpf;
        if (cut_ll >= fill) return kWithdrawNothing;
        const int cut = static_cast<int>(cut_ll);
        if (fill - cut < min_bytes) return kWithdrawNothing;
        int n = std::min(fill - cut, std::min(max_bytes, out_capacity));
        n = (n / bpf) * bpf;
        // The clamp, before any change: the bytes past a popped moved entry were written for the next track's level.
        // The FIFO is in threshold order, so the first popped moved entry is the earliest.
        const long long cut_abs_early = g_cumulative_written_bytes - (fill - cut);
        for (const PendingNorm& entry : g_pending_norm) {
            if (entry.threshold > cut_abs_early && entry.moved) {
                n = static_cast<int>(std::min<long long>(n, entry.threshold - cut_abs_early));
                n = (n / bpf) * bpf;
                break;
            }
        }
        if (n <= 0 || n < min_bytes) return kWithdrawNothing;

        // Copy out [read_pos + cut, + n), wrap-aware.
        const int start = (g_reservoir.read_pos + cut) % cap;
        const int first = std::min(n, cap - start);
        memcpy(out, g_reservoir.buffer + start, first);
        if (n > first) memcpy(out + first, g_reservoir.buffer, n - first);
        copied = n;

        // Truncate at the cut: everything beyond it (copied or not) is discarded. written - drained == fill
        // still holds, since the drain cursor does not move.
        g_reservoir.write_pos = start;
        g_reservoir.fill.store(cut);
        g_cumulative_written_bytes -= (fill - cut);
    }

    BumpIntegrityGenerationOnly();

    const long long cut_abs = g_cumulative_written_bytes;
    float factor, ceiling;
    UnpackNorm(g_norm_live.load(std::memory_order_relaxed), &factor, &ceiling);
    while (!g_pending_norm.empty() && g_pending_norm.back().threshold > cut_abs) g_pending_norm.pop_back();
    if (!g_pending_norm.empty()) { factor = g_pending_norm.back().factor; ceiling = g_pending_norm.back().ceiling; }
    if (factor_out != nullptr) *factor_out = factor;
    if (ceiling_out != nullptr) *ceiling_out = ceiling;
    if (hold) {
        g_pending_norm.push_back({LLONG_MAX, factor, ceiling, false});
    } else {
        StageNormalizationAtWrittenLocked(factor, ceiling);
    }
    // Boundary markers beyond the cut name bytes that will never be deployed: dropped. The fired-event FIFO is
    // cleared as the flush clears it (the tap's cancel already voided every pending boundary).
    while (!g_boundary_markers.empty() && g_boundary_markers.back().threshold > cut_abs) g_boundary_markers.pop_back();
    { std::lock_guard<std::mutex> event_lock(g_boundary_event_mutex); g_fired_event_epochs.clear(); }
    return copied;
}

// Assembly-time promotion (native, byte-exact; a hard step).
//
// buffer/chunk_bytes is the chunk ReadFromReservoir just returned;
// drained_before is the drain cursor BEFORE that read (so the chunk covers
// [drained_before, drained_before + chunk_bytes) in written-byte units). While
// the FIFO front's threshold lies inside the chunk, the chunk is split at the
// threshold: the part before it gets the current factor, the entry is promoted,
// and the remainder continues under the new factor. A threshold at (or, for
// safety, before) the chunk start promotes first and gains the whole chunk. The
// split point is frame-aligned by construction: every append is frame-aligned
// (the Frame law at nativeWrite*; a partial append is capacity − fill, and the
// reservoir capacity is aligned down to a multiple of g_bytes_per_frame at its one
// sizing site — nativeOpenIsoOutput, through ReservoirCapacityFor and
// AlignReservoirCapacityToFrame — so capacity − fill is frame-aligned too), every drain is
// frame-aligned (URB packets are whole frames), and the threshold is a value
// of the written cursor — a sum of frame-aligned appends. The align-down
// branch below is therefore unreachable; it is kept as a logged guard, never a
// silent mid-frame split. Thresholds beyond the chunk stay queued.
//
// Integrity taps: the source CRC (pre-gain) is taken by the worker BEFORE this
// call and the transport CRC (post-gain) AFTER it, both over the same
// hash_offset/hash_bytes window — this split changes WHICH factor each byte
// receives, never which bytes are hashed, so those taps are untouched.
static void ApplyGainAcrossPendingNorm(uint8_t* buffer, int chunk_bytes, long long drained_before) {
    int offset = 0;
    const int bpf = g_bytes_per_frame > 0 ? g_bytes_per_frame : 1;
    while (!g_pending_norm.empty()
           && g_pending_norm.front().threshold < drained_before + chunk_bytes) {
        long long split = g_pending_norm.front().threshold - drained_before;
        if (split < 0) split = 0;                 // waited-behind bytes already gone: promote now
        int first_part = static_cast<int>(split);
        if (first_part % bpf != 0) {
            LOGE("Pending normalization threshold mid-frame: split=%d bpf=%d (aligned down)", first_part, bpf);
            first_part -= first_part % bpf;
        }
        if (first_part > offset) {
            ApplyGain(buffer + offset, first_part - offset);  // outgoing track's bytes, current factor
            offset = first_part;
        }
        g_norm_live.store(PackNorm(g_pending_norm.front().factor, g_pending_norm.front().ceiling), std::memory_order_relaxed);
        g_pending_norm.pop_front();
    }
    if (chunk_bytes > offset) {
        ApplyGain(buffer + offset, chunk_bytes - offset);
    }
}

// L/R channel CRC stride helpers.
//
// Stride through interleaved stereo bytes (L₀R₀ L₁R₁ …) and hash only the
// L-channel bytes (or only the R-channel bytes) into a running CRC accumulator.
// Frame layout produced by MonoToStereoByteSource:
//   L bytes: offsets [2*i*bps … 2*i*bps + bps)
//   R bytes: offsets [(2*i+1)*bps … (2*i+2)*bps)
// where bps = g_subslot_size and frame count = byte_count / (2 * bps).
//
// buf      — pointer to start of the region to hash (post hash_offset adjustment)
// byte_count — number of stereo bytes to process (must be a multiple of 2*bps)
// crc_in   — running CRC value to update
// Returns the updated CRC value.
//
// Extracted as standalone helpers so JUnit-driven native tests can
// call them directly with pre-corrupted buffers — a native test hook.
// Precondition: `byte_count` MUST be a multiple of `2*bps` (full stereo frames).
// Today this is enforced by upstream invariants — UAC2 URB packets are frame-aligned,
// `g_integrity_checkpoint_interval` is stereo-chunk byte size, and the `first_part`/
// `remainder` split inherits frame alignment from the transport-CRC site. If those
// upstream invariants are ever broken, this helper would silently drop trailing partial
// frames from the L/R CRC while the transport CRC continues to hash all bytes —
// producing L/R divergence that exactly mimics the structural regression the axis exists
// to detect. The debug assertion below catches any future violation at the call site.
static uLong UpdateLChannelCrc(uLong crc_in, const uint8_t* buf, int byte_count) {
    int bps = g_subslot_size;
    // Upper-bound guard — `scratch` is a fixed 4-byte
    // stack buffer (bps is 1/2/3/4 for every real format). Without this guard
    // a corrupted/future g_subslot_size > 4 would write past `scratch` (stack
    // overflow) instead of the graceful no-op ApplyGain's `default: break`
    // already uses for the analogous out-of-range case.
    if (bps <= 0 || bps > 4) return crc_in;
    int frame_bytes = 2 * bps;
#ifndef NDEBUG
    if (byte_count % frame_bytes != 0) {
        LOGE("UpdateLChannelCrc: byte_count=%d not aligned to 2*bps=%d — would silently drop partial frame",
             byte_count, frame_bytes);
        assert(byte_count % frame_bytes == 0);
    }
#endif
    int num_frames = byte_count / frame_bytes;
    // Scratch buffer on stack; bps is 1, 2, 3, or 4 — at most 4 bytes.
    uint8_t scratch[4];
    uLong crc = crc_in;
    for (int i = 0; i < num_frames; i++) {
        const uint8_t* l_src = buf + i * frame_bytes;
        for (int b = 0; b < bps; b++) scratch[b] = l_src[b];
        crc = crc32(crc, scratch, (uInt)bps);
    }
    return crc;
}

// Precondition: `byte_count` MUST be a multiple of `2*bps` (full stereo frames).
// Today this is enforced by upstream invariants — UAC2 URB packets are frame-aligned,
// `g_integrity_checkpoint_interval` is stereo-chunk byte size, and the `first_part`/
// `remainder` split inherits frame alignment from the transport-CRC site. If those
// upstream invariants are ever broken, this helper would silently drop trailing partial
// frames from the L/R CRC while the transport CRC continues to hash all bytes —
// producing L/R divergence that exactly mimics the structural regression the axis exists
// to detect. The debug assertion below catches any future violation at the call site.
static uLong UpdateRChannelCrc(uLong crc_in, const uint8_t* buf, int byte_count) {
    int bps = g_subslot_size;
    // Same upper-bound guard as UpdateLChannelCrc — see
    // that function's comment for the rationale (fixed 4-byte scratch buffer).
    if (bps <= 0 || bps > 4) return crc_in;
    int frame_bytes = 2 * bps;
#ifndef NDEBUG
    if (byte_count % frame_bytes != 0) {
        LOGE("UpdateRChannelCrc: byte_count=%d not aligned to 2*bps=%d — would silently drop partial frame",
             byte_count, frame_bytes);
        assert(byte_count % frame_bytes == 0);
    }
#endif
    int num_frames = byte_count / frame_bytes;
    uint8_t scratch[4];
    uLong crc = crc_in;
    for (int i = 0; i < num_frames; i++) {
        const uint8_t* r_src = buf + i * frame_bytes + bps;
        for (int b = 0; b < bps; b++) scratch[b] = r_src[b];
        crc = crc32(crc, scratch, (uInt)bps);
    }
    return crc;
}

// Pure-function extraction of the post-gain straddle-split hash block, used by both the worker's
// hash loop and the gtest, so the two cannot desync.
//
// This function is the SINGLE implementation both the worker and the gtest
// call. It touches NO globals — every input is a parameter, every output is
// returned in IntegrityHashDelta. The worker does all atomic stores and the
// bytes_hashed/chunks_hashed fetch_adds caller-side; this keeps the function
// pure and unit-callable without a live reservoir/USB session.
//
// Invariant (highest consequence): for do_lr == false, the returned
// transport_crc and the crc32 call sequence over the transport bytes are
// BYTE-FOR-BYTE IDENTICAL to the do_lr == true case and to the inline code it replaced — the
// crc32 calls that build transport_crc are never gated by do_lr, only the
// UpdateLChannelCrc/UpdateRChannelCrc calls are. Pinned by
// StraddleSplitInvariant4 in the on-device gtest.
struct IntegrityHashDelta {
    uLong transport_crc = 0;
    uLong l_crc = 0;
    uLong r_crc = 0;
    // True iff this call crossed a checkpoint boundary (interval > 0 and the
    // straddle condition fired). When true, checkpoint_bytes/checkpoint_crc
    // (and checkpoint_l/checkpoint_r when do_lr) hold the values AT the
    // boundary — i.e. before the post-boundary remainder was folded in.
    bool checkpoint_hit = false;
    long long checkpoint_bytes = 0;
    uLong checkpoint_crc = 0;
    uLong checkpoint_l = 0;
    uLong checkpoint_r = 0;
};

static IntegrityHashDelta HashChunkWithStraddle(
        const uint8_t* hash_buf, int hash_bytes, int interval,
        long long content_before, uLong transport_in,
        bool do_lr, uLong l_in, uLong r_in) {
    IntegrityHashDelta out;
    uLong transport_crc = transport_in;
    uLong l_crc = l_in;
    uLong r_crc = r_in;

    if (interval > 0) {
        long long next_boundary = ((content_before / interval) + 1) * (long long)interval;
        if (content_before < next_boundary && content_before + hash_bytes >= next_boundary) {
            int first_part = (int)(next_boundary - content_before);
            transport_crc = crc32(transport_crc,
                reinterpret_cast<const Bytef*>(hash_buf), (uInt)first_part);
            if (do_lr) {
                l_crc = UpdateLChannelCrc(l_crc, hash_buf, first_part);
                r_crc = UpdateRChannelCrc(r_crc, hash_buf, first_part);
            }
            // Snapshot checkpoint at boundary — BEFORE the remainder is folded
            // in, matching the real worker's store timing (assertable directly by the gtest).
            out.checkpoint_hit = true;
            out.checkpoint_bytes = next_boundary;
            out.checkpoint_crc = transport_crc;
            if (do_lr) {
                out.checkpoint_l = l_crc;
                out.checkpoint_r = r_crc;
            }
            // Hash remainder (0 if exact boundary — crc32 with len=0 is identity).
            int remainder = hash_bytes - first_part;
            if (remainder > 0) {
                transport_crc = crc32(transport_crc,
                    reinterpret_cast<const Bytef*>(hash_buf) + first_part, (uInt)remainder);
                if (do_lr) {
                    l_crc = UpdateLChannelCrc(l_crc, hash_buf + first_part, remainder);
                    r_crc = UpdateRChannelCrc(r_crc, hash_buf + first_part, remainder);
                }
            }
        } else {
            transport_crc = crc32(transport_crc,
                reinterpret_cast<const Bytef*>(hash_buf), (uInt)hash_bytes);
            if (do_lr) {
                l_crc = UpdateLChannelCrc(l_crc, hash_buf, hash_bytes);
                r_crc = UpdateRChannelCrc(r_crc, hash_buf, hash_bytes);
            }
        }
    } else {
        transport_crc = crc32(transport_crc,
            reinterpret_cast<const Bytef*>(hash_buf), (uInt)hash_bytes);
        if (do_lr) {
            l_crc = UpdateLChannelCrc(l_crc, hash_buf, hash_bytes);
            r_crc = UpdateRChannelCrc(r_crc, hash_buf, hash_bytes);
        }
    }

    out.transport_crc = transport_crc;
    out.l_crc = l_crc;
    out.r_crc = r_crc;
    return out;
}

// The checkpoint SNAPSHOT's (checkpoint_crc/bytes/l_channel_crc/r_channel_crc/
// snapshot_generation) single-writer seqlock, extracted as a pure free
// function for the same reason HashChunkWithStraddle was extracted —
// so the on-device gtest can drive the REAL writer sequence
// (TestHarness_WriteCheckpointSnapshotSeqlocked, DIRECT call) from a
// concurrency test without a live worker thread. The generation is the FIFTH seqlock-protected field — the exact fix
// for the false-MISMATCH-on-seek mechanism: a reader can
// no longer observe a fresh generation paired with stale bytes, because both
// travel through the SAME odd/even critical section. Odd sequence = write in
// progress; even = stable. The release fence after the odd-store prevents
// the compiler/CPU from reordering the five checkpoint stores ahead of the
// odd mark; the final store uses release ordering so the reader's
// acquire-load synchronizes-with all five relaxed stores above it.
static void WriteCheckpointSnapshotSeqlocked(uLong checkpoint_crc, long long checkpoint_bytes,
                                              bool do_lr, uLong checkpoint_l, uLong checkpoint_r,
                                              int gen) {
    uint32_t seq = g_integrity_checkpoint_seq.load(std::memory_order_relaxed);
    g_integrity_checkpoint_seq.store(seq + 1, std::memory_order_relaxed);  // now odd
    std::atomic_thread_fence(std::memory_order_release);

    g_integrity_checkpoint_crc.store(checkpoint_crc, std::memory_order_relaxed);
    g_integrity_checkpoint_bytes.store(checkpoint_bytes, std::memory_order_relaxed);
    if (do_lr) {
        g_integrity_checkpoint_l_channel_crc.store(checkpoint_l, std::memory_order_relaxed);
        g_integrity_checkpoint_r_channel_crc.store(checkpoint_r, std::memory_order_relaxed);
    }
    // Build-hazard, non-negotiable: the snapshot generation is
    // stamped INSIDE this same seqlock critical section, as one of the five
    // protected fields — never as a raw store made elsewhere. This is what
    // makes {gen, bytes} a structurally-guaranteed coherent pair for the
    // reader (AssembleIntegrityBuf / ReadCheckpointSnapshotSeqlocked).
    g_integrity_snapshot_generation.store(gen, std::memory_order_relaxed);

    g_integrity_checkpoint_seq.store(seq + 2, std::memory_order_release);  // now even
}

// The SOLE
// entry-point that zeroes the checkpoint snapshot. Called ONLY from the two
// worker-thread-context reset sites (the gen_changed re-reset below, and
// nativeOpenIsoOutput's post-join session-open reset) — both are
// worker-thread-sequential with the checkpoint_hit write site, so
// single-writer of the snapshot holds structurally, not by convention.
// Always zeroes ALL FIVE snapshot fields through the ONE seqlocked
// helper — never zeroes some fields via the seqlock and bumps gen via a
// separate raw store. do_lr is unconditionally true (L/R checkpoint fields are
// always zeroed on reset, regardless of
// mono-dupe-session state).
static void ResetIntegrityWorkerSide(int gen) {
    ZeroRunningIntegrityCrcs();
    WriteCheckpointSnapshotSeqlocked(crc32(0L, Z_NULL, 0), 0, /*do_lr=*/true, 0, 0, gen);
}

// Transport worker thread (ADAPTIVE only)
// Drains reservoir into URBs at the USB isochronous cadence.
// Reap drives timing — synchronized to the bus, not a software timer.
static void TransportWorkerThread() {
    // Boost thread priority to match Kotlin's THREAD_PRIORITY_URGENT_AUDIO (-19).
    // Android maps nice values: -19 = highest non-root audio priority.
    // NOTE: setpriority(-19) silently fails on stock Android for non-platform apps —
    // RLIMIT_NICE prevents nice values below 0 via this syscall, returning EPERM
    // (logged as priority="default" below). The actual elevation that takes effect
    // for app threads is performed cross-thread from PacedStreamingSession.start()
    // via Process.setThreadPriority(workerTid, THREAD_PRIORITY_URGENT_AUDIO), which
    // routes through the framework's cgroup-based SchedPolicy::set_sched_policy()
    // path — that path IS permitted for app threads. This syscall remains here
    // only because it works on platform-privileged / rooted builds; do not remove.
    pid_t tid = syscall(SYS_gettid);
    int prio_result = setpriority(PRIO_PROCESS, tid, -19);
    LOGI("TransportWorker: started (ADAPTIVE reservoir mode, tid=%d, priority=%s)",
         tid, prio_result == 0 ? "-19" : "default");

    // Readiness handshake — expose TID to the Kotlin pacing thread so it can call
    // Process.setThreadPriority(workerTid, THREAD_PRIORITY_URGENT_AUDIO) cross-thread.
    {
        std::lock_guard<std::mutex> lk(g_worker_ready_mutex);
        g_worker_tid.store(tid, std::memory_order_release);
        g_worker_ready.store(true, std::memory_order_release);
    }
    g_worker_ready_cv.notify_all();

    int max_inflight_bytes = (int)((long long)g_sample_rate_hz * g_bytes_per_frame
                                   * g_max_inflight_ms / 1000);
    if (max_inflight_bytes < g_bytes_per_frame * 2) {
        max_inflight_bytes = g_bytes_per_frame * 2;
    }

    int max_urb_bytes = g_adaptive_packets_per_urb * g_max_packet_size;
    uint8_t* packet_buffer = new uint8_t[max_urb_bytes];
    uint8_t* silence_buffer = new uint8_t[max_urb_bytes];
    memset(silence_buffer, 0, max_urb_bytes);

    // Startup gate uses low_water (50ms), not target_fill (30s).
    // The reservoir fills to target depth organically as the producer
    // outpaces real-time consumption. Blocking on target_fill would delay
    // audio start by the full fill duration.
    int startup_gate_bytes = g_reservoir.low_water_bytes;
    LOGI("TransportWorker: waiting for reservoir fill >= startup gate (%d bytes, low_water)",
         startup_gate_bytes);
    while (!g_worker_stop_requested.load()
           && !g_teardown_pending.load(std::memory_order_acquire)) {
        if (g_reservoir.fill.load() >= startup_gate_bytes) break;
        usleep(1000);
    }
    LOGI("TransportWorker: reservoir primed (fill=%d, target=%dms), starting drain",
         g_reservoir.fill.load(), g_reservoir.target_fill_ms);

    while (!g_worker_stop_requested.load()) {
        if (g_teardown_pending.load(std::memory_order_acquire)) break;

        g_transport_mutex.lock();

        long long reap_start = MonotonicNanos();
        ReapAllCompletedUrbsLocked(g_device_fd);
        SubmitPendingFeedbackUrbs(g_device_fd);
        long long reap_ns = MonotonicNanos() - reap_start;
        g_diag_total_worker_reap_wait_ns += reap_ns;
        if (reap_ns > g_diag_max_worker_reap_wait_ns)
            g_diag_max_worker_reap_wait_ns = reap_ns;
        // Publish the wire position (disarmed: two relaxed loads; armed: at most every 20 ms).
        LumUsbPublishWire(reap_start + reap_ns);

        if ((int)g_iso_in_flight_urbs.size() >= g_active_queue_depth ||
            g_diag_inflight_bytes >= max_inflight_bytes) {
            g_diag_worker_backpressure_count++;
            g_transport_mutex.unlock();
            usleep(125);  // Wait briefly for completions
            continue;     // Re-enter loop, re-lock, re-reap
        }

        int reservoir_fill = g_reservoir.fill.load();
        bool submit_silence = false;

        if (reservoir_fill >= g_bytes_per_frame) {
            // Seek guard: while seek_active, hold off draining until the reservoir
            // accumulates to low_water_bytes. Without this, the worker drains each
            // small chunk as the session writes it — the pre-drain fill never reaches
            // low_water, seek_active never clears, and the reservoir stays permanently
            // empty. Treat "data present but below low_water during seek" identically
            // to the empty-reservoir case: fall through to the seek-active wait below.
            if (g_seek_active.load() && reservoir_fill <= g_reservoir.low_water_bytes) {
                submit_silence = true;
            }
        }

        if (!submit_silence && reservoir_fill >= g_bytes_per_frame
            && !g_drain_paused.load(std::memory_order_acquire)) {
            int packet_lengths[64];  // max g_adaptive_packets_per_urb
            int num_packets = 0;
            int chunk_bytes = 0;

            while (num_packets < g_adaptive_packets_per_urb) {
                int pkt_len = ComputeNextIsoPacketLengthLocked();
                int avail = g_reservoir.fill.load() - chunk_bytes;
                if (pkt_len > avail) pkt_len = (avail / g_bytes_per_frame) * g_bytes_per_frame;
                if (pkt_len <= 0) break;

                packet_lengths[num_packets] = pkt_len;
                chunk_bytes += pkt_len;
                num_packets++;
            }

            if (num_packets > 0 && chunk_bytes > 0) {
                // Pre-read generation check: detect FlushReservoir (seek) eagerly.
                // Runs on EVERY iteration with data, not just when hash_this_chunk
                // is true. This ensures g_worker_last_gen is updated even when the
                // worker processes silence or watermark-gated bytes, so the first
                // legitimate post-seek content chunk is not falsely discarded.
                // Acquire ordering synchronizes with FlushReservoir's release store
                // on g_integrity_live_generation.
                int current_gen = g_integrity_live_generation.load(std::memory_order_acquire);
                bool gen_changed = (current_gen != g_worker_last_gen);
                if (gen_changed) {
                    g_worker_last_gen = current_gen;
                    // Re-reset CRC state to undo any stale-chunk contamination from
                    // a previous iteration where FlushReservoir or a generation bump ran
                    // AFTER our gen check but BEFORE our hash (the window spans the read,
                    // the URB slot allocation and the copy, since the hash follows them).
                    // FlushReservoir reset the CRCs,
                    // but the stale hash may have overwritten the reset. This re-reset
                    // is on the worker thread, sequentially after any stale hash from
                    // a prior iteration, and before the next hash — guaranteed clean.
                    // This is one of the TWO worker-context reset
                    // sites, so it goes through ResetIntegrityWorkerSide — the SOLE
                    // snapshot-zeroing entry-point (single-writer invariant). Stamps
                    // the snapshot generation to current_gen (the NEW generation this
                    // worker just observed), seqlocked alongside the zeroed bytes/crc/
                    // l/r — a reader can never see this new generation paired with
                    // stale bytes. This site's guard
                    // (if (g_integrity_eligible)) is load-bearing and stays here.
                    if (g_integrity_eligible) {
                        ResetIntegrityWorkerSide(current_gen);
                    }
                }

                // The drain cursor before this read, captured
                // under the reservoir mutex, positions this chunk for the
                // pending-normalization promotion at ApplyGainAcrossPendingNorm
                // and for the Sealed Witness hash window.
                long long norm_drained_before = 0;
                int actual_read = ReadFromReservoir(packet_buffer, chunk_bytes, &norm_drained_before);
                if (actual_read <= 0) {
                    // Concurrent FlushReservoir emptied the reservoir between the
                    // packet-building loop (which saw fill > 0 without the mutex)
                    // and ReadFromReservoir (which sees fill == 0 under the mutex).
                    // packet_buffer contains stale data — do not hash or submit.
                    // Must unlock before continue — same pattern as the backpressure
                    // continue above. g_transport_mutex is non-recursive.
                    g_transport_mutex.unlock();
                    continue;
                }
                // Sealed Witness: byte-granular straddle split at the gen watermark.
                // §TR6(c).
                //
                // chunk_start..chunk_end is the drain-position range this read covered:
                // chunk_start is norm_drained_before, g_cumulative_drained_bytes as
                // ReadFromReservoir captured it under g_reservoir.mutex, and the read
                // advanced that cursor by exactly actual_read. wm is the arm watermark
                // (stored by the arm, by BumpIntegrityGenerationOnly and by FlushReservoir
                // in the same units): bytes at/above wm belong to the NEW generation;
                // bytes below wm belong to the previous generation and must be skipped.
                // wm is loaded after the read returns.
                //
                // Three cases:
                //   Case A — all bytes below wm (chunk_end <= wm): hash_bytes = 0, skip.
                //   Case B — all bytes at/above wm (chunk_start >= wm): hash all actual_read bytes.
                //   Case C — straddle (chunk_start < wm < chunk_end):
                //             hash_offset = wm - chunk_start; hash only [hash_offset, actual_read).
                //
                // g_integrity_bytes_hashed is incremented by hash_bytes only (eligible bytes).
                //
                // Both source_crc (pre-gain) and transport_crc (post-gain) use the SAME
                // hash_offset and hash_bytes so the byte boundary is identical across the
                // two accumulators — §TR6(c) symmetry requirement.
                //
                // No gen_changed gate here — the gen_changed re-reset block above
                // clears stale contamination; this block is the per-chunk eligible-byte filter.
                long long wm = g_integrity_arm_watermark.load(std::memory_order_relaxed);

                long long chunk_start = norm_drained_before;
                long long chunk_end   = chunk_start + actual_read;
                int hash_offset;  // byte offset into the chunk where hashing begins
                int hash_bytes;   // number of bytes to hash
                if (!g_integrity_eligible || wm < 0 || chunk_end <= wm) {
                    hash_offset = 0;
                    hash_bytes  = 0;
                } else if (chunk_start >= wm) {
                    hash_offset = 0;
                    hash_bytes  = actual_read;
                } else {
                    hash_offset = (int)(wm - chunk_start);
                    hash_bytes  = actual_read - hash_offset;
                }
                bool hash_this_chunk = (hash_bytes > 0);

                if (hash_this_chunk) {
                    // Pre-gain source CRC — same hash_offset/hash_bytes as transport CRC.
                    // This stays intentionally pre-gain and unsplit
                    // (single unconditional crc32, no checkpoint interval) — it is the
                    // upstream reference tap, out of the shared post-gain split below.
                    g_integrity_source_crc.store(
                        crc32(g_integrity_source_crc.load(std::memory_order_relaxed),
                            reinterpret_cast<const Bytef*>(packet_buffer) + hash_offset,
                            (uInt)hash_bytes),
                        std::memory_order_relaxed);
                }
                // Post-reservoir gain: the chunk is
                // split at any pending-normalization threshold it straddles and
                // the factor is promoted at that byte (worker holds g_transport_mutex).
                // actual_read, not chunk_bytes: the drain cursor advanced by exactly
                // actual_read inside ReadFromReservoir, so the chunk's extent in
                // written-byte units must match it. An empty reservoir (actual_read == 0) is already
                // skipped by the actual_read <= 0 check above, before the hash window is computed. A partial
                // read is unreachable today: the single pacing thread appends and flushes, and then blocks on
                // g_transport_mutex, which the worker holds; no guard is added.
                ApplyGainAcrossPendingNorm(packet_buffer, actual_read, norm_drained_before);
                // Luminous tap: the bytes AFTER gain / DVC and BEFORE the post-gain transport CRC. The post-gain
                // transport CRC and the checkpoint CRC (below, after the URB slot allocation and copy, over slot->buffer)
                // are computed AFTER the tap has read these bytes, while the
                // source CRC (pre-gain) was taken BEFORE it. On an integrity-eligible, unity-gain session the witness
                // therefore proves the tap read-only (an alteration would turn VERIFIED into MISMATCH); on a
                // non-eligible session (Wide, EQ), and under DVC or normalisation, it proves nothing. The tap reads
                // packet_buffer and nothing else, touches no integrity atomic, and sits outside every hash_this_chunk
                // block, so it runs on EVERY session (EQ and float included). Stamp = content frames: the drain
                // cursor before this read / bytes-per-frame. No allocation, lock, syscall or JNI here. Disarmed it
                // costs two relaxed loads: the divisions run only when a reader holds the lease.
                if (g_lum_usb != nullptr && g_lum_usb->WantsTap()) {
                    g_lum_usb->Tap(packet_buffer, actual_read / g_bytes_per_frame,
                                   norm_drained_before / g_bytes_per_frame);
                }
                IsoUrbSlot* slot = AllocateIsoUrbSlot(num_packets, packet_lengths, chunk_bytes);
                if (!slot) { g_last_error = "urb_alloc_failed"; break; }
                memcpy(slot->buffer, packet_buffer, chunk_bytes);
                slot->source_bytes = chunk_bytes;  // source audio

                if (hash_this_chunk) {
                    // Post-gain transport CRC with checkpoint boundary-split.
                    // The split is computed in terms of content_before (per-track hash
                    // cursor = g_integrity_bytes_hashed), then rebased by hash_offset.
                    //
                    // The per-channel L/R CRC
                    // accumulation (mono-dupe sessions) is folded in here so it witnesses the byte
                    // range from the formatted payload to the URB buffer, including the gain stage.
                    // It reuses this block's own
                    // split decision (content_before/next_boundary/first_part/remainder)
                    // — one straddle decision shared by L, R, and transport CRCs, never
                    // re-derived. do_lr gates all L/R work; when false (non-mono-dupe
                    // sessions) this block's transport_crc computation is byte-identical
                    // to the path without L/R work (§TR6(c) parity, general-path regression guard).
                    long long content_before = g_integrity_bytes_hashed.load(std::memory_order_relaxed);
                    int interval = g_integrity_checkpoint_interval;
                    uLong transport_crc = g_integrity_transport_crc.load(std::memory_order_relaxed);

                    bool do_lr = g_integrity_mono_dupe_session;
                    uLong l_crc = 0, r_crc = 0;
                    if (do_lr) {
                        l_crc = g_integrity_l_channel_crc.load(std::memory_order_relaxed);
                        r_crc = g_integrity_r_channel_crc.load(std::memory_order_relaxed);
                    }
                    const uint8_t* hash_buf =
                        reinterpret_cast<const uint8_t*>(slot->buffer) + hash_offset;

                    // The straddle-split hash math is a pure free function (HashChunkWithStraddle, defined above) shared
                    // verbatim with the on-device gtest — no hand-copied replica.
                    // This block only owns the atomic stores; the math lives in one place.
                    IntegrityHashDelta delta = HashChunkWithStraddle(
                        hash_buf, hash_bytes, interval, content_before, transport_crc,
                        do_lr, l_crc, r_crc);

                    if (delta.checkpoint_hit) {
                        // Single-writer seqlock over the
                        // checkpoint SNAPSHOT — closes the store-adjacency
                        // tear (a JNI reader interleaved between the
                        // transport/L/R checkpoint stores could otherwise observe a torn
                        // triple), AND stamps current_gen — the generation this
                        // worker iteration observed at the top of the loop — into the
                        // SAME seqlock-protected group as the bytes/crc/l/r. This is
                        // the fix for the false-MISMATCH-on-seek mechanism: a reader
                        // can never see a generation paired with a bytes value from a
                        // DIFFERENT checkpoint instant. The write sequence itself
                        // lives in ONE place (WriteCheckpointSnapshotSeqlocked,
                        // defined above) shared verbatim with the on-device gtest's
                        // concurrency proof (TestHarness_WriteCheckpointSnapshotSeqlocked)
                        // — no hand-copied replica of the seqlock write pattern.
                        WriteCheckpointSnapshotSeqlocked(delta.checkpoint_crc, delta.checkpoint_bytes,
                                                          do_lr, delta.checkpoint_l, delta.checkpoint_r,
                                                          current_gen);
                    }

                    g_integrity_transport_crc.store(delta.transport_crc, std::memory_order_relaxed);
                    if (do_lr) {
                        g_integrity_l_channel_crc.store(delta.l_crc, std::memory_order_relaxed);
                        g_integrity_r_channel_crc.store(delta.r_crc, std::memory_order_relaxed);
                    }
                    // Only eligible bytes advance the per-track hash cursor.
                    g_integrity_bytes_hashed.fetch_add(hash_bytes, std::memory_order_relaxed);
                    g_integrity_chunks_hashed.fetch_add(1, std::memory_order_relaxed);
                }

                long long submit_start = MonotonicNanos();
                if (SubmitIsoUrb(g_device_fd, slot)) {
                    g_iso_in_flight_urbs.push_back(slot);
                } else {
                    FreeIsoUrbSlot(slot);
                }
                long long submit_ns = MonotonicNanos() - submit_start;
                if (submit_ns > g_diag_max_worker_submit_ns)
                    g_diag_max_worker_submit_ns = submit_ns;

                int frames = chunk_bytes / g_bytes_per_frame;
                g_diag_bytes_written += chunk_bytes;
                g_diag_frames_written += frames;
                g_diag_write_count++;
            }
        } else {
            submit_silence = true;
        }

        if (submit_silence && (int)g_iso_in_flight_urbs.size() < g_active_queue_depth) {
            // Seek silence uses the silence pattern
            // infrastructure (g_silence_pattern with DoP marker continuity).
            // Bailing out without URBs during seek pops budget DACs,
            // so we submit domain-correct silence URBs to keep the DAC clocked.

            // Classify silence: seek > graceful_drain > pause > starvation
            int silence_pkt_len = ComputeNextIsoPacketLengthLocked();
            int silence_frames = silence_pkt_len / g_bytes_per_frame;

            if (g_seek_active.load()) {
                g_diag_seek_silence_frames += silence_frames;
            } else if (g_graceful_drain.load()) {
                g_diag_graceful_drain_silence_frames += silence_frames;
            } else if (g_pause_active.load()) {
                g_diag_pause_silence_frames += silence_frames;
            } else {
                g_diag_reservoir_starvation_count++;
                g_diag_starvation_silence_frames += silence_frames;
            }

            if (reservoir_fill < g_reservoir.low_water_bytes && reservoir_fill >= 0) {
                g_diag_reservoir_low_water_events++;
            }

            int pkt_lengths[1] = { silence_pkt_len };
            IsoUrbSlot* slot = AllocateIsoUrbSlot(1, pkt_lengths, silence_pkt_len);
            if (!slot) { g_last_error = "urb_alloc_failed"; break; }
            slot->source_bytes = 0;  // silence — not source audio
            // Tile silence pattern with persistent offset for DoP marker continuity.
            if (g_silence_pattern != nullptr && g_silence_pattern_len > 0) {
                for (int i = 0; i < silence_pkt_len; i++) {
                    slot->buffer[i] = g_silence_pattern[g_silence_pattern_offset];
                    g_silence_pattern_offset = (g_silence_pattern_offset + 1) % g_silence_pattern_len;
                }
            } else {
                memset(slot->buffer, g_silence_byte, silence_pkt_len);
            }

            long long submit_start = MonotonicNanos();
            if (SubmitIsoUrb(g_device_fd, slot)) {
                g_iso_in_flight_urbs.push_back(slot);
                // Count silence in total output — DAC receives these bytes
                g_diag_bytes_written += silence_pkt_len;
                g_diag_frames_written += silence_frames;
                g_diag_write_count++;
            } else {
                FreeIsoUrbSlot(slot);
            }
            long long submit_ns = MonotonicNanos() - submit_start;
            if (submit_ns > g_diag_max_worker_submit_ns)
                g_diag_max_worker_submit_ns = submit_ns;

            // Track submitted frames for diagnostics.
            // Completion is signalled at reap-time in ProcessReapedOutUrb().
            if (g_graceful_drain.load() && !g_graceful_drain_complete.load()) {
                g_graceful_drain_submitted_frames += silence_frames;
            }
        }

        // Seek-active clear — unconditional, outside both the drain and silence paths.
        // Inside the drain block it would be unreachable while submit_silence=true
        // (seek active), causing permanent mute once seek silence engaged. Evaluated
        // after both paths: reservoir refills during silence submission, and once it crosses
        // low_water_bytes the flag clears, silencing stops, and audio resumes next iteration.
        if (g_seek_active.load() && reservoir_fill > g_reservoir.low_water_bytes) {
            g_seek_active.store(false);
        }

        g_transport_mutex.unlock();

        if (reservoir_fill < g_bytes_per_frame) {
            // Brief wait — don't spin. 125µs = one high-speed microframe.
            usleep(125);
        }
    }

    delete[] packet_buffer;
    delete[] silence_buffer;

    // Readiness handshake exit: reset TID and ready flag under the mutex, symmetric
    // with the pre-spawn reset in nativeOpenIsoOutput (:4000-4002) and with the
    // readiness-set store that now also lives inside the lock.
    {
        std::lock_guard<std::mutex> lk(g_worker_ready_mutex);
        g_worker_ready.store(false, std::memory_order_release);
        g_worker_tid.store(-1, std::memory_order_release);
    }

    LOGI("TransportWorker: stopped");
}

// =====================================================================
// Helpers
// =====================================================================

static long long MonotonicNanos() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

// wMaxPacketSize is decoded EXACTLY ONCE, in Kotlin (DescriptorScanner.normalizeMaxPacketSize:
// payload bits 10:0 times the high-bandwidth transaction count). The value that reaches
// nativeOpenIsoOutput is already bytes per service interval; native takes it as given. A second
// decode here turned a decoded 2048 (0x0800) into payload 0 -> 0 bytes -> new uint8_t[0] and a
// 64-byte write.

// Packet rate is resolved by Kotlin (UsbIsoMath.packetRateHz) and passed via JNI.

static void ResetDiagnosticsLocked() {
    g_diag_bytes_written = 0;
    g_diag_frames_written = 0;
    g_diag_write_count = 0;
    g_diag_last_packet_length = 0;
    g_diag_urbs_submitted = 0;
    g_diag_urbs_completed = 0;
    g_diag_submit_failures = 0;
    g_diag_reap_failures = 0;
    g_diag_inflight_bytes = 0;
    g_inflight_source_bytes = 0;
    g_diag_inflight_urb_count = 0;
    g_diag_first_urb_logged = false;
    g_diag_feedback_submitted = 0;
    g_diag_feedback_reaped = 0;
    g_diag_feedback_anomalies = 0;
    g_diag_feedback_empty_reaps = 0;
    g_diag_feedback_last_errno = 0;
    g_diag_drain_timeout_count = 0;
    g_diag_iso_frame_errors = 0;
    // Reset per-open one-shot flag
    // alongside the counter it gates.
    g_diag_iso_frame_error_burst_logged = false;
    g_diag_packet_clamp_count = 0;
    g_diag_packet_clamp_logged = false;
    g_diag_dvc_clamp_count = 0;
}

// =====================================================================
// URB allocation
// =====================================================================

static IsoUrbSlot* AllocateIsoUrbSlot(int num_packets, const int* packet_lengths, int total_length) {
    auto* slot = new IsoUrbSlot();
    size_t urb_size = sizeof(usbdevfs_urb) + num_packets * sizeof(usbdevfs_iso_packet_desc);
    slot->urb = (usbdevfs_urb*) calloc(1, urb_size);
    // Page-aligned heap buffer, not a usbfs mmap region: usbfs copies it into its own
    // kernel buffer inside the SUBMITURB ioctl. The transport hash reads this buffer
    // just before submit; if it ever becomes a usbfs mmap region (the kernel would then
    // read it in place), the hash site must be revisited.
    slot->buffer = (unsigned char*) aligned_alloc(4096, ((total_length + 4095) / 4096) * 4096);
    if (!slot->urb || !slot->buffer) {
        LOGE("AllocateIsoUrbSlot: allocation failed (urb=%p, buf=%p)", slot->urb, slot->buffer);
        free(slot->urb);
        free(slot->buffer);
        delete slot;
        return nullptr;
    }
    slot->expected_length = total_length;
    slot->submitted = false;

    slot->urb->type = USBDEVFS_URB_TYPE_ISO;
    slot->urb->endpoint = g_endpoint_address;
    // USBDEVFS_URB_ISO_ASAP: schedule this URB at the next available frame.
    // Without this flag, the kernel expects a valid start_frame; since calloc
    // zeroes start_frame to 0 (a frame long past), the HC silently drops the
    // URB — data appears written but never reaches the bus. Legacy transport
    // set this flag and produced audible output; omitting it caused silence.
    slot->urb->flags = USBDEVFS_URB_ISO_ASAP;
    slot->urb->buffer = slot->buffer;
    slot->urb->buffer_length = total_length;
    slot->urb->number_of_packets = num_packets;

    for (int i = 0; i < num_packets; i++) {
        slot->urb->iso_frame_desc[i].length = packet_lengths[i];
    }

    return slot;
}

static void FreeIsoUrbSlot(IsoUrbSlot* slot) {
    if (!slot) return;
    free(slot->buffer);
    free(slot->urb);
    delete slot;
}

// =====================================================================
// Packet length computation — frame-remainder accumulator
// =====================================================================

static int ComputeNextIsoPacketLengthLocked() {
    // Integer accumulator: always runs for instant fallback readiness.
    // Exact Bresenham arithmetic — no FP drift.
    int int_numerator = g_stream_frame_remainder + g_sample_rate_hz;
    int int_frames = int_numerator / g_packet_period_hz;
    g_stream_frame_remainder = int_numerator % g_packet_period_hz;

    int frames;
    if (g_feedback_trusted && g_feedback_smoothed > 1.0) {
        // Adaptive pacing.
        // Track DAC's actual oscillator rate via double accumulator.
        // Sub-Hz precision across millions of packets.
        g_adaptive_accumulator += g_feedback_smoothed;
        frames = (int)(g_adaptive_accumulator / (double)g_packet_period_hz);
        g_adaptive_accumulator -= frames * (double)g_packet_period_hz;
    } else {
        frames = int_frames;
    }

    if (frames == 0) frames = 1;

    int packet_length = frames * g_bytes_per_frame;

    if (packet_length > g_max_packet_size) {
        int max_frames = g_max_packet_size / g_bytes_per_frame;
        if (max_frames < 1) max_frames = 1;
        const int wanted_length = packet_length;
        packet_length = max_frames * g_bytes_per_frame;
        // The clamp is witnessed, never silent. Counter -> diagnostics index kDiagPacketClampCount;
        // one warning per open (a per-packet log would flood the worker at 8 kHz).
        g_diag_packet_clamp_count++;
        if (!g_diag_packet_clamp_logged) {
            g_diag_packet_clamp_logged = true;
            LOGW("Packet clamped: wanted %d bytes, endpoint maximum %d, sent %d "
                 "(first of a per-open count carried in the transport diagnostics)",
                 wanted_length, g_max_packet_size, packet_length);
        }
    }

    g_diag_last_packet_length = packet_length;
    return packet_length;
}

// =====================================================================
// URB submit with EBUSY retry
// =====================================================================

static bool SubmitIsoUrb(int fd, IsoUrbSlot* slot) {
    for (int attempt = 0; attempt < kSubmitRetryMax; attempt++) {
        int ret = ioctl(fd, USBDEVFS_SUBMITURB, slot->urb);
        if (ret == 0) {
            slot->submitted = true;
            g_diag_urbs_submitted++;
            g_diag_inflight_bytes += slot->expected_length;
            g_inflight_source_bytes += slot->source_bytes;
            g_diag_inflight_urb_count++;
            return true;
        }

        int err = errno;
        if (err == ENODEV || err == ENOENT || err == ESHUTDOWN) {
            g_last_error = "submit_permanent_failure_errno=" + std::to_string(err);
            g_diag_submit_failures++;
            // One-shot per-open
            // log on the 0→1 transition of submit failures. Single LOGW per transport
            // open is sufficient to surface the failure cohort in field logs.
            if (g_diag_submit_failures == 1) {
                LOGW("first URB submit failure this open: %s", g_last_error.c_str());
            }
            return false;
        }

        if (err == EBUSY && attempt < kSubmitRetryMax - 1) {
            usleep(kSubmitRetryDelayUs);
            continue;
        }

        g_last_error = "submit_failed_errno=" + std::to_string(err);
        g_diag_submit_failures++;
        // Also catch
        // EBUSY-exhausted / other-errno on the 0→1 transition.
        if (g_diag_submit_failures == 1) {
            LOGW("first URB submit failure this open: %s", g_last_error.c_str());
        }
        return false;
    }
    return false;
}

// =====================================================================
// URB reap — unified dispatch
// =====================================================================
//
// Linux usbdevfs has a single completion queue per device fd.
// REAPURBNDELAY dequeues the next completed URB regardless of endpoint.
// All reap call sites MUST dispatch through ClassifyReapedUrb to
// correctly handle both OUT audio URBs and feedback IN URBs.

enum class ReapResult { Success, NoneAvailable, Error };
enum class UrbOwner { OUT_AUDIO, FEEDBACK_IN, UNKNOWN };

static UrbOwner ClassifyReapedUrb(usbdevfs_urb* urb) {
    if (g_feedback_drain_active) {
        for (int i = 0; i < kFeedbackQueueDepth; i++) {
            if (g_feedback_slots[i].urb == urb) return UrbOwner::FEEDBACK_IN;
        }
    }
    for (auto& slot : g_iso_in_flight_urbs) {
        if (slot->urb == urb) return UrbOwner::OUT_AUDIO;
    }
    return UrbOwner::UNKNOWN;
}

static void ProcessReapedOutUrb(usbdevfs_urb* reaped) {
    for (auto it = g_iso_in_flight_urbs.begin(); it != g_iso_in_flight_urbs.end(); ++it) {
        if ((*it)->urb == reaped) {
            // On the pathological
            // wedge path a slot retained from a PRIOR session can be reaped here in a
            // LATER session, decrementing these current-session counters (possibly
            // below zero) and running the graceful-drain / boundary-marker side
            // effects below against the new session's state. This is memory-safe (the
            // free+erase is single and correct); the only cost is bounded diagnostic
            // accounting skew on a wedge that should never occur on a compliant HC.
            // Not gated on slot generation by design — the miscount is accepted.
            g_diag_inflight_bytes -= (*it)->expected_length;
            g_inflight_source_bytes -= (*it)->source_bytes;
            g_diag_inflight_urb_count--;
            // Only count source bytes, not silence
            g_cumulative_deployed_source_bytes += (*it)->source_bytes;
            // Reap-time completion — count reaped silence frames for confirmed delivery
            if (g_graceful_drain.load(std::memory_order_acquire)
                    && !g_graceful_drain_complete.load(std::memory_order_acquire)
                    && (*it)->source_bytes == 0) {
                int reaped_frames = (*it)->expected_length / g_bytes_per_frame;
                int prev = g_graceful_drain_reaped_frames.fetch_add(reaped_frames, std::memory_order_relaxed);
                int drain_target = (g_sample_rate_hz / 1000) * kGracefulDrainMs;
                if (prev + reaped_frames >= drain_target) {
                    g_graceful_drain_complete.store(true, std::memory_order_release);
                }
            }
            while (!g_boundary_markers.empty()
                   && g_cumulative_deployed_source_bytes >= g_boundary_markers.front().threshold) {
                {
                    std::lock_guard<std::mutex> event_lock(g_boundary_event_mutex);
                    g_fired_event_epochs.push_back(g_boundary_markers.front().epoch);
                }
                g_boundary_markers.pop_front();
            }
            // Inspect iso_frame_desc for HC delivery errors.
            // Non-zero status on OUT packets = kernel couldn't deliver to device.
            // -ENOENT excluded: expected during DISCARDURB drain, not an error.
            int last_pkt_status = 0;
            for (int i = 0; i < reaped->number_of_packets; i++) {
                int pkt_status = reaped->iso_frame_desc[i].status;
                if (pkt_status != 0 && pkt_status != -ENOENT) {
                    g_diag_iso_frame_errors++;
                    last_pkt_status = pkt_status;
                    break;  // Per-URB, not per-packet (avoid counter explosion)
                }
            }
            // One-shot per-open
            // log on first crossing of >=64 cumulative HC delivery errors. Surfaces
            // any "dead pipe" failure that doesn't manifest as a submit failure.
            if (!g_diag_iso_frame_error_burst_logged && g_diag_iso_frame_errors >= 64) {
                LOGW("ISO frame-error burst this open: count=%lld last_pkt_status=%d",
                     g_diag_iso_frame_errors, last_pkt_status);
                g_diag_iso_frame_error_burst_logged = true;
            }
            FreeIsoUrbSlot(*it);
            g_iso_in_flight_urbs.erase(it);
            g_diag_urbs_completed++;
            return;
        }
    }
}

/**
 * Decode a feedback payload by its ARRIVED length, not the declared/
 * requested width. mainline's rule (sound/usb/endpoint.c
 * snd_usb_handle_sync_urb): 4 bytes -> USB 2.0 §5.12.4.2 16.16 high-speed
 * samples-per-microframe; 3 bytes -> 10.14 full-speed samples-per-frame.
 * Any other length is undecodable. The 0.0 returned for an undecodable length is a DEFENSIVE fallback only,
 * never a sentinel the caller reads — ProcessFeedbackSampleLocked gates the
 * malformed-length/value-fault distinction on the ARRIVED LENGTH (actual)
 * directly, before this function is ever called, so this branch is
 * unreachable from that caller. A well-formed 3- or 4-byte payload whose
 * raw fixed-point value is literally 0 also returns 0.0 here — and that is
 * correct: it is a genuine value, not a malformed length, and the caller
 * (gating on actual, not on this return value) routes it to the band test
 * like any other value, not to the malformed-length diagnostic-only path
 * (delivery faults are exempt, never value faults — a stuck-at-zero
 * feedback pipe stays visible to the anomaly streak). Pure, file-static, called DIRECT by production
 * (ProcessFeedbackSampleLocked) and by the test harness
 * (TestHarness_FeedFeedbackSample) — no replicated logic (a copy of this body
 * could drift from production, so the harness calls this function directly).
 */
static double DecodeFeedbackSample(const uint8_t* buf, int len) {
    if (len == 4) {
        // High-speed 16.16: USB 2.0 §5.12.4.2 — value is ALWAYS samples per
        // microframe (125µs), regardless of bInterval. rateHz = (raw/2^16) × 8000.
        uint32_t raw = (uint32_t)buf[0]
                     | ((uint32_t)buf[1] << 8)
                     | ((uint32_t)buf[2] << 16)
                     | ((uint32_t)buf[3] << 24);
        return raw * 8000.0 / 65536.0;
    }
    if (len == 3) {
        // Full-speed 10.14: value is samples-per-frame (1ms). rateHz = (raw/2^14) × 1000.
        uint32_t raw = (uint32_t)buf[0]
                     | ((uint32_t)buf[1] << 8)
                     | ((uint32_t)buf[2] << 16);
        return raw * 1000.0 / 16384.0;
    }
    // Any other length: defensive fallback only. The caller never
    // reaches this branch — it gates on `actual` before ever calling this
    // function — so this return is unreachable in production; kept for a
    // caller that might one day call this function directly with an
    // unvalidated length.
    return 0.0;
}

/**
 * Search octave-shift candidates rateHz × 2^k, k ∈ [-kMaxShift,
 * +kMaxShift], k = 0 examined first, for the candidate nearest nominalHz
 * that lands inside the discovery window [0.75×nominalHz, 1.5×nominalHz]
 * (mainline's window, sound/usb/endpoint.c ~2108-2125). Returns
 * kNoShiftFound when no candidate lands inside the window. k = 0 examined
 * first is the tie-break rule; provably unreachable in practice (the
 * window's ratio is 2, so adjacent k co-occupy it only at one boundary
 * point where they are not equidistant) but kept for definition. Pure,
 * file-static, called DIRECT by production (ProcessReapedFeedbackUrb) and
 * by the test harness — no replicated logic.
 */
static int DiscoverFeedbackShift(double rateHz, double nominalHz) {
    if (nominalHz <= 0.0) return kNoShiftFound;
    const double windowLow = 0.75 * nominalHz;
    const double windowHigh = 1.5 * nominalHz;
    static constexpr int kShiftOrder[] = {0, -1, 1, -2, 2, -3, 3, -4, 4, -5, 5};
    // Drift guard: kShiftOrder's span must track the named kMaxShift constant
    // (declared alongside the discovery state, above) exactly — an edit to
    // one without the other would silently narrow or widen the candidate
    // search. Also the sole reference that keeps kMaxShift itself live.
    static constexpr int kShiftOrderCount = sizeof(kShiftOrder) / sizeof(kShiftOrder[0]);
    static_assert(kShiftOrderCount == 2 * kMaxShift + 1, "kShiftOrder must enumerate every k in [-kMaxShift, +kMaxShift]");
    static_assert(kShiftOrder[kShiftOrderCount - 1] == kMaxShift, "kShiftOrder must reach +kMaxShift");
    static_assert(kShiftOrder[kShiftOrderCount - 2] == -kMaxShift, "kShiftOrder must reach -kMaxShift");
    int bestShift = kNoShiftFound;
    double bestDelta = 0.0;
    for (int k : kShiftOrder) {
        double candidate = rateHz * std::exp2(static_cast<double>(k));
        if (candidate < windowLow || candidate > windowHigh) continue;
        double delta = std::fabs(candidate - nominalHz);
        if (bestShift == kNoShiftFound || delta < bestDelta) {
            bestShift = k;
            bestDelta = delta;
        }
    }
    return bestShift;
}

/**
 * The band, smoothing, convergence and trust body: takes one decoded rate in Hz and the nominal rate in Hz.
 * Called DIRECT by ProcessFeedbackSampleLocked (an explicit feedback sample, after decode and the octave
 * shift) and by ProcessAnsweringUrbLocked (one rate from a capture URB). One body, so the two sources share
 * the band rejection, the EMA, the anomaly streak, the convergence count and the one-way trust latch.
 */
static void ApplyFeedbackRateLocked(double interpreted, double nominal) {
    // ±2% nominal-relative rejection.
    // Real clock drift is ±50 ppm (±0.005%). Anything outside ±2% is
    // definitionally wrong — reject without feeding EMA.
    if (nominal <= 0 || interpreted < nominal * (1.0 - kFeedbackBandPercent)
                     || interpreted > nominal * (1.0 + kFeedbackBandPercent)) {
        g_feedback_anomaly_streak++;
        // Convergence tolerates sparse pre-trust anomalies.
        // Only a run of kTrustLossThreshold (16) consecutive
        // pre-trust anomalies breaks it. A pre-trust
        // streak below the threshold leaves g_convergence_count
        // untouched; further anomalies past the threshold re-zero an
        // already-zero counter (idempotent, not a bug). A reset on every
        // rejection would starve a device whose feedback pipe carries one
        // out-of-band sample per <64, steadily, of ever reaching
        // the 64 in-band hits it needs. "64 in-band samples without a 16-anomaly gap"
        // is what the comment below, the KDoc, and the
        // "CONVERGING (n/64)" screen label must agree on — the
        // label carries no "consecutive" claim.
        if (!g_feedback_trusted && g_feedback_anomaly_streak >= kTrustLossThreshold) {
            g_convergence_count = 0;
        }
        // Trust is a
        // one-way latch — a rejection while trusted does not reset
        // any counter or drop trust. It updates
        // g_diag_feedback_anomalies below and nothing else;
        // g_feedback_smoothed is left exactly as it was (hold-last)
        // so the sizer keeps pacing on the last accepted value.
        // A provisional lock
        // is not a verdict. While LOCKED and not yet trusted, ANY
        // band rejection returns discovery to UNDISCOVERED — a BARE
        // re-arm (no
        // trust was ever held to lose; spending a re-arm budget on a
        // still-settling PLL or a DAC reporting the previous rate
        // after a power-of-two change would be the wrong semantic).
        // The lock is re-examined on the very next decodable sample.
        if (!g_feedback_trusted && g_feedback_discovery == kFeedbackDiscoveryLocked) {
            g_feedback_discovery = kFeedbackDiscoveryUndiscovered;
            g_feedback_shift = 0;
            g_feedback_shift_factor = 1.0;
        }
        g_diag_feedback_anomalies++;
    } else {
        g_feedback_anomaly_streak = 0;

        if (g_feedback_smoothed < 1.0) {
            g_feedback_smoothed = interpreted;  // Cold-start seed
        } else {
            g_feedback_smoothed = 0.99 * g_feedback_smoothed + 0.01 * interpreted;
        }
        g_feedback_rate_q16.store((int64_t)(g_feedback_smoothed * 65536.0));

        // A valid sample while already trusted needs no further bookkeeping here —
        // the EMA update above already advanced g_feedback_smoothed,
        // and g_feedback_trusted is a one-way latch (never cleared
        // again this open). Only the pre-trust convergence count below still
        // moves.
        if (!g_feedback_trusted) {
            // Convergence: trust after N in-band samples toward
            // convergence (tolerant of sparse
            // pre-trust anomaly streaks below kTrustLossThreshold;
            // see the reset site above and the shift-scoping
            // purge at the lock site).
            g_convergence_count++;
            if (g_convergence_count >= kConvergenceThreshold) {
                g_feedback_trusted = true;
                // Seed adaptive accumulator from integer remainder
                // to minimize phase discontinuity at trust transition.
                g_adaptive_accumulator = (double)g_stream_frame_remainder;
                LOGI("Feedback trust established at %.2f Hz "
                     "(nominal %d Hz, delta %.1f ppm) — held for the "
                     "life of this transport open",
                     g_feedback_smoothed, g_sample_rate_hz,
                     (g_feedback_smoothed - nominal) / nominal * 1e6);
            }
        }
    }
}

/**
 * The reap-path body: everything ProcessReapedFeedbackUrb does once it has
 * read status/actual/buffer off the reaped URB — decode, discovery, band,
 * EMA, convergence, trust loss. Extracted so
 * the on-device test harness's TestHarness_FeedFeedbackSample can drive this
 * SAME path DIRECT, with a synthetic status/length/buffer, without needing a
 * live URB or USB device (a replicated copy of this body could drift from
 * production, so the harness calls this function directly).
 *
 * Parse feedback payload.
 * Guard: only parse URBs that returned valid data. Errored packets
 * (non-zero status) are skipped entirely — parsing corrupted buffers
 * produces garbage rate values that poison the EMA.
 * The width gate is `actual == 0`
 * (an empty completion — the DAC hasn't produced a new feedback sample this
 * service interval — parsing would read stale garbage). A non-empty reap is
 * decoded by its ARRIVED length (DecodeFeedbackSample), not the declared/
 * requested width, so a width-lying device decodes correctly.
 */
static void ProcessFeedbackSampleLocked(int status, int actual, const uint8_t* buf) {
    if (status != 0) {
        g_diag_feedback_anomalies++;
    } else if (actual == 0) {
        g_diag_feedback_empty_reaps++;
    } else {
        g_diag_feedback_width_arrived = actual;
        // Gate the malformed-length/
        // value-fault distinction on the ARRIVED LENGTH directly — never on
        // the decoded value. DecodeFeedbackSample's 0.0 return is not a
        // sentinel this caller reads: a well-formed 3/4-byte payload whose
        // raw value is literally 0 must decode to 0.0 and still reach the
        // band/streak/convergence path below like any other value (a
        // stuck-at-zero feedback pipe stays an anomaly stream, not an
        // exemption — delivery faults are exempt, never value faults).
        if (actual != 3 && actual != 4) {
            // Any arrived length other than 3 or 4 is a delivery
            // fault, not a value fault — diagnostic counter only, streak
            // and convergence unmoved, trust kept (matches the existing
            // status != 0 precedent).
            g_diag_feedback_anomalies++;
        } else {
            double rateHz = DecodeFeedbackSample(buf, actual);
            double nominal = (double)g_sample_rate_hz;

            // Apply the locked octave shift (0 for a declared-
            // truthful device, or any session not yet locked / not
            // permitted) before the band test. It uses
            // the cached factor, not a per-sample std::exp2 call — the
            // shift is constant between a lock and a re-arm.
            double interpreted = (g_feedback_discovery == kFeedbackDiscoveryLocked)
                ? rateHz * g_feedback_shift_factor
                : rateHz;

            if (g_feedback_discovery_permitted &&
                g_feedback_discovery == kFeedbackDiscoveryUndiscovered) {
                int shift = DiscoverFeedbackShift(rateHz, nominal);
                if (shift != kNoShiftFound) {
                    // A provisional lock is not a verdict, and neither is the
                    // convergence progress — or the EMA seed it cold-started
                    // — that a disproved interpretation earned. A re-lock on
                    // a DIFFERENT shift than the one g_convergence_shift
                    // currently names purges both g_convergence_count and
                    // g_feedback_smoothed unconditionally (a previous-rate
                    // cohort false-locks a wrong shift, earns
                    // credit and seeds the EMA under it, bare re-arms, then
                    // must not carry either into the correct re-lock). The
                    // credit alone is not a sufficient purge gate: the pre-trust convergence-break reset can
                    // already have zeroed g_convergence_count to 0 on its own
                    // (a ≥16-sample run of no-candidate/out-of-band decodes
                    // under the very lock this purge is now correcting)
                    // while g_feedback_smoothed still holds that lock's
                    // stale seed — an unconditional purge, not one gated on
                    // g_convergence_count > 0, is required to reach it too.
                    // A re-lock on the SAME shift (a blip on an
                    // otherwise-good lock) keeps its credit — this check is a no-op when
                    // shift == g_convergence_shift. On a fresh open
                    // (g_convergence_shift == 0), a first lock at a non-zero
                    // shift purges already-zero state — a no-op by
                    // construction.
                    const int    priorCredit = g_convergence_count;
                    const int    priorShift  = g_convergence_shift;
                    const double priorSeed   = g_feedback_smoothed;
                    const bool   didPurge    = (shift != g_convergence_shift);
                    if (didPurge) {
                        g_convergence_count = 0;
                        g_feedback_smoothed = 0.0;
                    }
                    g_convergence_shift = shift;

                    // Lock-establishing sample: shift and fall through
                    // to the SAME band/EMA/convergence code below in
                    // this same call (a truthful device locks
                    // at shift 0 on its first sample, which is also
                    // its first convergence sample: trust on exactly
                    // the 64th reap).
                    g_feedback_discovery = kFeedbackDiscoveryLocked;
                    g_feedback_shift = shift;
                    // Compute the factor ONCE, here, at lock —
                    // every subsequent sample in this lock reuses it.
                    g_feedback_shift_factor = std::exp2(static_cast<double>(shift));
                    interpreted = rateHz * g_feedback_shift_factor;
                    // Once-per-lock log, extended (no second
                    // log call, no per-sample cost) to note a purge when one
                    // actually discarded something. The
                    // note is keyed on didPurge, not on priorCredit alone:
                    // a same-shift re-lock never
                    // notes — didPurge is false, so nothing was discarded
                    // even when credit was standing; a fresh-open first lock at a non-zero
                    // shift never notes either — didPurge is true, but
                    // priorCredit == 0 and priorSeed < 1.0, so the purge only
                    // touches already-zero state (priorSeed >= 1.0 is the
                    // same cold-start threshold the EMA branch below already
                    // uses); a purge that discards only the EMA seed the convergence-break reset had
                    // already orphaned (priorCredit == 0, priorSeed >= 1.0)
                    // still notes, because that purge is real even though
                    // the credit had nothing left to lose.
                    char purgeNote[128];
                    purgeNote[0] = '\0';
                    if (didPurge && (priorCredit > 0 || priorSeed >= 1.0)) {
                        snprintf(purgeNote, sizeof(purgeNote),
                                 " (purged %d convergence samples and EMA seed "
                                 "%.2f Hz, accrued at shift=%d)",
                                 priorCredit, priorSeed, priorShift);
                    }
                    LOGI("Feedback interpretation locked: shift=%d rateHz=%.2f "
                         "interpreted=%.2f nominal=%d%s",
                         shift, rateHz, interpreted, g_sample_rate_hz, purgeNote);
                }
                // No candidate found: state stays UNDISCOVERED, tried
                // again next sample; interpreted stays unshifted and
                // (absent a coincidental match) fails the band test
                // below as an anomaly.
            }

            ApplyFeedbackRateLocked(interpreted, nominal);
        }
    }
}

static void ResetFeedbackTrustStateLocked();

/**
 * One reaped capture URB: at most one rate sample, formed from packet LENGTHS only (the payload is never read).
 *
 * A packet is good when its status is 0 and its length is a whole number of capture frames; only good packets
 * enter either sum, so an errored packet never counts as zero frames. rate = good frames / good packets x packet
 * rate. When fewer than half the packets are good the URB is a delivery fault: counted, no sample, the anomaly
 * streak and trust unmoved (as a malformed explicit arrival is handled).
 *
 * Samples start with the first URB in which EVERY packet is good and non-empty: an earlier, partial window (a
 * device starting mid-window) would seed the smoothing low. Earlier URBs are skipped and counted as empty reaps.
 *
 * The sample enters the one band/smoothing/convergence/trust body (ApplyFeedbackRateLocked). The octave
 * discovery and the 3/4-byte width gate belong to explicit samples and never apply here.
 */
static void ProcessAnsweringUrbLocked(const usbdevfs_urb* urb, int packet_count) {
    const int bytes_per_frame = g_capture_bytes_per_frame;
    int good_packets = 0;
    long long good_frames = 0;
    bool every_packet_full = true;
    for (int p = 0; p < packet_count; p++) {
        const int status = urb->iso_frame_desc[p].status;
        const int actual = urb->iso_frame_desc[p].actual_length;
        const bool whole = (status == 0) && (actual % bytes_per_frame == 0);
        if (whole) {
            good_packets++;
            good_frames += actual / bytes_per_frame;
        }
        if (!whole || actual == 0) every_packet_full = false;
    }

    if (good_packets * 2 < packet_count) {
        g_diag_feedback_anomalies++;
        return;
    }
    // Before sampling starts, a window with an empty or bad packet is an empty reap, not a sample.
    if (!g_answering_started && !every_packet_full) {
        g_diag_feedback_empty_reaps++;
        return;
    }

    // Capture-only band, in frames per window: the good packets of a window span good_packets / packet_rate
    // seconds, so the device delivers about sample_rate * good_packets / packet_rate frames, within one frame of
    // window quantisation and the clock error of both ends. A window outside it (a lost or duplicated packet, a
    // stalled stream) is a fault: counted, no sample, streak and trust unmoved. The start window must pass too.
    const double expected_frames = (double)g_sample_rate_hz * (double)good_packets / (double)g_packet_period_hz;
    if (std::fabs((double)good_frames - expected_frames) > 1.0 + kCaptureWindowClockErrorFraction * expected_frames) {
        g_diag_feedback_anomalies++;
        return;
    }

    const double rate_hz = (double)good_frames / (double)good_packets * (double)g_packet_period_hz;
    if (!g_answering_started) {
        g_answering_started = true;
        LOGI("Answering: first full capture window (%d packets) %.2f Hz (nominal %d Hz) - sampling begins",
             packet_count, rate_hz, g_sample_rate_hz);
    }

    const bool was_trusted = g_feedback_trusted;
    ApplyFeedbackRateLocked(rate_hz, (double)g_sample_rate_hz);
    if (!was_trusted && g_feedback_trusted) {
        LOGI("Answering: capture rate trusted at %.2f Hz", g_feedback_smoothed);
    }
}

/**
 * Disarm the mode for the rest of this open: the capture drain stops resubmitting, the trust state is reset (the
 * sizer reads the nominal rate again) and the cause is recorded. The capture alt stays held until the close
 * sets it back to alt 0.
 */
static void DisarmAnsweringLocked(int cause) {
    if (!g_answering_mode) return;
    g_answering_mode = false;
    g_answering_cause = cause;
    ResetFeedbackTrustStateLocked();
    LOGW("Answering: capture drain disarmed (cause %d); sizing returns to the nominal rate", cause);
}

/**
 * One reaped capture slot: its sample, then the resubmit. After a disarm the slot is only reaped (no sample, no
 * resubmit). The first refused resubmit disarms the mode.
 */
static void ProcessReapedCaptureUrb(FeedbackUrbSlot& slot, int fd) {
    if (!g_answering_mode) return;
    if (!g_answering_first_reap_logged) {
        g_answering_first_reap_logged = true;
        LOGI("Answering: first capture URB reaped (%d packets)", slot.packet_count);
    }
    ProcessAnsweringUrbLocked(slot.urb, slot.packet_count);
    if (ioctl(fd, USBDEVFS_SUBMITURB, slot.urb) == 0) {
        slot.submitted = true;
        g_diag_feedback_submitted++;
    } else {
        g_diag_feedback_last_errno = errno;
        DisarmAnsweringLocked(kAnsweringSubmitRefused);
    }
}

static void ProcessReapedFeedbackUrb(usbdevfs_urb* reaped, int fd) {
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        auto& slot = g_feedback_slots[i];
        if (slot.urb != reaped) continue;

        slot.submitted = false;
        g_diag_feedback_reaped++;

        if (slot.heap_buffer != nullptr) {   // a capture slot
            ProcessReapedCaptureUrb(slot, fd);
            return;
        }

        ProcessFeedbackSampleLocked(
            slot.urb->iso_frame_desc[0].status,
            slot.urb->iso_frame_desc[0].actual_length,
            slot.buffer);

        if (ioctl(fd, USBDEVFS_SUBMITURB, slot.urb) == 0) {
            slot.submitted = true;
            g_diag_feedback_submitted++;
        }
        return;
    }
}

/**
 * Reap all completed URBs non-blocking, dispatching each by type.
 */
static void ReapAllCompletedUrbsLocked(int fd) {
    while (true) {
        usbdevfs_urb* reaped = nullptr;
        if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &reaped) < 0) break;

        switch (ClassifyReapedUrb(reaped)) {
        case UrbOwner::OUT_AUDIO:
            ProcessReapedOutUrb(reaped);
            break;
        case UrbOwner::FEEDBACK_IN:
            ProcessReapedFeedbackUrb(reaped, fd);
            break;
        case UrbOwner::UNKNOWN:
            g_diag_feedback_anomalies++;
            LOGW("Reaped unknown URB %p", reaped);
            break;
        }
    }
}

/**
 * Block until at least one OUT URB completes, then dispatch it.
 * Used only for backpressure relief in WriteIsoQueuedLocked.
 * Returns Success if an OUT URB was reaped, NoneAvailable on timeout.
 *
 * If a feedback URB is reaped during the wait, it is processed
 * correctly via ProcessReapedFeedbackUrb and the wait continues —
 * backpressure needs an OUT URB completion to proceed.
 */
static ReapResult ReapOneOutUrbBlockingLocked(int fd, int timeout_ms) {
    int elapsed_ms = 0;
    while (elapsed_ms < timeout_ms) {
        usbdevfs_urb* reaped = nullptr;
        int ret = ioctl(fd, USBDEVFS_REAPURBNDELAY, &reaped);
        if (ret == 0 && reaped != nullptr) {
            switch (ClassifyReapedUrb(reaped)) {
            case UrbOwner::OUT_AUDIO:
                ProcessReapedOutUrb(reaped);
                return ReapResult::Success;
            case UrbOwner::FEEDBACK_IN:
                ProcessReapedFeedbackUrb(reaped, fd);
                // Not an OUT URB — continue waiting for backpressure relief
                break;
            case UrbOwner::UNKNOWN:
                g_diag_feedback_anomalies++;
                break;
            }
        } else if (ret < 0 && errno != EAGAIN) {
            g_diag_reap_failures++;
            return ReapResult::Error;
        } else {
            usleep(1000);  // 1ms between retries
            elapsed_ms++;
        }
    }
    return ReapResult::NoneAvailable;
}

// =====================================================================
// Feedback drain lifecycle
// =====================================================================

/**
 * Unconditional per-open reset of every trust/discovery field — fresh start
 * regardless of whether this open's drain ends up active or inactive.
 * Extracted so the on-device test harness's
 * TestHarness_ResetFeedbackTrustState can call the SAME reset logic
 * InitFeedbackDrainLocked calls, without needing the URB-allocation tail
 * that follows it (which requires a live USB device).
 */
static void ResetFeedbackTrustStateLocked() {
    // Reset ALL trust state — fresh start per transport open (DAC connect / new session).
    // This reset runs on EVERY open, for every
    // sync type, before the sync-type early return below.
    g_feedback_trusted = false;
    g_feedback_anomaly_streak = 0;
    g_convergence_count = 0;
    g_convergence_shift = 0;  // Fresh open, no credit, no accrued shift.
    g_feedback_smoothed = 0.0;
    g_feedback_rate_q16.store(0);
    g_adaptive_accumulator = 0.0;
    // Unconditional reset of every
    // interpretation-discovery field. Zero values (NOT_PERMITTED, 0, 0)
    // mean "inactive" — an inactive-drain open (either early return in
    // InitFeedbackDrainLocked) leaves them exactly here; only the
    // active-drain branch further below claims UNDISCOVERED.
    g_feedback_discovery = kFeedbackDiscoveryNotPermitted;
    g_feedback_shift = 0;
    g_feedback_shift_factor = 1.0;  // kept in lockstep with g_feedback_shift
    g_diag_feedback_width_arrived = 0;
}

/**
 * Answering mode, step one: allocate the capture slots, BEFORE the capture alt is selected. Each slot is one URB
 * of kAnsweringWindowMs of packets (128 at high speed bInterval 1, 16 at full speed), with a heap buffer sized for
 * the chosen capture alt's wMaxPacketSize per packet and one descriptor per packet. Everything is allocated first
 * and kept in g_answering_stage; a failure frees what was allocated. Nothing here touches the drain slots, so a
 * slot retained from a wedged close keeps its own allocation (URB and buffer leak together, never freed).
 */
static bool StageAnsweringSlotsLocked(int endpoint_address, int max_packet_size) {
    FreeAnsweringStageLocked();
    const int packets = std::clamp(g_packet_period_hz * kAnsweringWindowMs / 1000, 1, kAnsweringMaxPacketsPerUrb);
    const size_t urb_size = sizeof(usbdevfs_urb) + sizeof(usbdevfs_iso_packet_desc) * (size_t)packets;
    const size_t buffer_size = (size_t)packets * (size_t)max_packet_size;

    g_answering_stage.staged = true;   // so FreeAnsweringStageLocked frees a partial allocation
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        g_answering_stage.urbs[i] = (usbdevfs_urb*) calloc(1, urb_size);
        g_answering_stage.buffers[i] = (unsigned char*) calloc(1, buffer_size);
        if (!g_answering_stage.urbs[i] || !g_answering_stage.buffers[i]) {
            FreeAnsweringStageLocked();
            LOGW("Answering: capture slot allocation failed (%zu + %zu bytes per slot)", urb_size, buffer_size);
            return false;
        }
        usbdevfs_urb* urb = g_answering_stage.urbs[i];
        urb->type              = USBDEVFS_URB_TYPE_ISO;
        urb->endpoint          = endpoint_address;
        urb->flags             = USBDEVFS_URB_ISO_ASAP;
        urb->buffer            = g_answering_stage.buffers[i];
        urb->buffer_length     = (int)buffer_size;
        urb->number_of_packets = packets;
        for (int p = 0; p < packets; p++) urb->iso_frame_desc[p].length = max_packet_size;
    }
    g_answering_stage.packets = packets;
    g_answering_stage.buffer_size = (int)buffer_size;
    return true;
}

/**
 * Answering mode, step two (the mode is armed, so the stage is full): point the drain slots at the staged capture
 * URBs. Cannot fail. The smoothing is seeded at the nominal rate, so the first window moves it by the crystal's
 * error alone rather than seeding it from one partial window.
 */
static void CommitAnsweringSlotsLocked() {
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        auto& slot = g_feedback_slots[i];
        slot.submitted = false;
        slot.urb = g_answering_stage.urbs[i];
        slot.heap_buffer = g_answering_stage.buffers[i];
        slot.packet_count = g_answering_stage.packets;
        g_answering_stage.urbs[i] = nullptr;
        g_answering_stage.buffers[i] = nullptr;
    }
    g_answering_stage.staged = false;

    g_feedback_packet_size_actual = g_capture_max_packet_size;
    g_feedback_smoothed           = (double)g_sample_rate_hz;
    g_feedback_rate_q16.store(0);
    g_feedback_drain_active       = true;
    g_diag_feedback_submitted     = 0;
    g_diag_feedback_reaped        = 0;
    g_diag_feedback_anomalies     = 0;
    g_answering_started           = false;
    g_answering_first_reap_logged = false;
    LOGI("Answering: capture drain ep=0x%02x depth=%d packets/URB=%d (%d ms) maxPacket=%d bytesPerFrame=%d packetRateHz=%d",
         g_capture_endpoint_address, kFeedbackQueueDepth, g_feedback_slots[0].packet_count, kAnsweringWindowMs,
         g_capture_max_packet_size, g_capture_bytes_per_frame, g_packet_period_hz);
}

static void InitFeedbackDrainLocked() {
    ResetFeedbackTrustStateLocked();

    // Answering mode: the discovery state stays NOT_PERMITTED (the reset above) whatever
    // g_feedback_discovery_permitted says, so diagnostics never report a discovery that does not run.
    if (g_answering_mode) {
        CommitAnsweringSlotsLocked();
        return;
    }

    if (g_feedback_endpoint_address <= 0) {
        LOGI("Feedback drain: no endpoint — inactive");
        g_feedback_drain_active = false;
        return;
    }

    // Only ASYNC endpoints have meaningful feedback (DAC owns the clock).
    // SYNC: host owns clock, no feedback. ADAPTIVE: rate adjustment goes other direction.
    static constexpr int SYNC_TYPE_ASYNC_FB = 1;
    if (g_endpoint_sync_type != SYNC_TYPE_ASYNC_FB) {
        LOGI("Feedback drain: skipped for non-ASYNC sync type %d", g_endpoint_sync_type);
        g_feedback_drain_active = false;
        return;
    }

    // Active-drain-only initialisation —
    // only a session that will actually reap feedback samples gets to claim
    // UNDISCOVERED; an inactive drain never claims to be waiting for data.
    g_feedback_discovery = g_feedback_discovery_permitted
        ? kFeedbackDiscoveryUndiscovered
        : kFeedbackDiscoveryNotPermitted;

    // Descriptor wMaxPacketSize is authoritative (primary).
    // Kotlin-resolved speed-class-derived size is fallback when descriptor reports 0.
    const int descriptor_size = g_feedback_max_packet_size;
    const int kotlin_size = g_feedback_packet_size_from_kotlin;
    int fb_packet_size;
    const char* source;

    if (descriptor_size > 0) {
        fb_packet_size = descriptor_size;
        source = "descriptor";
        if (kotlin_size != descriptor_size) {
            LOGW("Feedback packet size: descriptor=%d disagrees with "
                 "speed-class-derived=%d. Using descriptor.",
                 descriptor_size, kotlin_size);
        }
    } else {
        fb_packet_size = kotlin_size;
        source = "fallback_speed_class";
        LOGI("Feedback packet size: no descriptor wMaxPacketSize — "
             "using speed-class fallback=%d", kotlin_size);
    }

    // Clamp to buffer capacity — safety invariant.
    if (fb_packet_size > kFeedbackBufferSize) {
        LOGW("Feedback packet size %d exceeds buffer %d — clamping",
             fb_packet_size, kFeedbackBufferSize);
        fb_packet_size = kFeedbackBufferSize;
    }

    LOGI("Feedback drain: ep=0x%02x depth=%d packetSize=%d bInterval=%d packetRateHz=%d (source=%s)",
         g_feedback_endpoint_address,
         kFeedbackQueueDepth,
         fb_packet_size,
         g_feedback_endpoint_interval,
         g_packet_period_hz,  // Kotlin-resolved, speed-class-aware
         source);

    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        auto& slot = g_feedback_slots[i];
        slot.submitted = false;
        slot.heap_buffer = nullptr;   // an explicit slot never carries a capture buffer (a retained one is leaked, never freed here)
        slot.packet_count = 1;
        memset(slot.buffer, 0, kFeedbackBufferSize);

        size_t urb_size = sizeof(usbdevfs_urb)
                        + sizeof(usbdevfs_iso_packet_desc);
        slot.urb = (usbdevfs_urb*) calloc(1, urb_size);

        slot.urb->type               = USBDEVFS_URB_TYPE_ISO;
        slot.urb->endpoint           = g_feedback_endpoint_address;
        slot.urb->flags              = USBDEVFS_URB_ISO_ASAP;
        slot.urb->buffer             = slot.buffer;
        slot.urb->buffer_length      = fb_packet_size;
        slot.urb->number_of_packets  = 1;
        slot.urb->iso_frame_desc[0].length = fb_packet_size;
    }

    g_feedback_packet_size_actual = fb_packet_size;
    g_feedback_smoothed          = 0.0;
    g_feedback_rate_q16.store(0);
    g_feedback_drain_active      = true;
    g_diag_feedback_submitted    = 0;
    g_diag_feedback_reaped       = 0;
    g_diag_feedback_anomalies    = 0;
}

/**
 * Submit any unsubmitted feedback URBs.
 * Non-blocking. Best-effort — failures are not fatal.
 * Feedback drain is hygiene, not correctness-critical.
 */
static void SubmitPendingFeedbackUrbs(int fd) {
    if (!g_feedback_drain_active) return;
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        auto& slot = g_feedback_slots[i];
        if (slot.submitted) continue;
        if (slot.heap_buffer != nullptr && !g_answering_mode) continue;   // a disarmed capture slot is not resubmitted
        if (ioctl(fd, USBDEVFS_SUBMITURB, slot.urb) == 0) {
            slot.submitted = true;
            g_diag_feedback_submitted++;
        } else {
            int err = errno;
            g_diag_feedback_last_errno = err;
            LOGW("Feedback URB[%d] SUBMITURB failed: errno=%d (%s) ep=0x%02x",
                 i, err, strerror(err),
                 slot.heap_buffer != nullptr ? g_capture_endpoint_address : g_feedback_endpoint_address);
            // A refused capture submit disarms the mode for this open (nothing is resubmitted afterwards).
            if (slot.heap_buffer != nullptr) {
                DisarmAnsweringLocked(kAnsweringSubmitRefused);
                return;
            }
        }
    }
}

/**
 * Cancel, free, and deactivate feedback drain.
 * Called during ResetTransportLocked after CancelInFlightUrbs.
 */
static void TeardownFeedbackDrainLocked(int fd) {
    if (!g_feedback_drain_active) return;

    bool any_retained = false;
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        auto& slot = g_feedback_slots[i];
        if (slot.submitted) {
            // RETAIN un-reaped feedback, do NOT free.
            // Still-submitted here means the post-kill drain in ResetTransportLocked
            // did NOT reap this urb (a vendor HC that didn't synchronously complete
            // it under SET_INTERFACE alt 0). The kernel may STILL reap it later
            // (processcompl → put_user into slot.urb); freeing now is the symmetric
            // feedback WAF the OUT path already retains against. DISCARD to request
            // unlink, but leave slot.urb allocated + submitted. If the next open
            // re-inits feedback, InitFeedbackDrainLocked overwrites slot.urb (leaking
            // this old urb — bounded, ≤kFeedbackQueueDepth per wedge); a reopen WITHOUT
            // feedback (non-ASYNC / no endpoint) instead leaks it until the kernel
            // reclaims it at terminal fd close (usbdev_release → destroy_all_async).
            // Either way a late kernel reap lands in the leaked-but-VALID old urb,
            // never freed memory — and is classified UNKNOWN (slot.urb no longer matches).
            // (Also covers the CleanupPartialOpenLocked caller, where feedback may be
            // genuinely in-flight: retain is strictly safer than freeing.)
            ioctl(fd, USBDEVFS_DISCARDURB, slot.urb);
            any_retained = true;
            // A retained capture slot keeps its heap_buffer: the pointer is its identity, so a late reap of this URB
            // is still read as a capture completion (inert once disarmed), never as an explicit sample. The buffer
            // is never freed while its URB is submitted: this teardown frees only the reaped branch below, and the
            // next init (CommitAnsweringSlotsLocked, or the explicit slot loop) overwrites the pointers without
            // freeing, so a retained URB and its buffer leak together.
            continue;
        }
        // Reaped (submitted == false) → kernel is done with this urb → safe to free.
        free(slot.urb);
        slot.urb = nullptr;
        free(slot.heap_buffer);   // nullptr (a no-op) for an explicit slot
        slot.heap_buffer = nullptr;
    }
    // Keep the drain flag TRUE if any feedback urb was retained un-reaped, so the
    // diagnostic surface (kDiagFeedbackActive) honestly reports feedback is still
    // kernel-owned. Next open's InitFeedbackDrainLocked re-asserts it; terminal close
    // (destroy_all_async) is the real reclaim. Only a fully-reaped drain clears it.
    g_feedback_drain_active = any_retained;
}

// =====================================================================
// Answering mode: quiesce the capture interface
// =====================================================================

/**
 * Quiesce the capture stream: discard the submitted capture URBs, then set the capture interface to alt 0 (the
 * kernel completes the discarded URBs onto the reapable list). Nothing is reaped here: the capture slots ride the
 * existing teardown. CancelInFlightUrbs' reap loop and the dequeue loop after it mark a reaped FEEDBACK_IN slot
 * unsubmitted without resubmitting it, and TeardownFeedbackDrainLocked frees each reaped slot (URB and buffer) and
 * retains, never frees, one the kernel has not completed (URB and buffer leak together).
 *
 * Two call sites, two outcomes. At ResetTransportLocked (straight after the playback alt 0, before
 * CancelInFlightUrbs) the reap loops named above reap and free the capture slots. At the top of
 * CleanupPartialOpenLocked nothing is reaped: every capture slot still submitted is retained with its buffer by
 * TeardownFeedbackDrainLocked and reclaimed by the terminal fd close, as explicit feedback slots are at that site.
 * Only while the capture alt is held (g_capture_interface >= 0): armed, or disarmed mid-open by a refused submit.
 * Precondition: g_transport_mutex held.
 */
static void QuiesceAnsweringLocked(int fd) {
    for (int i = 0; i < kFeedbackQueueDepth; i++) {
        if (g_feedback_slots[i].submitted) ioctl(fd, USBDEVFS_DISCARDURB, g_feedback_slots[i].urb);
    }
    usbdevfs_setinterface si = {};
    reinterpret_cast<unsigned int*>(&si)[0] = g_capture_interface;
    si.altsetting = 0;
    ioctl(fd, USBDEVFS_SETINTERFACE, &si);
    LOGI("Answering: capture interface %d set to alt 0", g_capture_interface);
    g_capture_interface = -1;
}

// =====================================================================
// Cancel in-flight URBs
// =====================================================================

static void CancelInFlightUrbs(int fd) {
    for (auto* slot : g_iso_in_flight_urbs) {
        if (slot->submitted) {
            ioctl(fd, USBDEVFS_DISCARDURB, slot->urb);
        }
    }

    // Reap loop with 200ms deadline — uses unified dispatch so
    // any feedback URBs reaped here are correctly handled too.
    int elapsed_ms = 0;
    while (!g_iso_in_flight_urbs.empty() && elapsed_ms < 200) {
        usbdevfs_urb* reaped = nullptr;
        int ret = ioctl(fd, USBDEVFS_REAPURBNDELAY, &reaped);
        if (ret == 0 && reaped != nullptr) {
            switch (ClassifyReapedUrb(reaped)) {
            case UrbOwner::OUT_AUDIO:
                ProcessReapedOutUrb(reaped);
                break;
            case UrbOwner::FEEDBACK_IN:
                // Don't resubmit during teardown — just mark not submitted
                for (int i = 0; i < kFeedbackQueueDepth; i++) {
                    if (g_feedback_slots[i].urb == reaped) {
                        g_feedback_slots[i].submitted = false;
                        g_diag_feedback_reaped++;
                        break;
                    }
                }
                break;
            case UrbOwner::UNKNOWN:
                g_diag_feedback_anomalies++;
                break;
            }
        } else {
            usleep(1000);
            elapsed_ms++;
        }
    }

    // RETAIN un-reaped residual, do NOT free.
    // The caller runs SET_INTERFACE alt 0 (synchronous usb_kill_urb) BEFORE this,
    // so the loop above normally reaps+frees every URB and this is empty. Any slot
    // still here is a true wedge (kernel never completed it even post-kill); freeing
    // it would let a later reap (processcompl → put_user) write into freed memory.
    // Leave it tracked — reclaimed by a later reap on the same ps or terminal close.
    // NO clear(): retained slots must persist so ClassifyReapedUrb still resolves them.
    if (!g_iso_in_flight_urbs.empty()) {
        LOGW("CancelInFlightUrbs: retaining %zu un-reaped URB slot(s) post-kill (wedge)",
             g_iso_in_flight_urbs.size());
    }
}

// =====================================================================
// Full transport reset
// =====================================================================

static void ResetTransportLocked() {
    // Stop worker thread BEFORE cancelling URBs.
    // Worker must stop submitting before we tear down the endpoint.
    if (g_transport_strategy == STRATEGY_RESERVOIR) {
        g_worker_stop_requested.store(true);
        g_reservoir.cv.notify_one();  // Wake worker if blocked on empty reservoir

        // Must release transport mutex to let worker exit its lock
        // (worker takes g_transport_mutex for URB submission).
        // We're being called with the mutex held by the close path.
        g_transport_mutex.unlock();
        if (g_worker_thread.joinable()) {
            g_worker_thread.join();
        }
        g_transport_mutex.lock();

        LumUsbClose();   // The worker is joined; release the ring (token released at close)
        DestroyReservoir();
        g_transport_strategy = STRATEGY_INLINE;
        g_active_queue_depth = kIsoQueueDepthDefault;
        g_max_inflight_ms = kMaxInflightMs;  // Reset to default until budget arrives

        g_diag_reservoir_low_water_events = 0;
        g_diag_reservoir_starvation_count = 0;
        g_diag_starvation_silence_frames = 0;
        g_diag_pause_silence_frames = 0;
        g_diag_seek_silence_frames = 0;
        g_diag_graceful_drain_silence_frames = 0;
        g_diag_max_append_stall_ns = 0;
        g_diag_max_worker_reap_wait_ns = 0;
        g_diag_max_worker_submit_ns = 0;
        g_diag_total_worker_reap_wait_ns = 0;
        g_diag_worker_backpressure_count = 0;

        // Reset control-plane atomics to prevent stale state leaking into next session
        g_pause_active.store(false);
        g_seek_active.store(false);
        g_drain_paused.store(false);
        g_graceful_drain.store(false);
        g_graceful_drain_complete.store(false);
        g_graceful_drain_submitted_frames = 0;
        g_graceful_drain_reaped_frames.store(0, std::memory_order_relaxed);
    }

    // Reset silence byte unconditionally — applies to both INLINE and RESERVOIR strategies.
    g_silence_byte = 0;
    g_dop_marker_even = true;
    // Symmetric reset with open path (defense-in-depth).
    // Both per-channel atomics reset to unity.
    g_gain_left.store(1.0f, std::memory_order_relaxed);
    g_gain_right.store(1.0f, std::memory_order_relaxed);
    g_duck_scale.store(1.0f, std::memory_order_relaxed);   // no duck
    // Normalization factor to unity, nothing pending, drain
    // cursor re-based with the write cursor below.
    g_norm_live.store(PackNorm(1.0f, kNormCeilingNone), std::memory_order_relaxed);   // factor 1.0 AND the no-ceiling sentinel
    g_pending_norm.clear();
    g_cumulative_drained_bytes = 0;
    g_gain_applicable = false;
    g_gain_shift_bits = 0;
    g_gain_lsb_bits = 0;
    delete[] g_silence_pattern;
    g_silence_pattern = nullptr;
    g_silence_pattern_len = 0;
    g_silence_pattern_offset = 0;
    g_boundary_markers.clear();
    { std::lock_guard<std::mutex> event_lock(g_boundary_event_mutex); g_fired_event_epochs.clear(); }
    g_cumulative_deployed_source_bytes = 0;
    g_cumulative_written_bytes = 0;

    if (g_device_fd >= 0) {
        int fd = g_device_fd;

        // SET_INTERFACE alt 0 FIRST. On a compliant kernel usb_set_interface →
        // usb_disable_endpoint synchronously usb_kill_urb's every in-flight URB on
        // the interface (OUT *and* feedback), completing them onto the reapable async
        // list before the drain below frees them. (Also releases interface bandwidth.)
        // In answering mode the drain's URBs live on a second interface (the capture
        // stream), so that interface gets its own quiesce right after this one
        // (QuiesceAnsweringLocked: discard, alt 0); the reaps below then serve its URBs too.
        // BUT correctness does NOT rest on that synchrony — vendor HCs (Qualcomm/
        // MediaTek/Exynos, cf. DrainInFlightUrbsLocked) may complete URBs lazily. The
        // actual WAF guarantee is the RETAIN discipline below: a slot is freed ONLY
        // after its urb has been reaped (ProcessReapedOutUrb / the feedback drain);
        // anything un-reaped is RETAINED, never freed — so the kernel's reap
        // (processcompl → put_user into slot->urb) can never land in freed memory,
        // on any kernel. SET_INTERFACE-first only makes the common case reap-and-free
        // now rather than retain-and-defer.
        usbdevfs_setinterface si = {};
        reinterpret_cast<unsigned int*>(&si)[0] = g_interface_number;
        si.altsetting = 0;
        ioctl(fd, USBDEVFS_SETINTERFACE, &si);

        // Answering mode only: quiesce the capture interface before any reap below.
        if (g_capture_interface >= 0) QuiesceAnsweringLocked(fd);

        // Drain-reap OUT (free-on-reap via ProcessReapedOutUrb) + reap feedback
        // (mark-unsubmitted, NO resubmit). RETAINS any un-reaped OUT residual —
        // never force-frees a slot the kernel can still reap (see CancelInFlightUrbs).
        CancelInFlightUrbs(fd);

        // Fully dequeue any remaining completed URBs the OUT-bounded drain didn't
        // reach (feedback, late OUT), dispatching so late OUT slots free+erase and
        // feedback slots mark unsubmitted — so the kernel holds NO completion
        // referencing a feedback slot before TeardownFeedbackDrainLocked frees it.
        // g_feedback_drain_active is still true here (cleared only in Teardown…),
        // so ClassifyReapedUrb resolves feedback completions correctly.
        usbdevfs_urb* reaped = nullptr;
        while (ioctl(fd, USBDEVFS_REAPURBNDELAY, &reaped) == 0) {
            switch (ClassifyReapedUrb(reaped)) {
            case UrbOwner::OUT_AUDIO:
                ProcessReapedOutUrb(reaped);
                break;
            case UrbOwner::FEEDBACK_IN:
                for (int i = 0; i < kFeedbackQueueDepth; i++) {
                    if (g_feedback_slots[i].urb == reaped) {
                        g_feedback_slots[i].submitted = false;
                        break;
                    }
                }
                break;
            case UrbOwner::UNKNOWN:
                // A completion matching neither a retained OUT slot nor a feedback
                // slot — the signal we'd want if a vendor kernel reaped something
                // unexpected in this new post-kill window. Count for symmetry with
                // CancelInFlightUrbs / DrainInFlightUrbsLocked.
                g_diag_feedback_anomalies++;
                break;
            }
            reaped = nullptr;
        }

        // Feedback URBs are now fully reaped + dequeued → free is safe (kernel done
        // with every feedback slot; no reap can follow this free).
        TeardownFeedbackDrainLocked(fd);

        usleep(kAltIdleSettleMs * 1000);

        close(fd);
    } else {
        // RETAIN, do NOT blind-free. g_device_fd<0
        // means the dup is already closed (a prior teardown set it to -1) and this
        // is the re-open path; a retained slot's async may still be live on the
        // shared usbdev ps, so freeing here is the deferred WAF
        // (the else-arm blind-free → next-session reap into freed memory). Leave
        // retained slots tracked in g_iso_in_flight_urbs — they are reclaimed by the
        // next session's reap on the freshly-dup'd fd (same ps — regime breaks reuse
        // the same UsbDeviceConnection), or, if a wedged urb never completes, by the
        // kernel's destroy_all_async (usbdev_release) at terminal last-ref fd close.
        // No clear().
        if (!g_iso_in_flight_urbs.empty()) {
            LOGW("ResetTransportLocked: retaining %zu un-reaped URB slot(s) across re-open "
                 "(Patient Teardown — reclaimed by next reap)",
                 g_iso_in_flight_urbs.size());
        }
    }

    g_transport_open = false;
    g_device_fd = -1;
    g_interface_number = -1;
    g_alternate_setting = -1;
    g_endpoint_address = -1;
    g_feedback_endpoint_address = -1;
    g_feedback_max_packet_size = 0;
    g_feedback_endpoint_interval = 1;
    // Answering mode: disarmed, capture geometry back to the -1 sentinels. A capture slot retained by a wedged
    // close is leaked with its buffer (see TeardownFeedbackDrainLocked); nothing here frees it.
    ResetAnsweringStateLocked();
    g_endpoint_sync_type = -1;
    g_max_packet_size = 0;
    g_sample_rate_hz = 0;
    g_channel_count = 0;
    g_subslot_size = 0;
    g_bytes_per_frame = 0;
    g_endpoint_interval = 1;
    g_clock_source_id = -1;
    g_ac_interface_number = -1;
    g_set_cur_succeeded = false;
    g_packet_period_hz = kDefaultPacketRateHz;
    g_stream_frame_remainder = 0;
    g_adaptive_accumulator = 0.0;
    g_teardown_pending.store(false, std::memory_order_release);

    ResetDiagnosticsLocked();
}

// =====================================================================
// Write with URB queuing
// =====================================================================

static int WriteIsoQueuedLocked(const unsigned char* data, int length) {
    if (g_teardown_pending.load(std::memory_order_acquire)) {
        return length;  // silent drain during teardown
    }

    // Native-side frame law invariant
    if (length % g_bytes_per_frame != 0) {
        g_last_error = "write_frame_misaligned";
        LOGE("Frame law violation: length=%d bytesPerFrame=%d", length, g_bytes_per_frame);
        return -1;
    }

    int max_inflight_bytes = (int)((long long)g_sample_rate_hz * g_bytes_per_frame
                                   * g_max_inflight_ms / 1000);
    if (max_inflight_bytes < g_bytes_per_frame * 2) {
        max_inflight_bytes = g_bytes_per_frame * 2;
    }

    int next_offset = 0;

    while (next_offset < length) {
        if (g_teardown_pending.load(std::memory_order_acquire)) {
            return length;
        }

        ReapAllCompletedUrbsLocked(g_device_fd);

        SubmitPendingFeedbackUrbs(g_device_fd);

        int packet_lengths[kMaxIsoPacketsPerUrb];
        int num_packets = 0;
        int chunk_bytes = 0;

        while (num_packets < kMaxIsoPacketsPerUrb && next_offset + chunk_bytes < length) {
            int pkt_len = ComputeNextIsoPacketLengthLocked();
            int remaining = length - next_offset - chunk_bytes;
            if (pkt_len > remaining) pkt_len = remaining;
            pkt_len = (pkt_len / g_bytes_per_frame) * g_bytes_per_frame;
            if (pkt_len <= 0) break;

            packet_lengths[num_packets] = pkt_len;
            chunk_bytes += pkt_len;
            num_packets++;
        }

        if (num_packets == 0) break;

        IsoUrbSlot* slot = AllocateIsoUrbSlot(num_packets, packet_lengths, chunk_bytes);
        if (!slot) {
            g_last_error = "urb_alloc_failed";
            return -1;
        }
        memcpy(slot->buffer, data + next_offset, chunk_bytes);
        next_offset += chunk_bytes;

        // Log first URB packet descriptors for field verification
        if (!g_diag_first_urb_logged) {
            g_diag_first_urb_logged = true;
            int show = std::min(num_packets, 8);
            LOGI("First URB: packets=%d totalBytes=%d", num_packets, chunk_bytes);
            for (int i = 0; i < show; i++) {
                int pkt_frames = packet_lengths[i] / g_bytes_per_frame;
                LOGI("  pkt[%d]: %d bytes (%d frames)", i, packet_lengths[i], pkt_frames);
            }
            if (num_packets > show) {
                LOGI("  ... (%d more packets)", num_packets - show);
            }
        }

        if (!SubmitIsoUrb(g_device_fd, slot)) {
            FreeIsoUrbSlot(slot);
            return -1;
        }

        g_iso_in_flight_urbs.push_back(slot);

        while ((int)g_iso_in_flight_urbs.size() >= g_active_queue_depth ||
               g_diag_inflight_bytes >= max_inflight_bytes) {
            if (g_teardown_pending.load(std::memory_order_acquire)) {
                return length;
            }
            ReapResult r = ReapOneOutUrbBlockingLocked(g_device_fd, 100);
            if (r == ReapResult::Error) {
                g_last_error = "reap_error_during_backpressure";
                return -1;
            }
        }
    }

    int frames = length / g_bytes_per_frame;
    g_diag_bytes_written += length;
    g_diag_frames_written += frames;
    g_diag_write_count++;

    return length;
}

// =====================================================================
// Diagnostics — structured array replaces string protocol
// Index constants are the single source of truth.
// Mirrored exactly in UsbIsoJniBridge.kt companion object.
// diag.Tr1, diag.Tr2.
// =====================================================================

// Runtime-only diagnostics — static config moved to Kotlin TransportConfig.
// diag.T4: static configuration is not a periodic diagnostic.
static constexpr int kDiagPacketLength       = 0;
static constexpr int kDiagTotalBytesWritten  = 1;
static constexpr int kDiagTotalFramesWritten = 2;
static constexpr int kDiagWriteCount         = 3;
static constexpr int kDiagFeedbackSubmitted  = 4;
static constexpr int kDiagFeedbackReaped     = 5;
static constexpr int kDiagFeedbackAnomalies  = 6;
static constexpr int kDiagFeedbackActive     = 7;
static constexpr int kDiagSetCurOk           = 8;
static constexpr int kDiagFeedbackLastErrno  = 9;
static constexpr int kDiagFeedbackRate       = 10;  // Hz × 65536 fixed-point
static constexpr int kDiagFeedbackEmptyReaps = 11;  // URBs reaped with actual_length < expected
// Reservoir diagnostics (indices 12-21)
static constexpr int kDiagTransportStrategy       = 12;  // 0=INLINE, 1=RESERVOIR
static constexpr int kDiagReservoirFillBytes       = 13;
static constexpr int kDiagReservoirLowWaterEvents  = 14;
static constexpr int kDiagReservoirStarvationCount = 15;
static constexpr int kDiagStarvationSilenceFrames  = 16;
static constexpr int kDiagPauseSilenceFrames       = 17;
static constexpr int kDiagSeekSilenceFrames        = 18;
static constexpr int kDiagMaxAppendStallNs         = 19;
static constexpr int kDiagMaxWorkerReapWaitNs      = 20;
static constexpr int kDiagMaxWorkerSubmitNs        = 21;
static constexpr int kDiagTotalWorkerReapWaitNs    = 22;
static constexpr int kDiagWorkerBackpressureCount  = 23;
static constexpr int kDiagFeedbackTrusted          = 24;  // 1 = trusted, 0 = untrusted
static constexpr int kDiagFeedbackConvergenceCount = 25;
// Per-channel gain diagnostic (a single averaged L/R figure would lose
// asymmetric balance information and could hide balance faults during field
// debugging).
static constexpr int kDiagNativeGainLeft           = 26;  // gain_left × 65536 fixed-point
static constexpr int kDiagNativeGainRight          = 27;  // gain_right × 65536 fixed-point
static constexpr int kDiagGracefulDrainSilenceFrames = 28;
static constexpr int kDiagFeedbackRateDeviationPpm = 29;
static constexpr int kDiagDrainTimeoutCount        = 30;
static constexpr int kDiagIsoFrameErrors           = 31;
static constexpr int kDiagFeedbackWidthArrived     = 32;
static constexpr int kDiagFeedbackShift            = 33;
static constexpr int kDiagFeedbackDiscoveryState   = 34;
// Witness for the packet-size clamp (appended; no renumber).
static constexpr int kDiagPacketClampCount         = 35;
static constexpr int kDiagDvcClampCount            = 36;
// Answering cause code: 0 off or no source, 1 armed (the drain reads the device's capture stream), 2 the capture
// alt select was refused or the geometry incomplete, 3 the capture slots could not be allocated, 4 a capture
// SUBMITURB was refused (disarmed for the rest of the open).
static constexpr int kDiagAnsweringCause           = 37;
static constexpr int kDiagArrayLength              = 38;

static void FillDiagnosticsArrayLocked(jlong* arr, jsize len) {
    if (len < kDiagArrayLength) return;
    arr[kDiagPacketLength]       = g_diag_last_packet_length;
    arr[kDiagTotalBytesWritten]  = g_diag_bytes_written;
    arr[kDiagTotalFramesWritten] = g_diag_frames_written;
    arr[kDiagWriteCount]         = g_diag_write_count;
    arr[kDiagFeedbackSubmitted]  = g_diag_feedback_submitted;
    arr[kDiagFeedbackReaped]     = g_diag_feedback_reaped;
    arr[kDiagFeedbackAnomalies]  = g_diag_feedback_anomalies;
    arr[kDiagFeedbackActive]     = g_feedback_drain_active ? 1 : 0;
    arr[kDiagSetCurOk]           = g_set_cur_succeeded ? 1 : 0;
    arr[kDiagFeedbackLastErrno]  = g_diag_feedback_last_errno;
    arr[kDiagFeedbackRate]       = g_feedback_rate_q16.load();
    arr[kDiagFeedbackEmptyReaps] = g_diag_feedback_empty_reaps;
    arr[kDiagTransportStrategy]       = g_transport_strategy;
    arr[kDiagReservoirFillBytes]       = g_reservoir.fill.load();
    arr[kDiagReservoirLowWaterEvents]  = g_diag_reservoir_low_water_events;
    arr[kDiagReservoirStarvationCount] = g_diag_reservoir_starvation_count;
    arr[kDiagStarvationSilenceFrames]  = g_diag_starvation_silence_frames;
    arr[kDiagPauseSilenceFrames]       = g_diag_pause_silence_frames;
    arr[kDiagSeekSilenceFrames]        = g_diag_seek_silence_frames;
    arr[kDiagMaxAppendStallNs]         = g_diag_max_append_stall_ns;
    arr[kDiagMaxWorkerReapWaitNs]      = g_diag_max_worker_reap_wait_ns;
    arr[kDiagMaxWorkerSubmitNs]        = g_diag_max_worker_submit_ns;
    arr[kDiagTotalWorkerReapWaitNs]    = g_diag_total_worker_reap_wait_ns;
    arr[kDiagWorkerBackpressureCount]  = g_diag_worker_backpressure_count;
    arr[kDiagFeedbackTrusted]          = g_feedback_trusted ? 1 : 0;
    arr[kDiagFeedbackConvergenceCount] = g_convergence_count;
    // Report each per-channel gain independently.
    // A single averaged L/R slot would hide asymmetric balance trims during field debugging.
    // Report the EFFECTIVE product lever × normalization,
    // so the field keeps the meaning it had when normalization rode the lever pair.
    // The product reported is the ASSEMBLY-time factor (g_norm_live is promoted
    // when the worker assembles the boundary byte), which LEADS the audible byte
    // by the in-flight depth (≤ g_max_inflight_ms, at most kMaxInflightMs = 100 ms): for that span after
    // a boundary the readout already shows the incoming track's product while
    // the outgoing track's last bytes are still on the wire. This is a declared residue,
    // not a defect of the readout.
    {
        // Report the EFFECTIVE gains ApplyGain applies (the same FormEffectiveGains), so the
        // field shows the limit when it engages.
        float diag_norm, diag_ceiling, diag_left, diag_right;
        UnpackNorm(g_norm_live.load(std::memory_order_relaxed), &diag_norm, &diag_ceiling);
        FormEffectiveGains(diag_norm, diag_ceiling, g_duck_scale.load(std::memory_order_relaxed),
                           g_gain_left.load(std::memory_order_relaxed), g_gain_right.load(std::memory_order_relaxed),
                           &diag_left, &diag_right);
        arr[kDiagNativeGainLeft]  = static_cast<jlong>(diag_left * 65536.0f);
        arr[kDiagNativeGainRight] = static_cast<jlong>(diag_right * 65536.0f);
    }
    arr[kDiagGracefulDrainSilenceFrames] = g_diag_graceful_drain_silence_frames;
    // Only meaningful when feedback is trusted (convergence achieved).
    if (g_sample_rate_hz > 0 && g_feedback_trusted) {
        arr[kDiagFeedbackRateDeviationPpm] = static_cast<jlong>(
            (g_feedback_smoothed - static_cast<double>(g_sample_rate_hz)) /
            static_cast<double>(g_sample_rate_hz) * 1e6
        );
    } else {
        arr[kDiagFeedbackRateDeviationPpm] = 0;
    }
    arr[kDiagDrainTimeoutCount] = g_diag_drain_timeout_count;
    arr[kDiagIsoFrameErrors]    = g_diag_iso_frame_errors;
    arr[kDiagFeedbackWidthArrived]   = g_diag_feedback_width_arrived;
    arr[kDiagFeedbackShift]          = g_feedback_shift;
    arr[kDiagFeedbackDiscoveryState] = g_feedback_discovery;
    arr[kDiagPacketClampCount]       = g_diag_packet_clamp_count;
    arr[kDiagDvcClampCount]          = g_diag_dvc_clamp_count;
    arr[kDiagAnsweringCause]         = g_answering_cause;
}

// Deprecated — retained temporarily for backward compatibility.
// Removed when the trial report migrates to PlaybackDiagnostics.


// =====================================================================
// Bounded URB drain with DISCARDURB cleanup
// =====================================================================

// Returns true if all in-flight URBs were successfully drained.
// Returns false if host controller is wedged (DISCARDURB + reap failed).
// Caller MUST hold g_transport_mutex.
static bool DrainInFlightUrbsLocked(int fd) {
    // Phase 1: Cooperative reap — URBs may be nearly complete.
    // 100ms timeout per ReapOneOutUrbBlockingLocked. Handles the common
    // case on healthy devices with zero DISCARD overhead.
    while (!g_iso_in_flight_urbs.empty()) {
        ReapResult r = ReapOneOutUrbBlockingLocked(fd, 100);
        if (r != ReapResult::Success) break;
    }

    if (g_iso_in_flight_urbs.empty()) return true;

    // Phase 2: DISCARDURB remaining orphans.
    // USBDEVFS_DISCARDURB calls usb_kill_urb() (synchronous on upstream).
    // Ref: linux/drivers/usb/core/devio.c proc_unlinkurb()
    //
    // Return values:
    //   0       = URB unlinked and completed (reapable)
    //  -EINVAL  = URB already completed (not in pending list). Still reapable.
    //  -ENODEV  = Device disconnected. URB may not be reapable.
    //  -EIO     = Host controller error. URB state unknown.
    //
    // Track non-EINVAL failures for postmortem: "kernel wedged" vs "device gone."
    bool discard_device_lost = false;
    for (auto* slot : g_iso_in_flight_urbs) {
        int ret = ioctl(fd, USBDEVFS_DISCARDURB, slot->urb);
        if (ret < 0 && errno != EINVAL) {
            int err = errno;
            LOGW("DISCARDURB failed: errno=%d (%s)", err, strerror(err));
            if (err == ENODEV || err == ESHUTDOWN) {
                discard_device_lost = true;
            }
        }
    }

    // Phase 3: Bounded post-DISCARD reap.
    //
    // Upstream kernel: usb_kill_urb() is synchronous — completions are
    // already queued when DISCARDURB returns. A single non-blocking sweep
    // would suffice.
    //
    // Android vendor kernels: Qualcomm, MediaTek, Exynos ship custom USB
    // host controller drivers that may diverge from upstream completion
    // timing. 50ms bounded window guards against vendor-specific async
    // behavior without adding significant latency on compliant kernels.
    //
    // Feedback URBs: do NOT resubmit during drain cleanup. Mark as
    // not-submitted only, matching CancelInFlightUrbs teardown path.
    int drain_elapsed_ms = 0;
    while (!g_iso_in_flight_urbs.empty() && drain_elapsed_ms < 50) {
        usbdevfs_urb* reaped = nullptr;
        int ret = ioctl(fd, USBDEVFS_REAPURBNDELAY, &reaped);
        if (ret == 0 && reaped != nullptr) {
            switch (ClassifyReapedUrb(reaped)) {
            case UrbOwner::OUT_AUDIO:
                ProcessReapedOutUrb(reaped);
                break;
            case UrbOwner::FEEDBACK_IN:
                // Drain cleanup: mark not-submitted, do NOT resubmit.
                // Matches CancelInFlightUrbs teardown path.
                for (int i = 0; i < kFeedbackQueueDepth; i++) {
                    if (g_feedback_slots[i].urb == reaped) {
                        g_feedback_slots[i].submitted = false;
                        g_diag_feedback_reaped++;
                        break;
                    }
                }
                break;
            case UrbOwner::UNKNOWN:
                g_diag_feedback_anomalies++;
                break;
            }
        } else {
            usleep(1000);
            drain_elapsed_ms++;
        }
    }

    // Phase 4: Integrity check.
    // If URBs remain after DISCARD + bounded reap, the kernel is wedged.
    // Do NOT force-free slots — stale completions could arrive after unlock
    // and corrupt pointer-identity classification. Session death routes
    // through ResetTransportLocked which owns final slot disposal.
    if (!g_iso_in_flight_urbs.empty()) {
        g_diag_drain_timeout_count++;
        const char* reason = discard_device_lost
            ? "drain_device_lost" : "drain_urb_wedged";
        LOGW("Drain failed: %zu URBs remain after DISCARD + 50ms reap (%s)",
             g_iso_in_flight_urbs.size(), reason);
        g_last_error = reason;
        return false;
    }

    return true;
}

// =====================================================================
// JNI exports
// =====================================================================

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeOpenIsoOutput(
        JNIEnv* /*env*/, jclass /*clazz*/,
        jint device_fd,
        jint interface_number,
        jint alternate_setting,
        jint endpoint_address,
        jint feedback_endpoint_address,
        jint feedback_max_packet_size,
        jint feedback_endpoint_interval,
        jint endpoint_sync_type,
        jint max_packet_size,
        jint sample_rate_hz,
        jint channel_count,
        jint subslot_size,
        jint bytes_per_frame,
        jint endpoint_interval,
        jint packet_rate_hz,
        jint feedback_packet_size,
        jint clock_source_id,
        jint ac_interface_number,
        jint max_inflight_ms,
        jint reservoir_capacity_override_bytes,
        jint pipeline_domain,
        jint gain_shift_bits,
        jint integrity_eligible,
        jint integrity_checkpoint_interval,
        jint post_set_interface_delay_ms,
        jint set_interface_retry_count,
        jboolean force_iface_reset,
        jint feedback_discovery_permitted,
        jint capture_interface_number,
        jint capture_alternate_setting,
        jint capture_endpoint_address,
        jint capture_max_packet_size,
        jint capture_bytes_per_frame,
        jint answering_permitted) {

    std::lock_guard<std::mutex> lock(g_transport_mutex);

    ResetTransportLocked();

    if (device_fd < 0) {
        g_last_error = "invalid_device_fd";
        return JNI_FALSE;
    }
    if (max_packet_size <= 0) {
        g_last_error = "invalid_max_packet_size";
        return JNI_FALSE;
    }
    if (bytes_per_frame <= 0) {
        g_last_error = "invalid_bytes_per_frame";
        return JNI_FALSE;
    }
    // A packet that cannot carry one whole frame cannot be sent: the packet sizer would still emit
    // one frame (max_frames floors at 1) and write past a buffer sized from the smaller packet.
    // Refuse typed, before the fd is duplicated; never allocate or write a zero-frame packet.
    if (max_packet_size < bytes_per_frame) {
        g_last_error = "max_packet_size_below_one_frame";
        return JNI_FALSE;
    }

    g_device_fd = dup(device_fd);
    if (g_device_fd < 0) {
        g_last_error = "dup_failed_errno=" + std::to_string(errno);
        return JNI_FALSE;
    }

    g_interface_number = interface_number;
    g_alternate_setting = alternate_setting;
    g_endpoint_address = endpoint_address;
    g_feedback_endpoint_address = feedback_endpoint_address;
    g_feedback_max_packet_size = feedback_max_packet_size;
    g_feedback_endpoint_interval = std::max(1, (int)feedback_endpoint_interval);
    g_feedback_packet_size_from_kotlin = (feedback_packet_size == 3) ? 3 : 4;
    // Kotlin-decided permission
    // to attempt interpretation discovery. Consumed by InitFeedbackDrainLocked
    // (called further below in this same function) to seed g_feedback_discovery.
    // Fail CLOSED at the ABI — only an exact
    // 1 permits discovery; any other value (including a garbled/misaligned
    // slot, the overwhelmingly likely value of one) reads as NOT permitted,
    // matching the Kotlin default (false) and every other fail-safe default
    // on this path.
    g_feedback_discovery_permitted = (feedback_discovery_permitted == 1);
    g_endpoint_sync_type = endpoint_sync_type & 0x03;
    g_max_packet_size = max_packet_size;  // already decoded once in Kotlin; never decoded again here
    g_sample_rate_hz = sample_rate_hz;
    g_channel_count = channel_count;
    g_subslot_size = subslot_size;
    // Mirror the sibling
    // std::max(1, ...) guards on this same block — closes the latent
    // divide-by-zero at the window cap (ComputeNextIsoPacketLengthLocked's
    // g_max_packet_size / g_bytes_per_frame). The bytes_per_frame <= 0 check
    // above already refuses to open with a non-positive value; this clamp is
    // the same defense-in-depth the sibling fields already carry.
    g_bytes_per_frame = std::max(1, (int)bytes_per_frame);
    g_endpoint_interval = std::max(1, (int)endpoint_interval);
    g_clock_source_id = clock_source_id;
    g_ac_interface_number = ac_interface_number;
    g_set_cur_succeeded = false;

    // Packet rate received from Kotlin — single source of truth (UsbIsoMath).
    // Native does not compute this locally.
    g_packet_period_hz = std::max(1, (int)packet_rate_hz);
    g_stream_frame_remainder = 0;

    // Budget-derived in-flight cap from Kotlin, clamped here once to [1, kMaxInflightMs] so every
    // reader below sees the clamped value (every sync type carries the one cap).
    g_max_inflight_ms = std::clamp((int)max_inflight_ms, 1, kMaxInflightMs);
    LOGI("Budget inflight cap: %dms", g_max_inflight_ms);

    // Reset gain and set applicability from pipeline domain.
    // 0 = PCM (FLOAT32/INTEGER_PASSTHROUGH), 1 = DoP, 2 = DSD_NATIVE.
    // Both per-channel atomics reset to unity. Pre-open
    // pendingGain writes from the Kotlin side will overwrite these
    // immediately after the open returns (PacedStreamingSession.start).
    g_gain_left.store(1.0f, std::memory_order_relaxed);
    g_gain_right.store(1.0f, std::memory_order_relaxed);
    g_duck_scale.store(1.0f, std::memory_order_relaxed);   // no duck until the session re-pushes it
    // The (factor, ceiling) pair opens at unity / no ceiling with nothing pending;
    // PacedStreamingSession.start pushes pendingNormalization and the duck scale right after open,
    // beside pendingGain* (g_transport_mutex is held — see the lock above).
    g_norm_live.store(PackNorm(1.0f, kNormCeilingNone), std::memory_order_relaxed);   // factor 1.0 AND the no-ceiling sentinel
    g_pending_norm.clear();
    g_gain_applicable = (pipeline_domain == 0);
    SetGainShiftEncoded((int)gain_shift_bits);  // >= 0: the MSB-justified shift (S24_IN_32→8, S16_IN_S24_3LE→8, S16_IN_4BYTE_SUBSLOT→16, all others 0); < 0: -N = LSB-justified, N effective bits (S24_IN_32_LSB: -24). See NativeUsbByteSink.gainShiftBits().

    // Reset CRC state for new session.
    // Safe without atomics here — ResetTransportLocked() joined the old worker thread,
    // so no concurrent writer exists at this point.
    // ResetIntegrityWorkerSide is one of the TWO worker-context
    // reset sites (this call happens after the old worker thread has been
    // joined — no concurrent reader/writer race, same single-writer regime as
    // the gen_changed re-reset). Zeroes source/transport CRC, bytes/chunks
    // hashed, AND the checkpoint snapshot (crc/bytes/l/r/generation) via the
    // ONE seqlocked helper. This site-specific extras (below) are NOT part of
    // that helper: eligibility, watermark re-arms to
    // session-open values (-1 / 0, not the seek-rebase values FlushReservoir
    // uses), checkpoint interval, the LIVE generation ZEROED (the only reset
    // site that zeroes the live generation — the other two sites increment
    // it), g_worker_last_gen, and the mono-dupe session flag.
    ResetIntegrityWorkerSide(0);
    g_integrity_eligible = (integrity_eligible != 0);
    g_integrity_arm_watermark.store(-1, std::memory_order_relaxed);
    // Ledger: checkpoint state for source-to-transport correlation.
    g_integrity_checkpoint_interval = (int)integrity_checkpoint_interval;
    g_integrity_live_generation.store(0, std::memory_order_relaxed);
    g_worker_last_gen = 0;
    // Session flag reset (false) is load-bearing — prevents prior
    // mono-dupe session from bleeding into a subsequent non-mono-dupe session.
    // nativeSetIntegrityMonoDupeSession(true) is the ONLY
    // path that sets this true; it is called at session arm for mono-dupe
    // sessions only.
    g_integrity_mono_dupe_session = false;

    // Re-seed TPDF LCG per session from monotonic clock.
    // Doctrine anchor: arch.DSP.5
    // Matches the Kotlin RandomDitherSource "System.nanoTime() xor 0x5DEECE66DL"
    // pattern using the native equivalent (CLOCK_MONOTONIC, read by MonotonicNanos
    // at line 2264 to time URB reap, URB submit, and reservoir append). Non-repeating dither across
    // reconnects, zero correlation with session start time.
    {
        struct timespec dither_ts;
        clock_gettime(CLOCK_MONOTONIC, &dither_ts);
        g_dither_lcg_seed =
            ((static_cast<uint64_t>(dither_ts.tv_sec) << 32) |
             static_cast<uint64_t>(dither_ts.tv_nsec)) ^ 0x5DEECE66DULL;
    }

    // Validate the default URB queue depth against the in-flight cap. The worker's own queue
    // depth (smaller URBs, derived from the same cap) is computed in the strategy selection below.
    {
        // Ceiling division — fractional rates (44.1kHz) produce occasional larger packets.
        int frames_per_packet = (sample_rate_hz + g_packet_period_hz - 1) / g_packet_period_hz;
        int bytes_per_urb = kMaxIsoPacketsPerUrb * frames_per_packet * bytes_per_frame;
        // Long long cast prevents overflow at high sample rates (384kHz+).
        int max_inflight_bytes = (int)((long long)sample_rate_hz * bytes_per_frame
                                       * g_max_inflight_ms / 1000);
        int required_urbs = (max_inflight_bytes + bytes_per_urb - 1) / bytes_per_urb;
        if (required_urbs > g_active_queue_depth) {
            LOGW("URB queue depth %d may be insufficient for %dHz/%dbpf "
                 "(requires %d URBs for %dms inflight)",
                 g_active_queue_depth, sample_rate_hz, bytes_per_frame,
                 required_urbs, g_max_inflight_ms);
        }
    }

    // UAC2 SET_CUR is handled from Kotlin via UsbDeviceConnection.controlTransfer()
    // BEFORE this native open is called. The Kotlin path uses the original fd with
    // proper USB permissions. Issuing a second SET_CUR here on the dup'd fd is
    // inappropriate for UAC2 devices. Legacy (usbiso_transport_jni.cpp) warned only that a
    // UAC1-style endpoint SET_CUR sent to a UAC2 device can corrupt firmware state and cause
    // static output; the rule here stands: native issues no SET_CUR.
    // The clock_source_id and ac_interface_number are stored for diagnostics only.
    LOGI("SET_CUR handled by Kotlin layer; native skipping. clockSourceId=%d acInterface=%d",
         clock_source_id, ac_interface_number);

    // Pre-open alt-0 bounce.
    // Mirrors Linux usb_reset_interface() semantics (a re-ack of the alt,
    // not a hardware reset). The kernel's proc_setinterface does NOT
    // short-circuit on same-altsetting; this always issues a real wire
    // SET_INTERFACE(alt=0) transfer. Diagnostic capture: log alt=0 failure
    // distinctly before proceeding so root-cause attribution at the next
    // failure is unambiguous.
    bool bounce_timed_out = false;
    if (force_iface_reset) {
        usbdevfs_setinterface zero_si = {};
        reinterpret_cast<unsigned int*>(&zero_si)[0] = interface_number;
        zero_si.altsetting = 0;
        int reset_ret = ioctl(g_device_fd, USBDEVFS_SETINTERFACE, &zero_si);
        if (reset_ret < 0) {
            const int bounce_errno = errno;  // read before the logger can disturb it
            LOGW("forceIfaceReset: alt=0 bounce ioctl failed errno=%d (%s); proceeding to alt=N",
                 bounce_errno, strerror(bounce_errno));
            if (bounce_errno == ETIMEDOUT) bounce_timed_out = true;
        }
        usleep(kAltIdleSettleMs * 1000);
    }

    // SET_INTERFACE alt=N with a bounded,
    // failure-gated retry (set_interface_retry.h). The retried set is ClassifySetInterfaceErrno's
    // (a bandwidth refusal is raised by the host, and no SET_INTERFACE reaches the DAC until the
    // reservation succeeds; on a SuperSpeed device with link power management the kernel may toggle the link
    // power features first, and ENOMEM can come from that step; a Tier B re-walk repeats the UAC2 SET_CUR).
    // ETIMEDOUT is retried once per walk; the alt-0 bounce above spends that allowance only when it timed
    // out (each attempt costs the kernel's whole control timeout), so a walk spends at most two kernel
    // control timeouts; every other errno fails at once. Backoff before each retry is 5, 10, 20,
    // 40 ms, EINTR 0 ms (Linux sound/usb/endpoint.c retries EPROTO at 5/10/20/40/80 ms since v6.15,
    // and in some stable backports (v6.6.115, v6.12.60), absent in v6.14 and the v6.6 base; ours is its first four steps). A first-try success issues one ioctl
    // and no wait. set_interface_retry_count is the attempt cap.
    usbdevfs_setinterface si = {};
    reinterpret_cast<unsigned int*>(&si)[0] = interface_number;
    si.altsetting = alternate_setting;

    // Defensive clamp: a misbehaving caller passing 0 or
    // negative would skip the ioctl entirely and emit an errno=0 string that
    // reads as success. Slider min is 1; clamp here makes the floor local.
    int effective_retry_count = (set_interface_retry_count > 0) ? set_interface_retry_count : 1;

    const vox::usb::SetInterfaceRetryResult si_result = vox::usb::RunSetInterfaceWithRetry(
        effective_retry_count,
        [&]() -> int {
            if (ioctl(g_device_fd, USBDEVFS_SETINTERFACE, &si) == 0) return 0;
            // A failed ioctl must never read as success: errno 0 maps to a fail-fast value.
            return (errno != 0) ? errno : EINVAL;
        },
        [](int us) { usleep(us); },
        bounce_timed_out);
    if (!si_result.ok) {
        // Attribution enrichment — name the attempt
        // count so a reader can distinguish "single fail-fast on EINVAL"
        // from "exhausted N transient retries."
        g_last_error = "setinterface_failed_errno=" + std::to_string(si_result.last_errno) +
                       "_attempts=" + std::to_string(si_result.attempts);
        // A walk that timed out (select or alt-0 bounce) must not be re-walked: append the marker.
        if (si_result.timeout_seen) g_last_error += "_timeout=1";
        close(g_device_fd);
        g_device_fd = -1;
        return JNI_FALSE;
    }

    // Answering mode: allocate the capture slots, then select the capture alt BEFORE the dwell below, so the dwell
    // covers it; the mode is armed exactly when the alt is selected. ONE attempt: no retry, no timeout or
    // bandwidth retry, and no write to g_last_error (a refusal, the host's bandwidth refusal included, only leaves
    // the mode off for this open; today's sizing carries on, and the cause is reported at diagnostics index 37).
    // Every condition is checked here, so the mode is unreachable for a session that was not armed with a complete
    // capture description: Kotlin's arming bit, a descriptor-witnessed capture interface other than the playback
    // one, an IN endpoint, a frame size, and a packet that holds at least one frame and is within the high-speed
    // ceiling; and the playback alt has no feedback endpoint of its own and is asynchronous (sync type 1).
    if (answering_permitted == 1) {
        const bool geometry_complete =
            feedback_endpoint_address <= 0 && g_endpoint_sync_type == 1 &&
            capture_interface_number >= 0 && capture_interface_number != interface_number &&
            capture_alternate_setting > 0 && (capture_endpoint_address & 0x80) != 0 &&
            capture_bytes_per_frame > 0 && capture_max_packet_size >= capture_bytes_per_frame &&
            capture_max_packet_size <= kCaptureMaxPacketLimit;
        if (!geometry_complete) {
            g_answering_cause = kAnsweringAltRefused;
            LOGW("Answering: capture geometry incomplete or out of range; mode off for this open");
        } else if (!StageAnsweringSlotsLocked(capture_endpoint_address, capture_max_packet_size)) {
            g_answering_cause = kAnsweringAllocFailed;
        } else {
            usbdevfs_setinterface capture_si = {};
            reinterpret_cast<unsigned int*>(&capture_si)[0] = capture_interface_number;
            capture_si.altsetting = capture_alternate_setting;
            if (ioctl(g_device_fd, USBDEVFS_SETINTERFACE, &capture_si) == 0) {
                g_capture_interface = capture_interface_number;
                g_capture_endpoint_address = capture_endpoint_address;
                g_capture_max_packet_size = capture_max_packet_size;
                g_capture_bytes_per_frame = capture_bytes_per_frame;
                g_answering_mode = true;
                g_answering_cause = kAnsweringArmed;
                LOGI("Answering: capture interface %d alt %d selected (ep=0x%02x maxPacket=%d bytesPerFrame=%d)",
                     capture_interface_number, capture_alternate_setting, capture_endpoint_address,
                     capture_max_packet_size, capture_bytes_per_frame);
            } else {
                const int capture_errno = errno;  // read before the logger can disturb it
                FreeAnsweringStageLocked();
                g_answering_cause = kAnsweringAltRefused;
                LOGW("Answering: capture alt select refused errno=%d (%s); mode off for this open",
                     capture_errno, strerror(capture_errno));
                if (capture_errno != EINVAL) {
                    // The device may have half-applied the select (a timeout): one best-effort alt 0, result ignored.
                    usbdevfs_setinterface capture_zero = {};
                    reinterpret_cast<unsigned int*>(&capture_zero)[0] = capture_interface_number;
                    capture_zero.altsetting = 0;
                    ioctl(g_device_fd, USBDEVFS_SETINTERFACE, &capture_zero);
                }
            }
        }
    }

    // Post-SET_INTERFACE dwell before
    // worker spawn / first URB. Default 150ms (Kotlin
    // PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS is the source
    // of truth).
    if (post_set_interface_delay_ms > 0) {
        usleep(post_set_interface_delay_ms * 1000);
    }

    g_transport_open = true;
    g_last_error.clear();

    InitFeedbackDrainLocked();

    SubmitPendingFeedbackUrbs(g_device_fd);

    // ---- Strategy selection ----
    // All sync types use RESERVOIR: worker thread owns URB submission/reap,
    // reservoir absorbs scheduling jitter from the Kotlin pacing loop.
    // ASYNC additionally benefits from feedback-driven adaptive pacing
    // — the worker tracks DAC clock drift.
    // SYNC devices run the worker at nominal rate (Bresenham integer path).
    //
    // STRATEGY_INLINE is retained as dormant infrastructure — the JNI write
    // path and session sleep branching still function if activated. To revert
    // a specific sync type to INLINE, restore the conditional here. An INLINE revival must
    // re-derive its in-flight cap from its own URB geometry: kMaxInflightMs (100 ms) was
    // chosen for the worker-over-reservoir path, not for a Kotlin thread that submits URBs.
    g_transport_strategy = STRATEGY_RESERVOIR;

    int bytes_per_ms = ReservoirBytesPerMs(sample_rate_hz, bytes_per_frame);
    // The ring is sized once, here, by ReservoirCapacityFor.
    int reservoir_capacity = ReservoirCapacityFor(bytes_per_ms, bytes_per_frame,
                                                  (int)reservoir_capacity_override_bytes);
    int effective_capacity_ms = bytes_per_ms > 0 ? reservoir_capacity / bytes_per_ms : 60000;
    int target_fill = std::min(30000, effective_capacity_ms / 2);
    // Wrap reservoir init and worker thread
    // creation in try/catch. OOM or thread failure must not leave transport
    // marked open but non-functional (charter.§I.1: fail at the seam).
    bool reservoir_ready = false;
    try {
        InitReservoir(reservoir_capacity, target_fill, /*low_water_ms=*/50, bytes_per_ms);
        reservoir_ready = true;
    } catch (const std::bad_alloc&) {
        LOGE("InitReservoir OOM (capacity=%d bytes). Charter: fail at the seam.", reservoir_capacity);
    }
    if (!reservoir_ready) {
        g_last_error = "reservoir_oom_capacity=" + std::to_string(reservoir_capacity);
        g_transport_open = false;
        CleanupPartialOpenLocked(g_device_fd, interface_number);
        g_device_fd = -1;
        return JNI_FALSE;
    }

    // Dynamic queue depth: 8 packets/URB = ~1ms/URB at HS bInterval=1.
    // Need enough URB slots for budget-derived inflight cap.
    // Silence cover: during pause/seek silence each URB carries ONE packet (silence path in the
    // worker), so the worker-stall cover in silence = queue depth x one packet period: at the 100 ms
    // cap, 104 URBs x 125 us = ~13 ms at high speed (bInterval=1); at full speed, 40 URBs x 1 ms =
    // 40 ms. A change to the cap or the URB geometry moves this cover.
    int adaptive_frames_per_urb = g_adaptive_packets_per_urb *
        ((sample_rate_hz + g_packet_period_hz - 1) / g_packet_period_hz);
    int adaptive_ms_per_urb = std::max(1, adaptive_frames_per_urb * 1000 / sample_rate_hz);
    g_active_queue_depth = std::max(kIsoQueueDepthDefault,
        (g_max_inflight_ms + adaptive_ms_per_urb - 1) / adaptive_ms_per_urb + 4); // +4 headroom
    LOGI("Sovereign Cadence: RESERVOIR strategy active (sync_type=%d, capacity=%dms, target=%dms, "
         "queueDepth=%d, packetsPerUrb=%d, msPerUrb=%d)",
         g_endpoint_sync_type, effective_capacity_ms, target_fill, g_active_queue_depth,
         g_adaptive_packets_per_urb, adaptive_ms_per_urb);

    // Start worker thread — owns URB submission/reap for all sync types
    g_worker_stop_requested.store(false);
    g_pause_active.store(false);
    g_seek_active.store(false);

    // Pre-spawn reset: clear handshake state under the mutex to prevent stale
    // state from a prior abnormal teardown satisfying the CV wait predicate.
    {
        std::lock_guard<std::mutex> lk(g_worker_ready_mutex);
        g_worker_ready.store(false, std::memory_order_release);
        g_worker_tid.store(-1, std::memory_order_release);
    }

    // Take the ring for this session BEFORE the worker exists (Open is not thread-safe against Tap;
    // thread creation orders it). Released by ResetTransportLocked after the worker is joined.
    LumUsbOpen((int)pipeline_domain, (int)sample_rate_hz, (int)channel_count, (int)subslot_size,
               (int)gain_shift_bits);

    try {
        g_worker_thread = std::thread(TransportWorkerThread);
    } catch (const std::system_error& e) {
        LOGE("Worker thread creation failed: %s. Charter: fail at the seam.", e.what());
        g_last_error = "worker_thread_failed";
        g_transport_open = false;
        LumUsbClose();   // Release the token taken above
        DestroyReservoir();
        CleanupPartialOpenLocked(g_device_fd, interface_number);
        g_device_fd = -1;
        return JNI_FALSE;
    }

    // Readiness handshake wait: block until the worker has stored its TID
    // and signalled ready, so the Kotlin pacing thread can call
    // Process.setThreadPriority(workerTid, ...) immediately after nativeOpenIsoOutput returns.
    // waitStart is captured AFTER unique_lock acquisition — measurement excludes mutex-acquisition
    // time; the field semantic is "CV wait duration," not "lock + wait".
    {
        std::unique_lock<std::mutex> lk(g_worker_ready_mutex);
        auto waitStart = std::chrono::steady_clock::now();
        bool ready = g_worker_ready_cv.wait_for(
            lk, std::chrono::milliseconds(500),
            []{ return g_worker_ready.load(std::memory_order_acquire); });
        auto waitEnd = std::chrono::steady_clock::now();
        g_last_handshake_wait_ms.store(
            std::chrono::duration_cast<std::chrono::milliseconds>(waitEnd - waitStart).count(),
            std::memory_order_release);
        if (!ready) {
            LOGW("Worker TID handshake timed out after 500ms; proceeding without TID");
        }
    }

    // ---- Open-time truth instrumentation ----
    // Compute representative packet metrics using ACTIVE strategy parameters.
    int active_packets_per_urb = (g_transport_strategy == STRATEGY_RESERVOIR)
        ? g_adaptive_packets_per_urb : kMaxIsoPacketsPerUrb;
    int active_inflight_ms = g_max_inflight_ms;

    int diag_frames_per_packet = (g_sample_rate_hz + g_packet_period_hz - 1) / g_packet_period_hz;
    int diag_bytes_per_packet = diag_frames_per_packet * g_bytes_per_frame;
    int diag_bytes_per_urb = diag_bytes_per_packet * active_packets_per_urb;
    int diag_ms_per_urb = (diag_frames_per_packet * active_packets_per_urb * 1000) / g_sample_rate_hz;
    int max_inflight_bytes = (int)((long long)g_sample_rate_hz * g_bytes_per_frame
                                   * active_inflight_ms / 1000);

    LOGI("Transport opened: alt=%d ep=0x%02x rate=%d ch=%d subslot=%d bpf=%d maxpkt=%d "
         "clockSource=%d acIface=%d setCurOk=%d strategy=%s gainApplicable=%d domain=%d",
         alternate_setting, endpoint_address, sample_rate_hz,
         channel_count, subslot_size, bytes_per_frame, g_max_packet_size,
         clock_source_id, ac_interface_number, g_set_cur_succeeded ? 1 : 0,
         (g_transport_strategy == STRATEGY_RESERVOIR) ? "RESERVOIR" : "INLINE",
         g_gain_applicable ? 1 : 0, (int)pipeline_domain);

    LOGI("Packet-rate truth: endpointInterval=%d → packetPeriodHz=%d | "
         "framesPerPacket=%d bytesPerPacket=%d | "
         "packetsPerUrb=%d bytesPerUrb=%d msPerUrb=%d | "
         "queueDepth=%d maxInflightBytes=%d maxInflightMs=%d",
         g_endpoint_interval, g_packet_period_hz,
         diag_frames_per_packet, diag_bytes_per_packet,
         active_packets_per_urb, diag_bytes_per_urb, diag_ms_per_urb,
         g_active_queue_depth, max_inflight_bytes, active_inflight_ms);

    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeWriteIsoOutput(
        JNIEnv* env, jclass /*clazz*/,
        jbyteArray pcm_bytes, jint offset, jint length, jint /*timeout_ms*/) {

    // ---- SAFETY CONTRACT: Pre-lock validation ----
    //
    // These reads of g_transport_open and g_device_fd are intentionally
    // outside g_transport_mutex. This is safe because:
    //
    // 1. RESERVOIR path (all current sync types): this function only calls
    //    AppendToReservoir(), guarded by g_reservoir.mutex. The worker thread
    //    holds g_transport_mutex for URB submission. Taking it here while
    //    blocking on a full reservoir would deadlock (see line ~4129 comment).
    //
    // 2. g_transport_open transitions false→true in nativeOpenIsoOutput
    //    (under g_transport_mutex, before any write can occur) and true→false
    //    in ResetTransportLocked (under g_transport_mutex, after
    //    g_teardown_pending is set). The g_teardown_pending atomic (checked
    //    in the append loop) is the real safety gate for in-progress writes.
    //
    // 3. INLINE path (dormant): holds g_transport_mutex at line ~4147.
    //
    // Not guesswork — safety derives from reservoir
    // mutex isolation + g_teardown_pending atomic, not timing assumptions.
    if (!g_transport_open || g_device_fd < 0) {
        g_last_error = "transport_not_open";
        return -1;
    }
    if (g_bytes_per_frame == 0) {
        g_last_error = "stream_not_configured";
        LOGE("Write before configure: g_bytes_per_frame is 0 (Law E1)");
        return -1;
    }
    if (!pcm_bytes || offset < 0 || length <= 0) {
        g_last_error = "invalid_write_params";
        return -1;
    }
    jsize array_len = env->GetArrayLength(pcm_bytes);
    if (offset + length > array_len) {
        g_last_error = "write_bounds_exceeded";
        return -1;
    }
    if (length % g_bytes_per_frame != 0) {
        g_last_error = "write_frame_misaligned";
        LOGE("Frame law violation: length=%d bytesPerFrame=%d", length, g_bytes_per_frame);
        return -1;
    }

    std::vector<unsigned char> buf(length);
    env->GetByteArrayRegion(pcm_bytes, offset, length, (jbyte*)buf.data());

    if (g_transport_strategy == STRATEGY_RESERVOIR) {
        // Reservoir path: NO transport mutex. The reservoir has its own lock.
        // The worker thread holds g_transport_mutex for URB submission.
        // Taking it here while blocking on a full reservoir = deadlock.
        long long append_start = MonotonicNanos();
        int written = 0;
        while (written < length && !g_teardown_pending.load(std::memory_order_acquire)) {
            int result = AppendToReservoir(buf.data() + written, length - written);
            written += result;
            if (written < length) {
                usleep(500);  // reservoir full, wait briefly for worker to drain
            }
        }
        long long append_ns = MonotonicNanos() - append_start;
        if (append_ns > g_diag_max_append_stall_ns)
            g_diag_max_append_stall_ns = append_ns;
        return length;
    } else {
        // Inline path: transport mutex required for URB submission.
        std::lock_guard<std::mutex> lock(g_transport_mutex);
        return WriteIsoQueuedLocked(buf.data(), length);
    }
}

// ---- DoP Native Packing ----
// Bit reversal LUT — same as DsdBitUtils.BIT_REVERSE (Kotlin).
// Generated at compile time: BIT_REVERSE[lsb_byte] = msb_byte.
static uint8_t g_dop_bit_reverse_lut[256];
static bool g_dop_lut_initialized = false;
// g_dop_marker_even declared with other globals (line ~1057)
// 64KB covers rates through DSD256 DoP (~42KB). DSD512+ overflows safely (returns -1).
static thread_local uint8_t g_dop_pack_buf[65536];

static void EnsureDopLutInitialized() {
    if (g_dop_lut_initialized) return;
    for (int i = 0; i < 256; i++) {
        int v = i, r = 0;
        for (int b = 0; b < 8; b++) {
            r = (r << 1) | (v & 1);
            v >>= 1;
        }
        g_dop_bit_reverse_lut[i] = (uint8_t)r;
    }
    g_dop_lut_initialized = true;
}

// Packs raw interleaved DSD bytes into S24_3LE DoP frames.
// Input:  [ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...] (2 DSD bytes per DoP frame per ch)
// Output: [dsd_low, dsd_high, marker, ...] per channel per frame (S24_3LE little-endian)
// DoP S24_3LE wire order: byte 0 = DSD_Low (second chronological), byte 1 = DSD_High (first chronological), byte 2 = marker.
static int PackDsdToDop(const uint8_t* raw_dsd, int frame_count, int channels,
                        bool reverse, uint8_t* packed_out) {
    if (reverse) EnsureDopLutInitialized();
    const int in_stride = 2 * channels;
    const int out_stride = 3 * channels;
    for (int f = 0; f < frame_count; f++) {
        uint8_t marker = g_dop_marker_even ? 0x05 : 0xFA;
        for (int c = 0; c < channels; c++) {
            // Input: b0 = first chronological (DSD_High), b1 = second chronological (DSD_Low)
            uint8_t dsd_high = raw_dsd[f * in_stride + c];
            uint8_t dsd_low  = raw_dsd[f * in_stride + channels + c];
            if (reverse) {
                dsd_high = g_dop_bit_reverse_lut[dsd_high];
                dsd_low  = g_dop_bit_reverse_lut[dsd_low];
            }
            // S24_3LE: [DSD_Low, DSD_High, Marker] — matches DopPacker.packInterleaved()
            packed_out[f * out_stride + c * 3 + 0] = dsd_low;
            packed_out[f * out_stride + c * 3 + 1] = dsd_high;
            packed_out[f * out_stride + c * 3 + 2] = marker;
        }
        g_dop_marker_even = !g_dop_marker_even;
    }
    return frame_count * out_stride;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeWriteDsdDopOutput(
        JNIEnv* env, jclass /*clazz*/,
        jbyteArray raw_dsd, jint dsd_byte_count, jint channel_count, jboolean reverse_bits) {

    if (!g_transport_open || g_device_fd < 0) {
        g_last_error = "transport_not_open";
        return -1;
    }
    if (!raw_dsd || dsd_byte_count <= 0 || channel_count <= 0) {
        g_last_error = "invalid_dop_write_params";
        return -1;
    }

    int frame_count = dsd_byte_count / (2 * channel_count);
    int packed_size = frame_count * 3 * channel_count;
    if (packed_size > (int)sizeof(g_dop_pack_buf)) {
        g_last_error = "dop_pack_buf_overflow";
        LOGE("DoP pack buffer overflow: need %d, have %d", packed_size, (int)sizeof(g_dop_pack_buf));
        return -1;
    }

    jbyte* raw = env->GetByteArrayElements(raw_dsd, nullptr);
    if (!raw) {
        g_last_error = "jni_array_pin_failed";
        LOGE("GetByteArrayElements returned null (OOM or invalid array)");
        return -1;
    }
    PackDsdToDop((const uint8_t*)raw, frame_count, channel_count, reverse_bits, g_dop_pack_buf);
    env->ReleaseByteArrayElements(raw_dsd, raw, JNI_ABORT);

    // Reservoir append with backpressure + teardown escape.
    // NO transport mutex — reservoir has its own lock.
    // Mirrors nativeWriteIsoOutput reservoir path (line 4128).
    long long append_start = MonotonicNanos();
    int offset = 0;
    while (offset < packed_size && !g_teardown_pending.load(std::memory_order_acquire)) {
        int written = AppendToReservoir(g_dop_pack_buf + offset, packed_size - offset);
        offset += written;
        if (offset < packed_size && !g_teardown_pending.load(std::memory_order_acquire)) {
            usleep(500);
        }
    }
    long long append_ns = MonotonicNanos() - append_start;
    if (append_ns > g_diag_max_append_stall_ns)
        g_diag_max_append_stall_ns = append_ns;

    // Return actual frames appended — honest accounting on teardown.
    int frames_appended = offset / (3 * channel_count);
    return frames_appended;
}

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeResetDopMarker(
        JNIEnv* /*env*/, jclass /*clazz*/, jboolean even) {
    g_dop_marker_even = even;
}

// =====================================================================
// DoP Packing Test Harness — debug-only JNI entry point.
//
// Compiled into the dop_spike test library only (CMakeLists.txt gates this
// block on DOP_TEST_HARNESS_ENABLED, which is defined exclusively for the
// dop_spike SHARED target). Never compiled into the production
// voxmachina_secundus_transport library.
//
// Purpose: exposes the production, otherwise-`static` PackDsdToDop() to JVM
// instrumented tests by accepting explicit raw-DSD input and a marker-parity
// seed, seeding the one global PackDsdToDop() reads/mutates (g_dop_marker_even),
// calling the real PackDsdToDop(), then restoring that global. This is the
// only approach that exercises the ACTUAL production DoP packer — no
// reimplementation, no test double. Mirrors the WL-FC2 gain_spike harness
// precedent (nativeApplyGainForTest) exactly.
//
// Prior gap this closes: the existing NativeDopPackingTest.kt (test/) only
// exercises the Kotlin DopPacker mirror; it cannot detect divergence between
// DopPacker.kt and the real C++ PackDsdToDop(). This harness closes that gap
// the same way GainTestHarnessBridge closed the ApplyGain() gap.
//
// Thread safety: single JVM test thread, no concurrent transport activity.
// g_transport_mutex is NOT taken here — callers must never invoke this
// alongside a live session.
//
// g_dop_lut_initialized / g_dop_bit_reverse_lut: this is a pure memoization
// cache computed once from a fixed algorithm (bit-reversal of 0..255). It has
// no test-configurable inputs and no risk of leaking test state into other
// tests, so the harness does not reset it — EnsureDopLutInitialized() is
// idempotent and will build it on first use exactly as production does.
//
// Parameter contract (mirrors nativeWriteDsdDopOutput's production inputs):
//   rawDsd        : interleaved raw DSD bytes, [ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...]
//   dsdByteCount  : total byte length of rawDsd to consume (frame_count derives from this)
//   channelCount  : channel count (1 = mono, 2 = stereo, etc.)
//   reverseBits   : whether PackDsdToDop should bit-reverse each DSD byte via the LUT
//   markerEvenSeed: seeds g_dop_marker_even before the call, restored after
//
// Returns the packed DoP S24_3LE bytes (frame_count * 3 * channelCount long),
// or a zero-length array on invalid/oversized input — same overflow guard
// as the production nativeWriteDsdDopOutput bridge.
// =====================================================================

#ifdef DOP_TEST_HARNESS_ENABLED

JNIEXPORT jbyteArray JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DopTestHarnessBridge_nativePackDsdToDopForTest(
        JNIEnv* env, jclass /*clazz*/,
        jbyteArray rawDsd, jint dsdByteCount, jint channelCount,
        jboolean reverseBits, jboolean markerEvenSeed) {

    if (!rawDsd || dsdByteCount <= 0 || channelCount <= 0) {
        return env->NewByteArray(0);
    }

    jsize array_len = env->GetArrayLength(rawDsd);
    if (dsdByteCount > array_len) {
        return env->NewByteArray(0);
    }

    int frame_count = dsdByteCount / (2 * channelCount);
    int packed_size = frame_count * 3 * channelCount;
    if (frame_count <= 0 || packed_size > (int)sizeof(g_dop_pack_buf)) {
        return env->NewByteArray(0);
    }

    jbyte* raw = env->GetByteArrayElements(rawDsd, nullptr);
    if (!raw) {
        return env->NewByteArray(0);
    }

    // Capture existing marker-parity state so a test cannot leak into a
    // subsequent test (mirrors the save/restore discipline in
    // nativeApplyGainForTest for the gain-path globals).
    bool saved_marker_even = g_dop_marker_even;
    g_dop_marker_even = static_cast<bool>(markerEvenSeed);

    // Invoke the production DoP packer — the exact same code path that runs
    // on every DSD chunk written via nativeWriteDsdDopOutput. No reimplementation.
    int bytes_written = PackDsdToDop(
        reinterpret_cast<const uint8_t*>(raw), frame_count, channelCount,
        static_cast<bool>(reverseBits), g_dop_pack_buf);

    g_dop_marker_even = saved_marker_even;

    env->ReleaseByteArrayElements(rawDsd, raw, JNI_ABORT);

    if (bytes_written <= 0) {
        return env->NewByteArray(0);
    }
    jbyteArray result = env->NewByteArray(bytes_written);
    env->SetByteArrayRegion(result, 0, bytes_written,
        reinterpret_cast<const jbyte*>(g_dop_pack_buf));
    return result;
}

#endif  // DOP_TEST_HARNESS_ENABLED

// Set post-reservoir gain factors per channel.
// Thread-safe — atomic stores. Scalar DVC (no balance) calls this with both
// halves equal. The native side does not know whether the values came from
// pure DVC, pure balance, or both — that composition lives in PlaybackEngine
// alongside the existing duck × DVC composition. The duck's own scale also travels
// (nativeSetDuckScale) so the normalization ceiling can be formed without it.
extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetGain(
        JNIEnv* /*env*/, jclass /*clazz*/,
        jfloat linear_gain_left, jfloat linear_gain_right) {
    g_gain_left.store(linear_gain_left, std::memory_order_relaxed);
    g_gain_right.store(linear_gain_right, std::memory_order_relaxed);
}

// The audio-focus duck's linear scale, live, lock-free. Sanitized at the seam:
// non-finite, <= 0 or > 1 → 1.0 (no duck; a corrupt scale must not exceed the ceiling bound). The lever pair
// set by nativeSetGain still INCLUDES the duck; this scale only keeps the ceiling from refunding it.
extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetDuckScale(
        JNIEnv* /*env*/, jclass /*clazz*/, jfloat scale) {
    const float safe = (std::isfinite(scale) && scale > 0.0f && scale <= 1.0f) ? scale : 1.0f;
    g_duck_scale.store(safe, std::memory_order_relaxed);
}

// ---- Normalization factor JNI ----
// The factor and its ceiling are one unit (identical across channels), split from the lever
// pair above. The three entries are the three values of the Kotlin enum
// `engine.gain.NormalizationWrite` (GainController.kt), dispatched by
// PacedStreamingSession.setNativeNormalization → NativeUsbByteSink:
//   LIVE              → nativeSetNormalization        (at once; non-boundary
//                       writers and the T14 path, which flushed first)
//   STAGE_AT_BOUNDARY → nativeStageNormalizationAtBoundary (on the reservoir's
//                       current write cursor — the marker's own instant; take
//                       g_transport_mutex exactly as nativeSetBoundaryMarker
//                       does, the written cursor under g_reservoir.mutex inside)
//   UPDATE_PENDING    → nativeUpdatePendingNormalization (the newest staged
//                       entry; a live write when nothing is staged)
// Pacing-thread contract on the stage: it runs on the pacing thread inside the
// §TR6(a) commitCallback, BEFORE setBoundaryMarker, under the same
// written-cursor value (no append can interleave — the pacing thread is the
// only appender and it is inside the callback), so the staged threshold equals
// the marker's. Every entry sanitizes its pair once, so the worker loop never has to: the factor (NaN / Inf →
// unity, a finite ≤ 0 → the 1e-5 floor, logged) and the ceiling (non-finite / ≤ 0 → 1.0). Readers: ApplyGain (g_norm_live,
// one packed 64-bit atomic) and the worker's assembly-time promotion (g_pending_norm, under
// g_transport_mutex).

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetNormalization(
        JNIEnv* /*env*/, jclass /*clazz*/, jfloat factor, jfloat ceiling) {
    SetNormalizationLive(SanitizeNormalizationFactor(factor, "nativeSetNormalization"),
                         SanitizeNormalizationCeiling(ceiling, "nativeSetNormalization"));
}

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeStageNormalizationAtBoundary(
        JNIEnv* /*env*/, jclass /*clazz*/, jfloat factor, jfloat ceiling) {
    const float safe = SanitizeNormalizationFactor(factor, "nativeStageNormalizationAtBoundary");
    const float safe_ceiling = SanitizeNormalizationCeiling(ceiling, "nativeStageNormalizationAtBoundary");
    std::lock_guard<std::mutex> lock(g_transport_mutex);
    StageNormalizationAtWrittenLocked(safe, safe_ceiling);
    LOGI("Normalization staged: threshold=%lld, factor=%.6f, ceiling=%g, queue=%zu",
         g_pending_norm.back().threshold, (double)safe, (double)safe_ceiling, g_pending_norm.size());
}

// The threshold move (see MoveNewestPendingNormByLocked).
extern "C" JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeMoveNewestPendingNormalization(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong deltaFrames) {
    std::lock_guard<std::mutex> lock(g_transport_mutex);
    return static_cast<jlong>(MoveNewestPendingNormByLocked(deltaFrames));
}

extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeUpdatePendingNormalization(
        JNIEnv* /*env*/, jclass /*clazz*/, jfloat factor, jfloat ceiling) {
    const float safe = SanitizeNormalizationFactor(factor, "nativeUpdatePendingNormalization");
    const float safe_ceiling = SanitizeNormalizationCeiling(ceiling, "nativeUpdatePendingNormalization");
    std::lock_guard<std::mutex> lock(g_transport_mutex);
    UpdatePendingNormalizationLocked(safe, safe_ceiling);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeHaltIsoSubmissions(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    g_teardown_pending.store(true, std::memory_order_release);
    LOGI("Halt submissions requested");
}

JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeCloseIsoOutput(
        JNIEnv* /*env*/, jclass /*clazz*/) {

    std::lock_guard<std::mutex> lock(g_transport_mutex);

    if (!g_transport_open) {
        g_last_error = "transport_not_open";
        return JNI_TRUE;
    }

    LOGI("Transport closing");
    ResetTransportLocked();
    g_last_error = "closed";

    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetSetCurResult(
        JNIEnv* /*env*/, jclass /*clazz*/, jboolean succeeded) {
    std::lock_guard<std::mutex> lock(g_transport_mutex);
    g_set_cur_succeeded = (succeeded == JNI_TRUE);
    LOGI("SET_CUR result from Kotlin: %s", g_set_cur_succeeded ? "OK" : "FAILED");
}

JNIEXPORT jstring JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeGetLastError(
        JNIEnv* env, jclass /*clazz*/) {
    std::lock_guard<std::mutex> lock(g_transport_mutex);
    return env->NewStringUTF(g_last_error.c_str());
}


JNIEXPORT jlongArray JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeGetDiagnosticsArray(
        JNIEnv* env, jclass /*clazz*/) {
    std::lock_guard<std::mutex> lock(g_transport_mutex);
    jlongArray arr = env->NewLongArray(kDiagArrayLength);
    if (!arr) return nullptr;
    jlong buf[kDiagArrayLength] = {};
    FillDiagnosticsArrayLocked(buf, kDiagArrayLength);
    env->SetLongArrayRegion(arr, 0, kDiagArrayLength, buf);
    return arr;
}

// ---- Integrity CRC accessor ----

// Generation-coherent snapshot: pure
// assembly of the 10-long integrity snapshot buffer nativeGetIntegrityCrcs
// returns to Kotlin. Extracted out of the JNI export so the on-device gtest
// (TestHarness_AssembleIntegrityBuf) can pin the index mapping — buf[7]==L,
// buf[8]==R, buf[9]==snapshot generation, NOT swapped with buf[6] — against
// the SAME code the JNI export calls, no hand-copied replica of the mapping
// to drift.
//
// Lock-free read via std::atomic loads. Two writer contexts exist: the
// worker thread (checkpoint_hit block + gen_changed re-reset, both via
// ResetIntegrityWorkerSide / WriteCheckpointSnapshotSeqlocked — the SOLE
// snapshot writer) and the two pacing-thread reset sites (FlushReservoir /
// BumpIntegrityGenerationOnly), which touch ONLY the running counters and
// the live generation — never the snapshot (single-writer
// by construction).
//
// Indices 0-3 (source_crc, transport_crc, bytes_hashed, chunks_hashed)
// remain plain relaxed loads — they are monotonic running counters, not
// part of the checkpoint-snapshot coherence invariant, so they are
// deliberately left OUTSIDE the seqlock below.
//
// Indices 4,5,7,8,9 (the checkpoint SNAPSHOT: checkpoint_crc/bytes/l/r/
// snapshot_generation) are read as a seqlock READER,
// pairing with the single writer in WriteCheckpointSnapshotSeqlocked.
// The seqlock closes the store-adjacency tear (a reader landing
// mid-store-sequence could read a NEW checkpoint_crc/bytes paired with STALE
// checkpoint L/R) and the SECOND, higher-consequence tear: the
// generation (index 9) is READ INSIDE THIS SAME SEQLOCK
// (non-negotiable) — never as a raw load adjacent to index 6. This guarantees
// {generationForLedgerLookup, checkpointBytes} is always a coherent pair from
// ONE checkpoint instant; `ledger.lookup` can only ever match a same-gen
// entry (correct compare) or find nothing (null decline) — a cross-gen tear
// is structurally impossible, closing the false-MISMATCH-on-seek
// mechanism. On seqlock exhaustion, the reader
// UNCONDITIONALLY forces checkpointBytes (buf[5]) to 0 — the single decline
// signal — rather than propagating a torn read;
// this reuses buildIntegrity's existing `checkpointBytes==0 -> null` guard,
// no new Kotlin branch. The retry is bounded — the writer's critical section
// is a handful of relaxed stores, so a real spin is never expected in
// practice; the bound exists purely so a pathological writer (or a
// synthetic gtest perturbation) can never livelock this diagnostic reader.
//
// Index 6 (LIVE generation) is read ACQUIRE and is NEVER covered by the seqlock — it is the pacing
// thread's own "what generation is live NOW" signal, read raw. The reset
// sites release-store the generation bump via fetch_add(...,
// memory_order_release) after their zeroing stores, so an acquire load here
// synchronizes-with that release. Index 6 legitimately diverges from index 9
// during a reset transient — this is BY DESIGN, not a bug: index
// 6 feeds ONLY the Kotlin T14 gen-sync sites (`liveGeneration`); index 9
// feeds ONLY `ledger.lookup` (`generationForLedgerLookup`). A future
// consumer that crosses these two purposes silently reintroduces the bug
// described above.
//
// The seqlock READER's bound, named so the gtest can
// read the SAME constant (TestHarness_GetSeqlockMaxSpins) rather than a
// hand-copied duplicate that could silently drift out of sync with the
// real value.
static constexpr int kIntegrityCheckpointSeqlockMaxSpins = 8;

// Seqlock READER over the checkpoint SNAPSHOT,
// extracted as its own pure function (mirrors WriteCheckpointSnapshotSeqlocked's
// extraction above) so the on-device gtest's concurrency proof can inspect
// whether the bounded retry actually RESOLVED (spins < the bound — the
// seqlock must then be airtight, no torn read ever acceptable) or was
// EXHAUSTED (spins == the bound — the documented, accepted fallback edge:
// the writer was preempted mid-critical-section for longer than the retry
// budget allows). AssembleIntegrityBuf calls this DIRECTLY.
//
// Decline = ONE signal: on exhaustion, this
// function UNCONDITIONALLY forces *out_bytes = 0, overriding whatever
// partial (possibly torn) values were read mid-retry. It NEVER propagates a
// torn read to the caller. This reuses buildIntegrity's EXISTING
// `if (checkpointBytes == 0L) return null` guard — a real eligible
// checkpoint always has bytes > 0, so this cannot collide with a genuine
// checkpoint. The other fields (crc/l/r/gen) may be left torn on exhaustion
// — they are never consumed because the bytes==0 short-circuit precedes
// every use in buildIntegrity. This contract (exhaustion forces bytes=0 =
// declined) is intentional reuse, not an oversight — document it here so a
// future reader does not "fix" it into a second sentinel.
static void ReadCheckpointSnapshotSeqlocked(jlong* out_crc, jlong* out_bytes,
                                             jlong* out_l, jlong* out_r,
                                             jlong* out_gen, int* out_spins) {
    jlong checkpoint_crc = 0, checkpoint_bytes = 0, checkpoint_l = 0, checkpoint_r = 0;
    jlong snapshot_gen = 0;
    uint32_t s1, s2;
    int spins = 0;
    bool consistent = false;
    do {
        s1 = g_integrity_checkpoint_seq.load(std::memory_order_acquire);
        checkpoint_crc = static_cast<jlong>(g_integrity_checkpoint_crc.load(std::memory_order_relaxed));
        checkpoint_bytes = g_integrity_checkpoint_bytes.load(std::memory_order_relaxed);
        checkpoint_l = static_cast<jlong>(g_integrity_checkpoint_l_channel_crc.load(std::memory_order_relaxed));
        checkpoint_r = static_cast<jlong>(g_integrity_checkpoint_r_channel_crc.load(std::memory_order_relaxed));
        // Non-negotiable: the snapshot generation is read INSIDE
        // this seqlock critical section, as a 5th protected out-param —
        // NEVER as a raw load adjacent to the live generation (buf[6]).
        snapshot_gen = static_cast<jlong>(g_integrity_snapshot_generation.load(std::memory_order_relaxed));
        std::atomic_thread_fence(std::memory_order_acquire);
        s2 = g_integrity_checkpoint_seq.load(std::memory_order_relaxed);
        spins++;
        consistent = (s1 == s2) && !(s1 & 1u);
    } while (!consistent && spins < kIntegrityCheckpointSeqlockMaxSpins);
    if (!consistent) {
        // Decline: exhaustion forces bytes=0 rather
        // than handing back a possibly-torn read. The other fields are left
        // as-is (unused downstream once bytes==0 short-circuits the caller).
        checkpoint_bytes = 0;
    }
    *out_crc = checkpoint_crc;
    *out_bytes = checkpoint_bytes;
    *out_l = checkpoint_l;
    *out_r = checkpoint_r;
    *out_gen = snapshot_gen;
    *out_spins = spins;
}

static void AssembleIntegrityBuf(jlong buf[10]) {
    buf[0] = static_cast<jlong>(g_integrity_source_crc.load(std::memory_order_relaxed));
    buf[1] = static_cast<jlong>(g_integrity_transport_crc.load(std::memory_order_relaxed));
    buf[2] = g_integrity_bytes_hashed.load(std::memory_order_relaxed);
    buf[3] = g_integrity_chunks_hashed.load(std::memory_order_relaxed);

    jlong checkpoint_crc, checkpoint_bytes, checkpoint_l, checkpoint_r, snapshot_gen;
    int spins;
    ReadCheckpointSnapshotSeqlocked(&checkpoint_crc, &checkpoint_bytes,
                                     &checkpoint_l, &checkpoint_r, &snapshot_gen, &spins);

    buf[4] = checkpoint_crc;
    buf[5] = checkpoint_bytes;
    // Index 6: LIVE generation — raw acquire load, NEVER inside the seqlock
    // above. Feeds ONLY the Kotlin T14 gen-sync sites.
    buf[6] = static_cast<jlong>(g_integrity_live_generation.load(std::memory_order_acquire));
    // Mono-dupe per-channel checkpoint snapshots (0 for non-mono-dupe sessions).
    buf[7] = checkpoint_l;
    buf[8] = checkpoint_r;
    // Index 9: the checkpoint's OWN generation, seqlock-coherent with
    // buf[4]/buf[5]/buf[7]/buf[8] above. Feeds ONLY `ledger.lookup`.
    buf[9] = snapshot_gen;
}

JNIEXPORT jlongArray JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeGetIntegrityCrcs(
        JNIEnv* env, jclass /*clazz*/) {
    // INLINE transport: worker never runs, returns initial (0,0) — consumer
    // must treat zero chunksHashed as "no data processed." INLINE is dormant
    // (STRATEGY_RESERVOIR always selected) so this is defensive documentation.
    // The checkpoint L/R channel CRCs are read in THIS same
    // call (indices 7,8), not via separate JNI accessors. This closes the dominant
    // consumer-side tear: a buildIntegrity that read
    // crc/bytes/generation here, did a Kotlin ledger lookup, THEN made two more JNI
    // calls for L/R would let a checkpoint-cross or seek in that window produce a phantom
    // MISMATCH on a healthy stream. All five checkpoint-correlated values come
    // from one snapshot instant, and that snapshot is
    // ALSO internally seqlock-coherent against the worker's own store
    // sequence, INCLUDING the generation (index 9) — see AssembleIntegrityBuf
    // above.
    jlong buf[10];
    AssembleIntegrityBuf(buf);
    jlongArray arr = env->NewLongArray(10);
    if (!arr) return nullptr;
    env->SetLongArrayRegion(arr, 0, 10, buf);
    return arr;
}

// Arm CRC accumulation after pre-roll silence completes.
// Sets the watermark to the current cumulative written bytes — the worker will
// only hash bytes drained past this offset, skipping pre-roll silence in the FIFO.
JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeArmIntegrityCrcs(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    g_integrity_arm_watermark.store(g_cumulative_written_bytes, std::memory_order_relaxed);
}

// §TR6(c) — Sealed Witness drain-swap generation bump.
// Calls BumpIntegrityGenerationOnly() and returns the new generation as jint.
// Replaces the unsafe two-call pattern (bump + separate getIntegrityCrcs()[6] read).
extern "C" JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeBumpIntegrityGeneration(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    return static_cast<jint>(BumpIntegrityGenerationOnly());
}

// Set the session-class discriminator for mono-dupe L/R CRC accumulation.
// Called once at session arm for mono-dupe sessions (before the worker starts).
// Falsy by default and reset at nativeOpenIsoOutput — non-mono-dupe sessions are unaffected.
extern "C" JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetIntegrityMonoDupeSession(
        JNIEnv* /*env*/, jclass /*clazz*/, jboolean mono_dupe) {
    g_integrity_mono_dupe_session = (mono_dupe != JNI_FALSE);
}

// There are no standalone nativeGetCheckpointLChannelCrc /
// nativeGetCheckpointRChannelCrc accessors. The L/R checkpoint CRCs
// are folded into nativeGetIntegrityCrcs()[7],[8] so all checkpoint-correlated
// values are read in one snapshot instant — closing the consumer-side tear window
// that produced phantom MISMATCH on seek. See nativeGetIntegrityCrcs above.

// ---- Reservoir JNI methods ----

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeGetReservoirFillBytes(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    return g_reservoir.fill.load();
}

// Source bytes that have entered the reservoir, less those a flush or a withdrawal discarded. Read-only.
JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeGetCumulativeWrittenBytes(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    std::lock_guard<std::mutex> lock(g_reservoir.mutex);
    return static_cast<jlong>(g_cumulative_written_bytes);
}

// The reservoir's capacity as native actually holds it
// (0 when no buffer is open), so the Kotlin integrity ledger is sized from the ring itself.
// Read under the reservoir mutex as every other reader of capacity_bytes does.
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeGetReservoirCapacityBytes(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    std::lock_guard<std::mutex> lock(g_reservoir.mutex);
    return g_reservoir.capacity_bytes;
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeGetPipelineDepthBytes(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    // During drain-pause, all inflight is silence — not source audio.
    if (g_drain_paused.load(std::memory_order_acquire)) {
        return g_reservoir.fill.load();
    }
    return g_reservoir.fill.load() + (int)g_diag_inflight_bytes;
}

// Source-only in-flight + reservoir depth, for the exit witness (FS-UAC1 regime-break EOS wedge repair).
//
// NO drain-pause guard (asymmetric with nativeGetPipelineDepthBytes):
//   nativeGetPipelineDepthBytes returns reservoir-only during drain-pause
//   because "all inflight is silence" — silence would inflate the reported
//   total depth misleadingly for diagnostic consumers.
//   nativeGetSourceDepthBytes already excludes silence by construction
//   (silence URBs stamp slot->source_bytes = 0, contributing 0 to the
//   counter). During drain-pause the same property holds —
//   g_inflight_source_bytes reads accurately whether the worker is
//   drain-paused or actively submitting. The asymmetry is intentional:
//   the guard is unnecessary, not missing.
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeGetSourceDepthBytes(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    return g_reservoir.fill.load() + (int)g_inflight_source_bytes;
}

// In-flight URB count, for the exit witness. Disambiguates
// "empty-wire exit" from "silence-heavy exit" in the field.
// Reads g_diag_inflight_urb_count (std::atomic<int>) without g_transport_mutex,
// matching the lock-free posture of nativeGetPipelineDepthBytes /
// nativeGetSourceDepthBytes. The atomic eliminates the formal data race that
// a bare g_iso_in_flight_urbs.size() read would carry under concurrent
// push_back/erase by the worker thread (UB per C++ memory model on the
// std::vector container).
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeGetInflightUrbCount(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    return (jint)g_diag_inflight_urb_count;
}

JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeFlushReservoir(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    g_seek_active.store(true);
    FlushReservoir();
    // Reset adaptive accumulator so post-seek pacing starts with a clean
    // phase.  The integer accumulator (g_stream_frame_remainder) is left
    // as-is — its modular arithmetic self-corrects within one packet.
    g_adaptive_accumulator = static_cast<double>(g_stream_frame_remainder);
    // Drain in-flight URBs — stale pre-seek audio must not reach the DAC.
    // The worker is still running but won't submit new data until the
    // reservoir refills past low-water (which clears g_seek_active).
    std::lock_guard<std::mutex> lock(g_transport_mutex);
    // The reservoir flush (seek) discards content and its in-flight URBs are drained below, so what
    // was tapped but never heard must not be drawn: bump the epoch. It is taken UNDER g_transport_mutex, which the
    // worker holds from ReadFromReservoir through the Tap: a pre-flush chunk the worker already holds is tapped in
    // the OLD epoch, and nothing tapped after this line belongs to it. (The stamp domain itself continues: the
    // drain cursor is unchanged by the flush.) This also puts the g_lum_usb read under the mutex; the withdrawal
    // fallback reaches here through this function. Transport open/close are covered by take/release.
    if (g_lum_usb != nullptr) g_lum_usb->BumpEpoch();
    // Clear markers under g_transport_mutex, fired events under event mutex
    g_boundary_markers.clear();
    { std::lock_guard<std::mutex> event_lock(g_boundary_event_mutex); g_fired_event_epochs.clear(); }
    // The bytes any pending factor waited behind are
    // gone with the flush — promote the newest, empty the FIFO.
    //
    // The window between FlushReservoir() above (under g_reservoir.mutex) and
    // this lock is BENIGN for the pending FIFO: the flush left fill == 0 and
    // re-based written == drained, so a worker iteration landing in the window
    // reads nothing (actual_read == 0, the iteration is skipped) and promotes
    // nothing; the pacing thread — the only appender — is the thread executing
    // this flush, so no new bytes can arrive before the promotion; and a chunk
    // the worker read BEFORE the flush is self-consistent (its drained_before
    // and its bytes are from the same pre-flush cursor) and is discarded by the
    // URB drain below (DrainInFlightUrbsLocked), never heard.
    PromoteNewestPendingNormLocked();

    bool ok = DrainInFlightUrbsLocked(g_device_fd);

    // Align silence pattern offset for DoP marker continuity.
    // Same logic as nativePauseDrain — ensures the next silence URB starts
    // with the correct DoP marker phase after the in-flight drain.
    int bpf = g_bytes_per_frame;
    g_silence_pattern_offset = (!g_dop_marker_even && bpf > 0 && g_silence_pattern_len >= 2 * bpf)
        ? bpf : 0;
    LOGI("Reservoir flushed + drain %s (silence offset=%d)",
         ok ? "succeeded" : "FAILED", g_silence_pattern_offset);
    return ok ? JNI_TRUE : JNI_FALSE;
}

// The skip fade step 1 of the T14 rite (see WithdrawReservoirLocked). The
// withdrawal runs under g_transport_mutex; when it withdraws nothing (0), or is refused before any change
// (-1), the flush runs INSIDE, exactly as nativeFlushReservoir does it (that function, called as it is), so
// the fallback is step 1 (the plain flush) and stages nothing, so the flush promotes the newest entry. [hold] and
// [cut_pair_out] (two floats: the pair in force at the cut, written only on a positive result) pass through
// to the withdrawal. Returns: > 0 the bytes copied into [out]; 0 the ring was flushed (nothing
// lay beyond the guard); -1 the ring was flushed (the withdrawal was refused); kWithdrawFlushWedged the
// flush's URB drain failed (the caller's wedged-transport path).
static constexpr int kWithdrawFlushWedged = -2;

static int WithdrawOrFlush(JNIEnv* env, jclass clazz, int guard_bytes, int max_bytes, int min_bytes,
                           uint8_t* out, int out_capacity, bool hold = false, float* cut_pair_out = nullptr) {
    int result = kWithdrawFailed;
    if (out != nullptr) {
        std::lock_guard<std::mutex> lock(g_transport_mutex);
        result = WithdrawReservoirLocked(guard_bytes, max_bytes, min_bytes, out, out_capacity, hold,
                                         cut_pair_out, cut_pair_out != nullptr ? cut_pair_out + 1 : nullptr);
    }
    if (result > 0) return result;
    const jboolean ok = Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeFlushReservoir(env, clazz);
    return ok == JNI_TRUE ? result : kWithdrawFlushWedged;
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeWithdrawReservoir(
        JNIEnv* env, jclass clazz, jint guardBytes, jint maxBytes, jint minBytes, jobject outBuffer,
        jboolean hold, jfloatArray cutPairOut) {
    uint8_t* out = nullptr;
    int capacity = 0;
    // The cut pair's out array is length-checked before any change; a null or short array
    // is a refused withdrawal (the flush then runs), and the array is written only on success.
    if (cutPairOut == nullptr || env->GetArrayLength(cutPairOut) < 2) {
        return WithdrawOrFlush(env, clazz, guardBytes, maxBytes, minBytes, nullptr, 0);
    }
    if (outBuffer != nullptr) {
        out = static_cast<uint8_t*>(env->GetDirectBufferAddress(outBuffer));
        const jlong cap = env->GetDirectBufferCapacity(outBuffer);
        capacity = cap > 0 ? static_cast<int>(std::min<jlong>(cap, INT32_MAX)) : 0;
    }
    float cutPair[2] = {1.0f, 1.0f};
    const int result = WithdrawOrFlush(env, clazz, guardBytes, maxBytes, minBytes, out, capacity,
                                       hold == JNI_TRUE, cutPair);
    if (result > 0) env->SetFloatArrayRegion(cutPairOut, 0, 2, cutPair);
    return result;
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetPauseState(
        JNIEnv* /*env*/, jclass /*clazz*/, jboolean paused) {
    g_pause_active.store(paused == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetSilenceByte(
        JNIEnv* /*env*/, jclass /*clazz*/, jint silenceByte) {
    std::lock_guard<std::mutex> lock(g_transport_mutex);
    g_silence_byte = static_cast<uint8_t>(silenceByte & 0xFF);
}


// The pure sizing call. Holds no state and needs no transport; it
// computes bytes per ms exactly as nativeOpenIsoOutput does (ceil) and calls the same
// ReservoirCapacityFor, so the diagnostics readout names the ring the open will hold.
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeReservoirCapacityFor(
        JNIEnv* /*env*/, jclass /*clazz*/, jint sampleRateHz, jint bytesPerFrame, jint overrideBytes) {
    int bytes_per_ms = ReservoirBytesPerMs(sampleRateHz, bytesPerFrame);
    return ReservoirCapacityFor(bytes_per_ms, bytesPerFrame, (int)overrideBytes);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeGetTransportStrategy(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    return g_transport_strategy;
}

// ---- Drain-pause JNI methods ----

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetSilencePattern(
        JNIEnv* env, jclass /*clazz*/, jbyteArray pattern) {
    std::lock_guard<std::mutex> lock(g_transport_mutex);
    delete[] g_silence_pattern;
    g_silence_pattern_len = env->GetArrayLength(pattern);
    g_silence_pattern = new uint8_t[g_silence_pattern_len];
    env->GetByteArrayRegion(pattern, 0, g_silence_pattern_len,
        reinterpret_cast<jbyte*>(g_silence_pattern));
    g_silence_pattern_offset = 0;
    LOGI("Silence pattern set: %d bytes", g_silence_pattern_len);
}

JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativePauseDrain(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    g_drain_paused.store(true, std::memory_order_release);
    std::lock_guard<std::mutex> lock(g_transport_mutex);

    bool ok = DrainInFlightUrbsLocked(g_device_fd);

    int bpf = g_bytes_per_frame;
    g_silence_pattern_offset = (!g_dop_marker_even && bpf > 0 && g_silence_pattern_len >= 2 * bpf)
        ? bpf : 0;
    LOGI("Drain paused: drain %s, reservoir frozen, silence offset=%d",
         ok ? "succeeded" : "FAILED", g_silence_pattern_offset);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeResumeDrain(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    g_drain_paused.store(false, std::memory_order_release);
    LOGI("Drain resumed: reading from reservoir");
}

// ---- Graceful drain JNI methods ----

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeRequestGracefulDrain(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    g_graceful_drain_submitted_frames = 0;
    g_graceful_drain_reaped_frames.store(0, std::memory_order_relaxed);
    g_graceful_drain_complete.store(false, std::memory_order_release);  // clear stale completion from prior drain
    g_graceful_drain.store(true, std::memory_order_release);
    LOGI("Graceful drain requested: %dms silence tail", kGracefulDrainMs);
}

JNIEXPORT jboolean JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeIsGracefulDrainComplete(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    return g_graceful_drain_complete.load(std::memory_order_acquire) ? JNI_TRUE : JNI_FALSE;
}

// ---- Boundary marker JNI methods ----

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeSetBoundaryMarker(
        JNIEnv* /*env*/, jclass /*clazz*/, jint epoch) {
    std::lock_guard<std::mutex> lock(g_transport_mutex);
    g_boundary_markers.push_back({g_cumulative_written_bytes, epoch});
    LOGI("Boundary marker set: written=%lld, epoch=%d, queue=%zu",
         g_cumulative_written_bytes, epoch, g_boundary_markers.size());
}

JNIEXPORT jintArray JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeConsumeBoundaryEvents(
        JNIEnv* env, jclass /*clazz*/) {
    std::lock_guard<std::mutex> lock(g_boundary_event_mutex);
    int count = (int)g_fired_event_epochs.size();
    if (count == 0) return nullptr;
    jintArray result = env->NewIntArray(count);
    if (result == nullptr) return nullptr;
    std::vector<jint> buf(count);
    for (int i = 0; i < count; i++) {
        buf[i] = g_fired_event_epochs[i];
    }
    g_fired_event_epochs.clear();
    env->SetIntArrayRegion(result, 0, count, buf.data());
    return result;
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeClearBoundaryMarkers(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    {
        std::lock_guard<std::mutex> event_lock(g_boundary_event_mutex);
        g_fired_event_epochs.clear();
    }
    {
        std::lock_guard<std::mutex> lock(g_transport_mutex);
        g_boundary_markers.clear();
        // g_pending_norm is deliberately
        // LEFT UNTOUCHED here. This clear is called from Main
        // (QueueEventBridge.cancelSpeculation) BEFORE the pacing thread's flush
        // lands; promoting here would re-level the outgoing track's tail — still
        // on the wire for the dispatch latency — at the incoming factor. The
        // rule: a pending factor is promoted only when the bytes it waits behind
        // cease to exist. Every cancelSpeculation caller ends in exactly that:
        //   PlaybackEngine.seekTo (pending > 0)  → RestartCurrentAtFrame →
        //                                          StopSession + StartTrack → transport
        //                                          reset (unity + FIFO emptied) / open
        //   skipNext / skipPrevious / jumpTo    → ImmediateCutSwap (T14) → the pacing
        //                                          thread's nativeFlushReservoir
        //                                          (promote-newest + FIFO emptied), or,
        //                                          for a Wide float skip, the withdrawal
        //                                          (entries at or before the cut kept,
        //                                          those beyond dropped, none promoted),
        //                                          or the cold-start StartTrack teardown
        //   stopQueuePlayback                   → Stop → session close → transport reset
        //   jumpTo to the already-current index → short-circuit, no flush, no teardown:
        //                                          the staged entry's bytes are still
        //                                          played, so it promotes at its own
        //                                          threshold below (the correct instant).
        // Until that flush/reset the entries stay queued and still promote at their
        // thresholds in ApplyGainAcrossPendingNorm if the bytes are played after all.
    }
    LOGI("Boundary markers cleared");
}

// =====================================================================
// WL-FC2 Gain Test Harness — debug-only JNI entry point.
//
// Compiled into the gain_spike test library only (CMakeLists.txt gates this
// block on GAIN_TEST_HARNESS_ENABLED, which is defined exclusively for the
// gain_spike SHARED target). Never compiled into the production
// voxmachina_secundus_transport library.
//
// Purpose: exposes the production ApplyGain() function to JVM instrumented
// tests by accepting explicit configuration parameters, setting the global
// state that ApplyGain() reads, calling the real ApplyGain(), then restoring
// global state to a safe default. This is the only approach that exercises
// the ACTUAL production gain code — no reimplementation, no test double.
//
// Thread safety: the gain test harness is only invoked from a single JVM
// test thread with no concurrent transport activity. g_transport_mutex is
// NOT taken here; callers must never invoke this alongside a live session.
//
// Parameter contract (mirrors nativeOpenIsoOutput living-gain parameters):
//   subslotSize   : 2, 3, or 4 (g_subslot_size dispatch key in ApplyGain)
//   gainShiftBits : 0, 8, or 16 (g_gain_shift_bits)
//   gainLeft      : linear gain factor for left/mono channel
//   gainRight     : linear gain factor for right channel (ignored for mono)
//   channelCount  : 1 or 2
//   bytesPerFrame : subslotSize * channelCount
//   ditherSeed    : LCG seed for TPDF dither; 0 disables dither by making
//                   g_dither_lcg_seed produce deterministic zero-mean output.
//                   For dither-off tests: pass any seed but verify assertions
//                   with tolerance; OR use gain=1.0f (unity bypass skips dither).
//   samples       : byte array containing packed PCM samples in the wire format
//                   described by subslotSize/gainShiftBits.
//
// Returns the post-gain wire bytes (same length as input). The input array is
// mutated in-place by ApplyGain; the JNI layer copies it back as jbyteArray.
//
// Fixture coverage:
//   - WL-FC2 Subslot-3 Case C (S16_IN_S24_3LE byte0 invariant): fixture set E
//     exercises this path. The subslot=3, shift=8 path must not multiply the raw int24 value, which would produce non-zero byte0.
//   - WL-FC2 Subslot-4 Case D (S16_IN_4BYTE_SUBSLOT int32 clamp): fixture set C
//     exercises this path. The clamp must use the int32 bounds when shift=16: int24 bounds would allow boost-gain values to overflow into
//     the upper bytes of the int32 wire word.
// =====================================================================

#ifdef GAIN_TEST_HARNESS_ENABLED

JNIEXPORT jbyteArray JNICALL
Java_com_voxmachinaaudio_player_audio_GainTestHarnessBridge_nativeApplyGainForTest(
        JNIEnv* env, jclass /*clazz*/,
        jint subslotSize,
        jint gainShiftBits,
        jfloat gainLeft,
        jfloat gainRight,
        jint channelCount,
        jint bytesPerFrame,
        jlong ditherSeed,
        jbyteArray samples) {

    jint inputLen = env->GetArrayLength(samples);
    if (inputLen <= 0) {
        return env->NewByteArray(0);
    }

    std::vector<uint8_t> buf(static_cast<size_t>(inputLen));
    env->GetByteArrayRegion(samples, 0, inputLen,
        reinterpret_cast<jbyte*>(buf.data()));

    // Capture existing globals so we can restore them after the test call.
    // This prevents test side-effects from leaking into subsequent tests
    // or (hypothetically) a concurrent production call.
    bool   saved_applicable    = g_gain_applicable;
    int    saved_subslot       = g_subslot_size;
    int    saved_shift         = g_gain_shift_bits;
    int    saved_lsb_bits      = g_gain_lsb_bits;
    long long saved_dvc_clamps = g_diag_dvc_clamp_count;
    int    saved_channels      = g_channel_count;
    int    saved_bpf           = g_bytes_per_frame;
    float  saved_left          = g_gain_left.load(std::memory_order_relaxed);
    float  saved_right         = g_gain_right.load(std::memory_order_relaxed);
    uint64_t saved_dither_seed = g_dither_lcg_seed;

    g_gain_applicable = true;  // test harness always exercises the gain path
    g_subslot_size    = static_cast<int>(subslotSize);
    SetGainShiftEncoded(static_cast<int>(gainShiftBits));
    g_channel_count   = static_cast<int>(channelCount);
    g_bytes_per_frame = static_cast<int>(bytesPerFrame);
    g_gain_left.store(gainLeft,  std::memory_order_relaxed);
    g_gain_right.store(gainRight, std::memory_order_relaxed);
    g_dither_lcg_seed = static_cast<uint64_t>(ditherSeed);

    // Invoke the production gain function — the exact same code path that runs
    // on every audio chunk in production. No reimplementation.
    ApplyGain(buf.data(), inputLen);

    g_gain_applicable = saved_applicable;
    g_subslot_size    = saved_subslot;
    g_gain_shift_bits = saved_shift;
    g_gain_lsb_bits   = saved_lsb_bits;
    g_diag_dvc_clamp_count = saved_dvc_clamps;   // the harness leaves the clamp counter as it found it
    g_channel_count   = saved_channels;
    g_bytes_per_frame = saved_bpf;
    g_gain_left.store(saved_left,  std::memory_order_relaxed);
    g_gain_right.store(saved_right, std::memory_order_relaxed);
    g_dither_lcg_seed = saved_dither_seed;

    jbyteArray result = env->NewByteArray(inputLen);
    env->SetByteArrayRegion(result, 0, inputLen,
        reinterpret_cast<const jbyte*>(buf.data()));
    return result;
}

#endif  // GAIN_TEST_HARNESS_ENABLED

// Worker TID readback for cross-thread elevation.

/** Returns the native USB worker thread's TID, or -1 if no worker is running.
 *  Acquire-load pairs with the release-store in TransportWorkerThread after
 *  the readiness CV fires — caller receives either -1 (not ready) or a valid TID. */
JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeGetWorkerThreadTid(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    return static_cast<jint>(g_worker_tid.load(std::memory_order_acquire));
}

// =====================================================================
// Native gtest harness (on-device, plain C linkage, NOT JNI). Compiled into the
// usb_iso_integrity_tests binary only (CMakeLists.txt gates this block on
// INTEGRITY_TEST_HARNESS_ENABLED, defined exclusively for that target).
// Never compiled into the production voxmachina_secundus_transport library —
// mirrors the gain_spike/dop_spike harness-recompile pattern (macro-gated
// block appended to the same .cpp so the gtest binary calls the REAL statics
// in-process; no JNI/JVM involved).
//
// Provenance per-hook:
//   DIRECT     — calls the real, unmodified production function/static.
//   REPLICATED — the real code is inline inside TransportWorkerThread's while
//                loop or an in-progress JNI export requiring a live USB
//                device (nativeOpenIsoOutput) and is not independently
//                unit-callable without spinning up a real transport session.
//                These hooks reproduce ONLY the site-specific surrounding
//                control flow that genuinely cannot be shared (a guard, a
//                watermark re-arm); the substantive logic each site shares
//                with its siblings has been extracted into a pure free
//                function (HashChunkWithStraddle, ZeroRunningIntegrityCrcs +
//                ResetIntegrityWorkerSide → WriteCheckpointSnapshotSeqlocked)
//                that BOTH the worker and this harness call — closing the
//                class of replica-drift where a comment was the
//                only enforcement of parity between hook and production code.
// =====================================================================
#ifdef INTEGRITY_TEST_HARNESS_ENABLED

extern "C" {

// --- Stride correctness + mono-dupe post-gain vs modeled
//     reference) support -------------------------------------------------

// DIRECT: configures g_subslot_size, the only global UpdateLChannelCrc /
// UpdateRChannelCrc read (besides their explicit args).
void TestHarness_SetSubslotSize(int bps) { g_subslot_size = bps; }

// DIRECT: calls the real, unmodified stride helpers (already extracted as
// standalone statics.
uLong TestHarness_UpdateLChannelCrc(uLong crc_in, const uint8_t* buf, int byte_count) {
    return UpdateLChannelCrc(crc_in, buf, byte_count);
}
uLong TestHarness_UpdateRChannelCrc(uLong crc_in, const uint8_t* buf, int byte_count) {
    return UpdateRChannelCrc(crc_in, buf, byte_count);
}

// DIRECT: calls the real ApplyGain() (already the production gain-test-
// harness pattern at GAIN_TEST_HARNESS_ENABLED above, reproduced here as
// plain C linkage since this binary is a gtest, not a JVM instrumented test).
// Saves/restores globals so repeated test calls don't leak state.
void TestHarness_ApplyGain(int subslotSize, int gainShiftBits, float gainLeft,
                            float gainRight, int channelCount, int bytesPerFrame,
                            unsigned long long ditherSeed,
                            uint8_t* buf, int byteCount) {
    bool   saved_applicable = g_gain_applicable;
    int    saved_subslot    = g_subslot_size;
    int    saved_shift      = g_gain_shift_bits;
    int    saved_lsb_bits   = g_gain_lsb_bits;
    long long saved_dvc_clamps = g_diag_dvc_clamp_count;
    int    saved_channels   = g_channel_count;
    int    saved_bpf        = g_bytes_per_frame;
    float  saved_left       = g_gain_left.load(std::memory_order_relaxed);
    float  saved_right      = g_gain_right.load(std::memory_order_relaxed);
    uint64_t saved_dither   = g_dither_lcg_seed;

    g_gain_applicable = true;
    g_subslot_size    = subslotSize;
    SetGainShiftEncoded(gainShiftBits);
    g_channel_count   = channelCount;
    g_bytes_per_frame = bytesPerFrame;
    g_gain_left.store(gainLeft, std::memory_order_relaxed);
    g_gain_right.store(gainRight, std::memory_order_relaxed);
    g_dither_lcg_seed = static_cast<uint64_t>(ditherSeed);

    ApplyGain(buf, byteCount);
    g_harness_last_dvc_clamped = g_diag_dvc_clamp_count - saved_dvc_clamps;   // the call's saturated samples, read by TestHarness_GetLastGainDvcClamped

    g_gain_applicable = saved_applicable;
    g_subslot_size    = saved_subslot;
    g_gain_shift_bits = saved_shift;
    g_gain_lsb_bits   = saved_lsb_bits;
    g_diag_dvc_clamp_count = saved_dvc_clamps;   // bracketed like the gain globals: the harness leaves the counter as it found it
    g_channel_count   = saved_channels;
    g_bytes_per_frame = saved_bpf;
    g_gain_left.store(saved_left, std::memory_order_relaxed);
    g_gain_right.store(saved_right, std::memory_order_relaxed);
    g_dither_lcg_seed = saved_dither;
}

// --- Pending-normalization promotion bench ---
//
// DIRECT hooks over the split normalization factor. Single-threaded test
// context (no worker), so g_transport_mutex is not taken — the production
// discipline (caller holds g_transport_mutex) is satisfied vacuously.

// DIRECT: g_norm_live write / read.
// The one-argument forms carry the no-ceiling sentinel; the *Pair forms carry both.
void  TestHarness_SetNormLive(float factor) { SetNormalizationLive(factor, kNormCeilingNone); }
void  TestHarness_SetNormLivePair(float factor, float ceiling) { SetNormalizationLive(factor, ceiling); }
float TestHarness_GetNormLive() {
    float f, c;
    UnpackNorm(g_norm_live.load(std::memory_order_relaxed), &f, &c);
    return f;
}
float TestHarness_GetNormCeilingLive() {
    float f, c;
    UnpackNorm(g_norm_live.load(std::memory_order_relaxed), &f, &c);
    return c;
}
// DIRECT: the JNI stage body (threshold = g_cumulative_written_bytes read under
// g_reservoir.mutex — settable through TestHarness_SetCumulativeWrittenBytes
// above, or advanced by the REAL AppendToReservoir below).
void TestHarness_StageNormAtWritten(float factor) { StageNormalizationAtWrittenLocked(factor, kNormCeilingNone); }
void TestHarness_StageNormAtWrittenPair(float factor, float ceiling) { StageNormalizationAtWrittenLocked(factor, ceiling); }

// DIRECT, real-reservoir coherence: the REAL
// InitReservoir / AppendToReservoir / ReadFromReservoir (with the drained_before
// out-param the worker uses) / FlushReservoir / DestroyReservoir, so a test can
// append, stage from the REAL written cursor, append more, read chunks through
// the REAL drain cursor and feed each to the REAL ApplyGainAcrossPendingNorm —
// the whole chain the worker runs, minus the worker thread and the URB.
void TestHarness_InitReservoir(int capacityBytes, int bytesPerMs) {
    InitReservoir(capacityBytes, /*target_fill_ms=*/0, /*low_water_ms=*/0, bytesPerMs);
}
int TestHarness_AppendToReservoir(const uint8_t* data, int length) { return AppendToReservoir(data, length); }
int TestHarness_ReadFromReservoir(uint8_t* dest, int length, long long* drainedBeforeOut) {
    return ReadFromReservoir(dest, length, drainedBeforeOut);
}
void TestHarness_DestroyReservoir() { DestroyReservoir(); }
long long TestHarness_GetCumulativeWrittenBytes() { return g_cumulative_written_bytes; }
// DIRECT: the JNI update body (newest entry, or live when empty).
void TestHarness_UpdatePendingNorm(float factor) { UpdatePendingNormalizationLocked(factor, kNormCeilingNone); }
void TestHarness_UpdatePendingNormPair(float factor, float ceiling) { UpdatePendingNormalizationLocked(factor, ceiling); }
// DIRECT: the flush/clear promotion (newest → live, FIFO emptied).
void TestHarness_PromoteNewestPendingNorm() { PromoteNewestPendingNormLocked(); }
int  TestHarness_GetPendingNormCount() { return static_cast<int>(g_pending_norm.size()); }
// DIRECT: seed / read the pending-normalization FIFO entry by entry, so a test can place
// entries before and beyond a cut and read back the kept ones and the one staged at the cut.
void TestHarness_PushPendingNorm(long long threshold, float factor) { g_pending_norm.push_back({threshold, factor, kNormCeilingNone, false}); }
void TestHarness_PushPendingNormPair(long long threshold, float factor, float ceiling) { g_pending_norm.push_back({threshold, factor, ceiling, false}); }
// DIRECT: seed an entry with its moved bit; read the bit back; the threshold move body.
void TestHarness_PushPendingNormMoved(long long threshold, float factor, float ceiling, int moved) { g_pending_norm.push_back({threshold, factor, ceiling, moved != 0}); }
int  TestHarness_GetPendingNormMovedAt(int index) {
    return (index >= 0 && index < static_cast<int>(g_pending_norm.size()) && g_pending_norm[index].moved) ? 1 : 0;
}
long long TestHarness_MoveNewestPendingNormBy(long long deltaFrames) { return MoveNewestPendingNormByLocked(deltaFrames); }
// DIRECT: seed / read the boundary-marker FIFO (BoundaryMarker{threshold, epoch}).
void TestHarness_PushBoundaryMarker(long long threshold, int epoch) { g_boundary_markers.push_back({threshold, epoch}); }
int TestHarness_GetBoundaryMarkerCount() { return static_cast<int>(g_boundary_markers.size()); }
long long TestHarness_GetBoundaryMarkerThresholdAt(int i) {
    return (i >= 0 && i < static_cast<int>(g_boundary_markers.size())) ? g_boundary_markers[i].threshold : -1;
}
int  TestHarness_GetPendingNormAt(int index, long long* thresholdOut, float* factorOut) {
    if (index < 0 || index >= static_cast<int>(g_pending_norm.size())) return 0;
    *thresholdOut = g_pending_norm[index].threshold;
    *factorOut = g_pending_norm[index].factor;
    return 1;
}
int  TestHarness_GetPendingNormCeilingAt(int index, float* ceilingOut) {
    if (index < 0 || index >= static_cast<int>(g_pending_norm.size())) return 0;
    *ceilingOut = g_pending_norm[index].ceiling;
    return 1;
}
// DIRECT: the effective norm ApplyGain forms from the live pair against a lever pair,
// min(factor, ceiling / max(gL, gR)), through the SAME formation (a parity probe for the Kotlin mirror).
// The pair probe returns the EFFECTIVE per-channel gains (FormEffectiveGains over the live pair and duck scale);
// EffectiveNormLive keeps the older norm view (effective gain / lever of the louder channel).
void TestHarness_EffectiveGainPairLive(float gainLeft, float gainRight, float* outLeft, float* outRight) {
    float norm, ceiling;
    UnpackNorm(g_norm_live.load(std::memory_order_relaxed), &norm, &ceiling);
    FormEffectiveGains(norm, ceiling, g_duck_scale.load(std::memory_order_relaxed), gainLeft, gainRight, outLeft, outRight);
}
float TestHarness_EffectiveNormLive(float gainLeft, float gainRight) {
    float l, r;
    TestHarness_EffectiveGainPairLive(gainLeft, gainRight, &l, &r);
    return gainLeft >= gainRight ? (gainLeft > 0.0f ? l / gainLeft : 0.0f) : r / gainRight;
}
void  TestHarness_SetDuckScale(float scale) { g_duck_scale.store(scale, std::memory_order_relaxed); }
float TestHarness_GetDuckScale() { return g_duck_scale.load(std::memory_order_relaxed); }
float TestHarness_SanitizeNormalizationCeiling(float ceiling) { return SanitizeNormalizationCeiling(ceiling, "TestHarness"); }
void TestHarness_ClearPendingNorm() { g_pending_norm.clear(); }
long long TestHarness_GetCumulativeDrainedBytes() { return g_cumulative_drained_bytes; }
void TestHarness_SetCumulativeDrainedBytes(long long bytes) { g_cumulative_drained_bytes = bytes; }

// DIRECT: the worker's assembly-time call — the real ApplyGainAcrossPendingNorm
// over one chunk positioned at drainedBefore (the fake drain cursor), with the
// SAME global bracket TestHarness_ApplyGain uses. g_norm_live and g_pending_norm
// are deliberately NOT bracketed: they are the state under test (seed them with
// the hooks above; read them back after).
void TestHarness_ApplyGainAcrossPendingNorm(int subslotSize, int gainShiftBits, float gainLeft,
                                            float gainRight, int channelCount, int bytesPerFrame,
                                            unsigned long long ditherSeed,
                                            uint8_t* buf, int byteCount, long long drainedBefore) {
    bool   saved_applicable = g_gain_applicable;
    int    saved_subslot    = g_subslot_size;
    int    saved_shift      = g_gain_shift_bits;
    int    saved_lsb_bits   = g_gain_lsb_bits;
    long long saved_dvc_clamps = g_diag_dvc_clamp_count;
    int    saved_channels   = g_channel_count;
    int    saved_bpf        = g_bytes_per_frame;
    float  saved_left       = g_gain_left.load(std::memory_order_relaxed);
    float  saved_right      = g_gain_right.load(std::memory_order_relaxed);
    uint64_t saved_dither   = g_dither_lcg_seed;

    g_gain_applicable = true;
    g_subslot_size    = subslotSize;
    SetGainShiftEncoded(gainShiftBits);
    g_channel_count   = channelCount;
    g_bytes_per_frame = bytesPerFrame;
    g_gain_left.store(gainLeft, std::memory_order_relaxed);
    g_gain_right.store(gainRight, std::memory_order_relaxed);
    g_dither_lcg_seed = static_cast<uint64_t>(ditherSeed);

    ApplyGainAcrossPendingNorm(buf, byteCount, drainedBefore);
    g_harness_last_dvc_clamped = g_diag_dvc_clamp_count - saved_dvc_clamps;

    g_gain_applicable = saved_applicable;
    g_subslot_size    = saved_subslot;
    g_gain_shift_bits = saved_shift;
    g_gain_lsb_bits   = saved_lsb_bits;
    g_diag_dvc_clamp_count = saved_dvc_clamps;
    g_channel_count   = saved_channels;
    g_bytes_per_frame = saved_bpf;
    g_gain_left.store(saved_left, std::memory_order_relaxed);
    g_gain_right.store(saved_right, std::memory_order_relaxed);
    g_dither_lcg_seed = saved_dither;
}

// --- General-path straddle parity +
//     checkpoint-snapshot coverage -------------------------------------

// DIRECT: calls the real, unmodified HashChunkWithStraddle
// pure function (defined above TransportWorkerThread) — the SAME code the
// worker calls, not a hand-copied reproduction. Out-params
// surface every field of IntegrityHashDelta so the gtest can assert on the
// checkpoint snapshot outputs directly as well as the
// transport_crc parity.
void TestHarness_HashChunkWithStraddle(
        const uint8_t* hash_buf, int hash_bytes, int interval,
        long long content_before, uLong transport_crc_in,
        int do_lr, uLong l_crc_in, uLong r_crc_in,
        uLong* transport_crc_out, uLong* l_crc_out, uLong* r_crc_out,
        int* checkpoint_hit_out, long long* checkpoint_bytes_out,
        uLong* checkpoint_crc_out, uLong* checkpoint_l_out, uLong* checkpoint_r_out) {
    IntegrityHashDelta d = HashChunkWithStraddle(
        hash_buf, hash_bytes, interval, content_before, transport_crc_in,
        do_lr != 0, l_crc_in, r_crc_in);
    *transport_crc_out = d.transport_crc;
    *l_crc_out = d.l_crc;
    *r_crc_out = d.r_crc;
    *checkpoint_hit_out = d.checkpoint_hit ? 1 : 0;
    *checkpoint_bytes_out = d.checkpoint_bytes;
    *checkpoint_crc_out = d.checkpoint_crc;
    *checkpoint_l_out = d.checkpoint_l;
    *checkpoint_r_out = d.checkpoint_r;
}

// --- Reset coherence (2 entry-points — pacing/ZeroRunningIntegrityCrcs
//     vs worker/ResetIntegrityWorkerSide, the sole snapshot writer) -----------

// DIRECT: sets every integrity atomic + g_cumulative_written_bytes to a
// non-zero sentinel so a subsequent reset call can be proven to actually
// zero them (rather than asserting against already-zero initial state).
// The live generation (3) and snapshot generation (66)
// get DISTINCT sentinels, individually recognizable — a transposition
// between buf[6] (live) and buf[9] (snapshot) in AssembleIntegrityBuf would
// be unmistakable, not a near-miss (same discipline as the pre-existing L/R
// sentinel pair at 0x66666666/0x77777777).
void TestHarness_PokeNonzeroIntegrityState() {
    g_integrity_source_crc.store(0x11111111UL, std::memory_order_relaxed);
    g_integrity_transport_crc.store(0x22222222UL, std::memory_order_relaxed);
    g_integrity_bytes_hashed.store(999, std::memory_order_relaxed);
    g_integrity_chunks_hashed.store(7, std::memory_order_relaxed);
    g_integrity_checkpoint_crc.store(0x33333333UL, std::memory_order_relaxed);
    g_integrity_checkpoint_bytes.store(555, std::memory_order_relaxed);
    g_integrity_l_channel_crc.store(0x44444444UL, std::memory_order_relaxed);
    g_integrity_r_channel_crc.store(0x55555555UL, std::memory_order_relaxed);
    g_integrity_checkpoint_l_channel_crc.store(0x66666666UL, std::memory_order_relaxed);
    g_integrity_checkpoint_r_channel_crc.store(0x77777777UL, std::memory_order_relaxed);
    g_integrity_arm_watermark.store(777, std::memory_order_relaxed);
    g_integrity_live_generation.store(3, std::memory_order_relaxed);
    g_integrity_snapshot_generation.store(66, std::memory_order_relaxed);
    g_integrity_mono_dupe_session = true;
}

void TestHarness_SetIntegrityEligible(int eligible) { g_integrity_eligible = (eligible != 0); }
void TestHarness_SetCumulativeWrittenBytes(long long bytes) { g_cumulative_written_bytes = bytes; }
void TestHarness_SetReservoirFill(int fill) { g_reservoir.fill.store(fill, std::memory_order_relaxed); }

// DIRECT: calls the real FlushReservoir() (reset site 1). No line-range citation — it drifts every time the file is edited above
// this point; the function name does not.
void TestHarness_CallFlushReservoir() { FlushReservoir(); }

// --- The JNI flush / clear entries themselves ---
//
// DIRECT: the real nativeFlushReservoir and nativeClearBoundaryMarkers bodies
// (env/clazz are unused by both), so a test can prove WHICH of the two promotes
// the pending factor. No worker and no in-flight URBs in the test context, so
// the flush's URB drain returns at once; g_seek_active (a worker-only flag the
// flush raises) is restored so no state leaks across cases.
int TestHarness_CallNativeFlushReservoir() {
    const bool saved_seek_active = g_seek_active.load();
    const jboolean ok = Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeFlushReservoir(nullptr, nullptr);
    g_seek_active.store(saved_seek_active);
    return ok == JNI_TRUE ? 1 : 0;
}
// DIRECT: the real withdrawal. CORE runs WithdrawReservoirLocked alone (the raw result:
// > 0, 0 or -1, the ring untouched on 0 and -1); FULL runs WithdrawOrFlush, the JNI body with its flush
// fallback (-2 = the flush's drain failed). As the flush hook above, g_seek_active (raised by the fallback's
// flush) is restored; TestHarness_SetSeekActive seeds the refusal case.
int TestHarness_CallWithdrawReservoirCore(int guardBytes, int maxBytes, int minBytes, uint8_t* out, int outCapacity) {
    std::lock_guard<std::mutex> lock(g_transport_mutex);
    return WithdrawReservoirLocked(guardBytes, maxBytes, minBytes, out, outCapacity);
}
// DIRECT: the withdrawal with the hold flag and the cut pair out (written only on success).
int TestHarness_CallWithdrawReservoirCoreHold(int guardBytes, int maxBytes, int minBytes, uint8_t* out, int outCapacity,
                                              int hold, float* factorOut, float* ceilingOut) {
    std::lock_guard<std::mutex> lock(g_transport_mutex);
    return WithdrawReservoirLocked(guardBytes, maxBytes, minBytes, out, outCapacity, hold != 0, factorOut, ceilingOut);
}
int TestHarness_CallWithdrawOrFlush(int guardBytes, int maxBytes, int minBytes, uint8_t* out, int outCapacity) {
    const bool saved_seek_active = g_seek_active.load();
    const int result = WithdrawOrFlush(nullptr, nullptr, guardBytes, maxBytes, minBytes, out, outCapacity);
    g_seek_active.store(saved_seek_active);
    return result;
}
// DIRECT: the JNI body's fallback with the hold flag and the cut pair out (pair[0] factor, pair[1] ceiling).
int TestHarness_CallWithdrawOrFlushHold(int guardBytes, int maxBytes, int minBytes, uint8_t* out, int outCapacity,
                                        int hold, float* cutPairOut) {
    const bool saved_seek_active = g_seek_active.load();
    const int result = WithdrawOrFlush(nullptr, nullptr, guardBytes, maxBytes, minBytes, out, outCapacity, hold != 0, cutPairOut);
    g_seek_active.store(saved_seek_active);
    return result;
}
void TestHarness_SetSeekActive(int active) { g_seek_active.store(active != 0); }
void TestHarness_SetGainApplicable(int applicable) { g_gain_applicable = (applicable != 0); }
void TestHarness_CallNativeClearBoundaryMarkers() {
    Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeClearBoundaryMarkers(nullptr, nullptr);
}
// DIRECT: the production frame alignment the reservoir sizing function applies.
int TestHarness_AlignReservoirCapacityToFrame(int capacityBytes, int bytesPerFrame) {
    return AlignReservoirCapacityToFrame(capacityBytes, bytesPerFrame);
}
int TestHarness_CallNativeGetReservoirCapacityBytes() {
    return Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeGetReservoirCapacityBytes(
        nullptr, nullptr);
}
int TestHarness_GetReservoirCapacityBytes() { return g_reservoir.capacity_bytes; }
int TestHarness_GetBytesPerFrame() { return g_bytes_per_frame; }
int TestHarness_GetMaxInflightMs() { return g_max_inflight_ms; }
// DIRECT: the JNI-seam factor guard.
float TestHarness_SanitizeNormalizationFactor(float factor) {
    return SanitizeNormalizationFactor(factor, "TestHarness");
}

// DIRECT: calls the real BumpIntegrityGenerationOnly() (reset site 2).
int32_t TestHarness_CallBumpIntegrityGenerationOnly() { return BumpIntegrityGenerationOnly(); }

// DIRECT: calls the real, unmodified ResetIntegrityWorkerSide() — the SOLE
// snapshot-zeroing entry-point.
// Both worker-context reset sites (gen_changed re-reset, nativeOpenIsoOutput)
// now call this SAME function; the gtest drives it directly rather than
// hand-copying its body.
void TestHarness_CallResetIntegrityWorkerSide(int gen) { ResetIntegrityWorkerSide(gen); }

// REPLICATED guard only: the real site (site 3,
// usb_iso_transport.cpp gen_changed block, worker loop) is
// `if (g_integrity_eligible) { ResetIntegrityWorkerSide(current_gen); }`
// inline inside TransportWorkerThread's while loop, gated on a live
// gen-change detection that requires a running worker thread; the
// surrounding `if` is reproduced here since it is not unit-callable in
// isolation, but the reset itself is DIRECT (ResetIntegrityWorkerSide,
// which itself calls the real, shared ZeroRunningIntegrityCrcs +
// WriteCheckpointSnapshotSeqlocked) — no hand-copied replica of the zeroing
// or the seqlock write pattern.
void TestHarness_ReplicatedGenChangedReset(int gen) {
    if (g_integrity_eligible) {
        ResetIntegrityWorkerSide(gen);
    }
}

// REPLICATED only for the surrounding site-specific extras: the real site (site 4,
// reset) sits after a live device_fd dup() + USB descriptor validation
// inside a JNIEXPORT entry point and is not safely unit-callable without a
// real (or dummy-but-risky) fd, so those extras (watermark re-arm,
// checkpoint interval, live-generation zero, g_worker_last_gen, mono-dupe
// flag) are reproduced here. The reset itself is DIRECT
// (ResetIntegrityWorkerSide(0) — the same call nativeOpenIsoOutput makes),
// no hand-copied replica of the zeroing or seqlock write pattern.
void TestHarness_ReplicatedSessionOpenReset() {
    ResetIntegrityWorkerSide(0);
    g_integrity_arm_watermark.store(-1, std::memory_order_relaxed);
    g_integrity_live_generation.store(0, std::memory_order_relaxed);
    g_integrity_mono_dupe_session = false;
}

// --- Getters (state readback; these globals have internal linkage, so a
//     separate gtest TU cannot see them without accessors) -------------
uLong TestHarness_GetSourceCrc() { return g_integrity_source_crc.load(std::memory_order_relaxed); }
uLong TestHarness_GetTransportCrc() { return g_integrity_transport_crc.load(std::memory_order_relaxed); }
long long TestHarness_GetBytesHashed() { return g_integrity_bytes_hashed.load(std::memory_order_relaxed); }
long long TestHarness_GetChunksHashed() { return g_integrity_chunks_hashed.load(std::memory_order_relaxed); }
uLong TestHarness_GetCheckpointCrc() { return g_integrity_checkpoint_crc.load(std::memory_order_relaxed); }
long long TestHarness_GetCheckpointBytes() { return g_integrity_checkpoint_bytes.load(std::memory_order_relaxed); }
// NOTE: name retained for gtest call-site stability — this reads the
// LIVE generation (buf index 6).
int TestHarness_GetCheckpointGeneration() { return g_integrity_live_generation.load(std::memory_order_relaxed); }
// The checkpoint SNAPSHOT's own generation (buf index 9) —
// distinct from TestHarness_GetCheckpointGeneration (live, index 6).
int TestHarness_GetSnapshotGeneration() { return g_integrity_snapshot_generation.load(std::memory_order_relaxed); }
uLong TestHarness_GetLChannelCrc() { return g_integrity_l_channel_crc.load(std::memory_order_relaxed); }
uLong TestHarness_GetRChannelCrc() { return g_integrity_r_channel_crc.load(std::memory_order_relaxed); }
uLong TestHarness_GetCheckpointLChannelCrc() { return g_integrity_checkpoint_l_channel_crc.load(std::memory_order_relaxed); }
uLong TestHarness_GetCheckpointRChannelCrc() { return g_integrity_checkpoint_r_channel_crc.load(std::memory_order_relaxed); }
long long TestHarness_GetArmWatermark() { return g_integrity_arm_watermark.load(std::memory_order_relaxed); }
int TestHarness_GetMonoDupeSession() { return g_integrity_mono_dupe_session ? 1 : 0; }
void TestHarness_SetMonoDupeSession(int on) { g_integrity_mono_dupe_session = (on != 0); }

// --- buf[10] index-mapping pin -----

// DIRECT: calls the real, unmodified AssembleIntegrityBuf() (the same
// function nativeGetIntegrityCrcs calls) — no hand-copied replica of the
// buf[0..9] index mapping (or the seqlock read) to drift out of sync.
void TestHarness_AssembleIntegrityBuf(jlong buf[10]) { AssembleIntegrityBuf(buf); }

// --- Seqlock concurrency proof ------

// DIRECT: calls the real, unmodified WriteCheckpointSnapshotSeqlocked() —
// the SAME writer sequence TransportWorkerThread's checkpoint_hit block
// (and ResetIntegrityWorkerSide) call in production. Lets the gtest drive
// real concurrent seqlock writes from a background thread without needing a
// live worker/reservoir/USB session, so the seqlock's actual reason for
// existing (closing the store-adjacency tear, INCLUDING the generation) is
// exercised, not just its call sites' plumbing.
void TestHarness_WriteCheckpointSnapshotSeqlocked(uint64_t crc, long long bytes,
                                                   int do_lr, uint64_t l, uint64_t r, int gen) {
    WriteCheckpointSnapshotSeqlocked(static_cast<uLong>(crc), bytes, do_lr != 0,
                                      static_cast<uLong>(l), static_cast<uLong>(r), gen);
}

// DIRECT: calls the real, unmodified ReadCheckpointSnapshotSeqlocked() — the
// SAME reader function AssembleIntegrityBuf calls. Surfaces the internal
// spin count so the gtest's concurrency proof can distinguish "the seqlock
// resolved within its bound" (must be airtight, zero tolerance) from "the
// bound was exhausted" (the documented, accepted decline fallback — forces
// bytes=0.
void TestHarness_ReadCheckpointSnapshotSeqlocked(int64_t* out_crc, int64_t* out_bytes,
                                                  int64_t* out_l, int64_t* out_r,
                                                  int64_t* out_gen, int* out_spins) {
    jlong crc, bytes, l, r, gen;
    ReadCheckpointSnapshotSeqlocked(&crc, &bytes, &l, &r, &gen, out_spins);
    *out_crc = crc;
    *out_bytes = bytes;
    *out_l = l;
    *out_r = r;
    *out_gen = gen;
}

int TestHarness_GetSeqlockMaxSpins() { return kIntegrityCheckpointSeqlockMaxSpins; }

// Decline-on-exhaustion perturbation: forces the seqlock
// sequence counter to a PERMANENTLY ODD value (as if a writer were frozen
// mid-critical-section forever), so every subsequent
// ReadCheckpointSnapshotSeqlocked call is guaranteed to exhaust its retry
// bound. Test-only perturbation — no production path ever leaves the
// sequence counter odd across a scheduler quantum. Only a fresh process
// restores an even sequence: TestHarness_WriteCheckpointSnapshotSeqlocked
// preserves parity, so from this odd value it stays odd.
void TestHarness_ForceCheckpointSeqPermanentlyOdd() {
    g_integrity_checkpoint_seq.store(1, std::memory_order_release);
}

// =====================================================================
// Feedback harness accessors.
// =====================================================================

// DIRECT: the only global TestHarness_FeedFeedbackSample reads besides its
// explicit args.
void TestHarness_SetSampleRateHz(int hz) { g_sample_rate_hz = hz; }

// DIRECT: sets the discovery-permission flag InitFeedbackDrainLocked's
// active-drain branch (and TestHarness_ResetFeedbackTrustState, below)
// consult.
void TestHarness_SetFeedbackDiscoveryPermitted(int permitted) {
    // Mirrors the production JNI site's fail-closed polarity.
    g_feedback_discovery_permitted = (permitted == 1);
}

// REPLICATED for the discovery-permission override only (the real site's
// active-drain branch, InitFeedbackDrainLocked, sits after endpoint/
// sync-type validation and URB allocation that require a live USB device,
// which this harness does not have). The reset itself is DIRECT
// (ResetFeedbackTrustStateLocked — the SAME call InitFeedbackDrainLocked
// makes at the top of every open) — the g_convergence_shift reset
// is therefore covered by this same DIRECT call, not a second hand-copy.
void TestHarness_ResetFeedbackTrustState() {
    ResetFeedbackTrustStateLocked();
    g_feedback_discovery = g_feedback_discovery_permitted
        ? kFeedbackDiscoveryUndiscovered
        : kFeedbackDiscoveryNotPermitted;
}

// DIRECT: calls the real, unmodified ProcessFeedbackSampleLocked() — the
// SAME per-sample body ProcessReapedFeedbackUrb calls after reading
// status/actual/buffer off a reaped URB. Drives the production decode →
// discovery → band → convergence path with a synthetic length/buffer; no
// replicated logic. status is fixed at 0 (a successful
// completion) — the cases exercise the decode/discovery/band/
// convergence machinery, not the non-zero-completion-status path (already covered
// by the status != 0 precedent).
void TestHarness_FeedFeedbackSample(const uint8_t* buf, int len) {
    ProcessFeedbackSampleLocked(/*status=*/0, len, buf);
}

// --- Direct pokes (FillDiagnosticsArrayLocked write-through proof;
//     mirrors TestHarness_PokeNonzeroIntegrityState's seed-then-readback
//     pattern) — independent of the decode/discovery machinery above. ------
void TestHarness_SetFeedbackDiscoveryState(int state) { g_feedback_discovery = state; }
void TestHarness_SetFeedbackShift(int shift) { g_feedback_shift = shift; }
void TestHarness_SetDiagFeedbackWidthArrived(int width) { g_diag_feedback_width_arrived = width; }

// --- Getters (state readback; these globals have internal linkage) -----
int TestHarness_GetFeedbackTrusted() { return g_feedback_trusted ? 1 : 0; }
int TestHarness_GetFeedbackConvergenceCount() { return g_convergence_count; }
// Proves the EMA seed purge/re-seed at a wrong-lock
// correction — the smoothed value after a re-lock on a different shift must
// read the re-derived rate, not the disproved lock's stale seed.
double TestHarness_GetFeedbackSmoothedHz() { return g_feedback_smoothed; }
int TestHarness_GetFeedbackDiscoveryState() { return g_feedback_discovery; }
int TestHarness_GetFeedbackShift() { return g_feedback_shift; }
int TestHarness_GetFeedbackAnomalyStreak() { return g_feedback_anomaly_streak; }
long long TestHarness_GetDiagFeedbackAnomalies() { return g_diag_feedback_anomalies; }
long long TestHarness_GetDiagFeedbackEmptyReaps() { return g_diag_feedback_empty_reaps; }
int TestHarness_GetDiagFeedbackWidthArrived() { return g_diag_feedback_width_arrived; }

// --- Native pins ---------

// REPLICATED (mirrors the guard at nativeOpenIsoOutput's
// g_bytes_per_frame assignment): nativeOpenIsoOutput cannot be driven from
// this harness without a live USB device fd and a full transport open (it
// spins up the worker thread and submits real URBs), so this poke exercises
// the IDENTICAL clamp expression at the one remaining call site that can
// reach ComputeNextIsoPacketLengthLocked's window-cap division DIRECT.
void TestHarness_SetBytesPerFrame(int raw) { g_bytes_per_frame = std::max(1, raw); }
void TestHarness_SetMaxPacketSize(int size) { g_max_packet_size = size; }
int TestHarness_GetMaxPacketSize() { return g_max_packet_size; }

// DIRECT: the REAL nativeOpenIsoOutput, driven on a caller-supplied descriptor. A descriptor that is
// not a USB device (e.g. /dev/null) passes every pre-ioctl check and stops, typed, at the SET_INTERFACE
// ioctl before any worker thread or URB exists; the stored geometry (g_max_packet_size) stays readable
// afterwards. Fixed benign remainder of the geometry: 48 kHz, stereo, 4-byte slots, 8 kHz packets.
// Returns the open's own jboolean (0 = refused or failed; read TestHarness_GetLastError for the reason).
int TestHarness_OpenIsoOutputOnFd(int fd, int max_packet_size, int bytes_per_frame) {
    return Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeOpenIsoOutput(
        nullptr, nullptr, fd, /*interface*/ 1, /*alt*/ 1, /*endpoint*/ 0x01, /*fb endpoint*/ 0,
        /*fb max packet*/ 0, /*fb interval*/ 1, /*sync*/ 0, max_packet_size, /*rate*/ 48000,
        /*channels*/ 2, /*subslot*/ 4, bytes_per_frame, /*interval*/ 1, /*packet rate*/ 8000,
        /*fb size*/ 4, /*clock*/ 0, /*ac iface*/ 0, /*inflight ms*/ 100, /*reservoir override*/ 0, /*domain*/ 0,
        /*gain shift*/ 0, /*integrity*/ 0, /*ckpt interval*/ 0, /*post delay*/ 0, /*retries*/ 1,
        /*force reset*/ JNI_FALSE, /*discovery*/ 0, /*capture iface*/ -1, /*capture alt*/ -1,
        /*capture ep*/ -1, /*capture max packet*/ 0, /*capture bytes per frame*/ 0, /*answering*/ 0) ? 1 : 0;
}
const char* TestHarness_GetLastError() { return g_last_error.c_str(); }
long long TestHarness_GetDiagPacketClampCount() { return g_diag_packet_clamp_count; }
long long TestHarness_GetDiagDvcClampCount() {
    std::lock_guard<std::mutex> lock(g_transport_mutex);   // the counter is written under g_transport_mutex (the worker's ApplyGain)
    return g_diag_dvc_clamp_count;
}
// The saturated samples of the most recent TestHarness_ApplyGain / TestHarness_ApplyGainAcrossPendingNorm call: those hooks bracket
// g_diag_dvc_clamp_count (save / restore, like the gain globals), so the counter itself no longer carries a harness call's clamps.
long long TestHarness_GetLastGainDvcClamped() { return g_harness_last_dvc_clamped; }
void TestHarness_SetPacketPeriodHz(int hz) { g_packet_period_hz = std::max(1, hz); }

// DIRECT: calls the real, unmodified ComputeNextIsoPacketLengthLocked() —
// the SAME sizer the worker loop calls every packet.
int TestHarness_ComputeNextIsoPacketLength() { return ComputeNextIsoPacketLengthLocked(); }

// REPLICATED for the endpoint-address/sync-type configuration only (the real
// site, InitFeedbackDrainLocked, is reached only from nativeOpenIsoOutput,
// which requires a live device fd this harness does not have); the reset and
// the sync-type gate it exercises are the SAME DIRECT call/branch production
// takes. Returns g_feedback_drain_active (0/1) after the call, proving
// on-device whether a given sync type ever activates the feedback drain —
// the ONLY path through which g_feedback_trusted can ever become true.
int TestHarness_ConfigureFeedbackDrainForSyncType(int syncType) {
    g_feedback_endpoint_address = 1;  // benign dummy — nonzero passes the endpoint-presence gate
    g_endpoint_sync_type = syncType & 0x03;
    InitFeedbackDrainLocked();
    return g_feedback_drain_active ? 1 : 0;
}

// ---- Answering mode ----------------------------------------------------------------------------------------
// DIRECT: the real QuiesceAnsweringLocked then the real TeardownFeedbackDrainLocked, on fd -1 (every ioctl fails
// harmlessly): discard, capture alt 0, then free-or-retain of each slot. The tests that include this file reach
// every other answering static (g_answering_mode, the stage, StageAnsweringSlotsLocked, ResetAnsweringStateLocked,
// ProcessAnsweringUrbLocked, ProcessReapedFeedbackUrb) directly, so no further wrapper exists.
void TestHarness_QuiesceAndTeardownAnswering() {
    if (g_capture_interface >= 0) QuiesceAnsweringLocked(-1);
    TeardownFeedbackDrainLocked(-1);
}

// DIRECT: calls the real, unmodified FillDiagnosticsArrayLocked() — the SAME
// function nativeGetDiagnosticsArray calls (the harness proof that the native side actually WRITES indices 32-34).
void TestHarness_FillDiagnosticsArray(jlong* arr, int len) {
    FillDiagnosticsArrayLocked(arr, static_cast<jsize>(len));
}

}  // extern "C"

#endif  // INTEGRITY_TEST_HARNESS_ENABLED

/** Returns wall-clock milliseconds spent in the native readiness CV wait
 *  (strictly excludes mutex-acquisition time — measured after unique_lock fires).
 *  0 = prompt handshake; ~500 = timeout ceiling. */
JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeGetLastHandshakeWaitMs(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    return static_cast<jlong>(g_last_handshake_wait_ms.load(std::memory_order_acquire));
}

}  // extern "C"
