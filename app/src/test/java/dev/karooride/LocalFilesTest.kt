package dev.karooride

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Routes put on the Karoo from a computer (`./dev route`), without any server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalFilesTest {
    private lateinit var dir: File
    @Before fun fresh() { dir = File.createTempFile("files", "").apply { delete(); mkdirs() }; LocalFiles.dir = dir; Routes.inbox = null }
    @After fun away() { LocalFiles.dir = null; dir.deleteRecursively() }

    @Test fun noRouteAtAllIsFine() { assertTrue(Routes.list().isEmpty()); assertEquals(0, Routes.load("").size); assertEquals(0, Routes.load("file:gone.json").size); assertNull(Routes.version("file:gone.json")) }

    @Test fun aRouteFileIsListedAndLoaded() {
        val f = File(dir, "routes/climb.json").apply { parentFile!!.mkdirs(); writeText(File("src/test/route.json").readText()) }
        File(dir, "routes/broken.json").writeText("not a route")
        val r = Routes.list().single()
        assertEquals("file:climb.json", r.id); assertEquals("Palomar South Grade", r.name); assertEquals(15942, r.distanceM); assertEquals(2, r.cues); assertEquals(3968, r.timeS)
        assertEquals(1997, Routes.load(r.id).size)
        // A new version of the file is noticed.
        val was = Routes.version(r.id); f.writeText("""{"name":"Short","points":[[48.1,11.5,500,0],[48.1,11.6,510,7400]]}""")
        assertNotEquals(was, Routes.version(r.id)); assertEquals("Short", Routes.list().single().name); assertEquals(0, Routes.list().single().cues)
    }
}
