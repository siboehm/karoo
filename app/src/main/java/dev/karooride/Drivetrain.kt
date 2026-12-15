package dev.karooride

/**
 * What shifts the gears on a bike. The gear cell and the status bar are named after it, so that a bike without SRAM
 * never shows a missing AXS. [sensorRole] is the [SensorStatus.role] of the link that carries it, where there is one.
 */
enum class Drivetrain(val label: String, val sensorRole: String) {
    AXS("AXS", "SRAM AXS"),
    DI2("Di2", "Di2"),
    /** The bike is not known yet (no sensor that is tied to one has woken up), or it has no electronic gears. */
    UNKNOWN("GEAR", "");

    /** Whether anything is heard from the gears: a gear position, or the link itself. */
    fun linked(state: RideState): Boolean =
        (state.gear >= 0 && state.gearCount > 0) || state.gearLink.ordinal >= GearLink.CONNECTED.ordinal || (sensorRole.isNotEmpty() && state.sensors.any { it.role == sensorRole && it.connected })

    companion object {
        /** The gears of [bike] (a name from Setup.kt); null until the bike is known. */
        fun of(bike: String?): Drivetrain = setup.gears(bike)
    }
}
