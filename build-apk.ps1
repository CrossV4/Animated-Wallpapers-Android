$ErrorActionPreference = "Stop"

$ProjectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $ProjectRoot

$SdkCandidates = @(
    $env:ANDROID_HOME,
    $env:ANDROID_SDK_ROOT,
    (Join-Path $env:LOCALAPPDATA "Android\Sdk"),
    "D:\WorkTools\Unity Editors\6000.3.11f1\Editor\Data\PlaybackEngines\AndroidPlayer\SDK"
) | Where-Object { $_ -and (Test-Path $_) }

$SdkDir = ($SdkCandidates | Select-Object -First 1)
if (-not $SdkDir) {
    throw "Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT."
}
$SdkDir = $SdkDir.TrimEnd('\', '/')

$PreferredPlatform = Join-Path $SdkDir "platforms\android-36\android.jar"
$PlatformJar = if (Test-Path $PreferredPlatform) {
    $PreferredPlatform
} else {
    $LatestPlatform = Get-ChildItem (Join-Path $SdkDir "platforms") -Directory |
        Where-Object { Test-Path (Join-Path $_.FullName "android.jar") } |
        Sort-Object Name -Descending |
        Select-Object -First 1
    if (-not $LatestPlatform) { throw "No Android platform jar found under $SdkDir\platforms" }
    Join-Path $LatestPlatform.FullName "android.jar"
}

$PreferredBuildTools = Join-Path $SdkDir "build-tools\36.0.0"
$BuildTools = if (Test-Path $PreferredBuildTools) {
    $PreferredBuildTools
} else {
    $LatestBt = Get-ChildItem (Join-Path $SdkDir "build-tools") -Directory |
        Sort-Object Name -Descending |
        Select-Object -First 1
    if (-not $LatestBt) { throw "No Android build-tools found under $SdkDir\build-tools" }
    $LatestBt.FullName
}

$JavaBin = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) {
    Join-Path ($env:JAVA_HOME.TrimEnd('\', '/')) "bin"
} else {
    $JavacCmd = Get-Command javac.exe -ErrorAction SilentlyContinue
    if ($JavacCmd) {
        Split-Path -Parent $JavacCmd.Source
    } else {
        "D:\WorkTools\Unity Editors\6000.3.11f1\Editor\Data\PlaybackEngines\AndroidPlayer\OpenJDK\bin"
    }
}

$Aapt2 = Join-Path $BuildTools "aapt2.exe"
$D8 = Join-Path $BuildTools "d8.bat"
$ZipAlign = Join-Path $BuildTools "zipalign.exe"
$ApkSigner = Join-Path $BuildTools "apksigner.bat"

$Javac = Join-Path $JavaBin "javac.exe"
$Java = Join-Path $JavaBin "java.exe"
$Jar = Join-Path $JavaBin "jar.exe"
$Keytool = Join-Path $JavaBin "keytool.exe"

foreach ($tool in @($PlatformJar, $Aapt2, $D8, $ZipAlign, $ApkSigner, $Javac, $Java, $Jar, $Keytool)) {
    if (-not (Test-Path $tool)) {
        throw "Required build tool not found: $tool"
    }
}

$BuildDir = Join-Path $ProjectRoot "build"
$TestClassesDir = Join-Path $BuildDir "test-classes"
$ResFlatDir = Join-Path $BuildDir "res-flat"
$GenDir = Join-Path $BuildDir "gen"
$ClassesDir = Join-Path $BuildDir "classes"
$DexDir = Join-Path $BuildDir "dex"
$UnalignedApk = Join-Path $BuildDir "unsigned-unaligned.apk"
$AlignedApk = Join-Path $BuildDir "unsigned-aligned.apk"
$FinalApk = Join-Path $BuildDir "NativeVideoWallpaper-debug.apk"
$Keystore = Join-Path $BuildDir "debug.keystore"

foreach ($dir in @($TestClassesDir, $ResFlatDir, $GenDir, $ClassesDir, $DexDir)) {
    if (Test-Path $dir) { Remove-Item -Recurse -Force $dir }
    New-Item -ItemType Directory -Path $dir -Force | Out-Null
}
foreach ($f in @($UnalignedApk, $AlignedApk, $FinalApk)) {
    if (Test-Path $f) { Remove-Item -Force $f }
}

Write-Host "[1/8] Running JVM unit tests (ScaleCalculatorTest + AnimatedDecodersTest)..." -ForegroundColor Cyan
$TestSources = @(
    (Join-Path $ProjectRoot "app\src\main\java\com\onelayf\animatedwallpaper\ScaleMode.java"),
    (Join-Path $ProjectRoot "app\src\main\java\com\onelayf\animatedwallpaper\ScaleCalculator.java"),
    (Join-Path $ProjectRoot "app\src\main\java\com\onelayf\animatedwallpaper\GifDecoder.java"),
    (Join-Path $ProjectRoot "app\src\main\java\com\onelayf\animatedwallpaper\ApngParser.java"),
    (Join-Path $ProjectRoot "app\src\test\java\com\onelayf\animatedwallpaper\ScaleCalculatorTest.java"),
    (Join-Path $ProjectRoot "app\src\test\java\com\onelayf\animatedwallpaper\AnimatedDecodersTest.java")
)
& $Javac --release 11 -encoding UTF-8 -Xlint:all -d $TestClassesDir @TestSources
if ($LASTEXITCODE -ne 0) { throw "Unit test compilation failed." }

& $Java -cp $TestClassesDir com.onelayf.animatedwallpaper.ScaleCalculatorTest
if ($LASTEXITCODE -ne 0) { throw "ScaleCalculatorTest failed." }

& $Java -cp $TestClassesDir com.onelayf.animatedwallpaper.AnimatedDecodersTest
if ($LASTEXITCODE -ne 0) { throw "AnimatedDecodersTest failed." }

Write-Host "[2/8] Compiling Android resources with aapt2..." -ForegroundColor Cyan
$ResDir = Join-Path $ProjectRoot "app\src\main\res"
& $Aapt2 compile --dir $ResDir -o (Join-Path $ResFlatDir "res.zip")
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed." }

Write-Host "[3/8] Linking resources and generating R.java..." -ForegroundColor Cyan
$SourceManifest = Join-Path $ProjectRoot "app\src\main\AndroidManifest.xml"
$BuildManifest = Join-Path $BuildDir "AndroidManifest.xml"
$ManifestXml = Get-Content -Raw -Path $SourceManifest
if ($ManifestXml -notmatch 'package=') {
    $ManifestXml = $ManifestXml -replace '<manifest\b', '<manifest package="com.onelayf.animatedwallpaper"'
}
Set-Content -Path $BuildManifest -Value $ManifestXml -Encoding UTF8

& $Aapt2 link `
    --manifest $BuildManifest `
    -I $PlatformJar `
    --min-sdk-version 24 `
    --target-sdk-version 36 `
    --version-code 1 `
    --version-name "1.0.0" `
    --java $GenDir `
    -o $UnalignedApk `
    (Join-Path $ResFlatDir "res.zip")
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed." }

Write-Host "[4/8] Compiling pure native Java sources (-Xlint:all)..." -ForegroundColor Cyan
$JavaSources = @()
$JavaSources += Get-ChildItem -Path $GenDir -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
$JavaSources += Get-ChildItem -Path (Join-Path $ProjectRoot "app\src\main\java") -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
& $Javac -source 11 -target 11 -encoding UTF-8 -Xlint:all -classpath $PlatformJar -d $ClassesDir @JavaSources
if ($LASTEXITCODE -ne 0) { throw "javac compilation failed." }

Write-Host "[5/8] Converting bytecode to DEX with d8 (min-api 24)..." -ForegroundColor Cyan
$ClassFiles = Get-ChildItem -Path $ClassesDir -Recurse -Filter "*.class" | ForEach-Object { $_.FullName }
& $D8 --min-api 24 --lib $PlatformJar --output $DexDir @ClassFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed." }

Write-Host "[6/8] Packaging classes.dex into APK..." -ForegroundColor Cyan
& $Jar uf $UnalignedApk -C $DexDir classes.dex
if ($LASTEXITCODE -ne 0) { throw "Packaging classes.dex failed." }

Write-Host "[7/8] Aligning APK with zipalign..." -ForegroundColor Cyan
& $ZipAlign -f -p 4 $UnalignedApk $AlignedApk
if ($LASTEXITCODE -ne 0) { throw "zipalign failed." }

Write-Host "[8/8] Signing and verifying APK with apksigner..." -ForegroundColor Cyan
if (-not (Test-Path $Keystore)) {
    & $Keytool -genkeypair `
        -v `
        -keystore $Keystore `
        -storepass android `
        -alias androiddebugkey `
        -keypass android `
        -keyalg RSA `
        -keysize 2048 `
        -validity 10000 `
        -dname "CN=Android Debug,O=Android,C=US" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "keytool keystore generation failed." }
}

& $ApkSigner sign `
    --ks $Keystore `
    --ks-pass "pass:android" `
    --key-pass "pass:android" `
    --ks-key-alias androiddebugkey `
    --out $FinalApk `
    $AlignedApk
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed." }

& $ApkSigner verify --verbose $FinalApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed." }

Write-Host "`n--- APK Manifest Permissions Check ---" -ForegroundColor Cyan
& $Aapt2 dump permissions $FinalApk
if ($LASTEXITCODE -ne 0) { throw "aapt2 dump permissions failed." }

$ApkInfo = Get-Item $FinalApk
Write-Host "`nSUCCESS: Built $($ApkInfo.FullName) ($([Math]::Round($ApkInfo.Length / 1KB, 2)) KB)" -ForegroundColor Green
Write-Host "Install on device via: adb install -r `"$($ApkInfo.FullName)`"" -ForegroundColor Gray
