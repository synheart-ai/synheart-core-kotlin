// SPDX-License-Identifier: Apache-2.0
//
// Host-facing facade for typed baseline state — observable + sync
// getters. Shared `Baselines` static surface, described in
// `lib/src/modules/baselines/baselines.dart` (live `updates` stream +
// `latestSleepScore` / `latestRecoveryScore` / `latestReadinessScore`
// / `reference` getters), without the vendor-ingest orchestration
// that lives on the other platform SDKs only.
//
// The full `Baselines.ingestVendorSleep(...)` pipeline (Whoop /
// Garmin / Apple Health / Health Connect → score → snapshot) is not
// ported here — Kotlin/Swift hosts wire those ingest paths themselves
// (including the `Synheart.attach*Score` calls that upload each day)
// and call the `cache*` setters when results land. The facade owns
// the in-memory cache, the local 7-night ring and the snapshot stream.

package ai.synheart.core.modules.baselines

import ai.synheart.core.models.ReadinessScoreResult
import ai.synheart.core.models.RecoveryScoreResult
import ai.synheart.core.models.SleepScoreResult
import ai.synheart.core.models.WearableReferenceView
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Process-wide observable baseline state. Singleton instance via
 * the [Baselines] companion object; direct construction is allowed
 * for tests.
 *
 * ```kotlin
 * Baselines.updates.collect { snap -> render(snap) }
 *
 * // From your vendor ingest code:
 * Baselines.shared.cacheSleepScore(result, source = "whoop", wakeCalendarDate = day)
 * Baselines.shared.cacheReference(refView)
 *
 * // Persist the ring across launches:
 * prefs.edit { putString("baselines", Baselines.shared.exportRecoveryStateJson()) }
 * prefs.getString("baselines", null)?.let { Baselines.shared.loadRecoveryStateJson(it) }
 * ```
 */
class Baselines internal constructor() {

    private var _latestSleepScore: SleepScoreResult? = null
    private var _latestRecoveryScore: RecoveryScoreResult? = null
    private var _latestReadinessScore: ReadinessScoreResult? = null
    private var _latestReference: WearableReferenceView? = null

    /**
     * The local mirror of the engine's 7-night ring: the 7 latest nights,
     * oldest first, one entry per night, each with its wake day
     * ([UNKNOWN_DAY] for a night cached or saved without one).
     */
    private val _ring: MutableList<RingEntry> = mutableListOf()
    private var _lastSource: String? = null

    // Replay=1 so late subscribers get the current snapshot immediately.
    private val _updates = MutableSharedFlow<BaselinesSnapshot>(
        replay = 1,
        extraBufferCapacity = 16,
    )

    /** Broadcast stream of baseline snapshots; emits after every `cache*` call. */
    val updates: Flow<BaselinesSnapshot> = _updates.asSharedFlow()

    /** The most recent [SleepScoreResult], or null if none cached this session. */
    val latestSleepScore: SleepScoreResult? get() = _latestSleepScore

    /** The most recent [RecoveryScoreResult] computed alongside a sleep ingest, or null. */
    val latestRecoveryScore: RecoveryScoreResult? get() = _latestRecoveryScore

    /** The most recent [ReadinessScoreResult], or null until first compute. */
    val latestReadinessScore: ReadinessScoreResult? get() = _latestReadinessScore

    /** The most recent [WearableReferenceView], or null if the engine has not yet produced one. */
    val reference: WearableReferenceView? get() = _latestReference

    /** Provider id of the source that produced [latestSleepScore]. */
    val lastSource: String? get() = _lastSource

    /** Current snapshot of cached state (synchronous). */
    fun current(): BaselinesSnapshot = assembleSnapshot()

    // ---- Cache setters --------------------------------------------------

    /**
     * Cache a new sleep-score result and emit a snapshot.
     *
     * Pass the night's [wakeCalendarDate], the same value given to
     * `Synheart.attachSleepScore`: the ring then keeps one entry per night in
     * day order, and caching a night again (a re-pull after a relaunch, a
     * corrected score) replaces its entry instead of counting it twice, as
     * the runtime does. Without it the score is appended as a night of
     * unknown day, ahead of every dated night.
     *
     * @param result the score result (e.g. from a runtime sleep-score pipeline)
     * @param source provider id — `whoop`, `garmin`, `apple_health`,
     *               `health_connect`, `self_report`, etc. Persisted on
     *               the facade as [lastSource].
     * @param wakeCalendarDate the night's local wake date as days since
     *               1970-01-01 (`LocalDate.toEpochDay()`).
     */
    fun cacheSleepScore(
        result: SleepScoreResult,
        source: String? = null,
        wakeCalendarDate: Int? = null,
    ) {
        _latestSleepScore = result
        if (source != null) _lastSource = source
        result.score?.let { recordRingNight(it, wakeCalendarDate ?: UNKNOWN_DAY) }
        emit()
    }

    /** Cache a new recovery-score result and emit a snapshot. */
    fun cacheRecoveryScore(result: RecoveryScoreResult) {
        _latestRecoveryScore = result
        emit()
    }

