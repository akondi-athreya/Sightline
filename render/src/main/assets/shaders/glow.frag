#version 300 es

/*
 * glow.frag - a tight white bloom around the highlights. Halation's sibling, not its duplicate.
 *
 * ## How this differs from halation.frag
 *
 * Halation models light bouncing inside the film: wide, red, and thresholded high. Glow models light
 * scattering in the lens and in the atmosphere: tighter, white, and starting lower in the scale. Same
 * three steps - threshold the highlights, blur, screen back - with a different tint, a different
 * threshold and roughly a third of the radius, which is why the two are separate passes with separate
 * uniforms rather than one pass with a colour parameter. A user wants to dial them independently, and
 * the pipeline order puts both before grain so the grain sits on top of the bloom the way it does on
 * a real scan.
 *
 * ## Linear light, for the same reason as halation
 *
 * Averaging encoded values would give the glow a grey cast and a falloff that drops off far too fast
 * near a highlight. The taps are decoded, averaged as radiance, and the result is screened back on and
 * encoded once. See halation.frag's header for the full argument; it is not repeated here.
 *
 * ## One pass, eight taps
 *
 * Same structural constraint as halation.frag: the graph's two offscreen targets are the ping-pong
 * pair, so there is no scratch target for a separable intermediate. Eight golden-angle taps in a
 * single gather is cheaper than halation's twelve because the radius is smaller and a tight bloom
 * hides its own sampling.
 *
 * ## Neutral is a pass-through
 *
 * uAmount == 0.0 returns the input texel untouched and skips the eight fetches.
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

// White, very slightly cool. A glow that is tinted at all reads as a filter, not as scattered light.
const vec3 GLOW_TINT = vec3(1.0, 0.97, 0.94);

// Above 1.0 for the same reason as halation's gain: the gather averages eight taps and each carries
// only its excess over the threshold, so the energy has to be scaled back up. Glow sits lower than
// halation because a white bloom over a large area blows out much sooner than a red one.
const float GLOW_GAIN = 1.5;

// Eight taps on a golden-angle disc.
const vec2 TAPS[8] = vec2[8](
    vec2(0.0906, 0.2330), vec2(-0.3883, -0.1916), vec2(0.5367, -0.1562), vec2(-0.3434, 0.5653),
    vec2(-0.1459, -0.7357), vec2(0.6683, 0.4908), vec2(-0.8961, 0.0973), vec2(0.6391, -0.7273)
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

// The radiance above the threshold, in the pixel's own colour.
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
    for (int i = 0; i < 8; i++) {
        gathered += excessRadiance(texture(uInput, vTexCoord + TAPS[i] * offset).rgb);
    }
    gathered *= (1.0 / 8.0) * GLOW_TINT * GLOW_GAIN * uAmount;

    vec3 linear = clamp(srgbToLinear(texel.rgb), 0.0, 1.0);
    vec3 screened = 1.0 - (1.0 - linear) * (1.0 - clamp(gathered, 0.0, 1.0));

    fragColor = vec4(linearToSrgb(screened), texel.a);
}
