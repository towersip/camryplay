<#
.SYNOPSIS
生成与 DiPlay-for-Camry v1 协议完全兼容的 CamryPlay 在线更新清单（latest.json + SHA256SUMS.txt）。

.EXAMPLE
.\make-manifest.ps1 `
  -ApkPath ..\CamryPlay-0.2.17-selfbuilt.apk `
  -Version 0.2.17 `
  -VersionCode 55 `
  -Channel stable `
  -DownloadBaseUrl https://dl.example.com/apps/camryplay/android/stable/0.2.17 `
  -FallbackBaseUrl https://r2.example.com/apps/camryplay/android/stable/0.2.17 `
  -ReleaseNotes "1. 新增在线升级功能`n2. 优化无线连接稳定性"
#>
param(
    [Parameter(Mandatory = $true)][string]$ApkPath,
    [Parameter(Mandatory = $true)][string]$Version,
    [Parameter(Mandatory = $true)][long]$VersionCode,
    [ValidateSet("stable", "beta", "alpha")][string]$Channel = "stable",
    [string]$AppId = "camryplay",
    [Parameter(Mandatory = $true)][string]$DownloadBaseUrl,
    [string]$FallbackBaseUrl = "",
    [string]$ReleaseNotes = "",
    [switch]$Mandatory,
    [string]$OutDir = ".\dist"
)

$ErrorActionPreference = 'Stop'
if (-not (Test-Path $ApkPath)) { throw "APK 不存在: $ApkPath" }

$apkFile = Get-Item $ApkPath
$apkName = $apkFile.Name
$sha256 = (Get-FileHash $apkFile.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
$size = $apkFile.Length

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$base = $DownloadBaseUrl.TrimEnd('/')
$encodedName = [Uri]::EscapeDataString($apkName)

$artifact = [ordered]@{
    name         = $apkName
    arch         = "armeabi-v7a"
    url          = "$base/$encodedName"
    checksumsUrl = "$base/SHA256SUMS.txt"
    sha256       = $sha256
    size         = $size
}

if (-not [string]::IsNullOrWhiteSpace($FallbackBaseUrl)) {
    $fb = $FallbackBaseUrl.TrimEnd('/')
    $artifact.fallbackUrl = "$fb/$encodedName"
    $artifact.fallbackChecksumsUrl = "$fb/SHA256SUMS.txt"
}

$manifest = [ordered]@{
    schemaVersion = 1
    appId         = $AppId
    platform      = "android"
    channel       = $Channel
    version       = $Version
    versionName   = $Version
    versionCode   = $VersionCode
    publishedAt   = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    mandatory     = [bool]$Mandatory
    releaseNotes  = $ReleaseNotes
    artifacts     = @($artifact)
}

$sumsPath = Join-Path $OutDir "SHA256SUMS.txt"
$manifestPath = Join-Path $OutDir "latest.json"
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)

[System.IO.File]::WriteAllText($sumsPath, "$sha256  $apkName`n", $utf8NoBom)
[System.IO.File]::WriteAllText($manifestPath, ($manifest | ConvertTo-Json -Depth 6) + "`n", $utf8NoBom)

Write-Host "已生成:"
Write-Host "  $manifestPath"
Write-Host "  $sumsPath"
Write-Host "  SHA-256: $sha256 ($size bytes)"
