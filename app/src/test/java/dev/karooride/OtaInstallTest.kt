package dev.karooride

import android.content.Context
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

/**
 * The Android half of an update ([Ota.install]) against Robolectric's package installer: the file is checked against
 * what the signed `app.json` says before Android sees it, one session is committed, and a version is tried once.
 * What the real Karoo's Android makes of the session is not something a JVM test can say.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OtaInstallTest {
    init { useTestSetup() }

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val asleep = OtaSituation(asleep = true, moving = false, rideOpen = false, workout = false, indoor = false, bench = false, batteryPct = 80, charging = true)
    private lateinit var dir: File
    private lateinit var logs: File
    private val apk = ByteArray(5000) { (it * 7).toByte() }
    private val newer get() = Ota.installed + 1

    private fun sha(b: ByteArray) = DropInbox.hex(MessageDigest.getInstance("SHA-256").digest(b))

    /** An inbox as a sync leaves it: `app.json` and `app.apk` named by the manifest in force. */
    private fun inbox(json: String, file: ByteArray? = apk) {
        File(dir, "objects").mkdirs()
        File(dir, "objects/j").writeText(json)
        file?.let { File(dir, "objects/a").writeBytes(it) }
        File(dir, "manifest.json").writeText("""{"seq":5,"objects":[{"name":"app.json","sha256":"j"}${if (file != null) """,{"name":"app.apk","sha256":"a"}""" else ""}]}""")
        Routes.inbox = DropInbox(dir)
    }
    private fun json(vc: Long = newer, hash: String = sha(apk), size: Int = apk.size) = """{"commit":"0123abcdef","file":"app.apk","sha256":"$hash","size":$size,"version_code":$vc}"""
    /** What Android would read from the stored file: its package and version code. */
    private fun archive(pkg: String = ctx.packageName, vc: Long = newer) {
        shadowOf(ctx.packageManager).setPackageArchiveInfo(Routes.inbox!!.file("app.apk")!!.path, PackageInfo().apply { packageName = pkg; longVersionCode = vc })
    }
    private fun tried() = ctx.getSharedPreferences("ota", Context.MODE_PRIVATE).getLong("tried", 0L)
    private fun sessions() = ctx.packageManager.packageInstaller.allSessions
    private fun log() = logs.listFiles()!!.joinToString("") { it.readText() }

    @Before fun setUp() {
        dir = File(ctx.cacheDir, "out-${System.nanoTime()}"); logs = File(ctx.cacheDir, "logs-${System.nanoTime()}")
        Recorder.close(); Recorder.open(logs)
        ctx.getSharedPreferences("ota", Context.MODE_PRIVATE).edit().clear().commit()
        Live.asleep.value = true
    }
    @After fun tearDown() { Recorder.close(); Routes.inbox = null; Live.asleep.value = false }

    @Test fun theCheckedFileIsHandedToAndroidOnce() {
        inbox(json()); archive()
        val offer = Ota.offer()!!
        assertEquals(newer, offer.versionCode); assertTrue(Ota.pending(ctx))
        Ota.install(ctx, offer, asleep)
        Recorder.flush()
        assertEquals(1, sessions().size)
        assertEquals(ctx.packageName, sessions()[0].appPackageName)
        assertEquals(newer, tried())
        assertTrue(log(), log().contains("ota install vc=$newer from=${Ota.installed} commit=0123abcdef size=5000 bat=80 charging=1"))
        // Whatever comes of it: this version is not pending any more, and the policy refuses it.
        assertTrue(!Ota.pending(ctx))
        assertEquals("tried", OtaPolicy.refusal(offer, Ota.installed, tried(), asleep))
    }

    @Test fun aFileThatIsNotWhatTheManifestNamesNeverReachesAndroid() {
        // Other bytes than the signed app.json says (a damaged store): refused, and not looked at again.
        inbox(json(hash = "0".repeat(64))); archive()
        Ota.install(ctx, Ota.offer()!!, asleep)
        assertEquals(0, sessions().size); assertEquals(newer, tried())
        ctx.getSharedPreferences("ota", Context.MODE_PRIVATE).edit().clear().commit()
        // An APK of another app, or of another version than the server said.
        inbox(json()); archive(pkg = "com.other")
        Ota.install(ctx, Ota.offer()!!, asleep)
        inbox(json()); archive(vc = newer + 5)
        Ota.install(ctx, Ota.offer()!!, asleep)
        // The file is not there at all: nothing to hand over, and it may still come.
        ctx.getSharedPreferences("ota", Context.MODE_PRIVATE).edit().clear().commit()
        inbox(json(), file = null)
        Ota.install(ctx, Ota.offer()!!, asleep)
        Recorder.flush()
        assertEquals(0, sessions().size); assertEquals(0L, tried())
        val said = log()
        for (word in listOf("hash", "package", "version", "missing")) assertTrue("$word in $said", said.contains("ota refused $word vc=$newer"))
    }

    @Test fun touchedInTheLastMomentItWaits() {
        inbox(json()); archive()
        Live.asleep.value = false                       // a button, between the question and the install
        Ota.install(ctx, Ota.offer()!!, asleep)
        assertEquals(0, sessions().size); assertEquals(0L, tried()); assertTrue(Ota.pending(ctx))
    }

    @Test fun aBuildSaysWhichItIsAndThatItRuns() {
        Ota.started(ctx)
        assertTrue(!Ota.healthy(ctx, 3))                // the ride loop has not ticked: not ok yet
        assertTrue(Ota.healthy(ctx, 60))
        Ota.started(ctx); assertTrue(Ota.healthy(ctx, 0))       // said once per build
        Recorder.flush()
        val said = log()
        assertTrue(said, said.contains("ota installed vc=${Ota.installed} from=0 how=cable"))
        assertTrue(said, said.contains("ota slow vc=${Ota.installed} ticks=3"))
        assertEquals(1, Regex("ota ok vc=${Ota.installed} from=0 starts=1 ticks=60").findAll(said).count())
        // A build that keeps starting without ever saying ok is counted.
        ctx.getSharedPreferences("ota", Context.MODE_PRIVATE).edit().remove("confirmed").commit()
        Ota.started(ctx); Recorder.flush()
        assertTrue(log().contains("ota unconfirmed vc=${Ota.installed} starts=2"))
    }
}
