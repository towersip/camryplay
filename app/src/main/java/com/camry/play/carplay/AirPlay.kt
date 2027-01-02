package com.camry.play.carplay

import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 投屏接收端的控制面。监听一直开着，手机每次连上来是一个会话：
 * 握手 → 设备信息 → 建会话（事件通道、对时）→ 建流（画面、iAP2 隧道）。
 * 每条连接一个线程，都阻塞在读上，没有轮询。画面那条线上每帧不分配内存。
 * 音频（100 主声道、101 提示音、102 音乐）每一路一个 UDP 端口、一个线程；缓冲音频（103）不接。
 */
class AirPlay(
    /** 设备信息。可以随时换，下一次手机来问时生效。 */
    @Volatile var config: Info.Config,
    private val id: Identity,
    private val store: PairStore,
    private val auth: Iap2Session.Auth,
    private val random: (Int) -> ByteArray,
    private val host: Host,
    private val setupTimeoutMs: Long = 20_000L,
) {
    interface Host {
        fun log(msg: String)

        /** 手机过了握手，会话开始。 */
        fun onSession(phone: String)

        /** 手机报了自己的名字。 */
        fun onPhone(name: String) {}

        /** 手机说可以开始了（RECORD）。 */
        fun onRecord()

        /** 手机发来的命令：duckAudio、unduckAudio、requestUI、disableBluetooth、modesChanged…… */
        fun onCommand(type: String, params: Map<*, *>?)

        /** 手机连上了 iAP2 隧道：该由我们这边发起 iAP2 的同步了。 */
        fun onTunnelOpen()

        /** 隧道里手机发来的 iAP2 字节。buf 只在这次调用里有效。 */
        fun onTunnel(buf: ByteArray, off: Int, len: Int)

        /** 画面流的解码参数：SPS、PPS，已经是起始码格式，可以直接喂给解码器。 */
        fun onVideoConfig(sets: ByteArray)

        /** 一帧画面，从 buf 的当前位置到末尾，已经是起始码格式。buf 是直接缓冲区，只在这次调用里有效。[key] 是这一帧里有没有关键帧。 */
        fun onVideoFrame(buf: ByteBuffer, key: Boolean)

        /**
         * 手机开了一路音频。[id] 是 0 到 7 的编号，[format] 是它挑的格式位（见 [Info.codec]），
         * [input] 是这一路要不要我们送麦克风（用 [micSend]），[frames] 是它要求的每包采样数（没要求是 0）。
         * 返回 false 就不接这一路。
         */
        fun onAudioOpen(id: Int, type: Int, audioType: String, format: Int, input: Boolean, frames: Int): Boolean

        /** 一包音频，已经解密，[off] 前面 12 字节是包头。在这一路自己的线程上调；buf 只在这次调用里有效。 */
        fun onAudio(id: Int, buf: ByteArray, off: Int, len: Int)

        /** 这一路音频在 [nowNs] 时刻实际已经播出的 RTP 采样位置；未提供时返回 -1L，退回时间推算。 */
        fun onAudioSampleTime(id: Int, nowNs: Long): Long = -1L

        /** 这一路只关一次。与 [onAudio] 互斥，且先于 [onSessionEnd]。 */
        fun onAudioClose(id: Int)

        /** 会话结束。监听还开着，手机可以再连。 */
        fun onSessionEnd(reason: String)
    }

    private companion object {
        const val PLIST = "application/x-apple-binary-plist"
        const val TLV = "application/pairing+tlv8"
        const val OCTETS = "application/octet-stream"
        const val TUNNEL_CLIENT = "E9459FD0-BCAD-4C45-820F-1E72447EF2F2"
        const val MAX_FRAME = 8 shl 20
        const val NTP_OFFSET = 2208988800L
        val MARK = ByteArray(12) { 0xA5.toByte() }
        // 只在建流期间计时。用单调时钟，车机刚上电校时不能把截止时间推迟。
        val deadlines = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "airplay-setup").apply { isDaemon = true }
        }.apply {
            removeOnCancelPolicy = true
            setKeepAliveTime(30, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
        }
    }

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var session: Session? = null
    // 尚未完成握手的连接也属于当前监听器，停止后不能再接管投屏。
    private val pending = HashSet<Socket>()
    // UDP 线程可能在会话结束通知之后退出。按音轨实例登记，避免旧线程误关复用同一编号的新音轨。
    private val audioOwners = arrayOfNulls<Session.AudioStream>(8)

    /** 昼夜是手机一连上事件通道就要知道的，先记着。 */
    @Volatile
    private var night = false

    /** 提前算好的一份配对数据，见 [prepare]。每份只用一次。 */
    private val ready = AtomicReference<Srp>()

    val port: Int get() = server?.localPort ?: 0

    /** 是否有手机已经连上投屏端口（正在握手或已建立会话）。 */
    val active: Boolean
        @Synchronized get() = session != null || pending.isNotEmpty()

    /** 手机每次连上都要重新配对。车机这头有一半的大数运算和手机无关，趁手机还没来先算好，手机来了直接用。 */
    fun prepare() {
        if (ready.get() == null) ready.compareAndSet(null, Srp(random(16), random(32)))
    }

    /** 开始监听。[port] 给 0 由系统挑。返回实际的端口。 */
    @Synchronized
    fun start(port: Int = 7000, address: InetAddress? = null): Int {
        server?.let { return it.localPort }
        val s = ServerSocket(port, 2, address)
        server = s
        Thread({ accept(s) }, "airplay").start()
        return s.localPort
    }

    @Synchronized
    fun stop() {
        val s = server ?: return
        server = null
        quiet { s.close() }
        disconnect("已停止")
    }

    /** 一次只有一个会话。过了握手的才算数：新的过了握手，旧的让位；没过握手的连接碰不到正在用的会话。 */
    @Synchronized
    private fun current(x: Session, c: Socket) {
        if (!pending.remove(c)) throw IOException("监听已停止")
        retire("手机重新连接")
        session = x
        x.awaitScreen()
        host.onSession(c.inetAddress.hostAddress ?: "")
    }

    private fun retire(reason: String) {
        val old = session ?: return
        old.end(reason)
        // 另一条线程可能正在收尾。新会话的开始通知一定排在旧会话的结束通知之后。
        finished(old, reason)
    }

    @Synchronized
    private fun finished(x: Session, reason: String) {
        if (session !== x) return
        // 与 openAudio 串行化：确保会话结束后旧线程不会再调用 host.onAudioOpen，避免残留 Audio.played 音频焦点。
        synchronized(audioOwners) {
            session = null
            // 若 UDP 线程还在退出，由这里认领剩余关闭通知。它晚到的 finish() 不会再次关闭或碰到新音轨。
            for (a in audioOwners) if (a != null && a.belongsTo(x)) a.releaseOutput()
        }
        host.onSessionEnd(reason)
    }

    private fun accept(s: ServerSocket) {
        while (!s.isClosed) {
            val c = try {
                s.accept()
            } catch (e: Exception) {
                break
            }
            synchronized(this) {
                if (server !== s) {
                    quiet { c.close() }
                    return
                }
                pending.add(c)
            }
            Thread({
                var x: Session? = null
                try {
                    x = Session(c)
                    x.run()
                } catch (e: Exception) {
                    x?.end("控制线程异常：${e.message ?: e.javaClass.simpleName}")
                } finally {
                    quiet { c.close() }
                    synchronized(this) { pending.remove(c) }
                }
                if (server === s) prepare()               // 给下一次连接
            }, "airplay-control").start()
        }
    }

    private inline fun quiet(f: () -> Unit) {
        try {
            f()
        } catch (e: Exception) {
        }
    }

    // ---------------------------------------------------------------- 发给手机
    // 这几个都只是把东西放进队列，由会话自己的线程去加密、发送：主线程可以直接调。

    /** 用户取消、切换或断开时，已接入但还没过握手的连接也作废。保留监听供下一次使用。 */
    @Synchronized
    fun disconnect(reason: String) {
        for (c in pending) quiet { c.close() }
        pending.clear()
        retire(reason)
    }

    fun nightMode(on: Boolean) {
        night = on
        session?.command("setNightMode", mapOf("nightMode" to on))
    }

    /** 触摸：[report] 是 [TouchReport] 的 12 字节。每次移动都调，不分配内存。 */
    fun touch(report: ByteArray) {
        session?.touch(report)
    }

    /** 媒体键按一下：发序号，再发 0。没在投屏返回 false。 */
    fun mediaKey(key: Int): Boolean {
        val s = session ?: return false
        return s.hidPair(Info.MEDIA, byteArrayOf(key.toByte()), byteArrayOf(Info.KEY_NONE.toByte()))
    }

    /** 发送 CarPlay 原生 HID Home 键（AC Home 0x0223），用于从全屏应用切回分屏仪表盘。 */
    fun homeKey(): Boolean = mediaKey(Info.KEY_HOME)

    /** 设置修改要等手机重新获取 /info 才生效。按键坐标跟随当前会话上报的布局。 */
    internal val dockBottom: Boolean get() = session?.display?.dockBottom ?: config.dockBottom
    internal val widthMm: Int get() = session?.display?.widthMm ?: config.widthMm

    /** 在 CarPlay 画面 (x, y) 发送一次成对的按下+抬起触控事件（走可靠 FIFO 命令队列，不被移动合帧吞掉）。 */
    fun tap(x: Int, y: Int): Boolean {
        val s = session ?: return false
        val display = s.display
        val cx = x.coerceIn(0, maxOf(0, display.width - 1))
        val cy = y.coerceIn(0, maxOf(0, display.height - 1))
        val loX = (cx and 0xff).toByte()
        val hiX = (cx shr 8).toByte()
        val loY = (cy and 0xff).toByte()
        val hiY = (cy shr 8).toByte()
        return s.hidPair(
            Info.TOUCH,
            byteArrayOf(0, 1, loX, hiX, loY, hiY, 1, 0, 0, 0, 0, 0),
            byteArrayOf(0, 0, loX, hiX, loY, hiY, 1, 0, 0, 0, 0, 0),
        )
    }

    /** 电话键按一下（[Info.PHONE_HOOK] 接听、[Info.PHONE_DROP] 挂断），再松开。没在投屏返回 false。 */
    fun phoneKey(key: Int): Boolean {
        val s = session ?: return false
        return s.hidPair(Info.PHONE, byteArrayOf(key.toByte()), byteArrayOf(Info.KEY_NONE.toByte()))
    }

    /** 通知手机在 CarPlay 画面打开指定界面（例如 "mobilephone:" 拨号页）。没在投屏返回 false。 */
    fun requestUi(url: String? = null): Boolean {
        val s = session ?: return false
        return s.command("requestUI", if (url.isNullOrEmpty()) null else mapOf("url" to url))
    }

    /** Siri 键按下（[down]）或松开。没在投屏返回 false。 */
    fun siri(down: Boolean): Boolean {
        val s = session ?: return false
        return s.command("requestSiri", mapOf("siriAction" to if (down) 2 else 3))
    }

    /** 让手机重发一个关键帧（解码卡住时）。 */
    fun forceKeyFrame() {
        session?.command("forceKeyFrame", null)
    }

    /** 往 iAP2 隧道里发字节。 */
    fun tunnelWrite(buf: ByteArray, len: Int) {
        session?.command("iAPSendMessage", mapOf("data" to buf.copyOf(len)))
    }

    /**
     * 发一包麦克风的声音（已经按那一路的格式编好）。[step] 是这一包占的时钟数。
     * 在麦克风的线程上调，会做加密和发送。那一路已经关了返回 false。
     */
    fun micSend(id: Int, buf: ByteArray, off: Int, len: Int, step: Int): Boolean = session?.micSend(id, buf, off, len, step) ?: false

    // ---------------------------------------------------------------- 一个会话

    private inner class Session(private val control: Socket) {
        private val peer: InetAddress = control.inetAddress
        @Volatile var display = config
            private set
        private val pairing = Pairing(id, store, { ready.getAndSet(null) }, random)
        @Volatile
        private var frames: Frames? = null

        @Volatile
        private var shared: ByteArray? = null
        private val out: OutputStream = control.getOutputStream()

        @Volatile
        private var ended = false
        private var setupDeadline: ScheduledFuture<*>? = null
        private val closers = ArrayList<java.io.Closeable>()

        @Volatile
        private var eventFrames: Frames? = null

        /** 事件通道连上以后才收东西；所有发给手机的命令都从这里排队出去。 */
        @Volatile
        private var outbox: Outbox? = null
        private var cseq = 0

        // 触摸命令整条预先拼好，每次只改 CSeq 和 12 字节报告
        private val touchHead = "POST /command RTSP/1.0\r\nContent-Type: $PLIST\r\nContent-Length: ".toByteArray(Charsets.US_ASCII)
        private val touchBody = Plist.encode(linkedMapOf("type" to "hidSendReport", "uuid" to Info.TOUCH, "hidReport" to MARK))
        private val touchAt = indexOf(touchBody, MARK)
        private val touchMsg = ByteArray(touchHead.size + 40 + touchBody.size)

        fun run() {
            var reason = "手机断开了连接"
            try {
                control.tcpNoDelay = true
                control.keepAlive = true
                control.soTimeout = 15000          // 握手期间的读超时
                serve(control.getInputStream())
            } catch (e: java.net.SocketTimeoutException) {
                reason = if (shared == null) "握手超时" else "手机建流超时"
            } catch (e: IOException) {
                reason = e.message ?: "连接出错"
            } catch (e: Plist.Bad) {
                reason = "手机发来的数据不对：${e.message}"
            } catch (e: Exception) {
                reason = "会话异常：${e.message ?: e.javaClass.simpleName}"
            }
            end(reason)
            frames?.closeRead()
        }

        // RECORD 可能早于画面 SETUP。即使控制通道不断收到保活消息，也不能一直等下去。
        @Synchronized
        fun awaitScreen() {
            if (!ended) setupDeadline = deadlines.schedule(
                { end("手机建流超时", setupOnly = true) }, setupTimeoutMs, TimeUnit.MILLISECONDS,
            )
        }

        @Synchronized
        private fun cancelDeadline() {
            setupDeadline?.cancel(false)
            setupDeadline = null
        }

        fun end(reason: String, setupOnly: Boolean = false) {
            synchronized(this) {
                if (ended || (setupOnly && setupDeadline == null)) return
                ended = true
                cancelDeadline()
            }
            quiet { control.shutdownOutput() }
            quiet { control.close() }
            synchronized(closers) {
                for (c in closers) {
                    // 画面流和发送线程可能在本地/内核里阻塞，先两头 shutdown 再关描述符立刻叫醒
                    if (c is Socket) {
                        quiet { c.shutdownInput() }
                        quiet { c.shutdownOutput() }
                    }
                    quiet { c.close() }
                }
                closers.clear()
            }
            synchronized(audio) { for (a in audio) a?.close() }
            outbox?.close()
            // 发送线程可能正在写半开连接，不能在主线程等 closeWrite() 的锁。
            val f1 = frames
            val f2 = eventFrames
            if (f1 != null || f2 != null) {
                Thread({
                    quiet { f1?.closeWrite() }
                    quiet { f2?.closeWrite() }
                }, "airplay-close").apply {
                    isDaemon = true
                    start()
                }
            }
            if (shared != null) finished(this, reason)
        }

        private fun <T : java.io.Closeable> own(c: T): T {
            synchronized(closers) { closers.add(c) }
            if (ended) quiet { c.close() }
            return c
        }

        // ------------------------------------------------------------ 控制连接

        private var rbuf = ByteArray(4096)
        private var rlen = 0

        private fun serve(input: InputStream) {
            while (true) {
                val f = frames
                if (f == null) {
                    grow(1024)
                    val n = input.read(rbuf, rlen, rbuf.size - rlen)
                    if (n < 0) return
                    rlen += n
                } else {
                    val n = f.read(input)
                    if (n < 0) return
                    grow(n)
                    System.arraycopy(f.buf, 0, rbuf, rlen, n)
                    rlen += n
                }
                while (request()) Unit
            }
        }

        private fun grow(n: Int) {
            if (rlen + n <= rbuf.size) return
            if (rlen + n > (1 shl 20)) throw IOException("请求太大")
            rbuf = rbuf.copyOf(maxOf(rbuf.size * 2, rlen + n))
        }

        /** 缓冲区里有一条完整的请求就处理掉，返回 true。 */
        private fun request(): Boolean {
            val end = headerEnd(rbuf, rlen)
            if (end < 0) return false
            val head = String(rbuf, 0, end, Charsets.ISO_8859_1)
            val length = header(head, "content-length")?.toIntOrNull() ?: 0
            if (length < 0 || length > (1 shl 20)) throw IOException("请求太大")
            if (rlen < end + 4 + length) return false
            val body = rbuf.copyOfRange(end + 4, end + 4 + length)
            val total = end + 4 + length
            System.arraycopy(rbuf, total, rbuf, 0, rlen - total)
            rlen -= total

            val line = head.substringBefore("\r\n").split(' ')
            if (line.size != 3) throw IOException("请求行不对")
            handle(line[0], line[1], line[2], header(head, "cseq"), body)
            return true
        }

        private fun reply(protocol: String, cseq: String?, status: String, type: String?, body: ByteArray?) {
            val h = StringBuilder(128)
            h.append(protocol).append(' ').append(status).append("\r\n")
            if (cseq != null) h.append("CSeq: ").append(cseq).append("\r\n")
            if (type != null) h.append("Content-Type: ").append(type).append("\r\n")
            h.append("Content-Length: ").append(body?.size ?: 0).append("\r\n\r\n")
            val head = h.toString().toByteArray(Charsets.ISO_8859_1)
            val all = if (body == null) head else head + body
            val f = frames
            if (f == null) {
                out.write(all)
                out.flush()
            } else {
                f.write(out, all, 0, all.size)
            }
        }

        private fun handle(method: String, path: String, protocol: String, cseq: String?, body: ByteArray) {
            if (ended || (shared != null && session !== this)) throw IOException("会话已结束")
            fun ok(type: String? = null, data: ByteArray? = null) = reply(protocol, cseq, "200 OK", type, data)
            when {
                path.endsWith("/pair-setup") -> ok(TLV, pairing.setup(body))
                path.endsWith("/pair-verify") -> {
                    ok(TLV, pairing.verify(body))
                    val s = pairing.shared
                    if (s != null && shared == null) {
                        // 这一条回完，后面两个方向都加密。密钥的名字是从手机那头看的：它「写」的我们来读
                        shared = s
                        frames = Frames(s, "Control-Salt", "Control-Write-Encryption-Key", "Control-Read-Encryption-Key")
                        // 从握手完成起由独立的建流计时器接管，不能用每次读都会重置的超时。
                        control.soTimeout = 0
                        current(this, control)
                    }
                }
                path.endsWith("/info") -> {
                    display = config
                    ok(PLIST, Info.build(display, id))
                }
                // 下面这些都要用握手换出来的密钥
                shared == null && (method == "SETUP" || method == "RECORD" || path.endsWith("/command") ||
                    path.endsWith("/auth-setup")) -> throw IOException("手机没过握手就发了 $method")
                path.endsWith("/auth-setup") -> {
                    val r = authSetup(body)
                    if (r == null) reply(protocol, cseq, "400 Bad Request", null, null) else ok(OCTETS, r)
                }
                method == "SETUP" -> {
                    val p = Plist.decode(body) as? Map<*, *> ?: throw Plist.Bad("SETUP 不是字典")
                    val streams = p["streams"] as? List<*>
                    ok(PLIST, Plist.encode(if (streams == null) setupSession(p) else setupStreams(streams)))
                }
                method == "RECORD" -> {
                    ok()
                    host.onRecord()
                }
                method == "POST" && path.endsWith("/command") -> {
                    ok()
                    val p = (if (body.isEmpty()) null else Plist.decode(body)) as? Map<*, *>
                    val type = p?.get("type") as? String
                    if (type != null) host.onCommand(type, p["params"] as? Map<*, *>)
                }
                method == "TEARDOWN" -> {
                    ok()
                    val p = (if (body.isEmpty()) null else Plist.decode(body)) as? Map<*, *>
                    // 点了名的只关那几路音频；整个会话的拆除等手机关连接
                    val streams = p?.get("streams") as? List<*>
                    if (streams == null) {
                        host.log("手机要求结束会话")
                    } else {
                        for (x in streams) {
                            val request = x as? Map<*, *> ?: continue
                            synchronized(audio) {
                                for (a in audio) {
                                    if (a != null && matchesAudioStream(request, a.type, a.audioType, a.conn)) a.close()
                                }
                            }
                        }
                    }
                }
                path.endsWith("/feedback") -> {
                    val list = feedback()
                    if (list == null) ok() else ok(PLIST, Plist.encode(linkedMapOf("streams" to list)))
                }
                else -> ok()      // GET_PARAMETER、SET_PARAMETER、OPTIONS……一律回空
            }
        }

        /**
         * 投屏这一侧的苹果鉴权：和手机再换一次临时密钥，让鉴权芯片对两个公钥的摘要签名，
         * 签名用换出来的密钥做 AES-CTR 加密后连同证书一起回给手机。
         */
        private fun authSetup(body: ByteArray): ByteArray? {
            if (body.size != 33 || body[0].toInt() != 1) return null
            val theirs = body.copyOfRange(1, 33)
            val priv = random(32)
            val pub = Crypto.x25519Public(priv)
            val secret = ByteArray(32)
            if (!Crypto.x25519(secret, priv, theirs)) return null
            val cert = auth.certificate() ?: throw IOException("读不出鉴权芯片的证书")
            val digest = MessageDigest.getInstance(if (auth.protocol >= 3) "SHA-256" else "SHA-1").digest(pub + theirs)
            val sig = auth.sign(digest) ?: throw IOException("鉴权芯片没有给出签名")
            val sha = MessageDigest.getInstance("SHA-1")
            val key = sha.digest("AES-KEY".toByteArray(Charsets.US_ASCII) + secret).copyOf(16)
            val iv = sha.digest("AES-IV".toByteArray(Charsets.US_ASCII) + secret).copyOf(16)
            val aes = Cipher.getInstance("AES/CTR/NoPadding")
            aes.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val enc = aes.doFinal(sig)
            return pub + be32(cert.size) + cert + be32(enc.size) + enc
        }

        private fun be32(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())

        // ------------------------------------------------------------ 建会话：事件通道和对时

        private fun setupSession(p: Map<*, *>): Map<String, Any?> {
            host.log("手机：${p["name"]} ${p["model"]} iOS ${p["osVersion"]}")
            host.onPhone(p["name"] as? String ?: "")
            val events = own(ServerSocket(0, 1))
            val timing = own(DatagramSocket())
            thread("airplay-event") { serveEvents(events) }
            thread("airplay-time") { serveTiming(timing) }
            val r = linkedMapOf<String, Any?>(
                "timingPort" to timing.localPort,
                "eventPort" to events.localPort,
                "enabledFeatures" to listOf("iAPChannel", "viewAreas"),
            )
            if (p["keepAliveLowPower"] == true || p["keepAliveLowPower"] == 1L) {
                // 手机要一个保活端口：开着就行，发来的东西不用看
                r["keepAlivePort"] = own(DatagramSocket()).localPort
            }
            return r
        }

        private fun thread(name: String, body: () -> Unit) {
            Thread({
                try {
                    body()
                } catch (e: Exception) {
                    end(name + "：" + (e.message ?: e.javaClass.simpleName))
                }
            }, name).start()
        }

        /** 等手机连上某个流的端口。只认控制连接的那个地址，15 秒不来则超时退出防止永久挂起。 */
        private fun acceptPeer(s: ServerSocket): Socket {
            s.soTimeout = 15_000
            while (true) {
                val c = s.accept()
                if (c.inetAddress == peer) {
                    quiet { s.close() }
                    return own(c)
                }
                quiet { c.close() }
            }
        }

        private fun serveEvents(listener: ServerSocket) {
            val c = acceptPeer(listener)
            c.tcpNoDelay = true
            // 这条通道上密钥的名字是从车机这头看的
            val f = Frames(shared!!, "Events-Salt", "Events-Read-Encryption-Key", "Events-Write-Encryption-Key")
            val o = c.getOutputStream()
            val box = Outbox()
            eventFrames = f
            outbox = box
            if (ended) {
                f.closeWrite()
                box.close()
                f.closeRead()
                return
            }
            thread("airplay-send") { sendLoop(box, f, o) }
            command("setNightMode", mapOf("nightMode" to night))
            try {
                val input = c.getInputStream()
                val box = Replies()
                while (true) {
                    val n = f.read(input)
                    if (n < 0) break
                    box.add(f.buf, n)
                    while (true) {
                        val head = box.next() ?: break
                        // 手机对我们命令的应答不用看；它要是在这条通道上发请求，回一个 200
                        if (head.isNotEmpty()) {
                            val reply = "RTSP/1.0 200 OK\r\nCSeq: ${header(head, "cseq") ?: "0"}\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII)
                            f.write(o, reply, 0, reply.size)
                        }
                    }
                }
                end("事件通道断了")
            } finally {
                f.closeRead()
            }
        }

        fun command(type: String, params: Map<String, Any?>?): Boolean {
            val box = outbox ?: return false
            if (ended) return false
            val p = linkedMapOf<String, Any?>("type" to type)
            if (params != null) p["params"] = params
            if (box.command(Plist.encode(p))) return true
            if (!ended) end("事件通道堵住了")
            return false
        }

        fun hidPair(uid: String, down: ByteArray, up: ByteArray): Boolean {
            val box = outbox ?: return false
            if (ended) return false
            fun body(report: ByteArray) = Plist.encode(linkedMapOf("type" to "hidSendReport", "uuid" to uid, "hidReport" to report))
            return box.commandPair(body(down), body(up), tap = uid == Info.TOUCH)
        }

        fun touch(report: ByteArray) {
            outbox?.touch(report)
        }

        /** 发送线程：队列里有东西就取出来发。 */
        private fun sendLoop(box: Outbox, f: Frames, o: OutputStream) {
            val report = ByteArray(12)
            while (true) {
                val x = box.take(report) ?: return
                if (x === Outbox.TOUCH) {
                    // 触摸的整条消息是预先拼好的：填上长度、序号和报告就发，不经过 plist 编码，不分配内存
                    var n = touchHead.size
                    System.arraycopy(touchHead, 0, touchMsg, 0, n)
                    n = digits(touchMsg, n, touchBody.size)
                    n = ascii(touchMsg, n, "\r\nCSeq: ")
                    n = digits(touchMsg, n, ++cseq)
                    n = ascii(touchMsg, n, "\r\n\r\n")
                    System.arraycopy(touchBody, 0, touchMsg, n, touchBody.size)
                    System.arraycopy(report, 0, touchMsg, n + touchAt, 12)
                    f.write(o, touchMsg, 0, n + touchBody.size)
                } else {
                    val head = "POST /command RTSP/1.0\r\nContent-Type: $PLIST\r\nContent-Length: ${x.size}\r\nCSeq: ${++cseq}\r\n\r\n".toByteArray(Charsets.US_ASCII)
                    f.write(o, head + x, 0, head.size + x.size)
                }
            }
        }

        private fun ascii(b: ByteArray, at: Int, s: String): Int {
            for (i in s.indices) b[at + i] = s[i].code.toByte()
            return at + s.length
        }

        private fun digits(b: ByteArray, at: Int, v: Int): Int {
            var n = 1
            var t = v
            while (t >= 10) {
                t /= 10
                n++
            }
            t = v
            for (i in n - 1 downTo 0) {
                b[at + i] = ('0'.code + t % 10).toByte()
                t /= 10
            }
            return at + n
        }

        /** 对时：手机问一次答一次，把它的发送时间抄回去，再填上我们收到和发出的时间。 */
        private fun serveTiming(s: DatagramSocket) {
            val buf = ByteArray(64)
            val packet = DatagramPacket(buf, buf.size)
            while (true) {
                packet.length = buf.size
                s.receive(packet)
                if (packet.length < 32 || buf[1] != 0xD2.toByte()) continue
                buf[1] = 0xD3.toByte()
                System.arraycopy(buf, 24, buf, 8, 8)
                val now = ntp()
                for (i in 0 until 8) {
                    val b = (now ushr (56 - 8 * i)).toByte()
                    buf[16 + i] = b
                    buf[24 + i] = b
                }
                packet.length = 32
                s.send(packet)
            }
        }

        private fun ntp(): Long {
            val ms = System.currentTimeMillis()
            return ((ms / 1000 + NTP_OFFSET) shl 32) or ((ms % 1000 shl 32) / 1000)
        }

        // ------------------------------------------------------------ 建流

        private fun setupStreams(streams: List<*>): Map<String, Any?> {
            val accepted = ArrayList<Any?>()
            for (x in streams) {
                val s = x as? Map<*, *> ?: continue
                val type = (s["type"] as? Long)?.toInt() ?: continue
                val conn = s["streamConnectionID"] as? Long
                if (type == 110 && conn != null) {
                    val listener = own(ServerSocket(0, 1))
                    val key = streamKey(conn, "DataStream-Output-Encryption-Key")
                    thread("airplay-screen") { serveScreen(listener, key) }
                    accepted.add(linkedMapOf<String, Any?>("type" to 110, "dataPort" to listener.localPort))
                } else if (type == 130 && TUNNEL_CLIENT.equals(s["clientTypeUUID"] as? String, ignoreCase = true) && s["seed"] is Long) {
                    val listener = own(ServerSocket(0, 1))
                    // 隧道的密钥用的是 seed，不是连接号
                    val salt = "DataStream-Salt" + (s["seed"] as Long).toULong().toString()
                    thread("airplay-iap") { serveTunnel(listener, salt) }
                    val r = linkedMapOf<String, Any?>("type" to 130, "streamID" to 1, "dataPort" to listener.localPort)
                    if (conn != null) r["streamConnectionID"] = conn
                    accepted.add(r)
                } else if ((type == 100 || type == 101 || type == 102) && conn != null) {
                    val a = openAudio(type, conn, s)
                    if (a == null) {
                        host.log("没有接的音频：类型 $type ${s["audioType"] ?: ""} 格式 ${s["audioFormat"]}")
                    } else {
                        accepted.add(linkedMapOf<String, Any?>("type" to type, "dataPort" to a.data.localPort, "controlPort" to a.control.localPort, "streamConnectionID" to conn))
                    }
                } else {
                    host.log("没有接的流：类型 $type ${s["audioType"] ?: ""}")
                }
            }
            return linkedMapOf("streams" to accepted)
        }

        /** 一路流的密钥。连接号按无符号数写进盐里；[info] 分手机发来的和我们发出去的两种。 */
        private fun streamKey(conn: Long, info: String) = Crypto.hkdf(shared!!, "DataStream-Salt" + conn.toULong().toString(), info)

        // ------------------------------------------------------------ 音频

        private val audio = arrayOfNulls<AudioStream>(audioOwners.size)

        private fun truthy(v: Any?) = v == true || (v is Long && v != 0L)

        private fun openAudio(type: Int, conn: Long, s: Map<*, *>): AudioStream? {
            val format = (s["audioFormat"] as? Long)?.toInt() ?: 0
            val clock = Info.rate(format)
            if (clock == 0) return null
            val audioType = s["audioType"] as? String ?: ""
            // 麦克风：通话和语音一定要；别的看手机说没说要，没说就看它给没给收麦克风的端口
            val port = (s["dataPort"] as? Long)?.toInt() ?: 0
            val wanted = audioType == "telephony" || audioType == "speechRecognition" ||
                ((audioType == "default" || audioType == "compatibility") && (if (s.containsKey("input")) truthy(s["input"]) else port > 0))
            val a: AudioStream
            synchronized(audio) {
                // 同一种（类型、用途）再建一次是替换
                for (old in audio) if (old != null && old.type == type && old.audioType == audioType) old.close()
                val id = audio.indexOfFirst { it == null }
                if (id < 0) return null
                a = AudioStream(id, type, audioType, conn, clock, if (wanted && port in 1..65535) port else 0)
                audio[id] = a
            }
            val opened = synchronized(audioOwners) {
                if (ended || session !== this) false
                else if (!host.onAudioOpen(a.id, type, audioType, format, a.input, (s["framesPerPacket"] as? Long)?.toInt() ?: 0)) false
                else {
                    audioOwners[a.id] = a
                    true
                }
            }
            if (!opened) {
                a.close()
                synchronized(audio) { audio[a.id] = null }
                return null
            }
            Thread({ a.run() }, "airplay-audio").start()
            return a
        }

        fun micSend(id: Int, buf: ByteArray, off: Int, len: Int, step: Int): Boolean {
            val a = (if (id in audio.indices) audio[id] else null) ?: return false
            return a.send(buf, off, len, step)
        }

        /** 回给手机的播放进度：每一路正在放的音频，放到第几个采样了。没有音频返回 null。 */
        private fun feedback(): List<Any?>? {
            var list: ArrayList<Any?>? = null
            synchronized(audio) {
                for (a in audio) {
                    if (a == null) continue
                    val m = linkedMapOf<String, Any?>("type" to a.type, "sampleRate" to a.clock)
                    val at = a.firstAt
                    if (at != 0L) {
                        val now = System.nanoTime()
                        val real = host.onAudioSampleTime(a.id, now)
                        m["streamConnectionID"] = a.conn
                        m["timestamp"] = ntp()
                        m["timestampRawNs"] = now
                        m["sampleTime"] = if (real >= 0L) (real and 0xffffffffL)
                        else (a.firstTime + (now - at) * a.clock / 1000000000L) and 0xffffffffL
                    }
                    if (list == null) list = ArrayList()
                    list!!.add(m)
                }
            }
            return list
        }

        /**
         * 一路音频。手机往 [data] 发 RTP 包：12 字节的头不加密，后面是密文、16 字节校验，
         * 最后 8 字节是这一包的 nonce；头的第 4 到 11 字节当附加数据。验不过的包单独丢掉。
         * 麦克风反过来用同样的格式发到手机给的端口。
         */
        inner class AudioStream(val id: Int, val type: Int, val audioType: String, val conn: Long, val clock: Int, micPort: Int) {
            fun belongsTo(s: Session): Boolean = this@Session === s
            // 断线线程要等最后一次写入结束，各音轨之间仍可并行收包。
            private val delivery = Any()
            private val music = Info.isMusic(type, audioType)
            val data = DatagramSocket().apply {
                // 热点短暂停顿后可能一次涌入多包，给接收线程留出解码、写音轨的时间。
                if (music) quiet { if (receiveBufferSize < 262144) receiveBufferSize = 262144 }
                // 无线热点开启了 WMM QoS：通话和语音包标为 DSCP EF (0xB8) 进最高优先级 AC_VO 语音队列，避免被视频大包排队拖慢
                if (audioType == "telephony" || audioType == "speechRecognition") {
                    quiet { trafficClass = 0xB8 }
                }
            }

            /** 控制端口只是开着：手机往这里发的东西不用看，我们也不发。 */
            val control = try {
                DatagramSocket()
            } catch (e: Exception) {
                quiet { data.close() }
                throw e
            }
            val input = micPort > 0

            /** 第一包到的时刻（纳秒）和它的时间戳，回播放进度用。 */
            @Volatile
            var firstAt = 0L
            var firstTime = 0L

            private var mic = if (input) Crypto.aeadNew(streamKey(conn, "DataStream-Input-Encryption-Key")) else 0L
            private val micBuf = ByteArray(1500)
            private val micPacket = DatagramPacket(micBuf, 0, peer, if (input) micPort else 1)
            private val micNonce = ByteArray(12)
            private val micAad = ByteArray(8)
            private var sequence = 0
            private var time = 0
            private var counter = 0L

            fun run() {
                val ctx = Crypto.aeadNew(streamKey(conn, "DataStream-Output-Encryption-Key"))
                if (ctx == 0L) {
                    finish()
                    return
                }
                val buf = ByteArray(AudioPackets.PACKET_BYTES)
                val packet = DatagramPacket(buf, buf.size)
                val nonce = ByteArray(12)
                val aad = ByteArray(8)
                val packets = AudioPackets(music) { bytes, length ->
                    synchronized(delivery) {
                        if (!ended && !data.isClosed && session === this@Session) host.onAudio(id, bytes, 12, length)
                    }
                }
                var timeout = 0
                try {
                    while (!ended && !data.isClosed) {
                        val wait = packets.timeout(System.nanoTime() / 1_000_000L)
                        if (timeout != wait) {
                            data.soTimeout = wait
                            timeout = wait
                        }
                        packet.setData(buf, 0, buf.size)
                        try {
                            data.receive(packet)
                        } catch (_: java.net.SocketTimeoutException) {
                            continue
                        }
                        val n = packet.length
                        if (n < 12 + Crypto.TAG + 8 || packet.address != peer) continue
                        System.arraycopy(buf, n - 8, nonce, 4, 8)
                        System.arraycopy(buf, 4, aad, 0, 8)
                        val m = Crypto.open(ctx, nonce, aad, 0, 8, buf, 12, n - 20)
                        if (m <= 0) continue
                        if (firstAt == 0L) {
                            firstTime = (buf[4].toLong() and 0xff shl 24) or (buf[5].toLong() and 0xff shl 16) or (buf[6].toLong() and 0xff shl 8) or (buf[7].toLong() and 0xff)
                            firstAt = System.nanoTime()
                        }
                        packets.offer(buf, m, System.nanoTime() / 1_000_000L)
                    }
                } catch (e: Exception) {
                    if (!ended && !data.isClosed) host.log("音频接收中断（$type $audioType）：$e")
                } finally {
                    Crypto.aeadFree(ctx)
                    finish()
                    if (packets.recovered > 0 || packets.missed > 0) {
                        host.log("音频（$type $audioType）重排恢复 ${packets.recovered} 包，缺 ${packets.missed} 包")
                    }
                }
            }

            fun releaseOutput() {
                synchronized(audioOwners) {
                    if (audioOwners[id] === this) {
                        audioOwners[id] = null
                        synchronized(delivery) { host.onAudioClose(id) }
                    }
                }
            }

            private fun finish() {
                close()
                releaseOutput()
                synchronized(audio) { if (audio[id] === this) audio[id] = null }
            }

            fun close() {
                quiet { data.close() }
                quiet { control.close() }
                synchronized(this) {
                    if (mic != 0L) Crypto.aeadFree(mic)
                    mic = 0
                }
            }

            @Synchronized
            fun send(buf: ByteArray, off: Int, len: Int, step: Int): Boolean {
                if (mic == 0L) return false
                if (len > micBuf.size - 12 - Crypto.TAG - 8) return true
                val b = micBuf
                b[0] = 0x80.toByte()
                b[1] = (type and 0x7f).toByte()
                b[2] = (sequence shr 8).toByte()
                b[3] = sequence.toByte()
                b[4] = (time shr 24).toByte()
                b[5] = (time shr 16).toByte()
                b[6] = (time shr 8).toByte()
                b[7] = time.toByte()
                for (i in 8 until 12) b[i] = 0
                System.arraycopy(buf, off, b, 12, len)
                System.arraycopy(b, 4, micAad, 0, 8)
                Frames.counter(micNonce, counter)
                val n = Crypto.seal(mic, micNonce, micAad, 0, 8, b, 12, len)
                if (n < 0) return false
                System.arraycopy(micNonce, 4, b, 12 + n, 8)
                micPacket.setData(b, 0, 12 + n + 8)
                try {
                    data.send(micPacket)
                } catch (e: IOException) {
                    return false
                }
                sequence = (sequence + 1) and 0xffff
                time += step
                counter++
                return true
            }
        }

        /**
         * 画面流：128 字节的头加内容。头里是内容长度、类型（0 画面、1 解码参数、2 心跳）和时间。
         * 画面是加密的，整个头当附加数据；解出来是一串「4 字节长度 + NAL」，把长度原地改成起始码。
         */
        private fun serveScreen(listener: ServerSocket, key: ByteArray) {
            val c = acceptPeer(listener)
            c.receiveBufferSize = 256 * 1024
            val fd = Crypto.dupFd(descriptor(c))
            if (fd < 0) throw IOException("画面的连接用不了")
            val ctx = Crypto.aeadNew(key)
            if (ctx == 0L) {
                Crypto.closeFd(fd)
                throw IOException("画面解密器建不起来")
            }
            try {
                // 连上后 15 秒内必须收到首包，防止半开连接永久挂死；收到首包后收紧到 5 秒心跳保活
                Crypto.recvLimit(fd, 15)
                cancelDeadline() // 画面连接已接通，后续由首包超时和心跳接管
                val front = ByteBuffer.allocateDirect(128)
                val head = ByteArray(128)
                val nonce = ByteArray(12)
                var body = ByteBuffer.allocateDirect(256 * 1024)
                var count = 0L
                var tightened = false
                while (full(Crypto.recvFully(fd, front, 0, 128))) {
                    // 开始有数据以后，手机没东西画也大约每秒发一个心跳：5 秒什么都没有就是手机不在了
                    if (!tightened) {
                        tightened = true
                        Crypto.recvLimit(fd, 5)
                    }
                    front.position(0)
                    front.get(head)
                    val size = (head[0].toInt() and 0xff) or (head[1].toInt() and 0xff shl 8) or (head[2].toInt() and 0xff shl 16) or (head[3].toInt() and 0xff shl 24)
                    if (size < 0 || size > MAX_FRAME) throw IOException("画面帧太大")
                    if (size > body.capacity()) body = ByteBuffer.allocateDirect(maxOf(size, body.capacity() * 2))
                    if (!full(Crypto.recvFully(fd, body, 0, size)) || ended || session !== this) break
                    when (head[4].toInt()) {
                        0 -> {
                            Frames.counter(nonce, count++)
                            val n = Crypto.openDirect(ctx, nonce, head, 0, 128, body, 0, size)
                            if (n < 0) throw IOException("画面解密校验不过")
                            val kind = Crypto.startCodes(body, n)
                            if (kind < 0) throw IOException("画面数据不成形")
                            body.limit(n)
                            body.position(0)
                            if (ended || session !== this) break
                            host.onVideoFrame(body, kind > 0)
                            body.clear()
                        }
                        1 -> {
                            val b = ByteArray(size)
                            body.position(0)
                            body.get(b)
                            val at = indexOf(b, AVCC, size)
                            val sets = (if (at >= 0) parameterSets(b, at + 4, size) else parameterSets(b, 0, size)) ?: throw IOException("解码参数不成形")
                            if (ended || session !== this) break
                            host.onVideoConfig(sets)
                        }
                    }
                }
                end("画面流断了")
            } catch (e: java.net.SocketTimeoutException) {
                end("手机 5 秒没有任何数据")
            } finally {
                Crypto.aeadFree(ctx)
                Crypto.closeFd(fd)
            }
        }

        /** [Crypto.recvFully] 的结果：收满了是 true，连接关了是 false，别的抛异常。 */
        private fun full(r: Int): Boolean = when (r) {
            1 -> true
            0 -> false
            -1 -> throw java.net.SocketTimeoutException()
            else -> throw IOException("画面的连接出错")
        }

        private val AVCC = "avcC".toByteArray(Charsets.US_ASCII)

        /** iAP2 隧道（手机 → 车机这个方向）：加密帧里是一个个带 32 字节头的包，命令是 comm 的才是 iAP2 数据。 */
        private fun serveTunnel(listener: ServerSocket, salt: String) {
            val c = acceptPeer(listener)
            c.tcpNoDelay = true
            val f = Frames(shared!!, salt, "DataStream-Output-Encryption-Key", null)
            try {
                if (ended || session !== this) return
                host.onTunnelOpen()
                val input = c.getInputStream()
                var buf = ByteArray(4096)
                var len = 0
                while (true) {
                    val n = f.read(input)
                    if (n < 0) break
                    if (len + n > buf.size) {
                        if (len + n > (1 shl 20)) throw IOException("隧道里的包太大")
                        buf = buf.copyOf(maxOf(buf.size * 2, len + n))
                    }
                    System.arraycopy(f.buf, 0, buf, len, n)
                    len += n
                    var p = 0
                    while (len - p >= 32) {
                        val size = (buf[p].toInt() and 0xff shl 24) or (buf[p + 1].toInt() and 0xff shl 16) or (buf[p + 2].toInt() and 0xff shl 8) or (buf[p + 3].toInt() and 0xff)
                        if (size < 32 || size > (1 shl 20)) throw IOException("隧道里的包不成形")
                        if (len - p < size) break
                        if (buf[p + 16] == 'c'.code.toByte() && buf[p + 17] == 'o'.code.toByte() && buf[p + 18] == 'm'.code.toByte() && buf[p + 19] == 'm'.code.toByte()) {
                            if (ended || session !== this) return
                            host.onTunnel(buf, p + 32, size - 32)
                        }
                        p += size
                    }
                    System.arraycopy(buf, p, buf, 0, len - p)
                    len -= p
                }
                end("iAP2 隧道断了")
            } finally {
                f.closeRead()
            }
        }
    }

    // ---------------------------------------------------------------- 小工具

    private fun headerEnd(b: ByteArray, n: Int): Int {
        for (i in 0..n - 4) if (b[i] == 13.toByte() && b[i + 1] == 10.toByte() && b[i + 2] == 13.toByte() && b[i + 3] == 10.toByte()) return i
        return -1
    }

    /** 取一个请求头的值，名字不分大小写。 */
    private fun header(head: String, name: String): String? {
        var at = head.indexOf("\r\n")
        while (at >= 0) {
            val next = head.indexOf("\r\n", at + 2)
            val line = if (next < 0) head.substring(at + 2) else head.substring(at + 2, next)
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals(name, ignoreCase = true)) return line.substring(colon + 1).trim()
            at = next
        }
        return null
    }

    private fun indexOf(b: ByteArray, what: ByteArray, n: Int = b.size): Int {
        var i = 0
        while (i + what.size <= n) {
            var k = 0
            while (k < what.size && b[i + k] == what[k]) k++
            if (k == what.size) return i
            i++
        }
        return -1
    }
}

