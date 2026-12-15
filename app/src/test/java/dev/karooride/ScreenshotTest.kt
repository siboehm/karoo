package dev.karooride

import androidx.compose.runtime.Composable
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import dev.karooride.ui.ClimbPage
import dev.karooride.ui.DataPage
import dev.karooride.ui.Day
import dev.karooride.ui.EndPage
import dev.karooride.ui.IndoorPage
import dev.karooride.ui.IndoorResults
import dev.karooride.ui.MapPage
import dev.karooride.ui.MenuItem
import dev.karooride.ui.Night
import dev.karooride.ui.Palette
import dev.karooride.ui.PowerLink
import dev.karooride.ui.RideMenu
import dev.karooride.ui.RoutePicker
import dev.karooride.ui.WorkoutPicker
import dev.karooride.ui.menuItems
import dev.karooride.ui.powerLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Renders the pages at the Karoo's 480 x 800 on this computer, no device needed: `./dev shots`.
 *
 * [shot] writes to shots/: one picture of each thing worth seeing. [extra] writes to app/build/shots/: the states at the
 * edge (long names, wide numbers, lost sensors, no route), to look at after a change of that page. The place is a public
 * road, app/src/test/route.json; the map under it needs a mapsforge file in mapcache/ (CLAUDE.md, "Screenshots"), without
 * one the map pages are drawn without a map.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w240dp-h400dp-xhdpi")
class ScreenshotTest {
    init { useTestSetup(); Live.bike.value = "MTB" }
    @org.junit.After fun offTheBike() { Live.bike.value = null }

    private fun shot(name: String, content: @Composable () -> Unit) = captureRoboImage("../shots/$name.png") { content() }
    private fun extra(name: String, content: @Composable () -> Unit) = captureRoboImage("build/shots/$name.png") { content() }
    /** Of the day's picture one is enough to see; the night's goes to the extras. */
    private fun dayShot(mode: String, name: String, content: @Composable () -> Unit) = if (mode == "day") shot("${name}_day", content) else extra("${name}_$mode", content)
    private fun dayAndNight(draw: (String, Palette) -> Unit) { draw("day", Day); draw("night", Night) }

    // --- what is drawn: a rider on the demo route ---

    private val route by lazy { Route.parse(File("src/test/route.json").readText()).also { RideService.route = it; dev.karooride.ui.junctionTilesForTests = tiles } }
    private val map: MapData? = null
    private val tiles by lazy { MapTiles.open(File("../mapcache")).also { if (it == null) MapData.failed = true } }
    private val oneCar = listOf(Vehicle(85, 22))
    private val threeFast = listOf(Vehicle(40, 58), Vehicle(75, 44), Vehicle(115, 31))
    private val sensors = listOf(SensorStatus("Heart rate", "Heart strap", true, "148 bpm", 70), SensorStatus("Power", "MTB pedals", true, "231 W", 88),
        SensorStatus("SRAM AXS", "Derailleur", true, "", 94), SensorStatus("Radar", "Radar", true, "clear", 64))
    private fun without(vararg roles: String) = sensors.map { if (it.role in roles) it.copy(connected = false) else it }
    /** What [Sensors] says when nothing at all is set up: every sensor there could be, absent. */
    private val noSensors = listOf("Heart rate", "Power", "Radar").map { SensorStatus(it, "", false, "", null, absent = true) }

