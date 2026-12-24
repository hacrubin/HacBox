param(
    [string]$InstallDir = "$env:LOCALAPPDATA\Programs\HacBox",
    [string]$Profile = "release-thin",
    [string]$AppVersion = $env:HACBOX_APP_VERSION,
    [switch]$CreateShortcuts = $true,
    [switch]$SkipCore = $false,
    [switch]$SkipBuild = $false,
    [switch]$Launch = $false
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
$DesktopDir = Join-Path $RepoRoot "desktop"
$CoreDir = Join-Path $RepoRoot "core-daemon"
$UnpackedDir = Join-Path $DesktopDir "dist\win-unpacked"

if (-not $SkipBuild) {
    Write-Host "[HacBox] Building pure-Rust Rune desktop ($Profile)$(if (-not $SkipCore) { ' + Go core-daemon' })..." -ForegroundColor Cyan

    # Ensure embedded tray & app icons exist (pure Node built-ins, zero npm packages).
    $TrayIdlePng = Join-Path $DesktopDir "build\tray-idle.png"
    $AppIco = Join-Path $DesktopDir "build\icon.ico"
    if ((-not (Test-Path $TrayIdlePng)) -or (-not (Test-Path $AppIco))) {
        Write-Host "[HacBox] Generating desktop icon assets..." -ForegroundColor Cyan
        node (Join-Path $DesktopDir "scripts\generate-icons.mjs")
        if ($LASTEXITCODE -ne 0) { throw "generate-icons.mjs failed" }
    }

    $resolvedAppVersion = if ($AppVersion) { $AppVersion.Trim().TrimStart('v', 'V') } else { "" }
    if (-not $resolvedAppVersion) {
        $cargoToml = Get-Content -Raw (Join-Path $DesktopDir "Cargo.toml")
        if ($cargoToml -match '(?ms)\[workspace\.package\].*?^version\s*=\s*"([^"]+)"') {
            $resolvedAppVersion = $Matches[1]
        }
    }

    $CoreOutDir = Join-Path $DesktopDir "resources\bin"
    $CoreExe = Join-Path $CoreOutDir "hacbox-core.exe"
    New-Item -ItemType Directory -Path $CoreOutDir -Force | Out-Null

    if (-not $SkipCore) {
        $goMod = Get-Content -Raw (Join-Path $CoreDir "go.mod")
        $singBoxVer = "1.14.6"
        if ($goMod -match 'github\.com/sagernet/sing-box\s+v([^\s]+)') {
            $singBoxVer = $Matches[1]
        }
        $tags = "with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api,with_openvpn,with_openconnect,with_tailscale"
        $ldflags = "-s -w -X runtime.godebugDefault=multipathtcp=0,tlssha1=1,tlsmlkem=0 -X github.com/sagernet/sing-box/constant.Version=$singBoxVer"

        Write-Host "[HacBox] Building core-daemon (sing-box v$singBoxVer, windows/amd64)..." -ForegroundColor Cyan
        Push-Location $CoreDir
        $prevTargetOs = $env:HACBOX_TARGET_OS
        $prevTargetArch = $env:HACBOX_TARGET_ARCH
        $prevCgo = $env:CGO_ENABLED
        $prevGoOs = $env:GOOS
        $prevGoArch = $env:GOARCH
        $prevCoreAppVersion = $env:HACBOX_APP_VERSION
        try {
            $env:HACBOX_TARGET_OS = "windows"
            $env:HACBOX_TARGET_ARCH = "amd64"
            $env:CGO_ENABLED = "0"
            if ($resolvedAppVersion) {
                $env:HACBOX_APP_VERSION = $resolvedAppVersion
            }
            Remove-Item Env:GOOS -ErrorAction SilentlyContinue
            Remove-Item Env:GOARCH -ErrorAction SilentlyContinue

            go run ..\scripts\with_clash_names.go go build -trimpath -ldflags $ldflags -tags $tags -o $CoreExe ./cmd/hacbox-core
            if ($LASTEXITCODE -ne 0) { throw "go build core-daemon failed" }
        }
        finally {
            $env:HACBOX_TARGET_OS = $prevTargetOs
            $env:HACBOX_TARGET_ARCH = $prevTargetArch
            $env:CGO_ENABLED = $prevCgo
            $env:GOOS = $prevGoOs
            $env:GOARCH = $prevGoArch
            if ($null -eq $prevCoreAppVersion) {
                Remove-Item Env:HACBOX_APP_VERSION -ErrorAction SilentlyContinue
            } else {
                $env:HACBOX_APP_VERSION = $prevCoreAppVersion
            }
            Pop-Location
        }
    }

    Write-Host "[HacBox] Syncing patched Rune checkout..." -ForegroundColor Cyan
    & (Join-Path $DesktopDir "scripts\sync-rune-patch.ps1")
    if ($LASTEXITCODE -ne 0) { throw "sync-rune-patch.ps1 failed" }

    Write-Host "[HacBox] Building hacbox-desktop (cargo --profile $Profile$(if ($resolvedAppVersion) { ", v$resolvedAppVersion" }))..." -ForegroundColor Cyan
    Push-Location $DesktopDir
    $prevAppVersion = $env:HACBOX_APP_VERSION
    try {
        if ($resolvedAppVersion) {
            $env:HACBOX_APP_VERSION = $resolvedAppVersion
        }
        cargo build --manifest-path (Join-Path $DesktopDir "Cargo.toml") --profile $Profile -p hacbox-desktop
        if ($LASTEXITCODE -ne 0) { throw "cargo build hacbox-desktop failed" }
    }
    finally {
        if ($null -eq $prevAppVersion) {
            Remove-Item Env:HACBOX_APP_VERSION -ErrorAction SilentlyContinue
        } else {
            $env:HACBOX_APP_VERSION = $prevAppVersion
        }
        Pop-Location
    }

    $CargoTargetRoot = if ($env:CARGO_TARGET_DIR) { $env:CARGO_TARGET_DIR } else { Join-Path $DesktopDir "target" }
    $BuiltDesktopExe = Join-Path $CargoTargetRoot "$Profile\hacbox-desktop.exe"
    if (-not (Test-Path $BuiltDesktopExe)) {
        throw "Expected built binary not found at $BuiltDesktopExe"
    }

    # Stage portable bundle layout matching desktop-release.yml & WindowsNativeUpdateApplier (HacBox.exe).
    if (Test-Path $UnpackedDir) {
        Remove-Item -Path $UnpackedDir -Recurse -Force
    }
    $StageBin = Join-Path $UnpackedDir "resources\bin"
    $StageRulesets = Join-Path $UnpackedDir "resources\rulesets"
    $StageIcons = Join-Path $UnpackedDir "resources\icons"
    $StageLicenses = Join-Path $UnpackedDir "resources\licenses"
    New-Item -ItemType Directory -Path $StageBin, $StageRulesets, $StageIcons, $StageLicenses -Force | Out-Null

    Copy-Item -Path $BuiltDesktopExe -Destination (Join-Path $UnpackedDir "HacBox.exe") -Force
    if (Test-Path $CoreExe) {
        Copy-Item -Path $CoreExe -Destination (Join-Path $StageBin "hacbox-core.exe") -Force
    }

    $WinDivertDir = Join-Path $DesktopDir "resources\windivert"
    foreach ($wdFile in @("WinDivert.dll", "WinDivert64.sys", "WinDivert-LICENSE.txt")) {
        $src = Join-Path $WinDivertDir $wdFile
        if (-not (Test-Path $src)) {
            throw "Missing required WinDivert asset: $src"
        }
        Copy-Item -Path $src -Destination (Join-Path $StageBin $wdFile) -Force
    }

    $RulesetSrc = Join-Path $RepoRoot "app\src\main\assets\rulesets"
    if (Test-Path $RulesetSrc) {
        Get-ChildItem -Path $RulesetSrc -Filter "*.srs" | Copy-Item -Destination $StageRulesets -Force
    }

    $DashboardSrc = Join-Path $DesktopDir "resources\sb-dashboard"
    if (-not (Test-Path (Join-Path $DashboardSrc "index.html"))) {
        $DashboardSrc = Join-Path $RepoRoot "app\src\main\assets\sb-dashboard"
    }
    if (Test-Path (Join-Path $DashboardSrc "index.html")) {
        $StageDash = Join-Path $UnpackedDir "resources\sb-dashboard"
        New-Item -ItemType Directory -Path $StageDash -Force | Out-Null
        Copy-Item -Path (Join-Path $DashboardSrc "*") -Destination $StageDash -Recurse -Force
    }

    $LicenseSrc = Join-Path $RepoRoot "app\src\main\assets\licenses\ss-plugins.txt"
    if (Test-Path $LicenseSrc) {
        Copy-Item -Path $LicenseSrc -Destination (Join-Path $StageLicenses "ss-plugins.txt") -Force
    }

    Get-ChildItem -Path (Join-Path $DesktopDir "build") -File -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -match '^(icon|tray-).*\.(ico|png)$' } |
        Copy-Item -Destination $StageIcons -Force
}

