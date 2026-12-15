package dev.karooride

/** Three made-up workouts in the format of docs/workouts-format.md. */
object TestWorkouts {
    private fun step(type: String, s: Int, lo: Double, hi: Double = lo, name: String? = null) = """{"type":"$type","s":$s,"lo":$lo,"hi":$hi${if (name != null) ""","name":"$name"""" else ""}}"""
    private fun ramp(type: String, s: Int, from: Double, to: Double) = """{"type":"$type","s":$s,"from":$from,"to":$to}"""
    private fun workout(id: String, name: String, date: String, kind: String, zone: String, tss: Int, seconds: Int, inside: List<String>, outside: List<String>) =
        """{"schema":1,"id":"$id","name":"$name","planned_date":"$date","kind":"$kind","zone":"$zone","profile":"Intervals","duration_s":$seconds,"tss":$tss,"if":0.85,""" +
            """"steps":${if (kind == "inside") inside else outside},"steps_inside":$inside,"steps_outside":$outside}"""

    /** 2 x 20 min at 92 %, an hour. */
    val SWEET_SPOT = run {
        val main = listOf(step("recovery", 240, 0.4), step("work", 1200, 0.92, name = "Sweet Spot"), step("recovery", 300, 0.4), step("work", 1200, 0.92, name = "Sweet Spot"), ramp("cooldown", 240, 0.4, 0.3))
        workout("t-sweet", "Two Long Ones", "2026-01-06", "inside", "SweetSpot", 72, 3600, listOf(step("warmup", 120, 0.5), step("warmup", 120, 0.65), step("warmup", 180, 0.85)) + main, listOf(ramp("warmup", 420, 0.5, 0.85)) + main)
    }
    /** 4 x 10 min at threshold, 90 min: outside a range, inside each effort in three pieces. */
    val THRESHOLD = run {
        val outside = listOf(ramp("warmup", 900, 0.5, 0.75), step("recovery", 300, 0.5)) + (1..4).flatMap { k -> listOf(step("work", 600, 0.95, 0.97, "Threshold"), step("recovery", if (k < 4) 360 else 420, 0.5)) }
        val inside = listOf(ramp("warmup", 900, 0.5, 0.75), step("recovery", 300, 0.5)) + (1..4).flatMap { k -> listOf(step("work", 200, 0.95, name = "Threshold"), step("work", 200, 0.96, name = "Threshold"), step("work", 200, 0.97, name = "Threshold"), step("recovery", if (k < 4) 360 else 420, 0.5)) }
        workout("t-threshold", "Four Steady Ones", "2026-01-08", "outside", "Threshold", 98, 5100, inside, outside)
    }
    /** 5 x 3 min at 115 %, each with a short lead-in. */
    val VO2 = run {
        val steps = listOf(ramp("warmup", 600, 0.45, 0.75), step("recovery", 180, 0.4)) + (1..5).flatMap { listOf(step("steady", 30, 0.8), step("work", 180, 1.15, name = "VO2 Max"), step("recovery", 180, 0.4)) } + ramp("cooldown", 300, 0.5, 0.35)
        workout("t-vo2", "Five Hard Ones", "2026-01-10", "inside", "VO2Max", 68, 3030, steps, steps)
    }
}