    /** A rider part-way up the route, heading along it. */
    private fun onRoute(fraction: Double): RideState {
        val i = (route.size * fraction).toInt().coerceIn(0, route.size - 2)
        val brg = Math.toDegrees(Math.atan2((route.lon[i + 1] - route.lon[i]) * Math.cos(Math.toRadians(route.lat[i])), route.lat[i + 1] - route.lat[i]))
        return RideState(lat = route.lat[i], lon = route.lon[i], headingDeg = (brg + 360) % 360, routeIndex = i, altitudeM = route.ele[i].toDouble(),
            distanceKm = route.dist[i] / 1000.0, ascentM = 340, gradePct = 7.4, speedKmh = 14.2, cadence = 78, power10s = 231, powerAvg = 204, powerNp = 221, heartRate = 148, elapsedS = 2410,
            gear = 4, gearCount = 12, sensors = sensors, logLines = 48211)
    }
    private val mid get() = onRoute(0.55)
    /** [beforeM] metres short of the left onto Canfield Road. */
    private fun beforeTurn(beforeM: Float): RideState {
        val cue = route.cues.last { it.isTurn }
        var i = cue.index; while (i > 0 && route.dist[cue.index] - route.dist[i] < beforeM) i--
        return onRoute(i.toDouble() / route.size + 1e-9).copy(routeIndex = i, lat = route.lat[i], lon = route.lon[i], cueKind = cue.kind, cueName = cue.name, cueIndex = cue.index, cueDistM = (route.dist[cue.index] - route.dist[i]).toInt())
    }
    private fun noRoute() = mid.copy(routeIndex = -1, offRouteM = 0, cueKind = "", cueName = "", cueDistM = -1)
    /** The rider [m] metres along one of the climb tests' profiles ([Profiles]). */
    private fun climbing(r: Route, m: Float, power: Int = 268) = RideState(routeIndex = r.dist.indexOfFirst { it >= m }, altitudeM = r.eleAt(m).toDouble(), distanceKm = m / 1000.0, ascentM = 1240, gradePct = 7.4, power10s = power, gear = 2, gearCount = 12, sensors = sensors)
    private fun onBike(bike: String?, draw: () -> Unit) { Live.bike.value = bike; try { draw() } finally { Live.bike.value = "MTB" } }

    @Test fun splash() = shot("splash") { dev.karooride.ui.Splash() }

    // --- the data page ---

    @Test fun data() = dayAndNight { mode, p ->
        shot("data_$mode") { DataPage(mid, p) }
        onBike("Road") { extra("data_2x12_$mode") { DataPage(mid.copy(gear = 6, gearCount = 12, gearFront = 1, gearFrontCount = 2), p) } }
        extra("data_turn_$mode") { DataPage(beforeTurn(150f), p) }
        extra("data_turn_long_name_$mode") { DataPage(beforeTurn(250f).copy(cueName = "Upper Switchback Forest Service Road"), p) }
        extra("data_sprint_$mode") { DataPage(mid.copy(power10s = 1012, heartRate = 186, cadence = 112, speedKmh = 58.3), p) }
        // The widest values the page has to hold beside the radar lane.
        extra("data_long_ride_$mode") { DataPage(mid.copy(clock = "20:48", heartRate = 188, distanceKm = 248.6, elapsedS = 10 * 3600 + 48 * 60 + 8, speedKmh = 48.8, cadence = 108, ascentM = 12345, descentM = 11980, altitudeM = 2104.0, gear = 11, gearCount = 12, vehicles = oneCar), p) }
        extra("data_lowest_gear_$mode") { DataPage(mid.copy(gear = 0, gearCount = 12), p) }
    }
    /** The state of a Karoo whose owner has no sensors, or has not filled in Setup.kt: GPS alone. Nothing is red. */
    @Test fun dataWithoutSensors() = dayAndNight { mode, p ->
        onBike(null) { dayShot(mode, "data_no_sensors") { DataPage(mid.copy(power10s = 0, powerAvg = 0, powerNp = 0, heartRate = 0, cadence = 0, gear = -1, gearCount = 0, sensors = noSensors), p) } }
    }

    // --- the map ---

    @Test fun map() = dayAndNight { mode, p ->
        shot("map_$mode") { MapPage(mid, p, 1, false, map, route, 1, tiles, true) }
        extra("map_close_$mode") { MapPage(mid, p, 0, false, map, route, 1, tiles, true) }
        extra("map_area_north_up_$mode") { MapPage(mid, p, 3, true, map, route, 1, tiles, true) }
        extra("map_off_route_$mode") { MapPage(mid.copy(routeIndex = -1, offRouteM = 140), p, 1, false, map, route, 1, tiles, true) }
        extra("map_no_route_$mode") { MapPage(noRoute(), p, 1, false, map, Route.EMPTY, 1, tiles, true) }
        extra("map_panned_$mode") { MapPage(mid, p, 1, false, map, route, 1, tiles, true, pan = doubleArrayOf(mid.lat + 0.003, mid.lon + 0.002)) }
    }
    @Test fun mapTurn() = dayAndNight { mode, p -> dayShot(mode, "map_turn") { MapPage(beforeTurn(180f), p, 1, false, map, route, 1, tiles, true) } }
    /** No map file on the Karoo: the route's banner stands, not "LOADING MAP" for ever; without a route the page says so. */
    @Test fun mapWithoutAMapFile() { val was = MapData.failed; MapData.failed = true; try {
        extra("map_no_map_file") { MapPage(mid, Day, 1, false, null, route, 1, null) }
        extra("map_no_map_file_no_route") { MapPage(noRoute(), Day, 1, false, null, Route.EMPTY, 1, null) }
    } finally { MapData.failed = was } }

