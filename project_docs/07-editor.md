# The editor (develop) and the render pipeline

## The screens and files

- `feature-develop/.../DevelopScreen.kt` — the screen: tools, sliders, Done.
- `DevelopPreview.kt` — the GL surface host and the bitmap fallback.
- `PreviewPipeline.kt` — the recipe → uniforms mapping, the export policy, the controls list.
- `DevelopExport.kt` — the full-resolution tiled export.
- `gl/StandardPassFactory.kt` — the 17-pass factory.
- `gl/RenderHost.kt`, `gl/GlSurfaceHost.kt` — the EGL context and the surface.
- `render/.../export/TiledExporter.kt` — the tiled exporter.

## The pipeline

17 passes in `StandardPipeline.ORDER`, 53 uniforms. The shaders are in
`render/src/main/assets/shaders/` (grading, exposure, temperature_tint, curves, grain,
highlights, vignette, lut, fade, hsl, …).

The preview and the export use the **same** `PreviewPipeline.toUniforms(recipe, …)` — one
translation, not two.

## What was fixed

- **The preview never rendered.** Nothing implemented `ShaderPassFactory`, so every build
  fell back to the bitmap. `buildSurfaceHost` now constructs a real `StandardPassFactory`
  reading assets and fails only when a shader is missing.
- **The source hand-over was one-shot** — a dropped post froze the bitmap forever while
  sliders moved. `GlSurfaceHost` now retains the last `SourceImage` and re-posts it.
- **Nothing forwarded the surface lifecycle** — a resume killed the GL context.
  `onAttachedToWindow` / `onDetachedFromWindow` now do.
- **The recipe was mapped before the image existed** — grain, halation and glow were
  computed for a 1x1 image at scale 1.0. `installSource` now invalidates the applied recipe.
- **Five dead sliders removed** — curve, look, leak, scratches, dust moved a uniform and no
  pixel (their textures are placeholders nothing fills). They are off the screen with a
  one-line note where they were.

## The honest fallback

`DevelopPreview` reports a `DevelopRenderStatus` (`Pending` / `Live` / `Unavailable(reason)`).
On `Unavailable` the screen **removes** the slider panel and tool strip and puts one short
line in their place — not greyed out, gone.

## The export

- Runs the preview's own uniforms through a tiled full-resolution export.
- Progress 0..1, monotonic (a re-plan no longer sends the bar backwards).
- **Temp file then rename** — the original is never corrupted; a failed or cancelled export
  leaves it byte-identical.
- An identity recipe skips GL and copies the file.
- Output is a PNG (`-edited.png`) in the app's private `files/exports/`.

## Trace events (area `develop`)

`gl.device`, `gl.decision`, `gl.host.ready`, `gl.host.failed`, `gl.passes.built`,
`gl.pass_plan.invalid`, `gl.shaders.missing`, `gl.recipe_uniforms.undeclared`,
`gl.source.posted`, `gl.host.attached`, `gl.host.detached`, `gl.first_frame`, `gl.silent`,
`gl.silent.giving_up`, `gl.uniforms.rebased`, `recipe.submitted`, `recipe.unrouted`,
`gl.stalled`, `ui.controls.disabled`.

Two `recipe.submitted` lines with the same digest is the signature of the dead-slider bug;
a `gl.stalled` after a drag is the second half.

## Not yet verified

No GL has run on a device. The EGL context, program linking, the RGBA16F ping-pong targets
and the readback are compiled but never executed.
