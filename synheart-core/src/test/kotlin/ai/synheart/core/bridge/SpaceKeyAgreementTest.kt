package ai.synheart.core.bridge

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.KeyAgreement

/**
 * The JVM-reachable half of the space-sharing key agreement. The Keystore half
 * (`PURPOSE_AGREE_KEY`, Android 12+) only runs on a device.
 */
class SpaceKeyAgreementTest {

    private fun keyPair() = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun uncompressed(pub: ECPublicKey): ByteArray =
        byteArrayOf(0x04) + SpaceKeyAgreement.toFixed32(pub.w.affineX) +
            SpaceKeyAgreement.toFixed32(pub.w.affineY)

    @Test
    fun `only the space agreement alias is an agreement key`() {
        assertTrue(SpaceKeyAgreement.isAgreementAlias("3f2a9c1e.space.agreement"))
        assertFalse(SpaceKeyAgreement.isAgreementAlias("3f2a9c1e"))
        assertFalse(SpaceKeyAgreement.isAgreementAlias("3f2a9c1e.space.content"))
        assertFalse(SpaceKeyAgreement.isAgreementAlias("3f2a9c1e.space.agreement.old"))
    }

    @Test
    fun `peerPublicKey takes only an uncompressed point on the curve`() {
        val pub = keyPair().public as ECPublicKey
        val point = uncompressed(pub)
        assertEquals(65, point.size)
        assertNotNull(SpaceKeyAgreement.peerPublicKey(point, pub.params))
        assertNull("64 bytes", SpaceKeyAgreement.peerPublicKey(point.copyOf(64), pub.params))
        val compressed = point.copyOf().also { it[0] = 0x02 }
        assertNull("not 0x04", SpaceKeyAgreement.peerPublicKey(compressed, pub.params))
        val offCurve = point.copyOf().also { it[64] = (it[64].toInt() xor 1).toByte() }
        assertNull("not on the curve", SpaceKeyAgreement.peerPublicKey(offCurve, pub.params))
    }

    @Test
    fun `a parsed peer point agrees to the same 32-byte secret both ways`() {
        val mine = keyPair()
        val other = keyPair()
        val params = (mine.public as ECPublicKey).params

        val peer = SpaceKeyAgreement.peerPublicKey(uncompressed(other.public as ECPublicKey), params)!!
        val ours = KeyAgreement.getInstance("ECDH").run {
            init(mine.private)
            doPhase(peer, true)
            generateSecret()
        }
        val theirs = KeyAgreement.getInstance("ECDH").run {
            init(other.private)
            doPhase(mine.public, true)
            generateSecret()
        }
        assertEquals(SpaceKeyAgreement.SHARED_SECRET_LEN, ours.size)
        assertArrayEquals(theirs, ours)
    }

    @Test
    fun `toFixed32 left-pads and strips the sign byte`() {
        assertEquals(32, SpaceKeyAgreement.toFixed32(BigInteger.ONE).size)
        assertEquals(1, SpaceKeyAgreement.toFixed32(BigInteger.ONE)[31].toInt())
        val high = BigInteger(1, ByteArray(32) { 0xff.toByte() })
        assertArrayEquals(ByteArray(32) { 0xff.toByte() }, SpaceKeyAgreement.toFixed32(high))
    }
}
