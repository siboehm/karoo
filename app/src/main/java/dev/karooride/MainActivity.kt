package dev.karooride

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.karooride.ui.ClimbPage
import dev.karooride.ui.DataPage
import dev.karooride.ui.Day
import dev.karooride.ui.MAP_ZOOMS
import dev.karooride.ui.MapPage
import dev.karooride.ui.Night

/**
 * The pages. Buttons (Karoo 3): top-left previous page, top-right next page, bottom-right acts on the page
 * (map: zoom), bottom-left on the map switches between heading-up and north-up. Day or night follows the sun
 * ([Live.night]); at night the screen is also dimmed to [NIGHT_BRIGHTNESS].
 * Touch only matters on the map: drag to move it, tap to zoom or recentre. Holding bottom-right opens the ride menu
 * (ui/Menu.kt): there and in the route picker the top buttons move the cursor, bottom-right chooses, bottom-left goes back.
 */
class MainActivity : ComponentActivity() {
    private val page = mutableStateOf(0)
    private val zoom = mutableStateOf(1)
    private val northUp = mutableStateOf(false)
    /** Three pages on the road, two on the trainer ([RideState.indoor]); which set is up follows the hardware. */
    private val pages get() = if (Live.state.value.indoor) dev.karooride.ui.INDOOR_PAGES else dev.karooride.ui.PAGES
    private var wasIndoor = false

    companion object {
        /**
         * The window's brightness at night, of the panel's full brightness. With the night pages (black, nothing big
         * lit) a fifth is meant to be easy to read in the dark without lighting up the rider's face. Not yet judged on
         * the device after dark.
         */
        const val NIGHT_BRIGHTNESS = 0.2f
        /** The window's brightness as last set here: 0..1, or -1 for the system's level. The power bench logs it with every step. */
        @Volatile var windowBrightness = -1f
        /** Called by RideService (on the main thread) when the right hood-top D-Fly button advances the page. */
        @Volatile var onHoodNext: (() -> Unit)? = null
    }

    /** The system's own brightness setting as a fraction of full, or 1 if it cannot be read. */
    private fun systemBrightness(): Float = try { android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f } catch (e: Exception) { 1f }

    private var systemBrightnessRead = 0f
    private var systemBrightnessAt = 0L
    /** The window's brightness as last written to the log (`ui brightness`): a level the screen stayed at, not the steps of a ramp. */
    private var brightnessLogged = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

    /**
     * Sets the window's brightness: the bench's fixed level in a bench step; otherwise what [Backlight] makes of the
     * light sensor, over the system's own setting as the floor. With the sensor silent, at night and indoors that is
     * the system's level with no override.
     */
    private fun applyBrightness() {
        val bench = Live.bench.value
        val night = Live.night.value
        var settled = true
        val want = when (bench?.screen) {
            BenchScreen.NIGHT -> NIGHT_BRIGHTNESS; BenchScreen.HALF -> 0.5f; BenchScreen.FULL -> 1f
            BenchScreen.SYSTEM, BenchScreen.OFF -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            null -> {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - systemBrightnessAt >= 2000 || systemBrightnessAt == 0L) { systemBrightnessRead = systemBrightness(); systemBrightnessAt = now }
                val system = systemBrightnessRead
                val backlight = Live.backlight
                val level = backlight.tick(now, floor = system, night = night, moving = Live.state.value.moving)
                backlight.takeLog()?.let { Recorder.rec("backlight $it") }
                settled = !backlight.ramping
                when {
                    level > system -> level
                    // Night must never be brighter than day. A usual system level by day is low (15 of 255), and the night level
                    // (0.2) drew 23 mA more than that: setting it blindly would brighten the screen. So at night the screen is
                    // dimmed only when the system level is above the night level.
                    night && system > NIGHT_BRIGHTNESS -> NIGHT_BRIGHTNESS
                    else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
            }
        }
        windowBrightness = want
        if (window.attributes.screenBrightness != want) window.attributes = window.attributes.apply { screenBrightness = want }
        if (settled && want != brightnessLogged) { brightnessLogged = want; Recorder.rec("ui brightness " + if (want >= 0f) "$want" else "system") }
    }

