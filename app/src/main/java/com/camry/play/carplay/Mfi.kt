package com.camry.play.carplay

/**
 * 车机上的苹果鉴权芯片（I2C）。只做两件事：读出证书，对手机给的质询签名。
 * 读寄存器是两步：先写寄存器号，再读内容；芯片忙的时候不应答，隔 20 毫秒重试。
 * 这台车机的芯片慢：写完寄存器号要等 2 毫秒以上它才答读，这里等 10 毫秒；写完内容等 5 毫秒。
 * 蓝牙上的 iAP2 和投屏那一侧都要用它，所以每个调用都加锁。
 */
class Mfi(private val bus: Bus, private val sleep: (Long) -> Unit = { Thread.sleep(it) }) : Iap2Session.Auth {
    interface Bus {
        fun write(address: Int, data: ByteArray, len: Int): Boolean
        fun read(address: Int, out: ByteArray, len: Int): Boolean
    }

    /** 芯片的总线地址，0 是还没找到。 */
    @Volatile
    var address = 0
        private set

    /** 鉴权协议的大版本（2 或 3），0 是还没读。 */
    @Volatile
    override var protocol = 0
        private set

    private val tmp = ByteArray(132)
    private val select = ByteArray(1)
    @Volatile
    private var cert: ByteArray? = null
    @Volatile
    private var preferredAddress = 0

    /**
     * 预填入上次持久化的只读芯片信息：冷启动 iAP2 问证书（0xAA00）时 0 毫秒直接答复，
     * 不必等慢速 I2C 读完 8 页证书；签名（0xAA02）仍照常探测并走真实硬件芯片。
     */
    fun seed(cachedAddress: Int, cachedProtocol: Int, cachedCert: ByteArray) {
        if (cachedAddress !in 0x10..0x11 || cachedProtocol !in 2..3 || cachedCert.isEmpty()) return
        synchronized(this) {
            if (preferredAddress == 0) preferredAddress = cachedAddress
            if (protocol == 0) protocol = cachedProtocol
            if (cert == null) cert = cachedCert.copyOf()
        }
    }

    /** 清除内存证书缓存（调试页硬件自检时强制从芯片重新读取）。 */
    @Synchronized
    fun clearCache() {
        cert = null
    }

    /** 找芯片：优先试上次找到的地址，两个可能的地址轮着试，最多 2 秒。 */
    @Synchronized
    fun probe(): Boolean {
        if (address != 0) return true
        val order = if (preferredAddress == 0x11) intArrayOf(0x11, 0x10) else intArrayOf(0x10, 0x11)
        for (i in 0 until 100) {
            for (a in order) {
                // 设备版本：读出 0 或 0xFF 说明这个地址上没有芯片
                if (readOnce(a, 0x00, tmp, 1) && tmp[0].toInt() != 0 && tmp[0].toInt() != -1) {
                    address = a
                    if (read(0x02, tmp, 1)) {
                        val p = tmp[0].toInt() and 0xff
                        if (protocol != 0 && protocol != p) cert = null
                        protocol = p
                    }
                    return true
                }
            }
            sleep(20)
        }
        return false
    }

    private fun readOnce(a: Int, reg: Int, out: ByteArray, n: Int): Boolean {
        select[0] = reg.toByte()
        if (!bus.write(a, select, 1)) return false
        sleep(SELECT_WAIT)
        return bus.read(a, out, n)
    }

    private fun read(reg: Int, out: ByteArray, n: Int): Boolean {
        for (i in 0 until 100) {
            if (readOnce(address, reg, out, n)) return true
            sleep(20)
        }
        return false
    }

    private fun write(reg: Int, data: ByteArray, n: Int): Boolean {
        val b = ByteArray(n + 1)
        b[0] = reg.toByte()
        System.arraycopy(data, 0, b, 1, n)
        for (i in 0 until 100) {
            if (bus.write(address, b, n + 1)) {
                sleep(WRITE_WAIT)
                return true
            }
            sleep(20)
        }
        return false
    }

    /** 证书。读一次要一百多毫秒，读到以后留着；命中缓存时无需等待 probe 锁，0 毫秒直接返回。 */
    override fun certificate(): ByteArray? {
        cert?.let { return it }
        synchronized(this) {
            cert?.let { return it }
            if (!probe() || !read(0x30, tmp, 2)) return null
            val len = (tmp[0].toInt() and 0xff shl 8) or (tmp[1].toInt() and 0xff)
            if (len !in 1..4096) return null
            val out = ByteArray(len)
            val page = ByteArray(128)
            var done = 0
            var reg = 0x31
            while (done < len) {
                val n = minOf(128, len - done)
                if (!read(reg++, page, n)) return null
                System.arraycopy(page, 0, out, done, n)
                done += n
            }
            cert = out
            return out
        }
    }

    /** 让芯片对质询签名。芯片算的时候不应答，隔 10 毫秒问一次，最多等 3 秒。 */
    @Synchronized
    override fun sign(challenge: ByteArray): ByteArray? {
        if (challenge.size !in 1..128 || !probe()) return null
        val two = byteArrayOf(0, challenge.size.toByte())
        val go = byteArrayOf(1)
        if (!write(0x20, two, 2) || !write(0x21, challenge, challenge.size) || !write(0x10, go, 1)) return null
        var ready = false
        for (i in 0 until 3000 / (10 + SELECT_WAIT)) {
            sleep(10)
            if (readOnce(address, 0x10, tmp, 1) && tmp[0].toInt() and 0xf0 == 0x10) {
                ready = true
                break
            }
        }
        if (!ready || !read(0x11, tmp, 2)) return null
        val len = (tmp[0].toInt() and 0xff shl 8) or (tmp[1].toInt() and 0xff)
        if (len !in 1..256) return null
        val sig = ByteArray(len)
        return if (read(0x12, sig, len)) sig else null
    }

    private companion object {
        const val SELECT_WAIT = 10L
        const val WRITE_WAIT = 5L
    }

    /** 上一次签名失败时芯片给的错误码，读不出是 -1。 */
    @Synchronized
    fun error(): Int = if (address != 0 && read(0x05, tmp, 1)) tmp[0].toInt() and 0xff else -1
}

/**
 * 车机上鉴权芯片所在的 I2C 总线。节点属于 system 和原厂的手机互联组，普通应用打不开，
 * 要先经 root 通道放开权限；打开以后权限马上改回去，手里的句柄照样能用。
 */
object I2c : Mfi.Bus {
    const val PATH = "/dev/i2c-1"
    private var fd = -1

    @Synchronized
    fun open(path: String = PATH): Boolean {
        if (fd < 0) {
            System.loadLibrary("camry")
            fd = open0(path)
        }
        return fd >= 0
    }

    @Synchronized
    fun close() {
        if (fd >= 0) close0(fd)
        fd = -1
    }

    override fun write(address: Int, data: ByteArray, len: Int): Boolean = fd >= 0 && transfer(fd, address, data, len, false)
    override fun read(address: Int, out: ByteArray, len: Int): Boolean = fd >= 0 && transfer(fd, address, out, len, true)

    @JvmStatic
    private external fun open0(path: String): Int

    @JvmStatic
    private external fun close0(fd: Int)

    @JvmStatic
    private external fun transfer(fd: Int, address: Int, data: ByteArray, len: Int, read: Boolean): Boolean
}
