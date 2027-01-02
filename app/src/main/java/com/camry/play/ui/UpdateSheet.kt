package com.camry.play.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import com.camry.play.BuildConfig
import com.camry.play.Car
import com.camry.play.Hotspot
import com.camry.play.MainActivity
import com.camry.play.R
import com.camry.play.Session
import com.camry.play.update.UpdateChannel
import com.camry.play.update.UpdateClient
import com.camry.play.update.UpdateInstaller
import com.camry.play.update.UpdateStage
import com.camry.play.update.UpdateStore
import com.camry.play.update.UpdateUploadServer
import com.camry.play.update.Updater

/** 纯原生进度条，零第三方依赖。 */
private class ProgressBarView(ctx: Context) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var percent: Int = 0
        set(v) {
            val clamped = v.coerceIn(0, 100)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    override fun onDraw(canvas: Canvas) {
        val r = height / 2f
        paint.color = Theme.c.ctl2
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, paint)
        if (percent > 0) {
            paint.color = Theme.c.ok
            val fill = maxOf(height.toFloat(), width * percent / 100f)
            canvas.drawRoundRect(0f, 0f, minOf(width.toFloat(), fill), height.toFloat(), r, r, paint)
        }
    }
}

private class UploadQrView(ctx: Context) : View(ctx) {
    private val paint = Paint()
    private var dots = emptyArray<BooleanArray>()
    var text = ""
        set(v) {
            if (v == field) return
            field = v
            dots = qr(v)
            invalidate()
        }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.WHITE)
        paint.color = 0xFF111111.toInt()
        val pad = width / 19f
        val cell = (width - 2 * pad) / QR_SIZE
        for (r in dots.indices) for (k in dots.indices) {
            if (dots[r][k]) c.drawRect(pad + k * cell, pad + r * cell, pad + (k + 1) * cell, pad + (r + 1) * cell, paint)
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 0L) return ""
    return when {
        bytes >= 1024L * 1024L -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format("%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}

/**
 * 在线升级面板：
 * 参考 DiPlay-for-Camry 的更新卡片设计，结合凯美瑞车机特性提供：
 * 渠道切换（正式/测试/内测）、设备白名单 ID、更新日志、SHA-256 + 签名校验、
 * 系统安装器 / Root 一键静默安装并重启、自定义更新源以及手机热点传包升级。
 */
fun updateSheet(a: MainActivity): View {
    val c = Theme.c
    val body = a.col()

    val head = a.row(12)
    val titleBox = a.col(2)
    titleBox.add(a.label("软件更新", 34, weight = 500))
    val clientId = UpdateStore.clientId(a)
    titleBox.add(a.label("当前 CamryPlay ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · 设备 ID $clientId", 19, c.mu))
    head.add(titleBox, 0, WRAP, 1f)
    val sourceBtn = head.addZ(a.btn("更新源", R.drawable.ic_sliders, Btn.CTL2) { a.openOverlay(::updateSourceSheet) }, WRAP, 56)
    val uploadBtn = head.addZ(a.btn("手机传包", R.drawable.ic_phone, Btn.CTL2) { a.openOverlay(::uploadSheet) }, WRAP, 56)
    body.add(head, MATCH, WRAP, mb = 16)
    body.line()

    // 渠道选择行
    val chRow = a.row(12)
    val chDesc = a.col(2)
    chDesc.add(a.label("更新通道", 24, weight = 500))
    val sourceLine = chDesc.add(a.label("", 19, c.mu))
    chRow.add(chDesc, 0, WRAP, 1f)
    val channels = UpdateChannel.values()
    val chSeg = Segmented(a, channels.map { it.label }.toTypedArray(), UpdateStore.channel(a).ordinal, 96) { idx ->
        val busy = Updater.stage == UpdateStage.DOWNLOADING || Updater.stage == UpdateStage.VERIFYING || Updater.stage == UpdateStage.INSTALLING
        if (!busy) Updater.switchChannel(a, channels[idx])
    }
    chRow.add(chSeg)
    body.addZ(chRow, MATCH, 80)
    body.line()

    // 状态与版本详情区
    val statusBox = a.col(10)
    statusBox.setPadding(0, a.dp(14), 0, a.dp(14))
    val stateLine = statusBox.add(a.label("", 24, c.tx, 500))
    stateLine.maxLines = 2
    val subLine = statusBox.add(a.label("", 19, c.mu))
    subLine.maxLines = 2
    val progressBar = ProgressBarView(a)
    statusBox.add(progressBar, MATCH, 10, mt = 4)

    val notesCard = FrameLayout(a)
    notesCard.background = box(c.bg, a.dp(10).toFloat())
    notesCard.setPadding(a.dp(18), a.dp(12), a.dp(18), a.dp(12))
    val notesText = TextView(a).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, a.zdpf(19f))
        setTextColor(c.tx)
        setLineSpacing(a.dp(4).toFloat(), 1f)
    }
    val notesScroll = ScrollView(a).apply {
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(notesText, FrameLayout.LayoutParams(MATCH, WRAP))
    }
    notesCard.addView(notesScroll, FrameLayout.LayoutParams(MATCH, a.dp(116)))
    statusBox.add(notesCard, MATCH, WRAP, mt = 4)
    body.add(statusBox, MATCH, WRAP)
    body.line()

    val foot = a.row(12)
    body.add(foot, MATCH, WRAP, mt = 20)

    var armedRoot = false
    lateinit var renderFn: () -> Unit
    val disarmRoot = Runnable {
        armedRoot = false
        if (body.isAttachedToWindow) renderFn()
    }

    fun sourceSummary(): String {
        val ch = UpdateStore.channel(a)
        val custom = UpdateStore.customSource(a)
        val ep = runCatching { UpdateClient.resolveEndpoint(custom, ch, clientId) }.getOrNull()
        return if (ep != null) "更新源：${ep.label}" else "更新源：配置格式有误，请重新设置"
    }

    fun render() {
        val st = Updater.stage
        val rel = Updater.release ?: Updater.available
        val ver = Updater.verified
        val busy = st == UpdateStage.DOWNLOADING || st == UpdateStage.VERIFYING || st == UpdateStage.INSTALLING
        chSeg.sel = UpdateStore.channel(a).ordinal
        chSeg.isEnabled = !busy
        chSeg.alpha = if (busy) 0.5f else 1f
        sourceBtn.isEnabled = !busy
        sourceBtn.alpha = if (busy) 0.5f else 1f
        uploadBtn.isEnabled = !busy
        uploadBtn.alpha = if (busy) 0.5f else 1f
        sourceLine.text = sourceSummary()

        progressBar.visibility = if (st == UpdateStage.DOWNLOADING) View.VISIBLE else View.GONE
        if (st == UpdateStage.DOWNLOADING) {
            progressBar.percent = if (Updater.progress >= 0) Updater.progress else 15
        }

        val notes = rel?.releaseNotes?.takeIf { it.isNotBlank() }
        notesCard.visibility = if (notes != null && st in setOf(UpdateStage.AVAILABLE, UpdateStage.DOWNLOADING, UpdateStage.VERIFYING, UpdateStage.READY)) {
            notesText.text = notes
            View.VISIBLE
        } else {
            View.GONE
        }

        subLine.setTextColor(c.mu)
        when (st) {
            UpdateStage.IDLE -> {
                stateLine.text = Updater.message.ifEmpty { "点击「检查更新」获取最新版本" }
                stateLine.setTextColor(c.tx)
                val last = UpdateStore.lastResult(a)
                subLine.text = if (last.isNotEmpty()) "上次检查：$last" else "支持 DiPlay 更新服务、GitHub Releases 或手机传包升级"
            }
            UpdateStage.CHECKING -> {
                stateLine.text = "正在检查更新..."
                stateLine.setTextColor(c.ac)
                subLine.text = "正在连接更新源（不影响当前 CarPlay 热点）"
            }
            UpdateStage.AVAILABLE -> {
                val sz = if (rel != null && rel.size > 0L) " · ${formatBytes(rel.size)}" else ""
                val codeTxt = if (rel != null && rel.versionCode > 0L) " (${rel.versionCode})" else ""
                stateLine.text = "发现新版本：${rel?.version ?: ""}$codeTxt$sz"
                stateLine.setTextColor(c.ok)
                subLine.text = "来源：${rel?.sourceLabel?.ifEmpty { "在线源" } ?: ""} · 下载完成后会自动校验 SHA-256 与签名"
            }
            UpdateStage.DOWNLOADING -> {
                val pct = if (Updater.progress >= 0) "${Updater.progress}%" else "下载中"
                stateLine.text = "正在下载新版本（$pct）"
                stateLine.setTextColor(c.ac)
                val dl = formatBytes(Updater.downloadedBytes)
                val tot = if (Updater.totalBytes > 0L) " / ${formatBytes(Updater.totalBytes)}" else ""
                subLine.text = "${rel?.apkName ?: ""} · $dl$tot"
            }
            UpdateStage.VERIFYING -> {
                stateLine.text = "正在校验完整性与签名..."
                stateLine.setTextColor(c.ac)
                subLine.text = "核对 SHA-256 摘要、包名与签名证书一致性"
            }
            UpdateStage.READY -> {
                // 车速提示在下方随当前状态刷新，不能继续显示上次拦截的原因。
                stateLine.text = when (val msg = Updater.message) {
                    "", UpdateInstaller.SPEED_UNKNOWN, UpdateInstaller.MOVING -> "更新包已就绪"
                    else -> msg
                }
                stateLine.setTextColor(c.ok)
                val shaShort = ver?.sha256?.take(16)?.let { "SHA-256: $it…" } ?: ""
                val saved = ver?.exportedPath?.let { " · 已备份至外部目录" } ?: ""
                subLine.text = "$shaShort$saved"
            }
            UpdateStage.INSTALLING -> {
                stateLine.text = Updater.message.ifEmpty { "正在安装更新..." }
                stateLine.setTextColor(c.warn)
                subLine.text = "请勿断电，完成后将自动重启车机或重新打开应用"
            }
            UpdateStage.FAILED -> {
                stateLine.text = Updater.message.ifEmpty { "更新失败" }
                stateLine.setTextColor(c.bad)
                subLine.text = "若车机无外网或签名不同，可改用「手机传包」或调整更新源"
            }
        }

        foot.removeAllViews()
        when (st) {
            UpdateStage.IDLE, UpdateStage.FAILED -> {
                foot.addZ(a.btn("检查更新", R.drawable.ic_update, Btn.PRI) { Updater.check(a) }, WRAP, 62)
                foot.space()
                foot.addZ(a.btn("关闭", 0, Btn.CTL2) { a.closeOverlay() }, WRAP, 62)
            }
            UpdateStage.CHECKING -> {
                foot.addZ(a.btn("检查中...", R.drawable.ic_update, Btn.OFF), WRAP, 62)
                foot.space()
                foot.addZ(a.btn("关闭", 0, Btn.CTL2) { a.closeOverlay() }, WRAP, 62)
            }
            UpdateStage.AVAILABLE -> {
                foot.addZ(a.btn("立即下载", R.drawable.ic_update, Btn.PRI) { Updater.download(a) }, WRAP, 62)
                foot.addZ(a.btn("重新检查", 0, Btn.CTL2) { Updater.check(a) }, WRAP, 62)
                foot.space()
                foot.addZ(a.btn("稍后再说", 0, Btn.CTL2) { a.closeOverlay() }, WRAP, 62)
            }
            UpdateStage.DOWNLOADING -> {
                foot.addZ(a.btn("取消下载", 0, Btn.DANGER) { Updater.cancelDownload() }, WRAP, 62)
                foot.space()
                foot.addZ(a.btn("后台继续", 0, Btn.CTL2) { a.closeOverlay() }, WRAP, 62)
            }
            UpdateStage.VERIFYING -> {
                foot.addZ(a.btn("校验中...", 0, Btn.OFF), WRAP, 62)
                foot.space()
                foot.addZ(a.btn("关闭", 0, Btn.CTL2) { a.closeOverlay() }, WRAP, 62)
            }
            UpdateStage.INSTALLING -> {
                foot.space()
                foot.addZ(a.btn("请稍候", 0, Btn.OFF), WRAP, 62)
            }
            UpdateStage.READY -> {
                val speed = Car.speed
                val blocked = UpdateInstaller.rebootBlockReason(speed)
                if (blocked != null) {
                    subLine.text = blocked
                    subLine.setTextColor(c.warnTx)
                }
                foot.addZ(a.btn("系统安装器", R.drawable.ic_update, Btn.CTL2) { Updater.installSystem(a) }, WRAP, 62)
                if (blocked != null) {
                    val label = if (speed < 0) "等待车速信号" else "停车后可重启安装"
                    foot.addZ(a.btn(label, R.drawable.ic_power, Btn.OFF), WRAP, 62)
                } else {
                    if (armedRoot) {
                        foot.add(a.label("3 秒后取消", 19, c.mu))
                    }
                    foot.addZ(
                        a.btn(
                            if (armedRoot) "确认安装并重启" else "一键安装并重启",
                            R.drawable.ic_power,
                            if (armedRoot) Btn.DANGER_ON else Btn.PRI,
                        ) {
                            body.removeCallbacks(disarmRoot)
                            if (armedRoot) {
                                armedRoot = false
                                Updater.installRoot(a, rebootAfter = true)
                            } else {
                                armedRoot = true
                                render()
                                body.postDelayed(disarmRoot, 3000L)
                            }
                        },
                        WRAP,
                        62,
                    )
                }
                foot.space()
                foot.addZ(a.btn("完成", 0, Btn.CTL2) { a.closeOverlay() }, WRAP, 62)
            }
        }
    }

    renderFn = ::render
    val listener = Runnable { if (body.isAttachedToWindow) render() }
    val motion = Runnable {
        if (body.isAttachedToWindow && Updater.stage == UpdateStage.READY) {
            body.removeCallbacks(disarmRoot)
            armedRoot = false
            render()
        }
    }
    body.whileAttached(
        { Updater.listen(listener); Car.onMotionChanged = motion; render() },
        {
            if (Car.onMotionChanged === motion) Car.onMotionChanged = null
            Updater.unlisten(listener)
            body.removeCallbacks(disarmRoot)
        },
    )
    return a.modal(900, body)
}

