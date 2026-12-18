#version 300 es

/*
 * exposure.frag - exposure in stops, applied in LINEAR light.
 *
 * ## Why this shader is the proof that the colour pipeline is right
 *
 * An sRGB-encoded pixel is not proportional to the light that produced it. Its bottom 10% of codes
 * covers about 1% of the scene's light, and its top 25% covers half of it. So multiplying an
 * *encoded* value by 2 does not double the light: it doubles the code, which brightens the shadows
 * hugely and the highlights barely, and everything above about 0.73 clips to white while the midtones
 * have not moved as much as the user asked for. That is the "highlights blow out" look of a naive
 * filter. The same mistake in reverse makes a -1 stop exposure look like a fade rather than a darker
 * photograph.
 *
 * The fix is the one every serious pipeline uses: decode to linear (where a value is proportional to
 * light), do the arithmetic there, then re-encode for storage. Multiplying by 2^stops in linear space
 * doubles every pixel's radiance, which is what a camera stop actually means.
 *
 * The decode and encode below are the piecewise sRGB transfer function from IEC 61966-2-1, not the
 * 2.2 power approximation: the linear segment near black is what keeps shadows from crushing, and it
 * is also what makes encode(decode(x)) == x exactly, which matters because every pass in this graph
 * hands the next one an encoded value.
 *
 * ## No clamp on output, on purpose
 *
 * A highlight pushed above 1.0 is carried out as an encoded value above 1.0 rather than clipped.
 * Decoding it again in the next pass recovers the original linear value exactly (the formulas extend
 * smoothly past 1.0), so nothing is lost between passes - the 16F intermediate targets can hold it.
 * Clipping happens once, at the end of the chain, in the exporter. Clipping here would throw away
 * exactly the specular detail a highlight-roll-off pass exists to recover.
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform float uExposureStops;

out vec4 fragColor;

// sRGB transfer function break points, from IEC 61966-2-1.
const float SRGB_ENCODED_THRESHOLD = 0.04045;
const float SRGB_LINEAR_THRESHOLD = 0.0031308;

// Encoded (display-referred) to linear (scene-referred).
vec3 srgbToLinear(vec3 encoded) {
    vec3 low = encoded / 12.92;
    vec3 high = pow(max((encoded + 0.055) / 1.055, vec3(0.0)), vec3(2.4));
    return mix(low, high, step(vec3(SRGB_ENCODED_THRESHOLD), encoded));
}

// Linear (scene-referred) back to encoded. Values above 1.0 are allowed and stay above 1.0.
vec3 linearToSrgb(vec3 linear) {
    vec3 safe = max(linear, vec3(0.0));
    vec3 low = safe * 12.92;
    vec3 high = 1.055 * pow(safe, vec3(1.0 / 2.4)) - 0.055;
    return mix(low, high, step(vec3(SRGB_LINEAR_THRESHOLD), safe));
}

void main() {
    vec4 texel = texture(uInput, vTexCoord);
    vec3 linear = srgbToLinear(texel.rgb);
    linear *= exp2(uExposureStops);
    fragColor = vec4(linearToSrgb(linear), texel.a);
}
