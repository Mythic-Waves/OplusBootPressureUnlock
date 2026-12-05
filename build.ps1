#Requires -Version 7.0
<#
.SYNOPSIS
    离线构建 Oplus BootPressure Unlock（LSPosed / libxposed API 101 模块）。

.DESCRIPTION
    不依赖 Gradle / Android Studio：直接用 Android SDK 的 javac + d8 + aapt2 + zipalign + apksigner
    打包并签名，产物在 dist\ 下。

    版本号只从 AndroidManifest.xml 读取，不要在这里另写一份。

    编译依赖（首次构建自动从 Maven Central 下载，之后复用）：
      libs\api-101.0.0.jar              libxposed API 101（compileOnly，不打包）
      libs\dexkit-2.3.1.jar             DexKit 运行时
      libs\kotlin-stdlib-1.5.0.jar      DexKit 的 Kotlin 运行时
      libs\flatbuffers-java-23.5.26.jar DexKit 的 FlatBuffers 运行时
      libs\native\<abi>\libdexkit.so    DexKit 的 JNI 库（打进 APK 的 lib\<abi>\）
    详见 libs\README.md。

.PARAMETER Sdk
    Android SDK 根目录。默认依次取 ANDROID_HOME、ANDROID_SDK_ROOT、%LOCALAPPDATA%\Android\Sdk。

.PARAMETER Clean
    构建前清空 build\ 与 dist\（下载的依赖会保留在 libs\ 下）。

.PARAMETER Keystore
    签名用的 keystore 路径，默认 keystore\debug.keystore（不存在则自动生成 debug 证书）。

.EXAMPLE
    pwsh -NoProfile -File .\build.ps1 -Clean
#>
param(
    [string]$Sdk = $(
        if ($env:ANDROID_HOME) { $env:ANDROID_HOME }
        elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT }
        else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
    ),
    [switch]$Clean,
    [string]$Keystore = (Join-Path $PSScriptRoot 'keystore\debug.keystore'),
    [string]$KeyAlias = 'androiddebugkey',
    [string]$StorePass = 'android',
    [string]$KeyPass = 'android'
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$root = $PSScriptRoot
$build = Join-Path $root 'build'
$dist = Join-Path $root 'dist'
$libs = Join-Path $root 'libs'
$nativeLibs = Join-Path $libs 'native'
$manifest = Join-Path $root 'AndroidManifest.xml'
$androidResDir = Join-Path $root 'res'
$metaDir = Join-Path $root 'resources'
$srcDir = Join-Path $root 'src'

$minSdk = 26
$targetSdk = 37
$abis = @('arm64-v8a', 'armeabi-v7a')

$apiAarUrl = 'https://repo1.maven.org/maven2/io/github/libxposed/api/101.0.0/api-101.0.0.aar'
$dexKitVersion = '2.3.1'
$dexKitAarUrl = "https://repo1.maven.org/maven2/org/luckypray/dexkit/$dexKitVersion/dexkit-$dexKitVersion.aar"
$kotlinVersion = '1.5.0'
$kotlinUrl = "https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/$kotlinVersion/kotlin-stdlib-$kotlinVersion.jar"
$flatbuffersVersion = '23.5.26'
$flatbuffersUrl = "https://repo1.maven.org/maven2/com/google/flatbuffers/flatbuffers-java/$flatbuffersVersion/flatbuffers-java-$flatbuffersVersion.jar"

$apiJar = Join-Path $libs 'api-101.0.0.jar'
$dexKitJar = Join-Path $libs "dexkit-$dexKitVersion.jar"
$kotlinJar = Join-Path $libs "kotlin-stdlib-$kotlinVersion.jar"
$flatbuffersJar = Join-Path $libs "flatbuffers-java-$flatbuffersVersion.jar"

function Step([string]$msg) { Write-Host "==> $msg" -ForegroundColor Cyan }
function Fail([string]$msg) { Write-Host "ERROR: $msg" -ForegroundColor Red; exit 1 }

