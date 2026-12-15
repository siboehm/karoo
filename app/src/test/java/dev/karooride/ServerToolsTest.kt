package dev.karooride

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.KeyPair
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * The app against the real programs in tools/server: what `publish.py` seals the app takes in, and what the app seals
 * `wire.py` opens. Skipped on a computer without python3 or OpenSSL: the server is optional.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ServerToolsTest {
    init { useTestSetup() }
    @get:Rule val tmp = TemporaryFolder()
    private val tools = File("../tools/server").canonicalFile

    private fun run(vararg command: String): Pair<Int, String> = try {
        val p = ProcessBuilder(*command).redirectErrorStream(true).also { it.environment()["PYTHONDONTWRITEBYTECODE"] = "1" }.start()
        val out = p.inputStream.bufferedReader().readText()
        (if (p.waitFor(60, TimeUnit.SECONDS)) p.exitValue() else -1) to out
    } catch (e: java.io.IOException) { -1 to "" }

    private fun python(script: String, vararg args: String): String {
        assumeTrue("tools/server is there", File(tools, "wire.py").isFile)
        assumeTrue("python3", run("python3", "--version").first == 0)
        assumeTrue("OpenSSL", run("openssl", "version").second.startsWith("OpenSSL"))
        val (code, out) = run("python3", "-c", "import sys; sys.path.insert(0, sys.argv[1])\n$script", tools.path, *args)
        assertEquals(out, 0, code)
        return out
    }

    private fun pem(kind: String, der: ByteArray, name: String) = tmp.newFile(name).apply {
        writeText("-----BEGIN $kind KEY-----\n${Base64.getMimeEncoder().encodeToString(der)}\n-----END $kind KEY-----\n") }.path
    private fun public(k: KeyPair, name: String) = pem("PUBLIC", k.public.encoded, name)
    private fun private(k: KeyPair, name: String) = pem("PRIVATE", k.private.encoded, name)

    @Test fun theAppTakesInWhatTheServerPublishes() {
        val bucket = tmp.newFolder("bucket")
        // publish.py itself, with a folder in the place of the bucket.
        python("""
import os, publish
root, device, server, state = sys.argv[2:6]
class Bucket:
    def upload(self, name, data):
        p = os.path.join(root, name); os.makedirs(os.path.dirname(p), exist_ok=True); open(p, "wb").write(data)
    def list(self, prefix, limit): return []
publish.publish(Bucket(), {"settings.json": b'{"ftp":250}', "route/loop.json": b'{"name":"Loop"}'}, [], state, device, server, 1700000000000)
""", bucket.path, public(TestServer.DEVICE, "device.pem"), private(TestServer.SERVER, "server.pem"), File(tmp.root, "state.json").path)

        val inbox = DropInbox(tmp.newFolder("inbox"))
        val taken = inbox.take(File(bucket, "out/manifest").readBytes(), TestServer.SERVER.public, TestServer.DEVICE.private) { name, _ -> File(bucket, name).readBytes() }
        assertEquals(2, taken)
        assertEquals("""{"ftp":250}""", inbox.text("settings.json"))
        assertEquals("Loop", JSONObject(inbox.text("route/loop.json")!!).getString("name"))
    }

    @Test fun theServerOpensWhatTheAppSeals() {
        val text = (0 until 500).joinToString("") { "${1_700_000_000_000 + it} note line $it\n" }.toByteArray()
        val piece = tmp.newFile("piece").apply { writeBytes(DropWire.seal("ride-20260102-030405.log", 4096, text, text.size, TestServer.SERVER.public)) }
        val opened = File(tmp.root, "opened")
        val head = python("""
import wire
name, start, end, plain = wire.open_chunk(open(sys.argv[2], "rb").read(), sys.argv[3])
open(sys.argv[4], "wb").write(plain)
print(name, start, end)
""", piece.path, private(TestServer.SERVER, "server.pem"), opened.path)
        assertEquals("ride-20260102-030405.log 4096 ${4096 + text.size}", head.trim())
        assertArrayEquals(text, opened.readBytes())
    }
}
