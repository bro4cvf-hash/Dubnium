// ---------------------------------------------------------------------------
// Pixel Shader helpers (matches dx12_gpu_terrain.cpp PS verbatim)
// ---------------------------------------------------------------------------
// Matches MC 26.2 terrain.fsh sampleNearest() to eliminate cutout foliage shimmer/flicker.
float4 sampleNearest(Texture2D source, SamplerState samp, float2 uv) {
    float2 texSize;
    source.GetDimensions(texSize.x, texSize.y);
    float2 pixelSize = 1.0 / max(texSize, float2(1.0, 1.0));
    float2 du = ddx(uv);
    float2 dv = ddy(uv);
    float2 invTexelScreenSize = rsqrt(max(du * du + dv * dv, float2(1e-16, 1e-16)));
    float2 uvTexelCoords = uv * texSize;
    float2 texelCenter = floor(uvTexelCoords + 0.5) - 0.5;
    float2 texelOffset = uvTexelCoords - texelCenter;
    texelOffset = saturate((texelOffset - 0.5) * (pixelSize * invTexelScreenSize) + 0.5);
    float2 snappedUv = (texelCenter + texelOffset) * pixelSize;
    return source.SampleGrad(samp, snappedUv, du, dv);
}

// Opt-in 4-tap rotated-grid supersampling (VulkanMod pattern) with Polydium
// zero-blend early-out back to sampleNearest().
float4 sampleRGSS(Texture2D source, SamplerState samp, float2 uv) {
    float2 texSize;
    source.GetDimensions(texSize.x, texSize.y);
    float2 du = ddx(uv);
    float2 dv = ddy(uv);
    float2 dTexU = du * texSize;
    float2 dTexV = dv * texSize;
    float maxDer = max(dot(dTexU, dTexU), dot(dTexV, dTexV));
    float mipLevel = 0.5 * log2(max(maxDer, 1e-8));
    float blendFactor = saturate(mipLevel);
    if (blendFactor == 0.0) {
        return sampleNearest(source, samp, uv);
    }

    static const float2 kRgssOffsets[4] = {
        float2( 0.125,  0.375),
        float2(-0.125, -0.375),
        float2( 0.375, -0.125),
        float2(-0.375,  0.125)
    };
    float4 rgss = float4(0.0, 0.0, 0.0, 0.0);
    [unroll]
    for (uint t = 0u; t < 4u; ++t) {
        float2 sampleUv = uv + kRgssOffsets[t].x * du + kRgssOffsets[t].y * dv;
        rgss += source.SampleGrad(samp, sampleUv, du, dv);
    }
    rgss *= 0.25;
    if (blendFactor >= 1.0) {
        return rgss;
    }
    float4 nearest = sampleNearest(source, samp, uv);
    return lerp(nearest, rgss, blendFactor);
}

float4 shadeTerrain(MSOut i, bool isCutout) {
    uint flags = asuint(flagsRaw);
    float4 tex = ((flags & kFlagRGSS) != 0u)
        ? sampleRGSS(gAtlas, gAtlasSampler, i.uv0)
        : sampleNearest(gAtlas, gAtlasSampler, i.uv0);
    if (isCutout && (tex.a * i.color.a) < alphaCutoff) {
        discard;
    }
    float4 lm = gLightmap.Sample(gLightmapSampler, i.uv2);
    float4 col = tex * i.color * lm;
    if ((flags & kFlagChunkFadeIn) != 0u && i.fadeFactor < 1.0) {
        col.rgb = lerp(fogColor.rgb, col.rgb, saturate(i.fadeFactor));
    }
    if (fogEnd > fogStart && fogColor.a > 0.0) {
        float f = saturate((i.viewDist - fogStart) / (fogEnd - fogStart)) * fogColor.a;
        col.rgb = lerp(col.rgb, fogColor.rgb, f);
    }
    return col;
}
