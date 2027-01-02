# Library and storage

| file in `filesDir/originals` | what it is |
|---|---|
| `IMG_x.jpg` | the photo as taken, never changed |
| `IMG_x.photo.jpg` | the framed part; this one is in the gallery |
| `IMG_x-edited-*.jpg` | the edited copy; also in the gallery |
| `*.thumb.jpg` | small copy for the grid, new name for each edit |

`filesDir/library` holds the index (JSON). A damaged index is never overwritten: the library says so
and the photos stay.

`ShotStore` may only be used on one thread; `AppLibrary` owns that thread and the one store, for as
long as the app runs. At start it removes files that belong to no photo and are older than a grace
period.

Deleting in the app removes the app's files. The gallery copy stays, and the screen says that.
Sending uses the phone's share sheet and gives the chosen app that one photo.

Permissions: the camera; on Android 9 also storage, for the gallery.
