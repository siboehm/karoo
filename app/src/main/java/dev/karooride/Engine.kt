package dev.karooride

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Turns raw sensor events into a [RideState]. Pure Kotlin (no Android), so a recorded log can be replayed
 * through it in a JVM test. All times are wall-clock milliseconds.
 *
 * The ride clock is moving time: it runs while the bike moves, and what moving is, is [Motion]'s to say (fix by
 * fix; without a usable fix the cranks say it, see [tick]). There is no start button; the raw log is the record, and
 * tools/ride/ride.py turns it into an activity afterwards.
 */
class RideEngine {
    companion object {
        val ZERO = RideState(clock = "--:--", tempC = 0, batteryPct = 0, power10s = 0, powerAvg = 0, powerNp = 0, heartRate = 0,
            cadence = 0, speedKmh = 0.0, gradePct = 0.0, distanceKm = 0.0, ascentM = 0, elapsedS = 0, altitudeM = 0.0,
            hasFix = false, moving = false)
        const val MOVING_MS = Motion.MOVING_MS
        const val ASCENT_STEP_M = 1.5
        const val GRADE_WINDOW_M = 40.0
        const val BARO_TAU_S = 3.0
        const val MAX_ACCURACY_M = Motion.MAX_ACCURACY_M
        const val POWER_GONE_MS = 15_000L
        const val BARO_PAUSE_MS = 60_000L
        const val BRIDGE_MAX_M = 500.0
        /** Lengths a [checkpoint] can have: 7 (oldest), 8 with the descent, 10 with the heart rate. Shorter ones restore with those at zero. */
        val CHECKPOINT_SIZES = setOf(7, 8, 10)
    }

    // --- accumulators (checkpointed) ---
    var distanceM = 0.0
    var movingS = 0
    var ascentM = 0.0
    var descentM = 0.0
    /** Heart rate summed over the moving seconds a strap was heard in, for the ride's average. */
    var hrSum = 0.0
    var hrSamples = 0
    var powerSum = 0.0
    var powerSamples = 0
    var np4Sum = 0.0
    var npSamples = 0

    // --- latest inputs ---
    private var lastGpsT = 0L
    private var lat = 0.0
    private var lon = 0.0
    private var speed = 0.0
    private var bearing = Double.NaN
    private var accuracy = 99.0
    private var hasFix = false
    private var hr = 0
    private var hrT = 0L
    private var watts = 0
    private var wattsT = 0L
    private var cadence = 0
    private var cadenceT = 0L
    private var lastCrankRevs = -1
    private var lastCrankTime = -1
    private var lastCrankAt = 0L

    // --- altitude ---
    private var pressure = 0.0
    private var baroAlt = Double.NaN      // smoothed, uncalibrated
    private var baroOffset = Double.NaN   // added to baroAlt to get metres above sea level
    private var ascentRef = Double.NaN
    private val profile = ArrayDeque<Pair<Double, Double>>() // (distanceM, altitudeM)
    private var grade = 0.0

    // --- power windows ---
    private val last10 = ArrayDeque<Int>()
    private val last30 = ArrayDeque<Int>()

    val altitudeM: Double get() = if (baroAlt.isNaN()) Double.NaN else baroAlt + (if (baroOffset.isNaN()) 0.0 else baroOffset)
    /** The power meter's latest reading as of the last [tick] (0 once it has gone quiet), unsmoothed: what [WorkoutEngine] is fed. */
    val powerNow: Int get() = watts

    /**
     * On the trainer: there is no GPS ride. The ride clock runs while the cranks turn, distance comes from the trainer's
     * own (virtual) speed, and nothing is climbed. Set by RideService when the trainer is the power source.
     */
    var indoor = false
    private var trainerSpeed = 0.0
    private var trainerT = 0L
    private val motion = Motion()
    /** GPS says the bike is moving ([Motion]), whatever [indoor] makes of "moving". */
    val gpsMoving: Boolean get() = speed > MOVING_MS
    /** The cranks are turning, as far as the power source says. */
    val pedalling: Boolean get() = watts > 0 || cadence > 0
    /** The second counted by the last [tick] was riding on the evidence of the cranks alone: GPS had no usable fix. */
    var movingBlind = false; private set

