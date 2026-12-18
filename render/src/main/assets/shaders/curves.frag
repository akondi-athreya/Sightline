#version 300 es

/*
 * curves.frag - the user's tone curve, sampled from a 256 x 1 ramp texture.
 *
 * ## This pass works in encoded space, and that is not an oversight
 *
 * Every other tonal pass in this pipeline decodes to linear first. This one does not, for the same
 * reason lut.frag does not: a tone curve is drawn by the user against the ramp they see in the editor,
 * which is a display-referred ramp. ToneCurve.kt builds its table over input values in [0, 1] that are
 * the *display* values, so sampling that table with a linear radiance would look up the wrong entry -
 * a linear 0.18 would fetch the curve's value at 0.18 instead of at middle grey's 0.46. The domain of
 * the table is the domain of the lookup, and here both are encoded.
 *
 * That keeps this pass consistent with lut.frag and with the exporter's own idea of what a tone curve
 * means. It is the one place where "decode first" would be the wrong rule.
 *
 * ## The ramp layout
 *
 * 256 x 1 RGBA, built by ToneCurve.buildLut:
 *
 *  - r, g, b: the red, green and blue curves, each a function of its own channel.
 *  - a:       the composite (master) curve, a function of the input value.
 *
 * The per-channel curves are sampled independently - that is what makes a per-channel curve work, and
 * it is why a strong red curve visibly warms the image. The composite curve is applied as a gain on
 * the pixel's luma rather than to each channel separately, because applying a master curve per channel
 * desaturates the image as it brightens, which is not what "composite" means to the user.
 *
 * Texture unit 1, LINEAR filtering: 256 nodes is one per 8-bit code, so interpolation between nodes is
 * the only thing standing between the user and banding on a smooth gradient.
 *
 * ## Neutral is a pass-through
 *
 * uAmount == 0.0 returns the input texel untouched. An identity ramp is also a pass-through by
 * construction - a linear interpolation of an identity table is exactly the input value - so the pass
 * can sit in the pipeline with an unedited curve and cost nothing but the lookup.
 *
 * uAmount is 0.0 (curve off) to 1.0 (full curve).
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform sampler2D uCurve;
uniform float uAmount;

out vec4 fragColor;

const vec3 LUMA_WEIGHTS = vec3(0.2126, 0.7152, 0.0722);

// One ramp node, at the encoded value v. The ramp is one texel tall, so y is always the centre row.
vec4 rampAt(float v) {
    return texture(uCurve, vec2(clamp(v, 0.0, 1.0), 0.5));
}

void main() {
    vec4 texel = texture(uInput, vTexCoord);
    if (uAmount == 0.0) {
        fragColor = texel;
        return;
    }

    vec3 encoded = clamp(texel.rgb, 0.0, 1.0);

    // 1. Per-channel curves: each channel is looked up on its own.
    vec3 curved = vec3(
        rampAt(encoded.r).r,
        rampAt(encoded.g).g,
        rampAt(encoded.b).b
    );

    // 2. Composite curve: applied as a gain on the luma so it does not desaturate as it brightens.
    float luminance = clamp(dot(encoded, LUMA_WEIGHTS), 0.0, 1.0);
    float curvedLuminance = rampAt(luminance).a;
    float gain = luminance > 1e-4 ? curvedLuminance / luminance : 1.0;
    curved = clamp(curved * gain, 0.0, 1.0);

    fragColor = vec4(mix(texel.rgb, curved, clamp(uAmount, 0.0, 1.0)), texel.a);
}