/** 连接的描述符：安卓上套接字的输入流就是文件流。电脑上测试时换掉。 */
internal var descriptor: (Socket) -> FileDescriptor = { (it.getInputStream() as FileInputStream).fd }

/**
 * 把 avcC 记录（b[off, end)）里的 SPS、PPS 取出来，每个前面加上起始码。记录不成形返回 null。
 * 记录的样子：5 字节头，1 字节 SPS 个数（低 5 位），每个 SPS 是 2 字节长度加内容，然后 1 字节 PPS 个数，同样的格式。
 */
internal fun parameterSets(b: ByteArray, off: Int, end: Int): ByteArray? {
    if (end - off < 7 || b[off].toInt() != 1) return null
    val out = java.io.ByteArrayOutputStream(64)
    var p = off + 5
    for (round in 0..1) {
        if (p >= end) return null
        var n = b[p++].toInt() and (if (round == 0) 0x1f else 0xff)
        if (n == 0) return null
        while (n-- > 0) {
            if (end - p < 2) return null
            val len = (b[p].toInt() and 0xff shl 8) or (b[p + 1].toInt() and 0xff)
            p += 2
            if (len == 0 || len > end - p) return null
            out.write(0); out.write(0); out.write(0); out.write(1)
            out.write(b, p, len)
            p += len
        }
    }
    return out.toByteArray()
}

