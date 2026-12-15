package dev.karooride

/**
 * One vehicle behind the rider, as reported by the radar. [id]: the radar's number for it, the same from scan to scan
 * for as long as it is followed (-1: not known). [lateralM]: how far to the side it is, negative to the left. The
 * pages use neither yet.
 */
data class Vehicle(val distanceM: Int, val closingKmh: Int, val id: Int = -1, val lateralM: Float = 0f)

/** Everything a ride page needs to draw one frame. */
data class RideState(
    val clock: String = "14:32",
    val tempC: Int = 17,
    val batteryPct: Int = 82,
    val power10s: Int = 247,
    val powerAvg: Int = 212,
    val powerNp: Int = 228,
    val ftp: Int = Zones.DEFAULT_FTP,
    val heartRate: Int = 152,
    val cadence: Int = 88,
    val speedKmh: Double = 34.6,
    val gradePct: Double = 2.1,
    val distanceKm: Double = 48.2,
    val ascentM: Int = 612,
    val descentM: Int = 538,
    val elapsedS: Int = 6127,
    val vehicles: List<Vehicle> = emptyList(),
    val altitudeM: Double = 412.0,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    /** Course over ground in degrees, or NaN while standing. */
    val headingDeg: Double = Double.NaN,
    val gpsAccuracyM: Double = 3.0,
    val hasFix: Boolean = true,
    val moving: Boolean = true,
    val sensors: List<SensorStatus> = emptyList(),
    /** Index into the loaded route's points of the rider's position, or -1 when off the route. */
    val routeIndex: Int = -1,
    val offRouteM: Int = 0,
    val logLines: Long = 0,
    /** A route that has just arrived and can be taken with one press ([RouteOffers]); null when none is on offer. */
    val offer: RouteOffer? = null,
    /** The next turn on the route: kind (see Route.Cue), the way it leads onto, metres until it. -1 = none. */
    val cueKind: String = "",
    val cueName: String = "",
    val cueDistM: Int = -1,
    /** Route point of that turn, for drawing the junction. */
    val cueIndex: Int = -1,
    /** Rear gear as reported over ANT+: index from 0, and how many there are. -1 / 0 = not known. */
    val gear: Int = -1,
    val gearCount: Int = 0,
    /** Front chainring of a 2× drivetrain (Di2): index from 0 = small ring, and how many. -1 / 0 = 1× or not known. */
    val gearFront: Int = -1,
    val gearFrontCount: Int = 0,
    /** Whether the derailleur is being listened for, heard, and has reported a gear ([GearLink]). */
    val gearLink: GearLink = GearLink.NONE,
    /** The workout being ridden, as of this second, or null: then the pages are the ordinary ride pages. */
    val workout: WorkoutSnap? = null,
    /**
     * On the trainer: the trainer is the power source and the bike is the trainer's ([Trainer.BIKE]). There is no GPS
     * ride then: no radar, no tail light, no turns, no pause by GPS; the ride clock runs while the cranks turn, and
     * the pages are the indoor ones. Decided by the hardware, never by a switch ([RideService.trainerTick]).
     */
    val indoor: Boolean = false,
    /** The trainer, once it has been heard since the app started; null before. */
    val trainer: TrainerSnap? = null,
) {
    private val gearNow get() = Gear(gear, gearCount, gearFront, gearFrontCount)
    /** Nothing easier left: biggest cog, and on a 2× the small ring as well. */
    val gearLowest get() = gearNow.lowest
    /** Nothing harder left: smallest cog, and on a 2× the big ring as well. */
    val gearHighest get() = gearNow.highest
    /** 2× only: the cassette has run out on this chainring but the other ring remains, so the next shift that way is a front shift. */
    val gearFrontShiftNext get() = gearNow.frontShiftNext
    /** At either end of the whole range: nothing left to shift to in one direction. */
    val gearAtEnd get() = gearLowest || gearHighest
}

/** One line of the Sensors page. */
/** [absent]: not linked and not expected: it was searched for at the start and never heard (a bike without a power meter). */
/** [lost]: it was linked on this ride, is wanted now and is not there (the radar: [Sensors.status]). */
data class SensorStatus(val role: String, val name: String, val connected: Boolean, val value: String, val batteryPct: Int?, val absent: Boolean = false, val lost: Boolean = false,
    /** A battery state that is a word, not a percentage (the pedals over ANT+: "ok", "low"); shown in the percentage's place. */
    val batteryWord: String? = null)

object Zones {
    /** The FTP from Setup.kt. Used until the server sends another. */
    val DEFAULT_FTP get() = setup.ftp
    /** The FTP in force: the one in the server's `settings.json` once that has arrived through the sync. */
    @Volatile var ftp = DEFAULT_FTP; private set

