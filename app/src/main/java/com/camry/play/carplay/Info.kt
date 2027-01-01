package com.camry.play.carplay

/** 车机报给手机的设备信息（/info），以及触摸、媒体键、电话键这三个输入设备的定义。 */
object Info {
    const val SOURCE_VERSION = "950.7.1"

    /** 能力位。 */
    const val FEATURES = 0x615653AEE2L
    const val STATUS_FLAGS = 4L

    const val DISPLAY_UUID = "c0a1e7f2-5b1d-4c3e-9a70-000000000001"
    const val TOUCH = "2a2a2a2a"
    const val MEDIA = "2a2a2a2c"
    const val PHONE = "2a2a2a2d"

    // 媒体键上报的是这张表里的序号
    const val KEY_NONE = 0
    const val KEY_PLAY = 1
    const val KEY_PLAY_PAUSE = 3
    const val KEY_NEXT = 4
    const val KEY_PREVIOUS = 5
    const val KEY_HOME = 7

    // 电话键同样
    const val PHONE_HOOK = 1
    const val PHONE_DROP = 3

    class Config(
        /** 手机上显示的车机名字、型号、厂商。 */
        val name: String,
        val model: String,
        val manufacturer: String,
        /** 车机的蓝牙地址，写成 AA:BB:… */
        val bluetooth: String,
        val width: Int,
        val height: Int,
        /** 屏幕的物理宽度（毫米）。报小了手机把界面画大，报大了画小：「显示大小」就是改它。 */
        val widthMm: Int,
        val fps: Int,
        /** CarPlay 主屏上「回车机」那个图标：PNG（不超过 192 像素见方）和下面的字。 */
        val icon: ByteArray?,
        val iconLabel: String,
        /** 车机能不能编解码 Opus。不能的话通话和 Siri 只报 PCM（手机多半会把声音留在自己身上）。 */
        val opus: Boolean = true,
        /** 音乐要哪种采样率：44100 或 48000。和车机音频输出的采样率一致，系统就不用重采样。 */
        val musicRate: Int = 48000,
        /** 程序坞放在底部。不放底部时由手机决定，它放在驾驶员那边（左侧）。 */
        val dockBottom: Boolean = false,
        /** 应用可以先监听端口，再在后台准备图标。 */
        val deferredIcon: Lazy<ByteArray?>? = null,
    )

    // ---- 音频格式。手机建一路音频流时从我们报的格式里挑一个，用一个位表示
    const val PCM = 0
    const val AAC = 1
    const val OPUS = 2
    private const val OPUS_BITS = 0x70000000

    fun isMusic(type: Int, audioType: String) = type == 102 || audioType == "media"

    /** 这个格式位是哪种编码；不认识返回 -1。 */
    fun codec(format: Int): Int = when {
        format == 0x400000 || format == 0x800000 -> AAC
        format == 0x10000000 || format == 0x20000000 || format == 0x40000000 -> OPUS
        rate(format) != 0 -> PCM
        else -> -1
    }

    /** RTP 时钟，也就是 PCM 和 AAC 的采样率。Opus 解出来固定是 48000，时钟另算。不认识返回 0。 */
    fun rate(format: Int): Int = when (format) {
        0x4, 0x8 -> 8000
        0x10, 0x20, 0x10000000 -> 16000
        0x40, 0x80, 0x20000000 -> 24000
        0x100, 0x200 -> 32000
        0x400, 0x800, 0x400000 -> 44100
        0x4000, 0x8000, 0x800000, 0x40000000 -> 48000
        else -> 0
    }

    fun channels(format: Int): Int = when (format) {
        0x8, 0x20, 0x80, 0x200, 0x800, 0x8000, 0x400000, 0x800000 -> 2
        else -> 1
    }

    // ---- 音频缓冲与车机底层输出延迟估算（Info /info 上报与 Audio 播放缓冲共用同一套基准）
    /** 车机 AudioFlinger + ALSA + 先锋功放估算固有输出延迟（微秒）。 */
    internal const val HAL_MEDIA_LATENCY_US = 80_000
    internal const val HAL_TALK_LATENCY_US = 15_000