    /** While the pages are up: [Backlight] is asked twice a second, and ten times a second while it is moving the level. */
    private val brightHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val brightTick = object : Runnable { override fun run() {
        applyBrightness()
        brightHandler.postDelayed(this, if (Live.bench.value == null && Live.backlight.ramping) Backlight.STEP_MS else Backlight.IDLE_MS)
    } }
    override fun onResume() { super.onResume(); brightHandler.removeCallbacks(brightTick); brightHandler.post(brightTick) }
    override fun onPause() { brightHandler.removeCallbacks(brightTick); super.onPause() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        startForegroundService(Intent(this, RideService::class.java))
        // The right hood-top D-Fly button (via RideService, on the main thread) advances one page, exactly like
        // the top page button. A static hook rather than a broadcast: the Karoo is API 32, where the
        // RECEIVER_NOT_EXPORTED registerReceiver overload does not exist.
        // ... unless a route that has just arrived stands on offer on the page: then the press takes it (RideService.takeOffer).
        onHoodNext = { if (!menu.value && !picker.value && !workoutPicker.value && RideService.instance?.takeOffer("hood") != true) turn(1) }
        // The offline maps of the Karoo's region if we may read them; otherwise the small bundled map, if there is one.
        // Copies of Hammerhead's files live in our own folder (their folder is not readable by other apps).
        if (MapTiles.instance == null) MapTiles.instance = MapTiles.open(java.io.File(getExternalFilesDir(null), "maps")) ?: MapTiles.open(java.io.File("/sdcard/offline"))
        if (MapTiles.instance == null) MapData.loadAsync(applicationContext)
        Recorder.rec("map source " + if (MapTiles.instance != null) "mapsforge" else "none on the Karoo (files/maps)")
        setContent {
            val state = Live.state.value
            val palette = if (Live.night.value) Night else Day
            // Awake: the screen never times out. Asleep (long idle): let the system switch it off.
            // The power bench ([PowerBench]) has the screen while it runs: off for its dark steps, at the level of each screen step.
            val bench = Live.bench.value
            val asleep = Live.asleep.value || bench?.screen == BenchScreen.OFF
            androidx.compose.runtime.SideEffect { if (asleep) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            // The bench's steps and day or night (both read above) take effect at once; the light sensor's say comes with [brightTick].
            androidx.compose.runtime.SideEffect { applyBrightness() }
            // Pages change with the top buttons only, not by swiping. Touch is for the map: drag moves it, tap zooms.
            // The page set follows the hardware: on the trainer two pages, and the first of them when it changes.
            val indoorNow = state.indoor
            androidx.compose.runtime.SideEffect { if (indoorNow != wasIndoor) { wasIndoor = indoorNow; page.value = 0; pan.value = null; Recorder.rec("ui page ${if (indoorNow) 5 else 0}") } }
            // What a sync brings shows where the rider is looking: a picker that is open takes the new list in place, and the menu
            // stays up while a sync it started is at work and for its usual time after each step of it.
            val sync = Live.sync.value
            val routesNow = Live.routes.value; val workoutsNow = Live.workouts.value
            androidx.compose.runtime.SideEffect {
                if (picker.value && routesNow !== pickerFrom) refreshPicker()
                if (workoutPicker.value && workoutsNow !== workoutsFrom) refreshWorkoutPicker()
                if (sync.phase != syncPhaseSeen) { syncPhaseSeen = sync.phase; if (sync.phase != SyncPhase.IDLE && menu.value && !picker.value && !workoutPicker.value) menuStays() }
                if (menu.value && sync.busy && !beating) { beating = true; window.decorView.postDelayed(beatTick, BEAT_MS) }
            }
            val wall = System.currentTimeMillis()
            val summary = Live.summary.value
            if (bench != null) dev.karooride.ui.BenchFrame(bench, onTap = { RideService.instance?.benchAbort("touch") }) {
                when (bench.page) {
                    BenchPage.MAP -> MapPage(state, palette, zoom.value, northUp.value, MapData.loaded, RideService.route, 1, MapTiles.instance)
                    else -> DataPage(state, palette, 0)
                }
            } else
            Box(Modifier.pointerInput(page.value) {
                if (page.value == 1) detectDragGestures { _, d -> if (!menu.value && !Live.state.value.indoor) panBy(d.x, d.y, size.width.toFloat()) }
            }.pointerInput(Unit) { detectTapGestures { if (page.value == 1 && !menu.value && !Live.state.value.indoor) { if (pan.value != null) recentre() else act() } } }) {
                if (picker.value) dev.karooride.ui.RoutePicker(state, palette, pickerRows.value, pickerAt.value, Live.routeId.value, pickerRef,
                    fresh = freshRoutes(sync, wall), fetching = sync.busy,
                    onTap = { row -> RideService.instance?.chooseRoute(pickerRows.value.getOrNull(row)?.id ?: ""); Recorder.rec("ui route pick row=$row touch"); RideService.instance?.poke(); closeMenu() },
                    onScroll = { by -> val n = pickerRows.value.size; if (n > 0) pickerAt.value = (pickerAt.value + by).coerceIn(0, n - 1); RideService.instance?.poke(); stayOpen() },
                    onBack = { picker.value = false })
                else if (workoutPicker.value) dev.karooride.ui.WorkoutPicker(state, palette, workoutRows.value, workoutAt.value, Live.workoutId.value, today(),
                    fresh = if (sync.fresh.any { sync.isFresh(it, wall) }) sync.fresh else emptySet(), fetching = sync.busy,
                    onTap = { row -> RideService.instance?.poke(); chooseWorkout(row, "touch") },
                    onScroll = { by -> val n = workoutRows.value.size; if (n > 0) workoutAt.value = (workoutAt.value + by).coerceIn(0, n - 1); RideService.instance?.poke(); stayOpen() },
                    onBack = { workoutPicker.value = false })
                else if (menu.value) dev.karooride.ui.RideMenu(state, palette, menuAt.value, routeNow(), RideService.instance?.previousRide(), Live.routes.value.size, Live.muted.value, sync,
                    today = Live.workouts.value.firstOrNull { it.plannedDate == today() }, workoutCount = Live.workouts.value.size, beat = beat.value,
                    onTap = { item -> menuAt.value = item; RideService.instance?.poke(); menuAct(item, "touch") }, onBack = { closeMenu() }) else
                if (summary != null) Box(Modifier.pointerInput(Unit) { detectTapGestures { closeSummary("touch") } }) {
                    dev.karooride.ui.EndPage(state, palette, summary, sync, java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(summary.endedAt)))
                } else
                if (state.indoor) {
                    // The trainer's pages (ui/IndoorUi.kt). Today's workout is read once for its profile.
                    val today = Live.workouts.value.firstOrNull { it.plannedDate == today() }
                    val plan = androidx.compose.runtime.remember(today?.id, today?.file) { today?.let { Workouts.text(it)?.let(Workouts::parse) } }
                    if (page.value == 0) dev.karooride.ui.IndoorPage(state, palette, today, plan, 0, onGo = { indoorGo() }) else dev.karooride.ui.IndoorResults(state, palette, 1)
                } else
                when (page.value) {
                    0 -> DataPage(state, palette, 0, onGo = { RideService.instance?.workoutGo("touch") })
                    1 -> MapPage(state, palette, zoom.value, northUp.value, MapData.loaded, RideService.route, 1, MapTiles.instance, pan = pan.value)
                    else -> ClimbPage(state, palette, RideService.route, 2)
                }
            }
        }
    }

