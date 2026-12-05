# Oplus BootPressure Unlock

An LSPosed module that removes the **BootPressure** startup delay ColorOS applies to apps on its
auto-start list.

**English** | [简体中文](README.zh-CN.md)

During `BOOT_COMPLETED`, ColorOS 17 throttles non-core third-party apps with a "boot pressure"
mechanism:

1. `OplusRateLimitClassfier#getClassfierLevel` classifies a non-core third-party package as
   **level 5 (always restrict)**;
2. `OplusBootPressureHolder#delayStartProcessForBroadcast` therefore returns `true`, putting the
   receiver into the defer queue (`DEFER_BY_OPLUS SUB_REASON: PRESSURE` in
   `dumpsys activity broadcasts`);
3. The queue then releases one receiver roughly every 5 seconds (`quota=10/60s`), pushing those
   apps to **4–5 minutes** after boot.

The module hooks only step 2: when the process is in ColorOS' own "system-side auto-start list",
the hook returns `false` (no delay); every other app keeps the stock behavior.

## How it decides

```java
OplusAppStartupConfig#isInAutoStartUserList(String)   // backed by mAutoStartUserList
```

- in the list → return `false` (skip the delay);
- otherwise → `chain.proceed()`, stock ColorOS scheduling.

The list is the "system allows auto-start" set (23 packages in our measurements), a superset of the
user-visible switches (6 packages). Apps in the superset that are switched off almost never start
at boot anyway, so the practical impact is small — the ones that do start simply start earlier.

## Cross-version adaptation (DexKit + built-in scanner)

Since 2.0 the target classes/methods are resolved at runtime instead of being hard-coded, so a ROM
update that moves or renames them does not silently break the module:

1. **Known names** — reflection on `com.android.server.am.OplusBootPressureHolder` /
   `OplusAppStartupConfig` (fast path, no dex parsing at all);
2. **DexKit** — searches the ColorOS framework jars by method name, by the `BootPressure` class
   name, or by structural signature (boolean return, 5–9 params, a `String` param, two overloads
   with the same name);
3. **Built-in scanner** — a pure-Java DEX parser enabled when DexKit's native library cannot be
   loaded (for example if LSPosed does not expose the module's `lib/` directory to
   `system_server`); it uses the same three-tier heuristics without any JNI.

Every candidate is then validated by reflection (class loadable, method returns `boolean` and has a
`String` parameter, auto-start list class has a `(String)Z` method). If all tiers fail, the module
logs `no hook target resolved` and stays **inactive** — it never falls back to a global bypass.

Log lines to look for (LSPosed log, filter `OplusBPUnlock`):

```
resolved by legacy names: TargetSpec{com.android.server.am.OplusBootPressureHolder#delayStartProcessForBroadcast, ...}
resolved by dexkit:oplus-services.jar: TargetSpec{...}
resolved by scanner:oplus-services.jar: TargetSpec{...}
dexkit: libdexkit.so unavailable, fall back to built-in scanner
```

## Compatibility

| Item | Requirement |
|---|---|
| ROM | ColorOS 17 (incl. OnePlus); verified on `PLQ110_17.0.1.200(CN01)` / Android 17 |
| Framework | LSPosed ≥ 1.9 / 2.x (libxposed API 101+) |
| Install | install the APK, then enable the scope in LSPosed |
| Build | Windows, PowerShell 7, JDK 17+, Android SDK (no Gradle) |
| ABIs | `arm64-v8a`, `armeabi-v7a` (only used by the bundled DexKit) |

On non-ColorOS devices the module is a no-op: when the classes are missing it logs
`no hook target resolved` and stays inactive, without affecting boot.

## Build

```powershell
pwsh -NoProfile -File .\build.ps1 -Clean
```

No Gradle / Android Studio: the script drives the SDK toolchain directly —
`javac` → `d8` → `aapt2` → append `classes*.dex`, `META-INF/xposed/*` and
`lib/<abi>/libdexkit.so` (stored, 16 KB aligned) → `zipalign` → `apksigner`.

Requirements:

- JDK 17+ (`javac` / `jar` / `keytool` on PATH);
- Android SDK with `build-tools` (`aapt2` / `d8` / `zipalign` / `apksigner`) and any
  `platforms\android-XX\android.jar`. Searched via `ANDROID_HOME` → `ANDROID_SDK_ROOT` →
  `%LOCALAPPDATA%\Android\Sdk`, or pass `-Sdk <path>`;
- compile/runtime dependencies, downloaded automatically from Maven Central on the first build and
  cached under `libs/`: `api-101.0.0.jar` (compile-only libxposed API), `dexkit-2.3.1.jar`,
  `kotlin-stdlib-1.5.0.jar`, `flatbuffers-java-23.5.26.jar` and
  `libs/native/<abi>/libdexkit.so`.

Output: `dist\OplusBootPressureUnlock-<version>.apk`. The version comes only from
`AndroidManifest.xml` — bump `versionName` + `versionCode` there and nowhere else.

Signing uses `keystore\debug.keystore` by default (auto-generated on the first build, password
`android`, **for local debugging only**). To distribute builds, use your own key:
`-Keystore <path> -StorePass <pwd> -KeyPass <pwd> -KeyAlias <alias>`.

`dist\`, `build\`, `keystore\`, `logs\`, `scripts\`, `libs\*.jar` and `libs\native\` are not tracked
(see `.gitignore`).

## Repository layout

```
.
├── AndroidManifest.xml            APK manifest (package / version / label)
├── build.ps1                      offline build + signing script
├── res/values/strings.xml         module name and description (shown by LSPosed)
├── resources/META-INF/xposed/
│   ├── module.prop                minApiVersion / targetApiVersion / staticScope
│   ├── java_init.list             module entry class
│   └── scope.list                 recommended scope (system = System Framework)
├── src/com/fixstartup/oplusbp/
│   ├── BootPressureUnlockModule.java   module entry + hook logic
│   └── resolve/
│       ├── TargetResolver.java     known names → DexKit → scanner resolution + reflection validation
│       ├── DexKitResolver.java     DexKit queries
│       ├── DexScanner.java         pure-Java DEX parser (no JNI)
│       ├── TargetSpec.java         resolved class/method names
│       └── LogSink.java            logging seam (keeps the parser Android-free)
└── LICENSE
```

## License

[GPL-3.0-or-later](LICENSE). You may use, modify and redistribute it freely, but derivative works
must be released under the same license.
