package dev.karooride

import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * When [Di2Ble] scans, against Robolectric's Bluetooth. (Another SDK level than the other tests: [Di2Ble] is one
 * object for the life of the process, and Robolectric keeps one process's worth of objects per SDK level, so what
 * [BleLeakTest] leaves in it does not reach here, nor the other way.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Di2BleScanTest {
    init { useTestSetup() }

    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()
    private val adapter get() = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    /**
     * The Karoo is switched on eight minutes before the ride: the five minutes of searching in earnest are over, and the
     * derailleur, which only advertises once a lever has woken it, is listened for 20 s in every five minutes. The search
     * has to begin again with the ride (ten seconds of movement), as [Sensors] does, or the first shift goes unheard for
     * up to five minutes.
     */
    @Test fun theDerailleurIsSearchedForInEarnestWhenTheRideBegins() {
        ctx.getSharedPreferences("ride", Context.MODE_PRIVATE).edit().putString("di2ble.mode", "RIDE").commit()
        shadowOf(adapter).setEnabled(true)
        Recorder.open(File(ctx.cacheDir, "rides"))
        Di2Ble.start(ctx)
        val scanner = shadowOf(adapter.bluetoothLeScanner)
        var now = 1_705_000_000_000L
        fun seconds(n: Int, still: Boolean): Int { var scanning = 0; repeat(n) { now += 1000; Di2Ble.tick(now, still, null); if (scanner.activeScans.isNotEmpty()) scanning++ }; return scanning }
        assertEquals("standing: five minutes without pause", 300, seconds(300, still = true))
        assertTrue("then 20 s in every five minutes", seconds(180, still = true) == 0)
        // Rolling. Ten seconds of movement: the ride begins (RideService: `radar link connect`).
        seconds(10, still = false)
        Di2Ble.rideBegins(now)
        assertTrue("listening for the first shift's advertisement", seconds(60, still = false) >= 58)
        // And it is not for ever: five minutes, then the slow cadence again.
        assertTrue(seconds(600, still = false) in 240..300)
        Di2Ble.stop()
    }
}