    /** Map centre after dragging, or null while following the rider. Lapses 15 s after the last touch. */
    private val pan = mutableStateOf<DoubleArray?>(null)
    private val unpan = Runnable { recentre() }
    private fun recentre() { window.decorView.removeCallbacks(unpan); if (pan.value == null) return; pan.value = null; Recorder.rec("ui map recentre") }
    private fun panBy(dxPx: Float, dyPx: Float, widthPx: Float) {
        val s = Live.state.value
        if (pan.value == null && s.lat == 0.0 && s.lon == 0.0) return     // no position yet: nothing to drag away from (and no "ui map drag" line for every movement of the finger)
        val c = pan.value ?: doubleArrayOf(s.lat, s.lon).also { Recorder.rec("ui map drag") }
        val scale = widthPx / MAP_ZOOMS[zoom.value]                       // pixels per metre
        val h = if (northUp.value || s.headingDeg.isNaN()) 0.0 else Math.toRadians(s.headingDeg)
        val a = dxPx / scale; val b = -dyPx / scale
        val east = a * Math.cos(h) + b * Math.sin(h); val north = -a * Math.sin(h) + b * Math.cos(h)
        pan.value = doubleArrayOf(c[0] - north / 110_540.0, c[1] - east / (111_320.0 * Math.cos(Math.toRadians(c[0]))))
        window.decorView.removeCallbacks(unpan); window.decorView.postDelayed(unpan, 15_000)
    }