    /** 各音频流 AudioTrack 稳态垫底与起播预缓冲（毫秒）。 */
    internal const val MUSIC_WIRELESS_CUSHION_MS = 300
    internal const val MUSIC_WIRELESS_START_MS = 450
    internal const val MUSIC_WIRED_CUSHION_MS = 120
    internal const val MUSIC_WIRED_START_MS = 180
    internal const val GUIDE_CUSHION_MS = 150
    internal const val CALL_CUSHION_MS = 30
    internal const val SIRI_CUSHION_MS = 40

    private fun latency(type: Int, audioType: String?, musicRate: Int): Map<String, Any?> {
        val m = linkedMapOf<String, Any?>("type" to type)
        if (audioType != null) m["audioType"] = audioType
        val aacFrameUs = if (musicRate == 44100) 23_000 else 21_000
        // 通话/Siri 报低延迟辅助回声消除与语音交互；仅音乐流如实上报稳态缓冲 + 解码/HAL 延迟供歌词与音画对齐；
        // 导航播报与提示音（default / alert / type=101）保持 0，避免影响 iOS 播报调度、短提示音收尾或路口语音点位。
        m["inputLatencyMicros"] = if (audioType == "telephony") 40_000 else 0
        m["outputLatencyMicros"] = when {
            audioType == "telephony" -> CALL_CUSHION_MS * 1000 + HAL_TALK_LATENCY_US
            audioType == "speechRecognition" -> SIRI_CUSHION_MS * 1000 + HAL_TALK_LATENCY_US
            type == 102 -> MUSIC_WIRELESS_CUSHION_MS * 1000 + aacFrameUs + HAL_MEDIA_LATENCY_US
            audioType == "media" -> MUSIC_WIRED_CUSHION_MS * 1000 + HAL_MEDIA_LATENCY_US
            else -> 0
        }
        return m
    }

    private fun format(type: Int, audioType: String, output: Int, input: Int, opus: Boolean): Map<String, Any?> {
        val mask = if (opus) -1 else OPUS_BITS.inv()
        val m = linkedMapOf<String, Any?>("type" to type, "audioType" to audioType, "audioOutputFormats" to (output and mask))
        if (input != 0) m["audioInputFormats"] = input and mask
        return m
    }