/**
 * 事件通道上收到的一条条消息。手指在屏上时每秒几十条应答，所以应答就地跳过，不变成字符串，不分配内存。
 */
internal class Replies {
    private var b = ByteArray(4096)
    private var n = 0

    fun add(from: ByteArray, len: Int) {
        if (n + len > MAX_BYTES) throw IOException("事件消息太大")
        if (n + len > b.size) b = b.copyOf(maxOf(b.size * 2, n + len))
        System.arraycopy(from, 0, b, n, len)
        n += len
    }

    /** 取走一条：是请求就返回它的头，是应答返回空串，还没收齐返回 null。 */
    fun next(): String? {
        var end = 0
        while (end + 4 <= n && !(b[end] == CR && b[end + 1] == LF && b[end + 2] == CR && b[end + 3] == LF)) end++
        if (end + 4 > n) return null
        val contentLen = length(end)
        if (contentLen < 0 || contentLen > MAX_BYTES) throw IOException("事件消息内容太大")
        val size = end + 4 + contentLen
        if (n < size) return null
        val head = if (at(0, end, "rtsp/")) "" else String(b, 0, end, Charsets.ISO_8859_1)
        System.arraycopy(b, size, b, 0, n - size)
        n -= size
        return head
    }

    /** 头（到 [end] 为止）里说的正文长度，没说是 0。 */
    private fun length(end: Int): Int {
        for (i in 0 until end) if (b[i] == LF && at(i + 1, end, "content-length:")) {
            var p = i + 16
            var v = 0
            while (p < end && b[p] == ' '.code.toByte()) p++
            while (p < end && b[p] in 48..57 && v < 100_000_000) v = v * 10 + b[p++] - 48
            return v
        }
        return 0
    }

