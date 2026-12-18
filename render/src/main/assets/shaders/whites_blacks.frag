#version 300 es

/*
 * whites_blacks.frag - the two ends of the tone scale, and nothing between them.
 *
 * ## One shader, two ends, one vec2
 *
 * Whites and blacks are the same operation with opposite masks, so they are one pass with a vec2
 * strength rather than two passes that would each cost a full-screen draw and a ping-pong swap.
 * uAmount.x drives the white end, uAmount.y drives the black end.
 *
 * ## The masks only open at the extremes
 *
 * A whites slider that starts moving at middle grey is a brightness slider with a misleading name.
 * These masks are closed until 0.85 encoded and 0.15 encoded respectively, so everything between them
 * - which is most of a photograph - passes through untouched. The masks are measured on the encoded
 * value because the thresholds themselves (0.85, 0.15) are perceptual numbers the panel shows the
 * user; the change is applied in linear light because it is a change in light.
 *
 * ## Why whites multiply and blacks offset
 *
 * The white end is a gain: radiance near white is large, so multiplying it visibly moves it, and
 * negative whites recovers detail that is already at the clip point. The black end is an offset: a
 * gain on near-zero radiance does nothing (see shadows.frag), so raising blacks adds a small radiance
 * and lowering them subtracts one, clamped at zero because negative light does not exist.
 *
 * ## Neutral is a pass-through
 *
 * uAmount == vec2(0.0) returns the input texel untouched, so the effect can be disabled with no jump.
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform vec2 uAmount;

out vec4 fragColor;

const float SRGB_ENCODED_THRESHOLD = 0.04045;
const float SRGB_LINEAR_THRESHOLD = 0.0031308;

// Luma weights from IEC 61966-2-1 / Rec.709 primaries.
const vec3 LUMA_WEIGHTS = vec3(0.2126, 0.7152, 0.0722);

// The extreme ends, on the encoded value.
const float WHITE_KNEE = 0.85;
const float BLACK_KNEE = 0.15;

// Stops of gain at the white end when uAmount.x == 1.0.
const float WHITE_RANGE_STOPS = 1.0;

// Linear radiance added at the black end when uAmount.y == 1.0.
const float BLACK_OFFSET = 0.010;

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

    float encodedLuma = dot(texel.rgb, LUMA_WEIGHTS);
    float whiteMask = smoothstep(WHITE_KNEE, 1.0, encodedLuma);
    float blackMask = 1.0 - smoothstep(0.0, BLACK_KNEE, encodedLuma);

    vec3 linear = srgbToLinear(texel.rgb);
    linear *= exp2(uAmount.x * whiteMask * WHITE_RANGE_STOPS);
    linear += vec3(uAmount.y * blackMask * BLACK_OFFSET);
    linear = max(linear, vec3(0.0));

    fragColor = vec4(linearToSrgb(linear), texel.a);
}