    // --- the climb page ---

    @Test fun climb() {
        val long = Profiles.route("long"); val wall = Profiles.route("wall"); val nine = Profiles.route("nine")
        val foot = long.climbs.list[1].footM; val top = long.climbs.list[1].topM
        // Twelve climbs, the tenth of them 1400 m high: the longest words and numbers there can be.
        val many = Profiles.of(*Array(24) { k -> if (k % 2 == 1) 2000 to -6f else if (k == 18) 14_000 to 10f else 1000 to 12f }); val tenth = many.climbs.list[9].footM
        fun RideState.turn(kind: String, m: Int, name: String) = copy(cueKind = kind, cueDistM = m, cueName = name)
        dayAndNight { mode, p ->
            shot("climb_$mode") { ClimbPage(climbing(long, foot + 3500), p, long, 2) }
            dayShot(mode, "climb_before") { ClimbPage(climbing(nine, nine.climbs.list[6].footM - 240), p, nine, 2) }
            for ((name, state, r) in listOf(
                Triple("early", climbing(long, foot + 800), long), Triple("turn_near", climbing(long, foot + 9000).turn("R", 310, "Summit Road"), long), Triple("turn_urgent", climbing(long, foot + 9000).turn("SL", 90, "Summit Road"), long),
                Triple("top", climbing(long, top - 700), long), Triple("last_metres", climbing(long, top - 60), long), Triple("none_left", climbing(long, top + 900), long),
                Triple("wall", climbing(wall, 2500f, 312), wall), Triple("wall_near", climbing(wall, 4700f, 312), wall),
                Triple("ten_of_twelve", climbing(many, tenth + 200, 1012), many), Triple("off_route", climbing(long, foot + 3000).copy(routeIndex = -1, offRouteM = 140), long),
                Triple("no_gps", climbing(long, foot + 3000).copy(routeIndex = -1, hasFix = false), long), Triple("no_power", climbing(long, foot + 3000).copy(heartRate = 158, power10s = 0, powerAvg = 0, powerNp = 0, sensors = without("Power")), long),
                Triple("no_route", noRoute().copy(gradePct = -0.4, altitudeM = -0.3), Route.EMPTY))) extra("climb_${name}_$mode") { ClimbPage(state, p, r, 2) }
        }
    }

    /** For up to a second after another route is chosen the state still carries the place on the one before: "not on it", and no crash. */
    @Test fun placeLeftOverFromALongerRoute() {
        val stale = mid.copy(routeIndex = route.size + 500, cueIndex = route.size + 600)
        extra("other_route_climb") { ClimbPage(stale, Day, route, 2) }
        extra("other_route_map") { MapPage(stale, Day, 1, false, map, route, 1, tiles, true) }
        extra("other_route_menu") { RideMenu(stale, Day, MenuItem.ROUTE, route, null, 6, false) }
    }

    // --- workouts: every picture is a real engine in that state, ridden with an FTP of 300 W ---

