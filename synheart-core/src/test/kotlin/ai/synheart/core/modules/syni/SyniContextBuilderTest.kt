package ai.synheart.core.modules.syni

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * syni-runtime 0.8.0 (C ABI 2.0) takes `hsi.current` as the HSI payload exactly
 * as core-runtime emits it, and refuses the old `{focus, capacity, arousal}`
 * snapshot with INVALID_ARGUMENT.
 */
class SyniContextBuilderTest {

    private val payload = JSONObject(
        """
        {
          "hsi_version": "1.3",
          "observed_at_utc": "2026-12-01T09:00:00Z",
          "producer": {"name": "synheart-engine", "version": "test"},
          "windows": {"w60": {"start_utc": "2026-12-01T08:59:00Z",
                              "end_utc": "2026-12-01T09:00:00Z"}},
          "axes": {"cognitive": [{"name": "focus", "score": 0.62, "confidence": 0.8}]}
        }
        """.trimIndent(),
    )

    /** Long enough, and not a greeting, so the builder sends the state blocks. */
    private val question = "How am I doing this afternoon?"

    private fun builder(live: () -> JSONObject?) = SyniContextBuilder(
        listSessions = { emptyList() },
        sessionSummary = { null },
        hsiWindows = { emptyList() },
        livePayload = live,
    )

    @Test
    fun `current is the HSI payload as the runtime emitted it`() {
        val ctx = builder { payload }.build(message = question)
        assertNotNull(ctx)
        assertSame(payload, ctx!!.get("current"))
    }

    @Test
    fun `current never takes the old snapshot shape`() {
        val current = builder { payload }.build(message = question)!!.getJSONObject("current")
        assertTrue(current.has("axes"))
        for (legacy in listOf("focus", "capacity", "arousal", "recovery")) {
            assertFalse(legacy, current.has(legacy))
        }
    }

    @Test
    fun `a payload without axes is left out`() {
        val ctx = builder { JSONObject().put("hsi_version", "1.3").put("axes", JSONObject()) }
            .build(message = question)
        assertNull("no current and no history: no context", ctx)
    }

    @Test
    fun `no live payload and no history means no context`() {
        assertNull(builder { null }.build(message = question))
    }

    @Test
    fun `a greeting skips the state blocks`() {
        assertNull(builder { payload }.build(message = "hi"))
    }
}
