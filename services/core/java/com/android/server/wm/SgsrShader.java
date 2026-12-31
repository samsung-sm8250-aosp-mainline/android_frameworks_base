/*
 * Copyright (c) 2025, Qualcomm Innovation Center, Inc. All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 */

package com.android.server.wm;

/**
 * Snapdragon Game Super Resolution 1, ported to SkSL from sgsr1_shader_mobile.frag of
 * https://github.com/SnapdragonStudios/snapdragon-gsr.
 *
 * <p>SkSL has no textureGather(), so the 12 neighbors are read one by one, and only at the edges.
 */
final class SgsrShader {
    /** Has a single uniform, the float edgeSharpness. Qualcomm suggests 1.0 to 2.0. */
    static final String SOURCE = """
            uniform shader inLayer;
            uniform float edgeSharpness;

            const half kEdgeThreshold = 8.0 / 255.0;
            const half kMaxDelta = 23.0 / 255.0;

            half2 weightY(half dx, half dy, half c, half std) {
                half x = (dx * dx + dy * dy) * 0.55 + clamp(abs(c) * std, 0.0, 1.0);
                half a = x - 4.0;
                half b = x * a - a;
                half w = b * a * a;
                return half2(w, w * c);
            }

            half4 main(float2 xy) {
                half4 color = inLayer.eval(xy);
                // One unit of the layer is one pixel of its buffer, as the window is scaled.
                float2 pos = xy - 0.5;
                float2 base = floor(pos);
                half2 pl = half2(pos - base);
                base += 0.5;

                half4 left;
                left.z = inLayer.eval(base).g;
                left.y = inLayer.eval(base + float2(0, 1)).g;
                half vote = abs(left.z - left.y) + abs(color.g - left.y) + abs(color.g - left.z);
                if (vote <= kEdgeThreshold) {
                    return color;
                }
                left.x = inLayer.eval(base + float2(-1, 1)).g;
                left.w = inLayer.eval(base + float2(-1, 0)).g;
                half4 right = half4(
                        inLayer.eval(base + float2(1, 1)).g,
                        inLayer.eval(base + float2(2, 1)).g,
                        inLayer.eval(base + float2(2, 0)).g,
                        inLayer.eval(base + float2(1, 0)).g);
                half4 upDown = half4(
                        inLayer.eval(base + float2(0, -1)).g,
                        inLayer.eval(base + float2(1, -1)).g,
                        inLayer.eval(base + float2(1, 2)).g,
                        inLayer.eval(base + float2(0, 2)).g);

                half mean = (left.y + left.z + right.x + right.w) * 0.25;
                left -= mean;
                right -= mean;
                upDown -= mean;
                half center = color.g - mean;

                half sum = dot(abs(left), half4(1)) + dot(abs(right), half4(1))
                        + dot(abs(upDown), half4(1));
                half std = 2.181818 / max(sum, 0.001);

                half2 w = weightY(pl.x, pl.y + 1.0, upDown.x, std);
                w += weightY(pl.x - 1.0, pl.y + 1.0, upDown.y, std);
                w += weightY(pl.x - 1.0, pl.y - 2.0, upDown.z, std);
                w += weightY(pl.x, pl.y - 2.0, upDown.w, std);
                w += weightY(pl.x + 1.0, pl.y - 1.0, left.x, std);
                w += weightY(pl.x, pl.y - 1.0, left.y, std);
                w += weightY(pl.x, pl.y, left.z, std);
                w += weightY(pl.x + 1.0, pl.y, left.w, std);
                w += weightY(pl.x - 1.0, pl.y - 1.0, right.x, std);
                w += weightY(pl.x - 2.0, pl.y - 1.0, right.y, std);
                w += weightY(pl.x - 2.0, pl.y, right.z, std);
                w += weightY(pl.x - 1.0, pl.y, right.w, std);

                half maxY = max(max(left.y, left.z), max(right.x, right.w));
                half minY = min(min(left.y, left.z), min(right.x, right.w));
                half finalY = clamp(half(edgeSharpness) * w.y / w.x, minY, maxY);
                half delta = clamp(finalY - center, -kMaxDelta, kMaxDelta);
                return half4(clamp(color.rgb + delta, 0.0, color.a), color.a);
            }
            """;

    private SgsrShader() {}
}