    private val workouts = listOf(TestWorkouts.SWEET_SPOT, TestWorkouts.THRESHOLD, TestWorkouts.VO2).map { Workouts.parse(it)!! }
    private val planned = workouts.map { WorkoutInfo(it.id, "workout/${it.id}.json", it.plannedDate, it.name, "", it.durationS, it.tss, 0.85) to it }
    private class Ride(val e: WorkoutEngine, val name: String) {
        fun ride(n: Int, w: Int): Ride { repeat(n) { e.tick(w, true, 300) }; return this }
        fun skip(n: Int = 1): Ride { repeat(n) { e.skip() }; return this }
        fun go(): Ride { e.go("karoo"); return this }
        val snap get() = e.snap(name)!!
    }
    private fun outside(w: Workout = workouts[0]) = Ride(WorkoutEngine(w.steps(true)), w.name)
    private fun work(watts: Int) = outside().skip(2).go().ride(380, 275).ride(20, watts).snap
    private fun waiting() = outside().skip(1).ride(240, 115).ride(40, 120).snap
    @Test fun workout() = dayAndNight { mode, p ->
        shot("workout_$mode") { DataPage(mid.copy(power10s = 276, heartRate = 158, workout = work(276)), p) }
        dayShot(mode, "workout_ready") { DataPage(mid.copy(power10s = 120, workout = waiting()), p) }
        dayShot(mode, "workout_map") { MapPage(mid.copy(workout = work(276)), p, 1, false, map, route, 1, tiles, true) }
        for ((name, snap) in listOf("warmup" to outside().ride(150, 180).snap, "under" to work(235), "over" to work(320), "recovery" to outside().skip(3).ride(110, 110).snap,
            "hold" to outside().skip(2).go().ride(500, 275).ride(31, 40).snap, "range" to outside(workouts[1]).skip(6).go().ride(200, 291).snap, "vo2" to outside(workouts[2]).skip(3).go().ride(140, 330).snap,
            // A name of 24 characters, the longest the format allows, with four digits beside it; and a step of two hours.
            "wide" to Ride(WorkoutEngine((1..12).flatMap { listOf(WorkoutStep("recovery", 60, 0.4, 0.4), WorkoutStep("work", 180, 1.2, 1.2, name = "Anaerobic Capacity Long")) } + WorkoutStep("work", 7200, 2.4, 2.5, name = "Sprint")), "X").skip(23).go().ride(30, 1234).snap))
            extra("workout_${name}_$mode") { DataPage(mid.copy(power10s = snap.live, heartRate = 158, workout = snap), p) }
        extra("workout_turn_$mode") { DataPage(beforeTurn(250f).copy(workout = work(276)), p) }
        extra("workout_climb_$mode") { val long = Profiles.route("long"); ClimbPage(climbing(long, 24_000f).copy(workout = work(276)), p, long, 2) }
        dayShot(mode, "workout_picker") { WorkoutPicker(mid, p, planned, 0, "", planned[0].first.plannedDate) }
    }

    // --- on the trainer ---

    private class Spin(val e: WorkoutEngine, val name: String) {
        /** [n] seconds at the power the step asks for plus [off] watts. */
        fun ride(n: Int, off: Int = 0, cadence: Int = 88): Spin { repeat(n) { val s = e.steps[e.index]; val w = Math.round(s.target(e.t).let { (it.first + it.second) / 2 } * 300).toInt() + off
            e.tick(if (cadence > 0) w else 0, false, 300, pedalling = cadence > 0, heartRate = if (s.work) 162 else if (s.type == "recovery") 131 else 118 + e.t / 20) }; return this }
        val snap get() = e.snap(name)!!
    }
    private fun spin(w: Workout = workouts[0]) = Spin(WorkoutEngine(w.steps(onTheRoad = false), WorkoutPolicy.TRAINER), w.name)
    private fun onTrainer(w: WorkoutSnap?, trainer: TrainerSnap? = w?.let { TrainerSnap(true, TrainerControl.Mode.ERG, it.ergW, it.ergW) } ?: TrainerSnap(true), power: Int = w?.live ?: 142, hr: Int = 156, cadence: Int = 88) =
        RideState(indoor = true, trainer = trainer, workout = w, power10s = power, powerAvg = 187, heartRate = hr, cadence = cadence, speedKmh = 16.4, distanceKm = 4.2, elapsedS = w?.elapsedS ?: 95, sensors = sensors)
    @Test fun indoor() = dayAndNight { mode, p ->
        shot("indoor_$mode") { IndoorPage(onTrainer(spin().ride(660).ride(400, off = 1).snap, hr = 163), p, planned[0].first, workouts[0]) }
        dayShot(mode, "indoor_start") { IndoorPage(onTrainer(null, hr = 96, cadence = 82), p, planned[0].first, workouts[0]) }
        dayShot(mode, "indoor_results") { IndoorResults(onTrainer(spin().ride(660).ride(1200, off = 2).ride(300, off = -3).ride(500, off = -9).snap, hr = 164), p) }
        for ((name, state) in listOf("no_trainer" to onTrainer(null, TrainerSnap(false, lostS = 40), power = 0, hr = 84, cadence = 0),
            "paused" to onTrainer(spin().ride(660).ride(400).ride(25, cadence = 0).snap, TrainerSnap(true, TrainerControl.Mode.FREE), hr = 149, cadence = 0),
            "link_lost" to onTrainer(spin().ride(660).ride(400).ride(14, cadence = 0).snap, TrainerSnap(false, TrainerControl.Mode.ERG, lostS = 14), power = 0, hr = 155, cadence = 0),
            "erg_off" to onTrainer(spin().ride(660).ride(380).ride(20, off = -21, cadence = 84).snap, TrainerSnap(true, TrainerControl.Mode.NO_ERG), hr = 161, cadence = 84),
            "long" to onTrainer(spin(workouts[1]).ride(3700).snap, hr = 158))) extra("indoor_${name}_$mode") { IndoorPage(state, p, planned[0].first, workouts[0]) }
    }

