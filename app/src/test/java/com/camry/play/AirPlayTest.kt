package com.camry.play

import com.camry.play.carplay.AirPlay
import com.camry.play.carplay.Crypto
import com.camry.play.carplay.Frames
import com.camry.play.carplay.Identity
import com.camry.play.carplay.Iap2Session
import com.camry.play.carplay.Info
import com.camry.play.carplay.PairStore
import com.camry.play.carplay.Pairing
import com.camry.play.carplay.Srp
import com.camry.play.carplay.Plist
import com.camry.play.carplay.Tlv8
import com.camry.play.carplay.TouchReport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 投屏控制面：配对的数学对着另一份独立实现算出的值核对；
 * 整个会话在本机回环地址上跑一遍，手机那一头在测试里另写。
 */
class AirPlayTest {
    private fun hex(s: String): ByteArray {
        val t = s.filter { !it.isWhitespace() }
        return ByteArray(t.length / 2) { t.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private fun native() = assumeTrue(HostNative.load())

    private val ref: Map<String, String> by lazy {
        javaClass.getResourceAsStream("/pairing.txt")!!.bufferedReader().readLines().associate { it.substringBefore(' ') to it.substringAfter(' ') }
    }

    private class Store : PairStore {
        val keys = HashMap<String, ByteArray>()
        override fun key(phoneId: String) = keys[phoneId]
        override fun remember(phoneId: String, key: ByteArray) { keys[phoneId] = key }
    }

    private fun identity() = Identity.create(hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"), "0f1e2d3c-acc")!!

    private fun tlv(vararg items: Pair<Int, ByteArray>) = Tlv8.encode(*items)
    private fun state(n: Int) = 6 to byteArrayOf(n.toByte())

    @Test
    fun identitySurvivesSaveAndLoad() {
        native()
        val id = identity()
        assertEquals("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", id.publicHex)
        assertTrue(Regex("[0-9A-F]{2}(:[0-9A-F]{2}){5}").matches(id.deviceId))
        assertEquals(2, id.deviceId.substring(0, 2).toInt(16) and 3)          // 本地管理的单播地址
        val back = Identity.load(id.save())!!
        assertArrayEquals(id.publicKey, back.publicKey)
        assertArrayEquals(id.privateKey, back.privateKey)
        assertEquals(id.pairingId, back.pairingId)
        assertEquals(id.deviceId, back.deviceId)
        assertNull(Identity.load("zz 1"))
        assertNull(Identity.load("abcd"))
    }

    @Test
    fun pairSetupMatchesIndependentReference() {
        native()
        val id = identity()
        val store = Store()
        // 随机数固定成和参照实现一样的：盐 0..15，私钥 100..131
        val fixed = ArrayDeque(listOf(ByteArray(16) { it.toByte() }, ByteArray(32) { (100 + it).toByte() }))
        val p = Pairing(id, store) { fixed.removeFirst().also { b -> assertEquals(it, b.size) } }

        val m2 = Tlv8.decode(p.setup(tlv(state(1), 0 to byteArrayOf(0))))
        assertArrayEquals(byteArrayOf(2), m2[6])
        assertEquals(ref["B"], m2[3]!!.hex())
        assertEquals(384, m2[3]!!.size)
        assertArrayEquals(ByteArray(16) { it.toByte() }, m2[2])

        // 证明不对：报错，不给出我们的证明
        val wrong = Tlv8.decode(p.setup(tlv(state(3), 3 to hex(ref["A"]!!), 4 to ByteArray(64))))
        assertArrayEquals(byteArrayOf(4), wrong[6]); assertArrayEquals(byteArrayOf(2), wrong[7]); assertNull(wrong[4])

        val m4 = Tlv8.decode(p.setup(tlv(state(3), 3 to hex(ref["A"]!!), 4 to hex(ref["M1"]!!))))
        assertNull(m4[7])
        assertEquals(ref["M2"], m4[4]!!.hex())

        // 手机交出长期公钥：记下来
        val m6 = Tlv8.decode(p.setup(tlv(state(5), 5 to hex(ref["M5"]!!))))
        assertNull(m6[7])
        assertEquals(ref["phonePub"], store.keys["PHONE-0001"]!!.hex())
        // 我们交出去的：配对号、公钥、签名
        val inner = Tlv8.decode(Crypto.openOnce(hex(ref["SK"]!!), Crypto.label("PS-Msg06"), m6[5]!!)!!)
        assertEquals(id.pairingId, String(inner[1]!!))
        assertArrayEquals(id.publicKey, inner[3])
        assertTrue(Crypto.edVerify(hex(ref["accSignKey"]!!) + inner[1]!! + inner[3]!!, inner[10]!!, id.publicKey))

        // 乱序、被改过的内容：报错，不记东西
        val q = Pairing(id, Store()) { ByteArray(it) { 1 } }
        assertNotNull(Tlv8.decode(q.setup(tlv(state(3), 3 to ByteArray(384), 4 to ByteArray(64))))[7])
        assertNotNull(Tlv8.decode(q.setup(tlv(state(5), 5 to ByteArray(40))))[7])
        assertNotNull(Tlv8.decode(q.setup(byteArrayOf(1, 9, 0)))[7])
        q.setup(tlv(state(1)))
        assertNotNull(Tlv8.decode(q.setup(tlv(state(3), 3 to ByteArray(384), 4 to ByteArray(64))))[7])   // A 是 0
    }

    /** 提前算好的那份直接用，不再要随机数；拿走就没了，下一次现算。 */
    @Test
    fun pairSetupUsesWhatWasPreparedOnce() {
        native()
        var ready: Srp? = Srp(ByteArray(16) { it.toByte() }, ByteArray(32) { (100 + it).toByte() })
        var asked = 0
        fun pairing() = Pairing(identity(), Store(), { ready.also { ready = null } }) { asked++; ByteArray(it) { 1 } }
        val p = pairing()
        assertEquals(ref["B"], Tlv8.decode(p.setup(tlv(state(1))))[3]!!.hex())
        assertEquals(0, asked)
        assertEquals(ref["M2"], Tlv8.decode(p.setup(tlv(state(3), 3 to hex(ref["A"]!!), 4 to hex(ref["M1"]!!))))[4]!!.hex())
        val q = Tlv8.decode(pairing().setup(tlv(state(1))))
        assertEquals(2, asked)
        assertTrue(ref["B"] != q[3]!!.hex())
    }

    /** 每次连接拿到的公钥都不一样：准备好的一份不会用两次。 */
    @Test
    fun everyConnectionGetsAFreshPreparedKey() {
        native()
        val car = Car()
        val rng = java.security.SecureRandom()
        val air = AirPlay(Info.Config("Toyota", "Camry", "Toyota", "AA:BB:CC:DD:EE:FF", 1280, 720, 200, 30, ByteArray(10), "Toyota"), identity(), Store(), car, { ByteArray(it).also(rng::nextBytes) }, car)
        val port = air.start(0, local)
        try {
            air.prepare()
            val keys = List(3) {
                Socket(local, port).use { s -> Tlv8.decode(Wire(s).ask("POST /pair-setup RTSP/1.0\r\nCSeq: 1", tlv(state(1))).second)[3]!!.hex() }
            }
            assertEquals(3, keys.toSet().size)
        } finally {
            air.stop()
        }
    }

    @Test
    fun repliesAreSkippedAndRequestsComeOut() {
        val box = com.camry.play.carplay.Replies()
        fun add(s: String) = s.toByteArray(Charsets.ISO_8859_1).let { box.add(it, it.size) }
        assertNull(box.next())
        val ok = "RTSP/1.0 200 OK\r\nContent-Length: 5\r\nCSeq: 7\r\n\r\nhello"
        val ask = "POST /x RTSP/1.0\r\ncontent-length:3\r\nCSeq: 9\r\n\r\nabc"
        // 一次来好几条：应答是空串，请求给出头，正文不混进下一条
        add(ok + ask + "RTSP/1.0 200 OK\r\n\r\n" + ask)
        assertEquals("", box.next())
        assertEquals("POST /x RTSP/1.0\r\ncontent-length:3\r\nCSeq: 9", box.next())
        assertEquals("", box.next())
        assertTrue(box.next()!!.startsWith("POST /x"))
        assertNull(box.next())
        // 一个字节一个字节地来
        for ((i, c) in ok.withIndex()) {
            add(c.toString())
            assertEquals(if (i == ok.length - 1) "" else null, box.next())
        }
        // 比预留的大
        add("RTSP/1.0 200 OK\r\nContent-Length: 9000\r\n\r\n" + "x".repeat(9000) + ask)
        assertEquals("", box.next())
        assertTrue(box.next()!!.startsWith("POST /x"))
        assertNull(box.next())
    }

    @Test
    fun hidPairNeverSplitsOrInterruptsRealTouches() {
        val box = com.camry.play.carplay.Outbox(3)
        val down = byteArrayOf(1)
        val up = byteArrayOf(0)
        val report = ByteArray(12)
        box.touch(ByteArray(12).apply { this[7] = 1 })
        assertFalse(box.commandPair(down, up, tap = true))
        box.touch(ByteArray(12))
        assertFalse(box.commandPair(down, up, tap = true)) // 只剩一格
        repeat(2) { assertTrue(box.take(report) === com.camry.play.carplay.Outbox.TOUCH) }
        assertTrue(box.command(down))
        assertTrue(box.take(report) === down)
        assertTrue(box.commandPair(down, up, tap = true)) // 环形队列跨尾部
        assertTrue(box.take(report) === down)
        assertTrue(box.take(report) === up)
        box.close()
        assertFalse(box.commandPair(down, up, tap = false))
    }

    @Test
    fun fullOutboxKeepsFingerReleaseAheadOfSimulatedTap() {
        val box = com.camry.play.carplay.Outbox(3)
        val finger = TouchReport()
        val received = ByteArray(12)
        val down = byteArrayOf(1)
        val up = byteArrayOf(0)
        finger.set(0, true, 123, 456)
        box.touch(finger.bytes)
        assertTrue(box.commandPair(down, up, tap = false)) // 媒体键填满队列
        finger.releaseAll()
        box.touch(finger.bytes)
        finger.sent()
        assertFalse(box.command(down))
        assertTrue(box.take(received) === com.camry.play.carplay.Outbox.TOUCH)
        assertEquals(1, received[1].toInt())
        finger.set(1, true, 234, 567)
        box.touch(finger.bytes) // 刚腾出预留格，新手势不能盖掉已经排队的抬手
        finger.releaseAll()
        box.touch(finger.bytes)
        assertTrue(box.take(received) === down)
        assertTrue(box.take(received) === up)

        assertTrue(box.commandPair(down, up, tap = true))
        assertTrue("模拟点按前必须先发出真人抬手", box.take(received) === com.camry.play.carplay.Outbox.TOUCH)
        assertEquals(0, received[1].toInt())
        assertEquals(123, received[2].toInt())
        assertTrue(box.take(received) === down)
        assertTrue(box.take(received) === up)
        box.close()
    }

    @Test
    fun outboxKeepsOrderAndNeverBlocks() {
        val box = com.camry.play.carplay.Outbox(4)
        val got = ByteArray(12)
        val a = byteArrayOf(1); val b = byteArrayOf(2)
        fun report(n: Int) = ByteArray(12) { n.toByte() }
        assertTrue(box.command(a))
        box.touch(report(7))
        assertTrue(box.command(b))
        box.touch(report(8))
        // 满了：最新那一格是触摸，用新的盖掉；命令放不进去
        box.touch(report(9))
        assertFalse(box.command(byteArrayOf(3)))
        assertTrue(box.take(got) === a)
        assertTrue(box.take(got) === com.camry.play.carplay.Outbox.TOUCH); assertEquals(7, got[0].toInt())
        assertTrue(box.take(got) === b)
        assertTrue(box.take(got) === com.camry.play.carplay.Outbox.TOUCH); assertEquals(9, got[0].toInt())
        // 满了而最新那一格是命令：这一份触摸丢掉，命令都还在
        for (i in 0 until 4) assertTrue(box.command(byteArrayOf(i.toByte())))
        box.touch(report(5))
        for (i in 0 until 4) assertEquals(i, box.take(got)!![0].toInt())
        // 空了以后等着；关掉就返回 null
        val waiter = Thread { assertNull(box.take(ByteArray(12))) }
        waiter.start()
        box.close()
        waiter.join(5000)
        assertFalse(waiter.isAlive)
        assertFalse(box.command(a)); assertNull(box.take(got))
    }

    @Test
    fun parameterSetsFromDecoderRecord() {
        fun sets(s: String) = hex(s).let { com.camry.play.carplay.parameterSets(it, 0, it.size) }
        assertEquals("000000016764001f" + "0000000168ee", sets("01 64 00 1F FF E1 00 04 67 64 00 1F 01 00 02 68 EE")!!.hex())
        // 两个 SPS、两个 PPS
        assertEquals("0000000167" + "000000016701" + "0000000168" + "000000016802", sets("01 64 00 1F FF E2 00 01 67 00 02 67 01 02 00 01 68 00 02 68 02")!!.hex())
        for (bad in arrayOf("", "00 64 00 1F FF E1 00 04 67 64 00 1F 01 00 02 68 EE", "01 64 00 1F FF E1 00 09 67 64", "01 64 00 1F FF E1 00 01 67", "01 64 00 1F FF E0 01 00 01 68", "01 64 00 1F FF E1 00 01 67 01 00 05 68")) {
            assertNull(bad, sets(bad))
        }
    }

    @Test
    fun audioFormatBits() {
        assertEquals(listOf(Info.PCM, 16000, 1), listOf(Info.codec(0x10), Info.rate(0x10), Info.channels(0x10)))
        assertEquals(listOf(Info.PCM, 48000, 2), listOf(Info.codec(0x8000), Info.rate(0x8000), Info.channels(0x8000)))
        assertEquals(listOf(Info.PCM, 44100, 1), listOf(Info.codec(0x400), Info.rate(0x400), Info.channels(0x400)))
        assertEquals(listOf(Info.AAC, 48000, 2), listOf(Info.codec(0x800000), Info.rate(0x800000), Info.channels(0x800000)))
        assertEquals(listOf(Info.OPUS, 24000, 1), listOf(Info.codec(0x20000000), Info.rate(0x20000000), Info.channels(0x20000000)))
        for (bad in intArrayOf(0, 2, 0x1000, 0x30, 0x10000)) assertEquals(-1, Info.codec(bad))
        // 车机没有 Opus 时不报 Opus
        native()
        val plain = Plist.decode(Info.build(Info.Config("Toyota", "Camry", "Toyota", "AA:BB:CC:DD:EE:FF", 1280, 720, 300, 60, null, "Toyota", false), identity())) as Map<*, *>
        assertEquals(0x4154L, ((plain["audioFormats"] as List<*>)[5] as Map<*, *>)["audioOutputFormats"])
        assertNull(plain["oemIcons"])
        // 程序坞的位置只有选了底部才报
        fun edges(m: Map<*, *>) = (((m["displays"] as List<*>)[0] as Map<*, *>)["viewAreas"] as List<*>).map { (it as Map<*, *>)["viewAreaStatusBarEdge"] }
        assertEquals(listOf(null), edges(plain))
        val low = Plist.decode(Info.build(Info.Config("Toyota", "Camry", "Toyota", "AA:BB:CC:DD:EE:FF", 1280, 720, 300, 60, null, "Toyota", dockBottom = true), identity())) as Map<*, *>
        assertEquals(listOf(1L), edges(low))
        val cd = Plist.decode(Info.build(Info.Config("Toyota", "Camry", "Toyota", "AA:BB:CC:DD:EE:FF", 1280, 720, 300, 60, null, "Toyota", musicRate = 44100), identity())) as Map<*, *>
        assertEquals(listOf(0x800L, 0x400000L), listOf(4, 8).map { ((cd["audioFormats"] as List<*>)[it] as Map<*, *>)["audioOutputFormats"] })

        // 麦克风发 PCM 时一包放多少采样：手机要求了照它的，否则取装得下的最长的
        assertEquals(320, Mic.pcmSamples(16000, 0))
        assertEquals(480, Mic.pcmSamples(48000, 0))
        assertEquals(160, Mic.pcmSamples(8000, 0))
        assertEquals(240, Mic.pcmSamples(48000, 240))
        assertEquals(480, Mic.pcmSamples(48000, 5000))
        val out = ByteArray(4)
        assertEquals(4, Mic.bigEndian(shortArrayOf(0x1234, -2), 2, out))
        assertEquals("1234fffe", out.hex())
    }

    /** 解码库不在（电脑上、别的固件）：报出原因，解码器建不起来，音乐就走系统的解码器。 */
    @Test
    fun aacLibraryMissingIsReportedNotFatal() {
        val jni = System.getProperty("camry.jni")
        assumeTrue(jni != null && File(jni).exists())
        val aac = com.camry.play.carplay.Aac
        assertTrue(aac.load(null, jni, "/nowhere/lib_aacd.so")!!.startsWith("打不开"))
        assertFalse(aac.ready)
        assertEquals(0L, aac.decoderNew(44100, 2))
        aac.decoderFree(0)
        assertEquals(-1, aac.decode(0, ByteArray(8), 0, 8, ByteArray(aac.FRAME_BYTES)))
    }

    @Test
    fun opusThroughTheSystemLibrary() {
        val jni = System.getProperty("camry.jni")
        val lib = System.getProperty("camry.opus") ?: "/opt/homebrew/lib/libopus.dylib"
        assumeTrue(jni != null && File(jni).exists() && File(lib).exists())
        assertNull(com.camry.play.carplay.Opus.load(null, jni, lib))
        val opus = com.camry.play.carplay.Opus
        val enc = opus.encoderNew(48000, 96000)
        val dec = opus.decoderNew(48000)
        assertTrue(enc != 0L && dec != 0L)
        // 一秒 440 Hz 的正弦，20 毫秒一包：编完再解，长度不变，能量差不多
        val pcm = ShortArray(960); val back = ShortArray(5760); val packet = ByteArray(1400)
        var inEnergy = 0.0; var outEnergy = 0.0; var bytes = 0
        for (frame in 0 until 50) {
            for (i in 0 until 960) pcm[i] = (Math.sin(2 * Math.PI * 440 * (frame * 960 + i) / 48000.0) * 12000).toInt().toShort()
            val n = opus.encode(enc, pcm, 960, packet, 0, packet.size)
            assertTrue(n in 1..400)
            bytes += n
            assertEquals(960, opus.decode(dec, packet, 0, n, back))
            if (frame >= 5) for (i in 0 until 960) { inEnergy += pcm[i] * pcm[i].toDouble(); outEnergy += back[i] * back[i].toDouble() }
        }
        assertTrue("$outEnergy / $inEnergy", outEnergy / inEnergy in 0.7..1.3)
        assertTrue(bytes < 50 * 300)
        // 参数不对：返回负数，不越界
        assertTrue(opus.encode(enc, pcm, 961, packet, 0, packet.size) < 0)
        assertTrue(opus.encode(enc, pcm, 960, packet, 1399, 2) < 0)
        assertTrue(opus.decode(dec, packet, 1390, 20, back) < 0)
        assertTrue(opus.decode(dec, byteArrayOf(-1, -1, -1), 0, 3, ShortArray(4)) < 0)
        assertEquals(0L, opus.encoderNew(12345, 64000))
        opus.encoderFree(enc); opus.decoderFree(dec)
    }

    // ---------------------------------------------------------------- 整个会话

    private class Car : AirPlay.Host, Iap2Session.Auth {
        val events = LinkedBlockingQueue<String>()
        val logs = LinkedBlockingQueue<String>()
        var digest: ByteArray? = null
        val cert = ByteArray(600) { (it * 5).toByte() }
        override val protocol = 3
        override fun certificate() = cert
        override fun sign(challenge: ByteArray): ByteArray { digest = challenge; return ByteArray(64) { (challenge[it % challenge.size] + 1).toByte() } }
        override fun log(msg: String) { logs.add(msg) }
        override fun onSession(phone: String) { events.add("session $phone") }
        override fun onRecord() { events.add("record") }
        override fun onCommand(type: String, params: Map<*, *>?) { events.add("command $type $params") }
        override fun onTunnel(buf: ByteArray, off: Int, len: Int) { events.add("tunnel " + buf.copyOfRange(off, off + len).joinToString("") { "%02x".format(it) }) }
        override fun onTunnelOpen() { events.add("tunnel open") }
        override fun onVideoConfig(sets: ByteArray) { events.add("config " + sets.joinToString("") { "%02x".format(it) }) }
        override fun onVideoFrame(buf: java.nio.ByteBuffer, key: Boolean) {
            events.add("frame " + ByteArray(buf.remaining()).also { buf.get(it) }.joinToString("") { "%02x".format(it) } + if (key) " key" else "")
        }
        override fun onAudioOpen(id: Int, type: Int, audioType: String, format: Int, input: Boolean, frames: Int): Boolean {
            events.add("audio open $id $type $audioType ${Integer.toHexString(format)} $input $frames")
            return audioType != "alert"
        }
        @Volatile var sampleTimeOverride: Long = -1L
        override fun onAudio(id: Int, buf: ByteArray, off: Int, len: Int) { events.add("audio $id " + buf.copyOfRange(off, off + len).joinToString("") { "%02x".format(it) }) }
        override fun onAudioSampleTime(id: Int, nowNs: Long): Long = sampleTimeOverride
        override fun onAudioClose(id: Int) { events.add("audio close $id") }
        override fun onSessionEnd(reason: String) { events.add("end $reason") }
        fun next(): String = events.poll(5, TimeUnit.SECONDS) ?: "（5 秒内什么都没有）"
    }

    /** 一条请求—应答的连接，握手以后换成加密的。 */
    private class Wire(val socket: Socket) {
        var frames: Frames? = null
        private val input: InputStream = socket.getInputStream()
        private val pending = ByteArrayOutputStream()

        fun send(text: String, body: ByteArray = ByteArray(0)) {
            val all = (text + "\r\nContent-Length: ${body.size}\r\n\r\n").toByteArray() + body
            val f = frames
            if (f == null) socket.getOutputStream().write(all) else f.write(socket.getOutputStream(), all, 0, all.size)
        }

        /** 读一条完整的消息：头和内容。连接断了返回 null。 */
        fun read(): Pair<String, ByteArray>? {
            while (true) {
                val b = pending.toByteArray()
                val s = String(b, Charsets.ISO_8859_1)
                val end = s.indexOf("\r\n\r\n")
                if (end >= 0) {
                    val n = Regex("(?i)content-length: (\\d+)").find(s.substring(0, end))?.groupValues?.get(1)?.toInt() ?: 0
                    if (b.size >= end + 4 + n) {
                        pending.reset()
                        pending.write(b, end + 4 + n, b.size - end - 4 - n)
                        return s.substring(0, end) to b.copyOfRange(end + 4, end + 4 + n)
                    }
                }
                val f = frames
                if (f == null) {
                    val chunk = ByteArray(2048)
                    val n = try { input.read(chunk) } catch (e: java.io.IOException) { -1 }
                    if (n < 0) return null
                    pending.write(chunk, 0, n)
                } else {
                    val n = try { f.read(input) } catch (e: java.io.IOException) { -1 }
                    if (n < 0) return null
                    pending.write(f.buf, 0, n)
                }
            }
        }

        fun ask(text: String, body: ByteArray = ByteArray(0)): Pair<String, ByteArray> {
            send(text, body)
            return read() ?: error("连接断了")
        }
    }

    private val local = InetAddress.getByName("127.0.0.1")
    private fun plist(v: Any?) = Plist.encode(v)

    @Test
    fun stopClosesPendingHandshakesEvenWhenImmediatelyRelistening() {
        val car = Car()
        val mac = "AA:BB:CC:DD:EE:FF"
        val config = Info.Config("Toyota", "Camry", "Toyota", mac, 1280, 720, 200, 30, ByteArray(10), "Toyota")
        val air = AirPlay(config, Identity(ByteArray(32), ByteArray(64), mac), Store(), car, { ByteArray(it) }, car)
        try {
            repeat(10) {
                val port = air.start(0, local)
                assertEquals(port, air.start(0, local))
                Socket(local, port).use { s ->
                    s.soTimeout = 2000
                    val wire = Wire(s)
                    assertTrue(wire.ask("GET /info RTSP/1.0\r\nCSeq: 1").first.contains("200 OK"))
                    air.stop()
                    assertEquals(0, air.port)
                    air.start(0, local)
                    assertEquals(-1, s.getInputStream().read())
                }
            }
            assertTrue(car.events.isEmpty())
        } finally {
            air.stop()
        }
    }

    @Test
    fun disconnectCancelsPendingHandshakeWithoutStoppingListener() {
        val car = Car()
        val mac = "AA:BB:CC:DD:EE:FF"
        val cfg = Info.Config("Toyota", "Camry", "Toyota", mac, 1280, 720, 200, 30, ByteArray(10), "Toyota")
        val air = AirPlay(cfg, Identity(ByteArray(32), ByteArray(64), mac), Store(), car, { ByteArray(it) }, car)
        val port = air.start(0, local)
        try {
            for (reason in listOf("手动断开连接", "切换手机")) {
                Socket(local, port).use { s ->
                    s.soTimeout = 2000
                    assertTrue(Wire(s).ask("GET /info RTSP/1.0\r\nCSeq: 1").first.contains("200 OK"))
                    assertTrue(air.active)
                    air.disconnect(reason)
                    assertFalse(air.active)
                    assertEquals(-1, s.getInputStream().read())
                    assertEquals(port, air.port)
                }
            }
            assertTrue(car.events.isEmpty())
        } finally {
            air.stop()
        }
    }

    @Test
    fun wholeSessionOverLoopback() = loopback(stall = false)

    @Test
    fun recordBeforeScreenDoesNotCancelSetupDeadline() = loopback(stall = true)

    private fun loopback(stall: Boolean) {
        native()
        val id = identity()
        val store = Store()
        val car = Car()
        val cfg = Info.Config("Toyota", "Camry", "Toyota", "AA:BB:CC:DD:EE:FF", 1280, 720, 200, 30, ByteArray(10) { 9 }, "Toyota")
        var seed = 0
        val air = AirPlay(cfg, id, store, car, { n -> ByteArray(n) { (it * 7 + ++seed).toByte() } }, car,
            setupTimeoutMs = if (stall) 2000L else 20_000L)
        val port = air.start(0, local)
        try {
            // 手机的长期密钥，车机已经认识
            val phonePub = ByteArray(32); val phonePriv = ByteArray(64)
            assertTrue(Crypto.edKeypair(ByteArray(32) { (it + 32).toByte() }, phonePub, phonePriv))
            store.remember("PHONE-0001", phonePub)
            val phoneId = "PHONE-0001".toByteArray()

            val c = Wire(Socket(local, port))
            // ---- 握手
            val eph = ByteArray(32) { (it + 3).toByte() }
            val ephPub = Crypto.x25519Public(eph)
            val r1 = c.ask("POST /pair-verify RTSP/1.0\r\nCSeq: 1\r\nContent-Type: application/pairing+tlv8", tlv(state(1), 3 to ephPub))
            assertTrue(r1.first.startsWith("RTSP/1.0 200 OK\r\nCSeq: 1\r\nContent-Type: application/pairing+tlv8"))
            val m2 = Tlv8.decode(r1.second)
            val carEph = m2[3]!!
            val shared = ByteArray(32)
            assertTrue(Crypto.x25519(shared, eph, carEph))
            val vk = Crypto.hkdf(shared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info")
            val inner = Tlv8.decode(Crypto.openOnce(vk, Crypto.label("PV-Msg02"), m2[5]!!)!!)
            assertEquals(id.pairingId, String(inner[1]!!))
            assertTrue(Crypto.edVerify(carEph + inner[1]!! + ephPub, inner[10]!!, id.publicKey))
            val sig = ByteArray(64)
            assertTrue(Crypto.edSign(ephPub + phoneId + carEph, phonePriv, sig))
            val m4 = Tlv8.decode(c.ask("POST /pair-verify RTSP/1.0\r\nCSeq: 2", tlv(state(3), 5 to Crypto.sealOnce(vk, Crypto.label("PV-Msg03"), tlv(1 to phoneId, 10 to sig))!!)).second)
            assertArrayEquals(byteArrayOf(4), m4[6]); assertNull(m4[7])
            assertEquals("session 127.0.0.1", car.next())
            // 从这里起两个方向都加密；密钥的名字是从手机这头看的
            c.frames = Frames(shared, "Control-Salt", "Control-Read-Encryption-Key", "Control-Write-Encryption-Key")

            // ---- 苹果鉴权
            val aPriv = ByteArray(32) { (it + 90).toByte() }
            val aPub = Crypto.x25519Public(aPriv)
            val a = c.ask("POST /auth-setup RTSP/1.0\r\nCSeq: 3", byteArrayOf(1) + aPub).second
            val carPub = a.copyOfRange(0, 32)
            assertEquals(600, java.nio.ByteBuffer.wrap(a, 32, 4).int)
            assertArrayEquals(car.cert, a.copyOfRange(36, 636))
            assertEquals(64, java.nio.ByteBuffer.wrap(a, 636, 4).int)
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(carPub + aPub), car.digest)
            val secret = ByteArray(32)
            Crypto.x25519(secret, aPriv, carPub)
            val sha = MessageDigest.getInstance("SHA-1")
            val aes = Cipher.getInstance("AES/CTR/NoPadding")
            aes.init(Cipher.DECRYPT_MODE, SecretKeySpec(sha.digest("AES-KEY".toByteArray() + secret).copyOf(16), "AES"), IvParameterSpec(sha.digest("AES-IV".toByteArray() + secret).copyOf(16)))
            assertArrayEquals(car.sign(car.digest!!), aes.doFinal(a.copyOfRange(640, 704)))
            assertTrue(c.ask("POST /auth-setup RTSP/1.0\r\nCSeq: 4", ByteArray(5)).first.startsWith("RTSP/1.0 400"))

            // ---- 设备信息
            val infoReply = c.ask("GET /info RTSP/1.0\r\nCSeq: 5")
            assertTrue(infoReply.first.contains("Content-Type: application/x-apple-binary-plist"))
            val info = Plist.decode(infoReply.second) as Map<*, *>
            assertEquals("Toyota", info["name"]); assertEquals("Camry", info["model"]); assertEquals("Toyota", info["manufacturer"])
            assertEquals(id.deviceId, info["deviceID"])
            assertEquals(0x615653AEE2L, info["features"])
            assertEquals("Toyota", info["oemIconLabel"]); assertEquals(true, info["oemIconVisible"])
            // 音频：通话带 Opus 和单声道 PCM，音乐是 48 kHz 的 AAC
            val formats = info["audioFormats"] as List<*>
            assertEquals(9, formats.size)
            assertEquals(mapOf("type" to 100L, "audioType" to "telephony", "audioOutputFormats" to 0x70004154L, "audioInputFormats" to 0x70004154L), formats[5])
            assertEquals(mapOf("type" to 102L, "audioType" to "media", "audioOutputFormats" to 0x800000L), formats[8])
            // 有线走的 PCM：音乐只报车机输出的采样率，播报不报低的
            assertEquals(mapOf("type" to 100L, "audioType" to "media", "audioOutputFormats" to 0x8000L), formats[4])
            assertEquals(mapOf("type" to 101L, "audioType" to "default", "audioOutputFormats" to 0x70008800L), formats[7])
            assertEquals(11, (info["audioLatencies"] as List<*>).size)
            assertEquals(mapOf("type" to 100L, "inputLatencyMicros" to 0L, "outputLatencyMicros" to 0L), (info["audioLatencies"] as List<*>)[0])
            val wirelessLatency = (info["audioLatencies"] as List<*>).map { it as Map<*, *> }.first { it["type"] == 102L && it["audioType"] == "media" }
            assertEquals(401_000L, wirelessLatency["outputLatencyMicros"])
            val display = (info["displays"] as List<*>)[0] as Map<*, *>
            assertEquals(1280L, display["widthPixels"]); assertEquals(720L, display["heightPixels"])
            assertEquals(200L, display["widthPhysical"]); assertEquals(113L, display["heightPhysical"]); assertEquals(30L, display["maxFPS"])
            val modes = info["modes"] as Map<*, *>
            assertEquals(-1L, ((modes["appStates"] as List<*>)[1] as Map<*, *>)["speechMode"])
            val hids = info["hidDevices"] as List<*>
            assertEquals(listOf("2a2a2a2a", "2a2a2a2c", "2a2a2a2d"), hids.map { (it as Map<*, *>)["uuid"] })
            // 触摸屏的定义：逐字节核对
            assertEquals(
                hex(
                    """05 0D 09 04 A1 01
                    05 0D 09 22 A1 02 09 38 75 08 95 01 81 02 15 00 25 01 09 33 75 01 95 01 81 02 95 07 81 03
                    05 01 26 00 05 09 30 75 10 95 01 81 02 26 D0 02 09 31 81 02 C0
                    05 0D 09 22 A1 02 09 38 75 08 95 01 81 02 15 00 25 01 09 33 75 01 95 01 81 02 95 07 81 03
                    05 01 26 00 05 09 30 75 10 95 01 81 02 26 D0 02 09 31 81 02 C0
                    C0""",
                ).hex(),
                ((hids[0] as Map<*, *>)["hidDescriptor"] as ByteArray).hex(),
            )
            assertEquals(
                hex("05 0C 09 01 A1 01 15 00 25 07 05 0C 0A 00 00 0A B0 00 0A B1 00 0A CD 00 0A B5 00 0A B6 00 0A 9E 02 0A 23 02 75 08 95 01 81 00 C0").hex(),
                ((hids[1] as Map<*, *>)["hidDescriptor"] as ByteArray).hex(),
            )
            assertEquals(
                hex("05 0B 09 07 A1 01 15 00 25 11 05 0B 09 00 09 20 09 21 09 26 09 2F 09 B0 09 B1 09 B2 09 B3 09 B4 09 B5 09 B6 09 B7 09 B8 09 B9 09 BA 09 BB 05 07 09 2A 75 08 95 01 81 00 C0").hex(),
                ((hids[2] as Map<*, *>)["hidDescriptor"] as ByteArray).hex(),
            )

            // ---- 建会话：事件通道、对时、保活
            val s1 = Plist.decode(c.ask("SETUP rtsp://x RTSP/1.0\r\nCSeq: 6", plist(mapOf("name" to "Wei 的 iPhone", "model" to "iPhone16,1", "osVersion" to "19.2", "timingPort" to 5, "keepAliveLowPower" to true))).second) as Map<*, *>
            assertEquals(listOf("iAPChannel", "viewAreas"), s1["enabledFeatures"])
            assertTrue((s1["keepAlivePort"] as Long) > 0)
            assertEquals("手机：Wei 的 iPhone iPhone16,1 iOS 19.2", car.logs.poll(5, TimeUnit.SECONDS))

            val e = Wire(Socket(local, (s1["eventPort"] as Long).toInt()))
            e.frames = Frames(shared, "Events-Salt", "Events-Write-Encryption-Key", "Events-Read-Encryption-Key")
            fun command(): Pair<String, Map<*, *>> { val m = e.read()!!; return m.first to (Plist.decode(m.second) as Map<*, *>) }
            // 一连上就先收到昼夜
            val first = command()
            assertTrue(first.first.startsWith("POST /command RTSP/1.0\r\nContent-Type: application/x-apple-binary-plist"))
            assertTrue(first.first.endsWith("CSeq: 1"))
            assertEquals(mapOf("type" to "setNightMode", "params" to mapOf("nightMode" to false)), first.second)
            air.nightMode(true)
            assertEquals(mapOf("type" to "setNightMode", "params" to mapOf("nightMode" to true)), command().second)

            if (stall) {
                try {
                    c.ask("RECORD rtsp://x RTSP/1.0\r\nCSeq: 8")
                    assertEquals("record", car.next())
                    Thread.sleep(1000)
                    c.ask("OPTIONS * RTSP/1.0\r\nCSeq: 9")
                    assertEquals("end 手机建流超时", car.events.poll(3, TimeUnit.SECONDS))
                    assertFalse(air.active)
                    assertNull(c.read())
                } finally {
                    e.socket.close()
                    c.socket.close()
                }
                return
            }

            // 触摸：一个手指按在 (640, 360)
            val touch = TouchReport()
            assertTrue(touch.set(7, true, 640, 360))
            air.touch(touch.bytes); touch.sent()
            val t1 = command()
            assertTrue(t1.first.endsWith("CSeq: 3"))
            assertEquals("hidSendReport", t1.second["type"]); assertEquals("2a2a2a2a", t1.second["uuid"]); assertNull(t1.second["params"])
            assertEquals("000180026801010000000000", (t1.second["hidReport"] as ByteArray).hex())
            // 第二个手指按下，第一个抬起（带着最后的位置报一次），之后它的位置清空；第三个手指不管
            assertTrue(touch.set(9, true, 100, 700)); assertFalse(touch.set(11, true, 1, 1))
            assertTrue(touch.set(7, false, 650, 300))
            air.touch(touch.bytes); touch.sent()
            assertEquals("00008a022c010101" + "6400bc02", (command().second["hidReport"] as ByteArray).hex())
            assertEquals("000000000000" + "01016400bc02", touch.bytes.hex())
            assertTrue(touch.set(11, true, 5, 6))                         // 空出来的位置可以给新的手指
            assertEquals("000105000600", touch.bytes.copyOf(6).hex())
            // 三指手势开始：按着的手指全部抬起，带着最后的坐标；再调一次就没有可抬的了
            assertTrue(touch.releaseAll())
            assertEquals("000005000600" + "01006400bc02", touch.bytes.hex())
            assertFalse(touch.releaseAll())
            touch.sent()
            assertEquals("000000000000" + "010000000000", touch.bytes.hex())
            assertTrue(touch.set(11, true, 5, 6))
            // 序号变成两位数以后消息照样对
            for (i in 0 until 8) { air.touch(touch.bytes); command() }
            air.touch(touch.bytes)
            assertTrue(command().first.endsWith("CSeq: 13"))

            // 方控下一首：按下再松开
            air.mediaKey(Info.KEY_NEXT)
            assertEquals("04", (command().second["hidReport"] as ByteArray).hex())
            val up = command().second
            assertEquals("2a2a2a2c", up["uuid"]); assertEquals("00", (up["hidReport"] as ByteArray).hex())
            assertTrue(air.homeKey())
            for (n in listOf("07", "00")) command().second.let {
                assertEquals("2a2a2a2c", it["uuid"])
                assertEquals(n, (it["hidReport"] as ByteArray).hex())
            }

            // 电话键：接听、挂断，都是按下再松开
            assertTrue(air.phoneKey(Info.PHONE_HOOK)); assertTrue(air.phoneKey(Info.PHONE_DROP))
            for (n in listOf("01", "00", "03", "00")) command().second.let { assertEquals("2a2a2a2d", it["uuid"]); assertEquals(n, (it["hidReport"] as ByteArray).hex()) }

            // Siri 键：按下 2，松开 3
            assertTrue(air.siri(true)); assertTrue(air.siri(false))
            for (n in 2L..3L) command().second.let { assertEquals("requestSiri", it["type"]); assertEquals(n, (it["params"] as Map<*, *>)["siriAction"]) }

            // 手机在事件通道上发请求：回 200
            e.send("POST /hello RTSP/1.0\r\nCSeq: 44")
            assertEquals("RTSP/1.0 200 OK\r\nCSeq: 44\r\nContent-Length: 0", e.read()!!.first)

            // 对时：手机的发送时间抄到应答的第一个时间里
            DatagramSocket().use { u ->
                u.soTimeout = 5000
                val q = ByteArray(32); q[0] = 0x80.toByte(); q[1] = 0xD2.toByte(); q[3] = 7
                for (i in 0 until 8) q[24 + i] = (i + 1).toByte()
                u.send(DatagramPacket(q, 32, local, (s1["timingPort"] as Long).toInt()))
                val back = DatagramPacket(ByteArray(64), 64)
                u.receive(back)
                assertEquals(32, back.length)
                assertEquals(0xD3.toByte(), back.data[1])
                assertEquals("0102030405060708", back.data.copyOfRange(8, 16).hex())
                val seconds = java.nio.ByteBuffer.wrap(back.data, 16, 4).int.toLong() and 0xffffffffL
                assertTrue(Math.abs(seconds - (System.currentTimeMillis() / 1000 + 2208988800L)) < 5)
            }

            // ---- 建流：画面和 iAP2 隧道接，音频不接
            val s2 = Plist.decode(
                c.ask(
                    "SETUP rtsp://x RTSP/1.0\r\nCSeq: 7",
                    plist(mapOf("streams" to listOf(
                        mapOf("type" to 110, "streamConnectionID" to -5L),
                        mapOf("type" to 130, "clientTypeUUID" to "e9459fd0-bcad-4c45-820f-1e72447ef2f2", "seed" to 12345L, "streamConnectionID" to 77L),
                        mapOf("type" to 100, "audioType" to "default", "streamConnectionID" to 3L),
                    ))),
                ).second,
            ) as Map<*, *>
            val streams = s2["streams"] as List<*>
            assertEquals(listOf(110L, 130L), streams.map { (it as Map<*, *>)["type"] })
            assertEquals(1L, (streams[1] as Map<*, *>)["streamID"]); assertEquals(77L, (streams[1] as Map<*, *>)["streamConnectionID"])
            assertEquals("没有接的音频：类型 100 default 格式 null", car.logs.poll(5, TimeUnit.SECONDS))

            // 画面流。连接号是负数时按无符号数写进密钥的盐里
            val screen = Socket(local, ((streams[0] as Map<*, *>)["dataPort"] as Long).toInt())
            val key = Crypto.aeadNew(Crypto.hkdf(shared, "DataStream-Salt18446744073709551611", "DataStream-Output-Encryption-Key"))
            fun message(opcode: Int, body: ByteArray, counter: Long = -1): ByteArray {
                val encrypted = counter >= 0
                val size = body.size + if (encrypted) 16 else 0
                val head = ByteArray(128)
                head[0] = size.toByte(); head[1] = (size shr 8).toByte(); head[2] = (size shr 16).toByte(); head[4] = opcode.toByte()
                for (i in 0 until 8) head[8 + i] = (0x11 * (i + 1)).toByte()
                head[100] = 0x42
                if (!encrypted) return head + body
                val nonce = ByteArray(12); Frames.counter(nonce, counter)
                val buf = body.copyOf(size)
                assertEquals(size, Crypto.seal(key, nonce, head, 0, 128, buf, 0, body.size))
                return head + buf
            }
            val avcc = hex("01 64 00 1F FF E1 00 04 67 64 00 1F 01 00 02 68 EE")
            screen.getOutputStream().write(message(1, hex("00 00 00 19 61 76 63 43") .copyOf(4) + "avcC".toByteArray() + avcc))
            assertEquals("config 000000016764001f" + "0000000168ee", car.next())
            // 一帧里两个 NAL：长度前缀原地换成起始码
            screen.getOutputStream().write(message(0, hex("00 00 00 02 65 88  00 00 00 03 41 9A 01"), 0))
            assertEquals("frame 000000016588" + "00000001419a01 key", car.next())
            // 心跳不算帧：下一帧的计数接着是 1
            screen.getOutputStream().write(message(2, ByteArray(0)))
            screen.getOutputStream().write(message(0, hex("00 00 00 01 09"), 1))
            assertEquals("frame 0000000109", car.next())
            // 比缓冲区大的一帧，分成小块断断续续地到：照样收满，内容不变
            val big = ByteArray(700_000) { (it * 31 + (it shr 8)).toByte() }
            val whole = message(0, java.nio.ByteBuffer.allocate(4).putInt(big.size).array() + big, 2)
            for (at in whole.indices step 60_000) {
                screen.getOutputStream().write(whole, at, minOf(60_000, whole.size - at))
                if (at % 180_000 == 0) Thread.sleep(5)
            }
            assertEquals("frame 00000001" + big.hex(), car.next().removeSuffix(" key"))

            // iAP2 隧道：加密帧里一个个带 32 字节头的包，只有 comm 的内容是 iAP2 字节；包可以跨帧
            val tunnel = Socket(local, ((streams[1] as Map<*, *>)["dataPort"] as Long).toInt())
            assertEquals("tunnel open", car.next())
            val tf = Frames(shared, "DataStream-Salt12345", "DataStream-Input-Encryption-Key", "DataStream-Output-Encryption-Key")
            fun pack(command: String, body: ByteArray): ByteArray {
                val b = ByteArray(32 + body.size)
                java.nio.ByteBuffer.wrap(b).putInt(b.size)
                "data".toByteArray().copyInto(b, 4); command.toByteArray().copyInto(b, 16)
                body.copyInto(b, 32)
                return b
            }
            val two = pack("sync", ByteArray(4)) + pack("comm", hex("FF 55 02 00 EE 10")) + pack("comm", hex("FF 5A 00 09"))
            tf.write(tunnel.getOutputStream(), two, 0, 50)
            tf.write(tunnel.getOutputStream(), two, 50, two.size - 50)
            assertEquals("tunnel ff550200ee10", car.next())
            assertEquals("tunnel ff5a0009", car.next())
            // 车机 → 手机这个方向走事件通道
            air.tunnelWrite(hex("FF 5A 00 1D 80 63 00"), 5)
            val iap = command().second
            assertEquals("iAPSendMessage", iap["type"]); assertEquals("ff5a001d80", ((iap["params"] as Map<*, *>)["data"] as ByteArray).hex())
            air.forceKeyFrame()
            assertEquals(mapOf("type" to "forceKeyFrame"), command().second)

            // ---- 音频：一路音乐（AAC），一路通话（Opus，带麦克风），一路我们不接的
            assertTrue(c.ask("POST /feedback RTSP/1.0\r\nCSeq: 70").second.isEmpty())          // 还没有音频：回空
            val phoneMic = DatagramSocket(0, local)
            phoneMic.soTimeout = 5000
            val s3 = Plist.decode(
                c.ask(
                    "SETUP rtsp://x RTSP/1.0\r\nCSeq: 71",
                    plist(mapOf("streams" to listOf(
                        mapOf("type" to 102, "audioType" to "media", "audioFormat" to 0x800000, "streamConnectionID" to 900L),
                        mapOf("type" to 100, "audioType" to "telephony", "audioFormat" to 0x10000000, "streamConnectionID" to -2L, "dataPort" to phoneMic.localPort, "framesPerPacket" to 320),
                        mapOf("type" to 100, "audioType" to "alert", "audioFormat" to 0x4000, "streamConnectionID" to 902L),
                        mapOf("type" to 100, "audioType" to "media", "audioFormat" to 0x2, "streamConnectionID" to 903L),
                    ))),
                ).second,
            ) as Map<*, *>
            assertEquals("audio open 0 102 media 800000 false 0", car.next())
            assertEquals("audio open 1 100 telephony 10000000 true 320", car.next())
            assertEquals("audio open 2 100 alert 4000 false 0", car.next())           // 上层说不接
            val audio = s3["streams"] as List<*>
            assertEquals(listOf(102L, 100L), audio.map { (it as Map<*, *>)["type"] })
            assertEquals(-2L, (audio[1] as Map<*, *>)["streamConnectionID"])
            assertTrue(((audio[1] as Map<*, *>)["controlPort"] as Long) > 0)
            assertEquals("没有接的音频：类型 100 alert 格式 16384", car.logs.poll(5, TimeUnit.SECONDS))
            assertEquals("没有接的音频：类型 100 media 格式 2", car.logs.poll(5, TimeUnit.SECONDS))

            // 手机发一包：12 字节的头、密文、校验、最后 8 字节是 nonce；头的后 8 字节当附加数据
            fun rtp(keyCtx: Long, sequence: Int, time: Int, counter: Long, payload: ByteArray): ByteArray {
                val b = ByteArray(12 + payload.size + 16 + 8)
                b[0] = 0x80.toByte(); b[1] = 96; b[2] = (sequence shr 8).toByte(); b[3] = sequence.toByte()
                java.nio.ByteBuffer.wrap(b, 4, 8).putInt(time).putInt(0x01020304)
                payload.copyInto(b, 12)
                val nonce = ByteArray(12); Frames.counter(nonce, counter)
                assertEquals(payload.size + 16, Crypto.seal(keyCtx, nonce, b.copyOfRange(4, 12), 0, 8, b, 12, payload.size))
                nonce.copyInto(b, b.size - 8, 4, 12)
                return b
            }
            val musicKey = Crypto.aeadNew(Crypto.hkdf(shared, "DataStream-Salt900", "DataStream-Output-Encryption-Key"))
            val musicPort = ((audio[0] as Map<*, *>)["dataPort"] as Long).toInt()
            val udp = DatagramSocket()
            fun toCar(b: ByteArray, port: Int) = udp.send(DatagramPacket(b, b.size, local, port))
            toCar(rtp(musicKey, 0, 48000, 7, hex("21 1A 4C 80")), musicPort)
            assertEquals("audio 0 211a4c80", car.next())
            // 被改过的包、太短的包：单独丢掉，后面的照常
            toCar(rtp(musicKey, 1, 49024, 8, hex("AA BB")).also { it[13] = (it[13] + 1).toByte() }, musicPort)
            toCar(ByteArray(20), musicPort)
            toCar(rtp(musicKey, 2, 50048, 9, hex("CC DD EE")), musicPort)
            assertEquals("audio 0 ccddee", car.next())

            // 麦克风：我们按同样的格式发到手机给的端口。序号、时间、nonce 都从 0 数起，时间每包加上给的步长
            val callIn = Crypto.aeadNew(Crypto.hkdf(shared, "DataStream-Salt18446744073709551614", "DataStream-Input-Encryption-Key"))
            for (k in 0..1) {
                assertTrue(air.micSend(1, hex("00 11 22 33 44 55"), 1, 4, 320))
                val got = DatagramPacket(ByteArray(1500), 1500)
                phoneMic.receive(got)
                val b = got.data.copyOf(got.length)
                assertEquals(12 + 4 + 16 + 8, b.size)
                assertEquals("8064" + "000$k" + "%08x".format(320 * k) + "00000000", b.copyOf(12).hex())
                assertEquals("%02x00000000000000".format(k), b.copyOfRange(b.size - 8, b.size).hex())
                val nonce = ByteArray(12); b.copyInto(nonce, 4, b.size - 8, b.size)
                assertEquals(4, Crypto.open(callIn, nonce, b.copyOfRange(4, 12), 0, 8, b, 12, 4 + 16))
                assertEquals("11223344", b.copyOfRange(12, 16).hex())
            }
            assertFalse(air.micSend(0, ByteArray(4), 0, 4, 1))        // 这一路不要麦克风
            assertFalse(air.micSend(5, ByteArray(4), 0, 4, 1))        // 没有这一路

            // 播放进度：收到过包的那一路带位置，没收到过的只有类型和时钟；上层提供真实播放位置时优先采用
            val fb = (Plist.decode(c.ask("POST /feedback RTSP/1.0\r\nCSeq: 72").second) as Map<*, *>)["streams"] as List<*>
            val music = fb[0] as Map<*, *>
            assertEquals(102L, music["type"]); assertEquals(48000L, music["sampleRate"]); assertEquals(900L, music["streamConnectionID"])
            assertTrue((music["sampleTime"] as Long) in 48000L..(48000L + 48000 * 5))
            assertEquals(mapOf("type" to 100L, "sampleRate" to 16000L), fb[1])
            car.sampleTimeOverride = 48_123L
            val fbReal = (Plist.decode(c.ask("POST /feedback RTSP/1.0\r\nCSeq: 720").second) as Map<*, *>)["streams"] as List<*>
            assertEquals(48_123L, (fbReal[0] as Map<*, *>)["sampleTime"])
            car.sampleTimeOverride = -1L

            // 同一种再建一次是替换；点名拆 100 只关 100
            c.ask("SETUP rtsp://x RTSP/1.0\r\nCSeq: 73", plist(mapOf("streams" to listOf(mapOf("type" to 102, "audioType" to "media", "audioFormat" to 0x800000, "streamConnectionID" to 901L)))))
            assertEquals(setOf("audio open 2 102 media 800000 false 0", "audio close 0"), setOf(car.next(), car.next()))
            c.ask("TEARDOWN rtsp://x RTSP/1.0\r\nCSeq: 74", plist(mapOf("streams" to listOf(mapOf("type" to 100)))))
            assertEquals("audio close 1", car.next())
            assertFalse(air.micSend(1, ByteArray(4), 0, 4, 1))
            Crypto.aeadFree(musicKey); Crypto.aeadFree(callIn); udp.close(); phoneMic.close()

            // ---- 开始；手机发命令；别的请求一律回 200
            assertTrue(c.ask("RECORD rtsp://x RTSP/1.0\r\nCSeq: 8").first.startsWith("RTSP/1.0 200 OK\r\nCSeq: 8"))
            assertEquals("record", car.next())
            c.ask("POST /command RTSP/1.0\r\nCSeq: 9", plist(mapOf("type" to "requestUI")))
            assertEquals("command requestUI null", car.next())
            c.ask("POST /command RTSP/1.0\r\nCSeq: 10", plist(mapOf("type" to "duckAudio", "params" to mapOf("durationMs" to 500))))
            assertEquals("command duckAudio {durationMs=500}", car.next())
            assertTrue(c.ask("POST /feedback RTSP/1.0\r\nCSeq: 11").first.startsWith("RTSP/1.0 200 OK"))
            assertTrue(c.ask("GET_PARAMETER rtsp://x RTSP/1.0\r\nCSeq: 12").first.startsWith("RTSP/1.0 200 OK"))
            // 两条请求挤在一起发
            c.send("OPTIONS * RTSP/1.0\r\nCSeq: 13"); c.send("OPTIONS * RTSP/1.0\r\nCSeq: 14")
            assertTrue(c.read()!!.first.contains("CSeq: 13")); assertTrue(c.read()!!.first.contains("CSeq: 14"))

            // ---- 手机断开：会话结束，各条流的连接都被关掉；监听还在
            c.socket.close()
            // 会话结束时还开着的那一路音频也关掉
            assertEquals("audio close 2", car.next())
            assertEquals("end 手机断开了连接", car.next())
            assertEquals(-1, screen.getInputStream().read())
            assertNull(e.read())
            Crypto.aeadFree(key)

            // ---- 不认识的手机：握手报错；没过握手就要建流：断开
            val d = Wire(Socket(local, port))
            val dm2 = Tlv8.decode(d.ask("POST /pair-verify RTSP/1.0\r\nCSeq: 1", tlv(state(1), 3 to ephPub)).second)
            val dShared = ByteArray(32); Crypto.x25519(dShared, eph, dm2[3]!!)
            val dvk = Crypto.hkdf(dShared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info")
            val stranger = Tlv8.decode(d.ask("POST /pair-verify RTSP/1.0\r\nCSeq: 2", tlv(state(3), 5 to Crypto.sealOnce(dvk, Crypto.label("PV-Msg03"), tlv(1 to "NOBODY".toByteArray(), 10 to sig))!!)).second)
            assertArrayEquals(byteArrayOf(2), stranger[7])
            // 认识的手机但签名不对
            d.ask("POST /pair-verify RTSP/1.0\r\nCSeq: 3", tlv(state(1), 3 to ephPub))
            val forged = Tlv8.decode(d.ask("POST /pair-verify RTSP/1.0\r\nCSeq: 4", tlv(state(3), 5 to ByteArray(90))).second)
            assertArrayEquals(byteArrayOf(2), forged[7])
            d.send("SETUP rtsp://x RTSP/1.0\r\nCSeq: 5", plist(mapOf("timingPort" to 1)))
            assertNull(d.read())
            assertTrue(car.events.isEmpty())
        } finally {
            air.stop()
        }
    }

    /** 手机刚连上投屏端口进入握手（未完成 pair-verify）时 active 立刻为真，断开后归假，供蓝牙 noShow 避免误催。 */
    @Test
    fun activeTracksPendingHandshakeLifecycle() {
        val car = Car()
        val mac = "AA:BB:CC:DD:EE:FF"
        val config = Info.Config("Toyota", "Camry", "Toyota", mac, 1280, 720, 200, 30, ByteArray(10), "Toyota")
        val air = AirPlay(config, Identity(ByteArray(32), ByteArray(64), mac), Store(), car, { ByteArray(it) }, car)
        val port = air.start(0, local)
        try {
            assertFalse(air.active)
            Socket(local, port).use { s ->
                val wire = Wire(s)
                assertTrue(wire.ask("GET /info RTSP/1.0\r\nCSeq: 1").first.contains("200 OK"))
                assertTrue("正在握手的连接应使 active 为真", air.active)
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (air.active && System.nanoTime() < deadline) Thread.sleep(10)
            assertFalse("握手连接关闭后 active 应恢复为假", air.active)
        } finally {
            air.stop()
        }
    }

    /** finished() 在回调 onSessionEnd 前会与 audioOwners 同步并清槽，确保并发 openAudio 不会晚于 Audio.end() 打开新音轨。 */
    @Test
    fun finishedSerializesWithOpenAudioAndClearsOwnersBeforeSessionEnd() {
        val order = java.util.Collections.synchronizedList(ArrayList<String>())
        val openEntered = java.util.concurrent.CountDownLatch(1)
        val releaseOpen = java.util.concurrent.CountDownLatch(1)
        var airRef: AirPlay? = null
        val host = object : AirPlay.Host {
            override fun log(msg: String) {}
            override fun onSession(phone: String) {}
            override fun onRecord() {}
            override fun onCommand(type: String, params: Map<*, *>?) {}
            override fun onTunnelOpen() {}
            override fun onTunnel(buf: ByteArray, off: Int, len: Int) {}
            override fun onVideoConfig(sets: ByteArray) {}
            override fun onVideoFrame(buf: java.nio.ByteBuffer, key: Boolean) {}
            override fun onAudioOpen(id: Int, type: Int, audioType: String, format: Int, input: Boolean, frames: Int): Boolean {
                order.add("open-start")
                openEntered.countDown()
                releaseOpen.await(3, TimeUnit.SECONDS)
                order.add("open-end")
                return false
            }
            override fun onAudio(id: Int, buf: ByteArray, off: Int, len: Int) {}
            override fun onAudioClose(id: Int) { order.add("close") }
            override fun onSessionEnd(reason: String) {
                val owners = AirPlay::class.java.getDeclaredField("audioOwners").apply { isAccessible = true }.get(airRef) as Array<*>
                assertTrue("onSessionEnd 前应清空该会话占用的 audioOwners 槽位", owners.all { it == null })
                order.add("session-end")
            }
        }
        val mac = "AA:BB:CC:DD:EE:FF"
        val config = Info.Config("Toyota", "Camry", "Toyota", mac, 1280, 720, 200, 30, ByteArray(10), "Toyota")
        val air = AirPlay(config, Identity(ByteArray(32), ByteArray(64), mac), Store(), Car(), { ByteArray(it) }, host)
        airRef = air
        val fakeSock = object : Socket() {
            override fun getInetAddress(): InetAddress = local
            override fun getOutputStream() = java.io.ByteArrayOutputStream()
        }
        val sessionCls = Class.forName("com.camry.play.carplay.AirPlay\$Session")
        val session = sessionCls.getDeclaredConstructor(AirPlay::class.java, Socket::class.java)
            .apply { isAccessible = true }.newInstance(air, fakeSock)
        AirPlay::class.java.getDeclaredField("session").apply { isAccessible = true }.set(air, session)
        val audioCls = Class.forName("com.camry.play.carplay.AirPlay\$Session\$AudioStream")
        val staleStream = audioCls.getDeclaredConstructor(
            sessionCls, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            String::class.java, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }.newInstance(session, 0, 102, "media", 1L, 48000, 0)
        val owners = AirPlay::class.java.getDeclaredField("audioOwners").apply { isAccessible = true }.get(air)!!
        java.lang.reflect.Array.set(owners, 0, staleStream)
        val openAudio = sessionCls.getDeclaredMethod("openAudio", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, Map::class.java)
            .apply { isAccessible = true }
        val finished = AirPlay::class.java.getDeclaredMethod("finished", sessionCls, String::class.java)
            .apply { isAccessible = true }

        try {
            val tOpen = Thread {
                openAudio.invoke(session, 102, 1L, mapOf("audioFormat" to 0x8000L, "audioType" to "media"))
            }
            tOpen.start()
            assertTrue(openEntered.await(3, TimeUnit.SECONDS))

            val tFinish = Thread { finished.invoke(air, session, "断线") }
            tFinish.start()
            Thread.sleep(60)
            assertEquals("openAudio 持有 audioOwners 期间 onSessionEnd 不应抢跑", listOf("open-start"), order.toList())
            releaseOpen.countDown()
            tOpen.join(3000)
            tFinish.join(3000)
            assertEquals(listOf("open-start", "open-end", "close", "session-end"), order.toList())

            // 旧音轨晚一步退出时不应再重复回调 onAudioClose
            audioCls.getDeclaredMethod("finish").apply { isAccessible = true }.invoke(staleStream)
            // 会话结束后再调 openAudio 必须直接拒绝，不回调 host.onAudioOpen
            assertNull(openAudio.invoke(session, 102, 2L, mapOf("audioFormat" to 0x8000L, "audioType" to "media")))
            assertEquals(listOf("open-start", "open-end", "close", "session-end"), order.toList())
        } finally {
            audioCls.getMethod("close").invoke(staleStream)
        }
    }
}
