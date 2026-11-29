package app.stilodiag

import android.app.ActivityManager
import android.app.Application
import android.os.Build
import app.stilodiag.data.AppLog
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

class VehicleApp : Application() {
    private val log by lazy { AppLog(File(filesDir, "diary")) }
    val controller by lazy { Controller(this, log) }

    override fun onCreate() {
        super.onCreate()
        Lang.set(getSharedPreferences("settings", MODE_PRIVATE).getString("language", "")!!)
        val marker = File(filesDir, "crashed")
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            log.error("- aplikacija se srušila (${thread.name})", e)
            runCatching { marker.createNewFile() }
            next?.uncaughtException(thread, e)
        }
        log.line(
            "===== Pokretanje: VehicleDiag ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.RELEASE}, " +
                "${Build.MANUFACTURER} ${Build.MODEL} ====="
        )
        logLastExit()
        if (marker.delete())
            controller.say(tr("Prošli put se aplikacija srušila. Razlog je u dnevniku, pošalji ga sa kartice Veza."))
    }

    /** Also covers what the handler above cannot see: the system killing the app, or the app freezing. */
    private fun logLastExit() {
        if (Build.VERSION.SDK_INT < 30) return
        runCatching {
            getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(packageName, 0, 1).firstOrNull()?.let {
                val at = LocalDateTime.ofInstant(Instant.ofEpochMilli(it.timestamp), ZoneId.systemDefault())
                log.line("Prošli kraj aplikacije: $at, razlog ${it.reason} ${it.description ?: ""}")
            }
        }
    }
}
