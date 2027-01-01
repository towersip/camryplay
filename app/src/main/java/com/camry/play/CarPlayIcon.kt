package com.camry.play

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.CRC32

/** 仅在投屏后台线程调用。缓存被系统回收、写到一半或版本变化时，重新从矢量资源生成。 */
internal fun cachedIcon(file: File, version: Int, render: () -> ByteArray?): ByteArray? {
    if (file.isFile) try {
        DataInputStream(file.inputStream().buffered()).use { input ->
            if (input.readInt() == version) {
                val size = input.readInt()
                if (size in 1..192 * 192 * 5) {
                    val png = ByteArray(size)
                    input.readFully(png)
                    if (input.readLong() == CRC32().apply { update(png) }.value) return png
                }
            }
        }
    } catch (_: IOException) {
        // 缓存失效，继续渲染。
    }
    val png = render() ?: return null
    try {
        DataOutputStream(file.outputStream().buffered()).use { out ->
            out.writeInt(version)
            out.writeInt(png.size)
            out.write(png)
            out.writeLong(CRC32().apply { update(png) }.value)
        }
    } catch (_: IOException) {
        // 即使没有空间缓存，这次仍能给手机图标。
    }
    return png
}
