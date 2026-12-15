package dev.karooride

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * A finished ride in the numbers of the end-of-ride screen. Made from an engine [RideEngine.checkpoint], so the same
 * string that lets CONTINUE LAST RIDE undo the end also carries the summary. Pure.
 *
 * Power numbers are null when no power meter was heard in this ride, the heart rate when no strap was.
 */
data class RideSummary(
    val endedAt: Long,
    val distanceM: Double,
    val movingS: Int,
    val ascentM: Int,
    val descentM: Int,
    val avgW: Int?,
    val npW: Int?,
    /** Work done at the pedals. */
    val kJ: Int?,
    val avgHr: Int?,
    val ftp: Int,
) {
    val avgKmh get() = if (movingS <= 0) 0.0 else distanceM / movingS * 3.6
    /** Intensity factor: NP over FTP. */
    val intensity get() = npW?.let { it.toDouble() / ftp }
    /** Training stress score, TrainingPeaks' definition: hours × IF² × 100. */
    val tss get() = intensity?.let { (movingS / 3600.0 * it * it * 100).roundToInt() }
    /**
     * Food energy burned. About a quarter of it becomes work at the pedals (gross efficiency 20-25 %), and a kilocalorie
     * is 4.184 kJ, so the two numbers come out about equal: kcal ≈ kJ, the usual power-meter convention. Without power
     * there is no honest number: null.
     */
    val kcal get() = kJ

    companion object {
        /** Under this many seconds of power the averages say nothing. */
        private const val MIN_POWER_S = 60

        fun of(checkpoint: String, endedAt: Long, ftp: Int): RideSummary? = try {
            val p = checkpoint.split(",")
            if (p.size !in RideEngine.CHECKPOINT_SIZES) null else {
                val powerSum = p[3].toDouble(); val powerN = p[4].toInt(); val np4 = p[5].toDouble(); val npN = p[6].toInt()
                val hrSum = if (p.size >= 10) p[8].toDouble() else 0.0; val hrN = if (p.size >= 10) p[9].toInt() else 0
                val power = powerN >= MIN_POWER_S
                RideSummary(
                    endedAt = endedAt, distanceM = p[0].toDouble(), movingS = p[1].toInt(),
                    ascentM = p[2].toDouble().roundToInt(), descentM = if (p.size >= 8) p[7].toDouble().roundToInt() else 0,
                    avgW = if (power) (powerSum / powerN).roundToInt() else null,
                    npW = if (power && npN > 0) (np4 / npN).pow(0.25).roundToInt() else null,
                    kJ = if (power) (powerSum / 1000).roundToInt() else null,
                    avgHr = if (hrN >= MIN_POWER_S) (hrSum / hrN).roundToInt() else null,
                    ftp = ftp,
                )
            }
        } catch (e: Exception) { null }
    }
}
