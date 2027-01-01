package com.camry.play

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import com.camry.play.carplay.Aac
import com.camry.play.carplay.AirPlay
import com.camry.play.carplay.Arrivals
import com.camry.play.carplay.AudioClock
import com.camry.play.carplay.Info
import com.camry.play.carplay.Opus
import com.camry.play.carplay.PcmJoin
import com.camry.play.carplay.Playout
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * 手机送来的声音的播放，和麦克风的上行。
 * 每一路音频一个系统的 AudioTrack：PCM 直接写；Opus 用车机系统的 libopus 解；AAC 用车机自带的解码库解（[Aac]），用不了才走系统的解码器。
 * [open] 在控制连接的线程上调，[data]、[close] 在那一路自己的线程上调，所以一路之内不用加锁；每包不分配内存。
 * 混音是系统的事；走车机的哪条通道、音源和焦点在 [Route] 里。
 *
 * 音质上守三条：
 * 1. 正常播放原样交给系统，仅在音乐中断后平滑衔接。播报压低音乐由车机管，见 [Car.writeDuck]。AAC 动态压缩全部关掉。
 * 2. 不多一次重采样：音乐向手机要和车机输出一样的采样率（[outputRate]）。
 * 3. 不断声：垫底、欠载后补静音、时钟漂移微调，判断都在 [Playout] 里。
 */
object Audio {
    /** 写不进去时最多等这么久（毫秒）。车机的输出口不收声音时不能一直等：等着的线程退不出来，这一路就再也关不掉。 */
    private const val STALL = 200
    private const val AAC_FRAME_SAMPLES = Aac.FRAME_BYTES / 4

    private val outs = AtomicReferenceArray<Out?>(8)
    private var manager: AudioManager? = null
    private var played = false          // 这次会话放过音乐：暂停时也留着音乐的焦点，放掉的话车机会关掉这个音源

    /** 当前是否有通话音频流活跃（iAP2 漏报第三方语音通话时供方向盘电话键兜底）。 */
    @Volatile
    var inCall = false
        private set

    fun init(context: Context) {
        manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        Route.init(context)
    }

