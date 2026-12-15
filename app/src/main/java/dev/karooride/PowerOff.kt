package dev.karooride

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

/**
 * Switches the Karoo off. The rule ([dueIn]): asleep, not on the cable and no ride open: the sync that goes with the
 * sleep, then off. A ride nobody ended keeps it asleep, to wake when the bike moves, until it is over (two hours).
 *
 * It has to be off, because this device never suspends: asleep it draws 60 to 70 mA. An app may not shut Android down
 * itself. Qualcomm's PowerOffAlarm, a system app on the device that may (android.permission.SHUTDOWN), does it for an
 * app that holds [PERMISSION], which can be granted like any runtime permission. Its shutdown activity starts only
 * while its app is on the screen (otherwise Android logs "Abort background activity starts"), so its own page is
 * opened first. Nothing of Hammerhead's is involved, neither its power dialog nor its idle timer.
 */
object PowerOff {
    const val PERMISSION = "org.codeaurora.permission.POWER_OFF_ALARM"
    private const val APP = "com.qualcomm.qti.poweroffalarm"
    /** From going to sleep to switching off: the sync starts at once and is waited for, however long it takes. */
    const val AFTER_SLEEP_MS = 60_000L
    const val SCREEN_MS = 1_500L
    const val PAGE_MS = 2_000L
    /** Android is down well within this. If we still run then, it did not work. */
    const val GIVE_UP_MS = 45_000L
    const val AGAIN_MS = 10 * 60_000L
    const val TRIES = 3

    fun allowed(ctx: Context) = ctx.checkSelfPermission(PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** Milliseconds until a Karoo that has just gone to sleep is to be off; null: not at all. [lastMovingAt] 0: no ride open. */
    fun dueIn(now: Long, charging: Boolean, lastMovingAt: Long, rideOverMs: Long): Long? = when {
        charging -> null
        lastMovingAt != 0L && now - lastMovingAt < rideOverMs -> lastMovingAt + rideOverMs - now + AFTER_SLEEP_MS
        else -> AFTER_SLEEP_MS
    }

    /**
     * PowerOffAlarm's page, then the request. [still] is asked before each: somebody may have touched the Karoo. Screen
     * on; main thread.
     */
    fun now(ctx: Context, still: () -> Boolean) {
        val main = Handler(Looper.getMainLooper())
        main.postDelayed({ if (still()) {
            ctx.startActivity(Intent("org.codeaurora.poweroffalarm.action.POWER_OFF_ALARM_DIALOG").setPackage(APP).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            main.postDelayed({ if (still()) ctx.sendBroadcast(Intent("org.codeaurora.poweroffalarm.action.ALARM_POWER_OFF").setComponent(ComponentName(APP, "$APP.PowerOffAlarmDialog\$ShutDownReceiver"))) }, PAGE_MS)
        } }, SCREEN_MS)
    }
}
