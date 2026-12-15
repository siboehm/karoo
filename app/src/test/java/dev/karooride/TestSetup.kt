package dev.karooride

/**
 * The bikes and sensors the tests ride with, whatever Setup.kt says: a road bike with Di2, a mountain bike with AXS, and
 * a gravel bike that stands on the trainer. Addresses and numbers are made up.
 */
val TEST_SETUP = RideSetup(
    bikes = listOf(Bike("Road", Drivetrain.DI2), Bike("MTB", Drivetrain.AXS), Bike("Gravel")),
    heartStrap = Known("02:00:00:00:00:01", "Heart strap"),
    powerMeters = listOf(Known("02:00:00:00:00:02", "Road pedals", "Road", 1002), Known("02:00:00:00:00:03", "MTB pedals", "MTB", 1003)),
    radar = Known("02:00:00:00:00:04", "Radar"), radarLightAnt = 1035,
    axs = Known("02:00:00:00:00:05", "SRAM AXS derailleur", "MTB", 1034),
    di2 = Di2Setup("02:00:00:00:00:06", "Road", buttons = mapOf(1 to "honk", 2 to "nextpage")),
    trainer = TrainerSetup(1017, "Trainer", "Gravel"),
    ftp = 300, hrUpper = intArrayOf(120, 145, 160, 175),
)

fun useTestSetup() { setup = TEST_SETUP; Zones.setFtp(TEST_SETUP.ftp) }
