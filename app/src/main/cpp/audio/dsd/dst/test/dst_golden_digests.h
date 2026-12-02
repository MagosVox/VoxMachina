// FROZEN golden digests of the scalar DST decoder.
// Emitted by dst_golden_tests.cpp (VOX_DST_GOLDEN_EMIT). Cut from HEAD (the committed scalar decode path) (VOX_DST_GOLDEN_HEAD),
// after `git diff --quiet HEAD` over app/src/main/cpp/audio/dsd/dst/ (excluding test/) held.
//
// Regenerate ONLY before any edit of the DST decode path begins: VOX_DST_GOLDEN_EMIT=<path> VOX_DST_GOLDEN_HEAD=<HEAD>
// vox_dst_tests --gtest_filter=DstGolden.*, then copy <path> here. REGENERATION IS FORBIDDEN once such an
// edit has begun; see dst_golden_tests.cpp.
//
// Per frame: status = DecodeStatus, observed_length = FrameDecoder::observed_frame_length(),
// input_digest = FNV-1a-64 of (n_channels, frame_length, frame bytes), output_digest = FNV-1a-64
// of the whole out[] buffer (prefilled 0xA5, plus 16 guard bytes).
#pragma once

#include <cstddef>
#include <cstdint>

namespace voxmachina::dsd::dst::golden {

struct DstGoldenEntry {
    const char* name;
    uint8_t     status;
    uint32_t    observed_length;
    uint64_t    input_digest;
    uint64_t    output_digest;
};

inline constexpr bool kDstGoldenFrozen = true;

inline constexpr DstGoldenEntry kDstGolden[] = {
    {"n1_mono_dsd64", 0u, 4704u, 0x43CA4CC8C1556334ull, 0xEBDEEE283A9E3254ull},
    {"n7_stereo_hp", 0u, 4704u, 0x4F1589A50719D070ull, 0x7E3D142C218FE551ull},
    {"n8_stereo_hp_ch0", 0u, 4704u, 0x17788DB55383760Bull, 0xC667659D173C9404ull},
    {"n9_stereo", 0u, 4704u, 0xFB747C67257809B4ull, 0x9355DF72A5B399F3ull},
    {"n20_stereo_perch", 0u, 4704u, 0x00F53F396E922663ull, 0x16438AC0945689E4ull},
    {"n127_stereo_hp", 0u, 4704u, 0x1DB2206EC760A340ull, 0x2972062ACFE24165ull},
    {"n128_stereo_dsd128", 0u, 9408u, 0xBB81FED11164FC99ull, 0x073754429FA6FCBEull},
    {"desc_n128", 0u, 4704u, 0x0C7CBC5F82069E68ull, 0xF6B6D591CE974E76ull},
    {"desc_n20", 0u, 4704u, 0xBBA56D016C8D6B7Cull, 0xCA9F97E691C4DCDDull},
    {"desc_n9", 0u, 4704u, 0xBABC56E21D3B1AAFull, 0x90CB5D8DCD28BBEEull},
    {"desc_n7", 0u, 4704u, 0x59993F948F8395D2ull, 0x41B767378E2707EDull},
    {"desc_n1", 0u, 4704u, 0x70B48293A60254F9ull, 0x5AA16FF91CF11B79ull},
    {"multiseg_aba_stereo", 0u, 4704u, 0xD80AF492C849DFBBull, 0xB4A282C428671FCBull},
    {"three_ch_shared", 0u, 4704u, 0xEC6BCEF1CC6A004Cull, 0x01C1223B5C0D6E2Eull},
    {"six_ch_two_seg", 0u, 4704u, 0x8CDF1DEC02F6C7C0ull, 0xF8542FAC12E67246ull},
    {"extremes_zero_adata", 0u, 4704u, 0x179872AD104F75FFull, 0xB7E7EF9DDAECEC35ull},
    {"extremes_sparse_adata", 0u, 4704u, 0xDFBD73B607AC0BAFull, 0x630E4723D08986D7ull},
    {"extremes_low_p_random_adata_0", 0u, 4704u, 0xB095144C3AC933C5ull, 0x778B90C3354AFE3Cull},
    {"extremes_low_p_random_adata_1", 0u, 4704u, 0x3A71CB4F309C17F0ull, 0xA17AC2EBE02D2393ull},
    {"extremes_low_p_random_adata_2", 0u, 4704u, 0x4F84BB992C5F813Aull, 0x270BB80D8600F269ull},
    {"extremes_low_p_random_adata_3", 0u, 4704u, 0xE8C2049F3598906Full, 0xD5836C04B189A347ull},
    {"extremes_random_taps_hp", 0u, 4704u, 0xEA607E2C2D71B6BFull, 0x44DC6D967834AF75ull},
    {"err_header_late_ptable", 1u, 0u, 0xF007A32D9EE52E7Bull, 0x064AF30C0980B8F5ull},
    {"good_after_late_reject", 0u, 4704u, 0x5205C60A95CF067Bull, 0x7B580BEF14476E2Dull},
    {"err_reserved_nonzero", 1u, 0u, 0xC8722F191DC6422Bull, 0x064AF30C0980B8F5ull},
    {"good_after_reserved", 0u, 4704u, 0x9C49D33CCEDD6518ull, 0x31AF1D5AE5E89618ull},
    {"uncoded_stereo_dsd64", 0u, 9408u, 0x117D854575CC3264ull, 0x9D0405CA6377C936ull},
    {"good_after_uncoded", 0u, 4704u, 0x7006CC5F0709174Eull, 0x2193363B3932EF66ull},
    {"err_length_mismatch", 2u, 9401u, 0xDE75ABBA2E582318ull, 0x3BB5ADC8A8FC1F43ull},
    {"good_after_mismatch", 0u, 4704u, 0x93685AEDCBD5467Cull, 0x43D9DBC91C9D6617ull},
    {"err_arith_leading_one", 5u, 0u, 0x83904C8A4173964Eull, 0x064AF30C0980B8F5ull},
    {"good_after_arith_reject", 0u, 4704u, 0x8B1A69BA7745D7F7ull, 0xC1E15B782A76308Full},
    {"err_header_truncated", 1u, 0u, 0x763BEB3584EF4A4Bull, 0x064AF30C0980B8F5ull},
    {"good_after_truncated", 0u, 4704u, 0xEA04DD3ECC7FCD91ull, 0x0C674291B4BDB4C3ull},
    {"uncoded_mono_dsd128", 0u, 9408u, 0x8C3EA54F92948158ull, 0x9EB8E5FDAE696925ull},
    {"n64_mono_dsd128_hp", 0u, 9408u, 0xF1C8E1B4D911724Aull, 0xE354D23A6FD10662ull},
};

inline constexpr std::size_t kDstGoldenCount = sizeof(kDstGolden) / sizeof(kDstGolden[0]);
inline constexpr uint64_t kDstGoldenAggregate = 0x5F3BB418C9B32759ull;

}  // namespace voxmachina::dsd::dst::golden
