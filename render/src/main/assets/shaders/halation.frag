#version 300 es

/*
 * halation.frag - the red-orange glow that film gets around its brightest highlights, in one pass.
 *
 * ## What halation is
 *
 * Light that passes through the emulsion, reflects off the back of the film base and comes back up
 * exposes the emulsion a second time, slightly displaced and slightly out of focus. Because the red
 * layer is the one the base reflects best, the result is a soft red-orange bloom hugging bright
 * highlights. It is not a blur of the image: it is a blur of the light that exceeded the emulsion's
 * exposure range, which is why the threshold comes before the blur.
 *
 * ## Why the blur is in linear light
 *
 * Averaging sRGB-encoded values is averaging the wrong quantity - encoded codes are roughly
 * logarithmic in light, so a mean of codes is closer to a geometric mean of radiance. On a highlight
 * next to a shadow that produces a halo noticeably darker and less warm than the light actually
 * spilling there, and the bloom reads as a grey smear rather than as light. Decoding, averaging the
 * radiance, then re-encoding gives the bloom the falloff a lens would give it. This is the reason the
 * brief insists on linear for the blur passes, and it is visible at a glance on any high-contrast
 * frame.
 *
 * ## One pass, twelve taps, and the honest trade-off
 *
 * A separable two-pass blur is cheaper and smoother than this: two passes of 5 taps cost 10 fetches
 * and produce a true wide Gaussian. It is not what is here, for a structural reason: the render graph
 * has exactly two offscreen targets and they are the ping-pong pair, so a pass that needs to read its
 * own blurred intermediate would need a third target and a graph change outside this milestone's
 * scope. Instead this pass gathers twelve taps on a golden-angle disc in a single fetch-per-tap loop
 * and averages them in linear light. At the radii halation uses (tens of pixels) the disc's shape is
 * invisible because the result is tinted and screened, not resolved.
 *
 * When the graph grows a scratch-target API, split this into halation_bright.frag (threshold),
 * halation_blur.frag (separable, horizontal then vertical) and halation_composite.frag (tint and
 * screen). The uniforms below are already the ones those three would need.
 *
 * ## Screen, not add
 *
 * The halo is blended with a screen operation so it can only add light: a pixel that is already white
 * stays white instead of clipping to a colour, and a pixel in shadow gets the spill without losing
 * what was there.
 *
 * ## Neutral is a pass-through
 *
 * uAmount == 0.0 returns the input texel untouched, so the effect can be disabled with no jump. Note
 * that the twelve fetches are also skipped in that case - the early return is a real performance win,
 * not just a correctness one.
 *
 * uThreshold is on linear luma (0..1); uRadius is in image pixels; uImageSize is the target's pixel
 * size, needed to turn a radius in pixels into a UV offset.
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform float uAmount;
uniform float uThreshold;
uniform float uRadius;
uniform vec2 uImageSize;

out vec4 fragColor;

const float SRGB_ENCODED_THRESHOLD = 0.04045;
const float SRGB_LINEAR_THRESHOLD = 0.0031308;

const vec3 LUMA_WEIGHTS = vec3(0.2126, 0.7152, 0.0722);

// The tint of the bloom. Red-orange, roughly the response of a film base's anti-halation layer.
const vec3 HALATION_TINT = vec3(1.0, 0.32, 0.10);

// How much of the gathered light is put back. Above 1.0 on purpose: the gather averages twelve taps
// of which only the few that land on a highlight carry any energy, and each of those contributes only
// its excess over the threshold (a pure white pixel contributes a quarter of its radiance at the
// default threshold). Without this factor a full-strength halation would be a faint tint rather than
// the bloom the effect is named for.
const float HALATION_GAIN = 2.0;

// Twelve taps on a golden-angle disc: evenly spread, no per-pixel trigonometry, no visible lattice.
const vec2 TAPS[12] = vec2[12](
    vec2(0.0740, 0.1903), vec2(-0.3171, -0.1564), vec2(0.4382, -0.1276), vec2(-0.2804, 0.4616),
    vec2(-0.1191, -0.6007), vec2(0.5457, 0.4007), vec2(-0.7317, 0.0795), vec2(0.5219, -0.5939),
    vec2(0.0174, 0.8414), vec2(-0.6145, -0.6435), vec2(0.9333, 0.0625), vec2(-0.7644, 0.6116)
);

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

// The part of a pixel's radiance that exceeded the threshold, keeping its colour. A pixel below the
// threshold contributes nothing, which is what stops the pass from blooming the whole image.
vec3 excessRadiance(vec3 encoded) {
    vec3 linear = srgbToLinear(encoded);
    float luminance = dot(linear, LUMA_WEIGHTS);
    float above = max(luminance - uThreshold, 0.0);
    return linear * (above / max(luminance, 1e-4));
}

void main() {
    vec4 texel = texture(uInput, vTexCoord);
    if (uAmount == 0.0) {
        fragColor = texel;
        return;
    }

    vec2 offset = vec2(uRadius / max(uImageSize.x, 1.0), uRadius / max(uImageSize.y, 1.0));
    vec3 gathered = vec3(0.0);
    for (int i = 0; i < 12; i++) {
        gathered += excessRadiance(texture(uInput, vTexCoord + TAPS[i] * offset).rgb);
    }
    gathered *= (1.0 / 12.0) * HALATION_TINT * HALATION_GAIN * uAmount;

    // Screen blend in linear light: the halo adds light and can never subtract any.
    vec3 linear = clamp(srgbToLinear(texel.rgb), 0.0, 1.0);
    vec3 screened = 1.0 - (1.0 - linear) * (1.0 - clamp(gathered, 0.0, 1.0));

    fragColor = vec4(linearToSrgb(screened), texel.a);
}
