$ErrorActionPreference = "Stop"

function Resolve-ValidJavaHome {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
        return $env:JAVA_HOME
    }

    $candidates = @()
    $javaCmd = Get-Command java -ErrorAction SilentlyContinue
    if ($javaCmd -and $javaCmd.Source) {
        $binDir = Split-Path -Parent $javaCmd.Source
        $fromPath = Split-Path -Parent $binDir
        if ($fromPath -and (Test-Path (Join-Path $fromPath "bin\java.exe"))) {
            $candidates += $fromPath
        }
    }

    $searchRoots = @(
        (Join-Path $env:USERPROFILE ".jdks"),
        "C:\Program Files\Java",
        "C:\Program Files\Eclipse Adoptium",
        "C:\Program Files\Microsoft"
    )
    foreach ($root in $searchRoots) {
        if (Test-Path $root) {
            Get-ChildItem -Path $root -Directory -ErrorAction SilentlyContinue |
                Sort-Object Name -Descending |
                ForEach-Object {
                    if (Test-Path (Join-Path $_.FullName "bin\java.exe")) {
                        $candidates += $_.FullName
                    }
                }
        }
    }

    foreach ($cand in ($candidates | Select-Object -Unique)) {
        $javaExe = Join-Path $cand "bin\java.exe"
        $prevEap = $ErrorActionPreference
        try {
            $ErrorActionPreference = "Continue"
            $verLine = (& $javaExe -version 2>&1 | Select-Object -First 1) | Out-String
        } finally {
            $ErrorActionPreference = $prevEap
        }
        if ($verLine -match '"(\d+)') {
            $major = [int]$Matches[1]
            if ($major -ge 17) {
                return $cand
            }
        }
    }
    return ($candidates | Select-Object -First 1)
}

$resolvedJavaHome = Resolve-ValidJavaHome
if ($env:JAVA_HOME -and ($resolvedJavaHome -ne $env:JAVA_HOME)) {
    Write-Warning "JAVA_HOME ('$env:JAVA_HOME') is invalid; using '$resolvedJavaHome' for this build."
    $env:JAVA_HOME = $resolvedJavaHome
} elseif (-not $env:JAVA_HOME -and $resolvedJavaHome) {
    $env:JAVA_HOME = $resolvedJavaHome
}

$repoRoot = Split-Path -Parent $PSScriptRoot
Write-Host "Building and installing standalone 'pik' & 'piktest' CLI..." -ForegroundColor Cyan
& (Join-Path $repoRoot "gradlew.bat") -p $repoRoot installPik
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$pikBin = Join-Path $env:USERPROFILE ".pik\bin"
$currentUserPath = [Environment]::GetEnvironmentVariable("Path", "User")
$entries = @()
if ($currentUserPath) {
    $entries = $currentUserPath.Split(';') | Where-Object { $_ -ne "" }
}

$alreadyPresent = $entries | Where-Object { $_.TrimEnd('\') -ieq $pikBin.TrimEnd('\') }
if (-not $alreadyPresent) {
    $nextPath = if ($currentUserPath) { "$currentUserPath;$pikBin" } else { $pikBin }
    [Environment]::SetEnvironmentVariable("Path", $nextPath, "User")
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
        # Best-effort broadcast
    }
    Write-Host "Added '$pikBin' to User PATH." -ForegroundColor Green
} else {
    Write-Host "'$pikBin' is already in User PATH." -ForegroundColor Green
}

if (($env:Path.Split(';') | Where-Object { $_.TrimEnd('\') -ieq $pikBin.TrimEnd('\') }).Count -eq 0) {
    $env:Path = "$env:Path;$pikBin"
}

Write-Host ""
Write-Host "Done! Open a new terminal (or run directly now):" -ForegroundColor Green
Write-Host "  pik                  # Launch interactive TUI"
Write-Host "  pik --demo           # Launch offline demo TUI (no API key needed)"
Write-Host "  pik --help           # CLI usage"
Write-Host "  piktest              # Fast JVM tests across all 7 modules"
Write-Host "  piktest tui          # Fast TUI tests"
Write-Host "  piktest watch        # Continuous watch mode on file save"
