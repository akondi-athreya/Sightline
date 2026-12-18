#version 300 es

/*
 * hsl.frag - eight hue bands, each with a hue shift, a saturation scale and a luminance scale.
 *
 * ## Bands are labels; the changes are light
 *
 * There are two different jobs here and they are deliberately done in two different domains.
 *
 *  - Deciding which band a pixel belongs to is a question about the colour the user is looking at, so
 *    the hue angle is measured on the ENCODED value. A hue wheel computed from linear RGB would put
 *    the band boundaries in the wrong place - linear chroma is tiny for dark saturated colours, so
 *    the bands would drift as a pixel darkens.
 *  - Moving the pixel is a change in light, so the shift, the saturation scale and the luminance
 *    scale all act on the LINEAR value, and the result is encoded once at the end.
 *
 * ## Why the hue shift is a rotation about the grey axis
 *
 * There is no matrix that "rotates hue" in RGB without also doing something else. The one rotation
 * that leaves the achromatic axis alone is the Rodrigues rotation about (1, 1, 1)/sqrt(3): it moves
 * colour around the grey axis and leaves a neutral pixel exactly where it was, which is the property
 * that makes a per-band hue slider usable. It preserves r + g + b but not luminance, so the luma is
 * restored afterwards - a hue shift should move colour, not brightness.
 *
 * ## Why the bands overlap
 *
 * The weights are triangular with a half-width of BAND_WIDTH degrees, so a hue sitting between two
 * centres is shared between them and the total is normalised. Hard band edges would make a small hue
 * shift tear a gradient into stripes at the boundary, which is the single most visible way this pass
 * can fail.
 *
 * ## Neutral is a pass-through
 *
 * uAmount == 0.0 returns the input texel untouched. In addition, the whole correction is gated by the
 * pixel's chroma, so a neutral grey is never pushed off the neutral axis by a band it happens to fall
 * in numerically.
 *
 * uBands[i] is (hue shift in degrees, saturation delta, luminance in stops) for band i. Bands are
 * red, orange, yellow, green, aqua, blue, purple, magenta.
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform float uAmount;
uniform vec3 uBands[8];

out vec4 fragColor;

const float SRGB_ENCODED_THRESHOLD = 0.04045;
const float SRGB_LINEAR_THRESHOLD = 0.0031308;

const vec3 LUMA_WEIGHTS = vec3(0.2126, 0.7152, 0.0722);

// Band centres on the hue wheel, in degrees: red, orange, yellow, green, aqua, blue, purple, magenta.
const float HUE_CENTERS[8] = float[8](0.0, 30.0, 60.0, 120.0, 180.0, 240.0, 275.0, 315.0);

// Half-width of one band's weight, in degrees. Wide enough that neighbours overlap and a gradient
// stays a gradient.
const float BAND_WIDTH = 45.0;

// Chroma below this is treated as neutral and left alone. Above it the pass opens over a short ramp.
const float CHROMA_GATE = 0.06;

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

// Hue angle in degrees, 0..360, of an encoded colour. Undefined for neutrals, hence the chroma gate.
float hueDegrees(vec3 c) {
    float high = max(max(c.r, c.g), c.b);
    float low = min(min(c.r, c.g), c.b);
    float delta = high - low;
    if (delta <= 0.0) {
        return 0.0;
    }
    float sector;
    if (high == c.r) {
        sector = mod((c.g - c.b) / delta, 6.0);
    } else if (high == c.g) {
        sector = (c.b - c.r) / delta + 2.0;
    } else {
        sector = (c.r - c.g) / delta + 4.0;
    }
    return sector * 60.0;
}

// Rodrigues rotation about the grey axis (1,1,1)/sqrt(3). Leaves neutrals fixed, preserves r+g+b.
vec3 rotateAboutGrey(vec3 c, float angle) {
    const vec3 axis = vec3(0.57735026919);
    float cosine = cos(angle);
    float sine = sin(angle);
    return c * cosine + cross(axis, c) * sine + axis * dot(axis, c) * (1.0 - cosine);
}

void main() {
    vec4 texel = texture(uInput, vTexCoord);
    if (uAmount == 0.0) {
        fragColor = texel;
        return;
    }

    // Band membership, measured on the encoded value (see the header).
    float hue = hueDegrees(texel.rgb);
    float encodedHigh = max(max(texel.rgb.r, texel.rgb.g), texel.rgb.b);
    float encodedLow = min(min(texel.rgb.r, texel.rgb.g), texel.rgb.b);
    float chroma = encodedHigh - encodedLow;

    vec3 shift = vec3(0.0);
    float weightTotal = 0.0;
    for (int i = 0; i < 8; i++) {
        float distance = abs(hue - HUE_CENTERS[i]);
        distance = min(distance, 360.0 - distance);
        float weight = max(0.0, 1.0 - distance / BAND_WIDTH);
        weightTotal += weight;
        shift += uBands[i] * weight;
    }
    shift = weightTotal > 0.0 ? shift / weightTotal : vec3(0.0);

    // A pixel with no chroma has no hue to move; gate the whole correction by how much there is.
    float strength = uAmount * smoothstep(0.0, CHROMA_GATE, chroma);

    // The change itself, in linear light.
    vec3 linear = srgbToLinear(texel.rgb);
    float luminance = dot(linear, LUMA_WEIGHTS);

    vec3 rotated = rotateAboutGrey(linear, radians(shift.x) * strength);
    float rotatedLuminance = dot(rotated, LUMA_WEIGHTS);
    // Restore luma after the rotation, guarded so a black pixel cannot divide by zero.
    rotated *= luminance > 1e-5 ? luminance / max(rotatedLuminance, 1e-5) : 1.0;

    vec3 saturated = vec3(luminance) + (rotated - vec3(luminance)) * (1.0 + shift.y * strength);
    vec3 graded = saturated * exp2(shift.z * strength);

    fragColor = vec4(linearToSrgb(graded), texel.a);
}
