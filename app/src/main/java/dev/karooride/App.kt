package dev.karooride

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Recorder.open(java.io.File(getExternalFilesDir(null), "rides"))   // first, so nothing that follows goes unlogged
        // A crash must cost seconds, not the ride: write it down, schedule a relaunch, then die.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                Recorder.rec("crash ${e.stackTraceToString().replace("\n", " | ").take(3000)}"); Recorder.flush()
                val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
                (getSystemService(Context.ALARM_SERVICE) as AlarmManager).set(AlarmManager.RTC, System.currentTimeMillis() + 1500, pi)
            } catch (x: Throwable) {}
            previous?.uncaughtException(thread, e)
        }
    }
}
