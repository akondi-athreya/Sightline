#version 300 es

/*
 * temperature_tint.frag - a white balance, as a diagonal matrix in LINEAR light.
 *
 * ## Why white balance is a multiplication, and why it is linear
 *
 * Correcting a cast means changing how much of each primary the sensor's three channels are trusted
 * with: scale red up, scale blue down, and a daylight frame shot under tungsten stops looking orange.
 * That is a per-channel gain, so it is a multiplication, and a multiplication of light belongs in
 * linear light. Applied to encoded codes the same matrix would scale the shadows by one visible amount
 * and the highlights by another, and the neutral axis would bend instead of staying neutral - the
 * classic "the whole image goes pink, not just the cast" failure.
 *
 * ## Two axes
 *
 *  - x: temperature. Positive is warm (more red, less blue), negative is cool. One axis, opposite
 *    signs on red and blue, green untouched.
 *  - y: tint. Positive is magenta (less green), negative is green. Green moves against red and blue
 *    together, which is what a tint slider does on a camera.
 *
 * ## The honest limitation
 *
 * A diagonal matrix is the von Kries approximation: it assumes the three channels are independent, so
 * it cannot model a real chromatic adaptation (Bradford or CAT02) which rotates the primaries. For
 * the modest corrections a camera app offers - a few hundred Kelvin either way - the diagonal form is
 * visually indistinguishable and costs one multiply instead of a 3x3 with off-diagonal terms. If the
 * panel ever exposes large corrections, replace this with a Bradford matrix built on the CPU and
 * passed as a mat3; the shader body then becomes a single multiply.
 *
 * The matrix is not luminance-normalised, so a large warm shift also brightens slightly. That is
 * physically what happens when you gain red and blue against a fixed green, and normalising it would
 * make the pass fail its own neutral test at the endpoints of the slider.
 *
 * ## Neutral is a pass-through
 *
 * uAmount == vec2(0.0) returns the input texel untouched, so the effect can be disabled with no jump.
 * At exactly zero the matrix is the identity, but the early return is what makes it bit-identical.
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform vec2 uAmount;

out vec4 fragColor;

const float SRGB_ENCODED_THRESHOLD = 0.04045;
const float SRGB_LINEAR_THRESHOLD = 0.0031308;

// Per-channel gains at the ends of the sliders. 0.25 is about a quarter of a stop per channel at full
// deflection, which is the useful range before a white balance starts to look like a colour grade.
const float WARM_RED_GAIN = 0.25;
const float WARM_BLUE_GAIN = 0.25;
const float TINT_GREEN_GAIN = 0.20;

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
    if (uAmount == vec2(0.0)) {
        fragColor = texel;
        return;
    }

    float warm = uAmount.x;
    float tint = uAmount.y;

    // Column-major, as GLSL constructs a mat3: column 0 scales red, column 1 green, column 2 blue.
    mat3 whiteBalance = mat3(
        vec3(1.0 + warm * WARM_RED_GAIN, 0.0, 0.0),
        vec3(0.0, 1.0 - tint * TINT_GREEN_GAIN, 0.0),
        vec3(0.0, 0.0, 1.0 - warm * WARM_BLUE_GAIN)
    );

    // Matrix times column vector, the conventional order, so a future non-diagonal adaptation matrix
    // drops in without transposing anything.
    vec3 linear = whiteBalance * srgbToLinear(texel.rgb);

    fragColor = vec4(linearToSrgb(linear), texel.a);
}
