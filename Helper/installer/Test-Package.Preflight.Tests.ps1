[CmdletBinding()]
param([string]$PackageScript = (Join-Path $PSScriptRoot 'Test-Package.ps1'))

$ErrorActionPreference = 'Stop'
$cases = @(
    @{ Name = 'missing registry with existing EXE'; Registry = $false; Exe = $true; Logs = $false; Refuse = $true },
    @{ Name = 'missing registry with remaining uninstall log'; Registry = $false; Exe = $false; Logs = $true; Refuse = $true },
    @{ Name = 'existing registry'; Registry = $true; Exe = $false; Logs = $false; Refuse = $true },
    @{ Name = 'clean account proceeds to process check'; Registry = $false; Exe = $false; Logs = $false; Refuse = $false }
)
foreach ($case in $cases) {
    & {
        param($scenario, $scriptPath)
        # Intercept discovery and stop before any install, registry write or file creation.
        function Test-Path {
            param([string]$LiteralPath)
            if ($LiteralPath -like 'HKCU:*61168F70*') { return $scenario.Registry }
            if ((Split-Path $LiteralPath -Leaf) -eq 'BTyPortHelper.exe') { return $scenario.Exe }
            throw "Unexpected path query: $LiteralPath"
        }
        function Get-ChildItem {
            param([string]$LiteralPath, [string]$Filter, [switch]$File, $ErrorAction)
            if ($Filter -ne 'unins*.dat' -or -not $File) { throw 'Unexpected discovery query' }
            if ($scenario.Logs) { [pscustomobject]@{ Name = 'unins001.dat' } }
        }
        function Get-Process { throw 'SAFE_STOP_AT_PROCESS_CHECK' }
        function Start-Process { throw 'Unexpected installer launch' }
        function New-Item { throw 'Unexpected filesystem mutation' }
        $expected = if ($scenario.Refuse) {
            'A real Helper installation exists. Use a clean Windows account for this smoke test.'
        } else { 'SAFE_STOP_AT_PROCESS_CHECK' }
        try {
            # Any existing file satisfies resolution; it is never launched by these tests.
            & $scriptPath -InstallerPath $scriptPath
            throw 'Expected preflight to stop'
        } catch {
            if ($_.Exception.Message -ne $expected) { throw }
        }
        'PASS ' + $scenario.Name
    } $case $PackageScript
}
'4/4 preflight scenarios passed; no installer, registry or filesystem mutations'