    private val menu = mutableStateOf(false)
    private val menuAt = mutableStateOf(dev.karooride.ui.MenuItem.ROUTE)
    /** The menu closes by itself, but not under a sync that was started from it: that one is being watched. */
    private val closeMenuLater: Runnable = Runnable { if (menu.value && !picker.value && !workoutPicker.value && Live.sync.value.busy) menuStays() else closeMenu() }
    private var syncPhaseSeen = SyncPhase.IDLE
    /** While the menu is open over a sync at work, the SYNC cell's arrow moves a step every [BEAT_MS]: seen to be alive between two chunks. */
    private val beat = mutableStateOf(1)
    private var beating = false
    private val beatTick: Runnable = object : Runnable { override fun run() {
        if (menu.value && Live.sync.value.busy) { beat.value++; window.decorView.postDelayed(this, BEAT_MS) } else { beating = false; beat.value = 1 }
    } }
    private val BEAT_MS = 300L
    private fun menuStays() { window.decorView.removeCallbacks(closeMenuLater); window.decorView.postDelayed(closeMenuLater, 10_000) }
    private fun openMenu() { menu.value = true; menuAt.value = menuItems().first(); Recorder.rec("ui menu open"); menuStays() }
    /** The route as the menu should show it: read with [Live.routeId], so that switching it off redraws the menu at once. */
    private fun routeNow(): Route = if (Live.routeId.value.isEmpty()) Route.EMPTY else RideService.route
    private fun menuItems() = dev.karooride.ui.menuItems(routeNow().size > 1, RideService.instance?.previousRide() != null, dev.karooride.ui.canEndRide(Live.state.value),
        workoutOn = Live.state.value.workout != null, workouts = Live.workouts.value.isNotEmpty(), sync = Live.sync.value.ready)
    private fun menuMove(by: Int) { val items = menuItems(); menuAt.value = items[(items.indexOf(menuAt.value).coerceAtLeast(0) + by + items.size) % items.size]; menuStays() }
    /** Does what the cursor is on. The two switches leave the menu open, showing their new state; the rest leave it. */
    private fun menuAct(item: dev.karooride.ui.MenuItem, how: String = "button") {
        if (item !in menuItems()) return
        Recorder.rec("ui menu ${item.name.lowercase()} $how")
        when (item) {
            dev.karooride.ui.MenuItem.ROUTE -> if (routeNow().size > 1) { RideService.instance?.chooseRoute(""); Recorder.rec("ui route off"); menuStays() } else openPicker()
            dev.karooride.ui.MenuItem.OTHER_ROUTE -> openPicker()
            dev.karooride.ui.MenuItem.WORKOUT -> if (Live.state.value.workout != null) { RideService.instance?.stopWorkout("menu"); menuStays() } else openWorkoutPicker()
            dev.karooride.ui.MenuItem.WORKOUT_AGAIN -> { RideService.instance?.workoutRestart(); closeMenu() }
            dev.karooride.ui.MenuItem.WORKOUT_SKIP -> { RideService.instance?.workoutSkip(); closeMenu() }
            dev.karooride.ui.MenuItem.SOUND -> { RideService.instance?.setMuted(!Live.muted.value); menuStays() }
            dev.karooride.ui.MenuItem.SYNC -> { RideService.instance?.syncNow(how); menuStays() }
            dev.karooride.ui.MenuItem.CONTINUE -> { RideService.instance?.continuePrevious(); closeMenu() }
            dev.karooride.ui.MenuItem.END -> { RideService.instance?.endRide("button"); closeMenu() }
        }
    }
    private fun closeMenu() { if (menu.value) Recorder.rec("ui menu close"); menu.value = false; picker.value = false; workoutPicker.value = false; window.decorView.removeCallbacks(closeMenuLater) }

