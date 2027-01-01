package com.camry.play

import java.io.File

/** 脚本从标准输入读，避免 Windows 命令行吃掉双引号。所有替身、文件都相对于临时目录。 */
internal fun runTestShell(dir: File, script: String): Int {
    val process = ProcessBuilder("sh", "-s").directory(dir)
        .redirectError(ProcessBuilder.Redirect.INHERIT)
        .redirectOutput(ProcessBuilder.Redirect.INHERIT)
        .start()
    process.outputStream.bufferedWriter().use { it.write(script); it.newLine() }
    return process.waitFor()
}
