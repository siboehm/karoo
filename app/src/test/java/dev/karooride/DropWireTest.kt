package dev.karooride

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.security.spec.MGF1ParameterSpec
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/** The chunk format the app writes for the optional server ([DropWire.seal]), opened the way a server has to. */
class DropWireTest {
    init { useTestSetup() }

    private val name = "ride-20260102-030405.log"
    private val start = 1000L
    private val plain = (0 until 60).joinToString("") { "${1_700_000_000_000 + it * 1000} gps 48.100000 ${"%.6f".format(java.util.Locale.US, 11.5 + it * 1e-6)} alt=500.0 acc=3.0 spd=5.00\n" }.toByteArray()
    private val publicKey = TestServer.SERVER.public

    private class Opened(val name: String, val start: Long, val end: Long, val plain: ByteArray)

    /** What a server does: check the MAC, unwrap, decrypt, inflate. */
    private fun open(blob: ByteArray): Opened {
        val privateKey = TestServer.SERVER.private
        val b = ByteBuffer.wrap(blob)
        val magic = ByteArray(4).also { b.get(it) }
        assertEquals("KDRP", String(magic)); assertEquals(DropWire.VERSION, b.get().toInt())
        val n = ByteArray(b.get().toInt()).also { b.get(it) }
        val from = b.long; val until = b.long
        val wrapped = ByteArray(b.short.toInt()).also { b.get(it) }
        val iv = ByteArray(16).also { b.get(it) }
        val body = ByteArray(b.remaining() - 32).also { b.get(it) }
        val mac = ByteArray(32).also { b.get(it) }
        val keys = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").run {
            init(Cipher.DECRYPT_MODE, privateKey, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)); doFinal(wrapped)
        }
        assertEquals(64, keys.size)
        val expected = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(keys, 32, 32, "HmacSHA256")); doFinal(blob.copyOf(blob.size - 32)) }
        assertArrayEquals("MAC", expected, mac)
        val packed = Cipher.getInstance("AES/CBC/PKCS5Padding").run { init(Cipher.DECRYPT_MODE, SecretKeySpec(keys, 0, 32, "AES"), IvParameterSpec(iv)); doFinal(body) }
        val out = ByteArray((until - from).toInt() + 1)
        val got = Inflater().run { setInput(packed); inflate(out) }
        return Opened(String(n), from, until, out.copyOf(got))
    }

    @Test fun sealedChunkOpensToTheSameBytes() {
        // A buffer longer than what is sent: only the first `plain.size` bytes belong to the chunk.
        val blob = DropWire.seal(name, start, plain + ByteArray(100) { 'x'.code.toByte() }, plain.size, publicKey)
        val o = open(blob)
        assertEquals(name, o.name); assertEquals(start, o.start); assertEquals(start + plain.size, o.end)
        assertArrayEquals(plain, o.plain)
        assertTrue("repetitive text shrinks", blob.size < plain.size)
    }

    @Test fun twoChunksOfTheSameBytesDiffer() {
        assertTrue(!DropWire.seal(name, 0, plain, plain.size, publicKey).contentEquals(DropWire.seal(name, 0, plain, plain.size, publicKey)))
    }

    @Test fun onlyWholeLinesAreCut() {
        val b = "1 a\n2 b\n3 c".toByteArray()
        assertEquals(8, DropWire.cut(b, b.size, atEnd = false))          // the unfinished third line waits
        assertEquals(b.size, DropWire.cut(b, b.size, atEnd = true))      // a closed log goes up to its last byte
        assertEquals(4, DropWire.cut(b, 6, atEnd = false))
        assertEquals(3, DropWire.cut(b, 3, atEnd = false))               // no line end at all: sent as it is
        assertEquals(8, DropWire.cut(b, 8, atEnd = false))
    }
}
