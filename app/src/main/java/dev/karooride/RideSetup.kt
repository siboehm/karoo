package dev.karooride

/** The radio a power meter is read over. */
enum class PedalRadio { ANT, BLE }

/** A bike by the name the rider gives it, and what shifts its gears. */
class Bike(val name: String, val gears: Drivetrain = Drivetrain.UNKNOWN)

class Place(val lat: Double, val lon: Double)

/**
 * A sensor of the rider's. [ble]: its Bluetooth address, null when there is none (or it is a placeholder). [ant]: its
 * ANT+ device number, 0 when not known. [bike]: the bike it is fitted to, null when it belongs to none or to all.
 */
class Known(address: String?, val name: String, val bike: String? = null, val ant: Int = 0) {
    val ble: String? = realAddress(address)
    /** What the app calls this sensor by: the Bluetooth address, or "ant/<number>" for one that has none. */
    val address: String = ble ?: "ant/$ant"
    /** There is something to look for. */
    val set get() = ble != null || ant != 0
}

/** An address as Android wants it (upper case), or null for none and for the placeholders of Setup.kt. */
fun realAddress(a: String?): String? = a?.trim()?.uppercase()?.takeUnless { it.isEmpty() || it.startsWith("AA:BB:CC:") }

class Di2Setup(address: String?, val bike: String? = null, val mode: Di2BleLogic.Mode = Di2BleLogic.Mode.STANDING,
               val buttons: Map<Int, String> = emptyMap()) {
    val ble: String? = realAddress(address)
}

class TrainerSetup(val ant: Int, val name: String = "Trainer", val bike: String? = null)

/** What Setup.kt fills in. Sensors that are not set are left out here, so that nothing else has to ask. */
class RideSetup(val bikes: List<Bike> = emptyList(), heartStrap: Known? = null, powerMeters: List<Known> = emptyList(), val powerOver: PedalRadio = PedalRadio.ANT,
                radar: Known? = null, val radarLightAnt: Int = 0, axs: Known? = null, di2: Di2Setup? = null, trainer: TrainerSetup? = null,
                val ftp: Int = 200, val hrUpper: IntArray = intArrayOf(120, 145, 160, 175), val home: Place? = null, val seaLevelM: Double = 0.0) {
    val heartStrap = heartStrap?.takeIf { it.ble != null }
    private val only = bikes.singleOrNull()?.name
    /** With one bike a power meter without a bike's name is that bike's. */
    val powerMeters = powerMeters.filter { it.set }.map { if (it.bike == null && only != null) Known(it.ble, it.name, only, it.ant) else it }
    val radar = radar?.takeIf { it.ble != null }
    val axs = axs?.takeIf { it.set }
    val di2 = di2?.takeIf { it.ble != null }
    val trainer = trainer?.takeIf { it.ant != 0 }

    /** The only bike, when there is one: then nothing has to be found out. */
    val onlyBike: String? get() = only
    /** The bike on the trainer. Without a name it is the only bike, or a bike of its own called "Trainer". */
    val trainerBike: String = trainer?.bike ?: onlyBike ?: "Trainer"
    fun gears(bike: String?): Drivetrain = bikes.firstOrNull { it.name == bike }?.gears ?: Drivetrain.UNKNOWN

    /** The SRAM derailleur is listened for on its own bike, and while the bike is not known; on no other, where its channel would only take radio time. */
    fun wantsAxs(bike: String?) = axs != null && axs.ant != 0 && (bike == null || axs.bike == null || bike == axs.bike)
    /** The same for the Di2. */
    fun wantsDi2(bike: String?) = di2 != null && (bike == null || di2.bike == null || bike == di2.bike)
    /** The ANT+ number of [bike]'s own power meter; 0 when it has none. */
    fun powerMeterAnt(bike: String?): Int = if (bike == null) 0 else powerMeters.firstOrNull { it.bike == bike }?.ant ?: 0
    /**
     * The power meters an ANT+ channel is open for. Over ANT+ they are heard nowhere else, so until the bike is settled
     * every known one has a channel (the one that is pedalled settles the bike), and then the settled bike's alone.
     * With [PedalRadio.BLE]: the settled bike's, as a second source.
     */
    fun powerChannels(bike: String?, settled: Boolean, over: PedalRadio): Set<Int> =
        if (settled) setOfNotNull(powerMeterAnt(bike).takeIf { it != 0 })
        else if (over == PedalRadio.ANT) powerMeters.map { it.ant }.filter { it != 0 }.toSet() else emptySet()

    /** What is wrong with what was filled in, in words; `./dev install` refuses while there is something (SetupTest). */
    fun problems(): List<String> {
        val out = ArrayList<String>()
        val names = bikes.map { it.name }
        if (names.toSet().size != names.size) out += "two bikes have the same name"
        fun bike(what: String, b: String?) { if (b != null && b !in names) out += "$what is on \"$b\", which is not in the list of bikes" }
        for (p in powerMeters) { bike(p.name, p.bike); if (p.bike == null && bikes.size > 1) out += "${p.name}: with more than one bike, say which one it is on" }
        bike("the AXS derailleur", axs?.bike); bike("the Di2 derailleur", di2?.bike); bike("the trainer", trainer?.bike)
        if (powerMeters.mapNotNull { it.bike }.let { it.size != it.toSet().size }) out += "two power meters on one bike"
        for (a in listOfNotNull(heartStrap?.ble, radar?.ble, axs?.ble, di2?.ble) + powerMeters.mapNotNull { it.ble }) if (!ADDRESS.matches(a)) out += "\"$a\" is not a Bluetooth address"
        for (n in powerMeters.map { it.ant } + listOf(radarLightAnt, axs?.ant ?: 0, trainer?.ant ?: 0)) if (n !in 0..0xFFFF) out += "$n is not an ANT+ device number"
        if (hrUpper.size != 4 || hrUpper.toList() != hrUpper.sorted()) out += "hrUpper needs four rising numbers"
        if (ftp !in 100..600) out += "FTP $ftp W is not between 100 and 600"
        if (seaLevelM !in -110.0..110.0) out += "seaLevelM $seaLevelM is not between -110 and 110 metres"
        return out
    }
    private companion object { val ADDRESS = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}") }
}

/** The setup in force: the rider's own (Setup.kt). Tests put their own here, so that they pass whatever Setup.kt says. */
@Volatile var setup: RideSetup = MY_SETUP
