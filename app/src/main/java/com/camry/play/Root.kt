package com.camry.play

import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.RemoteException

/**
 * 原厂的 root 通道。车机上有一个以 root 运行的原厂服务，它的一个接口会把收到的一行命令交给 sh 执行。
 * 我们不带 su，也不留自己的 root 进程：要 root 的事各发一条命令。
 *
 * - 命令都是代码里写死的，不拼接外面来的字符串（路径、名字、网络上收到的东西）。
 * - 调用会一直等到命令结束才返回，所以只发很快就结束的命令；要一直跑的程序让它自己转到后台。
 * - 只知道成没成功（退出码是不是 0），拿不到命令的输出。要结果的话让命令自己用退出码表达。
 * - 会等，不要在主线程调。
 */
internal object Root {
    private const val SERVICE = "pioneer.pfilesdoperator"
    private const val SYSTEM_CALL = 14
    private const val DIAG = "jp.pioneer.ceam.widget.Diag.IDiagProxy"

    private val checkServiceMethod by lazy {
        try {
            Class.forName("android.os.ServiceManager").getMethod("checkService", String::class.java)
        } catch (_: Exception) {
            null
        }
    }

    @Volatile
    private var cachedService: IBinder? = null

    private fun lookupService(): IBinder? {
        val cur = cachedService
        if (cur != null && cur.isBinderAlive) return cur
        val fresh = try {
            checkServiceMethod?.invoke(null, SERVICE) as? IBinder
        } catch (_: Exception) {
            null
        }
        cachedService = fresh
        return fresh
    }

    /** 执行一条命令。返回 null 是执行了而且退出码是 0，否则是原因。 */
    fun run(cmd: String): String? {
        val service = lookupService() ?: return "找不到原厂服务"
        val res = run(service, cmd)
        if (res == "原厂服务断了") {
            cachedService = null
            val retry = lookupService() ?: return res
            return run(retry, cmd)
        }
        return res
    }

    /**
     * 请求的格式是这个服务自己定的，没有接口名：调用方的进程号、命令的字节数（算上结尾的 0）、
     * 要回多少字节的数据（不要），然后是命令本身，补 0 到 4 的整数倍。回一个数：0 是成功。
     */
    fun run(service: IBinder, cmd: String): String? {
        val bytes = cmd.toByteArray()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInt(Process.myPid())
            data.writeInt(bytes.size + 1)
            data.writeInt(0)
            var i = 0
            while (i <= bytes.size) {
                var word = 0
                for (k in 0 until 4) if (i + k < bytes.size) word = word or (bytes[i + k].toInt() and 0xff shl 8 * k)
                data.writeInt(word)
                i += 4
            }
            return when {
                !service.transact(SYSTEM_CALL, data, reply, 0) -> "原厂服务不认这个调用"
                reply.dataAvail() < 4 -> "原厂服务没有回结果"
                reply.readInt() != 0 -> "命令没有成功"
                else -> null
            }
        } catch (e: RemoteException) {
            return "原厂服务断了"
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /**
     * 把车机的 USB 口切到 adb。跑的是系统里原厂的脚本，原厂调试菜单里「打开」做的就是它。
     * 不先切回平时的用法再切过来：那一下车机会把电脑当成 U 盘口上的设备，弹「不支持 hub」。
     * 重启后口子会回到平时的用法（接 U 盘、手机），要 adb 得再点一次。要一秒多。
     */
    fun adb(): String? = run("sh /system/bin/role_to_adb.sh")

    /**
     * 重启车机，请原厂的诊断服务来做（它的 reqReboot，25 号）：先走先锋自己的关机流程，存完盘再重启。
     * 不用安卓的 `svc power reboot`：台架上试过，能重启，但途中花屏。
     * 服务收下了会回「没有异常、true」；`service` 命令自己不管成没成都退出 0，所以看它印出来的回答。
     * 投屏时改过、重启也还在的蓝牙设定，[Undo] 里有记录，下次启动会还原。
     */
    fun reboot(): String? = run("service call $DIAG 25 s16 $DIAG | grep -q '(00000000 00000001 '")

    /**
     * 调试页用：通道是不是真的能用。发两条命令：一条确认执行它的是 root，
     * 一条故意失败的确认失败我们看得出来（看不出来的话，后面每一步成没成功都是瞎的）。
     */
    fun check(): String {
        run("test \"$(id -u)\" = 0")?.let { return "-$it" }
        return if (run("false") == null) "-分不出命令成没成功" else "+可用，命令以 root 执行"
    }
}
