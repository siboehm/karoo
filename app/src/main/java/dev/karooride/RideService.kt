package dev.karooride

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Owns everything that must keep running whether or not a page is on screen: the raw log, the Bluetooth
 * sensors, GPS, the barometer and the [RideEngine]. Publishes a [RideState] to [Live] once a second.
 */
class RideService : Service() {
    companion object {
        /** The route chosen in the picker, or [Route.EMPTY]. Only a chosen route gives turn prompts and climb data. */
        @Volatile var route: Route = Route.EMPTY
        /** The rider's recent positions for the map's breadcrumb (lat, lon pairs), newest last. */
        val track = ArrayList<DoubleArray>()
        @Volatile var instance: RideService? = null
        /** Standing still for this long ends a ride: the next movement starts a new one from zero. */
        const val NEW_RIDE_AFTER_MS = 2 * 3600_000L
        /** The road behind counts as lonely once nothing has been seen for this long. */
        const val LONELY_AFTER_MS = 30_000L
        const val IDLE_SLEEP_MS = 15 * 60_000L
        const val HX_STOP_AFTER_MS = 5 * 60_000L
        /** Where the power bench's simulated ride and its map page are when Setup.kt names no home: a public mountain road. */
        private val BENCH_PLACE get() = setup.home ?: Place(33.3019, -116.9232)
    }