    // --- the bar: what is linked, what was lost, the battery ---

    @Test fun statusBar() = dayAndNight { mode, p ->
        dayShot(mode, "bar_power_and_radar_lost") { DataPage(mid.copy(power10s = 0, batteryPct = 17, sensors = without("Power", "Radar").map { if (it.role == "Radar") it.copy(lost = true) else it }), p) }
        extra("bar_behind_power_lost_$mode") { DataPage(mid.copy(power10s = 0, batteryPct = 17, vehicles = threeFast, sensors = without("Power")), p) }
        Live.muted.value = true; try { extra("bar_no_gps_muted_$mode") { MapPage(mid.copy(hasFix = false), p, 1, false, map, route, 1, tiles, true) } } finally { Live.muted.value = false }
        Live.charging.value = true; try { extra("bar_charging_$mode") { DataPage(mid.copy(batteryPct = 22), p) } } finally { Live.charging.value = false }
    }
    @Test fun powerLinkRule() {
        val none = mid.copy(power10s = 0, powerAvg = 0, powerNp = 0, cadence = 0, sensors = without("Power"))
        assertEquals(listOf(PowerLink.THERE, PowerLink.NONE, PowerLink.LOST), listOf(mid, none, none.copy(powerAvg = 204, powerNp = 221)).map { it.powerLink() })
        // A mock without a sensor list has power; so has the moment before a trainer ride, when the trainer is heard and no pedal is awake.
        assertEquals(PowerLink.THERE, RideState(power10s = 0, powerAvg = 0).powerLink())
        assertEquals(PowerLink.THERE, none.copy(trainer = TrainerSnap(true)).powerLink())
    }
    @Test fun drivetrainByBike() {
        val road = sensors.map { if (it.role == "SRAM AXS") it.copy(connected = false) else it }
        assertEquals("AXS", Drivetrain.of("MTB").label); assertEquals("Di2", Drivetrain.of("Road").label)
        assertEquals("GEAR", Drivetrain.of(null).label); assertEquals("GEAR", Drivetrain.of("Gravel").label)
        assertFalse(Drivetrain.DI2.linked(RideState(sensors = road))); assertTrue(Drivetrain.DI2.linked(RideState(sensors = road, gear = 3, gearCount = 12)))
        assertTrue(Drivetrain.AXS.linked(RideState(sensors = sensors)))
    }

    // --- the radar ---