/** 自定义更新源弹窗：支持自建 DiPlay 更新服务、静态 JSON 清单或 GitHub 仓库。 */
fun updateSourceSheet(a: MainActivity): View {
    val c = Theme.c
    val body = a.col(12)
    body.add(a.label("配置更新源", 32, weight = 500))
    val tip = a.label("支持三种格式：DiPlay 服务根地址（如 https://upd.example.com）、静态 JSON 清单地址，或 github:owner/repo。", 19, c.mu)
    tip.maxLines = 2
    body.add(tip)

    val input = EditText(a).apply {
        setText(UpdateStore.customSource(a))
        hint = if (BuildConfig.UPDATE_API_BASE_URL.isNotEmpty()) BuildConfig.UPDATE_API_BASE_URL else "github:${BuildConfig.UPDATE_GITHUB_REPO}"
        setTextSize(TypedValue.COMPLEX_UNIT_PX, a.zdpf(22f))
        setTextColor(c.tx)
        setHintTextColor(c.mu)
        typeface = Typeface.MONOSPACE
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        background = box(c.bg, a.dp(10).toFloat(), a.dp(1), c.ln)
        setPadding(a.dp(16), a.dp(14), a.dp(16), a.dp(14))
    }
    body.addZ(input, MATCH, 64, mt = 4)

    val err = a.label("", 19, c.bad)
    body.add(err)

    val presets = a.row(10)
    presets.addZ(a.btn("恢复默认源", 0, Btn.CTL2) {
        input.setText("")
        err.text = ""
    }, WRAP, 54)
    presets.addZ(a.btn("我的 GitHub", 0, Btn.CTL2) {
        input.setText("github:${BuildConfig.UPDATE_GITHUB_REPO}")
        err.text = ""
    }, WRAP, 54)
    presets.addZ(a.btn("静态 latest.json", 0, Btn.CTL2) {
        input.setText("https://github.com/${BuildConfig.UPDATE_GITHUB_REPO}/releases/latest/download/latest.json")
        err.text = ""
    }, WRAP, 54)
    body.add(presets, MATCH, WRAP)

    val foot = a.row(12)
    foot.space()
    foot.addZ(a.btn("返回", 0, Btn.CTL2) { a.openOverlay(::updateSheet) }, WRAP, 60)
    foot.addZ(a.btn("保存并检查", 0, Btn.PRI) {
        val raw = input.text.toString().trim()
        val check = runCatching {
            UpdateClient.resolveEndpoint(raw, UpdateStore.channel(a), UpdateStore.clientId(a))
        }
        if (check.isFailure) {
            err.text = check.exceptionOrNull()?.message ?: "地址格式无效"
            return@btn
        }
        Updater.setCustomSource(a, raw)
        a.openOverlay(::updateSheet)
        Updater.check(a)
    }, WRAP, 60)
    body.add(foot, MATCH, WRAP, mt = 12)
    return a.modal(840, body)
}