function Get-RemoteFile([string]$url, [string]$outFile) {
    New-Item -ItemType Directory -Force (Split-Path -Parent $outFile) | Out-Null
    try {
        Invoke-WebRequest -Uri $url -OutFile $outFile -UseBasicParsing -TimeoutSec 180
    } catch {
        Fail ("download failed: {0}`n  {1}`n  offline? see libs\README.md for manual steps" -f $url, $_.Exception.Message)
    }
}

function Expand-ZipEntry([string]$zipPath, [string]$entryName, [string]$outFile) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($zipPath)
    try {
        $entry = $zip.Entries | Where-Object { $_.FullName -eq $entryName }
        if (-not $entry) { Fail "missing $entryName inside $zipPath" }
        New-Item -ItemType Directory -Force (Split-Path -Parent $outFile) | Out-Null
        [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $outFile, $true)
    } finally {
        $zip.Dispose()
    }
}

# ---------- 定位工具 ----------
if (-not (Test-Path $Sdk)) { Fail "Android SDK not found: $Sdk (use -Sdk <path>)" }

$buildTools = Get-ChildItem (Join-Path $Sdk 'build-tools') -Directory -ErrorAction SilentlyContinue |
    Where-Object { Test-Path (Join-Path $_.FullName 'aapt2.exe') } |
    Sort-Object { [version]$_.Name } -Descending |
    Select-Object -First 1
if (-not $buildTools) { Fail "no usable build-tools (aapt2.exe) under $Sdk\build-tools" }
$bt = $buildTools.FullName

$platform = Get-ChildItem (Join-Path $Sdk 'platforms') -Directory -ErrorAction SilentlyContinue |
    Where-Object { Test-Path (Join-Path $_.FullName 'android.jar') } |
    Sort-Object { [int]([regex]::Match($_.Name, '\d+').Value) } -Descending |
    Select-Object -First 1
if (-not $platform) { Fail "no android.jar under $Sdk\platforms" }
$androidJar = Join-Path $platform.FullName 'android.jar'

$javac = (Get-Command javac -ErrorAction SilentlyContinue).Source
$jarTool = (Get-Command jar -ErrorAction SilentlyContinue).Source
$keytool = (Get-Command keytool -ErrorAction SilentlyContinue).Source
if (-not $javac) { Fail 'javac not found in PATH (JDK 17+ required)' }
if (-not $jarTool) { Fail 'jar not found in PATH (JDK 17+ required)' }
if (-not $keytool) { Fail 'keytool not found in PATH (JDK 17+ required)' }

$d8 = Join-Path $bt 'd8.bat'
$aapt2 = Join-Path $bt 'aapt2.exe'
$zipalign = Join-Path $bt 'zipalign.exe'
$apksigner = Join-Path $bt 'apksigner.bat'
foreach ($t in @($d8, $aapt2, $zipalign, $apksigner)) {
    if (-not (Test-Path $t)) { Fail "missing build tool: $t" }
}

Step "SDK: $Sdk"
Step "build-tools: $($buildTools.Name) | platform: $($platform.Name)"

if ($Clean) {
    Remove-Item $build, $dist -Recurse -Force -ErrorAction SilentlyContinue
}
New-Item -ItemType Directory -Force $build, $dist, (Split-Path -Parent $Keystore) | Out-Null

# ---------- 0. 依赖 ----------
if (-not (Test-Path $apiJar)) {
    Step "downloading libxposed api 101"
    $aar = Join-Path $build 'api-101.0.0.aar'
    Get-RemoteFile $apiAarUrl $aar
    Expand-ZipEntry $aar 'classes.jar' $apiJar
    Remove-Item $aar -Force -ErrorAction SilentlyContinue
}

$nativeReady = -not ($abis | Where-Object {
        -not (Test-Path (Join-Path $nativeLibs "$_\libdexkit.so"))
    })
