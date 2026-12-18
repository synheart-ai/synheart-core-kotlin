package ai.synheart.core.bridge

import ai.synheart.core.models.ComponentWeights
import ai.synheart.core.models.SleepPath
import ai.synheart.core.models.SleepScoreAdjust
import ai.synheart.core.models.SleepScoreBreakdown
import ai.synheart.core.models.SleepScoreMode
import ai.synheart.core.models.SleepScoreResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The runtime counts a sleep result without `wake_calendar_date` but does not
 * queue it for upload, so the date has to travel with the result.
 */
class SleepScoreAttachJsonTest {

    private val result = SleepScoreResult(
        score = 78,
        scoreNormalized = 0.78,
        confidence = 0.6,
        path = SleepPath.AGGREGATED,
        mode = SleepScoreMode.STABLE,
        components = SleepScoreBreakdown(duration = 90),
        adjustments = SleepScoreAdjust(debtPenalty = 0, hrAdjustment = 0),
        effectiveWeights = ComponentWeights(),
        priorNightCount = 0,
        pipelineVersion = "sleep_score/1.0.0",
        modelId = "rulepack://sleep_score_v1",
        constantsHash = "deadbeefcafef00d",
    )

    @Test
    fun `carries the wake date when given`() {
        val json = JSONObject(CoreRuntimeBridge.sleepScoreAttachJson(result, wakeCalendarDate = 20797))
        assertEquals(20797, json.getInt("wake_calendar_date"))
        assertEquals(78, json.getInt("score"))
        assertEquals("aggregated", json.getString("path"))
    }

    @Test
    fun `leaves the wake date out when not given`() {
        val json = JSONObject(CoreRuntimeBridge.sleepScoreAttachJson(result))
        assertFalse(json.has("wake_calendar_date"))
        assertEquals(78, json.getInt("score"))
    }
}