    fun build(c: Config, id: Identity): ByteArray {
        val area = linkedMapOf<String, Any?>("widthPixels" to c.width, "heightPixels" to c.height, "originXPixels" to 0, "originYPixels" to 0)
        val view = LinkedHashMap(area)
        view["safeArea"] = LinkedHashMap(area).also { it["drawUIOutsideSafeArea"] = true }
        if (c.dockBottom) view["viewAreaStatusBarEdge"] = 1
        val display = linkedMapOf<String, Any?>(
            "uuid" to DISPLAY_UUID,
            "type" to 110,
            "maxFPS" to c.fps,
            "widthPixels" to c.width,
            "heightPixels" to c.height,
            "widthPhysical" to c.widthMm,
            "heightPhysical" to (c.widthMm * c.height + c.width / 2) / c.width,
            "features" to 8,                       // 高精度触摸屏
            "primaryInputDevice" to 1,
            "uiAppearanceMode" to 0,               // 外观跟着我们发的昼夜走
            "uiAppearanceSetting" to 0,
            "mapAppearanceMode" to 0,
            "mapAppearanceSetting" to 0,
            "viewAreas" to listOf(view),
            "initialViewArea" to 0,
            "viewAreaTransitionControl" to false,
        )
        fun resource(n: Int) = linkedMapOf<String, Any?>(
            "resourceID" to n, "transferType" to 1, "transferPriority" to 100, "takeConstraint" to 100, "borrowConstraint" to 100, "unborrowConstraint" to 100,
        )
        val modes = linkedMapOf<String, Any?>(
            "resources" to listOf(resource(1), resource(2)),          // 1 主屏，2 主音频
            "appStates" to listOf(
                linkedMapOf<String, Any?>("appStateID" to 2, "state" to false),      // 通话
                linkedMapOf<String, Any?>("appStateID" to 1, "speechMode" to -1),    // 语音
                linkedMapOf<String, Any?>("appStateID" to 3, "state" to false),      // 导航播报
            ),
        )
        fun hid(uid: String, name: String, descriptor: ByteArray) = linkedMapOf<String, Any?>(
            "uuid" to uid, "name" to name, "displayUUID" to DISPLAY_UUID, "hidDescriptor" to descriptor,
            "hidVendorID" to 2, "hidProductID" to 1, "hidCountryCode" to 0,
        )
        // 有线时音乐走主声道的 PCM，不压缩：只报车机输出的那种采样率（立体声），两头都不用重采样
        val pcm = if (c.musicRate == 44100) 0x800 else 0x8000
        val info = linkedMapOf<String, Any?>(
            "sourceVersion" to SOURCE_VERSION,
            "features" to FEATURES,
            "statusFlags" to STATUS_FLAGS,
            "model" to c.model,
            "manufacturer" to c.manufacturer,
            "deviceID" to id.deviceId,
            "bluetoothIDs" to listOf(c.bluetooth),
            "name" to c.name,
            "rightHandDrive" to false,
            "keepAliveLowPower" to false,
            "keepAliveSendStatsAsBody" to false,
            "modes" to modes,
            "audioLatencies" to listOf(
                latency(100, null, c.musicRate), latency(100, "default", c.musicRate), latency(100, "media", c.musicRate),
                latency(100, "telephony", c.musicRate), latency(100, "speechRecognition", c.musicRate), latency(100, "alert", c.musicRate),
                latency(101, null, c.musicRate), latency(101, "default", c.musicRate),
                latency(102, null, c.musicRate), latency(102, "default", c.musicRate), latency(102, "media", c.musicRate),
            ),
            // 100 主声道、101 提示音、102 音乐。0xC3FC 是 PCM 8–32 kHz 和 48 kHz 的单双声道，0x4154 是 PCM 单声道，
            // 0x8800 是 PCM 44.1 和 48 kHz 立体声：有线时播报走它，报了低的手机就挑 8 kHz（2026-12-25 台架）。0x70000000 是 Opus，0x800000 / 0x400000 是 48 / 44.1 kHz 的 AAC-LC。通话和语音必须带 Opus，只报 PCM 手机会把所有声音留在自己身上
            "audioFormats" to listOf(
                format(100, "compatibility", 0xC3FC, 0x4154, c.opus),
                format(101, "compatibility", 0xC3FC, 0, c.opus),
                format(100, "default", 0x70008800, 0x70004154, c.opus),
                format(100, "alert", 0x70008800, 0, c.opus),
                format(100, "media", pcm, 0, c.opus),
                format(100, "telephony", 0x70004154, 0x70004154, c.opus),
                format(100, "speechRecognition", 0x70004154, 0x70004154, c.opus),
                format(101, "default", 0x70008800, 0, c.opus),
                format(102, "media", if (c.musicRate == 44100) 0x400000 else 0x800000, 0, c.opus),
            ),
            "extendedFeatures" to listOf("vocoderInfo", "enhancedRequestCarUI"),
            "displays" to listOf(display),
            "hidDevices" to listOf(hid(TOUCH, "Touchscreen", touchDescriptor(c.width, c.height)), hid(MEDIA, "Media Keys", MEDIA_DESCRIPTOR),
                hid(PHONE, "Phone Keys", PHONE_DESCRIPTOR)),
        )
        val icon = c.icon ?: c.deferredIcon?.value
        if (icon != null) {
            info["oemIconVisible"] = true
            info["oemIconLabel"] = c.iconLabel
            info["oemIcons"] = listOf(linkedMapOf<String, Any?>("imageData" to icon, "widthPixels" to 192, "heightPixels" to 192, "prerendered" to true))
        }
        return Plist.encode(info)
    }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /**
     * 触摸屏：两个手指，每个手指是 1 字节序号、1 位按下（补 7 位）、16 位 X、16 位 Y，
     * 坐标范围就是屏幕的像素。
     */
    fun touchDescriptor(width: Int, height: Int): ByteArray {
        val finger = bytes(
            0x05, 0x0D, 0x09, 0x22, 0xA1, 0x02,                         // 数字化仪 / 手指
            0x09, 0x38, 0x75, 0x08, 0x95, 0x01, 0x81, 0x02,             // 序号，8 位
            0x15, 0x00, 0x25, 0x01, 0x09, 0x33, 0x75, 0x01, 0x95, 0x01, 0x81, 0x02,   // 按下，1 位
            0x95, 0x07, 0x81, 0x03,                                     // 补 7 位
            0x05, 0x01, 0x26, width and 0xff, width shr 8, 0x09, 0x30, 0x75, 0x10, 0x95, 0x01, 0x81, 0x02,   // X
            0x26, height and 0xff, height shr 8, 0x09, 0x31, 0x81, 0x02,                                      // Y
            0xC0,
        )
        return bytes(0x05, 0x0D, 0x09, 0x04, 0xA1, 0x01) + finger + finger + bytes(0xC0)
    }

