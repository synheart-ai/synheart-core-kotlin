package ai.synheart.core.bridge

import java.math.BigInteger
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec

/**
 * Pure helpers for sync-space key agreement, kept free of Android APIs so the
 * JVM unit tests can reach them.
 *
 * Space sharing (core-runtime 0.47.0) asks the host for P-256 ECDH with the
 * key under `<device_id>.space.agreement`, through the callback registered
 * with `synheart_core_sdk_set_key_agreement_callback`. Every other alias,
 * `<device_id>.space.content` included, is a signing key. An Android Keystore
 * key is for signing or for agreement, never both.
 */
internal object SpaceKeyAgreement {
    const val AGREEMENT_ALIAS_SUFFIX = ".space.agreement"

    /** Length of an uncompressed P-256 point: `0x04 || X32 || Y32`. */
    const val UNCOMPRESSED_POINT_LEN = 65

    /** Length of the shared secret the runtime expects (the x coordinate). */
    const val SHARED_SECRET_LEN = 32

    /** Whether [id] names a key-agreement key rather than a signing key. */
    fun isAgreementAlias(id: String): Boolean = id.endsWith(AGREEMENT_ALIAS_SUFFIX)

    /**
     * The peer's public key from an uncompressed P-256 point (65 bytes, `0x04`
     * first) on the curve described by [params], or null when the bytes are
     * not such a point. The on-curve check is explicit: not every provider
     * rejects an off-curve point before the agreement.
     */
    fun peerPublicKey(bytes: ByteArray, params: ECParameterSpec): ECPublicKey? {
        if (bytes.size != UNCOMPRESSED_POINT_LEN || bytes[0] != 0x04.toByte()) return null
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        if (!isOnCurve(x, y, params)) return null
        return try {
            KeyFactory.getInstance("EC")
                .generatePublic(ECPublicKeySpec(ECPoint(x, y), params)) as ECPublicKey
        } catch (e: Exception) {
            null
        }
    }

    /** y² = x³ + ax + b (mod p), with both coordinates in [0, p). */
    fun isOnCurve(x: BigInteger, y: BigInteger, params: ECParameterSpec): Boolean {
        val field = params.curve.field as? ECFieldFp ?: return false
        val p = field.p
        if (x.signum() < 0 || x >= p || y.signum() < 0 || y >= p) return false
        val lhs = y.modPow(BigInteger.valueOf(2), p)
        val rhs = x.modPow(BigInteger.valueOf(3), p)
            .add(params.curve.a.multiply(x))
            .add(params.curve.b)
            .mod(p)
        return lhs == rhs
    }

    /** Big-endian magnitude → fixed 32-byte big-endian (strip sign byte / left-pad). */
    fun toFixed32(value: BigInteger): ByteArray {
        val mag = value.toByteArray().let {
            if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it
        }
        require(mag.size <= 32) { "integer too large for P-256" }
        val out = ByteArray(32)
        System.arraycopy(mag, 0, out, 32 - mag.size, mag.size)
        return out
    }
}
