package ai.synheart.core.bridge

import ai.synheart.auth.crypto.HardwareKeyManager
import ai.synheart.auth.crypto.KeyManaging
import ai.synheart.core.SynheartLogger
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.RequiresApi
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.KeyAgreement

/**
 * Device-auth crypto backed by the Android Keystore (via synheart-auth's
 * [HardwareKeyManager]), keyed by the runtime's `device_id`. Produces exactly
 * what the native runtime's crypto callbacks expect:
 *
 * - `generateKeyJson` → `{"x":"<b64url>","y":"<b64url>"}` P-256 public-key coords.
 * - `signBase64Url`   → base64url of the raw 64-byte `r||s` ES256 signature.
 *
 * The keystore key is reused across calls within a registration flow (load or
 * create), matching the iOS Secure Enclave behaviour.
 *
 * Space sharing (core-runtime 0.47.0) adds a key-agreement key under the alias
 * `<device_id>.space.agreement` ([SpaceKeyAgreement.isAgreementAlias]). An
 * Android Keystore key is for signing or for agreement, never both, so that
 * alias is kept here in the Keystore directly with `PURPOSE_AGREE_KEY`
 * (Android 12 and later) rather than through [HardwareKeyManager], which makes
 * signing keys only. Signing with it is refused; [agree] runs the ECDH.
 */
internal object DeviceAuthCrypto {

    private val keyManager: KeyManaging by lazy { HardwareKeyManager.create() }

    /** Reuse-or-create the key and return its public-key coordinates JSON, or null. */
    fun generateKeyJson(deviceId: String): String? =
        if (SpaceKeyAgreement.isAgreementAlias(deviceId)) {
            generateAgreementKeyJson(deviceId)
        } else {
            generateSigningKeyJson(deviceId)
        }

    private fun generateSigningKeyJson(deviceId: String): String? = try {
        val pub = if (keyManager.hasKey(deviceId)) {
            keyManager.getPublicKey(deviceId) ?: keyManager.generateKeyPair(deviceId)
        } else {
            keyManager.generateKeyPair(deviceId)
        }
        val coords = splitUncompressedPoint(pub)
        coords?.let { (x, y) -> "{\"x\":\"$x\",\"y\":\"$y\"}" }
            // A non-null key with an unexpected encoding is a distinct failure
            // from a key that could not be created, and both used to surface
            // identically.
            ?: run {
                SynheartLogger.log(
                    "[DeviceAuthCrypto] generateKey: public key was not an " +
                        "uncompressed P-256 point (${pub.size} bytes); device auth " +
                        "cannot proceed",
                )
                null
            }
    } catch (e: Exception) {
        // Never swallow this. The runtime can only report "platform crypto:
        // null callback result", so without the cause here a Keystore refusal
        // (no StrongBox, locked device, attestation unsupported) is
        // indistinguishable from an unwired callback — and the two have
        // completely different fixes.
        SynheartLogger.log(
            "[DeviceAuthCrypto] generateKey failed for device_id=$deviceId: " +
                "${e::class.java.name}: ${e.message}",
        )
        null
    }

    /** Sign `data` (SHA-256 then ES256) and return base64url of raw 64-byte `r||s`, or null. */
    fun signBase64Url(deviceId: String, data: ByteArray): String? = try {
        require(!SpaceKeyAgreement.isAgreementAlias(deviceId)) {
            "refusing to sign with the key-agreement key"
        }
        // HardwareKeyManager.sign uses SHA256withECDSA (hash-then-sign) and
        // returns a DER signature; the runtime wants the raw compact form.
        val der = keyManager.sign(data, deviceId)
        base64Url(derToRawRS(der))
    } catch (e: Exception) {
        SynheartLogger.log(
            "[DeviceAuthCrypto] sign failed for device_id=$deviceId: " +
                "${e::class.java.name}: ${e.message}",
        )
        null
    }

    fun keyExists(deviceId: String): Boolean = try {
        if (SpaceKeyAgreement.isAgreementAlias(deviceId)) {
            keystore().containsAlias(agreementAlias(deviceId))
        } else {
            keyManager.hasKey(deviceId)
        }
    } catch (e: Exception) {
        SynheartLogger.log("[DeviceAuthCrypto] keyExists failed: ${e.message}")
        false
    }

    fun deleteKey(deviceId: String): Boolean = try {
        if (SpaceKeyAgreement.isAgreementAlias(deviceId)) {
            val ks = keystore()
            val alias = agreementAlias(deviceId)
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        } else {
            keyManager.deleteKey(deviceId)
        }
        true
    } catch (e: Exception) {
        SynheartLogger.log("[DeviceAuthCrypto] deleteKey failed: ${e.message}")
        false
    }

    // ---- Key agreement (space sharing) ------------------------------------ //

    /**
     * Whether this device can hold a key-agreement key: Keystore gained
     * `PURPOSE_AGREE_KEY` in Android 12 (API 31). Below it the device cannot
     * take part in space sharing, and the SDK does not register the callback.
     */
    val keyAgreementSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"

    /** Keystore alias of the agreement key for [deviceId] (already ending `.space.agreement`). */
    private fun agreementAlias(deviceId: String): String = "synheart_core_agreement_$deviceId"