    /** 媒体键与 Home 键（Consumer Page 0x0C）：1 字节序号：1 播放、2 暂停、3 播放暂停、4 下一首、5 上一首、6 是 0x29E、7 是 0x223（AC Home，切回分屏仪表盘）。 */
    val MEDIA_DESCRIPTOR: ByteArray = bytes(
        0x05, 0x0C, 0x09, 0x01, 0xA1, 0x01, 0x15, 0x00, 0x25, 0x07, 0x05, 0x0C,
        0x0A, 0x00, 0x00, 0x0A, 0xB0, 0x00, 0x0A, 0xB1, 0x00, 0x0A, 0xCD, 0x00, 0x0A, 0xB5, 0x00, 0x0A, 0xB6, 0x00, 0x0A, 0x9E, 0x02, 0x0A, 0x23, 0x02,
        0x75, 0x08, 0x95, 0x01, 0x81, 0x00, 0xC0,
    )

    /** 电话键：1 字节，值是序号：1 摘机、2 闪断、3 挂断、4 静音、5–16 拨号盘、17 退格。我们只用 1 和 3。 */
    val PHONE_DESCRIPTOR: ByteArray = bytes(
        0x05, 0x0B, 0x09, 0x07, 0xA1, 0x01, 0x15, 0x00, 0x25, 0x11, 0x05, 0x0B,
        0x09, 0x00, 0x09, 0x20, 0x09, 0x21, 0x09, 0x26, 0x09, 0x2F,
        0x09, 0xB0, 0x09, 0xB1, 0x09, 0xB2, 0x09, 0xB3, 0x09, 0xB4, 0x09, 0xB5, 0x09, 0xB6, 0x09, 0xB7, 0x09, 0xB8, 0x09, 0xB9, 0x09, 0xBA, 0x09, 0xBB,
        0x05, 0x07, 0x09, 0x2A, 0x75, 0x08, 0x95, 0x01, 0x81, 0x00, 0xC0,
    )
}

/**
 * 两个手指的触摸报告，12 字节，每个手指 6 字节：序号、是否按下、X、Y（低位在前）。
 * 手指从按下到抬起一直占同一个位置；抬起时带着最后的坐标报一次，之后那个位置清空。
 * 第三个手指不管。只在主线程用。
 */
class TouchReport {
    val bytes = ByteArray(12).also { it[6] = 1 }
    private val owner = intArrayOf(-1, -1)

    /** 更新一个手指。[pointer] 是系统给这个手指的编号。有变化返回 true。 */
    fun set(pointer: Int, down: Boolean, x: Int, y: Int): Boolean {
        var slot = if (owner[0] == pointer) 0 else if (owner[1] == pointer) 1 else -1
        if (slot < 0) {
            if (!down) return false
            slot = if (owner[0] < 0) 0 else if (owner[1] < 0) 1 else return false
            owner[slot] = pointer
        }
        val o = slot * 6
        bytes[o + 1] = if (down) 1 else 0
        bytes[o + 2] = x.toByte()
        bytes[o + 3] = (x shr 8).toByte()
        bytes[o + 4] = y.toByte()
        bytes[o + 5] = (y shr 8).toByte()
        if (!down) owner[slot] = -1
        return true
    }

    /** 把按着的手指全部抬起（带着最后的坐标）。有手指被抬起返回 true。三指手势开始时用。 */
    fun releaseAll(): Boolean {
        var any = false
        for (slot in 0..1) if (owner[slot] >= 0) {
            owner[slot] = -1
            bytes[slot * 6 + 1] = 0
            any = true
        }
        return any
    }

    /** 发出去以后调：把已经抬起的手指的位置清空。 */
    fun sent() {
        for (slot in 0..1) if (owner[slot] < 0) {
            val o = slot * 6
            for (i in 1..5) bytes[o + i] = 0
        }
    }
}