    /** The trainer's own reading, in place of a power meter's and of GPS speed: watts, rpm, m/s; a negative or NaN value is "not said". */
    fun onTrainer(t: Long, power: Int, cadenceRpm: Int, speedMs: Double) {
        if (power >= 0) { watts = power; wattsT = t }
        if (cadenceRpm >= 0) { cadence = cadenceRpm; cadenceT = t }
        if (!speedMs.isNaN()) { trainerSpeed = speedMs; trainerT = t }
    }

    /**
     * The pedals over ANT+ (their only radio with [PedalRadio.ANT], otherwise while their Bluetooth link is silent,
     * [PowerFallback]): watts and rpm as they stand in the page ([cadenceRpm] negative: not said). The pedals
     * measure once a second also while coasting (0 W, 0 rpm), so coasting is on the page with the next measurement;
     * silence is 0 rpm after 3.5 s and 0 W after 4.5 s ([tick]). Never beside [onPower]: RideService gives the engine one of the two.
     */
    fun onAntPower(t: Long, power: Int, cadenceRpm: Int) {
        watts = power.coerceAtLeast(0); wattsT = t
        if (cadenceRpm >= 0) { cadence = cadenceRpm; cadenceT = t }
    }

    /**
     * One fix. [speedAccMs]: the chip's own uncertainty of [speedMs] (Android's speedAccuracyMetersPerSecond), negative
     * when it states none; left out (simulation, tests) the speed is taken as exact.
     */
    fun onGps(t: Long, latitude: Double, longitude: Double, gpsAltM: Double, accM: Double, speedMs: Double, bearingDeg: Double,
              speedAccMs: Double = Motion.EXACT) {
        val dt = if (lastGpsT == 0L) 0.0 else (t - lastGpsT) / 1000.0
        // The fix's speed as far as it can be believed: 0 for a poor fix and for drift ([Motion]).
        val judged = motion.speed(t, speedMs, accM, speedAccMs)
        // The first moving fix after a sleep in mid-ride: the straight line from the last fix before it is what was ridden
        // (at least) before the Karoo woke. Not across a gap too wide to have been ridden in a few moments unseen.
        if (bridge && lastGpsT != 0L && !indoor && judged > MOVING_MS) {
            bridge = false
            val d = metres(lat, lon, latitude, longitude)
            if (d <= BRIDGE_MAX_M) { distanceM += d; bridgedM = d }
        }
        lastGpsT = t
        lat = latitude; lon = longitude; accuracy = accM; hasFix = true
        speed = judged
        if (speed > MOVING_MS) {
            bearing = bearingDeg
            if (dt > 0 && dt < 5 && !indoor) distanceM += speed * dt      // on the trainer GPS twitching is not distance
        }
        // Calibrate the barometer against GPS height while standing still with a good fix, before any riding.
        if (baroOffset.isNaN() && !baroAlt.isNaN() && accM < 8) setOffset(gpsAltM + setup.seaLevelM - baroAlt)
    }

    private var bridge = false
    /** Metres the last bridge added ([bridgeNextFix]); -1 once read. For the log. */
    var bridgedM = -1.0
    /** The Karoo woke in a ride that is under way: see [onGps]. */
    fun bridgeNextFix() { bridge = true }

    /** Sets the altitude from a known elevation (e.g. the route's start), overriding the GPS calibration. */
    fun calibrateAltitude(metres: Double) { if (!baroAlt.isNaN()) setOffset(metres - baroAlt) }

