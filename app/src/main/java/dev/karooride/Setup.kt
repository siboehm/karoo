package dev.karooride

/**
 * THE ONE FILE TO FILL IN. Everything about the rider and the bikes is here; the rest of the app reads it from here.
 * The types are in RideSetup.kt. After a change: `./dev install`.
 *
 * How to find the numbers of your own sensors:
 *   1. Install the app once as it is (`./dev install`) and grant its permissions (`./dev grant`).
 *   2. Wake the sensors: put the strap on, turn the cranks, press a shift lever, switch the radar on.
 *   3. `./dev sensors` listens for half a minute and prints every Bluetooth sensor and every ANT+ device in range:
 *          ble  AA:BB:CC:00:00:01  rssi -52  heart rate        "Strap 1234"
 *          ant  12345  bicycle power
 *      The strongest signal (rssi closest to 0) is the nearest. Other people's sensors show up too, so do it at home
 *      and check with one sensor at a time: what disappears when it sleeps is yours.
 *   4. Write them in below. Leave out what you do not have: `null`, or an ANT+ number of 0.
 *
 * A sensor that is null, has no number, or still has one of the placeholder addresses AA:BB:CC:… is not looked for,
 * and the pages show it as not there, never as lost.
 */
val MY_SETUP = RideSetup(

    // --- The bikes. One is enough. The names are yours; the sensors below refer to them. -----------------------------
    // gears: what is shown and listened for on that bike.
    //   Drivetrain.AXS  SRAM AXS, over ANT+ (needs `axs` below)
    //   Drivetrain.DI2  Shimano Di2, over Bluetooth (needs `di2` below)
    //   Drivetrain.UNKNOWN  mechanical gears, or electronic ones that are not to be read
    bikes = listOf(
        Bike("Road", gears = Drivetrain.DI2),
        Bike("MTB", gears = Drivetrain.AXS),
    ),

    // --- Heart rate strap: Bluetooth. --------------------------------------------------------------------------------
    heartStrap = Known("AA:BB:CC:00:00:01", "Heart strap"),

    // --- Power meters, with the bike each is fitted to. --------------------------------------------------------------
    // address: Bluetooth, or null. ant: the ANT+ device number, or 0. One of the two is enough. With both, ANT+ is used
    // (see `powerOver`). Dual-sided pedals: give the ANT+ number that `./dev sensors` shows as "bicycle power"; if there
    // are two, the one of the left pedal, which as a rule reports the total.
    // The bike whose cranks turn under load is the bike of the ride.
    powerMeters = listOf(
        Known("AA:BB:CC:00:00:02", "Road pedals", bike = "Road", ant = 0),
        Known("AA:BB:CC:00:00:03", "MTB pedals", bike = "MTB", ant = 0),
    ),
    // Which radio reads a power meter that has both. ANT is the tested choice: over Bluetooth the pedals this was
    // written for dropped out for about a minute now and then. A meter without an ANT+ number always uses Bluetooth.
    powerOver = PedalRadio.ANT,

    // --- Radar: a Garmin Varia, over Bluetooth. Its "V2" radar stream is what the app reads; tested with a RearVue 820. -
    radar = Known("AA:BB:CC:00:00:04", "Radar"),
    // The ANT+ number of the radar's light ("bike light" in `./dev sensors`), or 0. With it the app wakes the unit at the
    // start of a ride and puts it to standby at the end. With 0 you switch the radar on and off by hand.
    radarLightAnt = 0,

    // --- SRAM AXS rear derailleur, or null. --------------------------------------------------------------------------
    // ant: its ANT+ number ("shifting" in `./dev sensors`); the gears come from there. address: Bluetooth, only for the
    // battery level, may be null.
    axs = Known("AA:BB:CC:00:00:05", "SRAM AXS derailleur", bike = "MTB", ant = 0),

    // --- Shimano Di2 rear derailleur, or null. ------------------------------------------------------------------------
    di2 = Di2Setup(
        // Its Bluetooth address; `./dev sensors` shows it as "RDR…" after a shift. The first time, at a standstill, the
        // Karoo asks whether to pair with it: tap Pair.
        address = "AA:BB:CC:00:00:06",
        bike = "Road",
        // When the Bluetooth link is kept: STANDING (only while the bike stands) or RIDE (all the time: needed to see the
        // gear while riding). Shimano's manual says the derailleur does not shift while it is connected over Bluetooth; that
        // seems to be meant for its E-TUBE app, and the one bike this was ridden on shifts as always with the link up. Try
        // yours with STANDING on a stand first: connected (the gear shows) and every shift works? Then set RIDE.
        mode = Di2BleLogic.Mode.STANDING,
        // The hood-top buttons, if they are set to D-Fly channels in E-TUBE: channel number to what the app does.
        // "honk" sounds the Karoo's beeper, "nextpage" turns the page (or starts a waiting workout interval).
        buttons = mapOf(1 to "honk", 2 to "nextpage"),
    ),

    // --- Smart trainer (ANT+ FE-C), or null. --------------------------------------------------------------------------
    // ant: "fitness equipment" in `./dev sensors`. 0: not looked for. bike: the bike that stands on it.
    trainer = TrainerSetup(ant = 0, name = "Trainer", bike = "Road"),

    // --- The rider. ----------------------------------------------------------------------------------------------------
    // Functional threshold power in watts. The power zones are cut from it at 55, 75, 90, 105, 120 and 150 %.
    ftp = 200,
    // Upper ends of heart rate zones 1 to 4 in beats per minute; zone 5 is everything above.
    hrUpper = intArrayOf(120, 145, 160, 175),

    // --- Sunrise and sunset. --------------------------------------------------------------------------------------------
    // The pages turn dark at night, worked out from the GPS position. Until the first fix this place is used instead,
    // e.g. Place(48.0, 11.0) (degrees, north and east positive; a rough position is enough). null: day until the first fix.
    home = null,

    // --- Height above the sea. -------------------------------------------------------------------------------------------
    // GPS gives the height above a smooth model of the earth, not above the sea. The difference is the same for a whole
    // region: about +33 m around New York, about -47 m in central Europe. It is added to the GPS height that
    // sets the barometer at the start of a ride. With 0 the altitude shown is off by that much; ascent and gradient are
    // right either way. The same number goes to tools/ride/ride.py as `--sea-level`.
    seaLevelM = 0.0,
)
