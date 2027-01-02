<#
.SYNOPSIS
本地一键编译、签名、生成 OTA 清单（SHA256SUMS.txt + latest.json）并可选直接发布到 GitHub Releases。

.EXAMPLE
# 仅本地编译打包与生成清单：
.\update\release.ps1 -KeystorePath ..\camryplay-local.jks -ReleaseNotes "新增在线升级"

# 编译打包并直接上传到 towersip/camryplay Releases：
.\update\release.ps1 -KeystorePath ..\camryplay-local.jks -ReleaseNotes "新增在线升级" -Publish
#>
param(
    [Parameter(Mandatory = $true)][string]$KeystorePath,
    [string]$KeystorePass = "android",
    [string]$KeyAlias = "camryplay",
    [string]$KeyPass = "android",
    [ValidateSet("stable", "beta", "alpha")][string]$Channel = "stable",
    [string]$Repo = "towersip/camryplay",
    [string]$Tag = "",
    [string]$ReleaseNotes = "",
    [string]$MirrorBaseUrl = "",
    [string]$OutDir = "",
    [switch]$SkipTests,
    [switch]$Publish
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
if (-not (Test-Path $KeystorePath)) { throw "找不到签名密钥库: $KeystorePath" }

# 自动探测本机 JDK 17、Gradle 与 Android Build Tools
$jdk = $env:JAVA_HOME
if (-not $jdk -or -not (Test-Path "$jdk\bin\java.exe")) {
    $jdk = Get-ChildItem "$env:USERPROFILE\.gradle\jdks" -Directory -ErrorAction SilentlyContinue |
        Where-Object { Test-Path "$($_.FullName)\bin\java.exe" } | Select-Object -First 1 -ExpandProperty FullName
}
if (-not $jdk) { throw "未找到 JDK 17，请设置 JAVA_HOME" }
$env:JAVA_HOME = $jdk
$env:PATH = "$jdk\bin;$env:PATH"

$gradle = Get-Command gradle -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source
if (-not $gradle) {
    $gradle = Get-ChildItem "$env:USERPROFILE\.gradle\wrapper\dists" -Recurse -Filter "gradle.bat" -ErrorAction SilentlyContinue |
        Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
}
if (-not $gradle) { throw "未找到 gradle，请安装或配置 PATH" }

$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = "$env:LOCALAPPDATA\Android\Sdk" }
$bt = Get-ChildItem "$sdk\build-tools" -Directory -ErrorAction SilentlyContinue |
    Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName
if (-not $bt) { throw "未找到 Android build-tools: $sdk\build-tools" }