    private val main = Handler(Looper.getMainLooper())
    private val engine = RideEngine()
    private lateinit var sensors: Sensors
    private val values = HashMap<Role, String>()
    private var vehicles: List<Vehicle> = emptyList()
    private val radarScans = RadarScans()
    private var vehiclesAt = 0L
    /** The current gear, the state of the derailleur link, and which sound a shift deserves ([GearTracker]). */
    private val gears = GearTracker()
    /** Alert and all-clear for the road behind ([RoadWatch]). */
    private val road = RoadWatch(LONELY_AFTER_MS)
    /** The radar's tail light: day flash by day, night flash at night; the unit itself reacts to vehicles ([LightPolicy]). */
    private val light = LightPolicy()
    /**
     * The radar is linked only while an outdoor ride is under way, and let go (light off first) when the bike stands or
     * the ride ends ([RadarLinkPolicy]).
     */
    private val radarLink = RadarLinkPolicy()
    private fun radarLink(what: String?) { what ?: return; Recorder.rec("radar link $what")
        // "connect" is the ride beginning, or going on after a long stop: from here everything that is missing is searched for,
        // the Di2 too.
        if (what == "connect") { sensors.wantRadar(); Di2Ble.rideBegins(System.currentTimeMillis()) } else sensors.releaseRadar(what.removePrefix("release "))
        // The same span is "outdoor ride" for the ANT radio: no trainer to search for, nothing to scan for.
        AntDebug.setOutdoor(what == "connect")
        // The Varia wakes with the ride and goes to standby with it; in standby it has no Bluetooth to link to.
        AntDebug.light(what == "connect", what) }
    private var lightSlot = -1
    /** What each sound is: [Sounds]. */
    private val patterns = Sounds.PATTERNS
    private val ignoresMute = Sounds.IGNORES_MUTE
    private fun sound(what: String, @Suppress("UNUSED_PARAMETER") toneType: Int = 0, @Suppress("UNUSED_PARAMETER") ms: Int = 0) {
        val key = what.removePrefix("test ").removePrefix("gear ").substringBefore(' ')
        if (Live.muted.value && key !in ignoresMute) { Recorder.rec("sound $what muted"); return }
        if (bench.running) { Recorder.rec("sound $what bench"); return }      // the bench makes no sound
        Recorder.rec("sound $what ${Beeper.play(*(patterns[key] ?: patterns.getValue("radar")))}")
    }
    fun setMuted(on: Boolean) { Live.muted.value = on; prefs.edit().putBoolean("muted", on).apply(); Recorder.rec("ui muted=$on") }
    /** "off", "standing" or "ride" (see [Di2BleLogic.Mode]); anything else is ignored. From adb or from the server's settings.json. */
    fun setDi2BleMode(mode: String, why: String) {
        val m = try { Di2BleLogic.Mode.valueOf(mode.uppercase(Locale.US)) } catch (e: Exception) { return }
        main.post { Di2Ble.setMode(this, m, why) }
    }
    /**
     * A hood-top D-Fly button fired (see Di2.DFLY_ACTION). Left: honk. Right: wake and advance one page, or start an
     * interval that is waiting to be started. [Di2.dflyAction] decides which.
     */
    private fun hoodButton(pressed: String) {
        val waiting = workout?.let { it.phase == WorkoutEngine.Phase.READY || it.phase == WorkoutEngine.Phase.HOLD } == true
        val action = Di2.dflyAction(pressed, waiting)
        Recorder.rec("ui hood $action")
        poke()   // either button wakes the Karoo if it had dozed
        when (action) {
            "honk" -> sound("honk")
            "nextpage" -> MainActivity.onHoodNext?.invoke()
            "start" -> workoutGo("hood")
        }
    }
    private fun beep() = sound("radar")
    private var antListening = false
    private var di2Linked = false
    /** A gear report from a derailleur, whichever radio brought it. Main thread. */
    private fun gearReport(rear: Int, rearCount: Int, front: Int, frontCount: Int, source: String, freshMs: Long) {
        val was = gears.gear
        // Straight to the screen, not at the next one-second tick.
        val what = gears.report(System.currentTimeMillis(), rear, rearCount, front, frontCount, freshMs)
        val g = gears.gear
        if (g != null && g != was) {
            Recorder.rec("gear rear=${g.rear} of ${g.rearCount} front=${if (g.twoBy) g.front else 0} of ${if (g.twoBy) g.frontCount else 1} src=$source")
            Live.state.value = withGear(Live.state.value)
        }
        if (what != null) sound("gear $what")
    }
    /**
     * For checking by ear from adb: `am broadcast -a dev.karooride.SOUND --es w
     * lowest|highest|front|radar|clear|turn|honk|wocount|wostep|wostart|woend|woready`.
     */
    private val soundTest = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { when (i.getStringExtra("w")) {
            "lowest" -> sound("test lowest", android.media.ToneGenerator.TONE_CDMA_LOW_L, 350)
            "highest" -> sound("test highest", android.media.ToneGenerator.TONE_CDMA_HIGH_L, 350)
            "turn" -> sound("test turn", android.media.ToneGenerator.TONE_PROP_ACK, 200)
            "front" -> sound("test front")
            "clear" -> sound("test clear")
            "honk" -> sound("test honk")
            "wocount", "wostep", "wostart", "woend", "woready" -> sound("test " + i.getStringExtra("w"))
            else -> beep()
        } }
    }
    private var lastBaroLog = 0L
    private var altitudeCalibrated = false
    private var ticks = 0
    /** Where the ride begins and ends ([RideBounds]); [lastMovingAt] and [movingStreak] are its two numbers. */
    private val bounds = RideBounds(NEW_RIDE_AFTER_MS)
    private var lastMovingAt: Long get() = bounds.lastMovingAt; set(v) { bounds.lastMovingAt = v }
    private var movingStreak: Int get() = bounds.streak; set(v) { bounds.streak = v }
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.US)
    private val prefs by lazy { getSharedPreferences("ride", Context.MODE_PRIVATE) }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onCreate() {
        super.onCreate()
        instance = this
        Recorder.open(java.io.File(getExternalFilesDir(null), "rides"))
        Recorder.rec("start version=${packageManager.getPackageInfo(packageName, 0).versionName} model=${android.os.Build.MODEL} vc=${BuildConfig.VERSION_CODE} commit=${BuildConfig.COMMIT}")
        foreground()
        // Keep the CPU awake while in use: without this the 1 Hz tick stops whenever the screen is off.
        try { wakeLock = (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "ride:recorder").apply { setReferenceCounted(false); acquire() } }
        catch (e: Exception) { Recorder.rec("err wakelock $e") }
        registerReceiver(object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) {
            // A running bench ends on the cable, and when the screen is switched by hand.
            if (i.action == Intent.ACTION_POWER_CONNECTED) Live.charging.value = true else if (i.action == Intent.ACTION_POWER_DISCONNECTED) Live.charging.value = false
            val benching = bench.running
            // Armed from adb: the cable coming out starts it, once the charger is really gone.
            if (i.action == Intent.ACTION_POWER_DISCONNECTED && benchArmed != null) { val plan = benchArmed; benchArmed = null
                if (android.os.SystemClock.elapsedRealtime() < benchArmedUntil) { poke(); main.postDelayed({ benchStart(plan, "armed") }, 5000); return } }      // awake, and no sync in its way
            if (benching) benchScreenOrCable(i.action)
            // The light sensor is on only while the screen is ([Backlight] starts from the floor each time). The bench's steps
            // switch the sensor themselves.
            else if (i.action == Intent.ACTION_SCREEN_OFF) { stopSensor(lightListener); Live.backlight.reset() }
            else if (i.action == Intent.ACTION_SCREEN_ON) startLight()
            if (i.action == Intent.ACTION_SCREEN_OFF || benching && bench.running) return       // the bench's own doing, not a person's
            if (i.action == Intent.ACTION_SCREEN_ON && goingOff) return        // our own doing, on the way to switching off
            poke()
            Drop.request(when (i.action) { Intent.ACTION_SCREEN_ON -> "screen"; Intent.ACTION_POWER_CONNECTED -> "cable-in"; else -> "cable-out" }) } },
            android.content.IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED) })
        if (interactive()) startLight()
        // For testing from adb, without sunshine: `am broadcast -a dev.karooride.LUX --ef lux 8000` makes [Backlight] take that as
        // the light sensor's reading, for ten minutes at most. Without the extra the sensor is used again.
        registerReceiver(object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) {
            val lux = try { @Suppress("DEPRECATION") i.extras?.get("lux")?.toString()?.toFloat()?.takeIf { it >= 0f } } catch (e: Exception) { null }
            Live.backlight.force(android.os.SystemClock.elapsedRealtime(), lux)
            Recorder.rec("backlight test " + if (lux != null) "lux=%.0f".format(Locale.US, lux) else "auto") } },
            android.content.IntentFilter("dev.karooride.LUX"), android.Manifest.permission.DUMP, null)
        registerReceiver(holdEnd, android.content.IntentFilter("dev.karooride.HOLD_END"))
        chooseDayNight(System.currentTimeMillis())
        // `./dev sensors`: what is in range, for Setup.kt ([FindSensors]). poke() first, so that the ANT+ radio is on.
        registerReceiver(object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { poke(); FindSensors.start(this@RideService) } },
            android.content.IntentFilter("dev.karooride.FIND"), android.Manifest.permission.DUMP, null)
        // `./dev route` and `./dev workout` have put a file into files/routes or files/workouts: read the lists again ([LocalFiles]).
        registerReceiver(object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { Thread { Recorder.rec("files routes=${routesChanged()} workouts=${workoutsChanged()}") }.start() } },
            android.content.IntentFilter("dev.karooride.FILES"), android.Manifest.permission.DUMP, null)
        // For testing from adb: `am broadcast -a dev.karooride.POWEROFF` switches off now, if asleep.
        registerReceiver(object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { off("test") } }, android.content.IntentFilter("dev.karooride.POWEROFF"), android.Manifest.permission.DUMP, null)
        registerReceiver(offDue, android.content.IntentFilter("dev.karooride.OFF_DUE"))
        // For testing from adb: `am broadcast -a dev.karooride.SLEEP` sleeps now instead of after 15 idle minutes.
        registerReceiver(object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { if (!Live.asleep.value) sleep() } }, android.content.IntentFilter("dev.karooride.SLEEP"), android.Manifest.permission.DUMP, null)   // DUMP: only the adb shell can send these
        // If the system restarted only the service, bring the pages (and with them the always-on screen) back too.
        try { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { Recorder.rec("err relaunch $e") }
        // A bench that was killed in mid-run: its simulated ride must not be picked up as a ride. Everything else it had
        // changed went with the process, or is put right by every start (the ROM's ride state just below).
        if (prefs.getBoolean("bench", false)) { prefs.edit().remove("bench").remove("checkpoint").remove("lastMovingAt").commit(); Recorder.rec("bench end why=killed") }
        for (p in setup.problems()) Recorder.rec("setup problem: $p")
        LocalFiles.dir = getExternalFilesDir(null)
        restore()
        // The ROM keeps its ride state across our process: one that dies while it is "ride" (a crash, an install) leaves Wi-Fi
        // off and the idle power-off disabled until the next ride's stop. So every start says stop once; a ride that is in
        // fact under way says start again after ten seconds.
        hxRiding = true; hxRide(false)
        powerOffLook()
        restoreWorkout()
        startTrainer()
        sensors = Sensors(this, onData = ::onSensor)
        startGps()
        startBaro()
        AntDebug.onGear = { rear, rearCount, front, frontCount, source -> main.post { gearReport(rear, rearCount, front, frontCount, source, 0) } }
        AntDebug.onHeard = { main.post { gears.heard(System.currentTimeMillis()) } }
        AntDebug.onListening = { on -> main.post { antListening = on; gears.listening(antListening || di2Linked, System.currentTimeMillis()) } }
        // The Di2 over Bluetooth reports its gears four times a second while its link is up, and nothing once it is down,
        // so a gear from there is good for three seconds ([Di2BleRecords.FRESH_MS]).
        Di2Ble.onGear = { rear, rearCount, front, frontCount -> gearReport(rear, rearCount, front, frontCount, "di2/ble", Di2BleRecords.FRESH_MS) }
        Di2Ble.onLink = { up -> di2Linked = up; gears.listening(antListening || di2Linked, System.currentTimeMillis()) }
        sensors.onBike = { bike, settled -> AntDebug.setBike(bike, settled); if (bike == null) { powerFallback.reset(); antOnly.reset() } }
        AntPower.onReading = { n, r, page -> main.post { antPower(n, r, page) } }
        AntPower.onHeard = { n -> main.post { sensors.antHeard(n) } }
        AntPower.onLost = { n -> main.post { sensors.antLost(n) } }
        AntPower.onBattery = { n, b -> main.post { sensors.antBattery(n, b) } }
        sensors.onPowerSource = { engine.powerSourceChanged() }
        // Both users of the Bluetooth stack share one view of its health. When everything is closed to let it recover, or the
        // adapter is restarted as the last resort (which takes the ANT radio service down with it), the others follow.
        Di2Ble.health = sensors.health
        sensors.onRecover = { Di2Ble.stop() }
        sensors.onAdapterRestart = { AntDebug.stop(); AntDebug.start(this) }
        AntDebug.start(this)
        // The Di2 over Bluetooth ([Di2Ble]): the same hood-button actions, fed from characteristic 2ac2.
        Di2Ble.onSwitch = { action -> hoodButton(action) }
        // In synchronized shift mode the cassette's end never comes, so the end-of-cassette sound would never warn of a front
        // shift; the derailleur says itself when the next shift is a front shift.
        Di2Ble.onNotice = { n -> main.post {
            if (n == Di2Ble.NOTICE_FRONT_SHIFT_NEXT) gears.synchroShiftAhead()?.let { sound("gear $it synchro") }
            // A press with no gear left, if the Di2 reports it with the same code as arriving at the end (unverified:
            // GearTracker.endNotice).
            if (n == Di2Ble.NOTICE_END_OF_RANGE) gears.endNotice(System.currentTimeMillis())?.let { Recorder.rec("di2ble end-press $it"); sound("gear $it press") }
        } }
        // SRAM AXS: every press with no gear left sounds that end again.
        AntDebug.onFailedShifts = { counts -> main.post { gears.failedShiftCounts(counts)?.let { sound("gear $it press") } } }
        try { Di2Ble.start(this) } catch (e: Exception) { Recorder.rec("err di2ble $e") }
        // The kill switch, from adb: `am broadcast -a dev.karooride.DI2BLE --ez on false` (never connect), `--ez on true`
        // (back to the default: connected only while standing), `--es mode off|standing|ride`, `--ez bond false|true` (pairing).
        registerReceiver(object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) {
            if (i.hasExtra("bond")) Di2Ble.setBondAllowed(c, i.getBooleanExtra("bond", true))
            val mode = i.getStringExtra("mode") ?: if (i.hasExtra("on")) (if (i.getBooleanExtra("on", true)) "standing" else "off") else return
            setDi2BleMode(mode, "broadcast") } },
            android.content.IntentFilter("dev.karooride.DI2BLE"), android.Manifest.permission.DUMP, null)
        registerReceiver(soundTest, android.content.IntentFilter("dev.karooride.SOUND"), android.Manifest.permission.DUMP, null)
        Beeper.connect(this)
        // Which way sounds reach the beeper: `am broadcast -a dev.karooride.BEEPER --es via appstore|hal` (kept across
        // restarts, see [Beeper]).
        registerReceiver(object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { Beeper.setVia(c, i.getStringExtra("via")) } },
            android.content.IntentFilter("dev.karooride.BEEPER"), android.Manifest.permission.DUMP, null)
        // The power bench ([PowerBench]): `am broadcast -a dev.karooride.BENCH --es plan default|quick|stop`. It runs off the
        // charger only, and adb needs the cable, so `--ez arm true` starts it when the cable is pulled within the next ten minutes.
        registerReceiver(object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) {
            val plan = i.getStringExtra("plan")
            if (plan == "stop") { benchArmed = null; benchAbort("adb") }
            else if (i.getBooleanExtra("arm", false)) { if (BenchPlans.plan(plan) != null) { benchArmed = plan ?: "default"; benchArmedUntil = android.os.SystemClock.elapsedRealtime() + 600_000; Recorder.rec("bench armed plan=$benchArmed"); Recorder.flush() } }
            else benchStart(plan, "adb") } },
            android.content.IntentFilter("dev.karooride.BENCH"), android.Manifest.permission.DUMP, null)
        registerReceiver(benchWake, android.content.IntentFilter("dev.karooride.BENCH_WAKE"))
        Live.muted.value = prefs.getBoolean("muted", false)
        // `am broadcast -a dev.karooride.MUTE --ez on true|false` from adb.
        registerReceiver(object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { setMuted(i.getBooleanExtra("on", true)) } },
            android.content.IntentFilter("dev.karooride.MUTE"), android.Manifest.permission.DUMP, null)
        simSpeed = try { java.io.File(getExternalFilesDir(null), "sim").readText().trim().toDouble() } catch (e: Exception) { 0.0 }
        if (simSpeed > 0) Recorder.rec("SIMULATION at $simSpeed m/s along '${route.name}' (not a ride)")
        try { Drop.start(this) } catch (e: Exception) { Recorder.rec("err drop $e") }
        cadence.active(android.os.SystemClock.elapsedRealtime())
        routesChanged()
        workoutsChanged()
        main.post(tick)
        Ota.started(this)
        registerReceiver(otaNapEnd, android.content.IntentFilter("dev.karooride.OTA_NAP"))
        main.postDelayed(otaHealth, OtaPolicy.HEALTHY_AFTER_MS)
    }

    // --- Over-the-air updates of the app ([Ota]; `ota …` lines). The service only says what the Karoo is doing, and
    // --- while asleep looks at the server's manifest now and then, so that a build is installed while nobody uses the Karoo.
    private val otaHealth = object : Runnable { override fun run() { if (!Ota.healthy(this@RideService, ticks.toLong())) main.postDelayed(this, OtaPolicy.HEALTHY_AFTER_MS) } }
    private val otaNap by lazy { android.app.PendingIntent.getBroadcast(this, 2, Intent("dev.karooride.OTA_NAP").setPackage(packageName), android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT) }
    private val otaNapEnd = object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { if (Live.asleep.value) { Drop.poll("nap"); otaNapArm() } } }
    /** Asleep: the next look ([OtaPolicy.napIn]), if any. Inexact, and delivered from doze. */
    private fun otaNapArm() {
        if (!Drop.configured) return
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            val inMs = OtaPolicy.napIn(System.currentTimeMillis(), charging(), Ota.pending(this), lastMovingAt, NEW_RIDE_AFTER_MS)
            if (inMs == null) am.cancel(otaNap) else am.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, android.os.SystemClock.elapsedRealtime() + inMs, otaNap)
        } catch (e: Exception) { Recorder.rec("err ota nap ${e.javaClass.simpleName}") }
    }
    /** Asked by [Ota] from the sync's thread; answered on the main thread, where the ride's state lives. */
    fun otaAsk(then: (OtaSituation) -> Unit) = main.post {
        val now = System.currentTimeMillis()
        val battery = try { (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) } catch (e: Exception) { 0 }
        val s = OtaSituation(asleep = Live.asleep.value, moving = Live.state.value.moving || simSpeed > 0, rideOpen = lastMovingAt != 0L && now - lastMovingAt < NEW_RIDE_AFTER_MS,
            workout = workout != null, indoor = indoor, bench = bench.running, batteryPct = battery, charging = charging())
        try { then(s) } catch (e: Exception) { Recorder.rec("err ota ask ${e.javaClass.simpleName}") }
        if (s.asleep) otaNapArm()        // a build that came with this sync may have to wait until the ride is over
    }

    // --- Simulation: `echo 25 > …/files/sim` and restart the app to be carried along the chosen route at 25 m/s
    // with invented power and heart rate. Real GPS and barometer are ignored meanwhile. Delete the file to stop.
    private var simSpeed = 0.0
    private var simM = 0.0
    private fun simulate(now: Long) {
        val r = route.takeIf { it.size > 1 } ?: run { if (bench.running) simulateStraight(now); return }
        simM += simSpeed
        if (simM >= r.lengthM) { simM = r.lengthM.toDouble(); return }
        var i = 0; while (i < r.size - 2 && r.dist[i + 1] < simM) i++
        val f = ((simM - r.dist[i]) / (r.dist[i + 1] - r.dist[i]).coerceAtLeast(0.1f)).coerceIn(0.0, 1.0)
        val la = r.lat[i] + (r.lat[i + 1] - r.lat[i]) * f; val lo = r.lon[i] + (r.lon[i + 1] - r.lon[i]) * f
        val brg = (Math.toDegrees(Math.atan2((r.lon[i + 1] - r.lon[i]) * Math.cos(Math.toRadians(la)), r.lat[i + 1] - r.lat[i])) + 360) % 360
        val ele = r.eleAt(simM.toFloat()).toDouble()
        engine.onGps(now, la, lo, ele - setup.seaLevelM, 3.0, simSpeed, brg)
        engine.onBaro(now, 1013.25 * Math.pow(1 - ele / 44330.0, 1 / 0.1903))
        val w = 180 + (ticks * 7) % 90; engine.onPower(now, byteArrayOf(0, 0, (w and 0xff).toByte(), (w shr 8).toByte()))
        engine.onHeartRate(now, byteArrayOf(0, (130 + ticks % 25).toByte()))
        synchronized(track) { track.add(doubleArrayOf(la, lo)) }
        if (ticks % 5 == 0) Recorder.rec("sim m=${simM.toInt()} idx=${Live.state.value.routeIndex} route='${route.name}' cue=${Live.state.value.cueKind}/${Live.state.value.cueName}/${Live.state.value.cueDistM} alt=${Live.state.value.altitudeM.toInt()} ascent=${engine.ascentM.toInt()} grade=%.1f".format(Live.state.value.gradePct))
    }

    /** The bench's ride with no route chosen: due north from [BENCH_PLACE], with the same invented power and heart rate. */
    private fun simulateStraight(now: Long) {
        simM += simSpeed
        val la = BENCH_PLACE.lat + simM / 110_540.0
        engine.onGps(now, la, BENCH_PLACE.lon, 20.0, 3.0, simSpeed, 0.0)
        val w = 180 + (ticks * 7) % 90; engine.onPower(now, byteArrayOf(0, 0, (w and 0xff).toByte(), (w shr 8).toByte()))
        engine.onHeartRate(now, byteArrayOf(0, (130 + ticks % 25).toByte()))
        synchronized(track) { track.add(doubleArrayOf(la, BENCH_PLACE.lon)) }
    }

    private fun foreground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ride", "Ride", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, Notification.Builder(this, "ride").setContentTitle("Ride is recording").setSmallIcon(android.R.drawable.ic_menu_mylocation).build())
    }

    /**
     * Which of the pedals' two radios gives the ride its power ([PowerFallback]): Bluetooth, or their ANT+ broadcast
     * while Bluetooth is silent. One at a time; each change is a `power src=…` line.
     */
    private val powerFallback = PowerFallback()
    /** With ANT+ as the pedals' only radio ([RideSetup.powerOver]): logs when the ride's power comes, goes and is back. */
    private val antOnly = AntOnly()
    /**
     * A measurement of pedal set [n] from its ANT+ channel ([AntPower]). With ANT+ as the only radio it is the ride's
     * power when [Sensors.antReading] says this set is the source (`power ant pwr= cad= dev= page=`, the page as
     * received); another set awake before the bike is settled is only logged, as `power2 ant/<n> …`. With the pedals on
     * Bluetooth it is used only while Bluetooth is silent.
     */
    private fun antPower(n: Int, r: AntPowerReading, page: ByteArray) {
        val t = System.currentTimeMillis()
        if (indoor || simSpeed > 0 || bench.running) return
        if (setup.powerOver == PedalRadio.ANT) {
            if (!sensors.antReading(n, t, r)) { Recorder.rec("power2 ant/$n pwr=${r.watts} cad=${maxOf(r.cadence, 0)}"); return }
            antOnly.reading(t, n, r.watts, r.cadence)?.let { Recorder.rec(it) }
            engine.onAntPower(t, r.watts, r.cadence)
            Recorder.rec("power ant pwr=${r.watts} cad=${maxOf(r.cadence, 0)} dev=$n page=${page.hex()}")
            return
        }
        powerFallback.ant(t)?.let { Recorder.rec(it) }
        if (powerFallback.src != PowerFallback.Src.ANT) return
        engine.onAntPower(t, r.watts, r.cadence)
        Recorder.rec("power ant pwr=${r.watts} cad=${maxOf(r.cadence, 0)}")
    }

    private fun onSensor(role: Role, uuid: java.util.UUID, v: ByteArray) {
        val t = System.currentTimeMillis()
        when {
            simSpeed > 0 -> {}
            uuid == sensors.HR_MEASUREMENT -> engine.onHeartRate(t, v)
            uuid == sensors.POWER_MEASUREMENT -> { powerFallback.ble(t)?.let { Recorder.rec(it) }; if (!indoor) engine.onPower(t, v) }        // on the trainer its own power counts
            // A whole scan of the radar, not one notification: with three vehicles or more a scan comes in parts ([RadarScans]).
            uuid == sensors.RADAR_V2 -> radarScans.feed(t, v)?.let {
                // A beep on a lonely road, silence in traffic, and one soft note when the vehicles of an alert are gone. Only while
                // moving: the link is kept for five minutes after stopping, and a parked bike still sees every passing car.
                road.frame(t, it)?.let { what -> if (Live.state.value.moving) sound(what) }
                vehicles = it; vehiclesAt = t
            }
            // The unit's mode-state record `01 <slot> ff <type>`: the slot only changes when its button is pressed.
            uuid == sensors.RADAR_LIGHT_STATE -> if (v.size == 4 && v[0].toInt() == 1 && v[2] == 0xff.toByte()) {
                val slot = v[1].toInt() and 0xff
                if (lightSlot != -1 && slot != lightSlot) light.unitChanged()
                lightSlot = slot
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGps() {
        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            // minTime 0: with 1000 ms Android drops about one fix in twelve (a late fix, then the next one discarded).
            val listener = object : LocationListener {
                override fun onLocationChanged(l: Location) {
                    val t = System.currentTimeMillis()
                    // sacc/bacc: the chip's own speed and bearing uncertainty. They help tell indoor jitter from riding.
                    Recorder.rec("gps %.6f %.6f alt=%.1f acc=%.1f spd=%.2f brg=%.0f sacc=%.2f bacc=%.0f".format(Locale.US, l.latitude, l.longitude, l.altitude, l.accuracy, l.speed, l.bearing,
                        if (l.hasSpeedAccuracy()) l.speedAccuracyMetersPerSecond else -1f, if (l.hasBearingAccuracy()) l.bearingAccuracyDegrees else -1f))
                    if (simSpeed > 0) return
                    // Whether this speed is movement or drift is the engine's to say ([Motion]), from the chip's own speed uncertainty.
                    engine.onGps(t, l.latitude, l.longitude, l.altitude, l.accuracy.toDouble(), l.speed.toDouble(), l.bearing.toDouble(),
                        if (l.hasSpeedAccuracy()) l.speedAccuracyMetersPerSecond.toDouble() else -1.0)
                    if (engine.gpsMoving) synchronized(track) {
                        val last = track.lastOrNull()
                        if (last == null || metres(last[0], last[1], l.latitude, l.longitude) > 8) track.add(doubleArrayOf(l.latitude, l.longitude))
                    }
                }
                override fun onProviderEnabled(p: String) {}
                override fun onProviderDisabled(p: String) { Recorder.rec("gps provider disabled") }
                @Deprecated("") override fun onStatusChanged(p: String?, s: Int, b: Bundle?) {}
            }
            gpsListener?.let { lm.removeUpdates(it) }
            gpsListener = listener
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, listener, Looper.getMainLooper())
        } catch (e: Exception) { Recorder.rec("err gps $e") }
    }

    private fun stopGps() { try { gpsListener?.let { (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(it) } } catch (e: Exception) {} }

    private var baroListener: SensorEventListener? = null
    private var lightListener: SensorEventListener? = null
    private fun stopSensor(l: SensorEventListener?) { try { l?.let { (getSystemService(Context.SENSOR_SERVICE) as SensorManager).unregisterListener(it) } } catch (e: Exception) {} }
    private fun startBaro() {
        try {
            val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
            stopSensor(baroListener)
            val listener = object : SensorEventListener {
                override fun onSensorChanged(e: SensorEvent) {
                    if (Live.asleep.value) return          // asleep: nothing is recorded (on the cable the processor never suspends)
                    val t = System.currentTimeMillis()
                    if (simSpeed <= 0.0) engine.onBaro(t, e.values[0].toDouble())
                    if (t - lastBaroLog >= 1000) { lastBaroLog = t; Recorder.rec("baro %.3f".format(Locale.US, e.values[0])) }
                }
                override fun onAccuracyChanged(s: Sensor?, a: Int) {}
            }
            baroListener = listener
            sm.registerListener(listener, sm.getDefaultSensor(Sensor.TYPE_PRESSURE), SensorManager.SENSOR_DELAY_NORMAL)
        } catch (e: Exception) { Recorder.rec("err baro $e") }
    }

    private var nextTickAt = 0L
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var lastActiveAt = System.currentTimeMillis()
    private var gpsListener: LocationListener? = null

    /**
     * Hammerhead's system service (HxStateManagerService, part of the ROM) powers the Karoo off after 10 minutes of
     * "no ride, screen off, not on the cable" and switches Wi-Fi off while a ride is on. It learns about rides from
     * these broadcasts, which Hammerhead's ride app normally sends. Without them a bumped power button in mid-ride
     * would end in a shutdown. We say "start" once the bike is really moving, and "stop" after five minutes standing,
     * on going to sleep and when a ride is ended, so that Wi-Fi comes back for the upload and the idle power-off can happen.
     */
    private var hxRiding = false
    /**
     * The first minutes of a ride keep their network: when the ROM is told ([Departure]), when to look for a route
     * meanwhile ([FetchCadence]).
     */
    private val departure = Departure()
    private val cadence = FetchCadence()
    private var cadenceLogged = ""
    /** Can the Karoo switch itself off ([PowerOffWatch])? Asked at the start, hourly while awake, and going to sleep. */
    private val powerOff = PowerOffWatch()
    private fun powerOffLook() { powerOff.seen(if (PowerOff.allowed(this)) "ok" else "disabled")?.let { Recorder.rec(it) } }

    // --- Switching off ([PowerOff]; `hx poweroff …`). Set going to sleep, taken back on waking.
    private var goingOff = false; private var offTries = 0
    private val offAlarm by lazy { android.app.PendingIntent.getBroadcast(this, 3, Intent("dev.karooride.OFF_DUE").setPackage(packageName), android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT) }
    // Queued behind whatever the sync is doing: the ride is uploaded first.
    private val offDue = object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { Drop.after { main.post { off("idle") } } } }
    private fun offIn(ms: Long?) {
        val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
        if (ms == null) { am.cancel(offAlarm); return }
        val at = android.os.SystemClock.elapsedRealtime() + ms
        try { am.setExactAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, offAlarm) } catch (e: Exception) { am.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, offAlarm) }
        Recorder.rec("hx poweroff in=${ms / 1000}"); Recorder.flush()
    }
    private fun offDueIn() = PowerOff.dueIn(System.currentTimeMillis(), charging(), lastMovingAt, NEW_RIDE_AFTER_MS)
    private fun off(why: String) {
        if (!Live.asleep.value || goingOff || bench.running) return
        // Things may have changed since the alarm was set: the cable, or a ride that is not over after all.
        val due = offDueIn()
        if (due != PowerOff.AFTER_SLEEP_MS && why != "test") { offIn(due); return }
        goingOff = true; offTries++
        Recorder.rec("hx poweroff now why=$why try=$offTries allowed=${if (PowerOff.allowed(this)) 1 else 0}"); Recorder.flush()
        try { @Suppress("DEPRECATION") (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "ride:off").acquire(15_000) } catch (e: Exception) {}
        try { PowerOff.now(this) { goingOff && Live.asleep.value } } catch (e: Exception) { Recorder.rec("hx poweroff ${e.javaClass.simpleName}") }
        main.postDelayed({ if (goingOff) {
            goingOff = false
            Recorder.rec("hx poweroff failed try=$offTries"); Recorder.flush()
            try { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {}
            if (Live.asleep.value && offTries < PowerOff.TRIES) offIn(PowerOff.AGAIN_MS)
        } }, PowerOff.GIVE_UP_MS)
    }
    private fun hxRide(on: Boolean, again: Boolean = false) {
        if (!on) departure.reset()          // whatever ends the ride state: the next roll-off has its minutes of network again
        if (on == hxRiding && !again) return
        hxRiding = on
        Drop.rideState = on
        try { sendBroadcast(Intent(if (on) "io.hammerhead.hx.intent.action.RIDE_START" else "io.hammerhead.hx.intent.action.RIDE_STOP")) } catch (e: Exception) { Recorder.rec("err hx $e") }
        Recorder.rec("hx ride ${if (on) "start rolled=${departure.rolledS}" else "stop"}")
    }

    /**
     * "Sync now" from the ride menu, for example to fetch a route that was just published. Not while the bike moves.
     * While standing, the ROM's ride state may still be on (it outlasts the last movement by five minutes) and Wi-Fi off
     * with it. It is ended here, so that Wi-Fi comes back, and the sync waits for the network ([SyncFlow]). Riding on
     * says "start" again after ten seconds. Without a network the stop is sent even when we count no ride as on: it costs
     * nothing, and the ROM's state cannot be read back.
     */
    fun syncNow(how: String) {
        val moving = Live.state.value.moving
        val online = Drop.online()
        val press = Drop.flow.press(android.os.SystemClock.elapsedRealtime(), moving, hxRiding)
        Recorder.rec("sync now $how ${press.name.lowercase().replace('_', '-')} moving=${if (moving) 1 else 0} hx=${if (hxRiding) 1 else 0} online=${if (online) 1 else 0}")
        // A sync is at work already. It may be a look at the manifest that sends no log ([FetchCadence]), so a full one is queued
        // behind it, and the menu cell stays busy until that one's logs have gone. Behind a full sync it finds nothing left to do.
        if (press == SyncFlow.Press.ALREADY) { Drop.request("menu", manual = true); return }
        if (press != SyncFlow.Press.START && press != SyncFlow.Press.START_AFTER_RIDE_STOP) return
        if (hxRiding || !online) hxRide(false, again = true)
        Drop.request("menu", manual = true)
    }

    /** Something happened (a button, the screen coming on, the cable): wake up if asleep and restart the idle clock. */
    fun poke() { lastActiveAt = System.currentTimeMillis(); cadence.active(android.os.SystemClock.elapsedRealtime()); motionTouched(); if (Live.asleep.value) wake()
        // Somebody is using the Karoo: a sensor that was linked and is missing is searched for at once.
        if (::sensors.isInitialized) sensors.nudge("button") }

    /**
     * After [IDLE_SLEEP_MS] with no movement, pedalling or button press the Karoo is not being ridden: switch the
     * radios and GPS off and let the screen and the processor sleep. [PowerOff] follows when no ride is open.
     */
    private fun sleep(why: String = "after ${IDLE_SLEEP_MS / 60000} min idle") {
        Recorder.rec("sleep $why")
        powerOffLook()
        armMotion(System.currentTimeMillis())
        Recorder.flush()
        hxRide(false)       // Wi-Fi back on for the upload
        Live.asleep.value = true
        sensors.forgetBike()
        radarLink(radarLink.end("sleep"))
        Drop.request("sleep")   // takes its own wake lock before ours is released below: the sync finishes, then the Karoo sleeps
        asleepMark()
        // Armed to wake on movement: the ROM must not power the Karoo off meanwhile ([SleepHold]). It is told "ride" again only
        // once the sync above is through, because in its ride state it keeps Wi-Fi off, and before the processor is let go.
        // Our wake lock is kept until then, five minutes at most should the sync never report back.
        hold.sleep(motion.armed, lastMovingAt + NEW_RIDE_AFTER_MS)
        val gen = ++sleepGen
        var let = false
        val letGo = Runnable { if (!let && gen == sleepGen && Live.asleep.value) { let = true; holdAfterSync(); try { wakeLock?.release() } catch (e: Exception) {} } }
        if (motion.armed) { Drop.after { main.post(letGo) }; main.postDelayed(letGo, 5 * 60_000L) }
        // If the radar was still linked, its light-off has just been queued: give Bluetooth a moment to send it.
        val finish = { sensors.stop(); if (!motion.armed) try { wakeLock?.release() } catch (e: Exception) {}; Unit }
        AntDebug.stop()
        Di2Ble.stop()
        try { gpsListener?.let { (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(it) } } catch (e: Exception) {}
        if (sensors.radarLinked) main.postDelayed({ if (Live.asleep.value) finish() }, 1500) else finish()
        otaNapArm()
        offTries = 0; offIn(offDueIn())
    }

    // --- Waking by itself when the bike moves again in a ride that is not over ([MotionWake]; `motion …` lines).
    private val motion = MotionWake(NEW_RIDE_AFTER_MS)
    private val motionSensor by lazy { try { (getSystemService(Context.SENSOR_SERVICE) as SensorManager).getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) } catch (e: Exception) { null } }
    private val motionListener = object : android.hardware.TriggerEventListener() {
        override fun onTrigger(e: android.hardware.TriggerEvent?) {
            val now = System.currentTimeMillis()
            val (act, text) = if (Live.asleep.value) motion.motion(now, charging()) else MotionWake.Act.NONE to "ignored awake"
            if (act == MotionWake.Act.WAKE) wake("motion $text")
            else { Recorder.rec("motion $text"); Recorder.flush(); if (motion.armed && Live.asleep.value) requestMotion() }
        }
    }
    private fun charging(): Boolean = try { (registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0 } catch (e: Exception) { false }
    private fun requestMotion(): Boolean = try { motionSensor?.let { (getSystemService(Context.SENSOR_SERVICE) as SensorManager).requestTriggerSensor(motionListener, it) } == true } catch (e: Exception) { false }
    /** Going to sleep: with a ride open, ask to be woken by movement. */
    private fun armMotion(now: Long) {
        val text = motion.sleep(now, lastMovingAt, charging())
        Recorder.rec("motion $text" + if (motion.armed && !requestMotion()) " (no sensor)" else "")
    }
    /** A button, the screen or the cable woke it: nothing waits for movement any more. */
    private fun motionTouched() {
        if (motion.armed) try { motionSensor?.let { (getSystemService(Context.SENSOR_SERVICE) as SensorManager).cancelTriggerSensor(motionListener, it) } } catch (e: Exception) {}
        motion.touched()
    }
    /** The screen on, as a button would turn it on (the pages keep it on from there). */
    @Suppress("DEPRECATION")
    private fun screenOn() { try { (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "ride:screen").acquire(3000) } catch (e: Exception) { Recorder.rec("err screen $e") } }

    // --- The ROM is kept in its ride state while a sleep is armed to wake on movement ([SleepHold]; `hx ride hold|release`).
    private val hold = SleepHold()
    private var sleepGen = 0
    private val holdAlarm by lazy { android.app.PendingIntent.getBroadcast(this, 0, Intent("dev.karooride.HOLD_END").setPackage(packageName), android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT) }
    private fun hxSay(on: Boolean) { try { sendBroadcast(Intent(if (on) "io.hammerhead.hx.intent.action.RIDE_START" else "io.hammerhead.hx.intent.action.RIDE_STOP")) } catch (e: Exception) { Recorder.rec("err hx $e") } }
    private fun holdAfterSync() {
        val now = System.currentTimeMillis()
        if (hold.synced(now) != SleepHold.Do.HOLD) return
        hxSay(true)
        // Exact, and delivered from doze: once the ride has stood two hours the ROM gets its "no ride" back within seconds and
        // may power off. Android 12 grants SCHEDULE_EXACT_ALARM to an app that declares it; if refused, the inexact kind may be
        // minutes late, which does no harm.
        val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
        val exact = try { am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, hold.until, holdAlarm); true } catch (e: Exception) { try { am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, hold.until, holdAlarm) } catch (e2: Exception) { Recorder.rec("err hold alarm $e2") }; false }
        Recorder.rec("hx ride hold min=${(hold.until - now) / 60_000}${if (exact) "" else " inexact"}"); Recorder.flush()
    }
    private fun holdRelease(why: String) {
        hxSay(false)
        try { (getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager).cancel(holdAlarm) } catch (e: Exception) {}
        Recorder.rec("hx ride release $why"); Recorder.flush()
    }
    private val holdEnd = object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { if (hold.alarm(System.currentTimeMillis()) == SleepHold.Do.RELEASE) holdRelease("ride-stood-2h") } }

    // --- What the sleep cost: the fuel gauge's charge counter before and after it (`asleep s= uah_before= uah_after= hold=`).
    private var asleepAt = 0L; private var asleepUah = 0; private var asleepHeld = false
    private fun chargeUah() = try { (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) } catch (e: Exception) { 0 }
    private fun asleepMark() { asleepAt = android.os.SystemClock.elapsedRealtime(); asleepUah = chargeUah() }
    private fun asleepSay() {
        if (asleepAt == 0L) return
        Recorder.rec("asleep s=${(android.os.SystemClock.elapsedRealtime() - asleepAt) / 1000} uah_before=$asleepUah uah_after=${chargeUah()} hold=${if (hold.held) 1 else 0} charging=${if (charging()) 1 else 0}")
        asleepAt = 0L
    }

    private fun wake(why: String = "") {
        Live.asleep.value = false
        try { wakeLock?.acquire() } catch (e: Exception) {}
        Recorder.rec(if (why.isEmpty()) "wake" else "wake $why")
        try { (getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager).cancel(otaNap) } catch (e: Exception) {}
        goingOff = false; offIn(null)
        sleepGen++
        asleepSay()
        if (hold.wake() == SleepHold.Do.RELEASE) holdRelease("wake")
        // In a ride that is under way (not ended, moved in the last two hours) the distance ridden before this moment is
        // bridged ([RideEngine.onGps]).
        if (lastMovingAt != 0L && System.currentTimeMillis() - lastMovingAt < NEW_RIDE_AFTER_MS) engine.bridgeNextFix()
        Drop.request("wake")
        startGps()
        AntDebug.start(this)
        try { Di2Ble.start(this) } catch (e: Exception) {}
    }

    /**
     * The light sensor sets the screen's brightness ([Backlight], through MainActivity) and is recorded (`lux <value>`, at most
     * every 10 s). It does not choose day or night, [chooseDayNight] does. Registered while the screen is on (see the
     * screen receiver in onCreate). It reports changes only, at most a few a second.
     */
    private fun startLight() {
        try {
            val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
            var loggedAt = 0L
            stopSensor(lightListener)
            val listener = object : SensorEventListener {
                override fun onSensorChanged(e: SensorEvent) {
                    val t = System.currentTimeMillis()
                    if (!bench.running) Live.backlight.lux(android.os.SystemClock.elapsedRealtime(), e.values[0])
                    if (Live.asleep.value || t - loggedAt < 10_000) return
                    loggedAt = t; Recorder.rec("lux %.0f".format(Locale.US, e.values[0]))
                }
                override fun onAccuracyChanged(s: Sensor?, a: Int) {}
            }
            lightListener = listener
            sm.registerListener(listener, sm.getDefaultSensor(Sensor.TYPE_LIGHT), SensorManager.SENSOR_DELAY_NORMAL)
        } catch (e: Exception) { Recorder.rec("err light $e") }
    }

    /**
     * Day or night ([Live.night]) from where the sun stands over the last GPS fix, or over home before the first one.
     * Not from the light sensor: that goes to night indoors and flaps several times a minute in a doorway.
     */
    private val dayNight = DayNight()
    private fun chooseDayNight(now: Long) {
        val s = Live.state.value
        val fixed = s.lat != 0.0 || s.lon != 0.0
        // Neither a fix yet nor a place in Setup.kt: day, as it starts.
        val at = if (fixed) Place(s.lat, s.lon) else setup.home ?: return
        val elevation = Sun.elevationDeg(now, at.lat, at.lon)
        val first = dayNight.night == null
        val night = dayNight.update(elevation)
        if (first || night != Live.night.value) { Live.night.value = night; Recorder.rec("ui ${if (night) "night" else "day"} sun=%.1f".format(Locale.US, elevation)) }
    }

    private val tick = object : Runnable {
        override fun run() {
            // Late by seconds: something held the main thread, and with it the pages, the buttons and every sensor ([Stall]).
            val began = android.os.SystemClock.uptimeMillis()
            Stall.line(nextTickAt, began, lastTickMs)?.let { Recorder.rec(it) }
            // The wall clock was set under us: logged, and the sensors' silence is not counted across the step ([ClockWatch]).
            clockWatch.step(System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime()).let { if (it != 0L) { Recorder.rec("clock step ms=$it"); try { sensors.clockStepped(it) } catch (e: Exception) {} } }
            try { step() } catch (e: Exception) { Recorder.rec("err tick $e") } finally { Recorder.flushIfDue() }
            // Ticks are counted as seconds of ride time, so schedule them on the clock, not "1 s after the last one finished".
            val now = android.os.SystemClock.uptimeMillis()
            lastTickMs = now - began
            if (nextTickAt == 0L || now - nextTickAt > 5000) nextTickAt = now
            nextTickAt += 1000
            main.postAtTime(this, nextTickAt)
        }
    }

    private var lastTickMs = 0L
    private val clockWatch = ClockWatch()

    private fun step() {
        ticks++
        val now = System.currentTimeMillis()
        // No log file covers two days (see Recorder.rotateAfterMs): a new one begins after a day, between rides, awake or
        // asleep; in the middle of a ride (moved in the last five minutes) only after 40 h.
        Recorder.rotateAfterMs = if (lastMovingAt != 0L && now - lastMovingAt < HX_STOP_AFTER_MS) 40 * 3600_000L else 24 * 3600_000L
        chooseDayNight(now)
        if (Live.asleep.value) return
        if (ticks % PowerOffWatch.EVERY_TICKS == 0) powerOffLook()
        if (ticks % 30 == 0) Live.charging.value = charging()      // the broadcasts above are the fast path; this catches a missed one and the start
        // While the power bench runs, only its "ride" step goes through the ride loop below (with the simulator).
        if (bench.running) { bench.tick(); if (bench.state?.ride != true) return }
        val before = Live.state.value
        // Somebody is riding: the bike moves ([Motion]: GPS drift indoors is not movement) or the cranks turn.
        val there = before.moving || before.power10s > 0 || before.cadence > 0 || simSpeed > 0
        if (there) lastActiveAt = now
        // Woken by motion ([MotionWake]): riding within a minute, or back to sleep. The idle clock and the screen wait for that.
        if (motion.proving) {
            when (motion.tick(now, before.moving || before.power10s > 0 || before.cadence > 0)) {
                MotionWake.Act.CONFIRMED -> { lastActiveAt = now; Recorder.rec("motion confirmed after=${motion.provingS(now)}s"); screenOn() }
                MotionWake.Act.SLEEP_AGAIN -> { sleep("again no ride"); return }
                else -> {}
            }
        } else if (now - lastActiveAt > IDLE_SLEEP_MS) { sleep(); return }
        if (engine.bridgedM >= 0) { Recorder.rec("motion bridged m=${engine.bridgedM.toInt()}"); engine.bridgedM = -1.0 }
        if (ticks % 600 == 0) Drop.request("timer")   // every 10 min while awake; Drop itself refuses while moving
        val up = android.os.SystemClock.elapsedRealtime()
        Drop.flow.tick(up)
        // Looking for a new manifest while it matters: every minute while the rider gets ready, every half minute in the
        // first minutes of a ride, while the network is still there ([FetchCadence]; `drop poll` lines).
        if (Drop.flow.view.ready) {
            cadence.tick(up, before.moving, hxRiding, Drop.fetchedElapsed, Drop.flow.view.busy) { Drop.online() }?.let { Drop.poll(it.name.lowercase()) }
            val what = cadence.mode.name.lowercase() + if (cadence.offline) " offline" else ""
            if (what != cadenceLogged) { cadenceLogged = what; Recorder.rec("drop poll mode=$what") }
        }
        offerTick(up, before.moving)
        sensors.moving = before.moving
        sensors.tick()
        trainerTick(now)
        // Standing, for the Di2's Bluetooth link: no movement and no pedalling, and without a GPS fix no movement for a minute.
        if (!bench.running) Di2Ble.tick(now, !before.moving && before.cadence == 0 && simSpeed <= 0 && (before.hasFix || now - lastMovingAt > 60_000), sensors.bike)
        if (simSpeed > 0) simulate(now)
        if (now - vehiclesAt > 3000) { vehicles = emptyList(); road.silent() }
        Live.roadSure.value = now - vehiclesAt <= 3000 && !road.unsure(now)
        // The tail light: the mode for day or night, written on connecting and when it changes; logged as `light <mode> <why>`.
        if (!bench.running) radarLink(radarLink.tick(now, before.moving && simSpeed <= 0, indoor))
        light.tick(now, sensors.radarSession, Live.night.value, vehicles.isNotEmpty(), before.moving)?.let { (mode, why) ->
            if (sensors.writeLight(mode)) { light.written(now, sensors.radarSession, mode); Recorder.rec("light ${mode.name} $why") } else light.failed(now)
        }
        val prev = Live.state.value
        // Ten seconds of continuous movement is riding; a GPS twitch at a desk is not. A ride that has stood two hours is ended
        // as soon as that is known (start-up, waking, the two-hour mark), before anything of the next one is counted. Ended only
        // when the next ride is recognised, it would take that ride's first ten seconds and their distance with it.
        when (bounds.tick(now, prev.moving)) {
            RideBounds.Act.END_STALE -> endStaleRide(now)
            RideBounds.Act.FORGET -> engine.reset()      // a twitch outside a ride leaves nothing on the ride clock
            RideBounds.Act.NONE -> {}
        }
        if (movingStreak >= 10) { Drop.movedAt = now; Drop.rode() }
        // Tell the ROM when a ride is on (see hxRide). After the block above, because ending a stale ride also says stop.
        // Not in a ride's first three minutes of movement: until then Wi-Fi stays on, for a route published late ([Departure]).
        if (departure.tick(riding = movingStreak >= 10, stoodLong = lastMovingAt == 0L || now - lastMovingAt > HX_STOP_AFTER_MS, fetching = Drop.flow.view.busy)) hxRide(true)
        else if (hxRiding && lastMovingAt != 0L && now - lastMovingAt > HX_STOP_AFTER_MS) hxRide(false)
        val (index, off) = if (prev.hasFix && !indoor) route.locate(prev.lat, prev.lon, engine.distanceM) else -1 to 0
        if (ticks % 30 == 5 && !altitudeCalibrated) Recorder.rec("calib check fix=${prev.hasFix} moving=${prev.moving} dist=${engine.distanceM.toInt()} index=$index off=$off acc=${prev.gpsAccuracyM} alt=${engine.altitudeM}")
        // While standing at the route's start before the ride, keep taking its elevation as the truth: the barometer
        // drifts with the weather over a day plugged in.
        if (prev.hasFix && !prev.moving && ticks % 30 == 5 && engine.distanceM < 150 && route.size > 0 && index in 0..20 && off < 40 && prev.gpsAccuracyM < 15 && !engine.altitudeM.isNaN()) {
            engine.calibrateAltitude(route.ele[index].toDouble())
            if (!altitudeCalibrated) Recorder.rec("altitude calibrated to route ${route.ele[index]}")
            altitudeCalibrated = true
        }
        values[Role.HR] = if (prev.heartRate > 0) "${prev.heartRate} bpm" else ""
        values[Role.POWER] = "${prev.power10s} W"
        values[Role.RADAR] = if (vehicles.isEmpty()) "clear" else "${vehicles.size} behind"
        val battery = (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        powerFallback.tick(now)?.let { Recorder.rec(it) }
        if (setup.powerOver == PedalRadio.ANT) {
            antOnly.tick(now, prev.moving)?.let { Recorder.rec(it) }
            // How much of each open channel arrives: once a minute, every ten seconds while the ride's power is gone.
            for (n in AntPower.devices) AntPower.rate(n)?.tick(now, n, !antOnly.live && prev.moving, if (antOnly.live) "ant" else "none")?.let { Recorder.rec(it) }
            if (ticks % 15 == 7) AntDebug.keepPower()
        } else
        if (AntPower.device != 0) AntPower.rate(AntPower.device)?.tick(now, AntPower.device, powerFallback.bleSilent(now), powerFallback.src.name.lowercase())?.let { Recorder.rec(it) }
        // While the broadcast carries the ride's power the power meter counts as connected, whatever its Bluetooth link does.
        val covered = powerFallback.covering(now)
        val status = sensors.status(values).map { if (covered && it.role == Role.POWER.label && !it.connected) it.copy(connected = true, value = "${prev.power10s} W over ANT+") else it }
        val state = engine.tick(now, clockFormat.format(Date(now)), battery, status, vehicles, Recorder.lines, index, off)
        // A second counted as riding without a usable GPS fix, on the cranks alone (RideEngine.tick). Logged once a second,
        // because no `gps` line says it; tools/ride/ride.py counts it like a moving fix.
        if (engine.movingBlind) Recorder.rec("nofix pwr=${engine.powerNow} cad=${state.cadence}")
        val cue = if (index >= 0) route.nextCue(index) else null
        gears.tick(now)   // the derailleur stops broadcasting when it sleeps
        // Announced once per approach, and only while riding along the route its own way ([Route.cueToSound]): being near a
        // turn is not enough.
        if (prev.moving) route.cueToSound(index, dev.karooride.ui.CUE_URGENT_M)?.let { sound("turn ${it.kind} ${it.name}", android.media.ToneGenerator.TONE_PROP_ACK, 200) }
        val published = (if (cue == null) state else state.copy(cueKind = cue.kind, cueName = cue.name, cueDistM = (route.dist[cue.index] - route.dist[index]).toInt(), cueIndex = cue.index))
        // One second of the chosen workout, if any, with the power meter's own reading and the ride's "moving".
        workout?.let { wo ->
            workoutEvents(wo.tick(engine.powerNow, state.moving, Zones.ftp, pedalling = engine.pedalling, heartRate = state.heartRate))
            if (wo.done) workoutOver()
        }
        val snap = workout?.snap(workoutName)
        trainerControl(now, snap, state.cadence)
        Live.state.value = withGear(published).copy(workout = snap, indoor = indoor, trainer = trainerSnap(now), offer = Live.state.value.offer)
        // The next ride is under way (ten moving seconds, so GPS wander indoors does not count): the last one's summary goes.
        if (engine.movingS >= SUMMARY_MOVING_S && Live.summary.value != null) Live.summary.value = null
        Live.bike.value = sensors.bike
        if (ticks % 10 == 0) {
            prefs.edit().putString("checkpoint", engine.checkpoint()).putLong("checkpointAt", now).putLong("lastMovingAt", lastMovingAt).apply()
            saveWorkout()
            // eta: estimated moving seconds to the end of the chosen route, as shown; logged to check the estimator against the ride.
            val eta = route.timeToGoS(index, engine.movingS)
            Recorder.rec("stat dist=%.0f moving=%d ascent=%.0f alt=%.1f pwr=%d hr=%d cad=%d bat=%d".format(Locale.US,
                engine.distanceM, engine.movingS, engine.ascentM, state.altitudeM, state.power10s, state.heartRate, state.cadence, battery) + if (eta >= 0) " eta=$eta" else "")
            // The battery's current (the fuel gauge's own, in microamps), its charge counter, and the processor time this app
            // has used so far: so that every ride says where its energy went.
            try {
                val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
                // And the screen at that moment, to compare the current with the brightness: the window's brightness (-1 = the
                // system's level), the system's setting, the light sensor's last reading (-1 = none).
                Recorder.rec("drain ua=${bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)} uah=${bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)} cpu=${android.os.Process.getElapsedCpuTime()}" +
                    " screen=${if (interactive()) "on" else "off"} bright=${MainActivity.windowBrightness.let { if (it < 0f) "-1" else "%.2f".format(Locale.US, it) }} sysb=${systemBrightnessSetting()} lux=${"%.0f".format(Locale.US, Live.backlight.luxNow)}")
            } catch (e: Exception) {}
        }
    }

    // --- The power bench ([PowerBench]; `bench …` lines). RideService puts the device into each step's state and back.
    // --- Started from adb, off the charger, with no ride open; any button ends it.
    private val benchLoad = BenchLoad()
    private var benchArmed: String? = null
    private var benchArmedUntil = 0L
    private var benchApplied: BenchState? = null
    /** Until then (elapsed time) the bench itself may have switched the screen on. */
    private var benchScreenOnBy = 0L
    private var benchMovedAt = 0L
    private val benchAlarm by lazy { android.app.PendingIntent.getBroadcast(this, 1, Intent("dev.karooride.BENCH_WAKE").setPackage(packageName), android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT) }
    private val benchWake = object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { try { wakeLock?.acquire() } catch (e: Exception) {}; if (bench.running) bench.tick() } }
    private val benchScan = object : android.bluetooth.le.ScanCallback() {}
    private fun benchScanner() = try { (getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter?.bluetoothLeScanner } catch (e: Exception) { null }
    private fun systemBrightnessSetting() = try { android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) } catch (e: Exception) { 0 }
    private fun interactive() = try { (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive } catch (e: Exception) { true }
    private fun gaugeInt(id: Int) = try { (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(id) } catch (e: Exception) { 0 }

    val bench = PowerBench(object : BenchRig {
        override fun elapsedMs() = android.os.SystemClock.elapsedRealtime()
        override fun currentUa() = gaugeInt(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        // The charge counter moves in steps of a percent of the battery (28,180 µAh). This gauge does not support the averaged
        // current (it gives Integer.MIN_VALUE), so that is left out unless it is ever a number.
        override fun gauge(): String { val avg = gaugeInt(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)
            return "uah=${gaugeInt(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)}${if (avg == Int.MIN_VALUE) "" else " avg_ua=$avg"} pct=${gaugeInt(BatteryManager.BATTERY_PROPERTY_CAPACITY)}" }
        override fun sample(): String = benchFreqs()
        override fun facts() = "screen=${if (interactive()) "on" else "off"} bright=${MainActivity.windowBrightness.let { if (it < 0f) "-1" else "%.2f".format(Locale.US, it) }} sysb=${systemBrightnessSetting()} passive=${benchPassive.also { benchPassive = 0 }} links=${try { sensors.status(values).count { it.connected } } catch (e: Exception) { 0 }} online=${if (Drop.online()) 1 else 0} cpu=${android.os.Process.getElapsedCpuTime()}"
        override fun refusal(): String? = when {
            charging() -> "charging"
            Live.asleep.value -> "asleep"
            lastMovingAt != 0L || engine.distanceM >= 1.0 || Live.state.value.moving -> "ride"
            workout != null -> "workout"
            indoor -> "indoor"
            simSpeed > 0 -> "simulation"
            Drop.flow.view.busy -> "sync"
            else -> null
        }
        override fun charging() = this@RideService.charging()
        override fun apply(state: BenchState?) = benchApply(state)
        override fun ready(state: BenchState) = (state.screen == BenchScreen.OFF) != interactive()
        override fun second(state: BenchState, second: Int) = benchSecond(state, second)
        override fun sleepFor(ms: Long) {
            val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            val at = android.os.SystemClock.elapsedRealtime() + ms
            try { am.setExactAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, benchAlarm) } catch (e: Exception) { try { am.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, benchAlarm) } catch (e2: Exception) { Recorder.rec("err bench alarm $e2"); return } }
            Recorder.flush()
            try { wakeLock?.release() } catch (e: Exception) {}
        }
        override fun wake() { try { wakeLock?.acquire() } catch (e: Exception) {}; try { (getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager).cancel(benchAlarm) } catch (e: Exception) {} }
        override fun show(view: BenchView?) { Live.bench.value = view }
        override fun clockIn(inS: Int): String = clockFormat.format(Date(System.currentTimeMillis() + inS * 1000L))
        override fun remember(on: Boolean) {
            // The bench has a log file to itself, marked as a simulation: its "ride" step looks like a ride and must not be
            // taken for one, and a real ride later the same day is in another file.
            Recorder.flush(); Recorder.rotate()
            if (on) { prefs.edit().putBoolean("bench", true).commit(); Recorder.rec("SIMULATION power bench (not a ride)") } else prefs.edit().remove("bench").commit()
        }
        override fun log(line: String) { Recorder.rec(line); if (!line.startsWith("bench ua=")) Recorder.flush() }
    })

    /** Starts the bench ([plan]: "default", "quick"); returns null, or why not (`charging`, `ride`, ...). Main thread. */
    fun benchStart(plan: String?, how: String): String? { Recorder.rec("bench asked plan=${plan ?: "default"} $how"); return bench.start(plan) }
    fun benchAbort(why: String) = bench.abort(why)

    /** Fixes that reach a passive listener: while our own GPS request is off, they come from another app's request. */
    private var benchPassive = 0
    private val benchPassiveListener = object : LocationListener {
        override fun onLocationChanged(l: Location) { if (l.provider == LocationManager.GPS_PROVIDER) benchPassive++ }
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
        @Deprecated("") override fun onStatusChanged(p: String?, s: Int, b: Bundle?) {}
    }
    /** ` f0=<kHz> f1=...`: each core's current frequency. The core this thread runs on is never seen idle. */
    private val benchFreqFiles by lazy { (0..7).map { it to java.io.File("/sys/devices/system/cpu/cpu$it/cpufreq/scaling_cur_freq") }.filter { it.second.canRead() } }
    private fun benchFreqs(): String = try { benchFreqFiles.joinToString("") { (i, f) -> " f$i=${f.readText().trim().toInt()}" } } catch (e: Exception) { "" }

    private fun benchScreenOrCable(action: String?) {
        val want = bench.state ?: return
        when (action) {
            Intent.ACTION_POWER_CONNECTED -> bench.abort("charger")
            Intent.ACTION_SCREEN_ON -> if (want.screen == BenchScreen.OFF && android.os.SystemClock.elapsedRealtime() > benchScreenOnBy) bench.abort("button")
            Intent.ACTION_SCREEN_OFF -> if (want.screen != BenchScreen.OFF && benchApplied === want && android.os.SystemClock.elapsedRealtime() > benchScreenOnBy) bench.abort("screen")
        }
    }

    private fun benchApply(to: BenchState?) {
        val from = benchApplied
        try {
            if (from == null) {
                if (to == null) return
                // Entering: everything quiet, the processor held awake by our wake lock, the ROM in its ride state (Wi-Fi off
                // as on a ride, and no power-off while the screen is dark).
                benchMovedAt = Drop.movedAt
                sensors.stop(); AntDebug.stop(); Di2Ble.stop(); stopGps(); stopSensor(baroListener); stopSensor(lightListener)
                hxSay(true)
                benchPassive = 0
                @SuppressLint("MissingPermission")
                try { (getSystemService(Context.LOCATION_SERVICE) as LocationManager).requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 0L, 0f, benchPassiveListener, Looper.getMainLooper()) } catch (e: Exception) { Recorder.rec("err bench passive $e") }
            }
            val a = from ?: BenchState()
            val b = to ?: BenchState()
            if (a.gps != b.gps) { if (b.gps) startGps() else stopGps() }
            if (a.sensors != b.sensors) { if (b.sensors) { startBaro(); startLight() } else { stopSensor(baroListener); stopSensor(lightListener) } }
            if (a.ble != b.ble) {
                when (a.ble) { BenchBle.SCAN_BALANCED, BenchBle.SCAN_FAST -> try { benchScanner()?.stopScan(benchScan) } catch (e: Exception) {}; BenchBle.NORMAL -> sensors.stop(); BenchBle.OFF -> {} }
                if (b.ble == BenchBle.SCAN_BALANCED || b.ble == BenchBle.SCAN_FAST) try {
                    // As [Sensors] scans: filtered by the known addresses, balanced, or low-latency as in its first half minute.
                    val filters = Role.values().flatMap { it.devices }.mapNotNull { it.ble }.map { android.bluetooth.le.ScanFilter.Builder().setDeviceAddress(it).build() }
                    val mode = if (b.ble == BenchBle.SCAN_FAST) android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY else android.bluetooth.le.ScanSettings.SCAN_MODE_BALANCED
                    benchScanner()?.startScan(filters, android.bluetooth.le.ScanSettings.Builder().setScanMode(mode).build(), benchScan)
                } catch (e: Exception) { Recorder.rec("err bench scan $e") }
            }
            if (a.ant != b.ant) when (b.ant) {
                BenchAnt.OFF -> { AntDebug.setOutdoor(false); AntDebug.stop() }
                BenchAnt.SCAN -> { AntDebug.setOutdoor(false); AntDebug.start(this) }
                BenchAnt.SEARCH -> { AntDebug.setOutdoor(true); AntDebug.start(this) }
            }
            // Wi-Fi is the ROM's: it is on outside its ride state. Only with the screen on: dark and outside the ride state the
            // ROM would power off.
            if ((a.wifi == BenchWifi.OFF) != (b.wifi == BenchWifi.OFF)) hxSay(b.wifi == BenchWifi.OFF)
            if (a.cpuPct != b.cpuPct) benchLoad.set(b.cpuPct)
            if (!a.ride && b.ride) { simM = 0.0; simSpeed = 7.0 }
            if (a.ride && !b.ride) benchRideOver()
            if (to != null && a.screen == BenchScreen.OFF && b.screen != BenchScreen.OFF && !interactive()) { benchScreenOnBy = android.os.SystemClock.elapsedRealtime() + 10_000; screenOn() }
            if (to != null && a.page != b.page || to != null && from == null) Live.state.value = benchPageState(b.page, 0)
        } catch (e: Exception) { Recorder.rec("err bench apply $e") }
        benchApplied = to
        if (to == null && from != null) {
            // Leaving: normal operation, as after a wake.
            benchLoad.set(0)
            try { (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(benchPassiveListener) } catch (e: Exception) {}
            Live.state.value = RideEngine.ZERO
            hxRiding = true; hxRide(false)
            try { wakeLock?.acquire() } catch (e: Exception) {}
            Live.backlight.reset()
            startGps(); startBaro(); if (interactive()) startLight()
            AntDebug.start(this)
            try { Di2Ble.start(this) } catch (e: Exception) {}
            if (!interactive()) screenOn()
            poke()
        }
    }

    /** The simulated ride of the bench's "ride" step leaves nothing behind: no totals, no track, no checkpoint. */
    private fun benchRideOver() {
        simSpeed = 0.0; simM = 0.0
        engine.reset(); synchronized(track) { track.clear() }
        lastMovingAt = 0L; movingStreak = 0; Drop.movedAt = benchMovedAt
        route.forget()
        departure.reset()
        prefs.edit().remove("checkpoint").remove("lastMovingAt").commit()
        Live.state.value = RideEngine.ZERO
    }

    /** What the pages draw in the bench's page steps: a ride's numbers, standing still or changing every second. */
    private fun benchPageState(page: BenchPage, n: Int): RideState = when (page) {
        BenchPage.BENCH, BenchPage.RIDE -> RideEngine.ZERO
        BenchPage.RIDE_STATIC -> RideState(moving = false, lat = BENCH_PLACE.lat, lon = BENCH_PLACE.lon)
        BenchPage.RIDE_1HZ -> RideState(moving = false, lat = BENCH_PLACE.lat, lon = BENCH_PLACE.lon, power10s = 180 + (n * 7) % 90, heartRate = 130 + n % 25, cadence = 85 + n % 6,
            speedKmh = 28.0 + (n % 10) * 0.3, elapsedS = 3600 + n, distanceKm = 30.0 + n * 0.008)
        BenchPage.MAP -> RideState(moving = false, lat = BENCH_PLACE.lat + n * 7.0 / 110_540.0, lon = BENCH_PLACE.lon, headingDeg = 0.0, power10s = 180 + (n * 7) % 90, distanceKm = 30.0 + n * 0.007)
    }

    private val benchPad = "bench pad " + "x".repeat(75)
    private fun benchSecond(state: BenchState, second: Int) {
        try {
            if (state.page == BenchPage.RIDE_1HZ || state.page == BenchPage.MAP) Live.state.value = benchPageState(state.page, second)
            if (state.ble == BenchBle.NORMAL && !state.ride) { sensors.moving = false; sensors.tick() }
            // Each line is 100 bytes with its time and line end.
            repeat(state.recorderBps / 100) { Recorder.rec(benchPad) }
            if (state.wifi == BenchWifi.LOOK && second % 60 == 5) { Recorder.rec("bench look online=${if (Drop.online()) 1 else 0}"); Drop.poll("bench") }
        } catch (e: Exception) { Recorder.rec("err bench second $e") }
    }

    private fun withGear(s: RideState): RideState { val g = gears.gear
        return s.copy(gear = g?.rear ?: -1, gearCount = g?.rearCount ?: 0, gearFront = if (g?.twoBy == true) g.front else -1, gearFrontCount = if (g?.twoBy == true) g.frontCount else 0, gearLink = gears.link) }

    /** Picks the ride back up after a crash or restart, unless the last checkpoint is hours old. */
    private fun restore() {
        lastMovingAt = prefs.getLong("lastMovingAt", 0); Drop.movedAt = lastMovingAt
        val saved = prefs.getString("checkpoint", null)
        // Totals without a ride under way (never ten seconds of continuous movement) are GPS twitches: not restored.
        if (saved != null && lastMovingAt != 0L) { engine.restore(saved); altitudeCalibrated = engine.distanceM >= 150; Recorder.rec("restored checkpoint lastMoving=${(System.currentTimeMillis() - lastMovingAt) / 1000}s ago $saved") }
        else Recorder.rec("new ride")
    }

    /**
     * Ends the ride: marks it in the log (tools/ride/ride.py cuts rides at these marks), remembers its totals in case
     * it turns out not to be over, and starts the next one from zero.
     */
    fun endRide(why: String) {
        if (engine.distanceM < 50 && engine.movingS < 30) return                  // nothing worth calling a ride
        // The workout goes with the ride it was ridden in. One chosen after that ride last moved (while it had not yet stood
        // its two hours) is meant for the next ride: an automatic end leaves it, as it leaves the route.
        if (Routes.endsWithRide(why, prefs.getLong("workoutChosenAt", 0L), lastMovingAt)) stopWorkout("ride")
        hxRide(false)
        Recorder.rec("ride end ($why) dist=${engine.distanceM.toInt()} moving=${engine.movingS} ascent=${engine.ascentM.toInt()} descent=${engine.descentM.toInt()}")
        // Ended by hand: the summary is shown until a button is pressed or the bike moves. Nobody watches an end by the
        // two-hour rule, so that shows nothing.
        if (why == "button") Live.summary.value = engine.summary(System.currentTimeMillis(), Zones.ftp)
        prefs.edit().putString("previous", engine.checkpoint()).putLong("previousEndedAt", System.currentTimeMillis())
            .remove("checkpoint").remove("lastMovingAt").commit()
        engine.reset(); synchronized(track) { track.clear() }
        route.forget()
        // A finished ride takes its route with it: the next ride starts with none, not with the last one's. Continuing the
        // ride brings the route back.
        val ridden = prefs.getString("route", "") ?: ""
        prefs.edit().putString("previousRoute", ridden).apply()
        if (ridden.isNotEmpty() && Routes.endsWithRide(why, prefs.getLong("routeChosenAt", 0L), lastMovingAt)) chooseRoute("")
        lastMovingAt = 0L; movingStreak = 0
        // Ended by hand: the radar is let go. Not when a stale ride is ended automatically as the next one begins.
        if (!why.startsWith("after")) radarLink(radarLink.end("ride end"))
        sensors.forgetBike()
        Recorder.flush()
        // The sync that follows is shown in the menu's SYNC cell like one asked for there: waiting for Wi-Fi, uploading, done.
        val shown = why == "button" && !Live.state.value.moving && Drop.flow.ended(android.os.SystemClock.elapsedRealtime(), SyncFlow.END_WAIT_MS)
        Drop.request("end", manual = shown)
    }

    /** The ride under way has stood for [NEW_RIDE_AFTER_MS]: it is over, and the next one starts from zero. */
    private fun endStaleRide(now: Long) {
        endRide("after ${(now - lastMovingAt) / 60000} min standing")
        // Too little to be called a ride (endRide left it alone): then it is not carried into the next one either.
        if (lastMovingAt != 0L) { engine.reset(); lastMovingAt = 0L; movingStreak = 0; prefs.edit().remove("checkpoint").remove("lastMovingAt").apply() }
    }

    /** The ride that was last ended, as "26.1 km · 1:41" for the menu, or null if there is none to go back to. */
    fun previousRide(): String? {
        val p = prefs.getString("previous", null)?.split(",") ?: return null
        return try { "%.1f km · %s".format(p[0].toDouble() / 1000, formatElapsed(p[1].toInt()).substringBeforeLast(':')) } catch (e: Exception) { null }
    }

    /** Undoes an end (by button, or by the 2-hour rule): the previous ride's totals are added to what has been ridden since. */
    fun continuePrevious() {
        val saved = prefs.getString("previous", null) ?: return
        engine.add(saved)
        Live.summary.value = null
        Recorder.rec("ride continue-previous $saved now dist=${engine.distanceM.toInt()} moving=${engine.movingS}")
        // The ride is under way again from now: the two hours of standing that would end it are counted from here.
        lastMovingAt = System.currentTimeMillis()
        prefs.edit().remove("previous").remove("previousEndedAt").putString("checkpoint", engine.checkpoint()).putLong("lastMovingAt", lastMovingAt).commit()
        val was = prefs.getString("previousRoute", "") ?: ""
        if (was.isNotEmpty() && (prefs.getString("route", "") ?: "").isEmpty()) chooseRoute(was)
        Recorder.flush()
    }

    fun newRide() = endRide("button")

    private val SUMMARY_MOVING_S = 10

    // --- The chosen route. Routes come from the server or the USB cable ([Routes]). The rider picks one in the ride menu and
    // it is remembered across restarts. No route is followed that was not chosen.
    private var loadedRoute = "?"          // id and content version of the route in memory

    /** The routes on the Karoo changed, or are read for the first time. Any thread. Returns how many there are. */
    fun routesChanged(): Int {
        val list = try { Routes.list() } catch (e: Exception) { emptyList() }
        Live.routes.value = list
        main.post { loadChosen() }
        return list.size
    }

    // --- A route that has just arrived is offered on the ride pages ([RouteOffers]). It takes a press, it is never automatic.
    private val offers = RouteOffers()
    private fun offerTick(up: Long, moving: Boolean) { val o = offers.at(up, moving); if (o != Live.state.value.offer) Live.state.value = Live.state.value.copy(offer = o) }

    /** A fetch brought routes that were not here before ([ids]). Any thread. */
    fun routesArrived(ids: List<String>) {
        if (ids.isEmpty()) return
        main.post {
            val up = android.os.SystemClock.elapsedRealtime()
            val known = Live.routes.value.filter { it.id in ids }.map { RouteOffer(it.id, it.name, it.distanceM, it.climbM) }
            offers.arrived(up, known)
            val o = offers.at(up, Live.state.value.moving)
            Recorder.rec("route arrived n=${ids.size} moving=${if (Live.state.value.moving) 1 else 0} offer=${if (o != null) 1 else 0}")
            offerTick(up, Live.state.value.moving)
        }
    }

    /**
     * The right hood button or bottom-right pressed on a ride page while an offer is shown ([offerShown]): the route is
     * chosen. False: nothing to take.
     */
    fun takeOffer(by: String): Boolean {
        if (!Live.state.value.offerShown()) return false
        val id = offers.take(android.os.SystemClock.elapsedRealtime()) ?: return false
        Recorder.rec("ui route offer take $by")
        chooseRoute(id)
        return true
    }

    /** Called by the picker; "" means no route. */
    fun chooseRoute(id: String) { offers.clear(); offerTick(android.os.SystemClock.elapsedRealtime(), Live.state.value.moving); prefs.edit().putString("route", id).putLong("routeChosenAt", System.currentTimeMillis()).apply(); loadChosen() }

    private fun loadChosen() {
        val id = prefs.getString("route", "") ?: ""
        val key = id + "@" + (Routes.version(id) ?: "")
        if (key == loadedRoute) return
        // A newer version of the route being ridden waits until the bike stands.
        if (Live.state.value.moving && loadedRoute.startsWith("$id@")) return
        loadedRoute = key
        Thread {
            val r = try { Routes.load(id) } catch (e: Throwable) { Route.EMPTY }       // a long route is a second of parsing: not on the main thread
            r.climbs           // worked out here, not when the page first asks
            main.post {
                if (loadedRoute != key) return@post
                route.forget(); route = r
                Live.routeId.value = if (r.size > 1) id else ""
                Recorder.rec("route chosen points=${r.size} cues=${r.cues.size} m=${r.lengthM.toInt()}")
            }
        }.start()
    }

    // --- The workout. Planned workouts come from the server or the USB cable ([Workouts]); the rider picks one, or none, in
    // the ride menu. [WorkoutEngine] runs it. Here it gets its data, its sounds, its log lines (`wo …`) and is kept across
    // a restart. File format: docs/workouts-format.md.
    private var workout: WorkoutEngine? = null
    private var workoutName = ""

    /** The workouts on the Karoo changed, or are read for the first time. Any thread. */
    fun workoutsChanged(): Int { val list = Workouts.list(); Live.workouts.value = list; return list.size }

    /**
     * Which variant of the workout is ridden follows from the hardware, never from a menu: the outside steps on the road,
     * the inside ones and [WorkoutPolicy.TRAINER] on the trainer.
     */
    private fun onTheRoad() = !indoor

    /** Called by the picker. Begins at the first step, whatever has been ridden so far. */
    fun chooseWorkout(info: WorkoutInfo): Boolean {
        val text = Workouts.text(info) ?: return false
        val w = Workouts.parse(text) ?: return false
        stopWorkout("other")
        return beginWorkout(w, text)
    }

    /** Starts [w] from its first step, in the variant and under the policy of what is being ridden now. */
    private fun beginWorkout(w: Workout, text: String): Boolean {
        val road = onTheRoad()
        workout = WorkoutEngine(w.steps(road), if (road) WorkoutPolicy.OUTDOOR else WorkoutPolicy.TRAINER); workoutName = w.name
        Live.workoutId.value = w.id
        // A copy of the file is kept with the ride: the workout goes on if the file is withdrawn or changed meanwhile.
        prefs.edit().putString("workout", text).putBoolean("workoutRoad", road).putString("workoutCheckpoint", workout!!.checkpoint()).putLong("workoutChosenAt", System.currentTimeMillis()).apply()
        val steps = workout!!.steps
        Recorder.rec("wo chosen id=${w.id} variant=${w.variant(road)} steps=${steps.size} s=${steps.sumOf { it.s }} ftp=${Zones.ftp}")
        steps.first().let { val (lo, hi) = it.target(0); if (!workout!!.gated(0)) Recorder.rec("wo start n=1 type=${it.type} s=${it.s} lo=${Math.round(lo * Zones.ftp)} hi=${Math.round(hi * Zones.ftp)} by=clock") else Recorder.rec("wo ready n=1") }
        Live.state.value = Live.state.value.copy(workout = workout?.snap(workoutName))
        return true
    }

    private fun workoutEvents(events: List<WorkoutEngine.Ev>) {
        var changed = false
        for (ev in events) {
            if (ev.log.isNotEmpty()) { Recorder.rec("wo ${ev.log}"); changed = true }
            Sounds.forWorkout(ev.kind)?.let { sound(it) }
        }
        if (changed) saveWorkout()
    }
    /**
     * Saves the workout's place, and when it last moved on. A workout that has not advanced for [NEW_RIDE_AFTER_MS] is
     * over, like a ride that has stood that long. Without this, one chosen and never ridden would still be running the
     * next day, because no ride began whose end could take it along.
     */
    private fun saveWorkout() {
        val wo = workout ?: return
        val now = System.currentTimeMillis(); val cp = wo.checkpoint()
        if (cp != prefs.getString("workoutCheckpoint", null)) prefs.edit().putString("workoutCheckpoint", cp).putLong("workoutProgressAt", now).apply()
        else if (workoutStale(now)) { Recorder.rec("wo stale, no progress for ${(now - workoutProgressAt()) / 60000} min"); stopWorkout("stale") }
    }
    private fun workoutProgressAt() = maxOf(prefs.getLong("workoutProgressAt", 0L), prefs.getLong("workoutChosenAt", 0L))
    private fun workoutStale(now: Long) = now - workoutProgressAt() > NEW_RIDE_AFTER_MS
    private fun redraw() { Live.state.value = Live.state.value.copy(workout = workout?.snap(workoutName)) }

    /** The trainer page's ±: every target of the workout a percent up or down, between 50 and 130 %. */
    fun workoutIntensity(by: Int) {
        val wo = workout ?: return
        val pct = (Math.round(wo.intensity * 100).toInt() + by).coerceIn(50, 130)
        wo.intensity = pct / 100.0
        Recorder.rec("wo intensity pct=$pct"); saveWorkout(); redraw()
    }
    /** The trainer page's pause: stops the workout's clock and lets the trainer go; pressed again, it runs on. */
    fun workoutPause() {
        val wo = workout ?: return
        wo.paused = !wo.paused
        Recorder.rec("wo ${if (wo.paused) "pause" else "unpause"} n=${wo.index + 1} at=${wo.t} by=karoo"); saveWorkout(); redraw()
    }
    /** Indoors, with nothing chosen: the one press that starts the workout planned for today. False if there is none. */
    fun startToday(): Boolean {
        val today = java.time.LocalDate.now().toString()
        val info = Live.workouts.value.firstOrNull { it.plannedDate == today } ?: return false
        return chooseWorkout(info)
    }

    // --- The trainer ([Trainer], ANT+ FE-C). When it is what is being pedalled, the bike is the trainer bike and the ride is
    // indoors: decided here, once a second, from what the hardware does. Nothing is sent to the trainer unless a workout
    // is running indoors ([TrainerControl]).
    private val control = TrainerControl()
    @Volatile private var reading: TrainerReading? = null
    @Volatile private var trainerHeldW = -1
    private var trainerHeard = false
    private var trainerLinkedAt = 0L        // the last tick it was linked: what "lost for" counts from (the radio zeroes Trainer.lastHeardAt when it gives the link up)
    private var indoor = false
    /** Whether the ride is on the trainer, and what the trainer's cranks say to the bike choice ([IndoorRule]). */
    private val indoorRule = IndoorRule()
    private var awaitStatus = false

    private fun startTrainer() {
        Trainer.onReading = { r, s ->
            reading = r
            trainerHeldW = if (s.commandId == FeC.TARGET_POWER && s.commandStatus == 0 && !s.commandTargetW.isNaN()) Math.round(s.commandTargetW).toInt() else -1
            // The trainer refuses: 2 = not supported, 3 = rejected (page 71). Then steering is given up at once.
            if (s.commandId == FeC.TARGET_POWER && (s.commandStatus == 2 || s.commandStatus == 3) && control.mode == TrainerControl.Mode.ERG) main.post { control.refused(); Recorder.rec("trainer noerg why=refused") }
        }
        Trainer.onDelivered = { ok -> main.post { controlDelivered(ok); if (ok && awaitStatus) { awaitStatus = false; Trainer.ask(FeC.COMMAND_STATUS) } } }
    }

    private fun trainerLinked(now: Long) = Trainer.lastHeardAt != 0L && now - Trainer.lastHeardAt < Trainer.LOST_AFTER_MS

    /**
     * Whether this ride is on the trainer ([IndoorRule]). It is when the trainer's own cranks turn: the same test a
     * power meter on the road passes ([BikeChooser]), so a trainer that is merely switched on nearby decides nothing.
     * Once indoors, only GPS movement that leads away from where the trainer stands ends it. Power pedals fitted to the
     * trainer bike turn with the trainer: they are the same cranks and change nothing.
     */
    private fun trainerTick(now: Long) {
        val linked = trainerLinked(now)
        val r = reading?.takeIf { linked }
        if (linked) { trainerHeard = true; trainerLinkedAt = now }
        val count = indoorRule.trainer(now, r?.cadence ?: 0, r?.power ?: 0, engine.gpsMoving)
        // While the trainer is pedalled on the spot it is the bike, whatever power pedals turn with it.
        sensors.chooser.onTheSpot = if (indoorRule.onTheSpot) Trainer.BIKE else null
        if (count != null) sensors.pedalled(Trainer.BIKE, Trainer.NAME, now, count)
        val s = Live.state.value
        if (indoorRule.decide(sensors.bike, sensors.chooser.settled, s.hasFix, s.lat, s.lon)) {
            indoor = indoorRule.indoor; engine.indoor = indoor; Live.indoor.value = indoor
            // The power now comes from another meter: readings of the two are not mixed.
            engine.powerSourceChanged()
            Recorder.rec("indoor ${if (indoor) "on" else "off"}")
            // On the trainer the log holds every page of the conversation, and once what the trainer says it can do.
            Trainer.verbose = indoor
            if (indoor) Trainer.ask(FeC.CAPABILITIES)
            if (!indoor) sensors.forgetBike()
            // A workout chosen before the pedalling showed which bike this is: the same one again from its start, in the right variant.
            workout?.takeIf { it.elapsedS < 60 }?.let { prefs.getString("workout", null)?.let { text -> Workouts.parse(text)?.let { w -> workoutEvents(workout!!.stop("other")); beginWorkout(w, text) } } }
        }
        if (indoor && r != null) engine.onTrainer(now, r.power, r.cadence, r.speedMs)
        // What the trainer measured, once a second while it is ridden: the indoor ride's record.
        if (r != null && (indoor || r.cadence > 0 || r.power > 0))
            Recorder.rec("trainer pwr=%d cad=%d spd=%.2f st=%d fl=%d".format(Locale.US, maxOf(r.power, 0), maxOf(r.cadence, 0), if (r.speedMs.isNaN()) 0.0 else r.speedMs, r.feState, r.targetFlag) + if (control.toldW >= 0) " tgt=${control.toldW}" else "")
    }

    /** One second of [TrainerControl]: the workout's target to the trainer while its clock runs indoors, and nothing otherwise. */
    private fun trainerControl(now: Long, snap: WorkoutSnap?, cadence: Int) {
        val want = snap?.takeIf { indoor && it.running && it.phase == WorkoutEngine.Phase.RUN }?.ergTarget
        val page = control.tick(want, Zones.ftp, cadence, trainerLinked(now)) ?: return
        val what = if (control.mode == TrainerControl.Mode.ERG) "erg=${control.toldW}" else "free"
        if (Trainer.send(page, what)) awaitStatus = control.mode == TrainerControl.Mode.ERG else controlDelivered(false)
    }

    /** The result of the last page sent; logs a line when steering is given up for now. */
    private fun controlDelivered(ok: Boolean) {
        val was = control.mode
        control.delivered(ok)
        if (control.mode == TrainerControl.Mode.NO_ERG && was != TrainerControl.Mode.NO_ERG) Recorder.rec("trainer noerg why=fails")
    }

    private fun trainerSnap(now: Long): TrainerSnap? {
        if (!trainerHeard) return null
        val linked = trainerLinked(now)
        return TrainerSnap(linked, control.mode, control.toldW, if (linked) trainerHeldW else -1, reading?.targetFlag ?: 0, if (linked) 0 else ((now - trainerLinkedAt) / 1000).toInt().coerceIn(0, 35999))
    }

    /** The last step is finished: the pages go back to normal and the ride goes on. */
    private fun workoutOver() { workout = null; Live.workoutId.value = ""; prefs.edit().remove("workout").remove("workoutCheckpoint").remove("workoutRoad").remove("workoutProgressAt").apply() }

    /** Gives the workout up (the menu's switch, another workout chosen, the ride ended). */
    fun stopWorkout(why: String) { val wo = workout ?: return; workoutEvents(wo.stop(why)); workoutOver(); redraw() }

    /**
     * A start button was pressed ([by]: karoo, hood, touch). True if it did something; then the page's own action for
     * that button is skipped.
     */
    fun workoutGo(by: String): Boolean { val wo = workout ?: return false; val evs = wo.go(by); workoutEvents(evs); if (evs.isNotEmpty()) redraw(); return evs.isNotEmpty() }
    fun workoutSkip() { val wo = workout ?: return; workoutEvents(wo.skip()); if (wo.done) workoutOver(); redraw() }
    fun workoutRestart() { val wo = workout ?: return; workoutEvents(wo.restart()); redraw() }

    /** After a crash or a restart: the same workout at the same second of the same step, from the copy kept with the ride. */
    private fun restoreWorkout() {
        val text = prefs.getString("workout", null) ?: return
        val saved = prefs.getString("workoutCheckpoint", null)
        val w = Workouts.parse(text)
        val road = prefs.getBoolean("workoutRoad", true)
        val wo = w?.let { WorkoutEngine(it.steps(road), if (road) WorkoutPolicy.OUTDOOR else WorkoutPolicy.TRAINER) }
        if (w == null || wo == null || saved == null || !wo.restore(saved) || wo.done) { workoutOver(); return }
        if (workoutStale(System.currentTimeMillis())) { Recorder.rec("wo not restored id=${w.id}: no progress for ${(System.currentTimeMillis() - workoutProgressAt()) / 60000} min"); workoutOver(); return }
        workout = wo; workoutName = w.name; Live.workoutId.value = w.id
        Recorder.rec("wo restored id=${w.id} n=${wo.index + 1} at=${wo.t} phase=${wo.phase.name.lowercase(Locale.US)}")
    }

    override fun onDestroy() {
        Recorder.rec("service destroyed"); Recorder.flush(); sensors.stop(); instance = null
        // Stop whatever would go on running beside a successor in the same process: the one-second step (it would checkpoint
        // this instance's totals over the new one's), GPS, the wake lock.
        main.removeCallbacks(tick)
        try { gpsListener?.let { (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(it) } } catch (e: Exception) {}
        try { wakeLock?.release() } catch (e: Exception) {}
        super.onDestroy()
    }
}
