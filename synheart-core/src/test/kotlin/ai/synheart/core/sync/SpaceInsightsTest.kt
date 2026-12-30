package ai.synheart.core.sync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class SpaceInsightsTest {

    /** Structural JSON equality: same keys, same values, numbers by value. */
    private fun assertJsonEquals(expected: Any?, actual: Any?, path: String = "$") {
        when (expected) {
            is JSONObject -> {
                val a = actual as? JSONObject ?: throw AssertionError("$path: not an object: $actual")
                assertEquals(path, expected.keys().asSequence().toSet(), a.keys().asSequence().toSet())
                for (k in expected.keys()) assertJsonEquals(expected.get(k), a.get(k), "$path.$k")
            }
            is JSONArray -> {
                val a = actual as? JSONArray ?: throw AssertionError("$path: not an array: $actual")
                assertEquals(path, expected.length(), a.length())
                for (i in 0 until expected.length()) assertJsonEquals(expected.get(i), a.get(i), "$path[$i]")
            }
            is Number -> assertEquals(path, expected.toDouble(), (actual as Number).toDouble(), 0.0)
            else -> assertEquals(path, expected, actual)
        }
    }

    // ── spaceInsightsQuery ───────────────────────────────────────────────

    @Test
    fun `a week query carries the runtime field names`() {
        val query = spaceInsightsQuery(
            span = SpaceInsightsSpan.WEEK,
            utcOffsetMin = 180,
            lastDay = LocalDate.of(2026, 11, 27),
            experiments = listOf(
                SpaceInsightExperiment(
                    id = "hard-stop",
                    member = "stress",
                    start = LocalDate.of(2026, 11, 21),
                    days = 7,
                ),
            ),
            weights = mapOf("interruption_pressure" to 0.5),
            maxFacts = 12,
        )
        val expected = JSONObject()
            .put("period", "week")
            .put("utc_offset_min", 180)
            .put("last_day", "2026-11-27")
            .put(
                "experiments",
                JSONArray().put(
                    JSONObject()
                        .put("id", "hard-stop")
                        .put("member", "stress")
                        .put("start", "2026-11-21")
                        .put("days", 7),
                ),
            )
            .put("weights", JSONObject().put("interruption_pressure", 0.5))
            .put("max_facts", 12)
        assertJsonEquals(expected, query)
    }

    @Test
    fun `leaves out what was not given`() {
        val query = spaceInsightsQuery(span = SpaceInsightsSpan.NOW, utcOffsetMin = -300)
        assertJsonEquals(JSONObject().put("period", "now").put("utc_offset_min", -300), query)
    }

    @Test
    fun `refuses what the runtime would refuse`() {
        fun refused(block: () -> Unit) {
            assertThrows(IllegalArgumentException::class.java) { block() }
        }
        refused {
            spaceInsightsQuery(
                span = SpaceInsightsSpan.NOW,
                utcOffsetMin = 0,
                lastDay = LocalDate.of(2026, 11, 27),
            )
        }
        refused {
            spaceInsightsQuery(
                span = SpaceInsightsSpan.NOW,
                utcOffsetMin = 0,
                experiments = listOf(
                    SpaceInsightExperiment("x", "stress", LocalDate.of(2026, 11, 21), 7),
                ),
            )
        }
        refused { spaceInsightsQuery(span = SpaceInsightsSpan.DAY, utcOffsetMin = 900) }
        refused { spaceInsightsQuery(span = SpaceInsightsSpan.DAY, utcOffsetMin = -841) }
        refused { spaceInsightsQuery(span = SpaceInsightsSpan.WEEK, utcOffsetMin = 0, maxFacts = 51) }
        refused { spaceInsightsQuery(span = SpaceInsightsSpan.WEEK, utcOffsetMin = 0, maxFacts = 0) }
        refused {
            spaceInsightsQuery(
                span = SpaceInsightsSpan.WEEK,
                utcOffsetMin = 0,
                weights = mapOf("stress" to 2.5),
            )
        }
        refused {
            spaceInsightsQuery(
                span = SpaceInsightsSpan.WEEK,
                utcOffsetMin = 0,
                weights = mapOf("stress" to -0.1),
            )
        }
        refused {
            spaceInsightsQuery(
                span = SpaceInsightsSpan.WEEK,
                utcOffsetMin = 0,
                experiments = (0..16).map {
                    SpaceInsightExperiment("e$it", "stress", LocalDate.of(2026, 11, 1), 3)
                },
            )
        }
        refused { spaceInsightsQuery(span = SpaceInsightsSpan.UNKNOWN, utcOffsetMin = 0) }
    }

    @Test
    fun `accepts the bounds the runtime accepts`() {
        spaceInsightsQuery(span = SpaceInsightsSpan.DAY, utcOffsetMin = 840, maxFacts = 1)
        spaceInsightsQuery(span = SpaceInsightsSpan.DAY, utcOffsetMin = -840, maxFacts = 50)
        spaceInsightsQuery(
            span = SpaceInsightsSpan.MONTH,
            utcOffsetMin = 0,
            weights = mapOf("stress" to 0.0, "focus" to 2.0),
            experiments = (0 until 16).map {
                SpaceInsightExperiment("e$it", "stress", LocalDate.of(2026, 11, 1), 3)
            },
        )
    }

    @Test
    fun `spaceInsightsDay pads year, month and day`() {
        assertEquals("0987-03-04", spaceInsightsDay(LocalDate.of(987, 3, 4)))
        assertEquals("2026-12-31", spaceInsightsDay(LocalDate.of(2026, 12, 31)))
    }

    // ── SpaceInsights.fromJson ───────────────────────────────────────────

    @Test
    fun `parses the book example of a week answer`() {
        val insights = SpaceInsights.fromJson(
            JSONObject(
                """
                {
                  "period": {"kind": "week", "from": "2026-11-24", "to": "2026-11-27",
                             "days": 4, "counted_days": 4, "complete": false},
                  "counted_days": 4,
                  "facts": [{
                    "id": "w2026-11-27:streak:stress:you",
                    "kind": "streak", "member": "stress", "scope": "you",
                    "band": "higher", "z": 1.8, "direction": "unfavourable",
                    "maturity": "beta", "meaning": "stress.higher",
                    "confidence": 0.81, "salience": 0.29,
                    "evidence": {"days": ["2026-11-25", "2026-11-26", "2026-11-27"],
                                 "devices": ["d3f1a9c0"]},
                    "detail": {"days": 3}
                  }]
                }
                """.trimIndent(),
            ),
        )
        assertEquals(SpaceInsightsSpan.WEEK, insights.period.span)
        assertFalse(insights.period.complete)
        assertEquals("2026-11-24", insights.period.from)
        assertEquals("2026-11-27", insights.period.to)
        assertEquals(4, insights.period.days)
        assertEquals(4, insights.period.countedDays)
        assertEquals(4, insights.countedDays)
        val fact = insights.facts.single()
        assertEquals("w2026-11-27:streak:stress:you", fact.id)
        assertEquals("streak", fact.kind)
        assertEquals("stress", fact.member)
        assertEquals("you", fact.scope)
        assertEquals("higher", fact.band)
        assertEquals(1.8, fact.z!!, 0.0)
        assertEquals("unfavourable", fact.direction)
        assertEquals("stress.higher", fact.meaning)
        assertEquals(0.81, fact.confidence, 1e-9)
        assertEquals(0.29, fact.salience, 1e-9)
        assertTrue(fact.isBeta)
        assertTrue(fact.shouldHedge)
        assertEquals(3, fact.evidence.days.size)
        assertEquals(listOf("d3f1a9c0"), fact.evidence.devices)
        assertEquals(3, fact.detail.getInt("days"))
    }

    @Test
    fun `a now fact with no usual yet keeps band and z null`() {
        val insights = SpaceInsights.fromJson(
            JSONObject(
                """
                {
                  "period": {"kind": "now", "day": "2026-11-30"},
                  "counted_days": 2,
                  "facts": [{
                    "id": "now:focus_quality:this", "kind": "now",
                    "member": "focus_quality", "scope": "this",
                    "band": null, "z": null, "direction": null,
                    "maturity": "stable", "meaning": null,
                    "confidence": 0.7, "salience": 0.1,
                    "evidence": {"days": ["2026-11-30"], "devices": ["this"]},
                    "detail": {"age_min": 0, "mean": 0.4, "usual": null,
                               "usual_days": 2, "this_device": true}
                  }]
                }
                """.trimIndent(),
            ),
        )
        assertEquals(SpaceInsightsSpan.NOW, insights.period.span)
        assertEquals("2026-11-30", insights.period.day)
        assertTrue("complete defaults to true", insights.period.complete)
        val fact = insights.facts.single()
        assertNull(fact.band)
        assertNull(fact.z)
        assertNull(fact.direction)
        assertNull(fact.meaning)
        assertFalse(fact.isBeta)
        assertTrue("usual on fewer than 7 days", fact.shouldHedge)
    }

    @Test
    fun `a stable fact on a mature usual is not hedged`() {
        val fact = SpaceInsightFact.fromJson(
            JSONObject()
                .put("id", "x")
                .put("kind", "level")
                .put("member", "stress")
                .put("maturity", "stable")
                .put("detail", JSONObject().put("usual_days", 21)),
        )
        assertFalse(fact.shouldHedge)
    }

    @Test
    fun `an empty space has no facts and no counted days`() {
        val insights = SpaceInsights.fromJson(
            JSONObject(
                """{"period": {"kind": "week", "days": 0, "complete": false},
                   "counted_days": 0, "facts": []}""",
            ),
        )
        assertTrue(insights.facts.isEmpty())
        assertEquals(0, insights.countedDays)
    }

    @Test
    fun `an unknown kind still arrives`() {
        val insights = SpaceInsights.fromJson(
            JSONObject(
                """{"period": {"kind": "quarter"},
                   "facts": [{"id": "x", "kind": "trend", "member": "focus"}]}""",
            ),
        )
        assertEquals(SpaceInsightsSpan.UNKNOWN, insights.period.span)
        val fact = insights.facts.single()
        assertEquals("trend", fact.kind)
        assertEquals("you", fact.scope)
        assertEquals("stable", fact.maturity)
        assertEquals(0.0, fact.confidence, 0.0)
        assertTrue(fact.evidence.days.isEmpty())
    }

    @Test
    fun `a missing period reads as unknown`() {
        val insights = SpaceInsights.fromJson(JSONObject())
        assertEquals(SpaceInsightsSpan.UNKNOWN, insights.period.span)
        assertTrue(insights.facts.isEmpty())
    }

    @Test
    fun `keeps the answer as the runtime gave it`() {
        val raw = JSONObject(
            """{"period": {"kind": "day", "days": 1, "complete": true},
               "counted_days": 1, "facts": [], "extra": {"kept": true}}""",
        )
        assertSame(raw, SpaceInsights.fromJson(raw).data)
    }

    // ── Backfill ─────────────────────────────────────────────────────────

    @Test
    fun `SpaceTimelineBackfillResult reads folded and skipped`() {
        val result = SpaceTimelineBackfillResult.fromJson(
            JSONObject().put("folded", 6840).put("skipped", 12),
        )
        assertEquals(6840, result.folded)
        assertEquals(12, result.skipped)
    }

    @Test
    fun `backfill request carries docs and sets replace only when asked`() {
        val doc = JSONObject().put("hsi_version", "1.3")
        val plain = spaceTimelineBackfillRequest(listOf(doc), replace = false)
        assertEquals(1, plain.getJSONArray("docs").length())
        assertFalse(plain.has("replace"))
        assertTrue(spaceTimelineBackfillRequest(listOf(doc), replace = true).getBoolean("replace"))
    }

    @Test
    fun `backfill refuses more than 1000 documents`() {
        val doc = JSONObject()
        spaceTimelineBackfillRequest(List(1000) { doc }, replace = false)
        assertThrows(IllegalArgumentException::class.java) {
            spaceTimelineBackfillRequest(List(1001) { doc }, replace = false)
        }
    }
}