# 从 app/build.gradle.kts 读取 versionName 与 versionCode
$gradleKts = Get-Content "$repoRoot\app\build.gradle.kts" -Raw
$version = [regex]::Match($gradleKts, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
$versionCode = [long][regex]::Match($gradleKts, 'versionCode\s*=\s*(\d+)').Groups[1].Value
if (-not $version -or $versionCode -le 0) { throw "无法从 app/build.gradle.kts 读取版本号" }
if (-not $Tag) { $Tag = "v$version" }
if (-not $OutDir) { $OutDir = Join-Path $repoRoot "update\dist\$Tag" }
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

Write-Host "=== 构建 CamryPlay $version (code=$versionCode, channel=$Channel, repo=$Repo) ==="
Push-Location $repoRoot
$buildPath = $env:PATH
try {
    $argsList = @()
    if (-not $SkipTests) {
        # HotspotTest 和 SimPageTest 需要 sh，Git for Windows 默认只把 cmd 放在 PATH 里。
        if (-not (Get-Command sh.exe -ErrorAction SilentlyContinue)) {
            $git = Get-Command git.exe -ErrorAction SilentlyContinue
            if ($git) {
                $gitBin = Join-Path (Split-Path -Parent (Split-Path -Parent $git.Source)) "usr\bin"
                if (Test-Path -LiteralPath "$gitBin\sh.exe") { $env:PATH = "$buildPath;$gitBin" }
            }
        }
        # Windows 不编译依赖 POSIX 的主机测试。所有 JVM 测试类均参加，原生用例另在 Android 补跑。
        $argsList += @(":app:testDebugUnitTest", "-x", "hostJni", "-x", "dhcpTest")
    }
    $argsList += @(
        ":app:assembleRelease",
        "-PdebugPage=false",
        "-PupdateChannel=$Channel",
        "-PupdateGithubRepo=$Repo",
        "--no-daemon", "--console=plain"
    )
    & $gradle @argsList
    if ($LASTEXITCODE -ne 0) { throw "Gradle 构建失败: $LASTEXITCODE" }
} finally {
    $env:PATH = $buildPath
    Pop-Location
}

$unsigned = Join-Path $repoRoot "app\build\outputs\apk\release\app-release-unsigned.apk"
$aligned = Join-Path $OutDir "aligned.apk"
$apkName = "CamryPlay-$version.apk"
$signedApk = Join-Path $OutDir $apkName

& "$bt\zipalign.exe" -p -f 4 $unsigned $aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign 失败" }

& "$bt\apksigner.bat" sign --ks $KeystorePath --ks-key-alias $KeyAlias --ks-pass "pass:$KeystorePass" --key-pass "pass:$KeyPass" --v4-signing-enabled false --out $signedApk $aligned
if ($LASTEXITCODE -ne 0) { throw "apksigner 签名失败" }
Remove-Item $aligned -Force -ErrorAction SilentlyContinue

& "$bt\apksigner.bat" verify --min-sdk-version 25 --print-certs $signedApk
if ($LASTEXITCODE -ne 0) { throw "apksigner 校验失败" }

$ghDownloadBase = "https://github.com/$Repo/releases/download/$Tag"
$primaryBase = if ($MirrorBaseUrl) { "$($MirrorBaseUrl.TrimEnd('/'))/$Tag" } else { $ghDownloadBase }
$fallbackBase = if ($MirrorBaseUrl) { $ghDownloadBase } else { "" }

if (-not $ReleaseNotes) {
    $changelogPath = Join-Path $repoRoot "CHANGELOG.md"
    if (Test-Path $changelogPath) {
        $lines = [System.IO.File]::ReadAllLines($changelogPath, [System.Text.Encoding]::UTF8)
        $prefix = "## $version"
        $capture = $false
        $captured = New-Object System.Collections.Generic.List[string]
        foreach ($line in $lines) {
            if (-not $capture -and $line.StartsWith($prefix)) {
                $rest = $line.Substring($prefix.Length)
                if ($rest -eq "" -or $rest -match '^[\s·]') {
                    $capture = $true
                    continue
                }
            } elseif ($capture -and $line.StartsWith("## ")) {
                break
            } elseif ($capture) {
                $captured.Add($line)
            }
        }
        $extracted = ($captured -join "`n").Trim()
        if ($extracted) { $ReleaseNotes = $extracted }
    }
}

& (Join-Path $PSScriptRoot "make-manifest.ps1") `
    -ApkPath $signedApk `
    -Version $version `
    -VersionCode $versionCode `
    -Channel $Channel `
    -DownloadBaseUrl $primaryBase `
    -FallbackBaseUrl $fallbackBase `
    -ReleaseNotes $ReleaseNotes `
    -OutDir $OutDir

$sha256 = (Get-FileHash $signedApk -Algorithm SHA256).Hash.ToLowerInvariant()
$notesPath = Join-Path $OutDir "notes.md"
$effectiveNotes = if ($ReleaseNotes) { $ReleaseNotes } else { "CamryPlay $version 自编译版本（支持车机在线升级）" }
$creditsBlock = ""
if ($effectiveNotes -notmatch '### 开源项目与致谢') {
    $creditsBlock = @"

### 开源项目与致谢

本项目基于开源/源码公开项目二次开发，车机端保持零第三方运行时依赖（仅打包 Kotlin 标准库，加解密与音频编解码动态加载车机系统自带库）：

- **[CamryPlay（上游原项目）](https://github.com/camryplay/camryplay)** — 核心 CarPlay 有线/无线协议栈与八代凯美瑞先锋车机适配基础（PolyForm Noncommercial License 1.0.0）
- **[DiPlay for Camry](https://github.com/ppxpp/DiPlay-for-Camry)** — 在线升级（OTA）架构、清单规范与热点/局域网传包升级参考
- **[DiPlay](https://github.com/shihabal3amri/DiPlay)** — DiPlay 上游项目
- **[Kotlin Standard Library](https://github.com/JetBrains/kotlin)**（Apache-2.0）— 打包进 APK 的语言标准库
- **[libopus](https://github.com/xiph/opus)**（BSD-3-Clause）— 动态加载车机系统自带 /system/lib/libopus.so 进行语音编解码
- **[OpenSSL](https://github.com/openssl/openssl) / [BoringSSL](https://boringssl.googlesource.com/boringssl/)** — 动态加载车机系统自带 libcrypto.so 进行加解密运算
- **[Gradle](https://github.com/gradle/gradle)** / **[JUnit 4](https://github.com/junit-team/junit4)** / **[Robolectric](https://github.com/robolectric/robolectric)** — 构建与离线 UI/单元测试工具（不打入安装包）

"@
}
$notesBody = @"
### 更新说明

$effectiveNotes
$creditsBlock
---
- versionName: ``$version``
- versionCode: $versionCode
- channel: ``$Channel``
- SHA-256: ``$sha256``
"@
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($notesPath, $notesBody, $utf8NoBom)

Write-Host "=== 本地发版产物已就绪: $OutDir ==="

if ($Publish) {
    $gh = Get-Command gh -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source
    if (-not $gh) {
        $gh = "$env:USERPROFILE\.gemini\config\plugins\github\skills\github\scripts\gh.cmd"
    }
    if (-not (Test-Path $gh)) { throw "未找到 gh CLI，无法自动上传 Release" }

    $files = @($signedApk, (Join-Path $OutDir "SHA256SUMS.txt"), (Join-Path $OutDir "latest.json"))
    $ghArgs = @("release", "create", $Tag) + $files + @("--repo", $Repo, "--title", "CamryPlay $version", "--notes-file", $notesPath)
    if ($Channel -ne "stable") { $ghArgs += "--prerelease" }
    & $gh @ghArgs
    if ($LASTEXITCODE -ne 0) { throw "gh release create 失败: $LASTEXITCODE" }
    Write-Host "=== 已发布到 https://github.com/$Repo/releases/tag/$Tag ==="
}
