package ai.synheart.core.bridge

import ai.synheart.core.SynheartLogger
import ai.synheart.core.config.SynheartNativeError
import ai.synheart.core.config.unwrapSyncEnvelope
import ai.synheart.core.models.SleepScoreResult
import com.sun.jna.NativeLibrary
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * Safe Kotlin wrapper around [CoreRuntimeNative].
 *
 * Manages the opaque runtime handle lifetime and converts JNA pointer-based
 * strings into nullable Kotlin strings (with automatic free via
 * [CoreRuntimeNative.synheart_core_free_string]).
 *
 * Obtain an instance through [create]; call [close] when done to release
 * native resources.
 *
 * Every method that reaches a symbol a lagging vendored runtime may not export
 * is wrapped so an [UnsatisfiedLinkError] degrades to a null/false/-1 result
 * rather than taking the app down. Check [missingSymbols] to see which ones
 * the loaded library actually lacks.
 */
class CoreRuntimeBridge private constructor(private var handle: Pointer?) {

    private val lib: CoreRuntimeNative
        get() = CoreRuntimeNative.INSTANCE
            ?: throw IllegalStateException("synheart_core_runtime native library not loaded")

    /**
     * Symbols the loaded runtime turned out not to export, recorded the first
     * time a call fell through. Surfaced in [diagnosticsMap] so a host can tell
     * "the feature is off" apart from "this runtime build is too old".
     */
    private val _missingSymbols = linkedSetOf<String>()
    val missingSymbols: Set<String> get() = _missingSymbols.toSet()

