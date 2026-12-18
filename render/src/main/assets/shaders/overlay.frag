#version 300 es

/*
 * overlay.frag - light leaks, scratches and dust, as one compositing pass driven by a uniform.
 *
 * ## One shader, three artefacts
 *
 * A light leak, a scratch and a speck of dust are the same operation with different artwork: composite
 * a texture over the frame with a blend mode, at an opacity, with a scale and an offset. The difference
 * between them is which texture the caller binds and which mode it selects, so the difference belongs in
 * data, not in three near-identical shaders that would drift apart. The overlay artwork is authored once
 * per artefact and uploaded as an ordinary RGBA texture on unit 1.
 *
 * ## Blend modes
 *
 *  - 0 SCREEN: the default. A leak is light spilling across the frame, and screen can only add light, so
 *    a leak over a white sky stays white instead of clipping to a colour.
 *  - 1 ADD: for a hot leak that should blow out. Additive is what a real leak does physically; screen is
 *    the same thing with the clipping already handled.
 *  - 2 MULTIPLY: for dirt and scratches, which remove light rather than add it - a scratch is a place
 *    where the negative is thin, and a dust speck is something opaque in the way.
 *
 * ## Why the blend happens in linear light
 *
 * Screen and add are sums of radiance, so they only mean what they should in linear light; a screen in
 * encoded space produces a leak whose falloff is visibly wrong in the dark and whose colour shifts as it
 * gets brighter. Multiply is the transmittance of a filter, which is also a linear-light quantity. So the
 * base and the overlay are both decoded, blended, and encoded once. The overlay texture is authored in
 * sRGB like every other image asset, so it is decoded with the same piecewise curve as everything else.
 *
 * ## UV mapping
 *
 * uScale scales the overlay about the frame centre (1.0 fits the frame exactly) and uOffset pans it in
 * frame-normalised units. Both exist so one leak texture can serve several placements without new art.
 * Sampling outside [0, 1] is left to the texture's wrap mode, which the overlay resource sets: CLAMP for
 * dust, REPEAT for a leak that should tile across a wide frame.
 *
 * ## Neutral is a pass-through
 *
 * uAmount == 0.0 returns the input texel untouched, and the overlay's own alpha multiplies into the mix,
 * so a fully transparent texel is also a pass-through.
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform sampler2D uOverlay;
uniform float uAmount;
uniform int uBlendMode;
uniform float uScale;
uniform vec2 uOffset;

out vec4 fragColor;

const float SRGB_ENCODED_THRESHOLD = 0.04045;
const float SRGB_LINEAR_THRESHOLD = 0.0031308;

// Blend mode values, mirrored by OverlayBlend in Kotlin. Kept as literals here rather than as #defines
// injected from the JVM so the shader stays a self-contained asset.
const int BLEND_SCREEN = 0;
const int BLEND_ADD = 1;
const int BLEND_MULTIPLY = 2;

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

void main() {
    vec4 texel = texture(uInput, vTexCoord);
    if (uAmount == 0.0) {
        fragColor = texel;
        return;
    }

    // Scale about the centre, then pan. Guarded so a zero scale cannot produce a division by zero.
    vec2 uv = (vTexCoord - vec2(0.5)) / max(uScale, 1e-3) + vec2(0.5) + uOffset;
    vec4 layer = texture(uOverlay, uv);

    vec3 base = srgbToLinear(texel.rgb);
    vec3 source = srgbToLinear(layer.rgb);

    vec3 blended;
    if (uBlendMode == BLEND_ADD) {
        blended = base + source;
    } else if (uBlendMode == BLEND_MULTIPLY) {
        blended = base * source;
    } else {
        blended = 1.0 - (1.0 - clamp(base, 0.0, 1.0)) * (1.0 - clamp(source, 0.0, 1.0));
    }

    float mixAmount = clamp(uAmount, 0.0, 1.0) * layer.a;
    fragColor = vec4(linearToSrgb(mix(base, blended, mixAmount)), texel.a);
}