    private fun keystore(): KeyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    /**
     * Create a fresh P-256 Keystore key with `PURPOSE_AGREE_KEY` under
     * [deviceId] and return its public-key coordinates JSON, or null (Android
     * below 12, or a Keystore failure). Like the reference Android host, each
     * call replaces the key under the alias.
     */
    private fun generateAgreementKeyJson(deviceId: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            SynheartLogger.log(
                "[DeviceAuthCrypto] generateKey($deviceId): key agreement needs Android 12+ " +
                    "(API ${Build.VERSION.SDK_INT}); space sharing is unavailable",
            )
            return null
        }
        return try {
            val pub = createAgreementKey(agreementAlias(deviceId))
            val x = base64Url(SpaceKeyAgreement.toFixed32(pub.w.affineX))
            val y = base64Url(SpaceKeyAgreement.toFixed32(pub.w.affineY))
            "{\"x\":\"$x\",\"y\":\"$y\"}"
        } catch (e: Exception) {
            SynheartLogger.log(
                "[DeviceAuthCrypto] generateKey($deviceId) (agreement) failed: " +
                    "${e::class.java.name}: ${e.message}",
            )
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun createAgreementKey(alias: String): ECPublicKey {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_AGREE_KEY)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .build()
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE_PROVIDER)
        kpg.initialize(spec)
        return kpg.generateKeyPair().public as ECPublicKey
    }

    /**
     * P-256 ECDH between the Keystore key under [deviceId] (a
     * `*.space.agreement` key from [generateKeyJson]) and [peer], an
     * uncompressed point (65 bytes, `0x04` first). Returns the 32-byte shared
     * secret (the x coordinate), or null on any failure: Android below 12, a
     * peer that is not a valid point, no such key. The private key never
     * leaves the Keystore.
     */
    fun agree(deviceId: String, peer: ByteArray): ByteArray? {
        if (!keyAgreementSupported) {
            SynheartLogger.log(
                "[DeviceAuthCrypto] keyAgreement($deviceId): needs Android 12+ (API ${Build.VERSION.SDK_INT})",
            )
            return null
        }
        if (!SpaceKeyAgreement.isAgreementAlias(deviceId)) {
            SynheartLogger.log("[DeviceAuthCrypto] keyAgreement($deviceId): not an agreement key")
            return null
        }
        return try {
            val alias = agreementAlias(deviceId)
            val entry = keystore().getEntry(alias, null) as? KeyStore.PrivateKeyEntry
                ?: throw IllegalStateException("key not found: $alias")
            val params = (entry.certificate.publicKey as ECPublicKey).params
            val peerKey = SpaceKeyAgreement.peerPublicKey(peer, params)
                ?: throw IllegalArgumentException(
                    "peer is not an uncompressed P-256 point (len=${peer.size})",
                )
            val ka = KeyAgreement.getInstance("ECDH", KEYSTORE_PROVIDER)
            ka.init(entry.privateKey)
            ka.doPhase(peerKey, true)
            val secret = ka.generateSecret()
            check(secret.size == SpaceKeyAgreement.SHARED_SECRET_LEN) {
                "shared secret is ${secret.size} bytes, not ${SpaceKeyAgreement.SHARED_SECRET_LEN}"
            }
            secret
        } catch (e: Exception) {
            SynheartLogger.log(
                "[DeviceAuthCrypto] keyAgreement($deviceId) failed: ${e::class.java.name}: ${e.message}",
            )
            null
        }
    }

    // ---- helpers --------------------------------------------------------- //

    /** X9.62 uncompressed point (0x04 || X32 || Y32) → (x, y) base64url. */
    private fun splitUncompressedPoint(point: ByteArray): Pair<String, String>? {
        if (point.size != 65 || point[0] != 0x04.toByte()) return null
        val x = point.copyOfRange(1, 33)
        val y = point.copyOfRange(33, 65)
        return base64Url(x) to base64Url(y)
    }

    /** DER `SEQUENCE { INTEGER r, INTEGER s }` → raw 64-byte `r||s` (32 each). */
    private fun derToRawRS(der: ByteArray): ByteArray {
        var i = 0
        require(der[i].toInt() and 0xff == 0x30) { "bad DER: no SEQUENCE" }; i++
        // Sequence length (P-256 sigs are always short-form, < 128).
        i++
        require(der[i].toInt() and 0xff == 0x02) { "bad DER: no INTEGER r" }; i++
        val rLen = der[i].toInt() and 0xff; i++
        val r = der.copyOfRange(i, i + rLen); i += rLen
        require(der[i].toInt() and 0xff == 0x02) { "bad DER: no INTEGER s" }; i++
        val sLen = der[i].toInt() and 0xff; i++
        val s = der.copyOfRange(i, i + sLen)
        return toFixed32(r) + toFixed32(s)
    }

    /** Big-endian magnitude → fixed 32-byte big-endian (strip sign byte / left-pad). */
    private fun toFixed32(b: ByteArray): ByteArray {
        val mag = BigInteger(1, b).toByteArray().let {
            if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it
        }
        require(mag.size <= 32) { "integer too large for P-256" }
        val out = ByteArray(32)
        System.arraycopy(mag, 0, out, 32 - mag.size, mag.size)
        return out
    }

    private fun base64Url(data: ByteArray): String =
        Base64.encodeToString(data, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
}
