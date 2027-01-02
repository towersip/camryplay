# CamryPlay 在线升级与发版全套流程（`towersip/camryplay`）

本仓库已默认绑定到 `towersip/camryplay` 的 GitHub Releases，同时保留 DiPlay v1 清单协议与「手机热点传包升级」，零第三方依赖。

## 1. 全套工作流总览

```text
修改代码 -> 递增 app/build.gradle.kts 的 versionCode / versionName
         -> 提交并推送到 towersip/camryplay (main)
         -> 打标签 vX.Y.Z 并推送（或手动运行 Actions / 本地 release.ps1）
         -> 自动编译签名 CamryPlay-X.Y.Z.apk + SHA256SUMS.txt + latest.json
         -> 上传到 https://github.com/towersip/camryplay/releases
         -> 车机端「软件更新」检测新版本 -> 校验 SHA-256 与签名 -> 一键静默安装并重启
```

### 限流与容灾设计
- 正式版（`stable`）默认请求 `api.github.com/repos/towersip/camryplay/releases/latest`；若车机 4G 共享出口 IP 遇到 GitHub API 60 次/小时限流（403）或异常，**自动回退**到无 API 限流的静态 Release 资产 `https://github.com/towersip/camryplay/releases/latest/download/latest.json`。
- 测试版（`beta`）/ 内测版（`alpha`）自动匹配标记为 Pre-release 的版本。
- 若车机无外网，可在 **「首页 → 软件更新 → 手机传包」** 中用手机连车机热点扫码传包升级。入口见[软件更新截图](../UI.md#诊断日志与交互弹窗)。

## 2. 启用 GitHub Actions 自动编译发布（只需配置一次）

为了后续只需 `git tag v0.2.18 && git push origin v0.2.18` 就能全自动出包并上架 Release，请在仓库 **Settings → Secrets and variables → Actions** 配置：

1. **Secrets（机密）**
   - `KEYSTORE`：将你的 `.jks` 签名文件转为 Base64 粘贴进去（PowerShell 生成命令：`[Convert]::ToBase64String([IO.File]::ReadAllBytes("camryplay-local.jks")) | Set-Clipboard`）
   - `KEYSTORE_PASSWORD`（可选，默认 `android`）
   - `KEY_ALIAS`（可选，默认 `camryplay`）
   - `KEY_PASSWORD`（可选，默认与 `KEYSTORE_PASSWORD` 相同）
2. **Variables（可选变量）**
   - `CERT_SHA256`：固定签名证书 SHA-256 指纹（例如 `99601ccf7d1856bc8c045ba0fedb9aa10722b743e70f5242925c6169755e1c3e`），防止以后误换证书导致车机无法覆盖升级。
   - `MIRROR_BASE_URL`：可选国内加速镜像根地址（例如自建 Cloudflare R2 / CNB 目录），填写后 `latest.json` 会将镜像作为主下载链接、GitHub Release 作为 `fallbackUrl` 自动回退。

> **安全提醒**：`.jks` / `.keystore` 已加入 `.gitignore`，切勿提交到公开仓库；务必长期备份同一份 `.jks`，后续所有在线更新都必须使用同一把签名证书。

## 3. 日常发版两种方式

### 方式 A：GitHub Actions 云端自动发版（推荐）
1. 修改 `app/build.gradle.kts` 中的 `versionCode`（必须递增）和 `versionName`（例如 `0.2.18`）。
2. 提交并推送代码与标签：
   ```bash
   git add -A
   git commit -m "feat: ..."
   git push origin main
   git tag v0.2.18
   git push origin v0.2.18
   ```
3. 等待 Actions 中的 **发布 Release** 跑完，车机点击「检查更新」即可收到新版本。

### 方式 B：Windows 本机一键打包并发布
```powershell
.\update\release.ps1 `
  -KeystorePath ..\camryplay-local.jks `
  -ReleaseNotes "1. 新功能说明`n2. 问题修复" `
  -Publish
```

## 4. 同步上游 `camryplay/camryplay` 更新
```bash
git fetch upstream
git merge upstream/main
```