if (-not (Test-Path $dexKitJar) -or -not $nativeReady) {
    Step "downloading DexKit $dexKitVersion"
    $aar = Join-Path $build "dexkit-$dexKitVersion.aar"
    Get-RemoteFile $dexKitAarUrl $aar
    Expand-ZipEntry $aar 'classes.jar' $dexKitJar
    foreach ($abi in $abis) {
        Expand-ZipEntry $aar "jni/$abi/libdexkit.so" (Join-Path $nativeLibs "$abi\libdexkit.so")
    }
    Remove-Item $aar -Force -ErrorAction SilentlyContinue
}

if (-not (Test-Path $kotlinJar)) {
    Step "downloading kotlin-stdlib $kotlinVersion"
    Get-RemoteFile $kotlinUrl $kotlinJar
}
if (-not (Test-Path $flatbuffersJar)) {
    Step "downloading flatbuffers-java $flatbuffersVersion"
    Get-RemoteFile $flatbuffersUrl $flatbuffersJar
}

$runtimeJars = @($dexKitJar, $kotlinJar, $flatbuffersJar)

# ---------- 版本号（唯一来源：AndroidManifest.xml） ----------
$manifestText = Get-Content -LiteralPath $manifest -Raw
$versionMatch = [regex]::Match($manifestText, 'android:versionName\s*=\s*"([^"]+)"')
if (-not $versionMatch.Success) { Fail "cannot read android:versionName from $manifest" }
$versionName = $versionMatch.Groups[1].Value

$codeMatch = [regex]::Match($manifestText, 'android:versionCode\s*=\s*"(\d+)"')
if (-not $codeMatch.Success) { Fail "cannot read android:versionCode from $manifest" }
$versionCode = [int]$codeMatch.Groups[1].Value

Step "version: $versionName ($versionCode)"

# ---------- 1. javac ----------
$classes = Join-Path $build 'classes'
$classesJar = Join-Path $build 'classes.jar'
Remove-Item $classes, $classesJar -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force $classes | Out-Null

$sources = @(Get-ChildItem $srcDir -Recurse -Filter *.java | ForEach-Object FullName)
if (-not $sources) { Fail "no java sources under $srcDir" }

