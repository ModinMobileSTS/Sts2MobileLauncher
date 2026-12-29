# Android local build environment

Build scripts load machine-specific paths from the repository root `.env` file
and non-secret local options from `local.properties`:

```bash
cp .env.example .env
cp local.properties.example local.properties
# edit paths/options for your machine
```

Important variables in `.env`:

- `JAVA_HOME` — full JDK with `bin/javac`.
- `ANDROID_HOME` / `ANDROID_SDK_ROOT` — Android SDK containing platform 35.
- `DOTNET_BIN` — .NET SDK executable used for `STS2Mobile.dll`.
- `STS2_ANDROID_RUNTIME_REFERENCE_ROOT` — reference Android template directory
  containing `libs/`, `assets/dotnet_bcl/`, and `gradle/wrapper/gradle-wrapper.jar`.
- `STS2_FMOD_PLUGIN_AAR` — FMOD Android AAR; its sibling `arm64/` must contain the
  matched 2.03.06 FMOD engine and Godot bridge, or set `STS2_FMOD_ANDROID_LIBS_DIR`.
  In dual mode, `native/build-fmod.sh` prepares the preferred `local-inputs/fmod-16k/playback-io/arm64` set with safe asynchronous file cancellation. Rebuild once to upgrade; previous inputs are not overwritten. An explicit directory takes precedence.
- `STS2_CRYPTO_NATIVE_JAR` — crypto wrapper copied from the local reference.
- `STS2_ORIGINAL_V103_REFERENCE_DIR`, `STS2_ORIGINAL_V1061_REFERENCE_DIR`, `STS2_ORIGINAL_V1070_REFERENCE_DIR`, `STS2_ORIGINAL_V1071_REFERENCE_DIR`, `STS2_ORIGINAL_V1080_REFERENCE_DIR`, `STS2_ORIGINAL_V1090_REFERENCE_DIR`, `STS2_ORIGINAL_V1100_REFERENCE_DIR`, and `STS2_ORIGINAL_V1110_REFERENCE_DIR`
  (or their `*_ROOT` shortcuts) — original PC compile-gate DLL directories. The
  historical `V1090` name identifies the shared v0.109.x target and should point
  to the latest verified v0.109.1 reference; `V1100` is the historical flavor for
  the shared v0.110.x target and should point to v0.110.1; `V1110` supplies the
  existing v0.111.0 references for both the separate v0.111.1 stable/public and
  v0.111.0 beta/public-beta metadata targets. Both reuse `original-v0.111.0` and
  `STS2_TARGET_1110`; no new flavor or V1111 variable is required.

Use:

```bash
tools/android/gradle-with-s2-env.sh :compileMonoDebugJavaWithJavac
```

or source `tools/android/env-from-s2.sh` before running Android/Gradle commands.
The historical script names are kept for compatibility, but they no longer embed
machine-specific reference paths.