if (-not (Test-Path (Join-Path $UnpackedDir "HacBox.exe"))) {
    throw "Expected HacBox.exe not found in $UnpackedDir"
}

# Stop running UI cleanly before replacing files (and user-mode core only when upgrading core)
Get-Process -Name "HacBox" -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
Get-Process -Name "hacbox-desktop" -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
if (-not $SkipCore) {
    Get-Process -Name "hacbox-core" -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
}
Start-Sleep -Milliseconds 400

$svc = Get-Service -Name "HacBoxCoreService" -ErrorAction SilentlyContinue
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
$svcWasRunning = ($null -ne $svc -and $svc.Status -eq 'Running')
if ($svcWasRunning -and $isAdmin -and -not $SkipCore) {
    Write-Host "[HacBox] Stopping HacBoxCoreService for clean upgrade..." -ForegroundColor Yellow
    Stop-Service -Name "HacBoxCoreService" -Force -ErrorAction SilentlyContinue
    Start-Sleep -Milliseconds 600
}

Write-Host "[HacBox] Installing to $InstallDir ..." -ForegroundColor Cyan
New-Item -ItemType Directory -Path $InstallDir -Force | Out-Null

# Clean up stale .old binaries from prior in-place upgrades
Get-ChildItem -Path (Join-Path $InstallDir "resources\bin") -Filter "*.old" -ErrorAction SilentlyContinue |
    Remove-Item -Force -ErrorAction SilentlyContinue

