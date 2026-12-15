package dev.karooride

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * What comes from the optional server ([DropInbox]), against one made up for the test ([TestServer]): a manifest is
 * taken in only with the server's signature, never an older one than the one in force, and only with every object's hash
 * right; and a refused manifest changes nothing. (Robolectric only because org.json is an Android class.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DropOutTest {
    init { useTestSetup() }

    private val points = (0 until 40).joinToString(",") { "[48.1,${11.5 + it * 0.0002},${500.0 + it},${it * 14.9}]" }
    private fun ack(bytes: Int) = """{"logs":{"ride-20260102-030405.log":$bytes}}""".toByteArray()
    private val route101 = """{"id":"101","name":"Test loop","points":[$points],"cues":[[10,"L","Some Road"],[30,"R","Other Road"]],"time_s":95,"km_s":[0]}""".toByteArray()
    private val route102 = """{"id":"102","name":"Second","points":[$points],"cues":null,"time_s":null,"km_s":null}""".toByteArray()
    private val row101 = """{"id":"101","name":"Test loop","starred":true,"added":"2026-01-01T10:00:00Z","type":"ride","distance_m":581,"climb_m":39,"start":[48.1,11.5],"points":40,"cues":2,"time_s":95,"time_low_s":90,"time_high_s":104,"rough":false}"""
    private val row102 = """{"id":"102","name":"Second","starred":false,"added":"2026-01-02T10:00:00Z","type":"gravel","distance_m":581,"climb_m":39,"start":[48.2,11.6],"points":40,"cues":null,"time_s":null,"time_low_s":null,"time_high_s":null,"rough":false}"""
    private val settings = """{"ftp":305,"ftp_date":"2026-01-01"}""".toByteArray()
    /** What the server has first, and a little later: the acknowledgement changed, the second route gone (and so the list changed). */
    private val first = mapOf("routes.json" to """{"routes":[$row101,$row102]}""".toByteArray(), "route/101.json" to route101, "route/102.json" to route102, "settings.json" to settings, "ack.json" to ack(1000))
    private val later = mapOf("routes.json" to """{"routes":[$row101]}""".toByteArray(), "route/101.json" to route101, "settings.json" to settings, "ack.json" to ack(2000))
    private val server = TestServer()
    private val manifests = mapOf("1" to server.publish(TestServer.SEQ1, first), "2" to server.publish(TestServer.SEQ2, later), "forged" to server.publish(TestServer.SEQ2, later, forged = true))
    private val serverKey = TestServer.SERVER.public
    private val device = TestServer.DEVICE.private
    private lateinit var dir: File
    private lateinit var inbox: DropInbox
    private val fetched = ArrayList<String>()
    private val fromBucket: (String, Int) -> ByteArray = { name, _ -> fetched.add(name); server.objects.getValue(name).copyOf() }

    @Before fun fresh() {
        dir = File.createTempFile("inbox", "").apply { delete(); mkdirs() }
        inbox = DropInbox(dir)
        fetched.clear()
    }

    private fun manifest(tag: String) = manifests.getValue(tag)
    private fun plain(tag: String, name: String) = (if (tag == "1") first else later).getValue(name)
    private fun refused(word: String, block: () -> Unit) {
        try { block(); fail("was not refused") } catch (r: DropWire.Refused) { assertEquals(word, r.word) }
    }

    @Test fun firstManifestBringsEveryObject() {
        assertEquals(0L, inbox.seq())
        assertEquals(5, inbox.take(manifest("1"), serverKey, device, fromBucket))
        assertEquals(TestServer.SEQ1, inbox.seq())
        // When the server wrote it, for the log's "publish to on the Karoo" (`drop in … age=`); kept across a restart like the rest.
        assertTrue(inbox.publishedMs() > 0); assertEquals(inbox.publishedMs(), DropInbox(dir).publishedMs())
        for (name in listOf("routes.json", "route/101.json", "route/102.json", "settings.json", "ack.json")) assertArrayEquals(name, plain("1", name), inbox.file(name)!!.readBytes())
        assertEquals(listOf("route/101.json", "route/102.json"), inbox.names("route/"))
        // The same manifest again: nothing to do, nothing fetched. And a new DropInbox on the same folder (a restart) sees it all.
        fetched.clear()
        assertEquals(0, inbox.take(manifest("1"), serverKey, device, fromBucket))
        assertTrue(fetched.isEmpty())
        assertEquals(TestServer.SEQ1, DropInbox(dir).seq())
        assertArrayEquals(plain("1", "settings.json"), DropInbox(dir).file("settings.json")!!.readBytes())
    }

    @Test fun laterManifestFetchesOnlyWhatChangedAndDropsWhatIsGone() {
        inbox.take(manifest("1"), serverKey, device, fromBucket)
        val routeVersion = inbox.version("route/101.json")
        fetched.clear()
        assertEquals(2, inbox.take(manifest("2"), serverKey, device, fromBucket))            // the new ack and the new list
        assertEquals(2, fetched.size)
        assertArrayEquals(plain("2", "ack.json"), inbox.file("ack.json")!!.readBytes())
        assertEquals(routeVersion, inbox.version("route/101.json"))
        assertNull(inbox.file("route/102.json"))
        assertEquals(4, File(dir, "objects").list()!!.size)
    }

    /** For the menu's SYNC cell: how many objects a new manifest needs and how many of them are here, and which routes are new with it. */
    @Test fun takingSaysHowFarItIsAndWhatIsNew() {
        val steps = ArrayList<Pair<Int, Int>>()
        val none = (inbox.names("route/") + inbox.names("workout/")).toSet()
        inbox.take(manifest("1"), serverKey, device, { done, total -> steps.add(done to total) }, fromBucket)
        assertEquals((0..5).map { it to 5 }, steps)
        val first = (inbox.names("route/") + inbox.names("workout/")).toSet()
        assertEquals(setOf("route/101.json", "route/102.json"), SyncFlow.added(none, first))
        steps.clear()
        inbox.take(manifest("2"), serverKey, device, { done, total -> steps.add(done to total) }, fromBucket)
        assertEquals(listOf(0 to 2, 1 to 2, 2 to 2), steps)
        assertTrue("the second manifest drops a route and brings none", SyncFlow.added(first, (inbox.names("route/") + inbox.names("workout/")).toSet()).isEmpty())
        // The manifest already in force: nothing to fetch, nothing said.
        steps.clear()
        inbox.take(manifest("2"), serverKey, device, { done, total -> steps.add(done to total) }, fromBucket)
        assertTrue(steps.isEmpty())
    }

    @Test fun olderManifestIsRefusedAsRollback() {
        inbox.take(manifest("1"), serverKey, device, fromBucket)
        inbox.take(manifest("2"), serverKey, device, fromBucket)
        val seq = inbox.seq()
        refused("rollback") { inbox.take(manifest("1"), serverKey, device, fromBucket) }      // properly signed, but old
        assertEquals(seq, inbox.seq())
        assertArrayEquals(plain("2", "ack.json"), inbox.file("ack.json")!!.readBytes())
        assertNull(inbox.file("route/102.json"))
    }

    @Test fun tamperedManifestIsRefusedWhereverTheBitIs() {
        inbox.take(manifest("1"), serverKey, device, fromBucket)
        val good = manifest("2")
        for (at in listOf(0, 4, 7, 20, 40, 300, good.size / 2, good.size - 400, good.size - 387, good.size - 1)) {
            val bad = good.copyOf(); bad[at] = (bad[at].toInt() xor 0x10).toByte()
            try { inbox.take(bad, serverKey, device, fromBucket); fail("bit $at") } catch (r: DropWire.Refused) { assertTrue("bit $at: ${r.word}", r.word == "signature" || r.word == "format") }
        }
        refused("format") { inbox.take(good.copyOf(good.size - 5), serverKey, device, fromBucket) }
        refused("format") { inbox.take(ByteArray(0), serverKey, device, fromBucket) }
        assertEquals(TestServer.SEQ1, inbox.seq())                                          // still the first one
    }

    @Test fun manifestSignedByAnotherKeyIsRefused() {
        refused("signature") { inbox.take(manifest("forged"), serverKey, device, fromBucket) }
        assertEquals(0L, inbox.seq())
    }

    @Test fun objectThatIsNotWhatTheManifestNamesIsRefusedAndNothingSwitches() {
        inbox.take(manifest("1"), serverKey, device, fromBucket)
        val before = inbox.file("ack.json")!!.readBytes()
        // One flipped bit in an object; then a different, validly sealed object served under the wanted name.
        refused("hash") { inbox.take(manifest("2"), serverKey, device) { name, size -> fromBucket(name, size).also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() } } }
        val other = server.objects.values.first()
        refused("hash") { DropInbox(File(dir, "second")).take(manifest("1"), serverKey, device) { _, _ -> other } }
        refused("hash") { inbox.take(manifest("2"), serverKey, device) { _, _ -> ByteArray(10) } }
        assertEquals(TestServer.SEQ1, inbox.seq())
        assertArrayEquals(before, inbox.file("ack.json")!!.readBytes())
        // The next honest attempt goes through.
        assertEquals(2, inbox.take(manifest("2"), serverKey, device, fromBucket))
    }

    @Test fun readersDoNotWaitForADownload() {
        inbox.take(manifest("1"), serverKey, device, fromBucket)
        val before = inbox.version("ack.json")
        var seen: String? = null
        inbox.take(manifest("2"), serverKey, device) { name, size ->
            // While this download is under way the pages' thread asks for something (a route is chosen, the workout
            // picker opens). It must be answered at once, with what is in force, not after the network.
            val answered = java.util.concurrent.CountDownLatch(1)
            Thread { seen = inbox.version("ack.json"); inbox.text("routes.json"); inbox.workouts(); answered.countDown() }.apply { isDaemon = true; start() }
            assertTrue("a reader waited for the download", answered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            fromBucket(name, size)
        }
        assertEquals(before, seen)
        assertArrayEquals(plain("2", "ack.json"), inbox.file("ack.json")!!.readBytes())
    }

    @Test fun storageThatCannotBeWrittenIsARefusalAndTheNextAttemptGoesThrough() {
        File(dir, "objects").writeText("in the way")                                       // no object can be stored
        refused("storage") { inbox.take(manifest("1"), serverKey, device, fromBucket) }
        assertEquals(0L, inbox.seq())
        File(dir, "objects").delete()
        assertEquals(5, inbox.take(manifest("1"), serverKey, device, fromBucket))
        // The switch itself cannot be made: the manifest in force stays, and nothing it names is lost.
        File(dir, "manifest.json.part").mkdirs(); File(dir, "manifest.json.part/x").writeText("in the way")
        refused("storage") { inbox.take(manifest("2"), serverKey, device, fromBucket) }
        assertEquals(TestServer.SEQ1, inbox.seq())
        assertArrayEquals(plain("1", "route/102.json"), inbox.file("route/102.json")!!.readBytes())
    }

    @Test fun confirmedJudgesOnlyTheLogsTheAcknowledgementCovers() {
        val ack = mapOf("ride-20260210-100000.log" to 500L, "ride-20260212-100000.log" to 900L)
        assertTrue(Drop.acknowledged(ack, "ride-20260210-100000.log", 500))
        assertTrue(!Drop.acknowledged(ack, "ride-20260212-100000.log", 901))                // the server holds less than the Karoo
        assertTrue(!Drop.acknowledged(ack, "ride-20260211-100000.log", 10))                 // within what it covers, and missing
        assertTrue(!Drop.acknowledged(emptyMap(), "ride-20260211-100000.log", 10))          // no acknowledgement at all
        // The server lists its newest 400 logs only: the 401st must not end "confirmed" for good.
        assertTrue(Drop.acknowledged(ack, "ride-20260101-100000.log", 10))
        // A log that stayed empty (the app was stopped in its first second) is never sent, so the server never lists it.
        assertTrue(Drop.acknowledged(ack, "ride-20260211-100000.log", 0))
    }

    @Test fun objectOpensOnlyUnderItsOwnRoleName() {
        val sealed = server.objects.values.first()
        refused("name") { DropWire.openOut(sealed, "manifest", serverKey, device) }
        refused("name") { DropWire.openOut(manifest("1"), "settings.json", serverKey, device) }
    }

    @Test fun routesAndSettingsParse() {
        inbox.take(manifest("1"), serverKey, device, fromBucket)
        val list = Routes.parseList(inbox.text("routes.json")!!)
        assertEquals(listOf("101", "102"), list.map { it.id })
        assertEquals(95, list[0].timeS); assertEquals(90, list[0].timeLowS); assertEquals(104, list[0].timeHighS); assertNull(list[1].timeS); assertNull(list[1].timeText)
        assertEquals(true, list[0].starred); assertEquals(581, list[0].distanceM); assertEquals(2, list[0].cues); assertNull(list[1].cues)
        val route = Route.parse(inbox.text("route/101.json")!!)
        assertEquals(40, route.size); assertEquals(2, route.cues.size); assertEquals("Test loop", route.name)
        assertEquals(95, route.timeS); assertEquals(1, route.kmS!!.size); assertEquals(95, route.timeToGoS(0, 0))
        assertEquals(-1, Route.parse(inbox.text("route/102.json")!!).timeToGoS(0, 0))           // no estimate for this one
        assertEquals(0, Route.parse(inbox.text("route/102.json")!!).cues.size)             // cues null: a route without turn prompts
        assertEquals(305, org.json.JSONObject(inbox.text("settings.json")!!).getInt("ftp"))
    }

    @Test fun ftpIsTakenOnlyWhenPlausibleAndZonesFollow() {
        val was = Zones.ftp
        try {
            assertTrue(Zones.setFtp(300))
            assertEquals(listOf(165, 225, 270, 315, 360, 450), Zones.powerUpper.toList())
            assertEquals(4, Zones.power(300))
            assertTrue(!Zones.setFtp(0) && !Zones.setFtp(5000))
            assertEquals(300, Zones.ftp)
        } finally { Zones.setFtp(was) }
    }
}
