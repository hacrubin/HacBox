param(
    [Parameter(Mandatory = $true)]
    [string]$StageDir,
    [Parameter(Mandatory = $true)]
    [string]$Version,
    [Parameter(Mandatory = $true)]
    [string]$OutFile,
    [string]$IconPath = ''
)

$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot
$wixProj = Join-Path $repoRoot 'desktop\installer\windows\HacBox.wixproj'
$resolvedStage = (Resolve-Path $StageDir).Path.TrimEnd('\')

if ([string]::IsNullOrWhiteSpace($IconPath)) {
    $IconPath = Join-Path $repoRoot 'desktop\build\icon.ico'
}
$resolvedIcon = (Resolve-Path $IconPath).Path

$cleanVersion = $Version.Trim().TrimStart('v', 'V')
if ($cleanVersion -match '^(\d+\.\d+\.\d+(?:\.\d+)?)') {
    $msiVersion = $Matches[1]
} else {
    throw "Invalid release version for MSI: $Version"
}

foreach ($required in @(
    'HacBox.exe',
    'hacbox-cli.exe',
    'resources\bin\hacbox-core.exe',
    'resources\bin\WinDivert.dll',
    'resources\bin\WinDivert64.sys'
)) {
    $p = Join-Path $resolvedStage $required
    if (-not (Test-Path -LiteralPath $p -PathType Leaf)) {
        throw "MSI stage missing required file: $p"
    }
}

$outFull = [System.IO.Path]::GetFullPath($OutFile)
$outParent = Split-Path -Parent $outFull
New-Item -ItemType Directory -Force -Path $outParent | Out-Null

$buildOutDir = Join-Path $outParent 'msi-build-out'
$buildObjDir = Join-Path $outParent 'msi-build-obj'
if (Test-Path $buildOutDir) { Remove-Item -Recurse -Force $buildOutDir }
if (Test-Path $buildObjDir) { Remove-Item -Recurse -Force $buildObjDir }

Write-Host "[HacBox MSI] Building $outFull (AppVersion=$cleanVersion, MsiVersion=$msiVersion)..."
& dotnet build $wixProj `
    -c Release `
    "-p:StageDir=$resolvedStage" `
    "-p:AppVersion=$cleanVersion" `
    "-p:MsiVersion=$msiVersion" `
    "-p:IconPath=$resolvedIcon" `
    "-p:BaseIntermediateOutputPath=$buildObjDir\" `
    "-p:OutputPath=$buildOutDir\"

if ($LASTEXITCODE -ne 0) {
    throw "dotnet build failed for HacBox.wixproj (exit $LASTEXITCODE)"
}

$builtMsi = Get-ChildItem -Path $buildOutDir -Filter '*.msi' -Recurse | Select-Object -First 1
if (-not $builtMsi) {
    throw "WiX build succeeded but no .msi output was found under $buildOutDir"
}

Copy-Item -LiteralPath $builtMsi.FullName -Destination $outFull -Force
Remove-Item -Recurse -Force $buildOutDir, $buildObjDir -ErrorAction SilentlyContinue

$sizeMb = [math]::Round((Get-Item -LiteralPath $outFull).Length / 1MB, 2)
Write-Host "[HacBox MSI] Built $outFull ($sizeMb MB)"
