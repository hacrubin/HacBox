param(
    [string]$InstallDir = "$env:LOCALAPPDATA\Programs\HacBox",
    [switch]$CreateShortcuts = $true,
    [switch]$SkipCore = $false,
    [switch]$SkipBuild = $false,
    [switch]$Launch = $false
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
$DesktopDir = Join-Path $RepoRoot "desktop"

if (-not $SkipBuild) {
Write-Host "[HacBox] Building Electron desktop bundle$(if (-not $SkipCore) { ' + Go core-daemon' })..." -ForegroundColor Cyan
Push-Location $DesktopDir
try {
    $env:ELECTRON_MIRROR = "https://npmmirror.com/mirrors/electron/"
    $env:ELECTRON_BUILDER_BINARIES_MIRROR = "https://npmmirror.com/mirrors/electron-builder-binaries/"

    npm run build:icons
    if ($LASTEXITCODE -ne 0) { throw "build:icons failed" }

    if (-not $SkipCore) {
        npm run build:core
        if ($LASTEXITCODE -ne 0) { throw "build:core failed" }
    }

    npm run typecheck
    if ($LASTEXITCODE -ne 0) { throw "typecheck failed" }

    npm run build
    if ($LASTEXITCODE -ne 0) { throw "electron-vite build failed" }

    npx electron-builder --win --dir
    if ($LASTEXITCODE -ne 0) { throw "electron-builder --win --dir failed" }
}
finally {
    Pop-Location
}
}

$UnpackedDir = Join-Path $DesktopDir "dist\win-unpacked"
if (-not (Test-Path (Join-Path $UnpackedDir "HacBox.exe"))) {
    throw "Expected HacBox.exe not found in $UnpackedDir"
}

# Stop running UI cleanly before replacing files (and user-mode core only when upgrading core)
Get-Process -Name "HacBox" -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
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

# Sync unpacked Electron bundle cleanly into $InstallDir without hanging on locked files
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
if ($CreateShortcuts) {
    $WshShell = New-Object -ComObject WScript.Shell
    $StartMenuDir = Join-Path ([Environment]::GetFolderPath("Programs")) "HacBox"
    New-Item -ItemType Directory -Path $StartMenuDir -Force | Out-Null
    $StartLnk = $WshShell.CreateShortcut((Join-Path $StartMenuDir "HacBox.lnk"))
    $StartLnk.TargetPath = $ExePath
    $StartLnk.WorkingDirectory = $InstallDir
    $StartLnk.IconLocation = "$ExePath,0"
    $StartLnk.Description = "HacBox Proxy Client"
    $StartLnk.Save()

    $DesktopLnk = $WshShell.CreateShortcut((Join-Path ([Environment]::GetFolderPath("Desktop")) "HacBox.lnk"))
    $DesktopLnk.TargetPath = $ExePath
    $DesktopLnk.WorkingDirectory = $InstallDir
    $DesktopLnk.IconLocation = "$ExePath,0"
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
