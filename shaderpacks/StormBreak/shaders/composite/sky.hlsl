// ===========================================================================
// StormBreak - sky pass (pre-storm atmosphere)
//
// Inputs: t0 = scene_color, t1 = scene_depth
// Output: fx:0 (RGBA16F)
//
// Sky pixels (depth == 0 under reverse-Z):
//   1. Dark grey storm clouds (volumetric cloud engine)
//   2. Irregular god-ray gap (large-scale FBM tears diagonal rift)
//   3. Tyndall light beam (conical volumetric light through the gap)
//   4. Warm golden sunlight at gap (punches through cloud layer, HDR)
// Ground / building pixels: cloud dapple + aerial fog
//
// Option order must match option.* order in shaders.properties.
// ===========================================================================

Texture2D<float4> SceneColor : register(t0);
Texture2D<float>  SceneDepth : register(t1);
SamplerState SceneColorSampler : register(s0);
SamplerState SceneDepthSampler : register(s1);

// [Options[0]]
#define O_BRIGHTNESS    (Options[0].x)
#define O_SATURATION    (Options[0].y)
#define O_CONTRAST      (Options[0].z)
#define O_VIGNETTE      (Options[0].w)
// [Options[1]]
#define O_CLOUD_COVER   (Options[1].x)
#define O_CLOUD_SPEED   (Options[1].y)
#define O_LIGHT_BEAM    (Options[1].z)
#define O_BEAM_SPREAD   (Options[1].w)
// [Options[2]]
#define O_SHADOW_STORM  (Options[2].x)
#define O_SUN_INTENSITY (Options[2].y)
#define O_HAZE          (Options[2].z)
#define O_EXPOSURE      (Options[2].w)
// [Options[3]]
#define O_WARMTH        (Options[3].x)
#define O_SHADOW_LIFT   (Options[3].y)
#define O_SHARPEN       (Options[3].z)
#define O_CLOUD_STEPS   (Options[3].w)
// [Options[4]]
#define O_CLOUD_SIZE    (Options[4].x)
#define O_CLOUD_AMOUNT  (Options[4].y)
#define O_CLOUD_RAIN    (Options[4].z)
#define O_CLOUD_HEIGHT  (Options[4].w)
#define O_CLOUD_THICK   (Options[5].x)

struct VSOutput
{
    float4 position : SV_POSITION;
    float2 uv : TEXCOORD0;
};

#include "../common/noise_color.hlsli"

// ---------------------------------------------------------------------------
// Aerial fog (atmospheric perspective)
// ---------------------------------------------------------------------------

static const float3 HC_ASF_BETA = float3(7.5e-5, 1.45e-4, 4.25e-4);

// Atmospheric perspective is a linear operation (scatter + absorb) that
// must run in linear space.  The sky pass works in sRGB display space, so
// we apply a *modest* sRGB-space approximation: multiply the color toward
// the fog color with a distance-dependent factor.  This keeps the whole
// chain in display space and avoids the double-gamma / purple-checker bug.
float sunUp2(float3 sunDir, float sunsetAmt)
{
    float up = smoothstep(-0.05, 0.15, sunDir.y);
    return lerp(1.0, sunsetAmt, up) * 0.25;
}

float3 hcAirFog(float3 color, float2 ndc, float depth,
                float3 sunDir, float day, float sunsetAmt)
{
    float strength = saturate(O_HAZE);
    if (strength <= 0.003) return color;

    float dist;
    if (depth <= 1e-6)
    {
        dist = 1.0; // sky: full fog effect on horizon haze only
    }
    else
    {
        float4 rel4 = mul(InvViewProj, float4(ndc, depth, 1.0));
        dist = length(rel4.xyz / max(abs(rel4.w), 1e-4));
    }

    strength *= clamp(300.0 / max(Misc.x, 96.0), 0.75, 1.75);

    float weather = saturate(1.0 - Sky.z);
    float skyLight = lerp(0.22, 1.0, day);

    // Fog color: soft horizon haze blue, mildly warmed near the sun.
    float3 sunTint = float3(1.0, 0.92, 0.78) * sunUp2(sunDir, sunsetAmt) * 0.25;
    float3 fogColor = float3(0.42, 0.52, 0.68) * skyLight + sunTint;

    float opt = saturate(dist * strength * (1.0 + 2.0 * weather));
    float f = opt * 0.35; // keep the effect gentle in sRGB space
    if (depth <= 1e-6)
    {
        // Keep the zenith clear blue; confine sky fog near the horizon.
        float horizonMask = pow(saturate(1.0 - max(ndc.y, 0.0)), 3.0);
        f *= horizonMask * 0.65;
    }

    return lerp(color, fogColor, f);
}

#include "sky_clouds.hlsli"
#include "sky_godrays.hlsli"

// ---------------------------------------------------------------------------
// Sky gradient (storm mode)
// ---------------------------------------------------------------------------

// Sky gradient result: separate zenith / horizon colors.
struct SkyGradient
{
    float3 zenith;
    float3 horizon;
};

SkyGradient stormSkyGradient(float3 rd, float3 sunDir, float day, float sunsetAmt)
{
    float3 skyTint = max(SkyColor.rgb, float3(0.08, 0.16, 0.32));
    float3 dayZenith = lerp(float3(0.12, 0.30, 0.68), skyTint * 0.75, 0.35);
    float3 dayHorizon = lerp(float3(0.46, 0.64, 0.86), skyTint * 0.95, 0.30);

    float3 zenith = lerp(float3(0.012, 0.018, 0.040), dayZenith, day);
    float3 horizonCol = lerp(float3(0.030, 0.040, 0.070), dayHorizon, day);

    float cosSun = saturate(dot(rd, sunDir));
    float glow = pow(cosSun, 12.0) * 0.08 + pow(cosSun, 64.0) * 0.18;
    float3 sunGlow = lerp(float3(1.00, 0.90, 0.72), SunsetColor.rgb * 0.95, sunsetAmt);

    // Fold the sun glow back into the horizon band so callers keep the HDR tint.
    SkyGradient result;
    result.zenith = zenith;
    result.horizon = horizonCol + sunGlow * glow * day;
    return result;
}

