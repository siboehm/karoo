package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Test

/** [RouteOrder]: starred first, then by distance band from the rider, then the newest, then by id. */
class RouteOrderTest {
    private val here = doubleArrayOf(48.0, 11.0)
    /** A route whose start is [km] north of here; null: it has no start. */
    private fun r(id: String, km: Double?, added: String = "2026-01-01T00:00:00Z", starred: Boolean = false) =
        RouteInfo(id, "", starred, added, "ride", 0, 0, km?.let { doubleArrayOf(48.0 + it / 111.195, 11.0) }, null)
    private fun order(ref: DoubleArray?, vararg routes: RouteInfo) = RouteOrder.order(routes.toList(), ref).map { it.id }

    @Test fun nearerBandsFirstWhateverTheDate() {
        assertEquals(listOf("near-old", "mid", "far-new", "farthest", "nowhere"), order(here, r("nowhere", null, "2026-09-01T00:00:00Z"), r("far-new", 30.0, "2026-08-01T00:00:00Z"), r("farthest", 900.0), r("mid", 5.0), r("near-old", 1.0, "2020-01-01T00:00:00Z")))
    }
    @Test fun inABandTheNewestAndThenTheId() {
        assertEquals(listOf("c", "a", "b"), order(here, r("b", 0.5), r("a", 1.9), r("c", 1.0, "2026-02-01T00:00:00Z")))
    }
    @Test fun starredBeforeEverything() = assertEquals(listOf("far-star", "near"), order(here, r("near", 0.1), r("far-star", 700.0, starred = true)))
    @Test fun withoutAPositionOnlyStarsAndDates() = assertEquals(listOf("star", "new", "old"), order(null, r("old", 0.1), r("new", 800.0, "2026-05-01T00:00:00Z"), r("star", 900.0, starred = true)))

    @Test fun bands() {
        assertEquals(listOf(0, 0, 1, 1, 2, 2, 3, 3, 4), listOf(0.0, 1.99, 2.0, 9.9, 10.0, 49.0, 50.0, 900.0, null).map { RouteOrder.band(it) })
    }
}
