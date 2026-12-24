param(
    [string]$AndroidSdk = $env:ANDROID_HOME,
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$BuildDir = "build",
    [string]$KeyStore = "",
    [string]$KeyAlias = "nwt",
    [string]$KeyStorePass = "",
    [string]$KeyPass = ""
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$androidRoot = Join-Path $root "android"

if (-not $AndroidSdk) {
    throw "Set ANDROID_HOME or pass -AndroidSdk."
}
if (-not $JavaHome) {
    throw "Set JAVA_HOME or pass -JavaHome."
}

$buildTools = Join-Path $AndroidSdk "build-tools\35.0.0"
$androidJar = Join-Path $AndroidSdk "platforms\android-35\android.jar"
$aapt2 = Join-Path $buildTools "aapt2.exe"
$zipalign = Join-Path $buildTools "zipalign.exe"
$d8 = Join-Path $buildTools "d8.bat"
$apksigner = Join-Path $buildTools "apksigner.bat"

foreach ($required in @($aapt2, $zipalign, $d8, $apksigner, $androidJar)) {
    if (-not (Test-Path $required)) {
        throw "Missing Android SDK component: $required"
    }
}

$aar = Join-Path $androidRoot "libs\nwt.aar"
$classesJar = Join-Path $androidRoot "libs\nwt-classes.jar"
if (-not (Test-Path $aar) -or -not (Test-Path $classesJar)) {
    throw "Run scripts\build-go.ps1 first to generate android\libs\nwt.aar and nwt-classes.jar."
}

$manifestPath = Join-Path $androidRoot "AndroidManifest.xml"
$manifest = Get-Content -Raw -LiteralPath $manifestPath
if ($manifest -notmatch 'android:versionCode="(\d+)"') {
    throw "android:versionCode not found in AndroidManifest.xml"
}
$versionCode = $Matches[1]
if ($manifest -notmatch 'android:versionName="([^"]+)"') {
    throw "android:versionName not found in AndroidManifest.xml"
}
$versionName = $Matches[1]

$env:JAVA_HOME = $JavaHome
$env:PATH = "$JavaHome\bin;$env:PATH"
$buildPath = Join-Path $androidRoot $BuildDir
New-Item -ItemType Directory -Force -Path `
    $buildPath, (Join-Path $buildPath "gen"), (Join-Path $buildPath "classes"), (Join-Path $buildPath "dex") |
    Out-Null

Push-Location $androidRoot
try {
    & $aapt2 compile --dir res -o (Join-Path $buildPath "res.zip")
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    & $aapt2 link `
        -o (Join-Path $buildPath "base.apk") `
        -I $androidJar `
        --manifest $manifestPath `
        -R (Join-Path $buildPath "res.zip") `
        --java (Join-Path $buildPath "gen") `
        --auto-add-overlay `
        --min-sdk-version 24 `
        --target-sdk-version 35 `
        --version-code $versionCode `
        --version-name $versionName
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    $sources = @()
    $sources += Get-ChildItem java -Recurse -Filter *.java | ForEach-Object { $_.FullName }
    $sources += Get-ChildItem (Join-Path $buildPath "gen") -Recurse -Filter *.java | ForEach-Object { $_.FullName }
    $sourcesFile = Join-Path $buildPath "sources.txt"
    $sources | Set-Content -LiteralPath $sourcesFile -Encoding UTF8

    & (Join-Path $JavaHome "bin\javac.exe") `
        --release 8 `
        -encoding UTF-8 `
        -classpath "$androidJar;$classesJar" `
        -d (Join-Path $buildPath "classes") `
        "@$sourcesFile"
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    & (Join-Path $JavaHome "bin\jar.exe") cf (Join-Path $buildPath "app-classes.jar") -C (Join-Path $buildPath "classes") .
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    & $d8 `
        --min-api 24 `
        --lib $androidJar `
        --output (Join-Path $buildPath "dex") `
        (Join-Path $buildPath "app-classes.jar") `
        $classesJar
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    & python (Join-Path $androidRoot "package_apk.py") $BuildDir
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    & $zipalign -f -p 4 (Join-Path $buildPath "unsigned.apk") (Join-Path $buildPath "aligned.apk")
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
} finally {
    Pop-Location
}

$aligned = Join-Path $buildPath "aligned.apk"
if (-not $KeyStore) {
    Write-Host "Unsigned APK: $aligned"
    Write-Host "Pass -KeyStore (and passwords) to sign into android\dist."
    exit 0
}

$resolvedKeyStore = (Resolve-Path -LiteralPath $KeyStore).Path
if (-not $KeyStorePass) {
    $secure = Read-Host "Keystore password" -AsSecureString
    $KeyStorePass = [Runtime.InteropServices.Marshal]::PtrToStringAuto(
        [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure))
}
if (-not $KeyPass) {
    $KeyPass = $KeyStorePass
}

$dist = Join-Path $androidRoot "dist"
New-Item -ItemType Directory -Force -Path $dist | Out-Null
$output = Join-Path $dist "NwtAndroid-$versionName.apk"
& $apksigner sign `
    --ks $resolvedKeyStore `
    --ks-key-alias $KeyAlias `
    --ks-pass "pass:$KeyStorePass" `
    --key-pass "pass:$KeyPass" `
    --out $output `
    $aligned
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "Signed APK: $output"