    @Test fun radar() = dayAndNight { mode, p ->
        shot("radar_$mode") { DataPage(mid.copy(vehicles = threeFast), p) }
        dayShot(mode, "radar_map") { MapPage(mid.copy(vehicles = oneCar), p, 1, false, map, route, 1, tiles, true) }
    }
    private val radarPages: Map<String, @Composable (List<Vehicle>, Palette) -> Unit> get() = linkedMapOf(
        "data" to { v, p -> DataPage(mid.copy(vehicles = v), p) },
        "data_turn" to { v, p -> DataPage(beforeTurn(150f).copy(vehicles = v), p) },
        "data_no_power" to { v, p -> DataPage(mid.copy(power10s = 0, powerAvg = 0, powerNp = 0, cadence = 0, sensors = without("Power"), vehicles = v), p) },
        "map" to { v, p -> MapPage(mid.copy(vehicles = v), p, 1, false, map, route, 1, tiles, true) },
        "map_turn" to { v, p -> MapPage(beforeTurn(250f).copy(vehicles = v), p, 1, false, map, route, 1, tiles, true) },
        "climb" to { v, p -> ClimbPage(climbing(Profiles.route("long"), 24_000f).copy(vehicles = v), p, Profiles.route("long"), 2) },
        "climb_no_route" to { v, p -> ClimbPage(noRoute().copy(vehicles = v), p, Route.EMPTY, 2) },
        "data_workout" to { v, p -> DataPage(mid.copy(vehicles = v, workout = work(276)), p) },
        "map_workout" to { v, p -> MapPage(mid.copy(vehicles = v, workout = waiting()), p, 1, false, map, route, 1, tiles, true) },
    )
    /**
     * The rule: a vehicle arriving or leaving changes the top bar and the radar lane and nothing else. Everything under the
     * bar and left of the lane must be the same picture, pixel for pixel, with one car and with three as with none; and the
     * bar itself only changes colour: the same pixels of it are inked (clock, sensor marks, battery), whatever it is filled with.
     */
    @Test fun radarMovesNothing() {
        route
        val moved = ArrayList<String>(); val loads = listOf(0 to emptyList(), 1 to oneCar, 3 to threeFast)
        for ((page, draw) in radarPages) for ((mode, palette) in listOf("day" to Day, "night" to Night)) {
            val shots = loads.map { (n, cars) ->
                // Recorded whatever the Gradle task: under a plain test run the comparison must still be of this build's pictures.
                val file = "build/shots/radar/${page}_${mode}_$n.png"
                captureRoboImage(file, roborazziOptions = RoborazziOptions(taskType = RoborazziTaskType.Record)) { draw(cars, palette) }
                android.graphics.BitmapFactory.decodeFile(file)
            }
            val clear = shots[0]
            assertEquals(480, clear.width); assertEquals(800, clear.height)
            val lane = dev.karooride.ui.LANE; val bar = dev.karooride.ui.BAR + 1
            for ((k, img) in shots.withIndex().drop(1)) {
                var page0 = 0; var first = ""; var inked = 0
                for (y in bar until 800) for (x in 0 until 480 - lane) if (img.getPixel(x, y) != clear.getPixel(x, y)) { if (page0++ == 0) first = "first at $x,$y" }
                for (y in 0 until bar - 1) for (x in 0 until 480) if ((img.getPixel(x, y) != img.getPixel(2, 2)) != (clear.getPixel(x, y) != clear.getPixel(2, 2))) inked++
                if (page0 > 0 || inked > 0) moved.add("${page}_$mode with ${loads[k].first}: $page0 px of the page differ ($first), $inked px of the bar")
            }
        }
        assertTrue("the radar moved something:\n" + moved.joinToString("\n"), moved.isEmpty())
    }

    // --- the end of a ride ---

    @Test fun endOfRide() {
        val ended = RideSummary(endedAt = 1_700_000_000_000, distanceM = 87_812.0, movingS = 12_734, ascentM = 1604, descentM = 1598, avgW = 184, npW = 211, kJ = 2343, avgHr = 141, ftp = 300)
        dayAndNight { mode, p ->
            shot("end_of_ride_$mode") { EndPage(mid, p, ended, SyncView(), "15:52") }
            extra("end_of_ride_no_power_$mode") { EndPage(mid, p, ended.copy(distanceM = 8_420.0, movingS = 1_745, avgW = null, npW = null, kJ = null, avgHr = null), SyncView(), "8:41") }
            extra("end_of_ride_server_$mode") { EndPage(mid, p, ended, SyncView(ready = true, phase = SyncPhase.FETCHING, sending = true, sent = 3_100_000, toSend = 13_300_000), "15:52") }
        }
    }

    // --- the ride menu and the route list ---

