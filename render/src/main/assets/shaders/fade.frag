#version 300 es

/*
 * fade.frag - the matte black point and the slightly flattened contrast of a film print.
 *
 * ## What "fade" actually is
 *
 * A faded print has no true black and no true white. The film base and the print stock lift the
 * bottom of the scale, and the shoulder of the print curve pulls the top down, so the image sits
 * inside a narrower box than the digital original: a matte, low-contrast look. Both halves matter -
 * lifting the black point alone looks like a washed-out mistake, flattening the contrast alone looks
 * like a weak negative.
 *
 * This pass does exactly the two things that model it:
 *
 *   linear = linear * (1 - amount * CONTRAST_LOSS) + amount * LIFT
 *
 * which at amount == 1 maps 0 to LIFT and 1 to (1 - CONTRAST_LOSS) + LIFT. With the constants below
 * that is about 0.07 encoded at the bottom and 0.93 encoded at the top - a plausible print, not a
 * fog.
 *
 * ## Linear light
 *
 * The lift is a radiance added to the whole frame and the contrast loss is a gain about black, so
 * both belong in linear light: the same numbers applied to encoded codes would lift the shadows by a
 * different visible amount than they lift the highlights, and the "matte" would turn into a milky
 * shadow band with an unchanged top end. The constants are chosen in linear and the visible result is
 * whatever the sRGB curve makes of them.
 *
 * ## Neutral is a pass-through
 *
 * uAmount == 0.0 returns the input texel untouched. It is not enough for the formula to degenerate to
 * the identity - decode and encode are exact in real arithmetic but not in float - so the early
 * return is what keeps "fade off" pixel-identical to "fade never added".
 *
 * uAmount is 0.0 (no fade) to 1.0 (full print fade).
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform float uAmount;

out vec4 fragColor;

const float SRGB_ENCODED_THRESHOLD = 0.04045;
const float SRGB_LINEAR_THRESHOLD = 0.0031308;

// Radiance added to the black point at uAmount == 1.0. 0.006 linear is about 0.075 encoded: a
// clearly matte black that still reads as black on an OLED panel.
const float LIFT = 0.006;

// Fraction of contrast removed at uAmount == 1.0. Small on purpose: the pass is a look, not a
// correction, and a large value here fights the contrast pass in front of it.
const float CONTRAST_LOSS = 0.15;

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

    vec3 linear = srgbToLinear(texel.rgb);
    linear = linear * (1.0 - uAmount * CONTRAST_LOSS) + vec3(uAmount * LIFT);

    fragColor = vec4(linearToSrgb(linear), texel.a);
}
