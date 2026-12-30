# Library and storage

## What is stored

- **Master** — the photo the camera wrote, in `filesDir/originals/<id>.jpg`.
- **Thumbnail** — `filesDir/originals/<master-base>.thumb.jpg`, inside the masters
  directory on purpose: `ShotStore.deleteShot` only reclaims files under it.
- **Index** — `filesDir/library`, a JSON index of `ShotEntry` rows (id, master path,
  thumbnail path, gallery URI, capturedAt, dimensions, device model, recipe JSON).
- **Gallery copy** — published through MediaStore, so the photo appears in the phone's
  gallery as well.

## The shot store

`library/src/main/kotlin/app/sightline/library/ShotStore.kt` — `load`, `addShot`,
`deleteShot`, `sweepOrphans`, quarantine on a corrupt index. It is single-threaded by
contract; the app runs all library work on one named single-thread executor
(`sightline-library`) rather than `Dispatchers.IO`, because IO is a pool.

`LibraryWiring.kt` in `:app` constructs the one app-scoped store, records every capture,
and runs the orphan sweep once at startup. That sweep is the only thing in the app that can
reclaim a master whose row is gone — before it, the app leaked a full-size JPEG per shot.

## The library screen

`feature-library/.../LibraryScreen.kt` — a 3-column grid, 3:4 cells, 12 dp radius, newest
first, tap to open in the editor, long-press to delete with confirmation.

`LibraryState` is pure: `Loading` / `Empty` / `Ready(shots)` / `Corrupt(reason, quarantinePath)`.
Loading and Empty are different facts and the screen says so. A corrupt index refuses
writes and shows the reason.

`ThumbnailCache` — LRU, 16 MiB / 96 entries. `ThumbnailPolicy` — smallest power-of-two
sample, never upscales.

## Aspect at capture

The chosen aspect (3:4, 4:5, 1:1, 9:16) is applied by cropping at capture time through
`CropGeometry`, using the JPEG's EXIF orientation (quarter turns), so a portrait shot is
never sideways. The gallery copy is made from the cropped file. If a crop fails the photo
is kept and the confirmation says *"full frame, 4:5 not applied"*.

The crop is applied **in place to the private master** — the master becomes what the user
framed.

## Permissions

Camera permission is requested once; on API 28 there is also a legacy write-permission
request for the gallery publish. A denied permission shows the panel with a retry.
