param(
    [string]$Version = $env:PIK_VERSION,
    [string]$InstallDir = $(if ($env:PIK_INSTALL_DIR) { $env:PIK_INSTALL_DIR } else { Join-Path $env:USERPROFILE ".pik\bin" }),
    [string]$Repo = $(if ($env:PIK_GITHUB_REPO) { $env:PIK_GITHUB_REPO } else { "Onion99/pik" }),
    [switch]$NoModifyPath
)

$ErrorActionPreference = "Stop"

try {
    [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
} catch {
    # PowerShell 7+ enables TLS 1.2/1.3 by default.
}

if (-not $Version) {
    $release = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo/releases/latest" -Headers @{ "User-Agent" = "pik-installer" }
    $tag = $release.tag_name
    if (-not $tag) {
        throw "Could not resolve latest release tag from https://github.com/$Repo/releases"
    }
} else {
    $tag = if ($Version.StartsWith("v")) { $Version } else { "v$Version" }
}

$ver = if ($tag -match '^v\d') { $tag.Substring(1) } else { $tag }
$archiveName = "pik-$ver-windows-x64.zip"
$baseUrl = "https://github.com/$Repo/releases/download/$tag"

$tmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("pik-install-" + [System.Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $tmpDir -Force | Out-Null

try {
    $archivePath = Join-Path $tmpDir $archiveName
    $sumsPath = Join-Path $tmpDir "SHA256SUMS.txt"

    Write-Host "Downloading $archiveName ($tag)..." -ForegroundColor Cyan
    Invoke-WebRequest -Uri "$baseUrl/$archiveName" -OutFile $archivePath -UseBasicParsing
    Invoke-WebRequest -Uri "$baseUrl/SHA256SUMS.txt" -OutFile $sumsPath -UseBasicParsing

    $expectedLine = Get-Content -LiteralPath $sumsPath | Where-Object { $_ -match ("\s+" + [Regex]::Escape($archiveName) + "$") } | Select-Object -First 1
    if (-not $expectedLine) {
        throw "Checksum entry for $archiveName not found in SHA256SUMS.txt"
    }
    $expectedHash = ($expectedLine.Trim() -split '\s+')[0].ToLowerInvariant()
    $actualHash = (Get-FileHash -LiteralPath $archivePath -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actualHash -ne $expectedHash) {
        throw "SHA-256 mismatch for $archiveName (expected $expectedHash, actual $actualHash)"
    }

    $extractDir = Join-Path $tmpDir "extracted"
    Expand-Archive -LiteralPath $archivePath -DestinationPath $extractDir -Force

    $installer = Join-Path $extractDir "pik-$ver-windows-x64\install.ps1"
    if (-not (Test-Path -LiteralPath $installer)) {
        throw "install.ps1 not found inside $archiveName"
    }

    $params = @{ InstallDir = $InstallDir }
    if ($NoModifyPath -or $env:PIK_NO_MODIFY_PATH -eq "1") {
        $params["NoModifyPath"] = $true
    }
    & $installer @params
} finally {
    if (Test-Path -LiteralPath $tmpDir) {
        Remove-Item -LiteralPath $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}
