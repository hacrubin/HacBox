param(
    [switch]$Force
)

$ErrorActionPreference = "Stop"

$RuneRepoUrl = "https://github.com/anomalyco/rune.git"
$RuneRev = "0e5f8f964e8aec95c4381af0bb019e2b6d19f865"

$DesktopDir = Split-Path -Parent $PSScriptRoot
$PatchFile = Join-Path $DesktopDir "patches\rune-win32-vulkan.patch"
$DestDir = Join-Path $DesktopDir ".rune-patched"
$StampFile = Join-Path $DestDir ".hacbox-patch-stamp"

if (-not (Test-Path $PatchFile)) {
    throw "Missing Rune patch file: $PatchFile"
}

$PatchHash = (Get-FileHash -Path $PatchFile -Algorithm SHA256).Hash.ToLowerInvariant()
$ExpectedStamp = "$RuneRev $PatchHash"

function Invoke-Git {
    param([string[]]$ArgsList)
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        & git @ArgsList | Out-Host
        return $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
}

function Test-GitCommit {
    param([string]$RepoPath, [string]$Rev)
    if (-not (Test-Path $RepoPath)) { return $false }
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        & git -C $RepoPath cat-file -e "$Rev^{commit}" 2>$null
        return ($LASTEXITCODE -eq 0)
    } finally {
        $ErrorActionPreference = $prev
    }
}

# Fast idempotent check: skip if HEAD, stamp, and applied patch all match.
if ((-not $Force) -and (Test-Path (Join-Path $DestDir ".git")) -and (Test-Path $StampFile)) {
    $currentStamp = (Get-Content -Raw -Path $StampFile).Trim()
    if ($currentStamp -eq $ExpectedStamp) {
        $prev = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        try {
            $headRev = (& git -C $DestDir rev-parse HEAD 2>$null)
            $headOk = ($LASTEXITCODE -eq 0) -and ($headRev.Trim() -eq $RuneRev)
            if ($headOk) {
                & git -C $DestDir apply --check --reverse $PatchFile 2>$null
                if ($LASTEXITCODE -eq 0) {
                    Write-Host "[sync-rune-patch] Up to date ($($RuneRev.Substring(0, 8)), patch $($PatchHash.Substring(0, 12)))."
                    exit 0
                }
            }
        } finally {
            $ErrorActionPreference = $prev
        }
    }
}

# Resolve optional local seed repository (RUNE_SOURCE_SEED or Cargo's local git db) to avoid re-downloading.
$SeedRepo = $null
if ($env:RUNE_SOURCE_SEED -and (Test-GitCommit -RepoPath $env:RUNE_SOURCE_SEED -Rev $RuneRev)) {
    $SeedRepo = $env:RUNE_SOURCE_SEED
} else {
    $cargoHome = if ($env:CARGO_HOME) { $env:CARGO_HOME } else { Join-Path $HOME ".cargo" }
    $gitDbDir = Join-Path $cargoHome "git\db"
    if (Test-Path $gitDbDir) {
        $candidates = Get-ChildItem -Path $gitDbDir -Directory -Filter "rune-*" -ErrorAction SilentlyContinue
        foreach ($cand in $candidates) {
            if (Test-GitCommit -RepoPath $cand.FullName -Rev $RuneRev) {
                $SeedRepo = $cand.FullName
                break
            }
        }
    }
}

if (-not (Test-Path (Join-Path $DestDir ".git"))) {
    if (Test-Path $DestDir) {
        Remove-Item -Path $DestDir -Recurse -Force
    }
    New-Item -ItemType Directory -Path $DestDir -Force | Out-Null
    if ((Invoke-Git @("init", "-q", $DestDir)) -ne 0) {
        throw "git init failed for $DestDir"
    }
    if ((Invoke-Git @("-C", $DestDir, "config", "core.autocrlf", "false")) -ne 0) {
        throw "git config core.autocrlf failed"
    }
    if ((Invoke-Git @("-C", $DestDir, "remote", "add", "origin", $RuneRepoUrl)) -ne 0) {
        throw "git remote add failed"
    }
} else {
    $null = Invoke-Git @("-C", $DestDir, "config", "core.autocrlf", "false")
}

if (-not (Test-GitCommit -RepoPath $DestDir -Rev $RuneRev)) {
    if ($SeedRepo) {
        Write-Host "[sync-rune-patch] Fetching $RuneRev from local seed ($SeedRepo)..."
        if ((Invoke-Git @("-C", $DestDir, "fetch", "--no-tags", $SeedRepo, $RuneRev)) -ne 0) {
            throw "git fetch from local seed $SeedRepo failed"
        }
    } else {
        Write-Host "[sync-rune-patch] Fetching $RuneRev from $RuneRepoUrl..."
        if ((Invoke-Git @("-C", $DestDir, "fetch", "--depth=1", "--no-tags", "origin", $RuneRev)) -ne 0) {
            throw "git fetch $RuneRev from $RuneRepoUrl failed"
        }
    }
}

Write-Host "[sync-rune-patch] Resetting $DestDir to $RuneRev and applying patch..."
if ((Invoke-Git @("-C", $DestDir, "checkout", "--force", "--detach", $RuneRev)) -ne 0) {
    throw "git checkout $RuneRev failed"
}
if ((Invoke-Git @("-C", $DestDir, "reset", "--hard", $RuneRev)) -ne 0) {
    throw "git reset --hard $RuneRev failed"
}
if ((Invoke-Git @("-C", $DestDir, "clean", "-fdx")) -ne 0) {
    throw "git clean -fdx failed"
}
if ((Invoke-Git @("-C", $DestDir, "apply", "--whitespace=nowarn", $PatchFile)) -ne 0) {
    throw "git apply failed for $PatchFile"
}

$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($StampFile, "$ExpectedStamp`n", $utf8NoBom)
Write-Host "[sync-rune-patch] Materialized $DestDir ($($RuneRev.Substring(0, 8)) + patch $($PatchHash.Substring(0, 12)))."
