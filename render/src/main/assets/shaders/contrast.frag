#version 300 es

/*
 * contrast.frag - contrast around a fixed pivot, applied in LINEAR light.
 *
 * ## Why linear light, again
 *
 * Contrast is "push values away from the pivot". Done on sRGB codes, the push is uneven in light:
 * a shadow two codes from black moves the same distance as a highlight two codes from white, even
 * though those two codes represent wildly different amounts of light. The visible result is a curve
 * that crushes the shadows, flattens the highlights, and shifts the whole image's colour as
 * saturation rides along with the contrast change.
 *
 * Done in linear light the same operation is a clean gain about a fixed radiance: dark things get
 * darker, bright things get brighter, in proportion to how far they are from the pivot, and a
 * contrast of 1.0 is exactly the identity.
 *
 * ## The pivot
 *
 * The pivot is 0.5 *in linear light*, as specified for this pass. Note that 0.5 linear is about
 * 0.73 encoded - noticeably brighter than 18% middle grey (0.18 linear, 0.46 encoded). That is a
 * deliberate, fixed choice for now: a fixed pivot keeps the pass reproducible and comparable between
 * preview and export. Exposing the pivot as a uniform (and defaulting it to middle grey) is a
 * one-line change when the Light panel needs it; changing the default silently would shift every
 * existing recipe's look, so it should be a recipe version bump, not a tweak.
 *
 * ## Clipping
 *
 * Radiance is non-negative, so negative linear values produced by a high contrast setting are
 * clipped to zero before encoding rather than encoded as negative codes. Values above 1.0 are kept,
 * for the same reason as in exposure.frag.
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform float uContrast;

out vec4 fragColor;

const float SRGB_ENCODED_THRESHOLD = 0.04045;
const float SRGB_LINEAR_THRESHOLD = 0.0031308;

// The pivot in linear light. See the header comment for why this value and why it is a constant.
const float CONTRAST_PIVOT = 0.5;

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
    vec3 linear = srgbToLinear(texel.rgb);
    vec3 pivoted = (linear - vec3(CONTRAST_PIVOT)) * uContrast + vec3(CONTRAST_PIVOT);
    fragColor = vec4(linearToSrgb(max(pivoted, vec3(0.0))), texel.a);
}