    /** Cache a new readiness-score result and emit a snapshot. */
    fun cacheReadinessScore(result: ReadinessScoreResult) {
        _latestReadinessScore = result
        emit()
    }

    /** Cache a new wearable-reference view and emit a snapshot. */
    fun cacheReference(reference: WearableReferenceView) {
        _latestReference = reference
        emit()
    }

    /**
     * Forget every cached value and reset the recent-scores ring.
     * Called on logout / user switch. Subscribers receive one empty
     * snapshot so UI re-renders.
     */
    fun reset() {
        _latestSleepScore = null
        _latestRecoveryScore = null
        _latestReadinessScore = null
        _latestReference = null
        _ring.clear()
        _lastSource = null
        emit()
    }

    // ---- Persistence ----------------------------------------------------

    /**
     * The state worth keeping across launches, as JSON, for the host to
     * persist and hand back to [loadRecoveryStateJson]:
     *
     * - `recent_sleep_score_ring`: the 7-night ring's scores, oldest first,
     *   so [BaselinesSnapshot.nightsLoggedCount] survives a relaunch.
     * - `recent_sleep_score_ring_days`: each entry's wake day, parallel to
     *   the ring (`-1` when unknown), so a relaunch that caches its re-pulled
     *   nights again replaces them in the ring instead of counting them twice.
     * - `last_sleep_source`: [lastSource].
     *
     * After [reset] the ring is empty here too, so persisting this then
     * drops the saved nights.
     */
    fun exportRecoveryStateJson(): String = JSONObject().apply {
        put("recent_sleep_score_ring", JSONArray(_ring.map { it.score }))
        put("recent_sleep_score_ring_days", JSONArray(_ring.map { it.day }))
        put("last_sleep_source", _lastSource ?: JSONObject.NULL)
    }.toString()

    /**
     * Restore what [exportRecoveryStateJson] saved, and emit a snapshot.
     * Nights cached before this call are kept and win over a saved entry
     * for the same day. A ring saved without days loads as nights of unknown
     * day, the first to go as dated nights arrive. Malformed input is
     * ignored.
     */
    fun loadRecoveryStateJson(json: String) {
        val raw = runCatching { JSONObject(json) }.getOrNull() ?: return
        val scores = raw.optJSONArray("recent_sleep_score_ring")
        if (scores != null) {
            val saved = (0 until scores.length()).mapNotNull { i ->
                (scores.opt(i) as? Number)?.toInt()
            }
            val daysArray = raw.optJSONArray("recent_sleep_score_ring_days")
            val days = daysArray?.let { d ->
                (0 until d.length()).mapNotNull { i -> (d.opt(i) as? Number)?.toInt() }
            }?.takeIf { it.size == saved.size }
            val cached = _ring.toList()
            _ring.clear()
            saved.forEachIndexed { i, score ->
                _ring.add(RingEntry(days?.get(i) ?: UNKNOWN_DAY, score))
            }
            trimRing()
            for (entry in cached) recordRingNight(entry.score, entry.day)
        }
        if (_lastSource == null) {
            raw.optString("last_sleep_source", "").takeIf { it.isNotEmpty() && it != "null" }
                ?.let { _lastSource = it }
        }
        emit()
    }

    // ---- Internals ------------------------------------------------------

    private fun assembleSnapshot(): BaselinesSnapshot = BaselinesSnapshot(
        reference = _latestReference,
        latestSleepScore = _latestSleepScore,
        latestRecoveryScore = _latestRecoveryScore,
        latestReadinessScore = _latestReadinessScore,
        recentSleepScores = _ring.map { it.score },
        capturedAtMs = System.currentTimeMillis(),
    )

    private fun emit() {
        _updates.tryEmit(assembleSnapshot())
    }

    /**
     * Record [score] for [wakeDay] in the 7-night ring: the 7 latest nights,
     * oldest first, one entry per night.
     *
     * A night already in the ring has its score replaced. The runtime counts
     * a night once however often it is attached, and a relaunch attaches the
     * nights it re-pulls again, so the mirror must not count them twice
     * either. Entries without a day ([UNKNOWN_DAY]) sort first, in arrival
     * order, and are the first to go.
     */
    private fun recordRingNight(score: Int, wakeDay: Int) {
        if (wakeDay != UNKNOWN_DAY) {
            val at = _ring.indexOfFirst { it.day == wakeDay }
            if (at >= 0) {
                _ring[at] = RingEntry(wakeDay, score)
                return
            }
        }
        _ring.add(RingEntry(wakeDay, score))
        // Stable sort: untagged entries keep their order ahead of dated ones.
        _ring.sortBy { it.day }
        trimRing()
    }

    private fun trimRing() {
        while (_ring.size > RING_CAPACITY) _ring.removeAt(0)
    }

    private data class RingEntry(val day: Int, val score: Int)

    companion object {
        /**
         * Process-wide instance. Wired by `Synheart` at SDK init; tests
         * can construct their own via the internal constructor.
         */
        val shared: Baselines = Baselines()

        /** Nights the engine's Path-B median spans. */
        private const val RING_CAPACITY = 7

        /** Ring day for a night cached or saved without its wake day. */
        private const val UNKNOWN_DAY = -1
    }
}
