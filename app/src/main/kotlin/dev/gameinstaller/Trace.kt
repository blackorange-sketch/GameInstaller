package dev.gameinstaller

import java.io.File

/** Хлібні крихти аналізу: пишуться у файл одразу, щоб після краху було видно останній крок. */
object Trace {
    @Volatile var file: File? = null
    fun reset() { try { file?.writeText("") } catch (_: Throwable) { } }
    fun t(msg: String) {
        try {
            val rt = Runtime.getRuntime()
            file?.appendText("${(rt.totalMemory() - rt.freeMemory()) shr 20}/${rt.maxMemory() shr 20} МБ | $msg\n")
        } catch (_: Throwable) { }
    }
}
