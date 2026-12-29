package id.wahyu.huaweishutter

import android.app.Application
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/** Mencatat crash ke file agar penyebabnya bisa dibaca saat aplikasi dibuka lagi. */
class CrashApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val sw = StringWriter()
                error.printStackTrace(PrintWriter(sw))
                File(filesDir, CRASH_FILE).writeText(sw.toString())
            } catch (_: Exception) {
            }
            previous?.uncaughtException(thread, error)
        }
    }

    companion object {
        const val CRASH_FILE = "crash.txt"
    }
}
