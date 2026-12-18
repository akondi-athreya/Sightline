#version 300 es

/*
 * shadows.frag - a luma-masked lift or crush of the shadows, applied in LINEAR light.
 *
 * ## The same masking rule as highlights.frag
 *
 * The mask is open at black, closed at middle grey, and measured on the ENCODED value because "is
 * this a shadow?" is a question about what the user sees. The change itself is applied to the linear
 * value, because it is a change in light. Where the mask is zero the pass is the identity.
 *
 * ## Why a shadow move needs two terms
 *
 * Darkening a shadow is a multiplication: multiply a small radiance by 0.7 and it gets darker, which
 * is what the user asked for. Lifting a shadow cannot be a multiplication, because multiplying a
 * near-zero radiance by any finite number still leaves a near-zero radiance - a shadow at 0.002
 * linear lifted by a whole stop is 0.004, which is invisible. Real shadow lift raises the black point:
 * it adds a small amount of light. So the pass multiplies for the down direction and adds for the up
 * direction, and the additive term is gated by max(uAmount, 0.0) so it cannot fight the multiply.
 *
 * Both terms live in linear light. Doing either in encoded space would move mid-grey along with the
 * shadows and flatten the image's shape, which is the failure mode the mask exists to prevent.
 *
 * ## Neutral is a pass-through
 *
 * uAmount == 0.0 returns the input texel untouched, so the effect can be disabled with no jump.
 *
 * Positive uAmount lifts the shadows; negative crushes them.
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform float uAmount;

out vec4 fragColor;

const float SRGB_ENCODED_THRESHOLD = 0.04045;
const float SRGB_LINEAR_THRESHOLD = 0.0031308;

// Luma weights from IEC 61966-2-1 / Rec.709 primaries.
const vec3 LUMA_WEIGHTS = vec3(0.2126, 0.7152, 0.0722);

// Open at black, closed at middle grey, measured on the encoded value.
const float MASK_LOW = 0.0;
const float MASK_HIGH = 0.5;

// Stops of gain at uAmount == 1.0 for the darkening direction.
const float RANGE_STOPS = 0.5;

// Linear radiance added at uAmount == 1.0 with a fully open mask. 0.010 linear is about 0.10
// encoded - a visible veil on a true black, which is what a full shadow lift should look like.
const float LIFT_RADIANCE = 0.010;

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

    float encodedLuma = dot(texel.rgb, LUMA_WEIGHTS);
    float mask = 1.0 - smoothstep(MASK_LOW, MASK_HIGH, encodedLuma);

    vec3 linear = srgbToLinear(texel.rgb);
    linear *= exp2(uAmount * mask * RANGE_STOPS);
    linear += vec3(mask * max(uAmount, 0.0) * LIFT_RADIANCE);

    fragColor = vec4(linearToSrgb(linear), texel.a);
}
