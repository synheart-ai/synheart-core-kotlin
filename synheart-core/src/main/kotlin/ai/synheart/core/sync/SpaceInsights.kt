package ai.synheart.core.sync

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.Locale

// Facts about a person's state across the devices of their sync space
// (`synheart_core_space_insights`, core-runtime 0.49.0 and later).
//
// The runtime finds the facts from the space timeline and ships no words: the
// host decides which to show and words them itself, keyed by
// SpaceInsightFact.kind and SpaceInsightFact.meaning. Nothing leaves the
// device and no model is involved.

/** The span an insights query covers. */
enum class SpaceInsightsSpan(val wire: String) {
    DAY("day"),

    /** Seven days ending on the last day. */
    WEEK("week"),

    /** 28 days ending on the last day. */
    MONTH("month"),

    /**
     * The latest half-hour on each device, against that device's usual for
     * this time of day.
     */
    NOW("now"),

    /** A kind this SDK does not know yet (answers only). */
    UNKNOWN("unknown");

    companion object {
        fun parse(raw: Any?): SpaceInsightsSpan =
            entries.firstOrNull { it != UNKNOWN && it.wire == raw } ?: UNKNOWN
    }
}

/**
 * A change the person tries for some days, judged on one member. The host
 * stores it and passes it with each query; the runtime keeps nothing.
 */
data class SpaceInsightExperiment(
    /** 1 to 64 letters, digits, `-` or `_`; unique in a query. */
    val id: String,
    /** The member it should move, for example `stress`. */
    val member: String,
    /** First day (local date). */
    val start: LocalDate,
    /** 3 to 28. */
    val days: Int,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("member", member)
        .put("start", spaceInsightsDay(start))
        .put("days", days)
}

/** `YYYY-MM-DD` for [date], as the runtime expects (ASCII digits in every locale). */
fun spaceInsightsDay(date: LocalDate): String =
    String.format(Locale.ROOT, "%04d-%02d-%02d", date.year, date.monthValue, date.dayOfMonth)

/**
 * Builds the runtime's insights query, refusing what the runtime would refuse
 * so the mistake shows at the call site.
 *
 * @throws IllegalArgumentException for an [SpaceInsightsSpan.UNKNOWN] span, a
 *   `now` query with a [lastDay] or [experiments], a [utcOffsetMin] outside
 *   ±840, more than 16 experiments, [maxFacts] outside 1–50, or a weight
 *   outside 0–2.
 */
fun spaceInsightsQuery(
    span: SpaceInsightsSpan,
    utcOffsetMin: Int,
    lastDay: LocalDate? = null,
    experiments: List<SpaceInsightExperiment> = emptyList(),
    weights: Map<String, Double> = emptyMap(),
    maxFacts: Int? = null,
): JSONObject {
    require(span != SpaceInsightsSpan.UNKNOWN) { "span: not a span the runtime knows" }
    require(utcOffsetMin in -840..840) {
        "utcOffsetMin: $utcOffsetMin is outside -840..840"
    }
    require(span != SpaceInsightsSpan.NOW || (lastDay == null && experiments.isEmpty())) {
        "a \"now\" query takes no lastDay or experiments"
    }
    require(experiments.size <= 16) {
        "experiments: ${experiments.size} is more than 16"
    }
    require(maxFacts == null || maxFacts in 1..50) { "maxFacts: $maxFacts is outside 1..50" }
    for ((member, weight) in weights) {
        require(weight in 0.0..2.0) { "weights[$member]: $weight is outside 0..2" }
    }
    return JSONObject().apply {
        put("period", span.wire)
        put("utc_offset_min", utcOffsetMin)
        if (lastDay != null) put("last_day", spaceInsightsDay(lastDay))
        if (experiments.isNotEmpty()) {
            put("experiments", JSONArray().apply { experiments.forEach { put(it.toJson()) } })
        }
        if (weights.isNotEmpty()) {
            put("weights", JSONObject().apply { weights.forEach { (k, v) -> put(k, v) } })
        }
        if (maxFacts != null) put("max_facts", maxFacts)
    }
}

/** What the facts cover. */
data class SpaceInsightsPeriod(
    val span: SpaceInsightsSpan,
    /** First local day (`YYYY-MM-DD`); null for [SpaceInsightsSpan.NOW]. */
    val from: String? = null,
    /** Last local day (`YYYY-MM-DD`); null for [SpaceInsightsSpan.NOW]. */
    val to: String? = null,
    /** The local day of a [SpaceInsightsSpan.NOW] answer. */
    val day: String? = null,
    val days: Int? = null,
    val countedDays: Int? = null,
    /**
     * False when the period was cut to the first day with data: say "your
     * first N days", not "this week".
     */
    val complete: Boolean = true,
) {
    companion object {
        fun fromJson(json: JSONObject): SpaceInsightsPeriod = SpaceInsightsPeriod(
            span = SpaceInsightsSpan.parse(json.opt("kind")),
            from = json.opt("from") as? String,
            to = json.opt("to") as? String,
            day = json.opt("day") as? String,
            days = (json.opt("days") as? Number)?.toInt(),
            countedDays = (json.opt("counted_days") as? Number)?.toInt(),
            complete = json.opt("complete") != false,
        )
    }
}

/** The local days and device aliases behind a fact. */
data class SpaceInsightEvidence(
    val days: List<String> = emptyList(),
    /** `this` for this device, `d` plus eight hex digits for another. */
    val devices: List<String> = emptyList(),
) {
    companion object {
        fun fromJson(raw: Any?): SpaceInsightEvidence {
            val json = raw as? JSONObject ?: return SpaceInsightEvidence()
            fun strings(list: Any?): List<String> {
                val arr = list as? JSONArray ?: return emptyList()
                return (0 until arr.length()).mapNotNull { arr.opt(it) as? String }
            }
            return SpaceInsightEvidence(
                days = strings(json.opt("days")),
                devices = strings(json.opt("devices")),
            )
        }
    }
}

