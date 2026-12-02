[CmdletBinding()]
param(
    [switch]$Clear
)

$ErrorActionPreference = "Stop"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = (Resolve-Path (Join-Path $ScriptDir "..\..")).Path
$AutoDir = Join-Path $RepoRoot ".auto-loop"
$StopFile = Join-Path $AutoDir "STOP"

if ($Clear) {
    if (Test-Path $StopFile) {
        Remove-Item $StopFile -Force
        Write-Host "Cleared stop sentinel: $StopFile"
    } else {
        Write-Host "No stop sentinel found at: $StopFile"
    }
    exit 0
}

New-Item -ItemType Directory -Force -Path $AutoDir | Out-Null
"stop requested at $(Get-Date -Format o)" | Set-Content -Path $StopFile -Encoding UTF8
Write-Host "Created stop sentinel: $StopFile (active loop will exit cleanly after current iteration)."

