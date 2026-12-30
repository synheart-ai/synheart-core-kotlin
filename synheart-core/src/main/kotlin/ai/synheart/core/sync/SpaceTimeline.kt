package ai.synheart.core.sync

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

// The runtime's per-device HSI history, bucketed for charts
// (`synheart_core_space_timeline`, core-runtime 0.47.0 and later).
//
// One SpaceTimelineSeries per device in the sync space: this device, plus
// every other device whose windows arrived while sharing was on. A bucket with
// no windows is absent from SpaceTimelineSeries.members, not zero, so a chart
// should draw a gap there.

/**
 * The runtime's timeline query (`{from_ms, to_ms, origins?, members?,
 * max_points?}`); absent filters are left out.
 */
internal fun spaceTimelineQuery(
    from: Instant,
    to: Instant,
    origins: List<String>? = null,
    members: List<String>? = null,
    maxPoints: Int? = null,
): JSONObject = JSONObject().apply {
    put("from_ms", from.toEpochMilli())
    put("to_ms", to.toEpochMilli())
    if (origins != null) put("origins", JSONArray(origins))
    if (members != null) put("members", JSONArray(members))
    if (maxPoints != null) put("max_points", maxPoints)
}

/** Bucket width the runtime picked for a query. */
enum class SpaceTimelineTier(val wire: String) {
    MINUTE("minute"),
    HALF_HOUR("half_hour"),
    DAY("day"),

    /** A tier this SDK does not know yet. [SpaceTimeline.bucketMs] still holds the width. */
    UNKNOWN("unknown");

    companion object {
        fun parse(raw: Any?): SpaceTimelineTier =
            entries.firstOrNull { it != UNKNOWN && it.wire == raw } ?: UNKNOWN
    }
}

/** One bucket of one member: the windows that ended inside it. */
data class SpaceTimelinePoint(
    /** Bucket start (UTC). */
    val start: Instant,
    /** Number of windows in the bucket. */
    val count: Int,
    val mean: Double,
    val min: Double,
    val max: Double,
    val meanConfidence: Double,
)

/** One device's buckets, by member (for example `focus` or `stress`). */
data class SpaceTimelineSeries(
    /**
     * The device's sync device id, or `local` on a device with neither a
     * registered nor an HMAC device id.
     */
    val origin: String,
    /** True for the device the query ran on. */
    val thisDevice: Boolean,
    /** Points per member, in time order. */
    val members: Map<String, List<SpaceTimelinePoint>>,
)

/** Result of `Synheart.spaceTimeline`. */
data class SpaceTimeline(
    val tier: SpaceTimelineTier,
    /** Bucket width in milliseconds. */
    val bucketMs: Long,
    /** One entry per device. */
    val series: List<SpaceTimelineSeries>,
) {
    companion object {
        private val DEFAULT_POINT = listOf(
            "bucket_start_ms", "n", "mean", "min", "max", "mean_confidence",
        )

        /**
         * Parses the envelope's `data`. Point arrays are read by the names in
         * its `point` list, so a reordered or longer point keeps working.
         * Malformed points are skipped, never read as zero.
         */
        fun fromJson(data: JSONObject): SpaceTimeline {
            val names: List<Any?> = data.optJSONArray("point")?.toList() ?: DEFAULT_POINT
            val iStart = names.indexOf("bucket_start_ms")
            val iN = names.indexOf("n")
            val iMean = names.indexOf("mean")
            val iMin = names.indexOf("min")
            val iMax = names.indexOf("max")
            val iConf = names.indexOf("mean_confidence")

            fun numAt(p: JSONArray, i: Int): Double =
                if (i >= 0 && i < p.length()) (p.opt(i) as? Number)?.toDouble() ?: 0.0 else 0.0

            fun point(raw: Any?): SpaceTimelinePoint? {
                val p = raw as? JSONArray ?: return null
                if (iStart < 0 || iStart >= p.length()) return null
                val start = p.opt(iStart) as? Number ?: return null
                return SpaceTimelinePoint(
                    start = Instant.ofEpochMilli(start.toLong()),
                    count = numAt(p, iN).toInt(),
                    mean = numAt(p, iMean),
                    min = numAt(p, iMin),
                    max = numAt(p, iMax),
                    meanConfidence = numAt(p, iConf),
                )
            }

            val series = mutableListOf<SpaceTimelineSeries>()
            val rawSeries = data.optJSONArray("series")
            for (i in 0 until (rawSeries?.length() ?: 0)) {
                val raw = rawSeries?.opt(i) as? JSONObject ?: continue
                val members = linkedMapOf<String, List<SpaceTimelinePoint>>()
                raw.optJSONObject("members")?.let { rawMembers ->
                    for (name in rawMembers.keys()) {
                        val points = rawMembers.opt(name) as? JSONArray ?: continue
                        members[name] = (0 until points.length()).mapNotNull { point(points.opt(it)) }
                    }
                }
                val origin = raw.opt("origin")
                series.add(
                    SpaceTimelineSeries(
                        origin = if (origin == null || origin == JSONObject.NULL) "local" else origin.toString(),
                        thisDevice = raw.opt("this_device") == true,
                        members = members,
                    ),
                )
            }

            return SpaceTimeline(
                tier = SpaceTimelineTier.parse(data.opt("tier")),
                bucketMs = (data.opt("bucket_ms") as? Number)?.toLong() ?: 0L,
                series = series,
            )
        }

        private fun JSONArray.toList(): List<Any?> = (0 until length()).map { opt(it) }
    }
}
