package ai.synheart.core.bridge

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeCompatTest {

    @Test
    fun `compare orders dotted numeric versions`() {
        assertTrue(RuntimeCompat.compare("0.31.1", "0.31.0") > 0)
        assertTrue(RuntimeCompat.compare("0.30.1", "0.31.0") < 0)
        assertEquals(0, RuntimeCompat.compare("0.31.1", "0.31.1"))
        assertTrue(RuntimeCompat.compare("1.0.0", "0.99.99") > 0)
    }

    @Test
    fun `compare treats a missing component as zero and ignores suffixes`() {
        assertEquals(0, RuntimeCompat.compare("0.31", "0.31.0"))
        assertEquals(0, RuntimeCompat.compare("0.31.1-rc1", "0.31.1"))
        assertTrue(RuntimeCompat.compare("0.31.10", "0.31.9") > 0)
    }

    @Test
    fun `check is OK at or above the written-against version`() {
        val r = RuntimeCompat.check(JSONObject().put("core_runtime", RuntimeCompat.WRITTEN_AGAINST))
        assertEquals(RuntimeCompatStatus.OK, r.status)
        assertTrue(r.isAcceptable)
    }

    @Test
    fun `check refuses TOO_OLD below the minimum`() {
        // 0.44.0 is the last ABI 4.1 release; 0.49 predates daily snapshots.
        for (v in listOf("0.43.0", "0.44.0", "0.45.0", "0.49.3")) {
            val r = RuntimeCompat.check(JSONObject().put("core_runtime", v))
            assertEquals(v, RuntimeCompatStatus.TOO_OLD, r.status)
            assertFalse(v, r.isAcceptable)
        }
    }

    @Test
    fun `check accepts the minimum as OLDER`() {
        val r = RuntimeCompat.check(JSONObject().put("core_runtime", RuntimeCompat.MINIMUM))
        assertEquals(RuntimeCompatStatus.OLDER, r.status)
        assertTrue(r.isAcceptable)
    }

    @Test
    fun `check is UNKNOWN without a version, still acceptable`() {
        assertEquals(RuntimeCompatStatus.UNKNOWN, RuntimeCompat.check(null).status)
        assertTrue(RuntimeCompat.check(JSONObject()).isAcceptable)
    }

    @Test
    fun `check refuses a runtime reporting an ABI outside the accepted range`() {
        // 2.x and 3.x are refused too: ABI 4.0 re-signed every sample push.
        // 4.0 and 4.1 because the daily score inputs changed in 4.2.
        for (abi in listOf("0.9", "2.1", "3.5", "4.0", "4.1", "5.0")) {
            val r = RuntimeCompat.check(JSONObject().put("core_runtime", "0.50.0").put("abi", abi))
            assertEquals(abi, RuntimeCompatStatus.INCOMPATIBLE_ABI, r.status)
            assertFalse(r.isAcceptable)
            assertTrue(r.message.contains(RuntimeCompat.INSTALL_COMMAND))
        }
    }

    @Test
    fun `check accepts ABI 4_2 and newer minors`() {
        for (abi in listOf("4.2", "4.3", "4.5")) {
            val r = RuntimeCompat.check(JSONObject().put("core_runtime", "0.50.0").put("abi", abi))
            assertTrue(abi, r.isAcceptable)
            assertEquals(abi, r.abi)
        }
    }

    @Test
    fun `0_49 is refused although it reports the same ABI as 0_50`() {
        // From 0.50 each day's score is its own snapshot and the upload queue
        // is kept per app; the ABI (4.5) does not tell the two apart.
        val old = RuntimeCompat.check(JSONObject().put("core_runtime", "0.49.3").put("abi", "4.5"))
        assertEquals(RuntimeCompatStatus.TOO_OLD, old.status)
        assertFalse(old.isAcceptable)
        val min = RuntimeCompat.check(JSONObject().put("core_runtime", "0.50.0").put("abi", "4.5"))
        assertEquals(RuntimeCompatStatus.OLDER, min.status)
        assertTrue(min.isAcceptable)
    }

    @Test
    fun `the bounds are runtime 0_50_0 and 0_51_0`() {
        assertEquals("0.50.0", RuntimeCompat.MINIMUM)
        assertEquals("0.51.0", RuntimeCompat.WRITTEN_AGAINST)
    }

    @Test
    fun `a malformed ABI falls back to the version checks`() {
        val r = RuntimeCompat.check(JSONObject().put("core_runtime", RuntimeCompat.WRITTEN_AGAINST).put("abi", "two"))
        assertEquals(RuntimeCompatStatus.OK, r.status)
        assertEquals(null, r.abi)
    }

    @Test
    fun `install command pins the written-against release`() {
        assertEquals(
            "synheart install runtime --version ${RuntimeCompat.WRITTEN_AGAINST}",
            RuntimeCompat.INSTALL_COMMAND,
        )
    }

    @Test
    fun `incompatible exception carries the versions and the fix`() {
        val compat = RuntimeCompat.check(JSONObject().put("core_runtime", "0.41.0").put("abi", "2.1"))
        val e = SynheartRuntimeException.incompatible(compat)
        assertEquals(SynheartRuntimeErrorKind.INCOMPATIBLE, e.kind)
        assertEquals("0.41.0", e.runtimeVersion)
        assertEquals("2.1", e.runtimeAbi)
        assertEquals(RuntimeCompat.INSTALL_COMMAND, e.installCommand)
        assertEquals(RuntimeCompat.WRITTEN_AGAINST, e.recommendedVersion)
    }

    @Test
    fun `loader messages classify into a runtime error kind`() {
        assertEquals(
            SynheartRuntimeErrorKind.NOT_INSTALLED,
            SynheartRuntimeException.classifyLoadFailure(
                "Unable to load library 'synheart_core_runtime': Native library not found",
            ),
        )
        assertEquals(
            SynheartRuntimeErrorKind.WRONG_ARCHITECTURE,
            SynheartRuntimeException.classifyLoadFailure("dlopen failed: \"x.so\" is 32-bit instead of 64-bit"),
        )
        assertEquals(
            SynheartRuntimeErrorKind.LOAD_FAILED,
            SynheartRuntimeException.classifyLoadFailure("dlopen failed: bad ELF magic"),
        )
    }
}
