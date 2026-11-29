$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$output = Join-Path $root "clients\android\app\src\main\jniLibs"
Push-Location $root
try {
    cargo ndk --platform 30 -t arm64-v8a -t armeabi-v7a -t x86_64 -o $output build -p ana-mobile --release --locked
} finally {
    Pop-Location
}
