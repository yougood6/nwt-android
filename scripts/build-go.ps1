param(
    [string]$AndroidSdk = $env:ANDROID_HOME,
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$NdkHome = $env:ANDROID_NDK_HOME
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot

if (-not $AndroidSdk) {
    throw "Set ANDROID_HOME or pass -AndroidSdk."
}
if (-not $JavaHome) {
    throw "Set JAVA_HOME or pass -JavaHome."
}
if (-not $NdkHome) {
    $NdkHome = Get-ChildItem (Join-Path $AndroidSdk "ndk") -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending |
        Select-Object -First 1 -ExpandProperty FullName
}
if (-not $NdkHome -or -not (Test-Path $NdkHome)) {
    throw "Android NDK not found. Set ANDROID_NDK_HOME or install an NDK under AndroidSdk\ndk."
}

$env:JAVA_HOME = $JavaHome
$env:ANDROID_HOME = $AndroidSdk
$env:ANDROID_SDK_ROOT = $AndroidSdk
$env:ANDROID_NDK_HOME = $NdkHome
$env:PATH = "$JavaHome\bin;$env:PATH"

$gomobile = (Get-Command gomobile -ErrorAction SilentlyContinue).Source
if (-not $gomobile) {
    $candidate = Join-Path $env:USERPROFILE "go\bin\gomobile.exe"
    if (Test-Path $candidate) {
        $gomobile = $candidate
    }
}
if (-not $gomobile) {
    throw "gomobile not found. Install it with: go install golang.org/x/mobile/cmd/gomobile@latest"
}

$libs = Join-Path $root "android\libs"
New-Item -ItemType Directory -Force -Path $libs | Out-Null
$aar = Join-Path $libs "nwt.aar"

Push-Location (Join-Path $root "go")
try {
    & go build ./...
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    & $gomobile bind `
        "-target=android/arm64,android/arm,android/amd64" `
        -androidapi 24 `
        -o $aar `
        .\mobile
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
} finally {
    Pop-Location
}

Push-Location $libs
try {
    & (Join-Path $JavaHome "bin\jar.exe") xf $aar classes.jar
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    Move-Item -Force classes.jar "nwt-classes.jar"
} finally {
    Pop-Location
}

Write-Host "Built $aar"