    private val last = "18.4 km · 1:12"
    private fun at(h: Int, m: Int) = java.time.LocalDate.of(2026, 1, 6).atTime(h, m).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val synced = SyncView(ready = true, fetchedAt = at(18, 4), up = SyncUp.CONFIRMED, upAt = at(16, 2))
    @Test fun menu() = dayAndNight { mode, p ->
        shot("menu_$mode") { RideMenu(mid, p, MenuItem.ROUTE, route, last, 6, false, today = planned[0].first, workoutCount = 3) }
        // A new Karoo: no route, no workout, no earlier ride, no server.
        dayShot(mode, "menu_empty") { RideMenu(noRoute().copy(distanceKm = 0.0, elapsedS = 0), p, MenuItem.ROUTE, Route.EMPTY, null, 0, false) }
        extra("menu_workout_on_$mode") { RideMenu(mid.copy(workout = outside().ride(150, 180).snap), p, MenuItem.WORKOUT_SKIP, route, last, 6, false, synced, today = planned[0].first, workoutCount = 3) }
        for ((name, view) in listOf("rest" to synced, "waiting" to synced.copy(up = SyncUp.WAITING, logs = 2), "connecting" to synced.copy(phase = SyncPhase.CONNECTING, waitedMs = 7_300, waitMs = 30_000, up = SyncUp.WAITING, logs = 1),
            "fetching" to synced.copy(phase = SyncPhase.FETCHING, done = 12, total = 51), "done" to synced.copy(phase = SyncPhase.DONE, added = 1, fetchedAt = at(18, 21)), "no_wifi" to synced.copy(phase = SyncPhase.CANNOT, block = SyncBlock.NO_WIFI, up = SyncUp.WAITING, logs = 1)))
            extra("menu_sync_${name}_$mode") { RideMenu(noRoute().copy(moving = false, speedKmh = 0.0), p, MenuItem.SYNC, Route.EMPTY, last, 51, false, view, today = planned[0].first, workoutCount = 3) }
    }
    @Test fun routePicker() {
        val start = doubleArrayOf(route.lat[0], route.lon[0])
        fun info(id: String, name: String, starred: Boolean, added: String, type: String, km: Double, up: Int, north: Double, cues: Int? = null, time: Int? = null, rough: Boolean = false) =
            RouteInfo(id, name, starred, added, type, (km * 1000).toInt(), up, doubleArrayOf(start[0] + north, start[1]), cues, time, time?.let { it * 9 / 10 }, time?.let { it * 11 / 10 }, rough)
        val routes = listOf(info("1", "Palomar South Grade", true, "2026-01-01T10:00:00Z", "ride", 15.9, 882, 0.0, 2, 3968), info("2", "Canfield Road and back", false, "2026-01-03T10:00:00Z", "ride", 31.2, 920, 0.001, 8, 6120),
            info("3", "The long way round by East Grade", false, "2026-01-02T10:00:00Z", "ride", 94.7, 1951, 0.05, 31, 15800), info("4", "Forest road loop", false, "2025-12-02T10:00:00Z", "mtb", 22.5, 686, 0.2, null, 9000, true))
        val rows = listOf<RouteInfo?>(null) + RouteOrder.order(routes, start)
        dayAndNight { mode, p ->
            dayShot(mode, "route_picker") { RoutePicker(onRoute(0.0), p, rows, 1, "1", start) }
            extra("route_picker_none_$mode") { RoutePicker(noRoute(), p, rows, 0, "", start) }
            extra("route_offer_$mode") { DataPage(noRoute().copy(offer = RouteOffer("2", "Canfield Road and back", 31_200, 920, 0.7f)), p) }
        }
    }
    @Test fun menuCursorOrder() {
        val all = MenuItem.values().toList()
        assertEquals(all, menuItems(true, true, true, workoutOn = true, workouts = true, sync = true))
        assertEquals(listOf(MenuItem.ROUTE, MenuItem.OTHER_ROUTE, MenuItem.SOUND, MenuItem.CONTINUE, MenuItem.END), menuItems(routeOn = true, previous = true, canEnd = true))
        assertEquals(listOf(MenuItem.ROUTE, MenuItem.SOUND), menuItems(routeOn = false, previous = false, canEnd = false))
        assertEquals(listOf(all[0], all[2], all[5]), menuItems(false, false, false, workoutOn = false, workouts = true))
        // The route's switch is first and ending the ride last, whatever else is there.
        for (r in listOf(true, false)) for (p in listOf(true, false)) for (w in listOf(true, false)) menuItems(r, p, true, w, true).let { assertEquals(MenuItem.ROUTE, it.first()); assertEquals(MenuItem.END, it.last()) }
    }
    /** The sync is in the cursor's order between the sound and the rides, and only on a Karoo that has a server. */
    @Test fun syncInTheCursorOrder() {
        assertEquals(listOf(MenuItem.ROUTE, MenuItem.SOUND, MenuItem.SYNC, MenuItem.CONTINUE, MenuItem.END), menuItems(routeOn = false, previous = true, canEnd = true, sync = true))
        assertFalse(MenuItem.SYNC in menuItems(routeOn = false, previous = true, canEnd = true))
    }
}
