# Oplus BootPressure Unlock

一个 LSPosed 模块：解除 ColorOS 开机时对「自启动名单」内应用的 **BootPressure 压力延迟**。

[English](README.md) | **简体中文**

ColorOS 17 在开机 `BOOT_COMPLETED` 阶段会给非核心第三方应用加一层“开机压力延迟”：

1. `OplusRateLimitClassfier#getClassfierLevel` 把非核心三方包判成 **level 5（always restrict）**；
2. `OplusBootPressureHolder#delayStartProcessForBroadcast` 据此返回 `true`，把接收器挂进延迟队列
   （`dumpsys activity broadcasts` 里的 `DEFER_BY_OPLUS SUB_REASON: PRESSURE`）；
3. 之后按 `quota=10/60s`、约 5 秒放行一个，目标应用被压到开机后 **4~5 分钟** 才启动。

模块只 hook 上面第 2 步：进程在 ColorOS 的“系统侧自启动名单”里时返回 `false`（不延迟），
其余应用继续走原逻辑。

## 判定方式

```java
OplusAppStartupConfig#isInAutoStartUserList(String)   // 内部 mAutoStartUserList
```

- 在名单里 → 返回 `false`（跳过延迟）；
- 不在 → `chain.proceed()`，照常走 ColorOS 调度。

名单是“系统侧允许自启动”的集合（实测 23 个包），比用户开关（6 个）宽。超集里 `switch=0`
的应用实际大多不会在开机时启动，所以实际影响很小；真正会启动的那几个只是启动得更早。

## 跨版本适配（DexKit + 内置扫描器）

从 2.0 起，目标类/方法在运行时解析，不再写死，ROM 更新把类挪位置或改名也不会默默失效：

1. **已知名字**——反射 `com.android.server.am.OplusBootPressureHolder` /
   `OplusAppStartupConfig`（最快，完全不解析 dex）；
2. **DexKit**——在 ColorOS 的 framework jar 里按方法名、`BootPressure` 类名或结构特征
   （boolean 返回、5~9 个参数、含 `String` 参数、两个同名重载）搜索；
3. **内置扫描器**——DexKit 的 native 库加载失败时（例如 LSPosed 没把模块的 `lib/` 暴露给
   system_server）启用的纯 Java DEX 解析器，用同样的三级启发式，不依赖 JNI。

每个候选都会再经过反射校验（类能加载、方法返回 boolean 且有 `String` 参数、名单类有
`(String)Z` 方法）。三级全部失败时，模块打 `no hook target resolved` 并**保持不生效**，
绝不会退化成“全局放行”。

日志里可以看命中的是哪一级（LSPosed 日志，过滤 `OplusBPUnlock`）：

```
resolved by legacy names: TargetSpec{com.android.server.am.OplusBootPressureHolder#delayStartProcessForBroadcast, ...}
resolved by dexkit:oplus-services.jar: TargetSpec{...}
resolved by scanner:oplus-services.jar: TargetSpec{...}
dexkit: libdexkit.so unavailable, fall back to built-in scanner
```

## 兼容性

| 项目 | 要求 |
|---|---|
| ROM | ColorOS 17（含 OnePlus）；已在 `PLQ110_17.0.1.200(CN01)` / Android 17 验证 |
| 框架 | LSPosed ≥ 1.9 / 2.x（libxposed API 101 及以上） |
| 安装 | 安装 APK 后在 Lsposed 中起用作用域 |
| 构建 | Windows + PowerShell 7 + JDK 17+ + Android SDK（无需 Gradle） |
| ABI | `arm64-v8a`、`armeabi-v7a`（只给内置的 DexKit 用） |

非 ColorOS 设备上模块不会生效：类找不到时会打 `no hook target resolved` 日志并保持不生效，
不会影响系统启动。

## 构建

```powershell
pwsh -NoProfile -File .\build.ps1 -Clean
```

不依赖 Gradle / Android Studio，直接用 SDK 工具链：`javac` → `d8` → `aapt2` →
追加 `classes*.dex`、`META-INF/xposed/*` 与 `lib/<abi>/libdexkit.so`（STORED、16 KB 对齐）
→ `zipalign` → `apksigner`。

依赖：

- JDK 17+（`javac` / `jar` / `keytool` 在 PATH 中）；
- Android SDK，含 `build-tools`（`aapt2` / `d8` / `zipalign` / `apksigner`）与任一
  `platforms\android-XX\android.jar`；默认按 `ANDROID_HOME` → `ANDROID_SDK_ROOT` →
  `%LOCALAPPDATA%\Android\Sdk` 查找，也可用 `-Sdk <path>` 指定；
- 编译/运行依赖：`build.ps1` 首次构建时自动从 Maven Central 下载并缓存在 `libs/` 下——
  `api-101.0.0.jar`（compileOnly 的 libxposed API）、`dexkit-2.3.1.jar`、
  `kotlin-stdlib-1.5.0.jar`、`flatbuffers-java-23.5.26.jar` 与
  `libs/native/<abi>/libdexkit.so`。

产物：`dist\OplusBootPressureUnlock-<version>.apk`。版本号只从 `AndroidManifest.xml`
读取，改版本时只改那一处（`versionName` + `versionCode`）。

签名默认用 `keystore\debug.keystore`（首次构建自动生成，口令 `android`，**仅用于本机调试**）。
要分发给别人时请自备密钥：`-Keystore <path> -StorePass <pwd> -KeyPass <pwd> -KeyAlias <alias>`。

`dist\`、`build\`、`keystore\`、`logs\`、`scripts\`、`libs\*.jar`、`libs\native\` 都不入库
（见 `.gitignore`）。

## 目录结构

```
.
├── AndroidManifest.xml            APK manifest（包名/版本/名称引用）
├── build.ps1                      离线构建 + 签名脚本
├── res/values/strings.xml         模块名称与描述（LSPosed 列表显示）
├── resources/META-INF/xposed/
│   ├── module.prop                minApiVersion / targetApiVersion / staticScope
│   ├── java_init.list             模块入口类
│   └── scope.list                 推荐作用域（system = 系统框架）
├── src/com/fixstartup/oplusbp/
│   ├── BootPressureUnlockModule.java   模块入口 + hook 逻辑
│   └── resolve/
│       ├── TargetResolver.java     已知名字 → DexKit → 扫描器 的解析与反射校验
│       ├── DexKitResolver.java     DexKit 查询
│       ├── DexScanner.java         纯 Java DEX 解析器（无 JNI）
│       ├── TargetSpec.java         解析出的类/方法名
│       └── LogSink.java            日志接口（让解析器不依赖 Android）
└── LICENSE
```

## 许可证

[GPL-3.0-or-later](LICENSE)。你可以自由使用、修改、再分发，但衍生作品需以同样许可证开源。