Step "javac ($($sources.Count) file(s))"
$compileClasspath = (($androidJar, $apiJar) + $runtimeJars) -join ';'
& $javac --release 11 -encoding UTF-8 -Xlint:-options `
    -classpath $compileClasspath -d $classes @sources
if ($LASTEXITCODE -ne 0) { Fail 'javac failed' }

# ---------- 2. d8（多 dex） ----------
Step 'd8 -> classes*.dex'
& $jarTool --create --file $classesJar -C $classes .
if ($LASTEXITCODE -ne 0) { Fail 'jar failed' }

$dexOut = Join-Path $build 'dex'
Remove-Item $dexOut -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force $dexOut | Out-Null

$d8Inputs = @($classesJar) + $runtimeJars
& $d8 --release --min-api $minSdk --lib $androidJar --output $dexOut @d8Inputs
if ($LASTEXITCODE -ne 0) { Fail 'd8 failed' }

$dexFiles = @(Get-ChildItem $dexOut -Filter *.dex | Sort-Object Name)
if (-not $dexFiles) { Fail 'd8 produced no classes.dex' }
Step ("dex files: " + ($dexFiles.Name -join ', '))

# ---------- 3. aapt2 compile + link ----------
Step 'aapt2 compile resources'
$resZip = Join-Path $build 'res.zip'
Remove-Item $resZip -Force -ErrorAction SilentlyContinue
& $aapt2 compile --dir $androidResDir -o $resZip
if ($LASTEXITCODE -ne 0) { Fail 'aapt2 compile failed' }

Step 'aapt2 link -> base apk'
$unsigned = Join-Path $build 'base-unsigned.apk'
Remove-Item $unsigned -Force -ErrorAction SilentlyContinue
& $aapt2 link -o $unsigned --manifest $manifest -I $androidJar `
    --min-sdk-version $minSdk --target-sdk-version $targetSdk `
    --version-code $versionCode --version-name $versionName $resZip
if ($LASTEXITCODE -ne 0) { Fail 'aapt2 link failed' }

# ---------- 4. 追加 dex、META-INF/xposed/*、native 库 ----------
Step 'pack dex + META-INF/xposed + lib/<abi>'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($unsigned, 'Update')
try {
    foreach ($dex in $dexFiles) {
        $existing = $zip.Entries | Where-Object { $_.FullName -eq $dex.Name }
        if ($existing) { $existing.Delete() }
        [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip, $dex.FullName, $dex.Name, [System.IO.Compression.CompressionLevel]::Optimal)
        Write-Host "    + $($dex.Name)"
    }

    Get-ChildItem $metaDir -Recurse -File | ForEach-Object {
        $rel = $_.FullName.Substring($metaDir.Length + 1).Replace('\', '/')
        $old = $zip.Entries | Where-Object { $_.FullName -eq $rel }
        if ($old) { $old.Delete() }
        [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip, $_.FullName, $rel, [System.IO.Compression.CompressionLevel]::Optimal)
        Write-Host "    + $rel"
    }

    # .so 必须 STORED（不压缩），zipalign 才能做页对齐，System.loadLibrary 才能直接 mmap
    foreach ($abi in $abis) {
        $so = Join-Path $nativeLibs "$abi\libdexkit.so"
        if (-not (Test-Path $so)) { Fail "missing native library: $so" }
        $rel = "lib/$abi/libdexkit.so"
        $old = $zip.Entries | Where-Object { $_.FullName -eq $rel }
        if ($old) { $old.Delete() }
        [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip, $so, $rel, [System.IO.Compression.CompressionLevel]::NoCompression)
        Write-Host "    + $rel (stored)"
    }
} finally {
    $zip.Dispose()
}

# ---------- 5. zipalign（16 KB 页对齐 .so） ----------
Step 'zipalign (-P 16)'
$aligned = Join-Path $build 'base-aligned.apk'
Remove-Item $aligned -Force -ErrorAction SilentlyContinue
& $zipalign -f -P 16 4 $unsigned $aligned
if ($LASTEXITCODE -ne 0) {
    Step 'zipalign: -P not supported by this build-tools, retry with -p'
    Remove-Item $aligned -Force -ErrorAction SilentlyContinue
    & $zipalign -f -p 4 $unsigned $aligned
}
if ($LASTEXITCODE -ne 0) { Fail 'zipalign failed' }

# ---------- 6. 签名 ----------
if (-not (Test-Path $Keystore)) {
    Step 'generate debug keystore'
    & $keytool -genkeypair -keystore $Keystore -storetype PKCS12 `
        -alias $KeyAlias -storepass $StorePass -keypass $KeyPass `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -dname 'CN=Android Debug,O=Android,C=US'
    if ($LASTEXITCODE -ne 0) { Fail 'keytool failed' }
}

$apk = Join-Path $dist "OplusBootPressureUnlock-$versionName.apk"
Remove-Item $apk -Force -ErrorAction SilentlyContinue

Step 'apksigner sign'
& $apksigner sign --ks $Keystore --ks-key-alias $KeyAlias `
    --ks-pass "pass:$StorePass" --key-pass "pass:$KeyPass" `
    --min-sdk-version $minSdk --v1-signing-enabled false --v2-signing-enabled true `
    --out $apk $aligned
if ($LASTEXITCODE -ne 0) { Fail 'apksigner sign failed' }

Step 'apksigner verify'
& $apksigner verify --print-certs $apk
if ($LASTEXITCODE -ne 0) { Fail 'apksigner verify failed' }

$size = [math]::Round((Get-Item $apk).Length / 1MB, 2)
Step "done: $apk ($size MB)"