    /** Upper bound in watts of power zones 1..6: 55, 75, 90, 105, 120 and 150 % of FTP. Zone 7 is open-ended. */
    @Volatile var powerUpper = bounds(DEFAULT_FTP); private set
    private fun bounds(ftp: Int) = intArrayOf(55, 75, 90, 105, 120, 150).map { Math.round(ftp * it / 100f) }.toIntArray()

    /** Takes a new FTP if it is a plausible one (100-600 W); the zones follow. Returns whether it was taken. */
    fun setFtp(watts: Int): Boolean { if (watts !in 100..600) return false; ftp = watts; powerUpper = bounds(watts); return true }

    /** Upper bound in bpm of heart-rate zones 1..4. Zone 5 is open-ended. */
    val hrUpper get() = setup.hrUpper

    val powerNames = listOf("Recovery", "Endurance", "Tempo", "Threshold", "VO2", "Anaerobic", "Sprint")

    /** The zone bar is drawn from 0 W to this value. */
    val POWER_SCALE_MAX get() = Math.round(ftp * 1.68f)

    fun power(watts: Int): Int = powerUpper.indexOfFirst { watts <= it }.let { if (it < 0) 7 else it + 1 }
    fun heartRate(bpm: Int): Int = hrUpper.indexOfFirst { bpm <= it }.let { if (it < 0) 5 else it + 1 }
}

/** A closing speed at or above this turns the top bar and the lane's markers red instead of amber. */
const val FAST_CLOSING_KMH = 45

/** The radar lane shows vehicles out to this distance. */
const val RADAR_RANGE_M = 140

fun formatElapsed(seconds: Int): String = "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)

/** What the UI draws; written by RideService on the main thread once a second. */
object Live {
    val state = androidx.compose.runtime.mutableStateOf(RideEngine.ZERO)
    /**
     * Night: the sun is down where the rider is ([DayNight], from the clock and the last GPS fix; not the light
     * sensor, which goes dark indoors and flaps at a door). The pages take the dark palette and a dimmed screen from
     * it; anything else that should differ after dark (the tail light) can read it too.
     */
    val night = androidx.compose.runtime.mutableStateOf(false)
    /** On the trainer ([RideState.indoor]); for whatever is not drawn from a [RideState] (the tail light's and the radar's policy). */
    val indoor = androidx.compose.runtime.mutableStateOf(false)
    /** The bike in use as [Sensors.bike] names it (a name from Setup.kt), or null while no sensor tied to a bike has connected. */
    val bike = androidx.compose.runtime.mutableStateOf<String?>(null)
    /** Nothing has happened for a long while: sensors and GPS are off and the screen may switch itself off. */
    val asleep = androidx.compose.runtime.mutableStateOf(false)
    /** The screen's brightness from the light sensor ([Backlight]): RideService feeds it, MainActivity asks it. Main thread only. */
    val backlight = Backlight()
    /** The power bench is running ([PowerBench]): what the screen is to show and how bright; null otherwise. */
    val bench = androidx.compose.runtime.mutableStateOf<BenchView?>(null)
    /** Sounds off (the switch in the ride menu). Remembered across restarts. */
    val muted = androidx.compose.runtime.mutableStateOf(false)
    /** The radar speaks and has lost no car behind: only then is the lane green ([RoadWatch.unsure]). */
    val roadSure = androidx.compose.runtime.mutableStateOf(true)
    /** On the cable and taking power: a bolt beside the battery in the bar. */
    val charging = androidx.compose.runtime.mutableStateOf(false)
    /** Where the sync with the server stands ([Drop.flow]): routes and workouts coming, logs going. The ride menu's SYNC cell draws it. */
    val sync = androidx.compose.runtime.mutableStateOf(SyncView())
    /** The ride just ended by hand, while its screen is up ([RideSummary]); null otherwise. Main-thread state like the rest. */
    val summary = androidx.compose.runtime.mutableStateOf<RideSummary?>(null)
    /** Every route that can be chosen ([Routes.list]), unordered; the picker orders it from where the rider is. */
    val routes = androidx.compose.runtime.mutableStateOf<List<RouteInfo>>(emptyList())
    /** Id of the chosen route, "" for none. Only this route gives turn prompts and climb data. */
    val routeId = androidx.compose.runtime.mutableStateOf("")
    /** The planned workouts on the Karoo ([Workouts.list]), in the manifest's order (by date). */
    val workouts = androidx.compose.runtime.mutableStateOf<List<WorkoutInfo>>(emptyList())
    /** Id of the workout being ridden, "" for none. None runs unless it was chosen. */
    val workoutId = androidx.compose.runtime.mutableStateOf("")
}
