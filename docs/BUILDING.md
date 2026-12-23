# Building KoperLib

The build targets Minecraft 26.3, Fabric Loader 0.19.5, Fabric API 0.161.0+26.3 and Java 25. Exact versions are in `gradle.properties`.

## Local build

Use a Java 25 toolchain and Rust/Cargo. Gradle may run on a newer JDK, but compilation targets Java 25. Machine-specific `org.gradle.java.home` paths are unnecessary.

Two optional integrations compile against other mods' jars in `libs/`. Neither is needed at runtime.

* **Create Fly** (the Minecraft 26.3 build of Create): when `libs/create-fly-26.3-6.0.9-3.jar` is missing, the build downloads that release from Modrinth's maven. `-Pcreate_fly_jar=<path>` uses another 26.3 Create Fly jar.
* **GreenMarine**: when `libs/greenmarine-api.jar` is missing (or `-Pgreenmarine_jar=<path>` is not given), the GreenMarine bridges in Kender, Kodel and Khysics are left out of the build. The jars still run; they just do not hand geometry to GreenMarine.

From the repository root:

```bash
./gradlew compileJava test
./gradlew build
```

The build compiles the native workspace in release mode and bundles the available libraries. Module jars are written to `build/libs/`. For a release, run `./gradlew buildWindows` first (Rust target `x86_64-pc-windows-gnu` plus MinGW) so the Windows libraries are bundled next to the Linux ones; then `./gradlew build releaseJars` packs them into the three release jars in `build/release/` (KoperLib Core, Fullpack APIs, Khysics). The root `koper_lib` jar is a development aggregator only, and Koperstuff is a separate developer jar. Each release jar takes its icon from `branding/icons/<jar name>.png` (192 px, a 3x nearest-neighbour copy of the 64 px pixel art in `branding/icons/64/`, which is the file to paint).

`./gradlew runClient -PdevModules=core,specific,kender,khysics,elpe` starts the dev game with only the listed modules, to check that a release jar runs without the others.

For a standalone Rust check:

```bash
cd engine
cargo build --release
```

Run the Gradle command from the repository root afterwards. On Windows a loaded native DLL can remain locked; close the game before replacing it.

## Native libraries

Each owning module bundles its own library under `native/<platform>/`:

| Module | Library stem |
|---|---|
| Kender | `koperlib_engine` |
| Fullpack | `koperlib_fullpack_engine` |
| Khysics | `koperlib_khysics_engine` |
| Elpe | `koperlib_elpe_engine` |
| Kodel | `koperlib_kodel_engine` |

Core extracts libraries to `<game directory>/.koperlib/natives/<module>/<platform>/` and loads them for their owner. Kodel has a Java sampler fallback. Lua scripting and native physics require their native libraries.

The packaging targets are Linux x86_64, Windows x86_64, macOS arm64/x86_64 and Android arm64. A build does not guarantee all five binaries are present.

| Gradle task | Target |
|---|---|
| `buildRust` | Host native libraries |
| `buildLinux` | `x86_64-unknown-linux-gnu` |
| `buildWindows` | `x86_64-pc-windows-gnu` |
| `buildMac` | `aarch64-apple-darwin` |
| `buildMacIntel` | `x86_64-apple-darwin` |
| `buildAndroid` | `aarch64-linux-android`, with Termux clang on the phone or the Android NDK (`ANDROID_NDK_HOME`, API 26) anywhere else |
| `buildAll` | Requests every cross-platform task |

Cross-compilation needs the matching Rust target (`rustup target add <triple>`) and a linker. From Linux:

* **macOS** (both): `cargo install cargo-zigbuild` and [zig](https://ziglang.org/download/) 0.13 on `PATH`. The tasks switch to `cargo zigbuild` off a Mac. No Apple SDK is needed: the libraries only link `libSystem`, and zig ad-hoc signs the arm64 build so Apple Silicon will load it.
* **Windows**: mingw (`x86_64-w64-mingw32-gcc`) if it is installed, otherwise the same zig setup. The DLLs only import system libraries (UCRT, Windows 10+).
* **Android**: the NDK, see above.

 Missing targets can be skipped by the build, so inspect bundle warnings and the actual jar contents before distributing it.

```bash
./gradlew buildAll build
```

Prebuilt libraries can be supplied separately:

```bash
./gradlew build -Pkoperlib.prebuiltNatives=/path/to/native-libraries
```

## Addon development

Modules publish independently to Maven Local:

```bash
./gradlew publishToMavenLocal
```

Use the coordinate of the module the addon actually needs, such as `com.koper.koper_lib:koperlib-fullpack:0.2.0-beta`. See [Java addons](JAVA_ADDONS.md). Kopermod currently consumes local module jars directly; build KoperLib and Koper Mana Lib before building it.

## Verification

Module tests cover codecs, graph examples, model sampling and other isolated behavior. KFX JSON examples use the real graph parser, and its Lua examples are exercised by the Rust scripting tests:

```bash
./gradlew :koperlib-effects:test
cd engine
cargo test -p koperlib-scripting
```

Koperstuff adds developer commands such as `/koperlib stress all`. Runtime tests and live shader scenes are separate checks; a successful compilation does not establish visual compatibility or release readiness.

*Claude AI used for documentation.*
