# Sightline release shrink rules.
#
# Why this file is nearly empty: the libraries that need keep rules ship them inside their AARs.
# Compose, MediaPipe Tasks Vision and CameraX all publish consumer rules, and R8 applies them
# automatically, so a copy here would be a second version of the same rules that drifts from the
# artifact it describes.
#
# The app itself has no reflective entry points: nothing is parsed into Kotlin classes by name, no
# JNI method is registered against an app class, and the only platform-instantiated class is
# app.sightline.MainActivity, for which AGP emits its own keep rule from the manifest.
#
# Revisit this file when adding a library that reflects over app classes (Gson/Moshi models, Room
# entities, Hilt-generated code reached through reflection) or a JNI bridge that calls back into app
# code by name. The release build is the only build where the omission shows up, so smoke-test it on
# a device after any dependency change.