    /** 车机音频输出的采样率：44100 或 48000。问不到按 48000。 */
    fun outputRate(): Int = if (manager?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE) == "44100") 44100 else 48000

    fun open(air: AirPlay, id: Int, type: Int, audioType: String, format: Int, input: Boolean, frames: Int): Boolean {
        if (id !in 0 until outs.length()) return false
        val codec = Info.codec(format)
        if (codec < 0 || (codec == Info.OPUS && !Opus.ready)) return false
        val o = try {
            Out(type, audioType, format, codec)
        } catch (e: RuntimeException) {
            Logs.warn("这一路声音放不了（类型 $type $audioType）：${e.message}")
            return false
        }
        if (input) o.mic = Mic(air, id, format, frames).also { it.start() }
        val replaced: Out?
        synchronized(this) {
            replaced = outs.getAndSet(id, o)
            if (o.music) played = true
            route(o.music || o.talk)
        }
        replaced?.release()
        Logs.v { "音频开：类型 $type $audioType，${Info.rate(format)} Hz ${Info.channels(format)} 声道，编码 $codec，通道 ${if (o.music) Route.MEDIA else Route.GUIDE}${if (input) "，带麦克风" else ""}" }
        return true
    }

    fun data(id: Int, buf: ByteArray, off: Int, len: Int) {
        if (id !in 0 until outs.length()) return
        outs.get(id)?.write(buf, off, len)
    }

    /** 查询指定音频槽位当前实际播到的 RTP 采样位置（供 AirPlay /feedback 回报）；无效槽位返回 -1L。 */
    fun sampleTime(id: Int, nowNs: Long): Long {
        if (id !in 0 until outs.length()) return -1L
        return outs.get(id)?.sampleTime(nowNs) ?: -1L
    }

    fun close(id: Int) {
        if (id !in 0 until outs.length()) return
        val o: Out?
        synchronized(this) {
            o = outs.getAndSet(id, null)
            route(false)
        }
        o?.release()
        Logs.v { "音频关：$id" }
    }

    /** 会话结束：清理所有未关闭的音频槽位，防止旧会话或异常中断留下残留音轨/通话状态。 */
    fun end() {
        val stale = ArrayList<Out>()
        synchronized(this) {
            for (i in 0 until outs.length()) {
                outs.getAndSet(i, null)?.let { stale.add(it) }
            }
            played = false
            route(false)
        }
        for (o in stale) o.release()
    }

    /** 界面回到前台。手机正开着音乐那一路才管，见 [Route.back]。 */
    @Synchronized
    fun back() {
        for (i in 0 until outs.length()) {
            val o = outs.get(i)
            if (o != null && o.music) return Route.back()
        }
    }

    /** 麦克风归我们了：等着的可以开始录。 */
    @Synchronized
    fun micReady() {
        for (i in 0 until outs.length()) outs.get(i)?.mic?.granted()
    }

    /** 把现在有哪几种声音告诉 [Route]。拿着锁调，这样先后次序不会乱。 */
    private fun route(pick: Boolean) {
        var guide = false
        var call = false
        var mic = false
        for (i in 0 until outs.length()) {
            val o = outs.get(i) ?: continue
            if (!o.music) guide = true
            if (o.call) call = true
            if (o.mic != null) mic = true
        }
        inCall = call
        Route.update(played, guide, call, mic, pick)
    }

    /** 不用函数类型：那样每包都要把帧数装箱。 */
    internal fun interface Frames {
        fun wrote(n: Int)
    }

    /** 往系统的缓冲里写，不会一直等。[out] 每写进去一些叫一次，给的是帧数；[nap] 是等一小会儿（5 毫秒）。 */
    internal class Feed(private val out: Frames, private val nap: () -> Unit) {
        private var stuck = false

        /**
         * 写 [size] 这么多，[unit] 是一帧占多少。[w] 从给它的位置接着写，不等，返回写进去多少。
         * [STALL] 毫秒一点都写不进去，剩下的不要了，以后每包只试一次，直到又写得进去。返回是不是全写进去了。
         */
        inline fun push(size: Int, unit: Int, w: (Int) -> Int): Boolean {
            if (size < 0 || unit <= 0 || size % unit != 0) return false
            var done = 0
            var waited = 0
            while (done < size) {
                val n = w(done)
                if (n < 0 || n > size - done || n % unit != 0) return false
                if (n > 0) {
                    done += n
                    waited = 0
                    took(n / unit)
                } else {
                    if (!wait(waited)) return false
                    waited += 5
                }
            }
            return true
        }

        fun took(frames: Int) {
            out.wrote(frames)
            if (stuck) {
                stuck = false
                Logs.v { "车机又收声音了" }
            }
        }

        /** 已经等了 [waited] 毫秒。返回要不要再试。 */
        fun wait(waited: Int): Boolean {
            if (!stuck && waited >= STALL) {
                stuck = true
                Logs.v { "车机不收声音，先丢掉（音源不在爱趣听时是正常的）" }
            }
            if (stuck) return false
            nap()
            return true
        }
    }

    private class Out(type: Int, audioType: String, format: Int, private val codec: Int) {
        /** 是不是音乐：导航播报时压低的是它。 */
        val music = Route.isMusic(type, audioType)
        val call = audioType == "telephony"

        /** 通话或 Siri。 */
        val talk = call || audioType == "speechRecognition"
        @Volatile var mic: Mic? = null

        private val name = "$type $audioType"
        private val openedAt = SystemClock.uptimeMillis()
        private val clockRate: Int = Info.rate(format)
        private val arrivals = Arrivals(clockRate)
        private var gapAt = 0L          // 上一次断声的时刻，补到了多少还没记的时候才有
        private var gapWritten = 0L
        private val rate: Int = if (codec == Info.OPUS) 48000 else clockRate        // Opus 不管时钟是多少，一律解成 48000
        private val wiredMusic = music && codec == Info.PCM
        private val join = if (music && codec != Info.OPUS) PcmJoin(rate, Info.channels(format)) else null
        // 仅音乐流启用真实出声时钟（供 iPhone 对齐歌词与音画）；导航播报、提示音、Siri、通话走原厂开环进度，
        // 绝不因短提示音未满起播缓冲或 AudioTimestamp 抖动而拖慢导航语音与路口点位。
        private val audioClock = if (music) AudioClock(
            clockRate,
            rate,
            Info.HAL_MEDIA_LATENCY_US / 1000,
        ) else null
        private val audioTs = if (music) AudioTimestamp() else null
        private var tsCounter = 0
        private var lastRawHead = 0L
        private var headWrap = 0L
        private var lastHead = 0L
        private var headAtNs = 0L
        private var aacPendingFrames = 0
        private var aacLastRtp = 0L
        private var pendingRestart = false

        private val track: AudioTrack
        private val playout: Playout
        private val frameBytes: Int
        private val silence: ByteArray
        private var speed: Int
        private var reported = 0
        private var wide = false
        private val writeLock = Any()
        @Volatile private var released = false
        private val feed = Feed({ playout.wrote(it) }, {
            try {
                Thread.sleep(5)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        })
        private var opus = 0L
        private var pcm: ShortArray? = null
        private var own = 0L                    // 车机自带的 AAC 解码库；0 是没用上
        private val aacPcm = if (codec == Info.AAC) ByteArray(Aac.FRAME_BYTES) else null
        private var aac: MediaCodec? = null     // 系统的 AAC 解码器：自带的库用不了时才建
        private val info = MediaCodec.BufferInfo()

        init {
            val channels = Info.channels(format)
            val mask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) throw IllegalStateException("系统不支持 $rate Hz")
            // 垫底与起播预缓冲与 Info.audioLatencies 保持一致：有线 PCM 音乐低延迟，无线 AAC 留足抖动余量
            val cushionMs = when {
                call -> Info.CALL_CUSHION_MS
                talk -> Info.SIRI_CUSHION_MS
                wiredMusic -> Info.MUSIC_WIRED_CUSHION_MS
                music -> Info.MUSIC_WIRELESS_CUSHION_MS
                else -> Info.GUIDE_CUSHION_MS
            }
            val cushion = rate * cushionMs / 1000
            // 无线音乐攒够 450 毫秒才出声：手机开始发音乐半秒左右会停约 0.35 秒且不补，留 100ms 余量不断声；
            // 有线音乐走 USB PCM 无无线抖动，仅攒 180ms 显著降低滞后。多攒的通过微调速率退回垫底
            val start = when {
                wiredMusic -> rate * Info.MUSIC_WIRED_START_MS / 1000
                music -> rate * Info.MUSIC_WIRELESS_START_MS / 1000
                else -> cushion
            }
            frameBytes = channels * 2
            // 缓冲的容量：通话收紧上限（最多 3 倍垫底 ≈ 90ms），其余保留充足余量
            track = AudioTrack(
                AudioAttributes.Builder().setLegacyStreamType(if (music) Route.MEDIA else Route.GUIDE).build(),
                AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
                maxOf(min, (start + cushion * 2) * frameBytes), AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                throw IllegalStateException("系统的播放通道建不起来")
            }
            // 系统要等缓冲填满才开始出声：先把「满」定在 start 那么多，出声以后再放开到整个容量
            track.setBufferSizeInFrames(start)
            val minFrames = (min + frameBytes - 1) / frameBytes
            val dropCap = (maxOf(start, minFrames) + cushion * 2).toLong()
            playout = Playout(rate, cushion, realtime = talk, dropCapFrames = dropCap)
            silence = ByteArray(minOf(cushion, rate / 50) * frameBytes)
            speed = rate
            try {
                when (codec) {
                    Info.OPUS -> {
                        opus = Opus.decoderNew(48000)
                        if (opus == 0L) throw IllegalStateException("Opus 解码器建不起来")
                        pcm = ShortArray(5760)          // 一个包最长 120 毫秒
                    }
                    Info.AAC -> {
                        if (Aac.ready) own = Aac.decoderNew(rate, channels)
                        if (own == 0L) aac = systemAac()
                    }
                }
                track.play()
            } catch (e: Exception) {
                if (opus != 0L) {
                    Opus.decoderFree(opus)
                    opus = 0
                }
                if (own != 0L) {
                    Aac.decoderFree(own)
                    own = 0
                }
                try {
                    aac?.release()
                } catch (_: RuntimeException) {
                }
                track.release()
                throw IllegalStateException(e.message)
            }
        }

        private var prioSet = false

        fun sampleTime(nowNs: Long): Long = if (released) -1L else (audioClock?.sampleTime(nowNs) ?: -1L)

        private fun readHead(): Long {
            val raw = track.playbackHeadPosition.toLong() and 0xffffffffL
            if (raw < lastRawHead && lastRawHead - raw > 0x8000_0000L) {
                headWrap += 0x1_0000_0000L
            }
            lastRawHead = raw
            return headWrap + raw
        }

        private fun sampleHalLatency(head: Long, nowNs: Long) {
            val clock = audioClock ?: return
            val ts = audioTs ?: return
            if (!wide || ++tsCounter < 12) return
            tsCounter = 0
            val ok = try {
                track.getTimestamp(ts)
            } catch (_: RuntimeException) {
                false
            }
            if (!ok || ts.framePosition <= 0L) return
            val ageNs = nowNs - ts.nanoTime
            if (ageNs !in 0L..500_000_000L) return
            val deltaFrames = ((head and 0xffffffffL) - (ts.framePosition and 0xffffffffL)).toInt().toLong()
            val halFrames = deltaFrames - ageNs * speed / 1_000_000_000L
            clock.updateHalLatency(halFrames)
        }

        /** 写一包之前：该补静音就补，该微调速率就调。返回 true 表示实时语音积压过深、当前包应跳过输出以追回低延迟。 */
        private fun pace(now: Long): Boolean {
            if (!prioSet) {
                prioSet = true
                Process.setThreadPriority(if (talk) Process.THREAD_PRIORITY_URGENT_AUDIO else Process.THREAD_PRIORITY_AUDIO)
            }
            if (gapAt != 0L && now - gapAt >= 1000) caughtUp(now)
            val head = readHead()
            lastHead = head
            if (music) headAtNs = System.nanoTime()
            if (!wide && head > 0) {
                wide = true
                track.setBufferSizeInFrames(track.bufferCapacityInFrames)
            }
            if (music) sampleHalLatency(head, headAtNs)
            if (talk && wide && playout.shouldDrop(head)) {
                if (playout.trimmed <= 5 || playout.trimmed % 50 == 0) {
                    Logs.v { "无线语音缓冲积压，丢弃过期帧保持低延迟（累计 ${playout.trimmed} 次）" }
                }
                return true
            }
            val left = playout.written - head
            var pad = playout.before(head, track.underrunCount)
            if (pad > 0) join?.gap(silence = true)
            var tell = false
            if (playout.gaps != reported) {
                reported = playout.gaps
                // 头几次每次都记，之后每 50 次记一次，免得网络很差时刷屏
                tell = reported <= 5 || reported % 50 == 0
                if (tell) {
                    val how = "（$name，打开后 ${now - openedAt} 毫秒，这一路第 $reported 次）：" + arrivals.describe((left * 1000 / rate).toInt())
                    if (arrivals.paused) Logs.core("手机停了一下才接着发声音$how") else Logs.warn("声音断了一下$how")
                }
            }
            while (pad > 0) {
                val n = minOf(pad * frameBytes, silence.size)
                if (!feed.push(n, frameBytes) { track.write(silence, it, n - it, AudioTrack.WRITE_NON_BLOCKING) }) break
                pad -= n / frameBytes
            }
            if (tell && !arrivals.paused) {
                gapAt = now
                gapWritten = playout.written
            }
            if (playout.speed != speed) {
                speed = playout.speed
                track.playbackRate = speed
                Logs.v { "手机和车机的时钟有偏差，播放速率调到 $speed Hz" }
            }
            return false
        }

        /** 断声过了一秒：比这段时间多到的，就是晚到后一下子补来的。 */
        private fun caughtUp(now: Long) {
            val ms = now - gapAt
            gapAt = 0
            if (ms > 2000) return           // 之后手机自己停了，量不准
            Logs.core("断声后 $ms 毫秒里（$name）多补到 ${(playout.written - gapWritten) * 1000 / rate - ms} 毫秒的声音")
        }

        fun write(buf: ByteArray, off: Int, len: Int) {
            synchronized(writeLock) {
                if (released || off < 12 || len <= 0 || off > buf.size - len) return
                if (codec == Info.PCM && len % frameBytes != 0) return
                val now = SystemClock.uptimeMillis()
                arrivals.packet(buf, off - 12, now)
                if (audioClock != null && arrivals.phone < 0) pendingRestart = true
                if (arrivals.lost > 0 || arrivals.phone < 0 || arrivals.paused) join?.gap()
                mic?.heard()
                val drop = pace(now)
                val writtenBefore = playout.written
                var decodedFrames = 0
                when (codec) {
                    Info.PCM -> {
                        if (!drop) {
                            decodedFrames = len / frameBytes
                            // 手机发的是高位在前，系统要低位在前：原地对调
                            var i = off
                            val end = off + len
                            while (i < end) {
                                val t = buf[i]
                                buf[i] = buf[i + 1]
                                buf[i + 1] = t
                                i += 2
                            }
                            writePcm(buf, off, len)
                        }
                    }
                    Info.OPUS -> {
                        // 即使跳过写入也要先喂给解码器，保持 Opus 内部预测状态连续
                        val p = pcm!!
                        val n = if (opus != 0L) Opus.decode(opus, buf, off, len, p) else 0
                        if (!drop && n > 0) {
                            decodedFrames = n
                            feed.push(n, 1) { track.write(p, it, n - it, AudioTrack.WRITE_NON_BLOCKING) }
                        }
                    }
                    else -> decodedFrames = decodeAac(buf, off, len)
                }
                val writtenNow = playout.written
                val wroteFrames = (writtenNow - writtenBefore).toInt()
                val clock = audioClock
                if (clock != null && wroteFrames > 0 && decodedFrames > 0) {
                    // 等解码器或音轨腾出空间时播放头仍在走。慢路径重读，正常包复用 pace 采样的时刻。
                    if (System.nanoTime() - headAtNs >= 5_000_000L) {
                        lastHead = readHead()
                        headAtNs = System.nanoTime()
                    }
                    val isAac = codec == Info.AAC
                    val restarted = !isAac && pendingRestart
                    if (restarted) pendingRestart = false
                    clock.onWritten(
                        if (isAac) aacLastRtp else arrivals.rtpTime,
                        if (isAac) AAC_FRAME_SAMPLES else decodedFrames,
                        wroteFrames, aacPendingFrames, writtenNow, lastHead, speed, headAtNs,
                        restarted = restarted, decodedFrames = decodedFrames,
                    )
                }
                arrivals.done(SystemClock.uptimeMillis())
            }
        }

        private fun writePcm(buf: ByteArray, off: Int, len: Int) {
            if (len <= 0 || len % frameBytes != 0) {
                join?.gap()
                return
            }
            join?.apply(buf, off, len)
            if (!feed.push(len, frameBytes) { track.write(buf, off + it, len - it, AudioTrack.WRITE_NON_BLOCKING) }) {
                join?.gap(silence = true)
            }
        }

        private fun systemAac(): MediaCodec {
            val channels = frameBytes / 2
            val f = MediaFormat.createAudioFormat("audio/mp4a-latm", rate, channels)
            // 系统的 AAC 解码器默认会按码流里的指示压缩动态、抬升小声：都关掉，解出来是什么就放什么
            f.setInteger(MediaFormat.KEY_AAC_DRC_HEAVY_COMPRESSION, 0)
            f.setInteger(MediaFormat.KEY_AAC_DRC_ATTENUATION_FACTOR, 0)
            f.setInteger(MediaFormat.KEY_AAC_DRC_BOOST_FACTOR, 0)
            // 解码参数两个字节：AAC-LC、采样率的序号（48000 是 3，44100 是 4）、声道数
            val index = if (rate == 48000) 3 else 4
            f.setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf((0x10 or (index shr 1)).toByte(), ((index and 1 shl 7) or (channels shl 3)).toByte())))
            val c = MediaCodec.createDecoderByType("audio/mp4a-latm")
            try {
                c.configure(f, null, null, 0)
                c.start()
                return c
            } catch (e: Exception) {
                c.release()
                throw e
            }
        }

        /** 系统解码器可能只吐出旧包却没收下新包。进度以最后成功入队的时间戳为准。 */
        private fun queuedAac() {
            aacLastRtp = arrivals.rtpTime
            aacPendingFrames += AAC_FRAME_SAMPLES
            val restarted = pendingRestart
            pendingRestart = false
            audioClock?.onPriming(aacLastRtp, restarted = restarted)
        }

        /** 返回此次实际解出的 PCM 帧数，含本包入队之前取出的积压帧。 */
        private fun decodeAac(buf: ByteArray, off: Int, len: Int): Int {
            if (own != 0L) {
                val p = aacPcm!!
                val n = Aac.decode(own, buf, off, len, p)
                if (n >= 0) {
                    queuedAac()
                    val decoded = n / frameBytes
                    aacPendingFrames = (aacPendingFrames - decoded).coerceIn(0, AAC_FRAME_SAMPLES * 4)
                    if (n > 0) writePcm(p, 0, n)
                    return decoded
                }
                join?.gap()
                if (n != -2) return 0
                // 解出来的不是说好的采样率、声道数：这个库不用了，这一路改走系统的解码器
                Logs.warn("自带的 AAC 解码库解出来的格式不对，改用系统的解码器")
                Aac.decoderFree(own)
                own = 0
                aacPendingFrames = 0
                aac = try {
                    systemAac()
                } catch (e: Exception) {
                    Logs.warn("系统 AAC 解码器初始化失败：$e")
                    null
                }
            }
            val c = aac ?: return 0
            var decodedFrames = 0
            try {
                var i = c.dequeueInputBuffer(0)
                if (i < 0) {
                    // 切换应用后音频可能成批到达。先释放积压的输出，再等输入槽。
                    decodedFrames += drainAac(c, 0)
                    i = c.dequeueInputBuffer(10000)
                }
                if (i >= 0) {
                    val b = c.getInputBuffer(i)
                    if (b != null && b.capacity() >= len) {
                        b.clear()
                        b.put(buf, off, len)
                        c.queueInputBuffer(i, 0, len, 0, 0)
                        queuedAac()
                    } else {
                        c.queueInputBuffer(i, 0, 0, 0, 0)
                        join?.gap()
                    }
                } else join?.gap()
                decodedFrames += drainAac(c, 5000)
            } catch (e: IllegalStateException) {
                join?.gap()
            }
            aacPendingFrames = (aacPendingFrames - decodedFrames).coerceIn(0, AAC_FRAME_SAMPLES * 8)
            return decodedFrames
        }

        private fun drainAac(c: MediaCodec, waitUs: Long): Int {
            var wait = waitUs
            var totalFrames = 0
            while (true) {
                val o = c.dequeueOutputBuffer(info, wait)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || o == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue
                if (o < 0) return totalFrames
                try {
                    val out = c.getOutputBuffer(o)
                    if (out != null && info.size > 0 && info.size % frameBytes == 0) {
                        totalFrames += info.size / frameBytes
                        out.limit(info.offset + info.size)
                        out.position(info.offset)
                        // 系统缓冲可能只读，复用与本地解码器相同的 PCM 缓冲。
                        val p = aacPcm!!
                        while (out.hasRemaining()) {
                            val n = minOf(p.size, out.remaining())
                            out.get(p, 0, n)
                            writePcm(p, 0, n)
                        }
                    } else if (info.size > 0) join?.gap()
                } finally {
                    c.releaseOutputBuffer(o, false)
                }
                wait = 0
            }
        }

        fun release() {
            released = true
            mic?.quit()
            synchronized(writeLock) {
                if (gapAt != 0L) caughtUp(SystemClock.uptimeMillis())
                try {
                    aac?.release()
                } catch (_: RuntimeException) {
                }
                aac = null
                if (opus != 0L) Opus.decoderFree(opus)
                opus = 0
                if (own != 0L) Aac.decoderFree(own)
                own = 0
                try {
                    track.release()
                } catch (_: RuntimeException) {
                }
            }
        }
    }
}