# If a running LocalSystem HacBoxCoreService still holds binaries open (non-admin install),
# skip overwriting hash-identical binaries, or rename changed locked files aside.
$BinDir = Join-Path $InstallDir "resources\bin"
$UnpackedBinDir = Join-Path $UnpackedDir "resources\bin"
$CoreRenamedAside = $false
$SkipLockedFiles = @()

foreach ($fname in @("hacbox-core.exe", "WinDivert.dll", "WinDivert64.sys")) {
    $dstFile = Join-Path $BinDir $fname
    $srcFile = Join-Path $UnpackedBinDir $fname
    if ((Test-Path $dstFile) -and (Test-Path $srcFile)) {
        if ($SkipCore -and $fname -eq "hacbox-core.exe") {
            $SkipLockedFiles += $fname
            continue
        }
        $sameHash = $false
        try {
            $h1 = (Get-FileHash -Algorithm SHA256 -Path $dstFile).Hash
            $h2 = (Get-FileHash -Algorithm SHA256 -Path $srcFile).Hash
            $sameHash = ($h1 -eq $h2)
        } catch { }
        if ($sameHash) {
            $SkipLockedFiles += $fname
            continue
        }
        try {
            Remove-Item -Path $dstFile -Force -ErrorAction Stop
        } catch {
            $oldName = "$fname.$([DateTimeOffset]::UtcNow.ToUnixTimeSeconds()).old"
            try {
                Move-Item -Path $dstFile -Destination (Join-Path $BinDir $oldName) -Force -ErrorAction Stop
                if ($fname -eq "hacbox-core.exe") { $CoreRenamedAside = $true }
                Write-Host "[HacBox] Running service binary moved aside ($oldName); installing updated $fname..." -ForegroundColor Yellow
            } catch {
                $SkipLockedFiles += $fname
                Write-Host "[HacBox] $fname is currently locked by service; keeping existing file in place." -ForegroundColor Yellow
            }
        }
    }
}

