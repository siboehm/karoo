package dev.karooride

import org.json.JSONArray
import org.json.JSONObject

/** One planned workout as the manifest lists it (docs/workouts-format.md): enough for a row of the picker. [file] is its role name in the inbox. */
class WorkoutInfo(val id: String, val file: String, val plannedDate: String, val name: String, val kind: String, val durationS: Int, val tss: Int, val intensity: Double)

/**
 * A workout file. It carries both ways of riding it; which one is used is never asked, because it follows from the
 * hardware at the moment of riding: a real bike on the road takes [outside], the trainer [inside], and each stands in
 * for the other when one is missing.
 */
class Workout(val id: String, val name: String, val plannedDate: String, val durationS: Int, val tss: Int, val zone: String,
              val inside: List<WorkoutStep>?, val outside: List<WorkoutStep>?, private val default: List<WorkoutStep>) {
    fun steps(onTheRoad: Boolean): List<WorkoutStep> = (if (onTheRoad) outside ?: inside else inside ?: outside) ?: default
    fun variant(onTheRoad: Boolean): String = if (onTheRoad) (if (outside != null) "outside" else "inside") else (if (inside != null) "inside" else "outside")
}

/**
 * The workouts on the Karoo: the files put there from a computer ([LocalFiles]) and what the server sent ([DropInbox]).
 * Nothing is bundled, and none runs unless chosen.
 */
object Workouts {
    private val TYPES = setOf("warmup", "work", "recovery", "cooldown", "steady")

    /** The manifest's `workouts` list; an entry that is not as the format says is left out, never an error. [names]: the roles the manifest holds. */
    fun parseList(list: JSONArray?, names: Set<String>): List<WorkoutInfo> {
        val out = ArrayList<WorkoutInfo>()
        if (list == null) return out
        for (i in 0 until minOf(list.length(), 40)) try {
            val o = list.getJSONObject(i)
            val info = WorkoutInfo(o.getString("id"), o.getString("file"), o.getString("planned_date"), o.optString("name").take(60), o.optString("kind"), o.getInt("duration_s"), o.optInt("tss"), o.optDouble("if", 0.0))
            if (info.file in names && Regex("""\d{4}-\d{2}-\d{2}""").matches(info.plannedDate) && info.durationS > 0) out.add(info)
        } catch (e: Exception) {}
        return out
    }

    private fun steps(a: JSONArray?): List<WorkoutStep>? {
        if (a == null || a.length() == 0 || a.length() > 400) return null
        val out = ArrayList<WorkoutStep>()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val ramp = o.has("from") && o.has("to")
            if (!ramp && !(o.has("lo") && o.has("hi"))) return null
            val lo = o.getDouble(if (ramp) "from" else "lo"); val hi = o.getDouble(if (ramp) "to" else "hi"); val s = o.getInt("s")
            // 0 is a target too: TrainerRoad's "none" ([WorkoutStep.free]), and where a ramp may end. Nothing is clamped: a step that is not as the format says costs this list.
            if (s < 1 || lo !in 0.0..2.5 || hi !in 0.0..2.5 || (!ramp && lo > hi)) return null
            out.add(WorkoutStep(o.optString("type").let { if (it in TYPES) it else "steady" }, s, lo, hi, ramp, o.optString("name").take(24)))
        }
        return out
    }

    /** A workout file, or null when it is not one this build can ride (another schema, or none of its step lists is as the format says). */
    fun parse(json: String): Workout? = try {
        val o = JSONObject(json)
        // Each list stands or falls by itself: `steps` repeats one of the two variants, so a variant that cannot be ridden must not take the other with it.
        fun list(key: String) = try { steps(o.optJSONArray(key)) } catch (e: Exception) { null }
        val inside = list("steps_inside"); val outside = list("steps_outside")
        val default = list("steps") ?: inside ?: outside
        if (o.optInt("schema") != 1 || default == null) null
        else Workout(o.getString("id"), o.optString("name").take(60), o.optString("planned_date"), o.optInt("duration_s"), o.optInt("tss"), o.optString("zone"), inside, outside, default)
    } catch (e: Exception) { null }

    /** Every workout that can be chosen, as the manifest in force lists them. */
    fun list(): List<WorkoutInfo> = (try { Routes.inbox?.workouts() ?: emptyList() } catch (e: Exception) { emptyList() }) +
        LocalFiles.ids("workouts").mapNotNull { id ->
            LocalFiles.text("workouts", id)?.let { parse(it) }?.let { w -> WorkoutInfo(w.id, id, w.plannedDate, w.name, "", w.durationS.takeIf { it > 0 } ?: w.steps(true).sumOf { it.s }, w.tss, 0.0) }
                ?: run { Recorder.rec("err workout file $id"); null }
        }

    fun text(info: WorkoutInfo): String? = if (info.file.startsWith(LocalFiles.PREFIX)) LocalFiles.text("workouts", info.file) else Routes.inbox?.text(info.file)

    /** The picker's order: the one planned for [today] ("YYYY-MM-DD") first, then what is to come, soonest first, then what is past, latest first. */
    fun order(list: List<WorkoutInfo>, today: String): List<WorkoutInfo> =
        list.filter { it.plannedDate == today } + list.filter { it.plannedDate > today }.sortedBy { it.plannedDate } + list.filter { it.plannedDate < today }.sortedByDescending { it.plannedDate }
}
