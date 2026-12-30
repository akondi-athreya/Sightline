# Sightline — project documentation

Everything known about this project, in one folder. Written 2026-12-30 from the repository
itself and from the session reports of the owner's device.

| file | what it covers |
|---|---|
| [01-product.md](01-product.md) | what Sightline is, the iPhone app it copies, the interaction contract |
| [02-architecture.md](02-architecture.md) | the 13 Gradle modules and how data flows through them |
| [03-the-loop.md](03-the-loop.md) | the coach state machine and the guidance solver, with every threshold |
| [04-aesthetic-finder.md](04-aesthetic-finder.md) | how the recommended frame is chosen |
| [05-zoom.md](05-zoom.md) | the lens ladder and the sensor's safe-zoom ceiling |
| [06-ui.md](06-ui.md) | the viewfinder: principles, layout, tokens |
| [07-editor.md](07-editor.md) | the develop screen, the GL pipeline and the export |
| [08-library-and-storage.md](08-library-and-storage.md) | shot store, thumbnails, orphan sweep |
| [09-perception.md](09-perception.md) | camera binding, analysis frames, the subject detector |
| [10-tracing-and-selftest.md](10-tracing-and-selftest.md) | the session recorder, the self-test, the report |
| [11-build-and-release.md](11-build-and-release.md) | toolchain, CI, versioning, signing, APK size |
| [12-version-history.md](12-version-history.md) | what changed in each released version |
| [13-known-issues.md](13-known-issues.md) | open defects and gaps, honestly listed |
| [14-ml-experiments.md](14-ml-experiments.md) | the four aesthetic-model attempts and what they measured |
| [15-glossary.md](15-glossary.md) | the terms this project uses |

## The one-paragraph summary

Sightline is an Android camera app that watches the live view, finds the part of it that
would make a good photograph, draws a yellow frame around that part, and guides the user
to pan until the frame reaches the centre of the screen — then zooms into it and takes
exactly one photo. It is a clone of the iPhone app *Framed – Take Aesthetic Photos*.
It is built in Kotlin with Jetpack Compose and CameraX, has 13 modules and 87 test files,
and has never been verified on hardware beyond what the owner reported from his vivo phone.

## The state in one line

The loop works end to end on the owner's phone (0.9.8: scan → frame → guide → armed →
capture). The frame's stability and the UI were fixed after that build and are in the
repository but not in a released APK.