# Sync staged pure-Rust bundle cleanly into $InstallDir without hanging on locked files
$roboArgs = @($UnpackedDir, $InstallDir, "/E", "/R:1", "/W:1", "/NFL", "/NDL", "/NJH", "/NJS", "/NC", "/NS")
if ($SkipLockedFiles.Count -gt 0) {
    $roboArgs += "/XF"
    $roboArgs += $SkipLockedFiles
}
& robocopy @roboArgs | Out-Null
if ($LASTEXITCODE -gt 7) {
    throw "robocopy install failed with exit code $LASTEXITCODE"
}
$global:LASTEXITCODE = 0

if ($svcWasRunning -and $isAdmin -and -not $SkipCore) {
    Write-Host "[HacBox] Restarting HacBoxCoreService..." -ForegroundColor Cyan
    Start-Service -Name "HacBoxCoreService" -ErrorAction SilentlyContinue
} elseif ($CoreRenamedAside) {
    Write-Host "[HacBox] Note: HacBoxCoreService is still running the previous binary in memory; restart service or reboot to switch service to the new binary." -ForegroundColor Yellow
}

$ExePath = Join-Path $InstallDir "HacBox.exe"
$IconPath = Join-Path $InstallDir "resources\icons\icon.ico"
$ShortcutIcon = if (Test-Path $IconPath) { "$IconPath,0" } else { "$ExePath,0" }

if ($CreateShortcuts) {
    $WshShell = New-Object -ComObject WScript.Shell
    $StartMenuDir = Join-Path ([Environment]::GetFolderPath("Programs")) "HacBox"
    New-Item -ItemType Directory -Path $StartMenuDir -Force | Out-Null
    $StartLnk = $WshShell.CreateShortcut((Join-Path $StartMenuDir "HacBox.lnk"))
    $StartLnk.TargetPath = $ExePath
    $StartLnk.WorkingDirectory = $InstallDir
    $StartLnk.IconLocation = $ShortcutIcon
    $StartLnk.Description = "HacBox Proxy Client"
    $StartLnk.Save()

    $DesktopLnk = $WshShell.CreateShortcut((Join-Path ([Environment]::GetFolderPath("Desktop")) "HacBox.lnk"))
    $DesktopLnk.TargetPath = $ExePath
    $DesktopLnk.WorkingDirectory = $InstallDir
    $DesktopLnk.IconLocation = $ShortcutIcon
    $DesktopLnk.Description = "HacBox Proxy Client"
    $DesktopLnk.Save()
}

# Notify Windows Explorer to refresh cached executable/shortcut icons immediately
try {
    Add-Type -Namespace HacBoxShell -Name Native -MemberDefinition '[System.Runtime.InteropServices.DllImport("shell32.dll")] public static extern void SHChangeNotify(int wEventId, uint uFlags, System.IntPtr dwItem1, System.IntPtr dwItem2);' -ErrorAction SilentlyContinue
    [HacBoxShell.Native]::SHChangeNotify(0x08000000, 0x0000, [System.IntPtr]::Zero, [System.IntPtr]::Zero)
} catch { }
try {
    $ie4 = Join-Path $env:SystemRoot "System32\ie4uinit.exe"
    if (Test-Path $ie4) { & $ie4 -show 2>$null }
} catch { }

Write-Host "[HacBox] Installed successfully: $ExePath" -ForegroundColor Green
if ($Launch -and (Test-Path $ExePath)) {
    Start-Process -FilePath $ExePath -WorkingDirectory $InstallDir
}