    /** [p] 处是不是 [s]，字母不分大小写，[s] 写小写。 */
    private fun at(p: Int, end: Int, s: String): Boolean {
        if (p + s.length > end) return false
        for (i in s.indices) {
            val c = b[p + i].toInt()
            if ((if (c in 65..90) c + 32 else c) != s[i].code) return false
        }
        return true
    }

    private companion object {
        const val CR: Byte = 13
        const val LF: Byte = 10
        const val MAX_BYTES = 1 shl 20
    }
}

/**
 * 发往事件通道的队列。命令和触摸报告按先后排在一起，由会话的发送线程取出来发。
 * 放进去不会阻塞。触摸报告直接抄进预留的格子里，不分配内存。
 */
internal class Outbox(private val size: Int = 64) {
    private val capacity = size + 1      // 多一格只给最后一根手指抬起，避免满队列吞掉抬手后把下次点按当成拖动
    private val bodies = arrayOfNulls<ByteArray>(capacity)   // 这一格是命令时放它的内容；是触摸时是 null
    private val reports = ByteArray(capacity * 12)
    private var head = 0
    private var count = 0
    private var closed = false
    private var touching = false
    private var queuedTouching = false    // 最近一次入队的手势，可能与被丢弃的实际按下不同

    companion object {
        /** [take] 用它表示「取到的是一份触摸报告」。 */
        val TOUCH = ByteArray(0)
    }

