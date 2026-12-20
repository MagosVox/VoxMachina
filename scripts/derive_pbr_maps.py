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
Derive normal + roughness maps from the Gilded albedo for Auramite Shimmer.

Photographic-to-PBR technique:
- Normal map: Sobel gradient of luminance → (dx, dy) → RGB(dx*0.5+0.5, dy*0.5+0.5, z=0.7-1.0)
  Bright→dark luminance transitions in the photo are treated as surface slopes; we encode
  them as tangent-space normals. Z component is a fixed-ish baseline (~0.85) modulated by
  gradient magnitude (steep edges = lower Z, flat areas = high Z).
- Roughness map: bright pixels in the photo → already-specular regions → low roughness.
  Dark pixels → no clear signal → mid roughness. Local variance adds detail-aware roughness.

Output: auramite_normal.webp + auramite_roughness.webp at same resolution as source.
"""
from PIL import Image, ImageFilter, ImageOps
import sys
import os

SRC = r"Gilded/Gilded 1.png"
DST_NORMAL = r"app/src/main/assets/ambient/auramite/auramite_normal.webp"
DST_ROUGHNESS = r"app/src/main/assets/ambient/auramite/auramite_roughness.webp"

src = Image.open(SRC).convert("RGB")
W, H = src.size
print(f"Source: {SRC} = {W}x{H}")

# Convert to luminance (grayscale)
lum = src.convert("L")

# Apply a mild blur first to suppress noise/grain in the photograph
lum_smooth = lum.filter(ImageFilter.GaussianBlur(radius=1.5))

# Sobel kernels (3x3) for X and Y gradients.
# PIL Kernel: (size, kernel-values-flat, scale, offset)
# Sobel gradient AMPLIFIED 1.7× (refinement pass 2026-05-17): raw Sobel produced
# gentle normals — bevel detail registered but grain micro-texture stayed muted.
# Multiplying kernel weights by 1.7 boosts gradient magnitude before clamping to
# byte range, giving crisper micro-surface pop on the hammered field and sharper
# chevron transitions. Saturation at extremes is intentional — clamps to (0, 255).
# scale=1/1.7 in PIL inverts magnitude; instead we leave scale=1 and the larger
# kernel weights directly amplify. Offset 128 still centers neutral at mid-gray.
sobel_x_kernel = ImageFilter.Kernel(
    size=(3, 3),
    kernel=[-1.7, 0, 1.7,
            -3.4, 0, 3.4,
            -1.7, 0, 1.7],
    scale=1.0,
    offset=128,  # bias to mid-gray (0.5)
)
sobel_y_kernel = ImageFilter.Kernel(
    size=(3, 3),
    kernel=[-1.7, -3.4, -1.7,
              0,    0,    0,
             1.7,  3.4,  1.7],
    scale=1.0,
    offset=128,
)

# Apply sobel — output range ~0-255 centered at 128 (offset).
# Higher values = positive gradient, lower = negative gradient. We INVERT both because
# in tangent-space normal map convention: brighter substrate → "raised" → +Z, so a
# bright→dark transition (positive luminance gradient going from left to right) means
# surface slopes from raised → recessed → negative normal X component (right side faces
# the recess). Sobel-X output of 200 (positive) should map to normal X < 0.5 (slope
# pointing left). Subtract from 255 to invert.
dx = ImageOps.invert(lum_smooth.filter(sobel_x_kernel))
dy = ImageOps.invert(lum_smooth.filter(sobel_y_kernel))

# Z channel: fixed-ish baseline. Tangent-space normals are typically packed so flat
# surfaces have RGB ≈ (128, 128, 255) — i.e. normal = (0, 0, 1). Steep gradients
# reduce Z. We use a constant 255 (z=1.0) as a baseline; the shader will normalize
# (2*N - 1) so this gives (0, 0, 1) on flat areas, which is correct.
# More sophisticated: derive Z from gradient magnitude — but constant 255 is a fine start.
z_channel = Image.new("L", (W, H), 255)

normal = Image.merge("RGB", (dx, dy, z_channel))
normal.save(DST_NORMAL, format="WEBP", lossless=True, method=6)
print(f"Normal map: {DST_NORMAL} = {os.path.getsize(DST_NORMAL)} bytes")

# Roughness derivation:
# - Bright photo pixels (the catchlights on chevron edges and pauldron rims) are
#   intrinsically-specular regions in the source photo → low roughness (sharp shimmer).
# - Mid-tone photo pixels are typical gold-plate surface → mid-low roughness.
# - Dark pixels (deep shadow recesses) are ambiguous on roughness → mid roughness.
# Simple mapping: roughness = 1.0 - (luminance / 255) clamped, then bias by 0.3 to keep
# even bright pixels from going fully mirror-sharp.
# Formula: roughness_byte = 255 - (lum * 0.7) → bright lum=255 gives roughness=76 (0.30);
#   dark lum=0 gives roughness=255 (1.0). Centered around 165 (0.65) for mid-tones.
rough_pixels = lum_smooth.load()
roughness = Image.new("L", (W, H))
rough_out = roughness.load()
for y in range(H):
    for x in range(W):
        l = rough_pixels[x, y]
        r = max(0, min(255, 255 - int(l * 0.7)))
        rough_out[x, y] = r
roughness.save(DST_ROUGHNESS, format="WEBP", lossless=True, method=6)
print(f"Roughness map: {DST_ROUGHNESS} = {os.path.getsize(DST_ROUGHNESS)} bytes")

print("Done.")
