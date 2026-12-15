package dev.karooride

import org.mapsforge.core.model.Tile
import org.mapsforge.core.util.MercatorProjection
import org.mapsforge.map.reader.MapFile
import java.io.File
import java.util.concurrent.Executors

/**
 * Map data read straight from the offline maps Hammerhead downloads: mapsforge files, one per region with roads and
 * trails, another with contour lines. Tiles are decoded on one background thread into [MapData] chunks and kept in a
 * small cache; [version] ticks whenever a new tile arrives so the page redraws.
 */
class MapTiles(private val base: MapFile?, private val contours: MapFile?) {
    val version = androidx.compose.runtime.mutableStateOf(0)
    private val cache = object : LinkedHashMap<Long, MapData>(128, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, MapData>?) = size > 96
    }
    private val pending = HashSet<Long>()
    private val loader = Executors.newSingleThreadExecutor { r -> Thread(r, "map-tiles").apply { priority = Thread.MIN_PRIORITY } }
    private val main = try { android.os.Handler(android.os.Looper.getMainLooper()) } catch (e: Throwable) { null }

    private fun key(x: Int, y: Int, z: Int) = (z.toLong() shl 56) or (x.toLong() shl 28) or y.toLong()

    /** Every cached tile touching the box, and a request for the ones that are not cached yet. */
    fun tiles(latMin: Double, latMax: Double, lonMin: Double, lonMax: Double, zoom: Int): List<MapData> {
        val z = zoom.toByte()
        val x0 = MercatorProjection.longitudeToTileX(lonMin, z); val x1 = MercatorProjection.longitudeToTileX(lonMax, z)
        val y0 = MercatorProjection.latitudeToTileY(latMax, z); val y1 = MercatorProjection.latitudeToTileY(latMin, z)
        val out = ArrayList<MapData>()
        if ((x1 - x0 + 1) * (y1 - y0 + 1) > 60) return out
        synchronized(cache) {
            for (x in x0..x1) for (y in y0..y1) {
                val k = key(x, y, zoom)
                val t = cache[k]
                if (t != null) out.add(t) else if (pending.add(k)) loader.execute { load(x, y, zoom, k) }
            }
        }
        return out
    }

    /** Synchronous variant for tests and screenshots. */
    fun tilesNow(latMin: Double, latMax: Double, lonMin: Double, lonMax: Double, zoom: Int): List<MapData> {
        val z = zoom.toByte()
        val out = ArrayList<MapData>()
        for (x in MercatorProjection.longitudeToTileX(lonMin, z)..MercatorProjection.longitudeToTileX(lonMax, z))
            for (y in MercatorProjection.latitudeToTileY(latMax, z)..MercatorProjection.latitudeToTileY(latMin, z)) out.add(decode(x, y, zoom))
        return out
    }

    private fun load(x: Int, y: Int, zoom: Int, k: Long) {
        try {
            val t = decode(x, y, zoom)
            synchronized(cache) { cache[k] = t; pending.remove(k) }
            main?.post { version.value++ }
        } catch (e: Throwable) { Recorder.rec("err tile $zoom/$x/$y $e") }   // stays in `pending`, so a bad tile is not retried every frame
    }

    private fun decode(x: Int, y: Int, zoom: Int): MapData {
        val tile = Tile(x, y, zoom.toByte(), 256)
        val names = ArrayList<String>(); val nameIds = HashMap<String, Int>()
        val cls = ArrayList<Byte>(); val flags = ArrayList<Byte>(); val nameIndex = ArrayList<Int>(); val start = ArrayList<Int>()
        var lat = IntArray(4096); var lon = IntArray(4096); var n = 0
        val labels = ArrayList<MapData.Label>()
        fun add(k: Int, f: Int, name: String?, pts: Array<org.mapsforge.core.model.LatLong>) {
            if (pts.size < 2) return
            cls.add(k.toByte()); flags.add(f.toByte()); start.add(n)
            nameIndex.add(if (name == null) -1 else nameIds.getOrPut(name) { names.add(name); names.size - 1 })
            if (n + pts.size > lat.size) { val cap = maxOf(lat.size * 2, n + pts.size); lat = lat.copyOf(cap); lon = lon.copyOf(cap) }
            for (p in pts) { lat[n] = (p.latitude * 1e6).toInt(); lon[n] = (p.longitude * 1e6).toInt(); n++ }
        }
        base?.readMapData(tile)?.let { r ->
            for (w in r.ways) {
                var highway: String? = null; var waterway: String? = null; var natural: String? = null; var bicycle: String? = null; var name: String? = null
                for (t in w.tags) when (t.key) { "highway" -> highway = t.value; "waterway" -> waterway = t.value; "natural" -> natural = t.value; "bicycle" -> bicycle = t.value; "name" -> name = t.value }
                val bike = bicycle == "yes" || bicycle == "designated" || bicycle == "permissive"
                val k = when {
                    highway != null -> when (highway) {
                        "motorway", "trunk", "motorway_link", "trunk_link" -> 0
                        "primary", "secondary", "primary_link", "secondary_link" -> 1
                        "tertiary", "tertiary_link", "unclassified", "residential", "living_street", "road" -> 2
                        "service" -> 3
                        "track" -> 4
                        "cycleway" -> 5
                        "path", "bridleway" -> if (bike) 5 else 6
                        "footway", "steps", "pedestrian" -> 6
                        else -> -1
                    }
                    waterway == "stream" || waterway == "river" || waterway == "canal" -> 7
                    natural == "water" -> MapData.WATER_AREA
                    natural == "sea" -> MapData.SEA_AREA
                    natural == "nosea" -> MapData.LAND_AREA
                    else -> -1
                }
                if (k < 0) continue
                if (k >= MapData.WATER_AREA) add(k, 0, name, w.latLongs[0]) else for (part in w.latLongs) add(k, if (bike) 1 else 0, name, part)
            }
            for (p in r.pois) {
                var name: String? = null; var kind = -1; var ele = -1
                for (t in p.tags) when (t.key) {
                    "name" -> name = t.value
                    "ele" -> ele = t.value.toDoubleOrNull()?.toInt() ?: -1
                    "natural" -> if (t.value == "peak") kind = 0
                    "place" -> kind = when (t.value) { "city", "town", "village" -> 1; "suburb", "neighbourhood", "locality", "hamlet" -> 2; else -> kind }
                }
                if (kind >= 0 && name != null) labels.add(MapData.Label(kind, p.position.latitude, p.position.longitude, ele, name!!))
            }
        }
        contours?.readMapData(tile)?.let { r ->
            for (w in r.ways) {
                var major = false; var name: String? = null
                for (t in w.tags) { if (t.key == "natural" && t.value == "major_contour_line") major = true; if (t.key == "name") name = t.value }
                for (part in w.latLongs) add(if (major) MapData.CONTOUR_MAJOR else MapData.CONTOUR_MINOR, 0, if (major) name else null, part)
            }
        }
        start.add(n)
        return MapData(names.toTypedArray(), cls.toByteArray(), flags.toByteArray(), nameIndex.toIntArray(), start.toIntArray(), lat.copyOf(n), lon.copyOf(n), labels, indexed = false)
    }

    companion object {
        @Volatile var instance: MapTiles? = null
        /** Contour lines, from a second file `<region>_contours.map`: tried, and not of use at a glance. Off. */
        const val SHOW_CONTOURS = false

        /**
         * Opens the region's map in [dir] (or its subfolder `maps`): the largest `*.map` there that is not a contour file.
         * Null when there is none that can be read.
         */
        fun open(dir: File): MapTiles? {
            val files = listOf(dir, File(dir, "maps"), File(dir, "contours")).flatMap { (it.listFiles() ?: emptyArray()).toList() }.filter { it.name.endsWith(".map") && it.canRead() }
            fun file(f: File?): MapFile? = try { f?.let { MapFile(it) } } catch (e: Throwable) { Recorder.rec("err mapfile ${f?.name} $e"); null }
            val region = files.filter { !it.name.contains("contour") }.maxByOrNull { it.length() } ?: return null
            val base = file(region) ?: return null
            return MapTiles(base, if (SHOW_CONTOURS) file(files.firstOrNull { it.name == region.name.removeSuffix(".map") + "_contours.map" }) else null)
        }
    }
}
