package dev.karooride

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Where the sun is. The Astronomical Almanac's low-precision formulas: good to about 0.01° for decades around 2000. */
object Sun {
    /**
     * Height of the sun's centre above the level horizon at [lat], [lon] (degrees, east positive) at [utcMs] (Unix
     * time), in degrees; negative when it is below. Geometric: no refraction, no hills. The almanac's "sunset" is this
     * at −0.83°.
     */
    fun elevationDeg(utcMs: Long, lat: Double, lon: Double): Double {
        val d = utcMs / 86_400_000.0 - 10957.5                                   // days since 2000-01-01 12:00 UTC
        val g = Math.toRadians((357.529 + 0.98560028 * d).mod(360.0))            // mean anomaly
        val q = (280.459 + 0.98564736 * d).mod(360.0)                            // mean longitude
        val l = Math.toRadians(q + 1.915 * sin(g) + 0.020 * sin(2 * g))          // ecliptic longitude
        val e = Math.toRadians(23.439 - 0.00000036 * d)                          // tilt of the Earth's axis
        val rightAscension = atan2(cos(e) * sin(l), cos(l))
        val declination = asin(sin(e) * sin(l))
        val greenwichSiderealH = (18.697374558 + 24.06570982441908 * d).mod(24.0)
        val hourAngle = Math.toRadians(greenwichSiderealH * 15 + lon) - rightAscension
        val la = Math.toRadians(lat)
        return Math.toDegrees(asin(sin(la) * sin(declination) + cos(la) * cos(declination) * cos(hourAngle)))
    }
}

/**
 * Day or night, from the sun's elevation. Night begins once the sun is [NIGHT_BELOW_DEG] under the horizon (at middle
 * latitudes some minutes after sunset: the light is going and car headlights are coming on) and ends when it is
 * back above [DAY_ABOVE_DEG] (about a minute before sunrise). Between the two nothing changes, so it switches once at
 * dusk and once at dawn, however the position it is computed for wanders.
 */
class DayNight {
    companion object {
        const val NIGHT_BELOW_DEG = -2.0
        const val DAY_ABOVE_DEG = -1.0
    }
    /** null until the first [update]. */
    var night: Boolean? = null; private set

    fun update(elevationDeg: Double): Boolean {
        val now = when (night) {
            null -> elevationDeg < (NIGHT_BELOW_DEG + DAY_ABOVE_DEG) / 2          // started in the gap: whichever side is nearer
            true -> elevationDeg <= DAY_ABOVE_DEG
            false -> elevationDeg < NIGHT_BELOW_DEG
        }
        night = now
        return now
    }
}
