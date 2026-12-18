#version 300 es

/*
 * grain.frag - procedural film grain, sized in IMAGE pixels.
 *
 * ## Why image pixels and not screen pixels
 *
 * The obvious implementation multiplies vTexCoord by a constant and hashes the result. That produces
 * grain whose size depends on the resolution the shader happens to run at: the preview runs at screen
 * size, the export at sensor size, so the same recipe renders coarse grain on a phone and fine grain in
 * the exported JPEG. The user then tunes grain in the preview and gets a different photograph out.
 *
 * Sizing in image pixels fixes that: the grain cell is a fixed number of pixels *of the frame*, so its
 * size relative to the subject is the same everywhere. uImageSize is the pixel size of the target being
 * rendered, and the coordinate the noise is evaluated at is vTexCoord * uImageSize. A preview rendered
 * at half resolution must pass half the export's uImageSize *and* halve uGrainSize, which is the one
 * thing the caller has to get right; it is written down here because it is the kind of bug that only
 * shows up in the exported file.
 *
 * ## Multiplicative, midtone-weighted
 *
 * Grain is a fluctuation in density, so it multiplies radiance rather than adding a value to it - that
 * is what makes it track the image instead of sitting on top like a layer of dirt. And it is weighted
 * towards the midtones because that is where film has grain: a clear negative and a fully exposed one
 * both have almost none. The weight is computed from the encoded luma because "midtones" is a
 * perceptual statement.
 *
 * ## Determinism
 *
 * uSeed selects the noise field. The same seed and the same image coordinates give the same grain on
 * the same device, which is what makes a preview and an export agree. The hash is arithmetic rather
 * than a texture lookup, so nothing needs allocating and there is no extra sampler to bind, but note
 * that floating-point hashes are not bit-identical across GPU vendors - determinism is per device, not
 * per universe. That is why grain is applied as a small perturbation and not as a visible pattern.
 *
 * ## Neutral is a pass-through
 *
 * uAmount == 0.0 returns the input texel untouched, so the effect can be disabled with no jump.
 */

precision highp float;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform float uAmount;
uniform vec2 uImageSize;
uniform float uGrainSize;
uniform float uGrainRoughness;
uniform float uSeed;

out vec4 fragColor;

const float SRGB_ENCODED_THRESHOLD = 0.04045;
const float SRGB_LINEAR_THRESHOLD = 0.0031308;

const vec3 LUMA_WEIGHTS = vec3(0.2126, 0.7152, 0.0722);

// Peak modulation at uAmount == 1.0. 0.35 is coarse enough to read as film at 100% and subtle enough
// to survive a JPEG export.
const float GRAIN_DEPTH = 0.35;

// The coarse octave's cell size relative to the fine one. Deliberately not an integer: a 2.0 ratio
// would make the two octaves align on the same lattice and read as a pattern.
const float COARSE_RATIO = 2.6;

// Cheap arithmetic hash. No sin(), no texture: both are slow or inexact on mobile tile GPUs.
float hash21(vec2 p) {
    p = fract(p * vec2(0.1031, 0.1030));
    p += dot(p, p.yx + 33.33);
    return fract((p.x + p.y) * p.x);
}

// Smooth value noise in [-1, 1], one cell per 'cellSize' image pixels.
float grainAt(vec2 pixel, float cellSize) {
    vec2 p = pixel / cellSize;
    vec2 base = floor(p);
    vec2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    float a = hash21(base + uSeed);
    float b = hash21(base + vec2(1.0, 0.0) + uSeed);
    float c = hash21(base + vec2(0.0, 1.0) + uSeed);
    float d = hash21(base + vec2(1.0, 1.0) + uSeed);
    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y) * 2.0 - 1.0;
}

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

    // Image pixels, not screen pixels: see the header.
    vec2 pixel = vTexCoord * uImageSize;
    float cellSize = max(uGrainSize, 1.0);
    float fine = grainAt(pixel, cellSize);
    float coarse = grainAt(pixel, cellSize * COARSE_RATIO);
    float noise = mix(fine, coarse, clamp(uGrainRoughness, 0.0, 1.0));

    // Midtone weight: 1 at middle grey, 0 at black and at white.
    float encodedLuma = clamp(dot(texel.rgb, LUMA_WEIGHTS), 0.0, 1.0);
    float weight = 1.0 - abs(2.0 * encodedLuma - 1.0);

    vec3 linear = srgbToLinear(texel.rgb);
    linear *= 1.0 + noise * uAmount * GRAIN_DEPTH * weight;

    fragColor = vec4(linearToSrgb(max(linear, vec3(0.0))), texel.a);
}