    /** A change of calibration moves the altitude in one step; that step must not be counted as climbing. */
    private fun setOffset(offset: Double) { baroOffset = offset; ascentRef = Double.NaN; profile.clear(); grade = 0.0 }

    /**
     * Barometer reading. Wind over the sensor port makes it noisy at speed (measured: 0.8 m of scatter below
     * 15 km/h, 2.1 m above 30 km/h, and a touch on the screen swings it by 12 m), and with only light smoothing
     * that noise was counted as 100 m of climbing on a descent. So: a 3 s time constant, and single readings
     * more than 3 m off are ignored.
     */
    fun onBaro(t: Long, hPa: Double) {
        pressure = hPa
        val raw = 44330.0 * (1 - (hPa / 1013.25).pow(0.1903))
        if (baroAlt.isNaN()) { baroAlt = raw; baroT = t; return }
        // After a pause in the readings (asleep the barometer is not read) the pressure is what it now is: the weather
        // in between is neither smoothed in over half a minute nor climbed (2 hPa would be 13 m of ascent).
        if (t - baroT > BARO_PAUSE_MS) { baroAlt = raw; baroT = t; baroOutliers = 0; ascentRef = Double.NaN; profile.clear(); grade = 0.0; return }
        val dt = ((t - baroT) / 1000.0).coerceIn(0.0, 5.0)
        baroT = t
        if (kotlin.math.abs(raw - baroAlt) > 3.0 && ++baroOutliers < 5) return      // a spike; five in a row is a real change
        baroOutliers = 0
        baroAlt += (1 - kotlin.math.exp(-dt / BARO_TAU_S)) * (raw - baroAlt)
    }
    private var baroT = 0L
    private var baroOutliers = 0

    fun onHeartRate(t: Long, v: ByteArray) {
        if (v.size < 2) return
        hr = if (v[0].toInt() and 1 == 0) v[1].toInt() and 0xff else if (v.size >= 3) u16(v, 1) else return
        hrT = t
    }

    /** Cycling Power Measurement (0x2A63). */
    fun onPower(t: Long, v: ByteArray) {
        if (v.size < 4) return
        val flags = u16(v, 0)
        watts = (u16(v, 2).toShort()).toInt().coerceAtLeast(0)
        wattsT = t
        var o = 4
        if (flags and 0x01 != 0) o += 1
        if (flags and 0x04 != 0) o += 2
        if (flags and 0x10 != 0) o += 6
        if (flags and 0x20 != 0 && v.size >= o + 4) {
            val revs = u16(v, o)
            val time = u16(v, o + 2)
            // The crank clock (1/1024 s, 16 bit) wraps every 64 s, so a delta after a long coast means nothing.
            if (lastCrankRevs >= 0 && t - lastCrankAt < 30_000) {
                val dRevs = (revs - lastCrankRevs) and 0xffff
                val dTime = (time - lastCrankTime) and 0xffff
                if (dRevs in 1..20 && dTime > 0) { cadence = (dRevs * 60.0 * 1024 / dTime).roundToInt().coerceIn(0, 250); cadenceT = t }
            }
            if (revs != lastCrankRevs) lastCrankAt = t
            lastCrankRevs = revs; lastCrankTime = time
        }
    }

    /**
     * The measurements that follow come from another power meter than those before ([PowerSource]: two were awake and
     * the bike was not settled yet). Nothing of the two is put together: no cadence across the two crank counts, and
     * the 10 s and 30 s windows begin again.
     */
    fun powerSourceChanged() { lastCrankRevs = -1; lastCrankTime = -1; cadence = 0; watts = 0; last10.clear(); last30.clear() }