/**
 * 一路音频的麦克风上行：录音、按这一路的格式编码、交给投屏发出去。自己一个线程，这一路关了就退出。
 * 手机的声音到了、车机的麦克风也归我们了再开始录；半秒还没等齐也开始（通话、Siri 一开始手机那头可能没有声音）。
 */
class Mic(private val air: AirPlay, private val id: Int, private val format: Int, private val frames: Int) : Thread("mic") {
    @Volatile
    private var heard = false

    private var granted = false

    @Volatile
    private var quit = false

    @Volatile
    private var activeRec: AudioRecord? = null

    /** 这一路的第一包声音到了。每包都会调，所以只在第一次做事。 */
    fun heard() {
        if (heard) return
        synchronized(this) {
            heard = true
            (this as Object).notifyAll()
        }
    }

    /** 车机把麦克风给我们了（[Route] 要来的）。 */
    fun granted() {
        synchronized(this) {
            granted = true
            (this as Object).notifyAll()
        }
    }

    fun quit() {
        val r: AudioRecord?
        synchronized(this) {
            quit = true
            r = activeRec
            (this as Object).notifyAll()
        }
        // 主动 stop 打断阻塞中的 AudioRecord.read()，避免车机音频驱动异常时录音线程永久挂起
        runCatching { r?.stop() }
    }

