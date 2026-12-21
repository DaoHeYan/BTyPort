[CmdletBinding()]
param([Parameter(Mandatory)][string]$InstallerPath)

$ErrorActionPreference = 'Stop'
$installer = (Resolve-Path -LiteralPath $InstallerPath).Path
$helperRoot = Split-Path $PSScriptRoot -Parent
[xml]$project = Get-Content -LiteralPath (Join-Path $helperRoot 'BTyPortHelper.csproj')
$version = [string]$project.Project.PropertyGroup.Version
$registryPath = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\{61168F70-976D-4079-A99F-1BE10EA9D7C5}_is1'
$defaultInstallDir = Join-Path ([Environment]::GetFolderPath('LocalApplicationData')) 'Programs/BTyPort Helper'
# A missing uninstall entry does not prove this account has no real installation.
if ((Test-Path -LiteralPath $registryPath) -or
    (Test-Path -LiteralPath (Join-Path $defaultInstallDir 'BTyPortHelper.exe')) -or
    @(Get-ChildItem -LiteralPath $defaultInstallDir -Filter 'unins*.dat' -File -ErrorAction SilentlyContinue).Count -gt 0) {
    throw 'A real Helper installation exists. Use a clean Windows account for this smoke test.'
}
if (Get-Process BTyPortHelper -ErrorAction SilentlyContinue) { throw 'Exit Helper before testing the installer.' }

$testRoot = Join-Path $helperRoot ('obj/installer-smoke-' + [Guid]::NewGuid().ToString('N'))
$installDir = Join-Path $testRoot 'installation'
$uninstaller = Join-Path $installDir 'unins000.exe'
New-Item -ItemType Directory -Path $testRoot | Out-Null
$allowedFile = Join-Path ([Environment]::GetFolderPath('ApplicationData')) 'BTyPort/allowed.txt'
$allowedHash = if (Test-Path -LiteralPath $allowedFile) { (Get-FileHash -LiteralPath $allowedFile).Hash } else { $null }

function Invoke-Setup([string]$File, [string[]]$Arguments) {
    $process = Start-Process -FilePath $File -ArgumentList $Arguments -WindowStyle Hidden -PassThru -Wait
    if ($process.ExitCode -ne 0) { throw "Installer process failed: $($process.ExitCode)" }
}

try {
    # Test the real installer without launching Helper or creating user-facing shortcuts.
    foreach ($pass in @('install', 'upgrade')) {
        Invoke-Setup $installer @('/VERYSILENT', '/SUPPRESSMSGBOXES', '/NORESTART', '/NOICONS', '/TASKS=""',
            ('/DIR="' + $installDir + '"'), ('/LOG="' + (Join-Path $testRoot "$pass.log") + '"'))
        $installedExe = Join-Path $installDir 'BTyPortHelper.exe'
        $publishedExe = Join-Path $helperRoot "publish/$version/win-x64/BTyPortHelper.exe"
        if ((Get-FileHash -LiteralPath $installedExe).Hash -ne (Get-FileHash -LiteralPath $publishedExe).Hash) {
            throw 'Installed EXE differs from the published EXE.'
        }
        $entry = Get-ItemProperty -LiteralPath $registryPath
        if ($entry.DisplayVersion -ne $version -or $entry.InstallLocation.TrimEnd('\') -ne $installDir.TrimEnd('\')) {
            throw 'Incorrect per-user uninstall registration.'
        }
        Write-Output "PASS $pass payload hash and uninstall registration"
    }
}
finally {
    if (Test-Path -LiteralPath $uninstaller) {
        Invoke-Setup $uninstaller @('/VERYSILENT', '/SUPPRESSMSGBOXES', '/NORESTART',
            ('/LOG="' + (Join-Path $testRoot 'uninstall.log') + '"'))
    }
}
if (Test-Path -LiteralPath (Join-Path $installDir 'BTyPortHelper.exe')) { throw 'Uninstall left the application EXE behind.' }
if (Test-Path -LiteralPath $registryPath) { throw 'Uninstall registration was not removed.' }
$afterHash = if (Test-Path -LiteralPath $allowedFile) { (Get-FileHash -LiteralPath $allowedFile).Hash } else { $null }
if ($allowedHash -ne $afterHash) { throw 'User trust data was changed.' }
Write-Output 'PASS uninstall and preservation of user trust data'
Write-Output "Logs: $testRoot"