/**
 * 手机热点/局域网传包升级弹窗（无外网时使用，参考 DiPlay PioneerDebugUpdater 思路）：
 * 仅在弹窗打开时开启 8990 端口，手机扫码在浏览器选择新 APK 上传，校验签名通过后自动回到安装页。
 */
fun uploadSheet(a: MainActivity): View {
    val c = Theme.c
    val left = a.col(12, Gravity.CENTER_HORIZONTAL)
    val code = UploadQrView(a)
    val under = a.label("", 20).apply { typeface = Typeface.MONOSPACE }
    left.add(code, 249, 249)
    left.add(under)

    val right = a.col(10)
    val title = a.label("手机传包升级", 32, weight = 500)
    val hint = a.label("", 20, c.mu).apply { maxLines = 3 }
    val state = a.label("", 20, c.mu).apply { maxLines = 2 }
    right.add(title)
    right.add(hint)
    right.space()
    right.add(state)

    fun showQr(joinedHotspot: Boolean, addrs: List<String>) {
        val port = if (UpdateUploadServer.running) UpdateUploadServer.port else UpdateUploadServer.PORT
        if (!UpdateUploadServer.running) {
            code.text = "http://${Hotspot.ADDRESS}:$port"
            under.text = "服务未启动"
            hint.text = "无法监听传包端口，请重试"
            state.text = "端口启动失败"
            state.setTextColor(c.bad)
            return
        }
        if (Hotspot.up && !joinedHotspot && addrs.size <= 1) {
            code.text = "WIFI:T:WPA;S:${Hotspot.ssid()};P:${Hotspot.passphrase()};;"
            under.text = Hotspot.ssid()
            title.text = "第 1 步：连车机热点"
            hint.text = "先用手机扫码加入车机热点，连上后此处会自动切换为传包上传页"
            state.text = "热点已就绪 · 也可让车机与手机连同一 Wi-Fi"
            state.setTextColor(c.mu)
        } else {
            val ip = if (joinedHotspot) {
                Hotspot.ADDRESS
            } else {
                addrs.firstOrNull { it != Hotspot.ADDRESS } ?: addrs.firstOrNull() ?: Hotspot.ADDRESS
            }
            val extras = addrs.filter { it != ip }
            val url = "http://$ip:$port"
            code.text = url
            under.text = "$ip:$port"
            title.text = "第 2 步：扫码上传 APK"
            hint.text = "用手机相机扫码或浏览器打开左侧地址，选择同签名的新版 APK 上传"
            state.text = if (extras.isNotEmpty()) "备用地址：${extras.joinToString(" / ") { "$it:$port" }}" else "等待手机上传中（关闭此页即停用）"
            state.setTextColor(c.ok)
        }
    }

    val look = Runnable {
        Thread({
            val joined = Hotspot.occupied()
            val addrs = UpdateUploadServer.addresses()
            code.post { if (code.isAttachedToWindow) showQr(joined, addrs) }
        }, "upload-look").apply { isDaemon = true }.start()
    }

    val top = a.row(36, Gravity.FILL_VERTICAL)
    top.add(left)
    top.add(right, 0, MATCH, 1f)

    val body = a.col()
    body.add(top, MATCH, WRAP)
    val foot = a.row(12)
    foot.space()
    foot.addZ(a.btn("返回", 0, Btn.CTL2) { a.openOverlay(::updateSheet) }, WRAP, 60)
    foot.addZ(a.btn("关闭", 0, Btn.PRI) { a.closeOverlay() }, WRAP, 60)
    body.add(foot, MATCH, WRAP, mt = 24)

    body.whileAttached({
        UpdateUploadServer.start(a) { dir, verified ->
            Updater.acceptLocalApk(dir, verified)
            body.post { if (body.isAttachedToWindow) a.openOverlay(::updateSheet) }
        }
        val initialAddrs = if (Hotspot.up) listOf(Hotspot.ADDRESS) else emptyList()
        showQr(Session.state == Session.CONNECTED && !Session.wired, initialAddrs)
        Hotspot.onChange = look
        look.run()
    }, {
        if (Hotspot.onChange === look) Hotspot.onChange = null
        UpdateUploadServer.stop()
    })
    return a.modal(840, body)
}
