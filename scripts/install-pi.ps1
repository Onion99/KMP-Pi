$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot
Write-Host "Building and installing standalone 'pi' & 'pitest' CLI..." -ForegroundColor Cyan
& (Join-Path $repoRoot "gradlew.bat") -p $repoRoot installPi
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$piBin = Join-Path $env:USERPROFILE ".pi\bin"
$currentUserPath = [Environment]::GetEnvironmentVariable("Path", "User")
$entries = @()
if ($currentUserPath) {
    $entries = $currentUserPath.Split(';') | Where-Object { $_ -ne "" }
}

$alreadyPresent = $entries | Where-Object { $_.TrimEnd('\') -ieq $piBin.TrimEnd('\') }
if (-not $alreadyPresent) {
    $nextPath = if ($currentUserPath) { "$currentUserPath;$piBin" } else { $piBin }
    [Environment]::SetEnvironmentVariable("Path", $nextPath, "User")
    Write-Host "Added '$piBin' to User PATH." -ForegroundColor Green
} else {
    Write-Host "'$piBin' is already in User PATH." -ForegroundColor Green
}

if (($env:Path.Split(';') | Where-Object { $_.TrimEnd('\') -ieq $piBin.TrimEnd('\') }).Count -eq 0) {
    $env:Path = "$env:Path;$piBin"
}

Write-Host ""
Write-Host "Done! Open a new terminal (or run directly now):" -ForegroundColor Green
Write-Host "  pi                  # Launch interactive TUI"
Write-Host "  pi --demo           # Launch offline demo TUI (no API key needed)"
Write-Host "  pi --help           # CLI usage"
Write-Host "  pitest              # Fast JVM tests across all 6 modules"
Write-Host "  pitest tui          # Fast TUI tests"
Write-Host "  pitest watch        # Continuous watch mode on file save"
