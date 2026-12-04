package dev.gameinstaller

import android.app.Application
import java.io.File

/** Записує причину краху у файл, щоб застосунок показав її після наступного запуску. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Trace.file = File(filesDir, "trace.txt")
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                File(filesDir, "crash.txt").writeText("Потік ${t.name}\n" + android.util.Log.getStackTraceString(e))
            } catch (_: Throwable) { }
            prev?.uncaughtException(t, e)
        }
    }
}