    // The route picker, a second screen of the ride menu. Rows are ordered once, when it opens, from where the rider is.
    private val picker = mutableStateOf(false)
    private val pickerRows = mutableStateOf<List<RouteInfo?>>(emptyList())
    private val pickerAt = mutableStateOf(0)
    private var pickerRef: DoubleArray? = null
    private var pickerFrom: List<RouteInfo>? = null          // the list the rows were made from
    /** Ids of the routes the last fetch brought new, while that is news ([SyncView.isFresh]). */
    private fun freshRoutes(sync: SyncView, now: Long): Set<String> = sync.fresh.filter { it.startsWith("route/") && sync.isFresh(it, now) }.map { it.removePrefix("route/").removeSuffix(".json") }.toSet()
    private fun openPicker() {
        val s = Live.state.value
        pickerRef = if (s.hasFix) doubleArrayOf(s.lat, s.lon) else null
        pickerFrom = Live.routes.value
        pickerRows.value = listOf<RouteInfo?>(null) + RouteOrder.order(Live.routes.value, pickerRef)
        // The cursor starts on the route being ridden. With none on, and a route that has only just arrived, on that one:
        // it is most likely what the picker was opened for, and would be hard to find in a long list.
        val fresh = freshRoutes(Live.sync.value, System.currentTimeMillis())
        val newest = if (Live.routeId.value.isEmpty()) pickerRows.value.indexOfFirst { it != null && it.id in fresh } else -1
        pickerAt.value = if (newest >= 0) newest else pickerRows.value.indexOfFirst { (it?.id ?: "") == Live.routeId.value }.coerceAtLeast(0)
        picker.value = true
        stayOpen()
        Recorder.rec("ui route picker open routes=${pickerRows.value.size - 1}")
        // Opened standing, with Wi-Fi, and the list some minutes old: look for a newer one meanwhile. It arrives in place.
        Drop.requestIfStale("picker")
    }
    /** The routes changed under the open picker (a sync): the new list, in the same order from the same place, the cursor still on the route it was on. */
    private fun refreshPicker() {
        val on = pickerRows.value.getOrNull(pickerAt.value)?.id
        pickerFrom = Live.routes.value
        pickerRows.value = listOf<RouteInfo?>(null) + RouteOrder.order(Live.routes.value, pickerRef)
        pickerAt.value = if (on == null) 0 else pickerRows.value.indexOfFirst { it?.id == on }.let { if (it >= 0) it else pickerAt.value.coerceIn(0, pickerRows.value.size - 1) }
        Recorder.rec("ui route picker refreshed routes=${pickerRows.value.size - 1}")
    }
    // The planned workouts, the menu's other second screen: today's first. Each file is read once, here, for its profile.
    private val workoutPicker = mutableStateOf(false)
    private val workoutRows = mutableStateOf<List<Pair<WorkoutInfo, Workout?>>>(emptyList())
    private val workoutAt = mutableStateOf(0)
    private fun today() = java.time.LocalDate.now().toString()
    private var workoutsFrom: List<WorkoutInfo>? = null
    private fun openWorkoutPicker() {
        workoutsFrom = Live.workouts.value
        workoutRows.value = Workouts.order(Live.workouts.value, today()).map { it to Workouts.text(it)?.let(Workouts::parse) }.filter { it.second != null }
        if (workoutRows.value.isEmpty()) return
        workoutAt.value = 0
        workoutPicker.value = true
        stayOpen()
        Recorder.rec("ui workout picker open workouts=${workoutRows.value.size}")
        Drop.requestIfStale("picker")
    }
    /** As [refreshPicker], for the planned workouts. With none left the picker gives way to the menu. */
    private fun refreshWorkoutPicker() {
        val on = workoutRows.value.getOrNull(workoutAt.value)?.first?.id
        workoutsFrom = Live.workouts.value
        workoutRows.value = Workouts.order(Live.workouts.value, today()).map { it to Workouts.text(it)?.let(Workouts::parse) }.filter { it.second != null }
        if (workoutRows.value.isEmpty()) { workoutPicker.value = false; return }
        workoutAt.value = workoutRows.value.indexOfFirst { it.first.id == on }.let { if (it >= 0) it else workoutAt.value.coerceIn(0, workoutRows.value.size - 1) }
        Recorder.rec("ui workout picker refreshed workouts=${workoutRows.value.size}")
    }
    /**
     * Starts the workout in row [row]. It begins at its warm-up; if the ride has been going for five minutes that
     * may be behind the rider already, so the menu stays, with the cursor on "next step": one press skips the warm-up,
     * and going back leaves it in.
     */
    private fun chooseWorkout(row: Int, how: String = "button") {
        val info = workoutRows.value.getOrNull(row)?.first ?: return
        Recorder.rec("ui workout pick row=$row $how")
        if (RideService.instance?.chooseWorkout(info) != true) { closeMenu(); return }
        val w = Live.state.value.workout
        if (w != null && w.step.type == "warmup" && Live.state.value.elapsedS >= 300) { workoutPicker.value = false; menuAt.value = dev.karooride.ui.MenuItem.WORKOUT_SKIP; menuStays() }
        else closeMenu()
    }
    private fun workoutPickerKey(keyCode: Int) {
        val n = workoutRows.value.size
        stayOpen()
        when (keyCode) {
            KeyEvent.KEYCODE_NAVIGATE_PREVIOUS -> workoutAt.value = (workoutAt.value - 1 + n) % n
            KeyEvent.KEYCODE_NAVIGATE_NEXT -> workoutAt.value = (workoutAt.value + 1) % n
            KeyEvent.KEYCODE_BACK -> workoutPicker.value = false
            KeyEvent.KEYCODE_NAVIGATE_IN -> chooseWorkout(workoutAt.value)
        }
    }

