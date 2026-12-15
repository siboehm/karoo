package dev.karooride

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Planned workouts: the file format (docs/workouts-format.md, [TestWorkouts]), their way from a computer ([LocalFiles]) or
 * from the optional server ([TestServer]) to the picker, the sounds' distinctness and the hood button's table.
 * (Robolectric only for org.json.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkoutAppTest {
    init { useTestSetup() }

    private val server = TestServer()
    private val serverKey = TestServer.SERVER.public
    private val device = TestServer.DEVICE.private
    private val sweet = TestWorkouts.SWEET_SPOT; private val threshold = TestWorkouts.THRESHOLD; private val vo2 = TestWorkouts.VO2
    /** Three workouts; a day later the first is gone and one has changed. */
    private val first = listOf(sweet, threshold, vo2).associate { "workout/${Workouts.parse(it)!!.id}.json" to it.toByteArray() }
    private val later = listOf(threshold.replace("\"tss\":98", "\"tss\":99"), vo2).associate { "workout/${Workouts.parse(it)!!.id}.json" to it.toByteArray() }
    private fun listed(files: Map<String, ByteArray>) = org.json.JSONArray().apply { for ((file, text) in files) Workouts.parse(String(text))!!.let { w ->
        put(org.json.JSONObject().put("id", w.id).put("file", file).put("planned_date", w.plannedDate).put("name", w.name).put("kind", "inside").put("duration_s", w.durationS).put("tss", w.tss).put("if", 0.85)) } }
    private val manifests = mapOf("1" to server.publish(TestServer.SEQ1, first, listed(first)), "2" to server.publish(TestServer.SEQ2, later, listed(later)))
    private lateinit var dir: File
    private lateinit var inbox: DropInbox
    private val fromBucket: (String, Int) -> ByteArray = { name, _ -> server.objects.getValue(name).copyOf() }
    private fun manifest(tag: String) = manifests.getValue(tag)
    private fun plain(tag: String, name: String) = (if (tag == "1") first else later).getValue(name)

    @Before fun fresh() { dir = File.createTempFile("inbox", "").apply { delete(); mkdirs() }; inbox = DropInbox(dir) }

    @Test fun workoutsArriveLikeRoutes() {
        assertTrue(inbox.workouts().isEmpty())
        inbox.take(manifest("1"), serverKey, device, fromBucket)
        val list = inbox.workouts()
        assertEquals(listOf("Two Long Ones", "Four Steady Ones", "Five Hard Ones"), list.map { it.name })
        assertEquals(listOf("2026-01-06", "2026-01-08", "2026-01-10"), list.map { it.plannedDate })
        assertEquals(3600, list[0].durationS); assertEquals(72, list[0].tss); assertEquals(0.85, list[0].intensity, 1e-9)
        for (w in list) {
            assertEquals("workout/${w.id}.json", w.file)
            assertArrayEquals(plain("1", w.file), inbox.file(w.file)!!.readBytes())           // the same verification and storage as any object
            assertNotNull(Workouts.parse(inbox.text(w.file)!!))
        }
        // A restart reads the same list from the manifest on disk.
        assertEquals(list.map { it.id }, DropInbox(dir).workouts().map { it.id })
    }

    @Test fun aLaterManifestDropsWhatLeftAndBringsWhatChanged() {
        inbox.take(manifest("1"), serverKey, device, fromBucket)
        val first = inbox.workouts()
        val gone = first[0]; val goneText = inbox.text(gone.file)!!
        val before = first.associate { it.id to inbox.version(it.file) }
        inbox.take(manifest("2"), serverKey, device, fromBucket)
        val now = inbox.workouts()
        assertEquals(listOf("Four Steady Ones", "Five Hard Ones"), now.map { it.name })
        assertNull("the workout that left the manifest is removed from the inbox", inbox.file(gone.file))
        assertEquals(1, now.count { inbox.version(it.file) != before[it.id] })                 // one of the two was changed
        for (w in now) assertArrayEquals(plain("2", w.file), inbox.file(w.file)!!.readBytes())
        // A workout that is being ridden does not depend on the inbox: RideService keeps the file's text with the
        // ride (prefs "workout") from the moment it is chosen, so it goes on though the server withdrew it. The copy
        // taken before the second manifest still parses and still runs:
        val riding = WorkoutEngine(Workouts.parse(goneText)!!.steps(onTheRoad = true))
        repeat(100) { riding.tick(200, true, 300) }
        assertEquals(100, riding.t); assertEquals(0, riding.index)
    }

    @Test fun manifestWithoutWorkoutsOrWithBrokenEntriesGivesNoneOfThem() {
        // Routes only: no `workouts` key at all.
        val old = DropInbox(File(dir, "old"))
        val route = """{"id":"1","name":"R","points":[[48.1,11.5,500,0],[48.1,11.6,500,7400]]}""".toByteArray()
        old.take(server.publish(1, mapOf("route/1.json" to route, "route/2.json" to route)), serverKey, device, fromBucket)
        assertTrue(old.workouts().isEmpty()); assertEquals(2, old.names("route/").size)
        // Entries that are not as the format says are left out one by one; a file the manifest does not hold is not offered.
        val names = setOf("workout/a.json")
        val list = org.json.JSONArray("""[{"id":"a","file":"workout/a.json","planned_date":"2026-01-12","name":"A","kind":"inside","duration_s":3600,"tss":70,"if":0.8},
            {"id":"b","file":"workout/b.json","planned_date":"2026-01-13","name":"B","duration_s":3600},
            {"id":"c","file":"workout/a.json","planned_date":"tomorrow","name":"C","duration_s":3600},
            {"id":"d","file":"workout/a.json","planned_date":"2026-01-14","name":"D"}, 7, {"file":"workout/a.json"}]""")
        assertEquals(listOf("a"), Workouts.parseList(list, names).map { it.id })
        assertTrue(Workouts.parseList(null, names).isEmpty())
    }

    @Test fun aWorkoutFileIsReadAsTheFormatSays() {
        val w = Workouts.parse(sweet)!!
        assertEquals("Two Long Ones", w.name); assertEquals("2026-01-06", w.plannedDate); assertEquals(3600, w.durationS); assertEquals("SweetSpot", w.zone)
        // Both ways of riding it are in the file; the bike decides, never the file's `kind` (this one says "inside").
        val road = w.steps(onTheRoad = true); val trainer = w.steps(onTheRoad = false)
        assertEquals("outside", w.variant(true)); assertEquals("inside", w.variant(false))
        assertEquals(6, road.size); assertEquals(8, trainer.size); assertEquals(3600, road.sumOf { it.s }); assertEquals(3600, trainer.sumOf { it.s })
        assertEquals(WorkoutStep("warmup", 420, 0.5, 0.85, ramp = true), road[0])
        assertEquals(WorkoutStep("work", 1200, 0.92, 0.92, name = "Sweet Spot"), road[2])
        assertEquals(listOf("warmup", "warmup", "warmup", "recovery", "work", "recovery", "work", "cooldown"), trainer.map { it.type })
        // A range outside (95 to 97 %), single targets inside.
        val range = Workouts.parse(threshold)!!
        assertEquals(0.95 to 0.97, range.steps(true)[2].let { it.lo to it.hi }); assertEquals(10, range.steps(true).size); assertEquals(18, range.steps(false).size)
        // Without one variant the other stands in; an unknown step type is steady; unknown fields are ignored.
        val only = Workouts.parse("""{"schema":1,"id":"x","name":"X","planned_date":"2026-01-12","duration_s":60,"new_field":{"a":1},
            "steps":[{"type":"surprise","s":60,"lo":0.6,"hi":0.7,"extra":true}],"steps_inside":[{"type":"steady","s":60,"lo":0.6,"hi":0.7}],"steps_outside":null}""")!!
        assertEquals("inside", only.variant(onTheRoad = true)); assertEquals(1, only.steps(true).size)
        assertEquals("steady", Workouts.parse("""{"schema":1,"id":"x","steps":[{"type":"surprise","s":60,"lo":0.6,"hi":0.7}]}""")!!.steps(true)[0].type)
        // Not offered: another schema, no steps, a step with no targets, too short, or out of bounds.
        for (bad in listOf("""{"schema":2,"id":"x","steps":[{"type":"work","s":60,"lo":0.9,"hi":0.9}]}""", """{"schema":1,"id":"x"}""", """{"schema":1,"id":"x","steps":[]}""",
            """{"schema":1,"id":"x","steps":[{"type":"work","s":60}]}""", """{"schema":1,"id":"x","steps":[{"type":"work","s":0,"lo":0.9,"hi":0.9}]}""",
            """{"schema":1,"id":"x","steps":[{"type":"work","s":60,"lo":0.9,"hi":3.0}]}""", """{"schema":1,"id":"x","steps":[{"type":"work","s":60,"lo":0.9,"hi":0.8}]}""", "not json"))
            assertNull(bad, Workouts.parse(bad))
    }

    @Test fun aWorkoutFromTheCableIsListedAndRead() {
        val was = LocalFiles.dir; val none = Routes.inbox; LocalFiles.dir = dir; Routes.inbox = null
        try {
            assertTrue(Workouts.list().isEmpty())
            File(dir, "workouts").mkdirs(); File(dir, "workouts/two.json").writeText(sweet); File(dir, "workouts/broken.json").writeText("{"); File(dir, "workouts/notes.txt").writeText("x")
            val w = Workouts.list().single()
            assertEquals("Two Long Ones", w.name); assertEquals("file:two.json", w.file); assertEquals(3600, w.durationS)
            assertEquals(sweet, Workouts.text(w))
        } finally { LocalFiles.dir = was; Routes.inbox = none }
    }

    @Test fun oneVariantThatCannotBeRiddenDoesNotTakeTheWorkout() {
        // An outside range with lo above hi: that variant is refused, and only that one. The workout is planned "outside", so
        // `steps` is the same broken list, and the workout is still there, ridden by its inside steps.
        val half = Workouts.parse("""{"schema":1,"id":"x","kind":"outside","steps":[{"type":"work","s":600,"lo":0.99,"hi":0.95}],
            "steps_inside":[{"type":"work","s":300,"lo":0.95,"hi":0.95},{"type":"work","s":300,"lo":0.99,"hi":0.99}],"steps_outside":[{"type":"work","s":600,"lo":0.99,"hi":0.95}]}""")!!
        assertEquals("inside", half.variant(onTheRoad = true)); assertEquals(2, half.steps(onTheRoad = true).size); assertEquals(2, half.steps(onTheRoad = false).size)
    }

    @Test fun aTargetOfZeroIsAStepWithoutATarget() {
        // TrainerRoad has stretches without a target, written as 0 % of FTP, and ramps that end at 0. Such a step is ridden
        // as it stands (free: no target); it does not cost the variant, let alone the workout.
        val free = Workouts.parse("""{"schema":1,"id":"x","steps":[{"type":"warmup","s":300,"lo":0.5,"hi":0.5},{"type":"steady","s":600,"lo":0,"hi":0},{"type":"cooldown","s":120,"from":0.4,"to":0}],
            "steps_inside":[{"type":"warmup","s":300,"lo":0.5,"hi":0.5},{"type":"steady","s":600,"lo":0,"hi":0},{"type":"cooldown","s":120,"from":0.4,"to":0}],
            "steps_outside":[{"type":"warmup","s":300,"lo":0.5,"hi":0.5},{"type":"steady","s":600,"lo":0.0,"hi":0.0},{"type":"cooldown","s":120,"from":0.4,"to":0.0}]}""")!!
        for (road in listOf(true, false)) {
            val s = free.steps(road)
            assertEquals(3, s.size); assertEquals(if (road) "outside" else "inside", free.variant(road))
            assertTrue(s[1].free); assertEquals(0.0 to 0.0, s[1].target(100)); assertTrue(!s[0].free && !s[2].free)
            assertEquals(0.0, s[2].target(120).first, 1e-9)                          // a ramp's band never reaches under zero
        }
        // Still not targets: negative, or beyond 250 %.
        assertNull(Workouts.parse("""{"schema":1,"id":"x","steps":[{"type":"work","s":60,"lo":-0.1,"hi":0.5}]}"""))
        assertNull(Workouts.parse("""{"schema":1,"id":"x","steps":[{"type":"work","s":60,"from":0.5,"to":2.6}]}"""))
    }

    @Test fun todaysWorkoutIsOfferedFirstWhateverItsKind() {
        fun info(id: String, date: String, kind: String) = WorkoutInfo(id, "workout/$id.json", date, id, kind, 3600, 70, 0.8)
        val list = listOf(info("past2", "2026-01-10", "inside"), info("past1", "2026-01-11", "outside"), info("today", "2026-01-12", "inside"), info("sat", "2026-01-14", "outside"), info("tue", "2026-01-17", "inside"))
        assertEquals(listOf("today", "sat", "tue", "past1", "past2"), Workouts.order(list, "2026-01-12").map { it.id })
        assertEquals(listOf("sat", "tue", "today", "past1", "past2"), Workouts.order(list, "2026-01-13").map { it.id })      // nothing planned that day
    }

    @Test fun noTwoSoundsShareAShape() {
        val shapes = Sounds.PATTERNS.keys.associateWith { Sounds.shape(it) }
        for ((name, shape) in shapes) println("SOUND %-8s %-34s %s".format(name, shape, Sounds.PATTERNS.getValue(name).joinToString(" ") { (f, ms) -> if (f == null) "–$ms" else "$f/$ms" }))
        assertEquals("two sounds would be heard as the same: $shapes", shapes.size, shapes.values.toSet().size)
        // Every workout sound is at the turn pip's level: well under the radar's pitch, and no note longer than the all-clear's.
        for (name in listOf("wocount", "wostep", "wostart", "woend", "woready")) for ((f, ms) in Sounds.PATTERNS.getValue(name)) if (f != null) { assertTrue(name, f <= 1000); assertTrue(name, ms <= 170) }
        assertNull(Sounds.forWorkout(WorkoutEngine.Kind.HOLD))                                  // nothing while holding
        assertEquals("woready", Sounds.forWorkout(WorkoutEngine.Kind.READY)); assertEquals("wostart", Sounds.forWorkout(WorkoutEngine.Kind.WORK_START))
    }

    @Test fun rightHoodButtonStartsAWaitingIntervalAndOtherwiseTurnsThePage() {
        assertEquals("nextpage", Di2.dflyAction("nextpage", intervalWaiting = false))
        assertEquals("start", Di2.dflyAction("nextpage", intervalWaiting = true))
        assertEquals("honk", Di2.dflyAction("honk", intervalWaiting = true)); assertEquals("honk", Di2.dflyAction("honk", intervalWaiting = false))   // the horn is always the horn
        assertEquals(mapOf("nextpage" to "start"), Di2.DFLY_WHILE_WAITING)
        // And the engine logs which input it was.
        val e = WorkoutEngine(listOf(WorkoutStep("recovery", 5, 0.4, 0.4), WorkoutStep("work", 60, 0.92, 0.92)))
        repeat(5) { e.tick(100, true, 300) }
        assertTrue(e.go("hood").any { it.log.startsWith("start n=2") && " by=hood " in it.log })
    }
}