    /** Call once a second. */
    fun tick(t: Long, clock: String, batteryPct: Int, sensors: List<SensorStatus>, vehicles: List<Vehicle>, logLines: Long,
             routeIndex: Int = -1, offRouteM: Int = 0): RideState {
        if (t - lastGpsT > 5000) { speed = 0.0; if (t - lastGpsT > 15000) hasFix = false }
        if (t - hrT > 5000) hr = 0
        // The pedals notify once a second; 4.5 s tolerates one lost packet (a 3.15 s gap was seen in a capture).
        if (t - wattsT > 4500) watts = 0
        if (t - cadenceT > 3500) cadence = 0
        if (t - trainerT > 4500) trainerSpeed = 0.0
        // Without a fix that can be believed (none for 5 s, or one of 20 m or worse, whose speed is not used) GPS cannot
        // say whether the bike moves; the cranks can. The first usable fix can come more than 100 s after the first pedal
        // stroke when the ride starts indoors: that time, its power and its climbing count; distance waits for the fix.
        val blind = !indoor && (t - lastGpsT > 5000 || accuracy >= MAX_ACCURACY_M)
        val moving = if (indoor) pedalling else if (blind) cadence > 0 else speed > MOVING_MS
        movingBlind = blind && moving
        if (indoor && moving) distanceM += trainerSpeed
        // A power meter that is gone (flat battery, lost link) is not one that reads zero: after 15 s of silence, the
        // time after which the link is dropped, its seconds stay out of the averages.
        val havePower = wattsT != 0L && t - wattsT <= POWER_GONE_MS

        last10.addLast(watts); if (last10.size > 10) last10.removeFirst()
        if (moving) {
            movingS++
            if (hr > 0) { hrSum += hr; hrSamples++ }
            if (havePower) {
                powerSum += watts; powerSamples++
                last30.addLast(watts); if (last30.size > 30) last30.removeFirst()
                if (last30.size == 30) { np4Sum += last30.average().pow(4); npSamples++ }
            }
        }

        val alt = altitudeM
        if (!alt.isNaN() && indoor) { ascentRef = alt; profile.clear(); grade = 0.0 }       // the barometer's drift over an hour indoors is not climbing
        else if (!alt.isNaN()) {
            if (ascentRef.isNaN()) ascentRef = alt
            if (moving) {
                if (alt - ascentRef >= ASCENT_STEP_M) { ascentM += alt - ascentRef; ascentRef = alt }
                else if (ascentRef - alt >= ASCENT_STEP_M) { descentM += ascentRef - alt; ascentRef = alt }
                if (movingBlind) { profile.clear(); grade = 0.0 }      // no distance, so no gradient; and none across the gap afterwards
                else {
                    profile.addLast(distanceM to alt)
                    while (profile.size > 2 && distanceM - profile[1].first >= GRADE_WINDOW_M) profile.removeFirst()
                    val (d0, a0) = profile.first()
                    if (distanceM - d0 >= GRADE_WINDOW_M / 2) grade += 0.4 * (((alt - a0) / (distanceM - d0) * 100).coerceIn(-40.0, 40.0) - grade)
                }
            } else {
                ascentRef = alt; profile.clear(); grade = 0.0
            }
        }

        return RideState(
            clock = clock, tempC = 0, batteryPct = batteryPct,
            power10s = if (last10.isEmpty()) 0 else last10.average().roundToInt(),
            powerAvg = if (powerSamples == 0) 0 else (powerSum / powerSamples).roundToInt(),
            powerNp = if (npSamples == 0) 0 else (np4Sum / npSamples).pow(0.25).roundToInt(),
            heartRate = hr, cadence = cadence, speedKmh = (if (indoor) trainerSpeed else speed) * 3.6,
            gradePct = if (abs(grade) < 0.05) 0.0 else grade,
            distanceKm = distanceM / 1000, ascentM = ascentM.roundToInt(), descentM = descentM.roundToInt(), elapsedS = movingS,
            vehicles = vehicles, altitudeM = if (alt.isNaN()) 0.0 else alt, lat = lat, lon = lon,
            // The last course is kept through a stop, so the map does not swing round when the rider halts.
            headingDeg = bearing, gpsAccuracyM = accuracy, hasFix = hasFix, moving = moving,
            sensors = sensors, routeIndex = routeIndex, offRouteM = offRouteM, logLines = logLines,
        )
    }

