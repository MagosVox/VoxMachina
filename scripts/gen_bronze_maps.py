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

"""One-shot generator for Tarnished Bronze BRDF maps.

Input:  Ambients/Mirror.png (the substrate target, 1536x1024)
Output: app/src/main/assets/ambient/tarnished_bronze/
        - tarnished_bronze_albedo.webp      (passthrough)
        - tarnished_bronze_normal.webp      (height-from-luminance Sobel)
        - tarnished_bronze_roughness.webp   (local std-dev: patina=white, clean=black)

Not a recurring build step; delete this script after assets are validated.
"""
from pathlib import Path
import numpy as np
from PIL import Image

SRC = Path("Ambients/Mirror.png")
OUT = Path("app/src/main/assets/ambient/tarnished_bronze")
OUT.mkdir(parents=True, exist_ok=True)

img = Image.open(SRC).convert("RGB")
arr = np.asarray(img, dtype=np.float32) / 255.0
H, W = arr.shape[:2]
print(f"Loaded {SRC} ({W}x{H})")

img.save(OUT / "tarnished_bronze_albedo.webp", format="WEBP", lossless=True, method=6)
print(f"  -> tarnished_bronze_albedo.webp")

lum = 0.2126 * arr[..., 0] + 0.7152 * arr[..., 1] + 0.0722 * arr[..., 2]

# Pre-smooth luminance slightly so per-pixel noise doesn't dominate gradient.
def box_blur(a, k):
    """Box blur of odd window size k. Preserves input shape via edge padding."""
    assert k % 2 == 1, "kernel size must be odd"
    pad = k // 2
    # Pad by `pad` on each side; cumsum prepends a zero row/col for clean differences.
    ap = np.pad(a, pad, mode='edge')
    # Axis-0 (rows): integrate then take size-k differences.
    cs = np.cumsum(ap, axis=0)
    cs = np.vstack([np.zeros((1, cs.shape[1]), dtype=cs.dtype), cs])
    row = cs[k:, :] - cs[:-k, :]   # shape (H, W + 2*pad)
    # Axis-1 (cols): same trick.
    cs2 = np.cumsum(row, axis=1)
    cs2 = np.hstack([np.zeros((cs2.shape[0], 1), dtype=cs2.dtype), cs2])
    out = cs2[:, k:] - cs2[:, :-k]   # shape (H, W)
    return out / (k * k)

lum_smoothed = box_blur(lum, 3)

# Sobel-like gradients (numpy gradient is central-difference; good enough at this scale)
gy, gx = np.gradient(lum_smoothed)

# Tangent-space normal: nx = -dh/dx, ny = -dh/dy, nz = 1, then normalize.
# Strength multiplier controls visible micro-bump depth.
strength = 5.0
nx = -gx * strength * W   # scale by pixel count so visual depth is resolution-independent
ny = -gy * strength * H
nz = np.ones_like(lum)
norm = np.sqrt(nx * nx + ny * ny + nz * nz)
nx /= norm
ny /= norm
nz /= norm

# Encode to [0, 255]: (n * 0.5 + 0.5) * 255
normal_rgb = np.stack([
    (nx * 0.5 + 0.5) * 255.0,
    (ny * 0.5 + 0.5) * 255.0,
    (nz * 0.5 + 0.5) * 255.0,
], axis=-1).clip(0, 255).astype(np.uint8)
Image.fromarray(normal_rgb, mode="RGB").save(OUT / "tarnished_bronze_normal.webp", format="WEBP", lossless=True, method=6)
print(f"  -> tarnished_bronze_normal.webp")

# Patina patches have high-frequency speckle (high local variance) -> rough -> white.
# Clean brush sweeps have low local variance -> smooth -> black.
# Use box filter to compute mean and mean-of-squares, then std = sqrt(E[X^2] - E[X]^2).
WINDOW = 9   # small enough to catch patina speckle, large enough to smooth noise
mean = box_blur(lum, WINDOW)
sq_mean = box_blur(lum * lum, WINDOW)
variance = np.maximum(sq_mean - mean * mean, 0.0)
std = np.sqrt(variance)

# Normalize to [0, 1]. Clip top end to avoid one bright speckle pinning the scale.
hi = np.quantile(std, 0.98)
lo = std.min()
rough = ((std - lo) / max(hi - lo, 1e-6)).clip(0, 1)

# Bias slightly with luminance-inverse: darker patches (deep patina pits) are also rough.
rough = 0.75 * rough + 0.25 * (1.0 - lum_smoothed)
rough = rough.clip(0, 1)

# Gentle output gamma to push midtones outward (more visible differential).
rough = rough ** 0.85

rough_8bit = (rough * 255.0).astype(np.uint8)
Image.fromarray(rough_8bit, mode="L").save(OUT / "tarnished_bronze_roughness.webp", format="WEBP", lossless=True, method=6)
print(f"  -> tarnished_bronze_roughness.webp")

print("\nDone.")