/**
 * One fact. Kinds, bands, directions and meanings are kept as the runtime's
 * strings, so a kind added in a later runtime still arrives.
 */
data class SpaceInsightFact(
    /**
     * Stable for the same kind, member, scope and period: use it to remember
     * what was shown.
     */
    val id: String,
    /**
     * `observed`, `level`, `streak`, `change`, `split`, `pattern`, `record`,
     * `recovery`, `link`, `experiment`, `coverage` or `now`.
     */
    val kind: String,
    /** The HSI member, for example `stress` or `focus_quality`. */
    val member: String,
    /** `you` for the person, or a device alias. */
    val scope: String,
    /**
     * `much_higher` … `much_lower` against the usual; null for kinds that do
     * not compare with the usual.
     */
    val band: String? = null,
    val z: Double? = null,
    /** `favourable`, `unfavourable` or `neutral`. */
    val direction: String? = null,
    /** `stable` or `beta`. */
    val maturity: String,
    /** A key such as `stress.higher` for the host's copy, or null. */
    val meaning: String? = null,
    val confidence: Double,
    /** Ranks facts, 0 to 1. */
    val salience: Double,
    val evidence: SpaceInsightEvidence,
    /** Kind-specific numbers (see the runtime book, Sync → Insights). Read-only. */
    val detail: JSONObject = JSONObject(),
) {
    /** A `beta` fact should be hedged ("seems"). */
    val isBeta: Boolean get() = maturity == "beta"

    /** A `beta` fact, or a usual resting on fewer than seven days, should be hedged. */
    val shouldHedge: Boolean
        get() {
            val usualDays = detail.opt("usual_days")
            return isBeta || (usualDays is Number && usualDays.toDouble() < 7)
        }

    companion object {
        fun fromJson(json: JSONObject): SpaceInsightFact {
            fun string(key: String, fallback: String): String {
                val v = json.opt(key)
                return if (v == null || v == JSONObject.NULL) fallback else v.toString()
            }
            fun number(key: String): Double = (json.opt(key) as? Number)?.toDouble() ?: 0.0
            return SpaceInsightFact(
                id = string("id", ""),
                kind = string("kind", ""),
                member = string("member", ""),
                scope = string("scope", "you"),
                band = json.opt("band") as? String,
                z = (json.opt("z") as? Number)?.toDouble(),
                direction = json.opt("direction") as? String,
                maturity = string("maturity", "stable"),
                meaning = json.opt("meaning") as? String,
                confidence = number("confidence"),
                salience = number("salience"),
                evidence = SpaceInsightEvidence.fromJson(json.opt("evidence")),
                detail = json.optJSONObject("detail") ?: JSONObject(),
            )
        }
    }
}

/** Result of `Synheart.spaceInsights`. */
data class SpaceInsights(
    val period: SpaceInsightsPeriod,
    /**
     * Days of data the runtime found up to the last day (within the four
     * months it reads).
     */
    val countedDays: Int,
    /** Highest salience first. Empty means nothing stood out: say so. */
    val facts: List<SpaceInsightFact>,
    /**
     * The envelope's `data` as the runtime returned it, for a consumer that
     * takes the answer untouched (syni-runtime's `state.period` and
     * `state.now`). Treat it as read-only.
     */
    val data: JSONObject = JSONObject(),
) {
    companion object {
        /** Parses the envelope's `data`. */
        fun fromJson(data: JSONObject): SpaceInsights {
            val rawFacts = data.optJSONArray("facts")
            return SpaceInsights(
                period = data.optJSONObject("period")?.let { SpaceInsightsPeriod.fromJson(it) }
                    ?: SpaceInsightsPeriod(span = SpaceInsightsSpan.UNKNOWN),
                countedDays = (data.opt("counted_days") as? Number)?.toInt() ?: 0,
                facts = (0 until (rawFacts?.length() ?: 0)).mapNotNull { i ->
                    (rawFacts?.opt(i) as? JSONObject)?.let { SpaceInsightFact.fromJson(it) }
                },
                data = data,
            )
        }
    }
}

/** Most documents one `Synheart.spaceTimelineBackfill` call takes. */
const val SPACE_TIMELINE_BACKFILL_MAX_DOCS: Int = 1000

/**
 * The runtime's backfill request (`{docs, replace?}`).
 *
 * @throws IllegalArgumentException for more than [SPACE_TIMELINE_BACKFILL_MAX_DOCS] documents.
 */
internal fun spaceTimelineBackfillRequest(docs: List<JSONObject>, replace: Boolean): JSONObject {
    require(docs.size <= SPACE_TIMELINE_BACKFILL_MAX_DOCS) {
        "docs.size: ${docs.size} is more than $SPACE_TIMELINE_BACKFILL_MAX_DOCS"
    }
    return JSONObject().apply {
        put("docs", JSONArray(docs))
        if (replace) put("replace", true)
    }
}

/** Result of `Synheart.spaceTimelineBackfill`. */
data class SpaceTimelineBackfillResult(
    /** Windows added to this device's series. */
    val folded: Int,
    /** Windows already held, past retention, or ending in the future. */
    val skipped: Int,
) {
    companion object {
        fun fromJson(data: JSONObject): SpaceTimelineBackfillResult = SpaceTimelineBackfillResult(
            folded = (data.opt("folded") as? Number)?.toInt() ?: 0,
            skipped = (data.opt("skipped") as? Number)?.toInt() ?: 0,
        )
    }
}