    /** Zeroes the ride totals; sensors, altitude calibration and position carry on. */
    fun reset() {
        distanceM = 0.0; movingS = 0; ascentM = 0.0; descentM = 0.0; hrSum = 0.0; hrSamples = 0; powerSum = 0.0; powerSamples = 0; np4Sum = 0.0; npSamples = 0
        last30.clear(); profile.clear(); ascentRef = Double.NaN
    }

    /** Adds the totals of an earlier ride (a [checkpoint] string) to this one: "that was the same ride after all". */
    fun add(saved: String) {
        val p = saved.split(","); if (p.size !in CHECKPOINT_SIZES) return
        try {
            distanceM += p[0].toDouble(); movingS += p[1].toInt(); ascentM += p[2].toDouble(); powerSum += p[3].toDouble()
            powerSamples += p[4].toInt(); np4Sum += p[5].toDouble(); npSamples += p[6].toInt()
            if (p.size >= 8) descentM += p[7].toDouble()
            if (p.size >= 10) { hrSum += p[8].toDouble(); hrSamples += p[9].toInt() }
        } catch (e: Exception) {}
    }

    /** What this ride has been so far, for the screen at its end. Read before [reset]. */
    fun summary(endedAt: Long, ftp: Int) = RideSummary.of(checkpoint(), endedAt, ftp)

    fun checkpoint(): String = listOf(distanceM, movingS, ascentM, powerSum, powerSamples, np4Sum, npSamples, descentM, hrSum, hrSamples).joinToString(",")

    fun restore(s: String) = try { restoreUnsafe(s) } catch (e: Exception) { reset() }

    private fun restoreUnsafe(s: String) {
        val p = s.split(","); if (p.size !in CHECKPOINT_SIZES) return
        distanceM = p[0].toDouble(); movingS = p[1].toInt(); ascentM = p[2].toDouble(); powerSum = p[3].toDouble()
        powerSamples = p[4].toInt(); np4Sum = p[5].toDouble(); npSamples = p[6].toInt()
        descentM = if (p.size >= 8) p[7].toDouble() else 0.0
        hrSum = if (p.size >= 10) p[8].toDouble() else 0.0; hrSamples = if (p.size >= 10) p[9].toInt() else 0
    }
}

/**
 * Does a GPS fix show the bike moving? The one definition: the ride clock, distance, where a ride begins, the idle
 * clock, the radar link and the lights all take "moving" from here (through [RideEngine]).
 *
 * The chip always reports some speed. Lying still indoors it says 5 to 9 km/h now and then, enough to keep the Karoo
 * awake for hours and to make up a ride, but it says so with a speed uncertainty of 3 to 20 m/s, or with none at all.
 * Riding, the uncertainty is 0.4 to 3 m/s and the speed is nearly always above it. So the speed is taken at its word
 * only as far as the chip itself vouches for it:
 *
 *  - a fix under [MAX_ACCURACY_M] with a speed above [MOVING_MS] is *believed* when the speed is larger than its stated
 *    uncertainty, and *sure* when it is larger than [SURE_FACTOR] times that. Without a stated uncertainty: neither.
 *  - the bike *rolls* from a sure fix, or from the [BELIEVED_RUN]th believed fix on end (pushing the bike at 4 km/h
 *    is rarely sure and always believed), until [ROLLING_MS] have passed without a believed fix.
 *  - while it rolls, every fix above [MOVING_MS] is movement: a slow climb under trees, where single fixes fall
 *    below their uncertainty, does not flicker to stopped.
 *
 * Checked on 166,000 logged fixes: of the 102,792 where the Karoo stayed within 40 m for five minutes none was sure
 * and no three on end were believed; the largest speed over its uncertainty among them was 1.64. Pure.
 */