    companion object {
        /**
         * The device's offset from UTC, in minutes, in force at [tsMs] (epoch
         * ms). Every sample push carries it (C ABI 4.0): the personal baselines
         * file a sample under the local day this offset gives. Taken at the
         * sample's own time, not now, so samples on either side of a
         * daylight-saving change land on the right local day. Clamped to the
         * runtime's ±840, which every real zone satisfies.
         */
        @JvmStatic
        fun utcOffsetMinAt(tsMs: Long): Int =
            (java.util.TimeZone.getDefault().getOffset(tsMs) / 60_000).coerceIn(-840, 840)

        /**
         * The JSON [attachSleepScoreJson] receives for [result]: the runtime's
         * `SleepScoreResult` wire format, plus `wake_calendar_date` when
         * [wakeCalendarDate] is given. The runtime counts a night without it
         * but does not queue it for upload.
         */
        @JvmStatic
        fun sleepScoreAttachJson(result: SleepScoreResult, wakeCalendarDate: Int? = null): String =
            result.toJson().apply {
                if (wakeCalendarDate != null) put("wake_calendar_date", wakeCalendarDate)
            }.toString()

        /** Default `env_filter` when [initLogging] is called with a null/empty filter. */
        var defaultLogEnvFilter: String = "info"

        /**
         * Ring capacity handed to `init_hsi_buffered`. Frames arrive at ~1 Hz
         * during an active session and the **oldest** is evicted when the ring
         * is full, so size it for the worst gap between drains the host
         * expects, not for typical operation. 64 covers a minute with nobody
         * polling. Read when [setHsiCallback] switches to buffered mode.
         */
        var hsiBufferCapacity: Int = 64

        /**
         * Drain cadence in buffered mode, in milliseconds. Frames are ~1 Hz,
         * so polling faster buys nothing; slower adds that much latency to
         * `onStateUpdate`. A host that ticks the engine itself gets its frames
         * in the same call regardless — see [drainHsi].
         */
        var hsiDrainIntervalMs: Long = 1_000L

        /**
         * Create a new runtime instance from a JSON configuration string.
         * Returns null if the native library is unavailable or initialisation fails.
         */
        fun create(configJson: String): CoreRuntimeBridge? {
            lastCreateError = null
            val native = CoreRuntimeNative.INSTANCE ?: return null
            val ptr = native.synheart_core_new(configJson)
            if (ptr == null) {
                lastCreateError = readNativeLastError()
                return null
            }
            return CoreRuntimeBridge(ptr)
        }

        /**
         * Why the most recent [create] returned null: the runtime's structured
         * error (`CONFIGURATION_INVALID`, `INVALID_ARGUMENT`, …), or null when it
         * succeeded, the library did not load, or the runtime predates ABI 2.0.
         */
        @Volatile
        var lastCreateError: SynheartNativeError? = null
            private set

        @Volatile
        private var lastErrorJsonMissing = false

        /**
         * Read and free the runtime's structured last error for the calling OS
         * thread, or null when the last call succeeded or the runtime predates
         * `synheart_core_last_error_json` (ABI 2.0). Call it on the same thread,
         * straight after the failing call. Never throws.
         */
        fun readNativeLastError(): SynheartNativeError? {
            if (lastErrorJsonMissing) return null
            val native = CoreRuntimeNative.INSTANCE ?: return null
            return try {
                val json = staticReadAndFree(native.synheart_core_last_error_json()) ?: return null
                runCatching { SynheartNativeError.fromJson(JSONObject(json)) }
                    .getOrElse { SynheartNativeError.unknown() }
            } catch (e: UnsatisfiedLinkError) {
                // Looked up once: an older runtime will never grow the symbol.
                lastErrorJsonMissing = true
                null
            }
        }

        /** Returns true if the native shared library was loaded successfully. */
        fun isAvailable(): Boolean = CoreRuntimeNative.INSTANCE != null

        // -------------------------------------------------------------- //
        // Handle-free entry points                                        //
        // -------------------------------------------------------------- //

        private fun staticReadAndFree(ptr: Pointer?): String? {
            val native = CoreRuntimeNative.INSTANCE ?: return null
            if (ptr == null) return null
            return try {
                ptr.getString(0, "UTF-8")
            } finally {
                native.synheart_core_free_string(ptr)
            }
        }

        /** Runtime semantic version, or null when the library is absent. */
        fun runtimeVersion(): String? = try {
            staticReadAndFree(CoreRuntimeNative.INSTANCE?.synheart_core_version())
        } catch (e: UnsatisfiedLinkError) {
            null
        }

        /** Build metadata (profile, features, commit), or null. */
        fun buildInfo(): JSONObject? = try {
            staticReadAndFree(CoreRuntimeNative.INSTANCE?.synheart_core_build_info())
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
        } catch (e: UnsatisfiedLinkError) {
            null
        }

        /**
         * [buildInfo] without the missing-symbol fallback: throws
         * [UnsatisfiedLinkError] when the loaded library lacks
         * `synheart_core_build_info`, so the init gate can tell "not a Synheart
         * runtime" apart from "no library".
         */
        internal fun buildInfoOrThrow(): JSONObject? =
            staticReadAndFree(CoreRuntimeNative.INSTANCE?.synheart_core_build_info())
                ?.let { runCatching { JSONObject(it) }.getOrNull() }

        /** The runtime's last global error message, or null. */
        fun lastError(): String? = try {
            staticReadAndFree(CoreRuntimeNative.INSTANCE?.synheart_core_last_error())
        } catch (e: UnsatisfiedLinkError) {
            null
        }

        // -------------------------------------------------------------- //
        // Logging (process-global, install once)                          //
        // -------------------------------------------------------------- //

        private var logCallback: HostLogCallbackNative? = null

        @Volatile
        private var loggingInstalled = false

        /**
         * Install the runtime's `tracing` subscriber once per process.
         *
         * When [onLine] is given, lines are pushed to it from a native thread —
         * do not touch UI state directly from the callback. When it is null the
         * runtime logs through its own default sink.
         *
         * Returns 0 on success, a negative code on failure, and 0 (a no-op) if
         * logging was already installed.
         */
        @Synchronized
        fun initLogging(envFilter: String? = null, onLine: ((String) -> Unit)? = null): Int {
            if (loggingInstalled) return 0
            val native = CoreRuntimeNative.INSTANCE ?: return -1
            val filter = envFilter?.takeIf { it.isNotBlank() } ?: defaultLogEnvFilter
            return try {
                val rc = if (onLine == null) {
                    native.synheart_core_init_logging(filter, null, null)
                } else {
                    // Held in a field for the process lifetime: the runtime keeps
                    // the function pointer, so letting JNA collect the peer would
                    // leave it calling into freed memory.
                    val cb = object : HostLogCallbackNative {
                        override fun invoke(line: Pointer?, userData: Pointer?) {
                            val text = line?.getString(0, "UTF-8") ?: return
                            runCatching { onLine(text) }
                        }
                    }
                    logCallback = cb
                    native.synheart_core_init_logging(filter, cb, null)
                }
                if (rc == 0) loggingInstalled = true
                rc
            } catch (e: UnsatisfiedLinkError) {
                -2
            }
        }

        /**
         * Install logging in buffered (pull-based) mode: the runtime writes into
         * an in-process ring buffer that the host drains with [drainLogs].
         * No callback pointer is handed across the boundary, so nothing can
         * dangle. Returns 0 on success.
         */
        @Synchronized
        fun initLoggingBuffered(envFilter: String? = null): Int {
            if (loggingInstalled) return 0
            val native = CoreRuntimeNative.INSTANCE ?: return -1
            val filter = envFilter?.takeIf { it.isNotBlank() } ?: defaultLogEnvFilter
            return try {
                val rc = native.synheart_core_init_logging_buffered(filter)
                if (rc == 0) loggingInstalled = true
                rc
            } catch (e: UnsatisfiedLinkError) {
                -2
            }
        }

        /** Drain buffered log lines. Empty when buffered mode is not installed. */
        fun drainLogs(): List<String> = try {
            val json = staticReadAndFree(CoreRuntimeNative.INSTANCE?.synheart_core_drain_logs())
                ?: return emptyList()
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotEmpty() } }
        } catch (e: UnsatisfiedLinkError) {
            emptyList()
        } catch (e: Exception) {
            emptyList()
        }

        /** Log lines dropped because the ring buffer was full. */
        fun droppedLogLines(): Long = try {
            CoreRuntimeNative.INSTANCE?.synheart_core_dropped_log_lines() ?: 0L
        } catch (e: UnsatisfiedLinkError) {
            0L
        }

        /** Tear the subscriber down. Returns 0 on success. */
        @Synchronized
        fun shutdownLogging(): Int = try {
            val rc = CoreRuntimeNative.INSTANCE?.synheart_core_shutdown_logging() ?: -1
            if (rc == 0) {
                loggingInstalled = false
                logCallback = null
            }
            rc
        } catch (e: UnsatisfiedLinkError) {
            -2
        }

        // -------------------------------------------------------------- //
        // Multi-source priority (process-global, handle-free)             //
        // -------------------------------------------------------------- //

        /** Set the global rank for a provider. Returns true on success. */
        fun prioritySetProvider(provider: String, rank: Int): Boolean = try {
            CoreRuntimeNative.INSTANCE?.synheart_core_priority_set_provider(provider, rank) == 0
        } catch (e: UnsatisfiedLinkError) {
            false
        }

        /**
         * Set or clear a per-metric rank override for `(metric, provider)`.
         * Pass a null [rank] to clear the override.
         */
        fun prioritySetMetricOverride(metric: String, provider: String, rank: Int?): Boolean = try {
            CoreRuntimeNative.INSTANCE?.synheart_core_priority_set_metric_override(
                metric,
                provider,
                if (rank == null) 0 else 1,
                rank ?: 0,
            ) == 0
        } catch (e: UnsatisfiedLinkError) {
            false
        }

        /**
         * Effective rank for `(metric, provider)`. Returns [Int.MAX_VALUE] (the
         * runtime's `UNRANKED` sentinel) for unknown providers, or -1 when
         * `metric` is unparseable or the symbol is absent.
         */
        fun priorityEffectiveRank(metric: String, provider: String): Int = try {
            CoreRuntimeNative.INSTANCE?.synheart_core_priority_effective_rank(metric, provider) ?: -1
        } catch (e: UnsatisfiedLinkError) {
            -1
        }

        /**
         * Resolve the winning source for `metric` given a `{provider: count}`
         * JSON map. Returns the resolution JSON, or null on bad input.
         */
        fun priorityResolve(metric: String, samplesJson: String): JSONObject? = try {
            staticReadAndFree(
                CoreRuntimeNative.INSTANCE?.synheart_core_priority_resolve(metric, samplesJson),
            )?.let { runCatching { JSONObject(it) }.getOrNull() }
        } catch (e: UnsatisfiedLinkError) {
            null
        }

        // -------------------------------------------------------------- //
        // HRV-CV resilience (stateless, handle-free)                      //
        // -------------------------------------------------------------- //

        /**
         * Compute a resilience score from samples + sleep windows + config.
         * Returns the result JSON, or null on bad input / absent symbol.
         */
        fun resilienceComputeV1(
            samplesJson: String,
            windowsJson: String,
            configJson: String,
        ): String? = try {
            staticReadAndFree(
                CoreRuntimeNative.INSTANCE?.synheart_core_resilience_compute_v1(
                    samplesJson,
                    windowsJson,
                    configJson,
                ),
            )
        } catch (e: UnsatisfiedLinkError) {
            null
        }

        // -------------------------------------------------------------- //
        // Historical backfill (handle-free SQLite ingest)                 //
        // -------------------------------------------------------------- //

        /** Open (or create) a backfill import under `importId`. Returns true on success. */
        fun backfillOpen(dbPath: String, importId: String): Boolean = try {
            CoreRuntimeNative.INSTANCE?.synheart_core_backfill_open(dbPath, importId) == 0
        } catch (e: UnsatisfiedLinkError) {
            false
        }

        /** Insert a batch of historical samples (JSON array). Returns the report JSON. */
        fun backfillInsertBatch(importId: String, samplesJson: String): String? = try {
            staticReadAndFree(
                CoreRuntimeNative.INSTANCE?.synheart_core_backfill_insert_batch(
                    importId,
                    samplesJson,
                ),
            )
        } catch (e: UnsatisfiedLinkError) {
            null
        }

        /** Finalize an import and return its summary JSON. */
        fun backfillFinalize(importId: String): String? = try {
            staticReadAndFree(CoreRuntimeNative.INSTANCE?.synheart_core_backfill_finalize(importId))
        } catch (e: UnsatisfiedLinkError) {
            null
        }
    }

    // ------------------------------------------------------------------ //
    // Internal helpers                                                    //
    // ------------------------------------------------------------------ //

    /**
     * Read a UTF-8 string from a JNA [Pointer] returned by the runtime,
     * then free the native allocation. Returns null when [ptr] is null.
     */
    private fun readAndFreeString(ptr: Pointer?): String? {
        // A null result also reads the runtime's last error: null is how most
        // getters report failure, and also how some report "nothing to
        // return", which the runtime tells apart by leaving no error behind.
        if (ptr == null) {
            noteFailure()
            return null
        }
        noteSuccess()
        return try {
            ptr.getString(0, "UTF-8")
        } finally {
            lib.synheart_core_free_string(ptr)
        }
    }

    private fun requireHandle(): Pointer =
        handle ?: throw IllegalStateException("CoreRuntimeBridge has been closed")

    @Volatile
    private var _lastError: SynheartNativeError? = null

    /**
     * The structured error from the most recent runtime call made through this
     * bridge that reports an outcome (a JSON result or a status code), or null
     * when that call succeeded. It describes the latest call, not the latest
     * failure: a call that succeeds clears it, so a value here never belongs to
     * an earlier, unrelated call. This mirrors the runtime, which clears its own
     * per-thread slot on entry to every instrumented call.
     * [SynheartNativeError.op] still names the call.
     *
     * Null on runtimes before ABI 2.0, which lack `synheart_core_last_error_json`.
     */
    val lastError: SynheartNativeError? get() = _lastError

    /**
     * Record the runtime's last error after a call reported failure. Must run
     * on the calling thread before any other native call: the runtime keeps the
     * error per OS thread.
     *
     * Takes only the runtime's fresh error. A failure the runtime did not
     * describe (an older runtime, or a getter whose null means "nothing to
     * return") leaves null, never an older error.
     */
    private fun noteFailure() {
        _lastError = readNativeLastError()
    }

    /** A call through this bridge succeeded: the last error no longer applies. */
    private fun noteSuccess() {
        _lastError = null
    }

    /** A status-code call: `0` is success; anything else reads the last error. */
    private fun ok(rc: Int): Boolean {
        val success = rc == 0
        if (success) noteSuccess() else noteFailure()
        return success
    }

    /**
     * Run [body], degrading to [fallback] when the loaded runtime does not
     * export the symbol. Records [symbol] in [missingSymbols] so a host can
     * distinguish an old runtime from a disabled feature.
     */
    private inline fun <T> soft(symbol: String, fallback: T, body: () -> T): T = try {
        body()
    } catch (e: UnsatisfiedLinkError) {
        _missingSymbols.add(symbol)
        fallback
    }

    /** Parse a runtime JSON-object return, tolerating malformed payloads. */
    private fun asObject(json: String?): JSONObject? =
        json?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** Parse a runtime JSON-array return, tolerating malformed payloads. */
    private fun asArray(json: String?): JSONArray? =
        json?.let { runCatching { JSONArray(it) }.getOrNull() }

    /** Read a sync-envelope call, unwrapping `{"ok":…}` into its payload. */
    private fun syncEnvelope(json: String?): JSONObject? = unwrapSyncEnvelope(asObject(json))

    // ------------------------------------------------------------------ //
    // Lifecycle                                                          //
    // ------------------------------------------------------------------ //

    /** True while the handle is live. */
    val isOpen: Boolean get() = handle != null

    /**
     * Release the native runtime handle. After this call the bridge instance
     * must not be used again.
     *
     * Registered callbacks are handed back to the runtime first, but the Kotlin
     * peers are only released here — see [clearHsiCallback] for why.
     */
    fun close() {
        val h = handle ?: return
        runCatching { clearStreamCallback() }
        // Buffered mode: final drain + pump shutdown; push mode: retire the peer.
        runCatching { clearHsiCallback() }
        lib.synheart_core_free(h)
        handle = null
        // Safe now: `synheart_core_free` drops the embedded tokio runtime and
        // its workers, so nothing can reach a trampoline any more.
        retiredCallbacks.clear()
        hsiCallback = null
        streamCallback = null
    }

    // ------------------------------------------------------------------ //
    // Session                                                            //
    // ------------------------------------------------------------------ //

    /** Start a new session. Returns the SessionHandle JSON or null on failure. */
    fun startSession(): String? =
        readAndFreeString(lib.synheart_core_start_session(requireHandle()))

    /** Stop the current session. Returns true on success. */
    fun stopSession(): Boolean =
        ok(lib.synheart_core_stop_session(requireHandle()))

    /** Get the current session as JSON, or null if no session is active. */
    fun currentSession(): String? =
        readAndFreeString(lib.synheart_core_current_session(requireHandle()))

    /** Returns true if a session is currently running. */
    fun isRunning(): Boolean =
        handle != null && lib.synheart_core_is_running(requireHandle()) == 1

    /**
     * Close a session left open by a crash or force-quit without touching the
     * live session. Returns true on success.
     */
    fun closeOrphanSession(sessionId: String): Boolean = soft("close_orphan_session", false) {
        ok(lib.synheart_core_close_orphan_session(requireHandle(), sessionId))
    }

    /** Spin the fusion pipeline up before the first sample arrives. */
    fun ensurePipeline() = soft("ensure_pipeline", Unit) {
        lib.synheart_core_ensure_pipeline(requireHandle())
    }

    /** Advance the pipeline clock. Returns an HSI window JSON when one closed. */
    fun tick(nowMs: Long): String? = soft("tick", null) {
        readAndFreeString(lib.synheart_core_tick(requireHandle(), nowMs))
    }

    /** Number of frames the pipeline produced this session. */
    fun frameCount(): Long = soft("frame_count", 0L) {
        lib.synheart_core_frame_count(requireHandle())
    }

    /** Last computed feature vector as JSON, or null. */
    fun lastFeatures(): String? = soft("last_features", null) {
        readAndFreeString(lib.synheart_core_last_features(requireHandle()))
    }

    // ------------------------------------------------------------------ //
    // Sensor push                                                        //
    // ------------------------------------------------------------------ //

    /**
     * Push an R-R interval sample (milliseconds). [provider] tags the source
     * for the multi-source priority resolver.
     */
    fun pushRr(tsMs: Long, rrMs: Double, provider: String = "default_sensor") {
        lib.synheart_core_push_rr(requireHandle(), tsMs, rrMs, provider, utcOffsetMinAt(tsMs))
    }

    /**
     * Push a burst of R-R intervals that arrived in one sensor notification.
     *
     * [order] is 0 for oldest-first (the BLE Heart Rate Measurement
     * convention) and 1 for newest-first. Pushing the burst in one call keeps
     * the runtime's inter-beat timing intact, which per-sample pushes lose.
     */
    fun pushRrBatch(
        anchorTsMs: Long,
        rrMs: DoubleArray,
        order: Int = 0,
        provider: String = "default_sensor",
    ) = soft("push_rr_batch", Unit) {
        if (rrMs.isEmpty()) return@soft
        lib.synheart_core_push_rr_batch(
            requireHandle(),
            anchorTsMs,
            rrMs,
            NativeLong(rrMs.size.toLong()),
            order,
            provider,
            utcOffsetMinAt(anchorTsMs),
        )
    }

    /** Push a heart-rate sample (BPM). A null [provider] reads as `default_sensor`. */
    fun pushHr(tsMs: Long, bpm: Double, provider: String? = null) {
        lib.synheart_core_push_hr(requireHandle(), tsMs, bpm, provider, utcOffsetMinAt(tsMs))
    }

    /** Push a 3-axis accelerometer sample. */
    fun pushAccel(tsMs: Long, x: Double, y: Double, z: Double, provider: String? = null) {
        lib.synheart_core_push_accel(requireHandle(), tsMs, x, y, z, provider, utcOffsetMinAt(tsMs))
    }

    /**
     * Push a behavioral event. [eventType] is the numeric behavior code — see
     * `BehaviorCode` for the mapping from names.
     */
    fun pushBehavior(tsMs: Long, eventType: Int, value: Double) {
        lib.synheart_core_push_behavior(requireHandle(), tsMs, eventType, value)
    }

    /**
     * Push a fully-formed behavior event as JSON.
     *
     * Returns `true` when the runtime accepted it, `false` when it rejected it,
     * and **`null` when the loaded runtime does not export the symbol**. The
     * three-way result is load-bearing: `BehaviorModule` reads `null` as "fall
     * back to the legacy int-coded push" and anything else as "the rich path
     * handled it". Collapsing null into false would send every event down both
     * paths on an old runtime and double-count all of them.
     *
     * Prefer the typed `BehaviorEventInput` wrapper on the facade — the `kind`
     * string is a closed set and an unrecognised one is dropped silently.
     */
    fun pushBehaviorEvent(eventJson: String): Boolean? = soft("push_behavior_event", null) {
        ok(lib.synheart_core_push_behavior_event(requireHandle(), eventJson))
    }

    // ------------------------------------------------------------------ //
    // Mobile host surface                                                 //
    //                                                                    //
    // Each of these degrades when the vendored runtime predates the       //
    // symbol. Where a result matters, `null` means "absent from this       //
    // runtime" and is distinct from a rejection, so a caller can tell an   //
    // unavailable ABI from a bad event.                                   //
    // ------------------------------------------------------------------ //

    /**
     * Whether the loaded library exports [symbol].
     *
     * JNA binds lazily, so the only way to know before calling is to ask the
     * loader. `getFunction` throws for an absent export, which is the probe.
     * Result is not cached here — the caller table [mobileHostAbiSupport]
     * is the thing hosts read, and it is cheap enough to recompute.
     */
    private fun hasSymbol(symbol: String): Boolean = try {
        NativeLibrary.getInstance("synheart_core_runtime").getFunction(symbol)
        true
    } catch (e: UnsatisfiedLinkError) {
        false
    } catch (e: Exception) {
        false
    }

    /**
     * Which mobile-host ABI calls the *loaded* runtime actually exports.
     *
     * The vendored `.so` a host ships is a pinned artifact, not this source
     * tree, so a binding existing here says nothing about whether the call does
     * anything on the device in front of you. Every entry below degrades to a
     * no-op (or a `null` return) when false.
     *
     * Keys are the Kotlin-facing names, not the C symbols, so a host can drive
     * a capability table off this map without hard-coding `synheart_core_…`
     * strings.
     */
    val mobileHostAbiSupport: Map<String, Boolean>
        get() = linkedMapOf(
            "pushBehaviorEvent" to hasSymbol("synheart_core_push_behavior_event"),
            "pushContextEvent" to hasSymbol("synheart_core_push_context_event"),
            "pushSpeed" to hasSymbol("synheart_core_push_speed"),
            "setAccelPlacement" to hasSymbol("synheart_core_set_accel_placement"),
            "declareRestWindow" to hasSymbol("synheart_core_declare_rest_window"),
            "tickAll" to hasSymbol("synheart_core_tick_all"),
            "flushPending" to hasSymbol("synheart_core_flush_pending"),
            "attachClosedDayStrain" to hasSymbol("synheart_core_attach_closed_day_strain_json"),
            "setInputCapture" to hasSymbol("synheart_core_set_input_capture"),
            "setCallActive" to hasSymbol("synheart_core_set_call_active"),
            "pushInputsJson" to hasSymbol("synheart_core_push_inputs_json"),
            "srmRefreshWearableReference" to hasSymbol("synheart_core_srm_refresh_wearable_reference"),
            "srmSetDayType" to hasSymbol("synheart_core_srm_set_day_type"),
            "exportBaselineSnapshot" to hasSymbol("synheart_core_export_baseline_snapshot"),
            "dailyBaselineRefsJson" to hasSymbol("synheart_core_daily_baseline_refs_json"),
            "dailySleepBaselinesJson" to hasSymbol("synheart_core_daily_sleep_baselines_json"),
            "exportSessionState" to hasSymbol("synheart_core_export_session_state"),
            "loadSessionState" to hasSymbol("synheart_core_load_session_state"),
            "configId" to hasSymbol("synheart_core_config_id"),
            "lastHsv" to hasSymbol("synheart_core_last_hsv"),
            "attachStrainScore" to hasSymbol("synheart_core_attach_strain_score_json"),
            "attachRecoveryScore" to hasSymbol("synheart_core_attach_recovery_score_json"),
            "attachReadinessScore" to hasSymbol("synheart_core_attach_readiness_score_json"),
            "drainDailySnapshots" to hasSymbol("synheart_core_drain_daily_snapshots"),
            "pushWristAccel" to hasSymbol("synheart_core_push_wrist_accel"),
            "pushWornAccel" to hasSymbol("synheart_core_push_worn_accel"),
            "setKeyAgreementCallback" to hasSymbol("synheart_core_sdk_set_key_agreement_callback"),
            "spaceTimeline" to hasSymbol("synheart_core_space_timeline"),
            "spaceSetSharing" to hasSymbol("synheart_core_space_set_sharing"),
            "spaceSyncNow" to hasSymbol("synheart_core_space_sync_now"),
            "spaceInsights" to hasSymbol("synheart_core_space_insights"),
            "spaceTimelineBackfill" to hasSymbol("synheart_core_space_timeline_backfill"),
        )

    /** Whether the loaded runtime can take rich behavior events at all. */
    val supportsRichBehaviorEvents: Boolean
        get() = hasSymbol("synheart_core_push_behavior_event")

    /**
     * Push a foreground-app context event as JSON. `true` accepted, `false`
     * rejected, `null` symbol absent.
     *
     * A `false` here most often means the runtime was built without the
     * `app-context` cargo feature, in which case the symbol is an inert stub
     * that always returns 1 — far more likely than a malformed payload.
     *
     * Send the app *category*, never a context label: the engine derives the
     * 12-class `ContextLabel` itself, and two-letter app codes collide with
     * live label codes (`BR` is `BreakRecovery`, not "browsing/reading").
     */
    fun pushContextEvent(eventJson: String): Boolean? = soft("push_context_event", null) {
        ok(lib.synheart_core_push_context_event(requireHandle(), eventJson))
    }

    /**
     * Push a GPS-derived ground speed sample in **m/s** — the high-confidence
     * input for `locomotion_state`, which otherwise runs on its accel-only
     * fallback. Drained by window range and reduced to a median, so ordering
     * does not matter.
     */
    fun pushSpeed(tsMs: Long, speedMps: Double) = soft("push_speed", Unit) {
        lib.synheart_core_push_speed(requireHandle(), tsMs, speedMps)
    }

    /** Declare where the accelerometer sits. See `AccelPlacement`. */
    fun setAccelPlacement(placementCode: Int) = soft("set_accel_placement", Unit) {
        lib.synheart_core_set_accel_placement(requireHandle(), placementCode)
    }

    /**
     * Push one sample from a wrist-worn accelerometer (a watch), in **g** with
     * gravity included. A second motion stream beside the device's own: the
     * runtime reports wrist motion separately and never mixes the two.
     * [tsMs] is the sensor's sample time, not the arrival time.
     */
    fun pushWristAccel(tsMs: Long, x: Double, y: Double, z: Double, provider: String? = null) =
        soft("push_wrist_accel", Unit) {
            lib.synheart_core_push_wrist_accel(requireHandle(), tsMs, x, y, z, provider, utcOffsetMinAt(tsMs))
        }

    /**
     * Push one sample from a body-worn accelerometer, in **g**, tagged with its
     * placement so the engine can pick the kinematic model for that mount.
     * Unlike [setAccelPlacement], which declares where the *device* sits, the
     * placement here travels with every sample.
     */
    fun pushWornAccel(
        tsMs: Long,
        x: Double,
        y: Double,
        z: Double,
        placementCode: Int,
        provider: String? = null,
    ) = soft("push_worn_accel", Unit) {
        lib.synheart_core_push_worn_accel(
            requireHandle(),
            tsMs,
            x,
            y,
            z,
            placementCode,
            provider,
            utcOffsetMinAt(tsMs),
        )
    }

    /**
     * Declare that the window containing [tsMs] is a rest window.
     *
     * Three semantics bite in this order: the declaration lands on the window
     * whose bounds **contain** [tsMs], not the next one to emerge; it is
     * **one-shot**, so call it once per rest *window* rather than once when a
     * break begins — a sticky flag would pin Focus at `0.0` for the rest of
     * the session; and a declaration for an already-emitted window is
     * discarded, not carried forward.
     */
    fun declareRestWindow(tsMs: Long) = soft("declare_rest_window", Unit) {
        lib.synheart_core_declare_rest_window(requireHandle(), tsMs)
    }

    /**
     * Drain **every** completed window, oldest first, as a JSON array.
     *
     * Prefer this to [tick] after any gap: `tick` polls one window, so a
     * background stretch silently skips the windows it spanned. `null` when
     * the symbol is absent — fall back to [tick] rather than assuming no
     * windows.
     */
    fun tickAll(nowMs: Long): String? = soft("tick_all", null) {
        readAndFreeString(lib.synheart_core_tick_all(requireHandle(), nowMs))
    }

    /**
     * Emit every window still held by the lateness budget, in the same array
     * shape [tickAll] returns. Call on backgrounding and at session end, or up
     * to one budget's worth of windows is stranded forever.
     */
    fun flushPending(nowMs: Long): String? = soft("flush_pending", null) {
        readAndFreeString(lib.synheart_core_flush_pending(requireHandle(), nowMs))
    }

    /**
     * Score the local day the engine closed last and queue it onto the next
     * frame: `{local_date, start_ms, end_ms, strain}`. The engine closes each
     * local day itself (C ABI 4.0), so call this once a day after local
     * midnight. `null` before any day has closed, when the closed day has
     * nothing to score, or when the symbol is absent.
     */
    fun attachClosedDayStrainJson(): String? = soft("attach_closed_day_strain_json", null) {
        readAndFreeString(lib.synheart_core_attach_closed_day_strain_json(requireHandle()))
    }

    /**
     * Report whether keyboard and pointer/touch capture is running, from [tsMs]
     * on. A still window counts as rest — and teaches the resting heart rate
     * and HRV — only while capture is reported running. A level: it holds
     * across session stop and start. `true` when accepted.
     */
    fun setInputCapture(running: Boolean, tsMs: Long): Boolean = soft("set_input_capture", false) {
        ok(lib.synheart_core_set_input_capture(requireHandle(), if (running) 1 else 0, tsMs))
    }

    /** Report whether a call is on, from [tsMs] on. A level, like [setInputCapture]. */
    fun setCallActive(active: Boolean, tsMs: Long): Boolean = soft("set_call_active", false) {
        ok(lib.synheart_core_set_call_active(requireHandle(), if (active) 1 else 0, tsMs))
    }

    /**
     * Push a batch of typed inputs (the runtime's input envelope) as a JSON
     * array. Returns the batch's account as JSON, or `null` with no pipeline,
     * input that is not a JSON array, or the symbol absent.
     */
    fun pushInputsJson(inputsJson: String): String? = soft("push_inputs_json", null) {
        readAndFreeString(lib.synheart_core_push_inputs_json(requireHandle(), inputsJson))
    }

    /** Export per-head session state. Persist once per emitted window and on background. */
    fun exportSessionState(): String? = soft("export_session_state", null) {
        readAndFreeString(lib.synheart_core_export_session_state(requireHandle()))
    }

    /**
     * Restore session state. **Must run before the first tick** — window 1
     * writes each head's state slot, so a later restore is overwritten by a
     * cold window. `true` success, `false` rejected, `null` symbol absent.
     */
    fun loadSessionState(json: String): Boolean? = soft("load_session_state", null) {
        ok(lib.synheart_core_load_session_state(requireHandle(), json))
    }

    /**
     * The comparability key. Changes whenever anything value-affecting changes,
     * including the `sensing` and `mask_profile` declarations. Opaque — compare
     * for equality, never parse.
     */
    fun configId(): String? = soft("config_id", null) {
        readAndFreeString(lib.synheart_core_config_id(requireHandle()))
    }

    /** Most recent human-state vector as JSON, or null before the first window closed. */
    fun lastHsv(): String? = soft("last_hsv", null) {
        readAndFreeString(lib.synheart_core_last_hsv(requireHandle()))
    }

    /**
     * Score today's accumulated Strain and queue it onto the next HSI frame.
     *
     * Returns the score JSON, `null` when the symbol is absent, and also `null`
     * when the day has nothing scorable yet — normal on a fresh install.
     *
     * The engine closes each local day itself at the first input of the next,
     * so call this before local midnight; after it, [attachClosedDayStrainJson]
     * scores the day that just closed. Takes no input: the engine accumulated
     * Strain's inputs itself over the day.
     */
    fun attachStrainScoreJson(): String? = soft("attach_strain_score_json", null) {
        readAndFreeString(lib.synheart_core_attach_strain_score_json(requireHandle()))
    }

    /** Push sleep-stage data as a JSON array. */
    fun pushSleepStages(json: String) {
        lib.synheart_core_push_sleep_stages(requireHandle(), json)
    }

    /** Push vendor-derived HRV metrics (already computed by the wearable). */
    fun pushVendorHrv(
        tsMs: Long,
        rmssdMs: Double,
        sdnnMs: Double,
        stress: Double,
        recovery: Double,
    ) = soft("push_vendor_hrv", Unit) {
        lib.synheart_core_push_vendor_hrv(requireHandle(), tsMs, rmssdMs, sdnnMs, stress, recovery)
    }

    /** Push vendor-derived vitals (SpO2 %, respiration rate). */
    fun pushVendorVitals(tsMs: Long, spo2: Double, respiration: Double) =
        soft("push_vendor_vitals", Unit) {
            lib.synheart_core_push_vendor_vitals(requireHandle(), tsMs, spo2, respiration)
        }

    /** Ingest a pre-built batch (JSON). Returns result JSON or null on failure. */
    fun ingestBatch(batchJson: String, nowMs: Long): String? =
        readAndFreeString(lib.synheart_core_ingest_batch(requireHandle(), batchJson, nowMs))

    // ------------------------------------------------------------------ //
    // Vendor event store                                                  //
    // ------------------------------------------------------------------ //

    /** Persist a canonical vendor event (JSON). Returns true on success. */
    fun ingestVendorEvent(eventJson: String): Boolean = soft("ingest_vendor_event", false) {
        ok(lib.synheart_core_ingest_vendor_event(requireHandle(), eventJson))
    }

    /** Query stored vendor events. Returns the result array, or null. */
    fun queryVendorEvents(queryJson: String): JSONArray? = soft("query_vendor_events", null) {
        asArray(readAndFreeString(lib.synheart_core_query_vendor_events(requireHandle(), queryJson)))
    }

    /** Most recent stored event for `(provider, eventType)`, or null. */
    fun getLatestVendorEvent(provider: String, eventType: String): JSONObject? =
        soft("get_latest_vendor_event", null) {
            asObject(
                readAndFreeString(
                    lib.synheart_core_get_latest_vendor_event(requireHandle(), provider, eventType),
                ),
            )
        }

    /** Drop every stored event for a provider (unlink). Returns rows deleted. */
    fun deleteVendorEventsForProvider(provider: String): Long =
        soft("delete_vendor_events_for_provider", 0L) {
            lib.synheart_core_delete_vendor_events_for_provider(requireHandle(), provider)
        }

    // ------------------------------------------------------------------ //
    // Personalization — task / focus / workout                            //
    // ------------------------------------------------------------------ //

    /** Set the active task type by its numeric discriminant. */
    fun setTaskType(taskKind: Int) = soft("set_task_type", Unit) {
        lib.synheart_core_set_task_type(requireHandle(), taskKind)
    }

    /** Read the active task-type discriminant, or -1 when unavailable. */
    fun currentTaskType(): Int = soft("current_task_type", -1) {
        lib.synheart_core_current_task_type(requireHandle())
    }

    /** Set the active focus kind by its numeric discriminant. */
    fun setFocusKind(focusKind: Int) = soft("set_focus_kind", Unit) {
        lib.synheart_core_set_focus_kind(requireHandle(), focusKind)
    }

    /** Read the active focus-kind discriminant, or -1 when unavailable. */
    fun currentFocusKind(): Int = soft("current_focus_kind", -1) {
        lib.synheart_core_current_focus_kind(requireHandle())
    }

    /** Push a completed workout window with optional vendor strain/recovery. */
    fun pushWorkoutEvent(
        startMs: Long,
        endMs: Long,
        workoutKind: Int,
        vendorStrain: Double = Double.NaN,
        vendorRecovery: Double = Double.NaN,
    ) = soft("push_workout_event", Unit) {
        lib.synheart_core_push_workout_event(
            requireHandle(),
            startMs,
            endMs,
            workoutKind,
            vendorStrain,
            vendorRecovery,
        )
    }

    /** Read the active workout-kind discriminant, or -1 when unavailable. */
    fun currentWorkoutKind(): Int = soft("current_workout_kind", -1) {
        lib.synheart_core_current_workout_kind(requireHandle())
    }

    /** Full personalization context as JSON, or null. */
    fun personalizationContextJson(): String? = soft("personalization_context_json", null) {
        readAndFreeString(lib.synheart_core_personalization_context_json(requireHandle()))
    }

    // ------------------------------------------------------------------ //
    // Consent                                                            //
    // ------------------------------------------------------------------ //

    /** Grant a consent type. Returns true on success. */
    fun grantConsent(type: String): Boolean =
        ok(lib.synheart_core_grant_consent(requireHandle(), type))

    /** Revoke a consent type. Returns true on success. */
    fun revokeConsent(type: String): Boolean =
        ok(lib.synheart_core_revoke_consent(requireHandle(), type))

    /** Check whether a consent type is currently granted. */
    fun hasConsent(type: String): Boolean =
        lib.synheart_core_has_consent(requireHandle(), type) == 1

    /** Return the full consent state as JSON. */
    fun currentConsent(): String? =
        readAndFreeString(lib.synheart_core_current_consent(requireHandle()))

    // ------------------------------------------------------------------ //
    // Cloud consent (token mint + status)                                //
    // ------------------------------------------------------------------ //

    /** Configure the cloud consent service (base URL + app id). Returns true on success. */
    fun consentConfigureCloud(baseUrl: String, appId: String): Boolean =
        ok(lib.synheart_core_consent_configure_cloud(requireHandle(), baseUrl, appId))

    /** Return the editable consent form as JSON, or null. */
    fun consentGetEditableForm(): String? =
        readAndFreeString(lib.synheart_core_consent_get_editable_form(requireHandle()))

    /**
     * Submit a consent form to mint/refresh the cloud consent token under the
     * runtime's subject. Returns the JSON result (issued token, or `error`), or null.
     */
    fun consentSubmitForm(
        deviceId: String?,
        platform: String,
        userId: String?,
        formJson: String,
    ): String? =
        readAndFreeString(
            lib.synheart_core_consent_submit_form(
                requireHandle(),
                deviceId,
                platform,
                userId,
                formJson,
            ),
        )

    /** Cloud consent status as JSON (e.g. `{"status":"granted"|"pending"}`), or null. */
    fun consentStatus(): String? =
        readAndFreeString(lib.synheart_core_consent_status(requireHandle()))

    /** Effective consent state as JSON (token-authoritative when present), or null. */
    fun consentEffectiveState(): String? =
        readAndFreeString(lib.synheart_core_consent_effective_state(requireHandle()))

    /** True if the consent token should be refreshed soon. */
    fun consentNeedsTokenRefresh(): Boolean =
        lib.synheart_core_consent_needs_token_refresh(requireHandle()) == 1

    /** Clear the stored consent token + snapshot. Returns true on success. */
    fun consentClearStored(): Boolean =
        ok(lib.synheart_core_consent_clear_stored(requireHandle()))

    // ------------------------------------------------------------------ //
    // Device auth (crypto + storage callbacks + registration)            //
    // ------------------------------------------------------------------ //

    /**
     * Hand the runtime its Keystore-backed crypto callbacks. 0 on success, -2
     * if absent.
     *
     * On success the space-sharing key-agreement callback is registered right
     * after, every time: the runtime wants it after the crypto callbacks and
     * again whenever those are set. See [keyAgreementAttached].
     */
    fun setSdkCryptoCallbacks(): Int {
        val rc = soft("sdk_set_crypto_callbacks", -2) {
            lib.synheart_core_sdk_set_crypto_callbacks(
                requireHandle(),
                DeviceAuthCallbacks.cryptoStruct.pointer,
            )
        }
        keyAgreementAttached = rc == 0 && installKeyAgreementCallback()
        return rc
    }

    /**
     * Whether the space-sharing key-agreement callback is registered with the
     * runtime: set by the last [setSdkCryptoCallbacks]. False on a runtime
     * before 0.47.0, on Android below 12 (Keystore has no key agreement), or
     * when the runtime refused it. Only space sharing needs it.
     */
    @Volatile
    var keyAgreementAttached: Boolean = false
        private set

    /**
     * Register the P-256 key-agreement callback for space sharing
     * (`synheart_core_sdk_set_key_agreement_callback`, C ABI 4.3). Must follow
     * [setSdkCryptoCallbacks]; that call already does it.
     *
     * Returns `0` on success, `-2` when the runtime predates the call, else
     * the runtime's code.
     */
    fun setKeyAgreementCallback(): Int = soft("sdk_set_key_agreement_callback", -2) {
        lib.synheart_core_sdk_set_key_agreement_callback(
            requireHandle(),
            DeviceAuthCallbacks.keyAgreement,
        )
    }

    private fun installKeyAgreementCallback(): Boolean {
        if (!DeviceAuthCrypto.keyAgreementSupported) {
            SynheartLogger.log(
                "[Synheart] key agreement needs Android 12+; space sharing is unavailable " +
                    "on this device",
            )
            return false
        }
        val rc = setKeyAgreementCallback()
        if (rc == -2) return false // runtime before 0.47.0: no space sharing.
        if (rc != 0) {
            SynheartLogger.log(
                "[Synheart] synheart_core_sdk_set_key_agreement_callback failed: $rc",
            )
            return false
        }
        return true
    }

    /** Hand the runtime its EncryptedSharedPreferences-backed storage callbacks. 0 ok, -2 absent. */
    fun setStorageCallbacks(): Int = soft("set_storage_callbacks", -2) {
        lib.synheart_core_set_storage_callbacks(
            requireHandle(),
            DeviceAuthCallbacks.store,
            DeviceAuthCallbacks.load,
            DeviceAuthCallbacks.delete,
        )
    }

    /** Register this device for [clientId] (the subject id). Returns result JSON, or null. */
    fun registerDevice(clientId: String): String? =
        readAndFreeString(lib.synheart_core_sdk_register_device(requireHandle(), clientId))

    /**
     * Refresh the current identity's server attestation without rotating it.
     *
     * Returns the envelope's `data` (`device_id`, `subject_id`, `attestation`,
     * `attestation_format`, `attested_at`), or null when the loaded runtime
     * predates the call. Throws [ai.synheart.core.config.SyncNativeException]
     * on a refusal; the device then keeps the verdict it already had. Blocks —
     * call off the main thread.
     */
    fun reattestDevice(): JSONObject? = soft("sdk_reattest_device", null) {
        syncEnvelope(readAndFreeString(lib.synheart_core_sdk_reattest_device(requireHandle())))
    }

    /** Whether the loaded runtime exports `synheart_core_sdk_reattest_device`. */
    val reattestDeviceAvailable: Boolean
        get() = hasSymbol("synheart_core_sdk_reattest_device")

    /** Device-auth status JSON, or null. */
    fun deviceAuthStatus(): String? =
        readAndFreeString(lib.synheart_core_sdk_device_auth_status(requireHandle()))

    /**
     * Build a device-signed proof header for an outbound request. Returns the
     * header value, or null when no device key is registered.
     */
    fun buildProofHeader(method: String, absoluteUrl: String): String? =
        soft("sdk_build_proof_header", null) {
            readAndFreeString(
                lib.synheart_core_sdk_build_proof_header(requireHandle(), method, absoluteUrl),
            )
        }

    // ------------------------------------------------------------------ //
    // Subject identity                                                    //
    // ------------------------------------------------------------------ //

    /**
     * The runtime's canonical subject id (RFC-0008), or null (including on a
     * runtime build that predates the symbol — degrades softly).
     */
    fun runtimeSubjectId(): String? = soft("get_subject_id", null) {
        readAndFreeString(lib.synheart_core_get_subject_id(requireHandle()))
    }

    /**
     * Atomically rebind the runtime subject id, re-pointing consent + the cloud
     * connector without a full reinit. Returns 1 (re-mint required), 0 (valid
     * token loaded), or -1 (error / symbol absent).
     */
    fun rebindSubjectId(subjectId: String, invalidateToken: Boolean = true): Int =
        soft("rebind_subject_id", -1) {
            lib.synheart_core_rebind_subject_id(
                requireHandle(),
                subjectId,
                if (invalidateToken) 1 else 0,
            )
        }

    // ------------------------------------------------------------------ //
    // Research study                                                      //
    // ------------------------------------------------------------------ //

    /** Enrol the device in a research study. Returns the service response JSON. */
    fun enrolResearchStudy(accessCode: String, studyCode: String): String? =
        readAndFreeString(lib.synheart_core_enrol_study(requireHandle(), accessCode, studyCode))

    /** Preview an access + study code pair without redeeming the code. */
    fun validateResearchStudyCodes(accessCode: String, studyCode: String): String? =
        readAndFreeString(
            lib.synheart_core_validate_study_codes(requireHandle(), accessCode, studyCode),
        )

    /** Withdraw from the device's active research study for this app. Idempotent. */
    fun withdrawResearchStudy(): String? =
        readAndFreeString(lib.synheart_core_withdraw_study(requireHandle()))

    /** Current study enrolment status as JSON, or null. */
    fun researchStudyStatus(): String? = soft("research_study_status", null) {
        readAndFreeString(lib.synheart_core_research_study_status(requireHandle()))
    }

    /** Record a signed study-consent affirmation payload. Returns the result JSON. */
    fun recordStudyConsent(payloadJson: String): String? = soft("record_study_consent", null) {
        readAndFreeString(lib.synheart_core_record_study_consent(requireHandle(), payloadJson))
    }

    /**
     * Request erasure of the data the participant contributed to their study.
     * [dryRun] returns an inventory preview without deleting; a real request is
     * accepted asynchronously and carries a `request_id`. Idempotent.
     */
    fun requestStudyDataDeletion(dryRun: Boolean): String? =
        readAndFreeString(
            lib.synheart_core_request_study_data_deletion(
                requireHandle(),
                if (dryRun) 1.toByte() else 0.toByte(),
            ),
        )

    // ------------------------------------------------------------------ //
    // Customer data deletion (GDPR Art. 17)                               //
    // ------------------------------------------------------------------ //

    /** File an erasure request. [dryRun] previews the inventory instead. */
    fun requestDataDeletion(reason: String?, contact: String?, dryRun: Boolean): String? =
        soft("request_data_deletion", null) {
            readAndFreeString(
                lib.synheart_core_request_data_deletion(
                    requireHandle(),
                    reason,
                    contact,
                    if (dryRun) 1.toByte() else 0.toByte(),
                ),
            )
        }

    /** Status of one erasure request, or null. */
    fun getDataDeletion(requestId: String): String? = soft("get_data_deletion", null) {
        readAndFreeString(lib.synheart_core_get_data_deletion(requireHandle(), requestId))
    }

    /** Page through this subject's erasure requests. */
    fun listDataDeletions(limit: Int = 20, offset: Int = 0): String? =
        soft("list_data_deletions", null) {
            readAndFreeString(lib.synheart_core_list_data_deletions(requireHandle(), limit, offset))
        }

    // ------------------------------------------------------------------ //
    // Capability                                                         //
    // ------------------------------------------------------------------ //

    /** Load and verify a capability token. Returns true on success. */
    fun loadCapabilityToken(tokenJson: String, secret: String): Boolean =
        ok(lib.synheart_core_load_capability_token(requireHandle(), tokenJson, secret))

    // ------------------------------------------------------------------ //
    // Query                                                              //
    // ------------------------------------------------------------------ //

    /** List all sessions as a JSON array. */
    fun listSessions(): String? =
        readAndFreeString(lib.synheart_core_list_sessions(requireHandle()))

    /** Get a session summary by session ID. Returns JSON or null. */
    fun getSessionSummary(sessionId: String): String? =
        readAndFreeString(lib.synheart_core_get_session_summary(requireHandle(), sessionId))

    /**
     * Get HSI windows for a session within an optional time range.
     * Pass 0 for [startMs]/[endMs] to omit bounds. Pass 0 for [limit] for no limit.
     */
    fun getHsiWindows(sessionId: String, startMs: Long = 0, endMs: Long = 0, limit: Int = 0): String? =
        readAndFreeString(
            lib.synheart_core_get_hsi_windows(requireHandle(), sessionId, startMs, endMs, limit),
        )

    /** Get storage usage statistics as JSON. */
    fun getStorageUsage(): String? =
        readAndFreeString(lib.synheart_core_get_storage_usage(requireHandle()))

    // ------------------------------------------------------------------ //
    // Metrics                                                            //
    // ------------------------------------------------------------------ //

    /** Record a metric event (JSON). Returns true on success. */
    fun recordMetric(json: String): Boolean =
        ok(lib.synheart_core_record_metric(requireHandle(), json))

    // ------------------------------------------------------------------ //
    // Data management                                                    //
    // ------------------------------------------------------------------ //

    /** Delete a local session by ID (creates tombstone). Returns true on success. */
    fun deleteSession(sessionId: String): Boolean =
        ok(lib.synheart_core_delete_session(requireHandle(), sessionId))

    /** Wipe all local data (storage, keys, sync state). Returns true on success. */
    fun wipeLocalData(): Boolean =
        ok(lib.synheart_core_wipe_local_data(requireHandle()))

    /**
     * Set the retention period in days. Artifacts older than this are
     * tombstoned. Returns the number of artifacts affected.
     */
    fun setRetentionDays(days: Int): Long =
        lib.synheart_core_set_retention_days(requireHandle(), days)

    // ------------------------------------------------------------------ //
    // Sync                                                               //
    // ------------------------------------------------------------------ //

    /** Enable or disable background sync. */
    fun setSyncEnabled(enabled: Boolean) {
        lib.synheart_core_set_sync_enabled(requireHandle(), if (enabled) 1 else 0)
    }

    /**
     * Trigger an immediate sync cycle.
     *
     * @throws SyncNativeException when the runtime reports a failure envelope.
     */
    fun syncNow(): JSONObject? =
        syncEnvelope(readAndFreeString(lib.synheart_core_sync_now(requireHandle())))

    /** Create a new sync space owned by this device. */
    fun syncCreateSpace(deviceName: String? = null): JSONObject? = soft("sync_create_space", null) {
        syncEnvelope(
            readAndFreeString(lib.synheart_core_sync_create_space(requireHandle(), deviceName)),
        )
    }

    /** Mint a short-lived pairing token for another device. */
    fun syncGeneratePairing(): JSONObject? = soft("sync_generate_pairing", null) {
        syncEnvelope(readAndFreeString(lib.synheart_core_sync_generate_pairing(requireHandle())))
    }

    /**
     * The server's verdict on a pairing token this device minted with
     * [syncGeneratePairing]: `{status, sync_space_id, joined_device,
     * joined_at, expires_at}`. Network call. Null when the runtime predates it.
     *
     * @throws SyncNativeException when the runtime reports a failure envelope
     *   (an unknown token is `PAIRING_INVALID`).
     */
    fun syncPairingStatus(token: String): JSONObject? = soft("sync_pairing_status", null) {
        syncEnvelope(readAndFreeString(lib.synheart_core_sync_pairing_status(requireHandle(), token)))
    }

    /** Join an existing space with a pairing token. */
    fun syncJoinSpace(pairingToken: String, deviceName: String? = null): JSONObject? =
        soft("sync_join_space", null) {
            syncEnvelope(
                readAndFreeString(
                    lib.synheart_core_sync_join_space(requireHandle(), pairingToken, deviceName),
                ),
            )
        }

    /** Sync engine status snapshot. */
    fun syncStatus(): JSONObject? = soft("sync_status", null) {
        syncEnvelope(readAndFreeString(lib.synheart_core_sync_status(requireHandle())))
    }

    /** Sync readiness snapshot — what still blocks a first sync. */
    fun syncReadiness(): JSONObject? = soft("sync_readiness", null) {
        syncEnvelope(readAndFreeString(lib.synheart_core_sync_readiness(requireHandle())))
    }

    /** Recover space access from a recovery key. */
    fun syncRecoverSpace(recoveryKey: String, spaceId: String): JSONObject? =
        soft("sync_recover_space", null) {
            syncEnvelope(
                readAndFreeString(
                    lib.synheart_core_sync_recover_space(requireHandle(), recoveryKey, spaceId),
                ),
            )
        }

    /** Leave the current space (the space stays alive for other devices). */
    fun syncLeaveSpace(): JSONObject? = soft("sync_leave_space", null) {
        syncEnvelope(readAndFreeString(lib.synheart_core_sync_leave_space(requireHandle())))
    }

    /** List devices in the current space. */
    fun syncListDevices(): JSONObject? = soft("sync_list_devices", null) {
        syncEnvelope(readAndFreeString(lib.synheart_core_sync_list_devices(requireHandle())))
    }

    /** Revoke another device's membership. */
    fun syncRevokeDevice(deviceId: String): JSONObject? = soft("sync_revoke_device", null) {
        syncEnvelope(
            readAndFreeString(lib.synheart_core_sync_revoke_device(requireHandle(), deviceId)),
        )
    }

    /** Delete the space for everyone (owner only). */
    fun syncDeleteSpace(): JSONObject? = soft("sync_delete_space", null) {
        syncEnvelope(readAndFreeString(lib.synheart_core_sync_delete_space(requireHandle())))
    }

    /** Forget local space state without touching the server. */
    fun syncClearLocalSpace(): JSONObject? = soft("sync_clear_local_space", null) {
        syncEnvelope(readAndFreeString(lib.synheart_core_sync_clear_local_space(requireHandle())))
    }

    // ------------------------------------------------------------------ //
    // Space sharing, timeline (runtime 0.47.0) and insights (0.49.0)     //
    // ------------------------------------------------------------------ //

    /**
     * Whether the loaded runtime has space sharing and the space timeline
     * (core-runtime 0.47.0, C ABI 4.3).
     */
    val spaceSharingAvailable: Boolean
        get() = hasSymbol("synheart_core_space_timeline") &&
            hasSymbol("synheart_core_space_set_sharing") &&
            hasSymbol("synheart_core_space_sync_now")

    /**
     * Whether the loaded runtime has space insights and the timeline backfill
     * (core-runtime 0.49.0, C ABI 4.5).
     */
    val spaceInsightsAvailable: Boolean
        get() = hasSymbol("synheart_core_space_insights") &&
            hasSymbol("synheart_core_space_timeline_backfill")

    /**
     * Per-device HSI buckets for charts (`synheart_core_space_timeline`).
     * [queryJson] is `{from_ms, to_ms, origins?, members?, max_points?}`. Local
     * only. Returns the envelope's `data` (`{tier, bucket_ms, point, series}`),
     * null when the runtime predates the call.
     *
     * @throws SyncNativeException on a runtime failure.
     */
    fun spaceTimeline(queryJson: String): JSONObject? = soft("space_timeline", null) {
        syncEnvelope(readAndFreeString(lib.synheart_core_space_timeline(requireHandle(), queryJson)))
    }

    /**
     * Turns HSI sharing with the other devices in the sync space on or off
     * (`synheart_core_space_set_sharing`). Not remembered across launches.
     * Returns `{sharing: bool}`, null when the runtime predates the call.
     * Blocks: call off the main thread.
     *
     * @throws SyncNativeException with the first unmet condition
     *   (`CONFIGURATION_MISSING`, `DEVICE_REGISTRATION_REQUIRED`, …).
     */
    fun spaceSetSharing(enabled: Boolean): JSONObject? = soft("space_set_sharing", null) {
        syncEnvelope(
            readAndFreeString(
                lib.synheart_core_space_set_sharing(requireHandle(), if (enabled) 1 else 0),
            ),
        )
    }

    /**
     * Runs sharing now rather than at its next minute
     * (`synheart_core_space_sync_now`); returns at once. Null when the runtime
     * predates the call.
     *
     * @throws SyncNativeException (`CONFIGURATION_MISSING` while sharing is off).
     */
    fun spaceSyncNow(): JSONObject? = soft("space_sync_now", null) {
        syncEnvelope(readAndFreeString(lib.synheart_core_space_sync_now(requireHandle())))
    }

    /**
     * Ranked facts about a period across the space's devices
     * (`synheart_core_space_insights`). Holds the runtime lock for tens of
     * milliseconds or more: call off the main thread. Returns the envelope's
     * `data` (`{period, counted_days, facts}`), null when the runtime predates
     * the call.
     *
     * @throws SyncNativeException (`INVALID_ARGUMENT`, `STORAGE_UNAVAILABLE`).
     */
    fun spaceInsights(queryJson: String): JSONObject? = soft("space_insights", null) {
        syncEnvelope(readAndFreeString(lib.synheart_core_space_insights(requireHandle(), queryJson)))
    }

    /**
     * Folds HSI documents the host kept into this device's timeline
     * (`synheart_core_space_timeline_backfill`). [requestJson] is
     * `{docs, replace?}`, at most 1000 documents. Call off the main thread.
     * Returns `{folded, skipped}`, null when the runtime predates the call.
     *
     * @throws SyncNativeException on a runtime failure.
     */
    fun spaceTimelineBackfill(requestJson: String): JSONObject? =
        soft("space_timeline_backfill", null) {
            syncEnvelope(
                readAndFreeString(
                    lib.synheart_core_space_timeline_backfill(requireHandle(), requestJson),
                ),
            )
        }

    // ------------------------------------------------------------------ //
    // SRM / Baselines                                                    //
    // ------------------------------------------------------------------ //

    /** Get current baselines as JSON. */
    fun baselinesJson(): String? =
        readAndFreeString(lib.synheart_core_baselines_json(requireHandle()))

    /**
     * Every personal baseline (per-window references, daily values, consent
     * lineage, the sleep-score ring) as one opaque base64 snapshot. Store it
     * as private health data and never parse it. The runtime also seals it to
     * its own data directory, so a host that keeps that directory needs
     * neither this nor [loadBaselineSnapshot]. `null` before any pipeline has
     * run, or when the symbol is absent.
     */
    fun exportBaselineSnapshot(): String? = soft("export_baseline_snapshot", null) {
        readAndFreeString(lib.synheart_core_export_baseline_snapshot(requireHandle()))
    }

    /**
     * Restore a snapshot from [exportBaselineSnapshot]. Needs a running
     * pipeline. `false` when there is none, the text is not base64, or the
     * engine refused it (damaged, from a newer build, or another subject's).
     */
    fun loadBaselineSnapshot(snapshotB64: String): Boolean = soft("load_baseline_snapshot", false) {
        ok(lib.synheart_core_load_baseline_snapshot(requireHandle(), snapshotB64))
    }

    /** Get overall SRM status as JSON. */
    fun srmOverallStatus(): String? =
        readAndFreeString(lib.synheart_core_srm_overall_status(requireHandle()))

    /**
     * Write one local date's value of a daily [metric] into the personal
     * baselines, from [provider] (`"health_connect"`, `"whoop"`, …).
     *
     * [metric] is one of the runtime's names (see `DailyMetric`; the unit is
     * in the name). The date is the calendar date in the person's time zone;
     * a night belongs to the date the person woke on. [vendorSummary] is true
     * for a provider's daily summary, false for a value computed from raw
     * samples. Writing a date again replaces it.
     *
     * Returns `0`; `1004` for an unknown metric or a date that does not exist;
     * `5002` for a value outside the metric's plausible bounds or a stream the
     * person has not permitted (not stored); `-1` with no running pipeline;
     * `null` when the symbol is absent.
     *
     * Builds the engine pipeline first (a no-op when one exists). Health
     * Connect pulls and vendor syncs usually run with no session open, and
     * without a pipeline the runtime refuses every daily value with `-1`.
     */
    fun srmPushWearableDaily(
        provider: String,
        metric: String,
        year: Int,
        month: Int,
        day: Int,
        value: Double,
        vendorSummary: Boolean = true,
    ): Int? = soft("srm_push_wearable_daily", null) {
        ensurePipeline()
        val rc = lib.synheart_core_srm_push_wearable_daily(
            requireHandle(),
            provider,
            metric,
            year,
            month,
            day,
            value,
            if (vendorSummary) 1 else 0,
        )
        ok(rc)
        rc
    }

    /**
     * Rebuild the wearable reference from the daily values of the local dates
     * **before** [year]-[month]-[day], so a day never sits in its own baseline.
     * Call once a day after the day's values are pushed, with the date after
     * the last complete one. Returns `0`, `1004`, `1002` (busy), `-1` (no
     * pipeline), or `null` when the symbol is absent. Builds the pipeline
     * first, as [srmPushWearableDaily] does.
     */
    fun srmRefreshWearableReference(year: Int, month: Int, day: Int): Int? =
        soft("srm_refresh_wearable_reference", null) {
            ensurePipeline()
            val rc = lib.synheart_core_srm_refresh_wearable_reference(requireHandle(), year, month, day)
            ok(rc)
            rc
        }

    /**
     * Declare what kind of day [year]-[month]-[day] is: `0` workday, `1` free
     * day, `2` leave, `3` sick, `4` travel, `5` on-call. Sick, leave and travel
     * days teach a separate side reference. Returns `0`, `1004`, `-1`, or
     * `null` when the symbol is absent.
     */
    fun srmSetDayType(year: Int, month: Int, day: Int, dayType: Int): Int? =
        soft("srm_set_day_type", null) {
            val rc = lib.synheart_core_srm_set_day_type(requireHandle(), year, month, day, dayType)
            ok(rc)
            rc
        }

    /** Which windows taught the baselines on [year]-[month]-[day], as JSON. */
    fun baselineWindowDigestJson(year: Int, month: Int, day: Int): String? =
        soft("baseline_window_digest_json", null) {
            readAndFreeString(lib.synheart_core_baseline_window_digest_json(requireHandle(), year, month, day))
        }

    /** Personal-baseline events since the last call, oldest first (JSON array). Device-only. */
    fun srmDrainEventsJson(): String? = soft("srm_drain_events_json", null) {
        readAndFreeString(lib.synheart_core_srm_drain_events_json(requireHandle()))
    }

    /**
     * Forget part of the personal baselines at the person's request, e.g.
     * `{"scope":"everything"}`. Returns `0`, `1` (bad scope), `1002` (busy),
     * `-1` (no pipeline), or `null` when the symbol is absent.
     */
    fun srmForgetBaselines(scopeJson: String): Int? = soft("srm_forget_baselines", null) {
        val rc = lib.synheart_core_srm_forget_baselines(requireHandle(), scopeJson)
        ok(rc)
        rc
    }

    /** Register an episode direction; returns its key as JSON, or `null` when refused. */
    fun srmRegisterDirection(directionJson: String): String? = soft("srm_register_direction", null) {
        readAndFreeString(lib.synheart_core_srm_register_direction(requireHandle(), directionJson))
    }

    /** Start a new rest block at [tsMs]. Returns `0`, `1002`, `-1`, or `null` when absent. */
    fun baselineBeginRestBlock(tsMs: Long): Int? = soft("baseline_begin_rest_block", null) {
        val rc = lib.synheart_core_baseline_begin_rest_block(requireHandle(), tsMs)
        ok(rc)
        rc
    }

    /**
     * The Recovery Score's `baselines` object as JSON, or null until overnight
     * RMSSD and resting HR both have a reference, or when the runtime predates
     * C ABI 4.2. Read it after [srmRefreshWearableReference].
     */
    fun dailyBaselineRefsJson(): String? = soft("daily_baseline_refs_json", null) {
        readAndFreeString(lib.synheart_core_daily_baseline_refs_json(requireHandle()))
    }

    /**
     * The Sleep Score's `baselines` object as JSON, or null without a pipeline
     * or before C ABI 4.2. Read it after [srmRefreshWearableReference].
     */
    fun dailySleepBaselinesJson(): String? = soft("daily_sleep_baselines_json", null) {
        readAndFreeString(lib.synheart_core_daily_sleep_baselines_json(requireHandle()))
    }

    /** What the personal baselines know, as JSON. Device-only. */
    fun baselineProfileJson(): String? = soft("baseline_profile_json", null) {
        readAndFreeString(lib.synheart_core_baseline_profile_json(requireHandle()))
    }

    /** The person's rhythm of active use, as JSON (the literal `null` before any active minute). */
    fun baselineRhythmJson(): String? = soft("baseline_rhythm_json", null) {
        readAndFreeString(lib.synheart_core_baseline_rhythm_json(requireHandle()))
    }

    /** Whether this host feeds the baselines what they need, judged at [nowMs], as JSON. */
    fun baselineRequirementsJson(nowMs: Long): String? = soft("baseline_requirements_json", null) {
        readAndFreeString(lib.synheart_core_baseline_requirements_json(requireHandle(), nowMs))
    }

    /** Hydrate baselines from local storage. Returns the report JSON. */
    fun baselineHydrateLocal(): String? = soft("baseline_hydrate_local", null) {
        readAndFreeString(lib.synheart_core_baseline_hydrate_local(requireHandle()))
    }

    /** Export an encrypted offline baseline blob (base64). */
    fun baselineExportOffline(passphrase: String): String? = soft("baseline_export_offline", null) {
        readAndFreeString(lib.synheart_core_baseline_export_offline(requireHandle(), passphrase))
    }

    /** Import an encrypted offline baseline blob. Returns the report JSON. */
    fun baselineImportOffline(passphrase: String, blobB64: String): String? =
        soft("baseline_import_offline", null) {
            readAndFreeString(
                lib.synheart_core_baseline_import_offline(requireHandle(), passphrase, blobB64),
            )
        }

    /** Wearable reference view (per-dimension baseline reference) as JSON. */
    fun wearableReferenceJson(): String? = soft("wearable_reference_json", null) {
        readAndFreeString(lib.synheart_core_wearable_reference_json(requireHandle()))
    }

    // ------------------------------------------------------------------ //
    // Scores — sleep / recovery / readiness                               //
    // ------------------------------------------------------------------ //

    /** Compute a sleep score from a typed input JSON. */
    fun sleepScoreComputeJson(inputJson: String): String? = soft("sleep_score_compute_json", null) {
        readAndFreeString(lib.synheart_core_sleep_score_compute_json(requireHandle(), inputJson))
    }

    /** Compute a sleep score, tagged with a correlation id for tracing. */
    fun sleepScoreComputeJsonTraced(inputJson: String, correlationId: String): String? =
        soft("sleep_score_compute_json_traced", null) {
            readAndFreeString(
                lib.synheart_core_sleep_score_compute_json_traced(
                    requireHandle(),
                    inputJson,
                    correlationId,
                ),
            )
        }

    /** Last computed sleep score as JSON, or null. */
    fun lastSleepScoreJson(): String? = soft("last_sleep_score_json", null) {
        readAndFreeString(lib.synheart_core_last_sleep_score_json(requireHandle()))
    }

    /**
     * Attach a sleep-score result for its night. Returns the raw code: `0`
     * success, `-1` no pipeline, `-2` a result the runtime does not accept (or
     * the symbol is absent). The night is queued for upload only when
     * [resultJson] carries `wake_calendar_date`; see [sleepScoreAttachJson].
     */
    fun attachSleepScoreJson(resultJson: String): Int = soft("attach_sleep_score_json", -2) {
        lib.synheart_core_attach_sleep_score_json(requireHandle(), resultJson)
    }

    /** Compute a recovery score from a typed input JSON. */
    fun recoveryScoreComputeJson(inputJson: String): String? =
        soft("recovery_score_compute_json", null) {
            readAndFreeString(
                lib.synheart_core_recovery_score_compute_json(requireHandle(), inputJson),
            )
        }

    /** Compute a recovery score, tagged with a correlation id for tracing. */
    fun recoveryScoreComputeJsonTraced(inputJson: String, correlationId: String): String? =
        soft("recovery_score_compute_json_traced", null) {
            readAndFreeString(
                lib.synheart_core_recovery_score_compute_json_traced(
                    requireHandle(),
                    inputJson,
                    correlationId,
                ),
            )
        }

    /**
     * Pin today's recovery score (0..100) so downstream readiness picks it up.
     * Returns the raw code (0 on success).
     */
    fun attachRecoveryScoreToday(score: Int): Int = soft("attach_recovery_score_today", -2) {
        lib.synheart_core_attach_recovery_score_today(
            requireHandle(),
            score.coerceIn(0, 100).toByte(),
        )
    }

    /** Clear today's pinned recovery score. Returns the raw code (0 on success). */
    fun clearRecoveryScoreToday(): Int = soft("clear_recovery_score_today", -2) {
        lib.synheart_core_clear_recovery_score_today(requireHandle())
    }

    /** Compute a readiness score from a typed input JSON. */
    fun readinessScoreComputeJson(inputJson: String): String? =
        soft("readiness_score_compute_json", null) {
            readAndFreeString(
                lib.synheart_core_readiness_score_compute_json(requireHandle(), inputJson),
            )
        }

    /** Compute a readiness score, tagged with a correlation id for tracing. */
    fun readinessScoreComputeJsonTraced(inputJson: String, correlationId: String): String? =
        soft("readiness_score_compute_json_traced", null) {
            readAndFreeString(
                lib.synheart_core_readiness_score_compute_json_traced(
                    requireHandle(),
                    inputJson,
                    correlationId,
                ),
            )
        }

    /** Whether the runtime can compute and queue a Recovery Score ([attachRecoveryScoreJson]). */
    val attachRecoveryScoreJsonAvailable: Boolean
        get() = hasSymbol("synheart_core_attach_recovery_score_json")

    /** Whether the runtime can compute and queue a Readiness Score ([attachReadinessScoreJson]). */
    val attachReadinessScoreJsonAvailable: Boolean
        get() = hasSymbol("synheart_core_attach_readiness_score_json")

    /**
     * Compute a daily Recovery Score from [inputJson] and queue it for upload
     * as its night's daily snapshot (`wake_calendar_date` of the input's
     * night). Returns the `RecoveryScoreResult` JSON, the same value
     * [recoveryScoreComputeJson] returns.
     *
     * Null when the runtime lacks the symbol (see
     * [attachRecoveryScoreJsonAvailable]), when the input does not parse, or
     * when the night has no overnight HR/HRV and the score abstains. Distinct
     * from [attachRecoveryScoreToday], which only feeds personalization.
     */
    fun attachRecoveryScoreJson(inputJson: String): String? =
        soft("attach_recovery_score_json", null) {
            readAndFreeString(
                lib.synheart_core_attach_recovery_score_json(requireHandle(), inputJson),
            )
        }

    /**
     * Compute a daily Readiness Score from [inputJson] and queue it for upload
     * as the daily snapshot of the input's `wake_calendar_date` (today when
     * absent). Returns the `ReadinessScoreResult` JSON, or null when the
     * runtime lacks the symbol (see [attachReadinessScoreJsonAvailable]) or
     * the input does not parse.
     */
    fun attachReadinessScoreJson(inputJson: String): String? =
        soft("attach_readiness_score_json", null) {
            readAndFreeString(
                lib.synheart_core_attach_readiness_score_json(requireHandle(), inputJson),
            )
        }

    // ------------------------------------------------------------------ //
    // Cloud upload queue + HSI history                                    //
    // ------------------------------------------------------------------ //

    /** Enqueue an HSI snapshot for cloud upload. */
    fun enqueueHsi(json: String, timestampMs: Long) {
        lib.synheart_core_enqueue_hsi(requireHandle(), json, timestampMs)
    }

    /** Return the current upload queue length. */
    fun uploadQueueLength(): Int =
        lib.synheart_core_upload_queue_length(requireHandle())

    /** Flush pending uploads. Returns result JSON or null. */
    fun flushUploads(): String? =
        readAndFreeString(lib.synheart_core_flush_uploads(requireHandle()))

    /** Whether the runtime can hand over its daily snapshots (runtime 0.51.0). */
    val drainDailySnapshotsAvailable: Boolean
        get() = hasSymbol("synheart_core_drain_daily_snapshots")

    /**
     * Every daily snapshot the runtime built since the last call, oldest
     * first, as a JSON array: the HSI documents the upload queue receives for
     * each attached sleep, recovery, readiness and closed-day strain score.
     * Null when there is none or the runtime predates the call. A null return
     * from the runtime means "none", not a failure.
     */
    fun drainDailySnapshotsJson(): String? = soft("drain_daily_snapshots", null) {
        readAndFreeString(lib.synheart_core_drain_daily_snapshots(requireHandle()))
    }

    /** Wall-clock ms of the last successful ingest, or null when there has been none. */
    fun lastIngestSuccessAtMs(): Long? = soft("last_ingest_success_at_ms", null) {
        lib.synheart_core_last_ingest_success_at_ms(requireHandle()).takeIf { it > 0 }
    }

    /** Upload platform metadata. Returns result JSON or null. */
    fun uploadMetadata(): String? =
        readAndFreeString(lib.synheart_core_upload_metadata(requireHandle()))

    /**
     * Locally retained HSI windows, newest first. [sinceUnixMs] of 0 means no
     * lower bound; [limit] of 0 means no cap.
     */
    fun hsiHistoryList(sinceUnixMs: Long = 0, limit: Long = 0): JSONArray? =
        soft("hsi_history_list", null) {
            asArray(
                readAndFreeString(
                    lib.synheart_core_hsi_history_list(requireHandle(), sinceUnixMs, limit),
                ),
            )
        }

    /** Number of locally retained HSI windows. */
    fun hsiHistoryCount(): Long = soft("hsi_history_count", 0L) {
        lib.synheart_core_hsi_history_count(requireHandle())
    }

    /** Drop the local HSI history. Returns true on success. */
    fun hsiHistoryClear(): Boolean = soft("hsi_history_clear", false) {
        ok(lib.synheart_core_hsi_history_clear(requireHandle()))
    }

    /** Read HSI windows back from the cloud for a time range. */
    fun fetchCloudHsi(fromUnixMs: Long, toUnixMs: Long): JSONArray? = soft("fetch_cloud_hsi", null) {
        asArray(
            readAndFreeString(
                lib.synheart_core_fetch_cloud_hsi(requireHandle(), fromUnixMs, toUnixMs),
            ),
        )
    }

    // ------------------------------------------------------------------ //
    // Ambient capture                                                    //
    // ------------------------------------------------------------------ //

    /** Enable/disable ambient capture (HSI windows forwarded regardless of session state). */
    fun setAmbientCapture(enabled: Boolean) {
        lib.synheart_core_set_ambient_capture(requireHandle(), if (enabled) 1 else 0)
    }

    /** Read the ambient-capture flag. */
    fun getAmbientCapture(): Boolean =
        lib.synheart_core_get_ambient_capture(requireHandle()) != 0

    // ------------------------------------------------------------------ //
    // Wellness Score                                                     //
    // ------------------------------------------------------------------ //

    /** Get the last Wellness Score as JSON, or null if baselines are not ready. */
    fun wellnessJson(): String? =
        readAndFreeString(lib.synheart_core_wellness_json(requireHandle()))

    // ------------------------------------------------------------------ //
    // Diagnostics / status                                               //
    // ------------------------------------------------------------------ //

    /** Return full runtime diagnostics as JSON. */
    fun diagnostics(): String? =
        readAndFreeString(lib.synheart_core_diagnostics(requireHandle()))

    /**
     * Runtime diagnostics as a parsed object, annotated with the symbols this
     * loaded library turned out to be missing.
     */
    fun diagnosticsMap(): JSONObject {
        val obj = asObject(diagnostics()) ?: JSONObject()
        // Always present, whatever shape the runtime's own diagnostics take —
        // a host needs a stable key to check that the library actually loaded.
        obj.put("isAvailable", isOpen && CoreRuntimeNative.INSTANCE != null)
        obj.put("missingSymbols", JSONArray(_missingSymbols.toList()))
        return obj
    }

    /** Return the last error code (0 = no error). */
    fun lastErrorCode(): Int =
        lib.synheart_core_last_error_code(requireHandle())

    /** Returns true if the native runtime reported itself as available. */
    fun isRuntimeAvailable(): Boolean =
        lib.synheart_core_is_runtime_available(requireHandle()) == 1

    /** Returns true if the network is reachable (as reported by the runtime). */
    fun isNetworkReachable(): Boolean =
        lib.synheart_core_is_network_reachable(requireHandle()) == 1

    // ------------------------------------------------------------------ //
    // Account                                                            //
    // ------------------------------------------------------------------ //

    /** Request account deletion. Returns true on success. */
    fun requestAccountDeletion(): Boolean =
        ok(lib.synheart_core_request_account_deletion(requireHandle()))

    /** Cancel a pending account deletion request. Returns true on success. */
    fun cancelAccountDeletion(): Boolean =
        ok(lib.synheart_core_cancel_account_deletion(requireHandle()))

    // ------------------------------------------------------------------ //
    // HSI / stream callbacks                                              //
    // ------------------------------------------------------------------ //

    private var hsiCallback: HsiCallbackNative? = null
    private var streamCallback: StreamEventCallbackNative? = null

    /**
     * Callbacks unregistered by [clearHsiCallback] / [clearStreamCallback] but
     * deliberately kept reachable until [close].
     *
     * Releasing the Kotlin peer at clear time is a use-after-free. The runtime's
     * `synheart_core_clear_hsi_callback` only calls `JoinHandle::abort()` on the
     * tokio listener task; `abort()` requests cancellation and returns without
     * joining, so a worker can still be inside the dispatch path when the FFI
     * call returns. If JNA has collected the peer by then, the native side calls
     * a freed trampoline and the process takes SIGSEGV/SIGABRT on a
     * `tokio-rt-worker` thread.
     *
     * So we hand the registration back to the runtime immediately but keep the
     * peer alive, and only drop it in [close] once `synheart_core_free` has
     * dropped the handle — and with it the embedded tokio runtime and its
     * workers. After that nothing can reach the pointer.
     *
     * The cost is a handful of live callbacks per handle (one per
     * re-registration, which is rare), all released on close. That is a trivial
     * amount of memory next to a hard crash.
     */
    private val retiredCallbacks = mutableListOf<com.sun.jna.Callback>()

    /**
     * True while HSI reaches Kotlin through the runtime's ring buffer
     * (`synheart_core_init_hsi_buffered` + `synheart_core_drain_hsi`, runtime
     * ≥ 0.31.1) instead of a JNA callback.
     *
     * Same class of problem the buffered logging path removed, and the one
     * [retiredCallbacks] works around: a push callback is a function pointer
     * into a JNA trampoline whose lifetime the runtime's tokio workers know
     * nothing about. Retiring peers until `synheart_core_free` keeps that
     * pointer valid for the handle's lifetime, but it cannot help once the
     * Kotlin side that owned the peer is gone while the native runtime, its
     * workers and the HSI listener survive in the process — the next completed
     * window is dispatched through a dangling pointer and the process aborts
     * on a `tokio-rt-worker` thread. In buffered mode no function pointer ever
     * crosses the boundary: the runtime buffers, this side polls, and the sink
     * runs on a thread the SDK owns and stops.
     */
    @Volatile private var hsiBufferedMode = false
    private var hsiDrainExecutor: ScheduledExecutorService? = null
    @Volatile private var hsiSink: ((String) -> Unit)? = null
    private var lastReportedDroppedHsi = 0L

    /** Serialises the drain so frames reach the sink oldest-first even when the pump and a host tick overlap. */
    private val hsiDrainLock = Any()

    /** Whether the loaded runtime exports the buffered HSI delivery symbols. */
    val supportsBufferedHsi: Boolean
        get() = hasSymbol("synheart_core_init_hsi_buffered") && hasSymbol("synheart_core_drain_hsi")

    /** Whether HSI is currently delivered by polling rather than by callback. */
    val isHsiBuffered: Boolean get() = hsiBufferedMode

    /**
     * Register a sink for real-time HSI state updates.
     *
     * Only one delivery path can be active. Call [clearHsiCallback] to
     * unregister. The sink fires on a background thread either way — the
     * SDK's drain thread in buffered mode, a native tokio worker in push mode.
     * Post to `Dispatchers.Main` before touching UI state.
     *
     * Prefers **buffered (pull-based) delivery** when the runtime supports it
     * (≥ 0.31.1): `init_hsi_buffered` retires any native callback, waits for
     * an in-flight dispatch, and from then on the runtime queues frames in a
     * ring this bridge drains every [hsiDrainIntervalMs]. Falls back to the
     * legacy push callback on an older runtime — same behaviour as before,
     * including its callback-lifetime exposure, until the vendored library is
     * updated.
     */
    fun setHsiCallback(preferBuffered: Boolean = true, onHsi: (String) -> Unit) {
        clearHsiCallback()
        if (preferBuffered && initHsiBuffered(onHsi)) return

        val cb = object : HsiCallbackNative {
            override fun invoke(hsiJson: Pointer?, userData: Pointer?) {
                val json = hsiJson?.getString(0, "UTF-8") ?: return
                runCatching { onHsi(json) }
            }
        }
        hsiCallback = cb
        lib.synheart_core_set_hsi_callback(requireHandle(), cb, null)
    }

    /**
     * Unregister HSI delivery.
     *
     * Buffered mode: one final drain so a window completed since the last poll
     * is not lost, then the pump stops — nothing to join, no trampoline was
     * ever registered. Push mode: tells the runtime to stop dispatching, then
     * retires the Kotlin peer until [close] — see [retiredCallbacks].
     */
    fun clearHsiCallback() {
        if (hsiBufferedMode) {
            runCatching { drainHsi() }
            hsiDrainExecutor?.shutdownNow()
            hsiDrainExecutor = null
            hsiBufferedMode = false
            hsiSink = null
        }
        val cb = hsiCallback ?: return
        hsiCallback = null
        retiredCallbacks.add(cb)
        handle?.let { lib.synheart_core_clear_hsi_callback(it) }
    }

    /**
     * Switch the runtime to buffered delivery and start the drain pump.
     * Returns false — with nothing changed — when the runtime lacks the
     * symbols or refuses, so the caller can fall back to the push path.
     */
    private fun initHsiBuffered(onHsi: (String) -> Unit): Boolean {
        val h = handle ?: return false
        if (!supportsBufferedHsi) return false
        val rc = try {
            lib.synheart_core_init_hsi_buffered(h, hsiBufferCapacity)
        } catch (e: UnsatisfiedLinkError) {
            _missingSymbols.add("init_hsi_buffered")
            return false
        }
        if (rc != 0) return false
        hsiBufferedMode = true
        hsiSink = onHsi
        lastReportedDroppedHsi = 0L // the runtime resets its counter on init
        hsiDrainExecutor?.shutdownNow()
        val interval = hsiDrainIntervalMs.coerceAtLeast(50L)
        hsiDrainExecutor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "synheart-hsi-drain").apply { isDaemon = true }
        }.also {
            it.scheduleWithFixedDelay({ runCatching { drainHsi() } }, interval, interval, TimeUnit.MILLISECONDS)
        }
        return true
    }

    /**
     * Deliver every frame pending in the runtime's ring to the registered
     * sink, oldest first. No-op outside buffered mode.
     *
     * Safe — and cheap — to call from the host's own tick loop as well as from
     * the periodic pump: an empty ring returns NULL (never an empty array) and
     * costs one FFI call. Frames a host already received as a `tick` /
     * `tick_all` return value are deduplicated downstream by `hsi_id`.
     */
    fun drainHsi() {
        if (!hsiBufferedMode) return
        val sink = hsiSink ?: return
        synchronized(hsiDrainLock) {
            val h = handle ?: return
            val blob = try {
                readAndFreeString(lib.synheart_core_drain_hsi(h))
            } catch (e: UnsatisfiedLinkError) {
                _missingSymbols.add("drain_hsi")
                return
            } catch (e: IllegalStateException) {
                return // closed between the check and the call
            } ?: return // nothing pending — the normal idle case
            if (blob.isEmpty()) return
            val frames = try {
                JSONArray(blob)
            } catch (e: Exception) {
                return
            }
            for (i in 0 until frames.length()) {
                // The delivery path is string-based end to end (the deduper
                // reads `meta.ids.hsi_id` off the raw text and `HSIState` keeps
                // `rawJson`), so hand each element on as its own JSON document.
                frames.optJSONObject(i)?.let { frame -> runCatching { sink(frame.toString()) } }
            }
            reportDroppedHsiIfChanged()
        }
    }

    /**
     * Frames the runtime evicted from the ring (or lost to channel lag) since
     * buffered mode was last initialised. Always `0` while something drains at
     * least every [hsiBufferCapacity] frames; anything else is a gap in the
     * host's drain loop, not back-pressure to tune.
     */
    fun droppedHsiFrames(): Long = soft("dropped_hsi_frames", 0L) {
        handle?.let { lib.synheart_core_dropped_hsi_frames(it) } ?: 0L
    }

    private fun reportDroppedHsiIfChanged() {
        val dropped = droppedHsiFrames()
        if (dropped == lastReportedDroppedHsi) return
        lastReportedDroppedHsi = dropped
        SynheartLogger.log(
            "[Synheart] HSI ring has dropped $dropped frame(s) in total — nothing " +
                "drained for longer than hsiBufferCapacity ($hsiBufferCapacity) frames.",
        )
    }

    /**
     * Register a callback for streaming pipeline events. Fires on a native
     * background thread, same as the push path of [setHsiCallback].
     */
    fun setStreamCallback(onEvent: (String) -> Unit) = soft("set_stream_callback", Unit) {
        clearStreamCallback()
        val cb = object : StreamEventCallbackNative {
            override fun invoke(eventJson: Pointer?, userData: Pointer?) {
                val json = eventJson?.getString(0, "UTF-8") ?: return
                runCatching { onEvent(json) }
            }
        }
        streamCallback = cb
        lib.synheart_core_set_stream_callback(requireHandle(), cb, null)
    }

    /**
     * Unregister the stream callback.
     *
     * On a runtime ≥ 0.31.1 `synheart_core_clear_stream_callback` returns only
     * once the callback can no longer be invoked, so the peer is dropped on
     * the spot. Older runtimes have no clear entrypoint (the listener holds
     * the callback by value), so the registration is replaced with null and
     * the peer retired until [close] — see [retiredCallbacks]. Never call this
     * from inside the stream callback itself: the runtime waits for the
     * in-flight dispatch and deadlocks. The stream callback is still a pushed
     * function pointer — 0.31.1 adds clear-only, no buffered mode.
     */
    fun clearStreamCallback() {
        val cb = streamCallback ?: return
        streamCallback = null
        val h = handle
        if (h != null) {
            val cleared = try {
                lib.synheart_core_clear_stream_callback(h)
                true
            } catch (e: UnsatisfiedLinkError) {
                _missingSymbols.add("clear_stream_callback")
                false
            }
            if (cleared) return
            soft("set_stream_callback", Unit) { lib.synheart_core_set_stream_callback(h, null, null) }
        }
        retiredCallbacks.add(cb)
    }

    /** Start the streaming pipeline with a JSON config. Returns the raw code. */
    fun startStream(configJson: String): Int = soft("stream_start", -2) {
        lib.synheart_core_stream_start(requireHandle(), configJson)
    }

    /** Stop the streaming pipeline. Returns the raw code. */
    fun stopStream(): Int = soft("stream_stop", -2) {
        lib.synheart_core_stream_stop(requireHandle())
    }

    /** Current streaming pipeline state as JSON. */
    fun streamState(): String? = soft("stream_state", null) {
        readAndFreeString(lib.synheart_core_stream_state(requireHandle()))
    }

    // ------------------------------------------------------------------ //
    // Lab Protocol                                                       //
    // ------------------------------------------------------------------ //

    /** Returns true if the lab module is available in the native runtime. */
    fun isLabAvailable(): Boolean = soft("is_lab_available", false) {
        lib.synheart_core_is_lab_available(requireHandle()) == 1
    }

    /** Start a lab protocol. Returns true on success. */
    fun labStart(protocolJson: String, startedAtMs: Long): Boolean =
        ok(lib.synheart_core_lab_start(requireHandle(), protocolJson, startedAtMs))

    /** Open a new lab window. Returns the window ID string, or null on failure. */
    fun labOpenWindow(parentId: String?, windowType: String, label: String?, startedAtMs: Long): String? =
        readAndFreeString(
            lib.synheart_core_lab_open_window(
                requireHandle(),
                parentId,
                windowType,
                label,
                startedAtMs,
            ),
        )

    /** Close a lab window. Returns true on success. */
    fun labCloseWindow(windowId: String, endedAtMs: Long): Boolean =
        ok(lib.synheart_core_lab_close_window(requireHandle(), windowId, endedAtMs))

    /** Set values on a lab window. Returns true on success. */
    fun labSetWindowValues(windowId: String, valuesJson: String): Boolean =
        ok(lib.synheart_core_lab_set_window_values(requireHandle(), windowId, valuesJson))

    /** Merge extra data into the lab protocol. Returns true on success. */
    fun labMergeExtraData(patchJson: String): Boolean =
        ok(lib.synheart_core_lab_merge_extra_data(requireHandle(), patchJson))

    /** Set state overrides on a lab window. Returns true on success. */
    fun labSetStateOverrides(windowId: String, overridesJson: String): Boolean =
        ok(lib.synheart_core_lab_set_state_overrides(requireHandle(), windowId, overridesJson))

    /** Finalize the lab protocol. Returns the result JSON string, or null on failure. */
    fun labFinalize(endedAtMs: Long): String? =
        readAndFreeString(lib.synheart_core_lab_finalize(requireHandle(), endedAtMs))

    /** Export the in-progress lab protocol as JSON. */
    fun labExportJson(): String? = soft("lab_export_json", null) {
        readAndFreeString(lib.synheart_core_lab_export_json(requireHandle()))
    }

    /** Ensure a lab metadata record exists for this device/user. Returns its JSON. */
    fun labEnsureMetadata(
        deviceId: String,
        platform: String,
        osVersion: String,
        userInfoJson: String?,
        deviceExtraJson: String?,
    ): String? = soft("lab_ensure_metadata", null) {
        readAndFreeString(
            lib.synheart_core_lab_ensure_metadata(
                requireHandle(),
                deviceId,
                platform,
                osVersion,
                userInfoJson,
                deviceExtraJson,
            ),
        )
    }

    /** Id of the current lab metadata record, or null. */
    fun labCurrentMetadataId(): String? = soft("lab_current_metadata_id", null) {
        readAndFreeString(lib.synheart_core_lab_current_metadata_id(requireHandle()))
    }

    /** Mark the metadata record dirty so it re-uploads. Returns true on success. */
    fun labMarkMetadataDirty(reason: String): Boolean = soft("lab_mark_metadata_dirty", false) {
        ok(lib.synheart_core_lab_mark_metadata_dirty(requireHandle(), reason))
    }

    /** Re-enqueue a finalized lab session for upload. Returns the raw code. */
    fun reenqueueLabSession(sessionJson: String): Int = soft("reenqueue_lab_session", -2) {
        lib.synheart_core_reenqueue_lab_session(requireHandle(), sessionJson)
    }

    // ------------------------------------------------------------------ //
    // Breathing compliance                                                //
    // ------------------------------------------------------------------ //

    /** Set the target breathing rate in breaths per minute (e.g. 6.0 for resonance). */
    fun breathingSetTargetBpm(bpm: Double) {
        lib.synheart_core_breathing_set_target_bpm(requireHandle(), bpm)
    }

    /** Set the rolling-window length in seconds. Native side clamps to `[30, 120]`. */
    fun breathingSetWindowSecs(secs: Int) {
        lib.synheart_core_breathing_set_window_secs(requireHandle(), secs)
    }

    /**
     * Set the population threshold profile.
     * `0 = Beginner`, `1 = Experienced`, `2 = Clinical`.
     */
    fun breathingSetPopulation(profile: Int) {
        lib.synheart_core_breathing_set_population(requireHandle(), profile)
    }

    /**
     * Evaluate breathing compliance over the current RR window. Returns a
     * JSON `ComplianceResult` string or null when there isn't enough Tier-1
     * data yet.
     */
    fun breathingEvaluateJson(): String? =
        readAndFreeString(lib.synheart_core_breathing_evaluate(requireHandle()))

    /** Clear the breathing detector's RR ring buffer. */
    fun breathingReset() {
        lib.synheart_core_breathing_reset(requireHandle())
    }
}
