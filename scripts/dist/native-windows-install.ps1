param(
    [string]$InstallDir = (Join-Path $env:USERPROFILE ".pik\bin"),
    [switch]$NoModifyPath
)

$ErrorActionPreference = "Stop"

$srcExe = Join-Path $PSScriptRoot "pik.exe"
if (-not (Test-Path -LiteralPath $srcExe)) {
    throw "Native pik.exe not found next to install.ps1 ($srcExe)"
}

New-Item -ItemType Directory -Path $InstallDir -Force | Out-Null

# Remove legacy JVM launchers in the same bin dir so `pik` unambiguously invokes pik.exe
foreach ($legacy in @("pik.cmd", "pik")) {
    $legacyPath = Join-Path $InstallDir $legacy
    if (Test-Path -LiteralPath $legacyPath) {
        Remove-Item -LiteralPath $legacyPath -Force -ErrorAction SilentlyContinue
    }
}

$destExe = Join-Path $InstallDir "pik.exe"
$tmpExe = Join-Path $InstallDir (".pik.{0}.tmp.exe" -f $PID)
try {
    Copy-Item -LiteralPath $srcExe -Destination $tmpExe -Force
    try {
        Move-Item -LiteralPath $tmpExe -Destination $destExe -Force
    } catch {
        throw "Could not replace '$destExe'. Close any running 'pik' terminal session and re-run install.ps1. ($($_.Exception.Message))"
    }
} finally {
    if (Test-Path -LiteralPath $tmpExe) {
        Remove-Item -LiteralPath $tmpExe -Force -ErrorAction SilentlyContinue
    }
}

function Add-ToUserPath {
    param([string]$TargetDir)

    $normalizedTarget = $TargetDir.TrimEnd('\', '/')
    $currentUserPath = [Environment]::GetEnvironmentVariable("Path", "User")
    $entries = @()
    if ($currentUserPath) {
        $entries = $currentUserPath.Split(';') | Where-Object { $_.Trim() -ne "" }
    }

    $alreadyPresent = $entries | Where-Object { $_.Trim().TrimEnd('\', '/') -ieq $normalizedTarget }
    if (-not $alreadyPresent) {
        $nextPath = if ($currentUserPath) { "$currentUserPath;$TargetDir" } else { $TargetDir }
        [Environment]::SetEnvironmentVariable("Path", $nextPath, "User")

        # Broadcast WM_SETTINGCHANGE so Explorer and newly opened terminals see the updated PATH immediately.
        try {
            if (-not ("PikEnvBroadcast" -as [type])) {
                Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public static class PikEnvBroadcast {
    [DllImport("user32.dll", SetLastError = true, CharSet = CharSet.Auto)]
    public static extern IntPtr SendMessageTimeout(
        IntPtr hWnd, uint Msg, UIntPtr wParam, string lParam,
        uint fuFlags, uint uTimeout, out UIntPtr lpdwResult);
}
"@
            }
            $result = [UIntPtr]::Zero
            [PikEnvBroadcast]::SendMessageTimeout([IntPtr]0xffff, 0x001A, [UIntPtr]::Zero, "Environment", 0x0002, 5000, [ref]$result) | Out-Null
        } catch {
            # Best-effort broadcast; User PATH is already persisted in registry.
        }
        Write-Host "Added '$TargetDir' to User PATH." -ForegroundColor Green
    } else {
        Write-Host "'$TargetDir' is already in User PATH." -ForegroundColor Green
    }

    $procEntries = if ($env:Path) { $env:Path.Split(';') } else { @() }
    if (($procEntries | Where-Object { $_.Trim().TrimEnd('\', '/') -ieq $normalizedTarget }).Count -eq 0) {
        $env:Path = if ($env:Path) { "$TargetDir;$env:Path" } else { $TargetDir }
    }
}

if (-not $NoModifyPath) {
    Add-ToUserPath -TargetDir $InstallDir
}

$ver = (& $destExe --version | Out-String).Trim()
if ($LASTEXITCODE -ne 0) {
    throw "Installed binary verification failed with exit code $LASTEXITCODE"
}

Write-Host ""
Write-Host "Installed $ver to $destExe" -ForegroundColor Cyan
Write-Host "Open a new terminal (or run directly in this shell):" -ForegroundColor Green
Write-Host "  pik          # Launch interactive Pik TUI"
Write-Host "  pik --demo   # Launch offline demo TUI (no API key needed)"
Write-Host "  pik --help   # CLI usage"
