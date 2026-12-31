param(
    [string]$InstallDir = (Join-Path $env:USERPROFILE ".pik\bin"),
    [string]$CliRoot = (Join-Path $env:USERPROFILE ".pik\cli"),
    [switch]$NoModifyPath
)

$ErrorActionPreference = "Stop"

$srcLib = Join-Path $PSScriptRoot "lib"
if (-not (Test-Path -LiteralPath $srcLib)) {
    throw "JVM lib directory not found next to install.ps1 ($srcLib)"
}

$releaseName = Split-Path -Leaf $PSScriptRoot
$releaseLib = Join-Path $CliRoot ("releases\" + $releaseName + "\lib")
New-Item -ItemType Directory -Path $InstallDir -Force | Out-Null
New-Item -ItemType Directory -Path $releaseLib -Force | Out-Null

Get-ChildItem -LiteralPath $releaseLib -Filter "*.jar" -ErrorAction SilentlyContinue | Remove-Item -Force -ErrorAction SilentlyContinue
Copy-Item -Path (Join-Path $srcLib "*.jar") -Destination $releaseLib -Force

# Remove any native pik.exe in the same bin dir so PATHEXT (.EXE before .CMD) does not shadow pik.cmd
$nativeExe = Join-Path $InstallDir "pik.exe"
if (Test-Path -LiteralPath $nativeExe) {
    Remove-Item -LiteralPath $nativeExe -Force -ErrorAction SilentlyContinue
}

$cmdContent = @"
@echo off
setlocal
set "PIK_LIB=$releaseLib"
set "JAVA_EXE=java"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
chcp 65001 >nul 2>nul
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%PIK_LIB%\*" dev.pik.coding.cli.MainKt %*
exit /b %ERRORLEVEL%
"@ + "`r`n"
[System.IO.File]::WriteAllText((Join-Path $InstallDir "pik.cmd"), $cmdContent, (New-Object System.Text.UTF8Encoding($false)))

$unixLib = $releaseLib.Replace('\', '/')
$shContent = @"
#!/usr/bin/env sh
set -e
PIK_LIB="$unixLib"
if [ -n "`${JAVA_HOME:-}" ] && [ -x "`${JAVA_HOME}/bin/java" ]; then
  JAVA_EXE="`${JAVA_HOME}/bin/java"
else
  JAVA_EXE="java"
fi
exec "`$JAVA_EXE" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "`$PIK_LIB/*" dev.pik.coding.cli.MainKt "`$@"
"@ + "`n"
[System.IO.File]::WriteAllText((Join-Path $InstallDir "pik"), $shContent, (New-Object System.Text.UTF8Encoding($false)))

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

$pikCmd = Join-Path $InstallDir "pik.cmd"
$hasJava = ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) -or (Get-Command java -ErrorAction SilentlyContinue)
if (-not $hasJava) {
    Write-Warning "Java 17+ was not found in PATH or JAVA_HOME. Install JDK/JRE 17+ (or use the standalone native windows-x64 package)."
    Write-Host "Installed JVM launcher to $pikCmd" -ForegroundColor Cyan
} else {
    $ver = (& $pikCmd --version | Out-String).Trim()
    Write-Host "Installed $ver (JVM) to $pikCmd" -ForegroundColor Cyan
}

Write-Host ""
Write-Host "Open a new terminal (or run directly in this shell):" -ForegroundColor Green
Write-Host "  pik          # Launch interactive Pik TUI"
Write-Host "  pik --demo   # Launch offline demo TUI (no API key needed)"
Write-Host "  pik --help   # CLI usage"