class Motion {
    companion object {
        /** Slower than this is standing, m/s. */
        const val MOVING_MS = 1.0
        /** A fix this inaccurate or worse says nothing about movement, m. */
        const val MAX_ACCURACY_M = 20.0
        const val SURE_FACTOR = 2.0
        const val BELIEVED_RUN = 3
        const val ROLLING_MS = 60_000L
        /** More than this between two fixes and they are not "on end", ms. */
        const val FIX_GAP_MS = 5_000L
        /** A speed uncertainty for a speed that is simply true (simulation, tests, logs without one). */
        const val EXACT = 0.0
    }
    private var believedAt = Long.MIN_VALUE / 2
    private var run = 0
    private var lastT = Long.MIN_VALUE / 2

    private fun rolling(t: Long) = t - believedAt in 0..ROLLING_MS

    /** The speed to use for this fix: [speedMs] while the bike rolls, 0 otherwise. [speedAccMs] negative: the chip stated none. */
    fun speed(t: Long, speedMs: Double, accM: Double, speedAccMs: Double): Double {
        if (t - lastT !in 0 until FIX_GAP_MS) run = 0
        lastT = t
        if (accM >= MAX_ACCURACY_M) { run = 0; return 0.0 }
        val believed = speedAccMs >= 0 && speedMs > MOVING_MS && speedMs > speedAccMs
        run = if (believed) run + 1 else 0
        if (believed && (speedMs > SURE_FACTOR * speedAccMs || run >= BELIEVED_RUN || rolling(t))) believedAt = t
        return if (rolling(t)) speedMs else 0.0
    }
}

/**
 * Where a ride begins and where it is over, second by second. Pure, so that a log can be replayed through it.
 *
 * A ride is under way from its first ten seconds of continuous movement ([lastMovingAt] is set from then on) until it
 * is ended: from the menu, or because it has stood for [newRideAfterMs].
 */
class RideBounds(private val newRideAfterMs: Long) {
    enum class Act { NONE, END_STALE, FORGET }
    /** When the ride under way last moved, in a run of ten seconds or more; 0 while no ride is under way. */
    var lastMovingAt = 0L
    /** Seconds of movement on end up to now. Ten is riding; a GPS twitch at the desk is not. */
    var streak = 0

    /**
     * One second; [wasMoving] is what the second before it was. Says what has to happen to the totals before this
     * second is counted. END_STALE: the ride has stood too long (or the Karoo was off or asleep that long) and is over
     * now: at start-up, on waking or when the time is up, never only once the next ride is already rolling. The caller
     * ends it, which zeroes [lastMovingAt] and [streak]. FORGET: movement that stopped short of ten seconds while no
     * ride is under way was a twitch (GPS at a desk, a crank turned by hand): the caller zeroes the totals, so that
     * twitches do not add up to time and distance before the ride.
     */
    fun tick(now: Long, wasMoving: Boolean): Act {
        if (lastMovingAt != 0L && now - lastMovingAt > newRideAfterMs) return Act.END_STALE
        val twitch = !wasMoving && streak in 1..9 && lastMovingAt == 0L
        streak = if (wasMoving) streak + 1 else 0
        if (streak >= 10) lastMovingAt = now
        return if (twitch) Act.FORGET else Act.NONE
    }
}

fun u16(v: ByteArray, o: Int): Int = (v[o].toInt() and 0xff) or ((v[o + 1].toInt() and 0xff) shl 8)
fun hexToBytes(h: String): ByteArray = ByteArray(h.length / 2) { h.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

/** Metres between two points; fine at trail scale. */
fun metres(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val dy = (lat2 - lat1) * 110_540.0
    val dx = (lon2 - lon1) * 111_320.0 * cos(Math.toRadians((lat1 + lat2) / 2))
    return sqrt(dx * dx + dy * dy)
}
