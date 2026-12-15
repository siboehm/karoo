package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Setup.kt as it stands makes sense (`./dev install` runs this first), and what a setup with little in it means. */
class SetupTest {
    @Test fun setupKtMakesSense() = assertEquals("Setup.kt:", emptyList<String>(), MY_SETUP.problems())

    private fun address(n: Int) = "02:00:00:00:00:0$n"

    @Test fun placeholdersAreNotSensors() {
        assertNull(realAddress("AA:BB:CC:00:00:01")); assertNull(realAddress(null)); assertNull(realAddress(" "))
        assertEquals("02:00:00:00:00:0A", realAddress("02:00:00:00:00:0a"))
        val s = RideSetup(listOf(Bike("A")), heartStrap = Known("AA:BB:CC:00:00:01", "strap"), powerMeters = listOf(Known("AA:BB:CC:00:00:02", "pedals", "A")), radar = Known("AA:BB:CC:00:00:04", "radar"),
            axs = Known("AA:BB:CC:00:00:05", "axs"), di2 = Di2Setup("AA:BB:CC:00:00:06"), trainer = TrainerSetup(0))
        assertNull(s.heartStrap); assertNull(s.radar); assertNull(s.axs); assertNull(s.di2); assertNull(s.trainer); assertTrue(s.powerMeters.isEmpty())
        assertEquals(emptyList<String>(), s.problems())
    }

    @Test fun nothingSetMeansNothingIsLookedFor() {
        val s = RideSetup()
        assertFalse(s.wantsAxs(null)); assertFalse(s.wantsDi2(null))
        // Number 0 would be a wildcard: an ANT+ channel for it would take whatever is nearest.
        for (over in PedalRadio.values()) for (settled in listOf(true, false)) assertEquals(emptySet<Int>(), s.powerChannels(null, settled, over))
        setup = s
        try { assertTrue(Role.values().all { it.devices.isEmpty() }); assertEquals(0, LightNet.DEVICE); assertEquals(0, Trainer.NUMBER) } finally { useTestSetup() }
    }

    @Test fun oneBikeNeedsNoNames() {
        val s = RideSetup(listOf(Bike("Mine", Drivetrain.AXS)), powerMeters = listOf(Known(null, "pedals", ant = 123)), axs = Known(null, "axs", ant = 9), trainer = TrainerSetup(7))
        assertEquals("Mine", s.onlyBike); assertEquals("Mine", s.powerMeters.single().bike); assertEquals("Mine", s.trainerBike)
        assertEquals(setOf(123), s.powerChannels("Mine", true, PedalRadio.ANT)); assertTrue(s.wantsAxs("Mine")); assertEquals(Drivetrain.AXS, s.gears("Mine"))
        assertEquals(emptyList<String>(), s.problems())
    }

    @Test fun mistakesAreNamed() {
        fun wrong(s: RideSetup, word: String) = assertTrue("${s.problems()}", s.problems().single().contains(word))
        val two = listOf(Bike("A"), Bike("B"))
        wrong(RideSetup(two, powerMeters = listOf(Known(address(2), "pedals", "C"))), "not in the list")
        wrong(RideSetup(two, powerMeters = listOf(Known(address(2), "pedals"))), "which one")
        wrong(RideSetup(two, heartStrap = Known("12345", "strap")), "Bluetooth address")
        wrong(RideSetup(two, radarLightAnt = 70_000), "ANT+")
        wrong(RideSetup(two, hrUpper = intArrayOf(160, 145, 120, 175)), "rising"); wrong(RideSetup(two, ftp = 30), "FTP")
    }

    @Test fun findingSensorsListsWhatIsRecognisedFirst() {
        val out = FindSensors.lines(listOf(Triple(address(9), -40, "" to ""), Triple(address(8), -50, "" to "Headphones"), Triple(address(1), -70, "heart rate" to "Strap")), mapOf((12345 to 11) to -60, (17 to 120) to 0))
        assertEquals(listOf("ble  ${address(1)}  rssi -70  heart rate  \"Strap\"", "ble  ${address(8)}  rssi -50  ?  \"Headphones\"", "ble  and 1 without a name or a known service", "ant  12345  bicycle power  rssi -60", "ant  17  heart rate"), out)
        assertTrue("phoneservice" in FindSensors.lines(emptyList(), emptyMap()).single())
    }
}
