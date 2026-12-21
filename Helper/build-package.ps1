[CmdletBinding()]
param([string]$IsccPath, [switch]$NoRestore)

$ErrorActionPreference = 'Stop'
$helperRoot = $PSScriptRoot
$repoRoot = Split-Path $helperRoot -Parent
[xml]$project = Get-Content -LiteralPath (Join-Path $helperRoot 'BTyPortHelper.csproj')
$version = [string]$project.Project.PropertyGroup.Version
if ($version -notmatch '^\d+\.\d+\.\d+$') { throw 'Expected a three-part release version in the Helper project.' }

if (-not $IsccPath) {
    $compiler = Get-Command ISCC.exe -ErrorAction SilentlyContinue
    $candidates = @(
        (Join-Path $helperRoot 'obj/installer-tools/inno/ISCC.exe'),
        "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe",
        "$env:ProgramFiles\Inno Setup 7\ISCC.exe"
    )
    if ($compiler) { $IsccPath = $compiler.Source }
    else { $IsccPath = $candidates | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1 }
}
if (-not $IsccPath -or -not (Test-Path -LiteralPath $IsccPath)) {
    throw 'Inno Setup compiler not found. Install Inno Setup or pass -IsccPath with the full path to ISCC.exe.'
}

[string[]]$restoreArgs = @()
if ($NoRestore) { $restoreArgs = @('--no-restore') }
& dotnet run --project (Join-Path $repoRoot 'Helper.Tests/BTyPortHelper.Tests.csproj') -c Release @restoreArgs
if ($LASTEXITCODE -ne 0) { throw 'Helper regression tests failed.' }

$publishDir = Join-Path $helperRoot "publish/$version/win-x64"
$distDir = Join-Path $helperRoot 'dist'
& dotnet publish (Join-Path $helperRoot 'BTyPortHelper.csproj') -c Release -r win-x64 --self-contained true -o $publishDir @restoreArgs
if ($LASTEXITCODE -ne 0) { throw 'Helper publish failed.' }

New-Item -ItemType Directory -Force $distDir | Out-Null
Copy-Item -LiteralPath (Join-Path $helperRoot 'README.md'), (Join-Path $repoRoot 'LICENSE') -Destination $publishDir
& $IsccPath "/DAppVersion=$version" "/DPublishDir=$publishDir" "/DOutputDir=$distDir" (Join-Path $helperRoot 'installer/BTyPortHelper.iss')
if ($LASTEXITCODE -ne 0) { throw 'Installer compilation failed.' }

$zipPath = Join-Path $distDir "BTyPortHelper-$version-win-x64-portable.zip"
Compress-Archive -LiteralPath (Join-Path $publishDir 'BTyPortHelper.exe'), (Join-Path $publishDir 'README.md'), (Join-Path $publishDir 'LICENSE') -DestinationPath $zipPath -Force
$installerPath = Join-Path $distDir "BTyPortHelper-$version-win-x64-setup.exe"
$hashes = foreach ($artifact in @($installerPath, $zipPath)) {
    $hash = Get-FileHash -LiteralPath $artifact -Algorithm SHA256
    '{0}  {1}' -f $hash.Hash.ToLowerInvariant(), (Split-Path $artifact -Leaf)
}
$hashes | Set-Content -LiteralPath (Join-Path $distDir 'SHA256SUMS.txt') -Encoding ascii
Get-Item -LiteralPath $installerPath, $zipPath | Select-Object FullName, Length
