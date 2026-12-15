package dev.karooride

import org.json.JSONObject

/** One route as the picker lists it. [start] is (lat, lon) or null; [added] is an ISO time, "" when unknown. */
class RouteInfo(val id: String, val name: String, val starred: Boolean, val added: String, val type: String,
                val distanceM: Int, val climbM: Int, val start: DoubleArray?, val cues: Int?,
                /** Estimated moving time in seconds with its likely range (made where the route comes from), or null. [rough]: a poor guess, shown in whole hours. */
                val timeS: Int? = null, val timeLowS: Int? = null, val timeHighS: Int? = null, val rough: Boolean = false) {
    /** The estimate for a list row: "~3:34", or for a rough one only "~6 h". Null without an estimate. */
    val timeText: String? get() = timeS?.let { if (rough) "~%d h".format(maxOf(1, Math.round(it / 3600f))) else "~%d:%02d".format(it / 3600, it / 60 % 60) }
}

/**
 * The order routes are listed in. Starred first; then how far the route's start is from the reference point, in bands
 * (under 2 km, 2-10, 10-50, beyond, unknown); inside a band the most recently added first; then by id.
 */
object RouteOrder {
    private val BANDS_KM = doubleArrayOf(2.0, 10.0, 50.0)

    fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val la1 = Math.toRadians(lat1); val la2 = Math.toRadians(lat2)
        val h = Math.pow(Math.sin((la2 - la1) / 2), 2.0) + Math.cos(la1) * Math.cos(la2) * Math.pow(Math.sin(Math.toRadians(lon2 - lon1) / 2), 2.0)
        return 2 * 6371.0088 * Math.asin(Math.sqrt(h))
    }

    fun band(km: Double?): Int = if (km == null) BANDS_KM.size + 1 else BANDS_KM.indexOfFirst { km < it }.let { if (it < 0) BANDS_KM.size else it }

    /** [ref] is (lat, lon), the rider's position; without it only stars and recency count. */
    fun order(routes: List<RouteInfo>, ref: DoubleArray?): List<RouteInfo> =
        routes.sortedBy { it.id }.sortedByDescending { it.added }
            .sortedWith(compareBy({ !it.starred }, { r -> if (ref == null) 0 else band(r.start?.let { distanceKm(it[0], it[1], ref[0], ref[1]) }) }))
}

/**
 * The routes on the Karoo: the files put there from a computer ([LocalFiles]) and what the server sent, if there is one
 * ([DropInbox]). Only the list is kept in memory; a route's points are read when it is chosen. No route at all is the
 * ordinary state of a new Karoo.
 */
object Routes {
    @Volatile var inbox: DropInbox? = null

    fun parseList(json: String): List<RouteInfo> {
        val out = ArrayList<RouteInfo>()
        val list = JSONObject(json).getJSONArray("routes")
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            val s = o.optJSONArray("start")
            out.add(RouteInfo(o.getString("id"), o.optString("name"), o.optBoolean("starred"), if (o.isNull("added")) "" else o.optString("added"), o.optString("type"),
                o.optInt("distance_m"), o.optInt("climb_m"), if (s != null && s.length() == 2) doubleArrayOf(s.getDouble(0), s.getDouble(1)) else null,
                if (o.isNull("cues")) null else o.optInt("cues"),
                if (o.isNull("time_s")) null else o.optInt("time_s"), if (o.isNull("time_low_s")) null else o.optInt("time_low_s"),
                if (o.isNull("time_high_s")) null else o.optInt("time_high_s"), o.optBoolean("rough")))
        }
        return out
    }

    /**
     * Whether a ride that ends takes the chosen route with it. One ended by hand does. The automatic ending of the
     * last ride ("after N min standing": at start-up, on waking, or as its two hours run out) does only if the route was
     * chosen before the bike last moved: a route chosen since, while standing, was chosen for the ride now beginning.
     */
    fun endsWithRide(why: String, chosenAt: Long, lastMovingAt: Long): Boolean = !why.startsWith("after") || chosenAt <= lastMovingAt

    /** Every route that can be chosen, unordered. */
    fun list(): List<RouteInfo> {
        val sent = try { inbox?.text("routes.json")?.let { parseList(it) } } catch (e: Exception) { Recorder.rec("err routes list"); null } ?: emptyList()
        return sent + LocalFiles.ids("routes").mapNotNull { id ->
            val r = load(id)
            if (r.size < 2) { Recorder.rec("err route file $id"); null }
            else RouteInfo(id, r.name.ifEmpty { id.removePrefix(LocalFiles.PREFIX).removeSuffix(".json") }, false, LocalFiles.added("routes", id), "ride", r.lengthM.toInt(), r.ascentAfter(0).toInt(), doubleArrayOf(r.lat[0], r.lon[0]), r.cues.size, r.timeS.takeIf { it > 0 })
        }
    }

    /** The route with this id, or [Route.EMPTY] when it is not (or no longer) on the Karoo. */
    fun load(id: String): Route = try {
        val text = if (id.isEmpty()) null else if (id.startsWith(LocalFiles.PREFIX)) LocalFiles.text("routes", id) else inbox?.text("route/$id.json")
        text?.let { Route.parse(it) } ?: Route.EMPTY
    } catch (e: Exception) { Recorder.rec("err route parse"); Route.EMPTY }

    /** Changes exactly when the stored content of route [id] does (a new version arrived). */
    fun version(id: String): String? = if (id.startsWith(LocalFiles.PREFIX)) LocalFiles.version("routes", id) else inbox?.version("route/$id.json")
}