    /** Browsing the picker takes longer than glancing at the menu: every action there gives it another 30 s. */
    private fun stayOpen() { window.decorView.removeCallbacks(closeMenuLater); window.decorView.postDelayed(closeMenuLater, 30_000) }

    private fun pickerKey(keyCode: Int) {
        val n = pickerRows.value.size
        stayOpen()
        when (keyCode) {
            KeyEvent.KEYCODE_NAVIGATE_PREVIOUS -> pickerAt.value = (pickerAt.value - 1 + n) % n
            KeyEvent.KEYCODE_NAVIGATE_NEXT -> pickerAt.value = (pickerAt.value + 1) % n
            KeyEvent.KEYCODE_BACK -> picker.value = false
            KeyEvent.KEYCODE_NAVIGATE_IN -> { RideService.instance?.chooseRoute(pickerRows.value.getOrNull(pickerAt.value)?.id ?: ""); Recorder.rec("ui route pick row=${pickerAt.value}"); closeMenu(); return }
        }
        window.decorView.removeCallbacks(closeMenuLater); window.decorView.postDelayed(closeMenuLater, 30_000)   // choosing takes longer than the menu's 10 s
    }

    private fun turn(by: Int) { page.value = (page.value + by + pages) % pages; pan.value = null
        // How long the button press takes to reach the screen: time until the second frame after the change is on its way.
        val t0 = System.nanoTime(); val to = page.value
        android.view.Choreographer.getInstance().postFrameCallback { android.view.Choreographer.getInstance().postFrameCallback { Recorder.rec("ui page $to drawn after ${(System.nanoTime() - t0) / 1_000_000} ms") } }
        Recorder.rec("ui page ${if (Live.state.value.indoor) 5 + page.value else page.value}") }

    /** Bottom-right on the trainer: with no workout on, start today's; with one on, pause it or let it run again. */
    private fun indoorGo() { val service = RideService.instance ?: return; if (Live.state.value.workout != null) service.workoutPause() else service.startToday() }

