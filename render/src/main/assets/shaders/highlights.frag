#version 300 es

/*
 * highlights.frag - a luma-masked roll of the highlights, applied in LINEAR light.
 *
 * ## Masked, not a curve
 *
 * A global curve that "does something to the highlights" also does something to every other tone,
 * because a curve is a function of the whole range. What the user means by the highlights slider is
 * narrower: move the bright end, leave middle grey and the shadows exactly where they are. So the
 * change here is a gain multiplied by a mask that is zero below middle grey and one at white. At the
 * mask's zero the gain is exp2(0) = 1, so midtones are untouched by construction rather than by
 * tuning.
 *
 * ## Where the mask is measured, and where the change is applied
 *
 * These are two different questions and they get two different domains, on purpose:
 *
 *  - "Is this pixel a highlight?" is a perceptual question. It is asked of the ENCODED value, because
 *    that is the value the user is looking at; a linear value of 0.5 is nearly white on screen and
 *    would make a nonsense mask boundary.
 *  - "How much brighter should it be?" is a light question. It is applied to the LINEAR value, because
 *    multiplying encoded codes by a gain brightens shadows hugely and highlights barely - the exact
 *    mistake exposure.frag's header describes.
 *
 * ## Neutral is a pass-through
 *
 * uAmount == 0.0 returns the input texel untouched, without even a decode/encode round trip. The
 * round trip is exact in real arithmetic but not in float, so an early return is what makes "effect
 * off" bit-identical to "effect never added" - no visible step when a user disables it, and no
 * accumulating drift across the seventeen passes of the pipeline.
 *
 * Positive uAmount brightens the highlights (up to +1 stop at 1.0); negative recovers them.
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform float uAmount;

out vec4 fragColor;

const float SRGB_ENCODED_THRESHOLD = 0.04045;
const float SRGB_LINEAR_THRESHOLD = 0.0031308;

// Luma weights from IEC 61966-2-1 / Rec.709 primaries, shared by every pass in this pipeline.
const vec3 LUMA_WEIGHTS = vec3(0.2126, 0.7152, 0.0722);

// The mask is closed at middle grey and fully open at white, measured on the encoded value.
const float MASK_LOW = 0.5;
const float MASK_HIGH = 1.0;

// Stops of gain at uAmount == 1.0. One stop is a strong move that still leaves the top end shape.
const float RANGE_STOPS = 1.0;

// Encoded (display-referred) to linear (scene-referred).
vec3 srgbToLinear(vec3 encoded) {
    vec3 low = encoded / 12.92;
    vec3 high = pow(max((encoded + 0.055) / 1.055, vec3(0.0)), vec3(2.4));
    return mix(low, high, step(vec3(SRGB_ENCODED_THRESHOLD), encoded));
}

// Linear back to encoded. Values above 1.0 are allowed and stay above 1.0, as in exposure.frag.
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

    float encodedLuma = dot(texel.rgb, LUMA_WEIGHTS);
    float mask = smoothstep(MASK_LOW, MASK_HIGH, encodedLuma);

    vec3 linear = srgbToLinear(texel.rgb);
    linear *= exp2(uAmount * mask * RANGE_STOPS);

    fragColor = vec4(linearToSrgb(linear), texel.a);
}
