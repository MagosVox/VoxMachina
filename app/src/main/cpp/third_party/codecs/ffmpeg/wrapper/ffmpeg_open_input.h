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
 * The one `avformat_open_input` every wrapper open goes through (the
 * probe floor): both decode opens (OpenFromFd, OpenFromStream) and the payload walk (the payload
 * witness and the TrueHD/MLP count).
 *
 * The first attempt is exactly today's open: no format, no options, FFmpeg's default 1 MiB probe
 * window. Any file that opens today opens here, with the same window and the same result.
 *
 * It opens ONCE more, with a 4 MiB probe window, only when that open failed with AVERROR_INVALIDDATA
 * AND the AVIO still holds exactly the failed probe's own data rewound to offset 0. A failed probe
 * leaves it so (FFmpeg n7.1 `av_probe_input_buffer2` ends in `ffio_rewind_with_probe_data`, which sets
 * `pos = buf_end - buffer`: the buffer covers offsets [0, pos)); a header read that ran past that
 * buffer moves `pos` on, and is never retried. Otherwise the first error stands. The default window is
 * never raised: a larger first window would change the format chosen for weakly identified files.
 *
 * Why 4 MiB: `mlp_thd_probe` needs about 100 chained major syncs (about 0.7 s of audio); a raw TrueHD
 * stream above about 12.6 Mbit/s at its start does not fit them in 1 MiB, while 4 MiB holds about
 * 1.8 s at TrueHD's 18 Mbit/s ceiling.
 *
 * The rewind to 0 is therefore always served from memory (`avio_seek`'s in-buffer branch; the AVIO is
 * not `direct`), never by the AVIO's seek callback: the same on the fd path and on a network stream.
 * No log line.
 *
 * Contract: [*fmt_ctx] is an allocated context whose `pb` is [pb] (custom I/O, owned by the caller).
 * On success [*fmt_ctx] is open; on failure it is freed and null (as avformat_open_input leaves it),
 * and the return is the first attempt's error unless the retry ran, in which case it is the retry's.
 */

extern "C" {
#include <libavformat/avformat.h>
#include <libavutil/dict.h>
}

namespace voxmachina::ffmpeg {

/** The retry's probe window: 4 MiB. */
inline constexpr int kRetryFormatProbeSize = 4 * 1024 * 1024;

inline int OpenInputWithProbeRetry(AVFormatContext** fmt_ctx, AVIOContext* pb) {
    const int first = avformat_open_input(fmt_ctx, nullptr, nullptr, nullptr);
    if (first >= 0) return first;

    // Only "no format found", with the failed probe's data still rewound in the buffer from offset 0.
    if (first != AVERROR_INVALIDDATA) return first;
    if (pb->direct || pb->pos != pb->buf_end - pb->buffer) return first;
    if (avio_seek(pb, 0, SEEK_SET) != 0) return first;

    AVDictionary* options = nullptr;
    if (av_dict_set_int(&options, "formatprobesize", kRetryFormatProbeSize, 0) < 0) {
        av_dict_free(&options);
        return first;
    }
    AVFormatContext* retry = avformat_alloc_context();
    if (retry == nullptr) {
        av_dict_free(&options);
        return first;
    }
    retry->pb = pb;
    const int second = avformat_open_input(&retry, nullptr, nullptr, &options);
    av_dict_free(&options);
    *fmt_ctx = retry;  // open on success; null on failure (avformat_open_input freed it)
    return second;
}

}  // namespace voxmachina::ffmpeg