    /** 放一条命令。队列满了返回 false。 */
    @Synchronized
    fun command(body: ByteArray): Boolean {
        if (closed) return false
        if (count >= size) return false
        bodies[(head + count++) % capacity] = body
        (this as Object).notify()
        return true
    }

    /** 按下、抬起必须一起入队。手指仍在屏幕上时，模拟点击会打断真实手势。 */
    @Synchronized
    fun commandPair(down: ByteArray, up: ByteArray, tap: Boolean): Boolean {
        if (closed || size - count < 2 || (tap && touching)) return false
        bodies[(head + count++) % capacity] = down
        bodies[(head + count++) % capacity] = up
        (this as Object).notify()
        return true
    }

    /** 满队列只合并仍在按着的触摸，不能覆盖命令或已经排队的抬手。 */
    @Synchronized
    fun touch(report: ByteArray) {
        if (closed) return
        touching = report[1].toInt() != 0 || report[7].toInt() != 0
        if (count == capacity || !touching && !queuedTouching) return
        val at: Int
        if (count == size && touching) {
            at = (head + count - 1) % capacity
            if (bodies[at] != null || !queuedTouching) return
        } else {
            at = (head + count++) % capacity
            (this as Object).notify()
        }
        System.arraycopy(report, 0, reports, at * 12, 12)
        queuedTouching = touching
    }

    /**
     * 等到有东西再返回。是命令就返回它的内容；是触摸就把报告抄进 [report] 并返回 [TOUCH]；
     * 队列关了返回 null。
     */
    @Synchronized
    fun take(report: ByteArray): ByteArray? {
        while (count == 0 && !closed) {
            try {
                (this as Object).wait()
            } catch (e: InterruptedException) {
                return null
            }
        }
        if (closed) return null
        val at = head
        head = (head + 1) % capacity
        count--
        val body = bodies[at]
        bodies[at] = null
        if (body != null) return body
        System.arraycopy(reports, at * 12, report, 0, 12)
        return TOUCH
    }

    @Synchronized
    fun close() {
        closed = true
        (this as Object).notifyAll()
    }
}
