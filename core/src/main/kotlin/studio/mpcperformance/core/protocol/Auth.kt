package studio.mpcperformance.core.protocol

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Remote Screen password proof:
 *   key          = PBKDF2-HMAC-SHA256(utf8(password), "remote-screen/v1", 10000 iterations, 32 bytes)
 *   clientProof  = HMAC-SHA256(key, "RSCR-client" || serverNonce || clientNonce)
 *   serverProof  = HMAC-SHA256(key, "RSCR-server" || serverNonce || clientNonce)
 * The password never travels on the wire. The rest of the session is NOT encrypted.
 */
object RemoteScreenAuth {
    private val SALT = "remote-screen/v1".toByteArray(StandardCharsets.US_ASCII)
    private val CLIENT_LABEL = "RSCR-client".toByteArray(StandardCharsets.US_ASCII)
    private val SERVER_LABEL = "RSCR-server".toByteArray(StandardCharsets.US_ASCII)
    const val ITERATIONS = 10_000

    private fun hmac(key: ByteArray): Mac {
        // HMAC zero-pads the key to the block size, so a single zero byte is equivalent to an empty key
        // (SecretKeySpec rejects empty keys).
        val k = if (key.isEmpty()) ByteArray(1) else key
        return Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(k, "HmacSHA256")) }
    }

    /** PBKDF2-HMAC-SHA256 with a single 32-byte block (dkLen == hLen). */
    fun deriveKey(password: String, iterations: Int = ITERATIONS): ByteArray {
        val pw = password.toByteArray(StandardCharsets.UTF_8)
        try {
            val mac = hmac(pw)
            mac.update(SALT)
            mac.update(byteArrayOf(0, 0, 0, 1))
            var u = mac.doFinal()
            val t = u.copyOf()
            for (i in 1 until iterations) {
                u = mac.doFinal(u)
                for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
            }
            return t
        } finally {
            pw.fill(0)
        }
    }

    fun clientProof(key: ByteArray, serverNonce: ByteArray, clientNonce: ByteArray): ByteArray =
        proof(key, CLIENT_LABEL, serverNonce, clientNonce)

    fun serverProof(key: ByteArray, serverNonce: ByteArray, clientNonce: ByteArray): ByteArray =
        proof(key, SERVER_LABEL, serverNonce, clientNonce)

    private fun proof(key: ByteArray, label: ByteArray, sn: ByteArray, cn: ByteArray): ByteArray {
        val mac = hmac(key)
        mac.update(label); mac.update(sn); mac.update(cn)
        return mac.doFinal()
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun newNonce(random: SecureRandom = SecureRandom()): ByteArray = ByteArray(16).also { random.nextBytes(it) }
}
