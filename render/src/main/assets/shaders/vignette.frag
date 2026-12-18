#version 300 es

/*
 * vignette.frag - a radial darkening of the corners, applied in LINEAR light.
 *
 * ## Why linear
 *
 * A vignette is a falloff in light: the lens gathers less of it at the corners of the frame. Applied to
 * encoded codes the same multiplier darkens the corners unevenly - strongly where the corner is bright,
 * barely where it is already dark - and the falloff stops looking like a lens and starts looking like a
 * painted-on gradient. Multiplied into linear radiance it behaves like the real thing, and the corners
 * of a bright sky and of a dark wall darken by the same fraction of their own light.
 *
 * ## Shape
 *
 * The distance is measured from the frame centre with the x axis scaled by the aspect ratio, so the
 * falloff is round on a 16:9 frame instead of an ellipse stretched to the frame. uVignetteRoundness
 * mixes the circular norm (0) towards the square max-norm (1), which is the difference between a lens
 * vignette and a "burned edges" look.
 *
 * uVignetteMidpoint is the normalised radius at which the falloff begins: 0.0 vignettes the whole frame
 * from the centre out, 0.9 keeps the centre clean and darkens only the last tenth. It is clamped just
 * below 1.0 so the smoothstep's two edges can never coincide, which would make the falloff a hard ring.
 *
 * ## Neutral is a pass-through
 *
 * uAmount == 0.0 returns the input texel untouched. The gain is also exactly 1.0 wherever the falloff
 * is zero, so the centre of the frame is untouched even at full strength - which is what makes the
 * pass safe to leave enabled while the user drags other sliders.
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform float uAmount;
uniform vec2 uImageSize;
uniform float uVignetteMidpoint;
uniform float uVignetteRoundness;

out vec4 fragColor;

const float SRGB_ENCODED_THRESHOLD = 0.04045;
const float SRGB_LINEAR_THRESHOLD = 0.0031308;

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

    // Aspect-corrected offset from the centre, and the radius of the frame's own corner, so the
    // normalised distance reaches 1.0 at the corner whatever the frame shape.
    float aspect = uImageSize.x / max(uImageSize.y, 1.0);
    vec2 centred = (vTexCoord - vec2(0.5)) * vec2(aspect, 1.0);
    vec2 corner = vec2(0.5 * aspect, 0.5);

    float radial = length(centred) / length(corner);
    float square = max(abs(centred.x) / corner.x, abs(centred.y) / corner.y);
    float shape = mix(radial, square, clamp(uVignetteRoundness, 0.0, 1.0));

    float midpoint = clamp(uVignetteMidpoint, 0.0, 0.99);
    float falloff = smoothstep(midpoint, 1.0, shape);
    float gain = 1.0 - clamp(uAmount, 0.0, 1.0) * falloff;

    fragColor = vec4(linearToSrgb(srgbToLinear(texel.rgb) * gain), texel.a);
}