    private fun act() {
        if (Live.state.value.indoor) { indoorGo(); return }
        // While an interval can be started (READY, on hold, the last minute of a recovery) this button starts it, on every page.
        if (RideService.instance?.workoutGo("karoo") == true) return
        // While a route that has just arrived is on offer in the strip, it takes it.
        if (RideService.instance?.takeOffer("karoo") == true) return
        when (page.value) {
            1 -> if (pan.value != null) recentre() else zoom.value = (zoom.value + 1) % MAP_ZOOMS.size
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_POWER) return super.onKeyDown(keyCode, event)
        // While the power bench runs every button ends it, and does nothing else.
        if (Live.bench.value != null) { if (event.repeatCount == 0) { Recorder.rec("key ${KeyEvent.keyCodeToString(keyCode)} bench"); RideService.instance?.benchAbort("button") }; benchKey = true; return true }
        if (benchKey && event.repeatCount > 0) return true          // the press that ended it, still held
        benchKey = false
        // A new press of bottom-right starts clean, whatever became of the last one (a release that never arrived).
        if (keyCode == KeyEvent.KEYCODE_NAVIGATE_IN && event.repeatCount == 0) heldIn = false
        // Holding bottom-right opens the ride menu; in it the top buttons move the cursor, bottom-right chooses and bottom-left leaves.
        if (keyCode == KeyEvent.KEYCODE_NAVIGATE_IN && !menu.value && !heldIn && (event.isLongPress || event.repeatCount >= 8)) { heldIn = true; openMenu(); return true }
        // The screen at a ride's end: any button takes it away, and does nothing else (its release and its hold neither).
        if (Live.summary.value != null && !menu.value) { if (event.repeatCount == 0 && !heldIn) closeSummary("button"); summaryKey = true; return true }
        if (summaryKey && event.repeatCount > 0) return true
        summaryKey = false
        if (picker.value || workoutPicker.value) {
            // Holding top-left or top-right runs through the list; the other buttons act once per press.
            if (event.repeatCount == 0 || keyCode == KeyEvent.KEYCODE_NAVIGATE_PREVIOUS || keyCode == KeyEvent.KEYCODE_NAVIGATE_NEXT) { if (keyCode != KeyEvent.KEYCODE_NAVIGATE_IN || !heldIn) { if (keyCode == KeyEvent.KEYCODE_NAVIGATE_IN) heldIn = true; if (picker.value) pickerKey(keyCode) else workoutPickerKey(keyCode) } }
            RideService.instance?.poke()
            return true
        }
        if (menu.value) {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.repeatCount == 0) backDownInMenu = true
            if (event.repeatCount == 0) when (keyCode) {
                KeyEvent.KEYCODE_NAVIGATE_PREVIOUS -> menuMove(-1)
                KeyEvent.KEYCODE_NAVIGATE_NEXT -> menuMove(1)
                // Not while the hold that opened the menu is still down: that press must not also choose. And a press that
                // chooses is used up: if choosing closes the menu, its release must not act on the page underneath (zoom the
                // map, start an interval), and holding it a moment longer must not open the menu again.
                KeyEvent.KEYCODE_NAVIGATE_IN -> if (!heldIn) { heldIn = true; menuAct(menuAt.value) }
            }
            RideService.instance?.poke()
            return true
        }
        // On the trainer, with a workout on its page: the top buttons are its intensity, a percent a press (held: they run).
        val s = Live.state.value
        if (s.indoor && s.workout != null && page.value == 0 && (keyCode == KeyEvent.KEYCODE_NAVIGATE_NEXT || keyCode == KeyEvent.KEYCODE_NAVIGATE_PREVIOUS)) {
            RideService.instance?.workoutIntensity(if (keyCode == KeyEvent.KEYCODE_NAVIGATE_NEXT) 1 else -1); RideService.instance?.poke(); return true
        }
        if (event.repeatCount == 0) {
            Recorder.rec("key ${KeyEvent.keyCodeToString(keyCode)}")
            when (keyCode) {
                KeyEvent.KEYCODE_NAVIGATE_NEXT -> turn(1)
                KeyEvent.KEYCODE_NAVIGATE_PREVIOUS -> turn(-1)
                KeyEvent.KEYCODE_BACK -> if (s.indoor) turn(1) else if (page.value == 1) northUp.value = !northUp.value
                // bottom-right acts when it is let go, so that holding it (the ride menu) does not also zoom the map
            }
        }
        RideService.instance?.poke()
        return true   // nothing leaves the app by accident
    }

    private var summaryKey = false          // this press took the ride's end screen away: nothing more of it
    private fun closeSummary(how: String) { Live.summary.value = null; Recorder.rec("ui summary close $how"); RideService.instance?.poke() }
    private var benchKey = false            // this press ended the power bench: nothing more of it
    private var heldIn = false              // this press of bottom-right has done its one job (opened the menu, or chosen in it): nothing more on repeat or release
    private var backDownInMenu = false      // the press began in the menu (not in the picker, whose "back" returns here)
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_POWER) return super.onKeyUp(keyCode, event)
        if (benchKey) { benchKey = false; return true }            // the release of the press that ended the bench acts on nothing
        if (summaryKey) { summaryKey = false; heldIn = false; return true }
        if (keyCode == KeyEvent.KEYCODE_BACK) { if (menu.value && !picker.value && !workoutPicker.value && backDownInMenu) closeMenu(); backDownInMenu = false }
        if (keyCode == KeyEvent.KEYCODE_NAVIGATE_IN) { if (!heldIn && !menu.value) act(); heldIn = false }
        return true
    }

    @Deprecated("") override fun onBackPressed() {}

    override fun onDestroy() { if (onHoodNext != null) onHoodNext = null; super.onDestroy() }
}

/** Brings the app up after the Karoo boots. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        try { ctx.startForegroundService(Intent(ctx, RideService::class.java)) } catch (e: Exception) {}
        try { ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {}
    }
}