    override fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        synchronized(this) {
            // 必须覆盖 Route.SETTLE (300ms) 的音源切换与麦克风令牌授予时间；一旦拿到令牌，拨出/Siri 无下行声音时最多再等 150ms 即开录
            val grantEnd = SystemClock.uptimeMillis() + 550L
            var heardEnd = 0L
            while (!quit) {
                val now = SystemClock.uptimeMillis()
                if (granted) {
                    if (heard) break
                    if (heardEnd == 0L) heardEnd = now + 150L
                    val left = heardEnd - now
                    if (left <= 0L) break
                    (this as Object).wait(left)
                } else {
                    val left = grantEnd - now
                    if (left <= 0L) break
                    (this as Object).wait(left)
                }
            }
            if (!granted && !quit) Logs.warn("车机还没把麦克风给我们，先录着")
        }
        if (quit) return
        val opus = Info.codec(format) == Info.OPUS
        val clock = Info.rate(format)
        // Opus 固定按 48000 录、20 毫秒一包；PCM 按这一路的采样率录
        val rate = if (opus) 48000 else clock
        val samples = if (opus) 960 else pcmSamples(rate, frames)
        val step = if (opus) clock / 50 else samples
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) {
            Logs.warn("麦克风不支持该采样率（$rate Hz）")
            return
        }
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, samples * 4))
        } catch (e: RuntimeException) {
            null
        }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            rec?.release()
            Logs.warn("麦克风打不开（$rate Hz）")
            return
        }
        synchronized(this) {
            if (quit) {
                rec.release()
                return
            }
            activeRec = rec
        }
        // 位率跟着时钟走：16 / 24 / 48 kHz 对应每秒 48 / 64 / 96 千位
        val enc = if (opus) Opus.encoderNew(48000, if (clock == 16000) 48000 else if (clock == 24000) 64000 else 96000) else 0L
        val pcm = ShortArray(samples)
        val out = ByteArray(maxOf(1400, samples * 2))
        try {
            if (opus && enc == 0L) {
                Logs.warn("Opus 编码器建不起来")
                return
            }
            rec.startRecording()
            Logs.v { "麦克风开：$rate Hz，每包 $samples 个采样" }
            while (!quit) {
                var got = 0
                while (got < samples && !quit) {
                    val n = rec.read(pcm, got, samples - got)
                    if (n <= 0) return
                    got += n
                }
                if (quit) return
                val len = if (opus) Opus.encode(enc, pcm, samples, out, 0, out.size) else bigEndian(pcm, samples, out)
                if (len <= 0) continue
                if (!air.micSend(id, out, 0, len, step)) return
            }
        } catch (e: Exception) {
            if (!quit) Logs.warn("麦克风线程异常退出：${e.message}")
        } finally {
            synchronized(this) { activeRec = null }
            runCatching { rec.stop() }
            runCatching { rec.release() }
            if (enc != 0L) Opus.encoderFree(enc)
        }
    }

    companion object {
        /**
         * PCM 一包放多少个采样：手机要求了就照它的；没要求就取 20、10、5 毫秒里最长的、
         * 加密后整包不超过 1452 字节的那个（包头 12、校验 16、nonce 8，剩 1416 字节放声音）。
         */
        fun pcmSamples(rate: Int, frames: Int): Int {
            if (frames in 1..708) return frames
            var n = rate / 50
            while (n * 2 > 1416 && n > rate / 200) n /= 2
            return n
        }

        /** 采样写成高位在前的字节，返回字节数。 */
        fun bigEndian(pcm: ShortArray, samples: Int, out: ByteArray): Int {
            for (i in 0 until samples) {
                val v = pcm[i].toInt()
                out[i * 2] = (v shr 8).toByte()
                out[i * 2 + 1] = v.toByte()
            }
            return samples * 2
        }
    }
}