// ---------------------------------------------------------------------------
// Main
// ---------------------------------------------------------------------------

float4 main(VSOutput input) : SV_TARGET
{
    float2 uv = input.uv;
    float4 scene = SceneColor.SampleLevel(SceneColorSampler, uv, 0);
    float depth = SceneDepth.SampleLevel(SceneDepthSampler, uv, 0);

    int skybox = (int)round(Sky.w);
    if (skybox == 0)
    {
        return scene;
    }

    float2 ndc = float2(uv.x * 2.0 - 1.0, 1.0 - uv.y * 2.0);
    float3 sunDir = SunDirection.xyz;
    float day = saturate(SunDirection.w + 0.5);
    float sunsetAmt = saturate(1.0 - abs(day - 0.5) * 2.0);

    // =============== Sky pixels ===============
    if (depth <= 1e-6)
    {
        float4 rel4 = mul(InvViewProj, float4(ndc, 0.0, 1.0));
        float3 worldDir = rel4.xyz / max(abs(rel4.w), 1e-4);
        worldDir = normalize(worldDir);

        // 1. Sky gradient (storm grey)
        SkyGradient skyGrad = stormSkyGradient(worldDir, sunDir, day, sunsetAmt);
        float3 zenith = skyGrad.zenith;
        float3 horizonCol = skyGrad.horizon;
        float3 baseSky = lerp(zenith, horizonCol, pow(saturate(1.0 - worldDir.y), 3.0));

        // 2. Ambient atmosphere (soft sky blue-grey)
        float3 atmosphere = lerp(zenith, horizonCol, 0.65) * 0.75;

        // 3. Volumetric clouds
        float4 cloud = hcRealisticCloud(baseSky, atmosphere, zenith,
                                        worldDir, sunDir, uv);
        float3 color = cloud.rgb;
        float cloudAlpha = cloud.a;

        // 4. Sunlight through gap (HDR). Anchored to the world point where the
        // ray crosses the cloud band, so the bright shaft is fixed to terrain.
        float3 camPos = CameraPosition.xyz;
        float slabMid = HC_HEIGHT + 0.5 * HC_THICKNESS;
        float tGap = (slabMid - camPos.y) / max(abs(worldDir.y), 0.08);
        tGap = clamp(tGap, 0.0, HC_MAX_DIST);
        float3 gapPoint = camPos + worldDir * max(tGap, 400.0);
        float gap = godRayGap(gapPoint, sunDir, camPos);
        float sunUp = smoothstep(-0.05, 0.15, sunDir.y);
        // Keep the sun glow tightly focused around the sun direction so the
        // rest of the sky stays crisp blue instead of washing out beige-white.
        float sunIntensity = O_SUN_INTENSITY * sunUp;
        float cosSun = saturate(dot(worldDir, sunDir));
        float sunFocus = pow(cosSun, 8.0);

        float3 sunCore = float3(1.10, 0.95, 0.70) * sunIntensity * sunFocus;
        // Bright core at the gap, soft halo around it.
        float core = gap * gap;
        float halo = pow(gap, 4.0);
        color += sunCore * (core * 0.22 + halo * 0.35) * (0.35 + 0.65 * cloudAlpha);

        // 5. Tyndall beam
        color += godRayBeam(worldDir, sunDir, camPos);

        // 6. Aerial fog
        color = hcAirFog(color, ndc, 0.0, sunDir, day, sunsetAmt);

        // Sky branch output is in linear HDR space (physics above). Apply
        // soft Reinhard roll-off before encoding to sRGB so bright sun and
        // cloud peaks stay detailed instead of hard-clipping to white.
        color = max(color, 0.0);
        color = color / (1.0 + color);
        color = linToSrgb(color);
        return float4(color, 1.0);
    }

    // =============== Ground / building pixels ===============
    float3 color = scene.rgb;

    float4 rel4 = mul(InvViewProj, float4(ndc, depth, 1.0));
    float3 worldPos = rel4.xyz / max(abs(rel4.w), 1e-4) + CameraPosition.xyz;

    // Aerial fog
    color = hcAirFog(color, ndc, depth, sunDir, day, sunsetAmt);

    // Cloud dapple (gentle so stone blocks stay readable)
    float dapple = cloudDapple(uv, worldPos, sunDir);
    float shadowStrength = saturate(O_SHADOW_STORM);
    float3 shadowTint = lerp(float3(0.72, 0.78, 0.90), float3(0.55, 0.62, 0.76),
                             saturate(O_CLOUD_RAIN));
    color *= lerp(1.0, shadowTint, dapple * shadowStrength * 0.45);

    // Sunlight through gap projected onto ground (subtle warm tint, sRGB-intent).
    // Adding a linear-HDR value into sRGB data causes the purple checker,
    // so keep the light in display space and use multiplicative modulation
    // instead of additive HDR.
    float groundGap = godRayGap(worldPos, sunDir, CameraPosition.xyz);
    float sunUp = smoothstep(-0.05, 0.15, sunDir.y);
    float gapLight = saturate(groundGap * saturate(O_SUN_INTENSITY) * sunUp * 0.45);
    float3 warmGold = float3(1.03, 1.00, 0.94);
    color = lerp(color, color * warmGold, gapLight * (1.0 - dapple));

    return float4(color, 1.0);
}
