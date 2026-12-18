#version 300 es

/*
 * lut.frag - a 3D colour lookup table sampled from a 2D atlas, with tetrahedral interpolation.
 *
 * ## Matching LutInterpolator.kt exactly
 *
 * The preview on the GPU and the JVM-side validation path (LutInterpolator.sampleTetrahedral) must
 * agree, or a look that validates on the host renders differently on screen. So this file is a
 * deliberate line-for-line translation of that Kotlin: the same cell-and-fraction decomposition, the
 * same six-way axis ranking, the same four barycentric weights, the same clamping of out-of-domain
 * input to the edge of the cube. If you change one, change the other.
 *
 * Tetrahedral rather than trilinear because trilinear blends along the cell diagonal, which pulls
 * saturated colours towards grey and darkens the neutral axis - visible as muddy shadows in a look
 * with strong saturation. Tetrahedral keeps greys neutral.
 *
 * ## Why the LUT is sampled in display-referred (sRGB-encoded) space
 *
 * Exposure and contrast decode sRGB before doing their maths; this pass deliberately does not. A
 * `.cube` look is authored against the values a monitor shows, not against scene radiance - every
 * shipped film-look LUT is built that way, and sampling one with linear values produces an image that
 * is wrong everywhere. So the LUT pass is the one place in the graph where the encoded value *is* the
 * input value. That is not an oversight, it is what a LUT is.
 *
 * ## The atlas layout
 *
 * A 3D texture would be the obvious home, but tetrahedral interpolation here is done by hand with
 * texelFetch, so hardware filtering buys nothing and a 2D atlas is portable everywhere. The atlas is
 * N tiles of N x N, laid out horizontally: tile b (blue index) occupies columns b*N .. b*N+N-1, and
 * inside a tile x is the red index and y is the green index. Texel (b*N + r, g) is node (r, g, b),
 * which is the `.cube` file order that CubeLut stores. LutAtlas.kt builds exactly this.
 *
 * RGBA32F with NEAREST sampling: 32-bit float textures are not guaranteed to be filterable in GLES
 * 3.0 (that needs OES_texture_float_linear), but texelFetch does not filter, so nearest plus
 * texelFetch is both portable and exact - and 32-bit storage avoids the ~1e-3 quantisation of a
 * half-float node near white, which shows as a step in a smooth gradient.
 */

precision highp float;
precision highp int;

in vec2 vTexCoord;

uniform sampler2D uInput;
uniform sampler2D uLut;
uniform int uLutSize;
uniform float uStrength;
uniform vec3 uDomainMin;
uniform vec3 uDomainMax;

out vec4 fragColor;

// Reads one lattice node out of the atlas. node is (r, g, b) in 0..uLutSize-1.
vec3 lutNode(ivec3 node) {
    int column = node.z * uLutSize + node.x;
    return texelFetch(uLut, ivec2(column, node.y), 0).rgb;
}

// One lattice step along an axis, as a node offset. Axis order matches LutInterpolator: 0=r, 1=g, 2=b.
ivec3 axisStep(int axis) {
    if (axis == 0) {
        return ivec3(1, 0, 0);
    }
    if (axis == 1) {
        return ivec3(0, 1, 0);
    }
    return ivec3(0, 0, 1);
}

void main() {
    vec4 texel = texture(uInput, vTexCoord);

    // 1. Domain mapping, clamped to the cube exactly as the JVM side does. Values outside the domain
    //    (the engine feeds unbounded scene values) sample the nearest node instead of dropping a frame.
    vec3 normalised = (texel.rgb - uDomainMin) / (uDomainMax - uDomainMin);
    vec3 lattice = clamp(normalised, 0.0, 1.0) * float(uLutSize - 1);

    // 2. Cell and fraction. The base corner is clamped to size-2 so that the three corners reached by
    //    stepping one axis at a time stay inside the table: each axis is stepped at most once, so the
    //    furthest corner is base + (1,1,1) = size-1. texelFetch out of range is undefined, not
    //    clamped, so this bound is load-bearing.
    vec3 base = min(floor(lattice), vec3(float(uLutSize - 2)));
    vec3 fraction = lattice - base;
    ivec3 corner0 = ivec3(base);

    // 3. Rank the axes by how far the sample moved along each. The tetrahedron containing the sample
    //    is identified entirely by this ranking.
    int axis1;
    int axis2;
    int axis3;
    if (fraction.r > fraction.g) {
        if (fraction.g > fraction.b) {
            axis1 = 0;
            axis2 = 1;
            axis3 = 2;
        } else if (fraction.r > fraction.b) {
            axis1 = 0;
            axis2 = 2;
            axis3 = 1;
        } else {
            axis1 = 2;
            axis2 = 0;
            axis3 = 1;
        }
    } else {
        if (fraction.b > fraction.g) {
            axis1 = 2;
            axis2 = 1;
            axis3 = 0;
        } else if (fraction.b > fraction.r) {
            axis1 = 1;
            axis2 = 2;
            axis3 = 0;
        } else {
            axis1 = 1;
            axis2 = 0;
            axis3 = 2;
        }
    }

    // 4. Walking one axis at a time from the base corner visits exactly the four corners of the
    //    selected tetrahedron, so the corner offsets are cumulative axis strides.
    ivec3 corner1 = corner0 + axisStep(axis1);
    ivec3 corner2 = corner1 + axisStep(axis2);
    ivec3 corner3 = corner2 + axisStep(axis3);

    // 5. Barycentric weights: the base corner keeps whatever the leading axis did not take, and each
    //    further corner takes the drop between two successive axis offsets.
    float weight0 = 1.0 - fraction[axis1];
    float weight1 = fraction[axis1] - fraction[axis2];
    float weight2 = fraction[axis2] - fraction[axis3];
    float weight3 = fraction[axis3];

    vec3 looked = weight0 * lutNode(corner0)
        + weight1 * lutNode(corner1)
        + weight2 * lutNode(corner2)
        + weight3 * lutNode(corner3);

    // A look may legitimately push values slightly outside [0, 1]; the graph's buffers are
    // display-referred, so clamp once here rather than letting the next pass' sRGB decode see a value
    // it cannot invert.
    looked = clamp(looked, 0.0, 1.0);

    // 6. Strength mixes from the untouched input to the full look. A mix, not a scaled LUT: "50%
    //    N1600" has to be halfway between the original colour and the looked colour, and a look is not
    //    linear in its own parameters.
    fragColor = vec4(mix(texel.rgb, looked, clamp(uStrength, 0.0, 1.0)), texel.a);
}
