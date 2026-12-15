package dev.karooride

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The small bundled vector map (assets/ways.bin, built by tools/mapdata/build_map.py from OpenStreetMap), and the form
 * every decoded tile of [MapTiles] takes. Ways are stored as flat coordinate arrays with a coarse grid index so a page
 * only touches what is on screen.
 */
class MapData(
    val names: Array<String>,
    val cls: ByteArray, val flags: ByteArray, val nameIndex: IntArray,
    /** Way i owns points start[i] until start[i + 1]. */
    val start: IntArray, val lat: IntArray, val lon: IntArray,
    val labels: List<Label>,
    /** False for a single decoded tile, which is small enough to draw whole. */
    indexed: Boolean = true,
) {
    class Label(val kind: Int, val lat: Double, val lon: Double, val eleM: Int, val name: String)

    val ways get() = cls.size
    private val grid = HashMap<Long, IntArray>()
    private val stamp = IntArray(cls.size)
    private var stampNow = 0

    init {
        if (indexed) buildGrid()
    }

    private val whole = !indexed

    private fun buildGrid() {
        val cells = HashMap<Long, ArrayList<Int>>()
        for (w in 0 until ways) {
            var lastKey = Long.MIN_VALUE
            for (p in start[w] until start[w + 1]) {
                val key = key(lat[p] / CELL, lon[p] / CELL)
                if (key != lastKey) { cells.getOrPut(key) { ArrayList() }.let { if (it.lastOrNull() != w) it.add(w) }; lastKey = key }
            }
        }
        for ((k, v) in cells) grid[k] = v.toIntArray()
    }

    private fun key(a: Int, b: Int) = (a.toLong() shl 32) or (b.toLong() and 0xffffffffL)

    /** Calls [visit] once for every way that has a point in a grid cell touching the box (degrees × 1e6). */
    fun query(latMin: Int, latMax: Int, lonMin: Int, lonMax: Int, visit: (Int) -> Unit) {
        if (whole) { for (w in 0 until ways) visit(w); return }
        stampNow++
        for (a in Math.floorDiv(latMin, CELL)..Math.floorDiv(latMax, CELL)) for (b in Math.floorDiv(lonMin, CELL)..Math.floorDiv(lonMax, CELL)) {
            val ids = grid[key(a, b)] ?: continue
            for (w in ids) if (stamp[w] != stampNow) { stamp[w] = stampNow; visit(w) }
        }
    }

    companion object {
        const val CONTOUR_MINOR = 9
        const val CONTOUR_MAJOR = 10
        const val WATER_AREA = 11
        /** Mapsforge draws the sea as a tile-sized rectangle with the land ("nosea") painted back over it. */
        const val SEA_AREA = 12
        const val LAND_AREA = 13
        const val CLASSES = 14
        /** Grid cell size in microdegrees (about 330 m north-south). */
        const val CELL = 3000
        @Volatile var loaded: MapData? = null
        /** The bundled map could not be read (it is not in every build): the map page must not go on saying it is loading. */
        @Volatile var failed = false

        fun parse(bytes: ByteArray): MapData {
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(5); b.get(magic)
            require(String(magic) == "SMAP1") { "bad magic" }
            fun str(): String { val n = b.short.toInt() and 0xffff; val s = ByteArray(n); b.get(s); return String(s, Charsets.UTF_8) }
            val names = Array(b.int) { str() }
            val n = b.int
            val cls = ByteArray(n); val flags = ByteArray(n); val nameIndex = IntArray(n); val start = IntArray(n + 1)
            // First pass to size the coordinate arrays.
            val mark = b.position(); var total = 0
            for (i in 0 until n) { b.position(b.position() + 6); val np = b.short.toInt() and 0xffff; total += np; b.position(b.position() + 8 * np) }
            b.position(mark)
            val lat = IntArray(total); val lon = IntArray(total); var p = 0
            for (i in 0 until n) {
                cls[i] = b.get(); flags[i] = b.get(); nameIndex[i] = b.int
                val np = b.short.toInt() and 0xffff
                start[i] = p
                for (j in 0 until np) { lat[p] = b.int; lon[p] = b.int; p++ }
            }
            start[n] = p
            val labels = ArrayList<Label>()
            if (b.remaining() >= 4) for (i in 0 until b.int) { val kind = b.get().toInt(); val la = b.int; val lo = b.int; val ele = b.int; labels.add(Label(kind, la / 1e6, lo / 1e6, ele, str())) }
            return MapData(names, cls, flags, nameIndex, start, lat, lon, labels)
        }

        fun loadAsync(ctx: Context) {
            if (loaded != null) return
            Thread {
                if ("ways.bin" !in (ctx.assets.list("") ?: emptyArray())) { failed = true; return@Thread }
                try { val t = System.currentTimeMillis(); val m = parse(ctx.assets.open("ways.bin").readBytes()); loaded = m
                    Recorder.rec("map loaded ways=${m.ways} points=${m.lat.size} in ${System.currentTimeMillis() - t}ms") }
                catch (e: Throwable) { failed = true; Recorder.rec("err map $e") }
            }.start()
        }
    }
}
