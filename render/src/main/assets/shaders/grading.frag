#version 300 es

/*
 * grading.frag - lift, gamma and gain over three tonal zones, with hue and saturation weighting.
 *
 * ## The three classic controls, in linear light
 *
 * A colourist's primary grade is three per-channel vectors applied to three zones of the scale:
 *
 *  - lift  (an offset)      - where the shadows sit. Added, because multiplying near-zero radiance
 *                             does nothing (the same reason shadows.frag carries an additive term).
 *  - gamma (a power)        - the shape of the middle of the curve. Applied as pow(x, 1/gamma), so
 *                             gamma > 1 brightens the midtones and gamma == 1 is the identity.
 *  - gain  (a multiplier)   - where the highlights sit. Multiplied, because near white there is
 *                             plenty of radiance for a multiply to move.
 *
 * All three act on linear radiance. Gamma in particular is meaningless on encoded codes: the sRGB
 * encode is already a power of roughly 1/2.2, so a gamma control applied after it fights the transfer
 * function instead of shaping the tone, and the user's "gamma 1.2" would brighten the shadows far more
 * than the midtones.
 *
 * ## Zones from one luma, not three passes
 *
 * The zone weights are a partition of unity built from the encoded luma: shadows open at black and
 * close at middle grey, highlights open at middle grey and close at white, and the midtone weight is
 * whatever is left over. The three weights always sum to one, so a pixel is never double-counted and
 * the grade cannot brighten a zone by grading it twice.
 *
 * ## Hue and saturation weighting
 *
 * A lift/gamma/gain vector is per-channel, so it is also a colour cast. Applying it at full strength to
 * a neutral grey turns that grey green, which is almost never what a primary grade wants. So each
 * vector is split into its achromatic part (its luma) and its chromatic remainder: the achromatic part
 * applies everywhere, and the chromatic part is scaled by the pixel's own chroma. Saturated areas get
 * the full vector - that is how you push the sky - and neutral areas get only the luminance move.
 *
 * ## Neutral is a pass-through
 *
 * uAmount == 0.0 returns the input texel untouched, and the identity grade (lift 0, gamma 1, gain 1)
 * is also a pass-through, so the pass can sit in the pipeline doing nothing visible.
 *
 * uAmount is the overall strength, 0.0 to 1.0.
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform float uAmount;

uniform vec3 uShadowLift;
uniform vec3 uShadowGamma;
uniform vec3 uShadowGain;
uniform vec3 uMidLift;
uniform vec3 uMidGamma;
uniform vec3 uMidGain;
uniform vec3 uHighLift;
uniform vec3 uHighGamma;
uniform vec3 uHighGain;

out vec4 fragColor;

const float SRGB_ENCODED_THRESHOLD = 0.04045;
const float SRGB_LINEAR_THRESHOLD = 0.0031308;

const vec3 LUMA_WEIGHTS = vec3(0.2126, 0.7152, 0.0722);

// The chroma ramp over which the chromatic part of the grade opens, on the encoded value.
const float CHROMA_LOW = 0.02;
const float CHROMA_HIGH = 0.25;

vec3 srgbToLinear(vec3 encoded) {
    vec3 low = encoded / 12.92;
    vec3 high = pow(max((encoded + 0.055) / 1.055, vec3(0.0)), vec3(2.4));
    return mix(low, high, step(vec3(SRGB_ENCODED_THRESHOLD), encoded));
}

vec3 linearToSrgb(vec3 linear) {
    vec3 safe = max(linear, vec3(0.0));
    vec3 low = safe * 12.92;
    vec3 high = 1.055 * pow(safe, vec3(1.0 / 2.4)) - 0.055;
    return mix(low, high, step(vec3(SRGB_LINEAR_THRESHOLD), safe));
}

// Keeps the vector's luminance on every pixel and scales its chromatic remainder by weight.
vec3 achromaticPlusChroma(vec3 v, float weight) {
    float mean = dot(v, LUMA_WEIGHTS);
    return vec3(mean) + (v - vec3(mean)) * weight;
}

void main() {
    vec4 texel = texture(uInput, vTexCoord);
    if (uAmount == 0.0) {
        fragColor = texel;
        return;
    }

    // Zone weights from the encoded luma. They sum to one by construction.
    float encodedLuma = dot(texel.rgb, LUMA_WEIGHTS);
    float shadowWeight = 1.0 - smoothstep(0.0, 0.5, encodedLuma);
    float highlightWeight = smoothstep(0.5, 1.0, encodedLuma);
    float midWeight = max(0.0, 1.0 - shadowWeight - highlightWeight);

    vec3 lift = shadowWeight * uShadowLift + midWeight * uMidLift + highlightWeight * uHighLift;
    vec3 gamma = shadowWeight * uShadowGamma + midWeight * uMidGamma + highlightWeight * uHighGamma;
    vec3 gain = shadowWeight * uShadowGain + midWeight * uMidGain + highlightWeight * uHighGain;

    // Hue/saturation weighting: full vector where there is colour, luminance only where there is not.
    float encodedHigh = max(max(texel.rgb.r, texel.rgb.g), texel.rgb.b);
    float encodedLow = min(min(texel.rgb.r, texel.rgb.g), texel.rgb.b);
    float chromaWeight = smoothstep(CHROMA_LOW, CHROMA_HIGH, encodedHigh - encodedLow);
    lift = achromaticPlusChroma(lift, chromaWeight);
    gamma = achromaticPlusChroma(gamma, chromaWeight);
    gain = achromaticPlusChroma(gain, chromaWeight);

    vec3 linear = srgbToLinear(texel.rgb);
    vec3 graded = linear * gain + lift;
    graded = pow(max(graded, vec3(0.0)), vec3(1.0) / max(gamma, vec3(1e-3)));

    fragColor = vec4(linearToSrgb(mix(linear, graded, clamp(uAmount, 0.0, 1.0))), texel.a);
}
