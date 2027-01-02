# Sightline — project documentation

Everything known about this project, in one folder. Brought up to date with v1 on 2027-01-01.

| file | what it covers |
|---|---|
| [01-product.md](01-product.md) | what Sightline is, the iPhone app it copies, the interaction contract |
| [02-architecture.md](02-architecture.md) | the modules, and what happens to one camera picture and one photo |
| [03-the-loop.md](03-the-loop.md) | hold still, find, guide, lock, take one photo |
| [04-aesthetic-finder.md](04-aesthetic-finder.md) | how the recommended frame is chosen |
| [05-zoom.md](05-zoom.md) | how far the app may zoom |
| [06-ui.md](06-ui.md) | the Spotlight look |
| [07-editor.md](07-editor.md) | looks, sliders, saving |
| [08-library-and-storage.md](08-library-and-storage.md) | which files a photo has |
| [09-perception.md](09-perception.md) | camera streams, person finder, motion sensor |
| [10-tracing-and-selftest.md](10-tracing-and-selftest.md) | reports, self-test, test clips |
| [11-build-and-release.md](11-build-and-release.md) | toolchain, CI, versioning, signing, APK size |
| [12-version-history.md](12-version-history.md) | what changed in each released version |
| [13-known-issues.md](13-known-issues.md) | open defects and gaps, honestly listed |
| [14-ml-experiments.md](14-ml-experiments.md) | the four aesthetic-model attempts and what they measured |
| [15-glossary.md](15-glossary.md) | the terms this project uses |

## The one-paragraph summary

Sightline is an Android camera app. Hold the phone still and it finds the part of the view that would
make a good photo, draws a yellow box around it, and says where to move until the box is in the
middle. Then it zooms in and takes exactly one photo of that box. Everything happens on the phone.
Kotlin, Jetpack Compose, CameraX, two small on-device models; Android 9 and newer.
