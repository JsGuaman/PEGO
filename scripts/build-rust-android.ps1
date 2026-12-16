param(
    [string]$NdkPath = "$env:LOCALAPPDATA\Android\Sdk\ndk\27.2.12479018"
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
$crateDir = Join-Path $repoRoot "pego-core"
$jniLibsDir = Join-Path $repoRoot "app\src\main\jniLibs"
$llvmBin = Join-Path $NdkPath "toolchains\llvm\prebuilt\windows-x86_64\bin"

if (-not (Test-Path $llvmBin)) {
    throw "Android NDK LLVM bin directory not found at: $llvmBin"
}

$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = Join-Path $llvmBin "aarch64-linux-android24-clang.cmd"
$env:CC_aarch64_linux_android = Join-Path $llvmBin "aarch64-linux-android24-clang.cmd"
$env:AR_aarch64_linux_android = Join-Path $llvmBin "llvm-ar.exe"
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS = "-C link-arg=-Wl,-z,max-page-size=16384"

$env:CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER = Join-Path $llvmBin "armv7a-linux-androideabi24-clang.cmd"
$env:CC_armv7_linux_androideabi = Join-Path $llvmBin "armv7a-linux-androideabi24-clang.cmd"
$env:AR_armv7_linux_androideabi = Join-Path $llvmBin "llvm-ar.exe"

$env:CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER = Join-Path $llvmBin "x86_64-linux-android24-clang.cmd"
$env:CC_x86_64_linux_android = Join-Path $llvmBin "x86_64-linux-android24-clang.cmd"
$env:AR_x86_64_linux_android = Join-Path $llvmBin "llvm-ar.exe"
$env:CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS = "-C link-arg=-Wl,-z,max-page-size=16384"

$targets = @(
    @{ Triple = "aarch64-linux-android"; Abi = "arm64-v8a" },
    @{ Triple = "armv7-linux-androideabi"; Abi = "armeabi-v7a" },
    @{ Triple = "x86_64-linux-android"; Abi = "x86_64" }
)

Push-Location $crateDir
try {
    foreach ($t in $targets) {
        Write-Host "Building pego-core for $($t.Triple) ($($t.Abi))..."
        cargo build --release --target $t.Triple
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

        $outDir = Join-Path $jniLibsDir $t.Abi
        New-Item -ItemType Directory -Force -Path $outDir | Out-Null
        Copy-Item -Force (Join-Path $crateDir "target\$($t.Triple)\release\libpego_core.so") (Join-Path $outDir "libpego_core.so")
    }
} finally {
    Pop-Location
}

Get-ChildItem -Path $jniLibsDir -Recurse -Filter "libpego_core.so" | Select-Object FullName, Length
