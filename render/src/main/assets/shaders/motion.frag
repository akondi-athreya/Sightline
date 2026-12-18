#version 300 es

/*
 * motion.frag - a directional smear, used sparingly, in LINEAR light.
 *
 * ## What it is
 *
 * A shutter that is open while the subject moves leaves a trail along the direction of that movement.
 * This pass fakes one: it averages the frame along a direction over a fixed length, which reads as a
 * pan blur, a light trail, or the softening that makes a still frame feel like a moment rather than an
 * instant.
 *
 * ## Why it is the last thing before the LUT, and why "sparingly" is in the name
 *
 * A smear is not a look, it is an event: it destroys detail and it is the only pass here that moves
 * information across pixels by more than a blur radius. Everything that is a matter of tone or colour
 * runs before it, so the smear spreads the *graded* image rather than a half-processed one. And it is
 * easy to overdo: past about a third of the frame's width the image stops reading as motion and starts
 * reading as a mistake.
 *
 * ## Linear light
 *
 * The taps are decoded, averaged as radiance, and the mean is mixed back in linear light. Averaging
 * encoded codes would bias the trail towards the darker end of every edge it crosses, so a smear across
 * a highlight would go grey at its midpoint instead of staying bright - the same failure as halation's
 * blur, and the reason this pipeline never blurs in encoded space.
 *
 * ## Taps
 *
 * Nine taps spread evenly over the length, including both ends. Below about eight the trail shows the
 * individual samples as stepping on a hard edge; above about twelve the cost stops being worth the
 * smoothness at the lengths this pass is used at.
 *
 * ## Neutral is a pass-through
 *
 * uAmount == 0.0 returns the input texel untouched, and a uMotionLength of 0 collapses every tap onto
 * the centre pixel, so both "off" and "zero length" are the identity.
 *
 * uMotionAngle is in radians, measured from +x in texture space; uMotionLength is the full trail length
 * in image pixels; uImageSize is the target's pixel size.
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform float uAmount;
uniform float uMotionAngle;
uniform float uMotionLength;
uniform vec2 uImageSize;

out vec4 fragColor;

const float SRGB_ENCODED_THRESHOLD = 0.04045;
const float SRGB_LINEAR_THRESHOLD = 0.0031308;

const int TAP_COUNT = 9;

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

    // A trail length in pixels turned into a UV step along the angle.
    vec2 direction = vec2(cos(uMotionAngle), sin(uMotionAngle)) * uMotionLength;
    vec2 offset = direction / max(uImageSize, vec2(1.0));

    vec3 smeared = vec3(0.0);
    for (int i = 0; i < TAP_COUNT; i++) {
        // t runs -0.5 .. 0.5 so the trail is centred on the pixel, not pushed one way.
        float t = float(i) / float(TAP_COUNT - 1) - 0.5;
        smeared += srgbToLinear(texture(uInput, vTexCoord + offset * t).rgb);
    }
    smeared *= 1.0 / float(TAP_COUNT);

    vec3 linear = srgbToLinear(texel.rgb);
    fragColor = vec4(linearToSrgb(mix(linear, smeared, clamp(uAmount, 0.0, 1.0))), texel.a);
}
