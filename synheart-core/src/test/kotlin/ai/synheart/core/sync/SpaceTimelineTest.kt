package ai.synheart.core.sync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class SpaceTimelineTest {

    private val data = JSONObject(
        """
        {
          "tier": "half_hour",
          "bucket_ms": 1800000,
          "point": ["bucket_start_ms", "n", "mean", "min", "max", "mean_confidence"],
          "series": [
            {"origin": "dev_7f3a", "this_device": true,
             "members": {"focus": [[1795564800000, 30, 0.62, 0.41, 0.80, 0.71],
                                   [1795566600000, 12, 0.5, 0.3, 0.7, 0.6]]}},
            {"origin": "dev_91bc", "this_device": false,
             "members": {"stress": [[1795564800000, 4, 0.18, 0.05, 0.33, 0.88]]}}
          ]
        }
        """.trimIndent(),
    )

    @Test
    fun `reads tier, bucket and one series per device`() {
        val t = SpaceTimeline.fromJson(data)
        assertEquals(SpaceTimelineTier.HALF_HOUR, t.tier)
        assertEquals(1_800_000L, t.bucketMs)
        assertEquals(listOf("dev_7f3a", "dev_91bc"), t.series.map { it.origin })
        assertTrue(t.series.first().thisDevice)
        assertFalse(t.series.last().thisDevice)
    }

    @Test
    fun `reads a point by the names in point`() {
        val p = SpaceTimeline.fromJson(data).series.first().members.getValue("focus").first()
        assertEquals(Instant.parse("2026-11-25T00:00:00Z"), p.start)
        assertEquals(30, p.count)
        assertEquals(0.62, p.mean, 1e-9)
        assertEquals(0.41, p.min, 1e-9)
        assertEquals(0.80, p.max, 1e-9)
        assertEquals(0.71, p.meanConfidence, 1e-9)
    }

    @Test
    fun `a reordered point list still maps each value`() {
        val reordered = JSONObject(
            """
            {"tier": "minute", "bucket_ms": 60000,
             "point": ["mean", "bucket_start_ms", "n", "min", "max", "mean_confidence"],
             "series": [{"origin": "local", "this_device": true,
                         "members": {"focus": [[0.4, 1795564800000, 1, 0.4, 0.4, 0.9]]}}]}
            """.trimIndent(),
        )
        val p = SpaceTimeline.fromJson(reordered).series.single().members.getValue("focus").single()
        assertEquals(0.4, p.mean, 1e-9)
        assertEquals(1, p.count)
        assertEquals(1_795_564_800_000L, p.start.toEpochMilli())
    }

    @Test
    fun `without a point list the default order applies`() {
        val noNames = JSONObject(data.toString()).apply { remove("point") }
        val p = SpaceTimeline.fromJson(noNames).series.first().members.getValue("focus").first()
        assertEquals(30, p.count)
        assertEquals(0.62, p.mean, 1e-9)
    }

    @Test
    fun `skips malformed points and keeps a gap, never a zero`() {
        val t = SpaceTimeline.fromJson(
            JSONObject(
                """
                {"tier": "day", "bucket_ms": 86400000,
                 "series": [{"origin": "dev_a", "this_device": true,
                             "members": {"focus": ["not a point",
                                                   [null, 1, 0.5, 0.5, 0.5, 0.5],
                                                   [1795564800000, 2, 0.5, 0.4, 0.6, 0.7]]}}]}
                """.trimIndent(),
            ),
        )
        assertEquals(1, t.series.single().members.getValue("focus").size)
    }

    @Test
    fun `an unknown tier parses as unknown`() {
        val t = SpaceTimeline.fromJson(
            JSONObject("""{"tier": "week", "bucket_ms": 1, "series": []}"""),
        )
        assertEquals(SpaceTimelineTier.UNKNOWN, t.tier)
        assertTrue(t.series.isEmpty())
    }

    @Test
    fun `a series without an origin reads as local`() {
        val t = SpaceTimeline.fromJson(
            JSONObject("""{"tier": "minute", "bucket_ms": 60000, "series": [{"members": {}}]}"""),
        )
        assertEquals("local", t.series.single().origin)
        assertFalse(t.series.single().thisDevice)
    }

    @Test
    fun `the query carries the runtime names and leaves out absent filters`() {
        val from = Instant.ofEpochMilli(1_795_564_800_000L)
        val to = Instant.ofEpochMilli(1_795_651_200_000L)
        val bare = spaceTimelineQuery(from, to)
        assertEquals(1_795_564_800_000L, bare.getLong("from_ms"))
        assertEquals(1_795_651_200_000L, bare.getLong("to_ms"))
        assertFalse(bare.has("origins"))
        assertFalse(bare.has("members"))
        assertFalse(bare.has("max_points"))

        val full = spaceTimelineQuery(from, to, listOf("dev_a"), listOf("focus", "stress"), 200)
        assertEquals("dev_a", full.getJSONArray("origins").getString(0))
        assertEquals(2, full.getJSONArray("members").length())
        assertEquals(200, full.getInt("max_points"))
    }
}
