#version 300 es

/*
 * fullscreen.vert - the vertex stage every pass in the render graph shares.
 *
 * It exists to do two things and nothing else: pass the interpolated texture coordinate through to
 * the fragment stage, and place the incoming geometry in clip space.
 *
 * The geometry is a single oversized triangle (see FullscreenQuad.kt), whose vertices sit at
 * (-1,-1), (3,-1) and (-1,3). Only the part inside the clip volume survives, and the texture
 * coordinates that survive run 0..1 across exactly the visible viewport - so the fragment stage can
 * sample with vTexCoord and never needs to know the viewport size.
 *
 * Attribute locations are declared with layout() *and* bound explicitly with glBindAttribLocation
 * before linking (FullscreenQuad.attributeBindings). Both agree, so a shader edit that drops the
 * qualifier still binds to the VBO layout instead of silently reading zeros.
 *
 * No precision statement: in a GLSL ES 3.00 vertex shader, float already defaults to highp.
 */

layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;

out vec2 vTexCoord;

void main() {
    vTexCoord = aTexCoord;
    gl_Position = vec4(aPosition, 0.0, 1.0);
}
