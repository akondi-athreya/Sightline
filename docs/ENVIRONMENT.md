# Build environment

Two environments matter. Both must produce the same APK.

## 1. Your workstation (the normal one)

```bash
# JDK 17, Android SDK platform 36 + build-tools 36.0.0
./gradlew assembleDebug
./gradlew installDebug          # to a connected phone
./gradlew test
```

Nothing special. The repo is a standard Gradle project.

## 2. The CI / agent sandbox (Linux, 1 vCPU, 1.6 GB RAM, no device)

The sandbox has no Android Studio, no emulator and **no camera**, so it can prove
that the code compiles and that pure logic is correct — nothing else. Camera,
GPU and sensor behaviour is `BLOCKED` there by definition and must be verified on
hardware.

Setup that works (recorded so nobody rediscovers it):

| Problem | Cause | Fix |
|---|---|---|
| JVM dies with `Native memory allocation` / daemon disappears | 1.6 GB RAM | override `org.gradle.jvmargs` on the command line, or build in CI |
| JVM dies with `Native memory allocation (malloc) failed` (old note) | 1.6 GB RAM, Gradle heap too large | `-Xmx768m -XX:MaxMetaspaceSize=256m -Xss1m` in `gradle.properties`; `--no-daemon`; wrapper generated in an empty project, not this one |
| `Connection refused` fetching Gradle | Gradle's JVM ignores `HTTPS_PROXY` | proxy as system properties in `GRADLE_USER_HOME/gradle.properties`, never in the repo |
| `PKIX path building failed` on `services.gradle.org` | the JDK has no chain for that host's CDN | install the distribution directly and call that `gradle` binary; the repo's wrapper still points at `services.gradle.org` for CI |
| `Test of distribution url ... failed` | proxy blocks the wrapper's URL probe | `gradle wrapper --no-validate-url` |

Environment variables used by `tools/verify.sh`:

```bash
export JAVA_HOME=/scratch/work/toolchain/jdk17
export ANDROID_HOME=/scratch/work/toolchain/android-sdk
export GRADLE_USER_HOME=/scratch/work/.gradle-home
export SIGHTLINE_GRADLE=/scratch/work/toolchain/gradle149/bin/gradle
```

`tools/verify.sh` prefers `$SIGHTLINE_GRADLE` when set and falls back to `./gradlew`,
so the same script works in both environments.

## What can be proven where

| Check | Sandbox | Hardware |
|---|---|---|
| Compiles, lint, unit tests | ✅ | ✅ |
| Guidance solver maths | ✅ (pure Kotlin, JVM tests) | ✅ |
| Recipe JSON round-trip | ✅ | ✅ |
| Shader output (golden images) | ⚠️ needs GL context — not available | ✅ |
| Camera session, RAW, manual ISO | ❌ | ✅ |
| Preview frame rate, thermal, memory | ❌ | ✅ |
| Gesture feel, one-handed reach | ❌ | ✅ |

Testers must label a check it could not run as `BLOCKED`, never `PASS`.
