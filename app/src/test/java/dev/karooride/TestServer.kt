package dev.karooride

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PSSParameterSpec
import java.util.zip.Deflater
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/**
 * The other end of the optional sync ([Drop], [DropInbox]), for the tests: it seals and signs what a server would put
 * under `out/`. The keys are made afresh in every run. The byte layout is the one [DropWire.openOut] reads.
 */
class TestServer {
    companion object {
        private fun rsa(): KeyPair = KeyPairGenerator.getInstance("RSA").run { initialize(2048); generateKeyPair() }
        val SERVER = rsa(); val DEVICE = rsa(); private val STRANGER = rsa()
        const val SEQ1 = 1_700_000_000_000L; const val SEQ2 = SEQ1 + 600_000
        private val random = SecureRandom()

        fun seal(role: String, plain: ByteArray, signer: KeyPair = SERVER): ByteArray {
            val keys = ByteArray(64).also(random::nextBytes); val iv = ByteArray(16).also(random::nextBytes)
            val wrapped = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").run {
                init(Cipher.ENCRYPT_MODE, DEVICE.public, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)); doFinal(keys) }
            val packed = ByteArrayOutputStream().also { o -> Deflater().run { setInput(plain); finish(); val b = ByteArray(4096); while (!finished()) o.write(b, 0, deflate(b)); end() } }.toByteArray()
            val body = Cipher.getInstance("AES/CBC/PKCS5Padding").run { init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys, 0, 32, "AES"), IvParameterSpec(iv)); doFinal(packed) }
            val out = ByteArrayOutputStream(); val name = role.toByteArray()
            out.write("KDRO".toByteArray()); out.write(DropWire.VERSION); out.write(name.size); out.write(name)
            out.write(ByteBuffer.allocate(10).putLong(plain.size.toLong()).putShort(wrapped.size.toShort()).array()); out.write(wrapped); out.write(iv)
            out.write(ByteBuffer.allocate(4).putInt(body.size).array()); out.write(body)
            out.write(Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(keys, 32, 32, "HmacSHA256")); doFinal(out.toByteArray()) })
            val signature = Signature.getInstance("RSASSA-PSS").run { setParameter(PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1)); initSign(signer.private); update(out.toByteArray()); sign() }
            out.write(ByteBuffer.allocate(2).putShort(signature.size.toShort()).array()); out.write(signature)
            return out.toByteArray()
        }
    }

    /** Everything ever put there, by its name in the bucket. */
    val objects = LinkedHashMap<String, ByteArray>()
    private val sealed = HashMap<String, Pair<String, ByteArray>>()      // role + content -> bucket name, bytes: what did not change keeps its name

    /** A signed manifest over [files] (role name to content); [forged]: in the right format, signed by somebody else. */
    fun publish(seq: Long, files: Map<String, ByteArray>, workouts: JSONArray? = null, forged: Boolean = false): ByteArray {
        val list = JSONArray()
        for ((role, content) in files.toSortedMap()) {
            val (name, blob) = sealed.getOrPut(role + ":" + sha(content)) { seal(role, content).let { "out/c/" + sha(it).take(40) to it } }
            objects[name] = blob
            list.put(JSONObject().put("name", role).put("object", name).put("sha256", sha(blob)).put("size", blob.size))
        }
        val m = JSONObject().put("format", DropWire.VERSION).put("seq", seq).put("time_ms", seq).put("objects", list)
        if (workouts != null) m.put("workouts", workouts)
        return seal("manifest", m.toString().toByteArray(), if (forged) STRANGER else SERVER)
    }
    private fun sha(b: ByteArray) = DropInbox.hex(MessageDigest.getInstance("SHA-256").digest(b))
}
