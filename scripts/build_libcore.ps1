param(
    [string]$Target = "android/arm64",
    [string]$AndroidHome = $env:ANDROID_HOME,
    [string]$GoRoot = $env:GOROOT,
    [string]$GoPath = $env:GOPATH
)

$ErrorActionPreference = "Stop"

# Remove Windows cmd.exe pseudo drive env vars (e.g. "=D:") that break gomobile's environ() parser
foreach ($entry in [System.Environment]::GetEnvironmentVariables().GetEnumerator()) {
    $k = [string]$entry.Key
    if ($k.StartsWith("=")) {
        [System.Environment]::SetEnvironmentVariable($k, $null, "Process")
    }
}

if (-not $AndroidHome) { $AndroidHome = $env:ANDROID_SDK_ROOT }
if (-not $AndroidHome) {
    throw "ANDROID_HOME is not set. Pass -AndroidHome <path-to-android-sdk> or set ANDROID_HOME."
}

$goExe = if ($GoRoot -and (Test-Path "$GoRoot\bin\go.exe")) {
    "$GoRoot\bin\go.exe"
} else {
    $cmd = Get-Command go -ErrorAction SilentlyContinue
    if (-not $cmd) { throw "Go toolchain not found. Install Go or pass -GoRoot <path-to-go>." }
    $cmd.Source
}
if (-not $GoRoot) {
    $GoRoot = (& $goExe env GOROOT).Trim()
}
if (-not $GoPath) {
    $GoPath = (& $goExe env GOPATH).Trim()
}

$env:ANDROID_HOME = $AndroidHome
$env:ANDROID_SDK_ROOT = $AndroidHome
$env:GOROOT = $GoRoot
$env:GOPATH = $GoPath
$env:PATH = "$GoRoot\bin;$GoPath\bin;$AndroidHome\platform-tools;$env:PATH"

$gomobileExe = if ($GoPath -and (Test-Path "$GoPath\bin\gomobile.exe")) {
    "$GoPath\bin\gomobile.exe"
} else {
    $cmd = Get-Command gomobile -ErrorAction SilentlyContinue
    if (-not $cmd) { throw "gomobile not found. Run 'go install golang.org/x/mobile/cmd/gomobile@latest' first." }
    $cmd.Source
}

$ndkDir = Get-ChildItem "$AndroidHome\ndk" -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1
if (-not $ndkDir) {
    throw "Android NDK not found under $AndroidHome\ndk"
}
$env:ANDROID_NDK_HOME = $ndkDir.FullName

$repoRoot = Split-Path -Parent $PSScriptRoot
$libcoreDir = Join-Path $repoRoot "libcore"
$outDir = Join-Path $repoRoot "app\libs"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null
$outAar = Join-Path $outDir "libcore.aar"

$tags = "with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api,with_openvpn,with_openconnect,with_tailscale,badlinkname,tfogo_checklinkname0"
$env:CGO_LDFLAGS = "-Wl,-z,max-page-size=16384"

Write-Host "Building HacBox libcore (sing-box v1.14.6, 16KB ELF aligned)..." -ForegroundColor Cyan
Write-Host "  Target: $Target"
Write-Host "  NDK:    $($ndkDir.FullName)"
Write-Host "  Output: $outAar"

Push-Location $libcoreDir
try {
    & $goExe mod tidy
    $ldflags = "-X github.com/sagernet/sing-box/constant.Version=1.14.6 -X runtime.godebugDefault=multipathtcp=0,tlssha1=1,tlsmlkem=0 -checklinkname=0 -s -w -buildid="
    & $goExe run ../scripts/with_clash_names.go $gomobileExe bind `
        -v `
        -androidapi 26 `
        -target $Target `
        -javapkg "com.hacrubin.hacbox" `
        -libname "hacboxcore" `
        -trimpath `
        -buildvcs=false `
        -ldflags $ldflags `
        -tags $tags `
        -o $outAar `
        .
    if ($LASTEXITCODE -ne 0) {
        throw "gomobile bind failed with exit code $LASTEXITCODE"
    }
    Write-Host "Built $outAar ($([math]::Round((Get-Item $outAar).Length / 1MB, 2)) MB)" -ForegroundColor Green
}
finally {
    Pop-Location
}
